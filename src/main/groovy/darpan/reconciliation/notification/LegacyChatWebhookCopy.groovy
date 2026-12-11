package darpan.reconciliation.notification

import darpan.migration.OrphanSchemaDrops

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * DAR-BE-479. The body of CHAT_WEBHOOK_URLS (migrate#ChatSpaceWebhookUrls) once TenantChatSpace.googleChatWebhookUrl left the
 * entity model. An instance that skips releases still has the column, and maybe a space whose only webhook is in it, when
 * the migration runs after the deploy, so the column is read by SQL, never through the entity:
 * <ul>
 *   <li>a readable old-only webhook (a Google Chat URL; every pre-Slack space is one) is copied into WEBHOOK_URL, and the
 *       space's provider is stamped CHAT_PROV_GOOGLE where it has none;</li>
 *   <li>an unreadable one (ciphertext from before 2026-08-14) is emptied: it would never post, and it would hold
 *       ORPHAN_SCHEMA_DROPS's gate on the column shut;</li>
 *   <li>every other row is left alone; the column, with any copy it still holds, goes when ORPHAN_SCHEMA_DROPS drops it.</li>
 * </ul>
 * A dry run counts and writes nothing. Messages name counts per tenant, never a URL (the ledger stores them). Idempotent.
 */
class LegacyChatWebhookCopy {

    static final String TABLE = "TENANT_CHAT_SPACE"
    static final String COLUMN = "GOOGLE_CHAT_WEBHOOK_URL"
    static final String ENTITY = "darpan.reconciliation.TenantChatSpace"

    /**
     * The registered migration's work: on its own connection with the caller's transaction suspended, as OrphanSchemaDrops
     * and RetiredSeedRows do; the entity caches are cleared after a run that wrote, since the rows changed around the facade.
     */
    static Map run(def ec, boolean dryRun) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        Map out
        try {
            Connection conn = ec.entity.getConnection(ec.entity.getEntityGroupName(ENTITY))
            try {
                out = apply(conn, dryRun)
            } finally {
                conn.close()
            }
        } finally {
            if (suspended) ec.transaction.resume()
        }
        if (!dryRun && ((out.copied as int) + (out.emptied as int)) > 0) ec.cache.clearCachesByPrefix("entity.")
        return out
    }

    /** [copied, emptied, left, messages] over the connection's TENANT_CHAT_SPACE. */
    static Map apply(Connection conn, boolean dryRun) {
        String table = OrphanSchemaDrops.storedName(conn, TABLE, null)
        String column = table ? OrphanSchemaDrops.storedName(conn, table, COLUMN) : null
        if (column == null) return [copied: 0, emptied: 0, left: 0, messages: ["This database has no old webhook column; nothing to copy."]]

        List<Map> toCopy = []
        List<String> toEmpty = []
        int left = 0
        Map<String, Integer> copiedByTenant = new TreeMap<>()
        PreparedStatement read = conn.prepareStatement("SELECT CHAT_SPACE_ID, COMPANY_USER_GROUP_ID, WEBHOOK_URL, ${column} FROM ${table}".toString())
        try {
            ResultSet rs = read.executeQuery()
            try {
                while (rs.next()) {
                    String old = rs.getString(4)?.trim()
                    if (!old) continue
                    if (rs.getString(3)?.trim()) { left++; continue }
                    String id = rs.getString(1)
                    if (TenantNotificationSupport.validateGoogleChatWebhookUrl(old) == null) {
                        toCopy << [id: id, url: old]
                        String tenant = rs.getString(2) ?: "(no tenant)"
                        copiedByTenant.put(tenant, (copiedByTenant.get(tenant) ?: 0) + 1)
                    } else {
                        toEmpty << id
                    }
                }
            } finally { rs.close() }
        } finally { read.close() }

        if (!dryRun) {
            String copySql = "UPDATE ${table} SET WEBHOOK_URL = ?, CHAT_PROVIDER_ENUM_ID = COALESCE(NULLIF(CHAT_PROVIDER_ENUM_ID, ''), " +
                    "'CHAT_PROV_GOOGLE') WHERE CHAT_SPACE_ID = ? AND (WEBHOOK_URL IS NULL OR WEBHOOK_URL = '')"
            toCopy.each { Map row -> update(conn, copySql, [row.url, row.id]) }
            toEmpty.each { String id -> update(conn, "UPDATE ${table} SET ${column} = NULL WHERE CHAT_SPACE_ID = ?", [id]) }
        }

        String tenantLine = copiedByTenant.collect { String tenant, Integer n -> "${tenant} ${n}" }.join(", ")
        List<String> words = []
        if (toCopy) words << "${dryRun ? 'Would copy' : 'Copied'} the old-column webhook of ${toCopy.size()} chat space(s) into webhookUrl (${tenantLine})".toString()
        if (toEmpty) words << "${dryRun ? 'would empty' : 'emptied'} ${toEmpty.size()} unreadable old-column webhook(s)".toString()
        String summary = words ? words.join("; ") + "; ${left} left as they are." :
                "No chat space has its webhook only in the old column; ${left} left as they are."
        return [copied: toCopy.size(), emptied: toEmpty.size(), left: left, messages: [summary.capitalize()]]
    }

    private static void update(Connection conn, String sql, List<Object> values) {
        PreparedStatement ps = conn.prepareStatement(sql)
        try {
            values.eachWithIndex { Object v, int i -> ps.setString(i + 1, v as String) }
            ps.executeUpdate()
        } finally { ps.close() }
    }
}
