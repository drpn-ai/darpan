package darpan.migration

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement

import java.util.Locale

/**
 * DAR-BE-402 (Aditi 2026-11-29 10:04: binary collation on AuditFinding.recordKey and the external-id columns only; lookups
 * stay case-insensitive). Darpan's MySQL tables default to utf8_general_ci, which ignores case and trailing spaces, so a
 * unique key over an external id merges ids the Java sets keep apart. The registered migration EXACT_RECORD_KEYS
 * (migrate#ExactRecordKeys) converts the columns in TARGETS to utf8mb4_0900_bin (NO PAD: case and trailing space count),
 * the collation the field type text-medium-exact gives a table made after this change (MoquiConf.xml).
 * <ul>
 *   <li>MySQL only: H2 and Postgres compare these columns exactly already.</li>
 *   <li>Only a column this database has, and not one already exact: a second run has nothing to do.</li>
 *   <li>The dry run gives each table's rows and size, the groups of rows that are one key today but two keys exactly (zero
 *       under a unique key, which kept one row per merged key), the keys ending in a space, and the statement with its
 *       lock: ALGORITHM=COPY, LOCK=SHARED (a charset change rebuilds the table; reads go on, writes wait).</li>
 * </ul>
 * A key merged before this ran stays one row: the table never held its second spelling. From the run on, a check or pulse
 * that sends a spelling differing only by case or trailing space gets its own row.
 */
class ExactRecordKeys {

    static final String CHARSET = "utf8mb4"
    static final String COLLATION = "utf8mb4_0900_bin"

    /** table, column, the other columns of its unique key (a merge is per group), the key's name, why. */
    static final List<Map<String, Object>> TARGETS = [
            [table: "AUDIT_FINDING", column: "RECORD_KEY", group: ["COMPANY_USER_GROUP_ID", "CHECK_ID", "STATEMENT_ID", "PERIOD"],
             key: "unique index AUDF_TENANT_KEY",
             why: "AuditFinding.recordKey: the ledger finds a record's finding by it, so \"SO1\", \"so1\" and \"SO1 \" were one finding"],
            [table: "SYNC_PULSE_PRESENT_KEY", column: "RECORD_KEY", group: ["SYNC_PAIR_ID"], key: "primary key",
             why: "SyncPulsePresentKey.recordKey: a spelling differing only by case or trailing space hit a duplicate key and " +
                     "rolled back its whole chunk of up to 500 present keys"],
    ].asImmutable()

    /** The connection's entity group: both tables live in Darpan's own database. */
    static final String GROUP_ENTITY = "darpan.audit.AuditFinding"

    /**
     * The registered migration. The caller's transaction is suspended around the DDL: run#Migration runs inside one, and
     * MySQL refuses DDL on a connection enlisted in an active XA transaction (prod 3.5.1, AcknowledgementNoteMigration).
     */
    static Map run(def ec, boolean dryRun) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection conn = ec.entity.getConnection(ec.entity.getEntityGroupName(GROUP_ENTITY))
            try {
                return apply(conn, TARGETS, dryRun)
            } finally {
                conn.close()
            }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }

    /** [messages, converted]: one message per target. */
    static Map apply(Connection conn, List<Map<String, Object>> targets, boolean dryRun) {
        List<String> messages = []
        int converted = 0
        String product = conn.metaData.databaseProductName
        if (!"MySQL".equalsIgnoreCase(product)) {
            messages << "${product} compares these columns exactly already; nothing to do.".toString()
            return [messages: messages, converted: 0]
        }
        for (Map<String, Object> target in targets) {
            String label = "${target.table}.${target.column}"
            String table = OrphanSchemaDrops.storedName(conn, target.table as String, null)
            String column = table ? OrphanSchemaDrops.storedName(conn, table, target.column as String) : null
            if (column == null) { messages << "${label}: not in this database; nothing to do.".toString(); continue }
            Map info = columnInfo(conn, table, column)
            if (COLLATION.equalsIgnoreCase(info.collation as String)) {
                messages << "${label}: already ${COLLATION}; nothing to do.".toString()
                continue
            }
            List<String> group = (target.group as List<String>)
            long rows = count(conn, "SELECT COUNT(*) FROM ${table}")
            long merged = count(conn, "SELECT COUNT(*) FROM (SELECT 1 FROM ${table} GROUP BY ${(group + [column]).join(', ')} " +
                    "HAVING COUNT(DISTINCT CAST(${column} AS BINARY)) > 1) g")
            long trailing = count(conn, "SELECT COUNT(*) FROM ${table} WHERE ${column} LIKE '% '")
            String sql = alterSql(table, column, info)
            String facts = "${rows} row(s), ${megabytes(conn, table)} MB; ${merged} group(s) one key today and two exactly " +
                    "(${target.key}); ${trailing} key(s) ending in a space; ${info.collation} -> ${COLLATION}"
            String lock = "ALGORITHM=COPY rebuilds ${table}: reads go on, writes to it wait until the copy ends"
            if (dryRun) {
                messages << "${label}: would run ${sql} (${facts}). ${lock}. ${target.why}.".toString()
            } else {
                Statement st = conn.createStatement()
                try { st.execute(sql) } finally { st.close() }
                converted++
                messages << "${label}: ran ${sql} (${facts}).".toString()
            }
        }
        return [messages: messages, converted: converted]
    }

    /** The statement for one column: its own type and nullability, the exact charset and collation, the lock named. */
    static String alterSql(String table, String column, Map info) {
        String nullable = "NO".equalsIgnoreCase(info.nullable as String) ? " NOT NULL" : " NULL"
        return "ALTER TABLE ${table} MODIFY COLUMN ${column} ${info.columnType} CHARACTER SET ${CHARSET} COLLATE ${COLLATION}" +
                "${nullable}, ALGORITHM=COPY, LOCK=SHARED"
    }

    /** [columnType (varchar(255)), collation, nullable (YES/NO)] from information_schema, in the connection's own schema. */
    static Map columnInfo(Connection conn, String table, String column) {
        PreparedStatement ps = conn.prepareStatement("SELECT COLUMN_TYPE, COLLATION_NAME, IS_NULLABLE FROM information_schema.COLUMNS " +
                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?")
        try {
            ps.setString(1, table)
            ps.setString(2, column)
            ResultSet rs = ps.executeQuery()
            try {
                if (!rs.next()) throw new IllegalStateException("${table}.${column} is not in information_schema")
                return [columnType: rs.getString(1), collation: rs.getString(2), nullable: rs.getString(3)]
            } finally { rs.close() }
        } finally { ps.close() }
    }

    /** Data plus indexes from information_schema (an InnoDB estimate), to one decimal place. */
    private static String megabytes(Connection conn, String table) {
        PreparedStatement ps = conn.prepareStatement("SELECT COALESCE(DATA_LENGTH, 0) + COALESCE(INDEX_LENGTH, 0) FROM information_schema.TABLES " +
                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")
        try {
            ps.setString(1, table)
            ResultSet rs = ps.executeQuery()
            try { return String.format(Locale.ROOT, "%.1f", (rs.next() ? rs.getLong(1) : 0L) / 1048576d) } finally { rs.close() }
        } finally { ps.close() }
    }

    private static long count(Connection conn, String sql) {
        Statement st = conn.createStatement()
        try {
            ResultSet rs = st.executeQuery(sql)
            try { return rs.next() ? rs.getLong(1) : 0L } finally { rs.close() }
        } finally { st.close() }
    }
}
