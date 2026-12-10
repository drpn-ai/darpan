package darpan.migration

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * DAR-OPS-029 (Aditi 2026-11-29; D19: drops and retirements are migrations). A seed load inserts and updates but never deletes,
 * so a row the sweep removed from data/*.xml stays in every database that loaded it. The registered migration
 * RETIRED_SEED_ROWS (migrate#RetiredSeedRows) deletes the rows listed in ROWS, under five rules:
 * <ol>
 *   <li>only a row this database has, and only the retired row: each entry's {@code match} columns must hold what the seed
 *       wrote (an enumeration of another type, or a mascot entry an admin made, is not it);</li>
 *   <li>a mascot row (AppContentEntry, AppRoute, AppRouteAnchor) only once its seed mark is no longer AppContentSeed CURRENT's,
 *       the app's own sign that the release dropping it has loaded; and a mascot entry an admin edited is kept for the admin;</li>
 *   <li>a migration registry row only once its service is no longer defined (the release that deletes it has shipped);</li>
 *   <li>never a row another stored row still references, through a relationship the live entity model declares or one of
 *       EXTRA_REFS: it is kept and named. A referrer that is itself earlier on the list does not count, so the dry run
 *       reports exactly what the run does;</li>
 *   <li>rows the other migrations own stay theirs: NSRESTLET_DROP deletes SCFG_NS_RESTLET and DARPAN_SCOPE_NS_RESTLET.</li>
 * </ol>
 * Test fixtures (type darpan-fixture) are not listed: the deployed images never load them. A dry run names each row it
 * would delete or keeps (and why), then counts each table. Idempotent: a deleted row is absent next time. A retirement added
 * later is one more ROWS entry; once the migration has a SUCCESS row it is run again by name with {@code --force}.
 */
class RetiredSeedRows {

    static final String WHY_RESTLET = "the NetSuite RESTlet connection type, removed in DAR-BE-424"
    static final String WHY_CLI_APPROVE = "the CLI approve step's code times and Deny, removed in DAR-UI-185"
    static final String WHY_STATE_WINDOW = "the retired state-based automation window, DAR-OPS-029 S07a/S06"
    static final String WHY_KEEP_STAGE = "the Keep decision stages no run reads, DAR-OPS-029 S04 (OC29)"
    static final String WHY_ROADMAP = "the /roadmap/reconciliation portal, deleted in DAR-OPS-029 U15a (D10)"
    static final String WHY_PHANTOM = "phantom anchors no component carries, DAR-OPS-029 U11"
    static final String WHY_HINT_ORDER = "a hint the U14 words dropped, DAR-OPS-029 U14"
    static final String WHY_APPLIED = "an applied one-time migration whose code is gone, DAR-OPS-029 S99-323/324/327"

    private static final Map<String, String> UNEDITED_SEED = [SOURCE: "SEED"].asImmutable()

    private static Map entry(String kind, String key, String why) {
        [table: "APP_CONTENT_ENTRY", key: [CONTENT_KIND: kind, CONTENT_KEY: key], match: UNEDITED_SEED, guard: "seedMark", why: why]
    }

    private static List<Map> anchors(String route, List<String> testIds, String why) {
        testIds.collect { String id -> [table: "APP_ROUTE_ANCHOR", key: [ROUTE_NAME: route, ANCHOR_TEST_ID: id], guard: "seedMark", why: why] }
    }

    private static final List<String> ENDPOINT_FORM_ANCHORS = ["app-select-empty", "app-select-option", "app-select-search",
            "cancel-netsuite-endpoint", "netsuite-endpoint-auth-config", "netsuite-endpoint-http-method", "netsuite-endpoint-is-active",
            "save-netsuite-endpoint", "shared-with-add-chip", "shared-with-block", "shared-with-error", "shared-with-list",
            "shared-with-live", "shared-with-owner", "shared-with-peer", "shared-with-remove", "shared-with-tenant-select",
            "shared-with-undo", "shared-with-undo-slot", "wizard-next", "workflow-select-chip", "workflow-select-chip-remove",
            "workflow-select-option", "workflow-select-trigger"].asImmutable()
    private static final List<String> LIST_CREATE_ANCHORS = ["settings-create-action", "settings-empty-create-action"].asImmutable()

    /** The retired rows, each referrer before what it refers to (hints, then anchors, then routes). */
    static final List<Map> ROWS = ([
            entry("MASCOT_ACTION", "deny-cli-sign-in", WHY_CLI_APPROVE),
            entry("MASCOT_GLOSSARY", "cliCodeExpires", WHY_CLI_APPROVE),
            entry("MASCOT_GLOSSARY", "cliCodeStarted", WHY_CLI_APPROVE),
            entry("MASCOT_GLOSSARY", "httpMethod", WHY_RESTLET),
            entry("MASCOT_GLOSSARY", "netSuiteAuthConfig", WHY_RESTLET),
            entry("MASCOT_GLOSSARY", "netSuiteEndpointUrl", WHY_RESTLET),
            entry("MASCOT_HINT", "reconciliation-ruleset-editor.ruleset-editor-board-2", WHY_HINT_ORDER),
            entry("MASCOT_HINT", "settings-netsuite-auth.netsuite-endpoint-create-action", WHY_RESTLET),
            entry("MASCOT_HINT", "settings-netsuite-auth.netsuite-endpoint-tile", WHY_RESTLET),
            entry("MASCOT_HINT", "settings-netsuite-endpoints-create.wizard-next", WHY_RESTLET),
            entry("MASCOT_HINT", "settings-netsuite-endpoints-edit.save-netsuite-endpoint", WHY_RESTLET),
    ] + anchors("cli-login", ["cli-login-deny", "cli-login-expires", "cli-login-started"], WHY_CLI_APPROVE)
      + anchors("settings-netsuite", LIST_CREATE_ANCHORS, WHY_PHANTOM)
      + anchors("settings-oms", LIST_CREATE_ANCHORS, WHY_PHANTOM)
      + anchors("settings-sftp", LIST_CREATE_ANCHORS, WHY_PHANTOM)
      + anchors("settings-shopify", LIST_CREATE_ANCHORS, WHY_PHANTOM)
      + anchors("settings-netsuite-auth", ["netsuite-endpoint-create-action", "netsuite-endpoint-page-next",
            "netsuite-endpoint-page-previous", "netsuite-endpoint-tile", "saved-endpoint-configs"], WHY_RESTLET)
      + anchors("settings-netsuite-auth", LIST_CREATE_ANCHORS, WHY_PHANTOM)
      + anchors("settings-netsuite-endpoints-create", ENDPOINT_FORM_ANCHORS, WHY_RESTLET)
      + anchors("settings-netsuite-endpoints-edit", ENDPOINT_FORM_ANCHORS, WHY_RESTLET)
      + [
            [table: "APP_ROUTE", key: [ROUTE_NAME: "roadmap-reconciliation"], guard: "seedMark", why: WHY_ROADMAP],
            [table: "APP_ROUTE", key: [ROUTE_NAME: "settings-netsuite-endpoints-create"], guard: "seedMark", why: WHY_RESTLET],
            [table: "APP_ROUTE", key: [ROUTE_NAME: "settings-netsuite-endpoints-edit"], guard: "seedMark", why: WHY_RESTLET],
            [table: "DARPAN_MIGRATION", key: [MIGRATION_ID: "AUDIT_FINDINGS_NO_PENDING"], guard: "serviceGone", why: WHY_APPLIED],
            [table: "DARPAN_MIGRATION", key: [MIGRATION_ID: "AUDIT_SCHEDULE_OWNED"], guard: "serviceGone", why: WHY_APPLIED],
            [table: "DARPAN_MIGRATION", key: [MIGRATION_ID: "RETIRED_JOB_PARAMETERS"], guard: "serviceGone", why: WHY_APPLIED],
            [table: "DARPAN_MIGRATION", key: [MIGRATION_ID: "STATEMENT_LINK_EXPECTED"], guard: "serviceGone", why: WHY_APPLIED],
            [table: "DARPAN_MIGRATION", key: [MIGRATION_ID: "NS_AUTH_ACCOUNTS"], guard: "serviceGone", why: WHY_RESTLET],
            [table: "ENUMERATION", key: [ENUM_ID: "AUT_WIN_STATE"], match: [ENUM_TYPE_ID: "AutomationRelWindow"], why: WHY_STATE_WINDOW],
            [table: "ENUMERATION", key: [ENUM_ID: "CDS_KEEP_FILE_1"], match: [ENUM_TYPE_ID: "CheckDecisionStage"], why: WHY_KEEP_STAGE],
            [table: "ENUMERATION", key: [ENUM_ID: "CDS_KEEP_FILE_2"], match: [ENUM_TYPE_ID: "CheckDecisionStage"], why: WHY_KEEP_STAGE],
    ]).asImmutable()

    /** References the entity model does not declare: a mascot hint names its route and anchor in plain columns. */
    static final Map<String, List<Map>> EXTRA_REFS = [
            APP_ROUTE       : [
                    [table: "APP_CONTENT_ENTRY", columns: [ROUTE_NAME: "ROUTE_NAME"], pk: ["CONTENT_KIND", "CONTENT_KEY"]],
                    [table: "APP_ROUTE_ANCHOR", columns: [ROUTE_NAME: "ROUTE_NAME"], pk: ["ROUTE_NAME", "ANCHOR_TEST_ID"]],
            ],
            APP_ROUTE_ANCHOR: [
                    [table: "APP_CONTENT_ENTRY", columns: [ROUTE_NAME: "ROUTE_NAME", ANCHOR_TEST_ID: "ANCHOR_TEST_ID"], pk: ["CONTENT_KIND", "CONTENT_KEY"]],
            ],
    ].asImmutable()

    /** Each listed table's entity, for reading its declared referrers from the live model. */
    static final Map<String, String> ENTITIES = [
            APP_CONTENT_ENTRY: "darpan.content.AppContentEntry", APP_ROUTE_ANCHOR: "darpan.content.AppRouteAnchor",
            APP_ROUTE        : "darpan.content.AppRoute", DARPAN_MIGRATION: "darpan.migration.DarpanMigration",
            ENUMERATION      : "moqui.basic.Enumeration",
    ].asImmutable()

    /** The connection's entity group: every listed table lives in Darpan's own database. */
    static final String GROUP_ENTITY = "darpan.reconciliation.ReconciliationRun"

    /** Columns an admin edit writes on a SEED mascot entry (AppContentEntry: title, body, aliases, hidden). */
    private static final List<String> EDIT_COLUMNS = ["TITLE", "BODY", "ALIASES", "HIDDEN"].asImmutable()

    /**
     * The registered migration. The statements run on their own connection with the caller's transaction suspended, as
     * OrphanSchemaDrops and NsRestletDrop do; the entity caches are cleared after a run that deleted something, since the
     * rows went around the entity facade (Enumeration is cached).
     */
    static Map run(def ec, boolean dryRun) {
        Map<String, List<Map>> refs = referrers(ec)
        Closure<Boolean> serviceDefined = { String name -> name && ec.service.isServiceDefined(name) }
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        Map out
        try {
            Connection conn = ec.entity.getConnection(ec.entity.getEntityGroupName(GROUP_ENTITY))
            try {
                out = apply(conn, ROWS, refs, serviceDefined, dryRun)
            } finally {
                conn.close()
            }
        } finally {
            if (suspended) ec.transaction.resume()
        }
        if (out.deleted) ec.cache.clearCachesByPrefix("entity.")
        return out
    }

    /**
     * Every listed table's referrers: each one-relationship in the live model whose related entity is a listed one, as
     * [table, columns: [referrer column: listed column], pk: referrer pk columns], then EXTRA_REFS.
     */
    static Map<String, List<Map>> referrers(def ec) {
        Map<String, String> tableOf = ENTITIES.collectEntries { String table, String entity -> [(entity): table] }
        Map<String, List<Map>> refs = [:]
        for (String name in ec.entity.getAllEntityNames()) {
            def ed
            try {
                ed = ec.entity.getEntityDefinition(name)
            } catch (org.moqui.entity.EntityNotFoundException ignored) {
                continue
            }
            if (ed == null || ed.isViewEntity) continue
            for (def rel in ed.getRelationshipsInfo(false)) {
                if (!rel.isTypeOne || !tableOf.containsKey(rel.relatedEntityName) || !rel.keyMap) continue
                Map<String, String> columns = (rel.keyMap as Map<String, String>).collectEntries { String field, String related ->
                    [(ed.getColumnName(field).toUpperCase()): rel.relatedEd.getColumnName(related).toUpperCase()]
                }
                refs.computeIfAbsent(tableOf[rel.relatedEntityName]) { [] } <<
                        [table: (ed.getTableName() as String).toUpperCase(), columns: columns,
                         pk: ed.getPkFieldNames().collect { ed.getColumnName(it).toUpperCase() }]
            }
        }
        EXTRA_REFS.each { String table, List<Map> extra -> refs.computeIfAbsent(table) { [] }.addAll(extra) }
        return refs
    }

    /** Applies the rules to each row in order: [messages, errors, deleted, kept (labels)]. */
    static Map apply(Connection conn, List<Map> rows, Map<String, List<Map>> refs, Closure<Boolean> serviceDefined, boolean dryRun) {
        List<String> messages = []
        List<String> kept = []
        int deleted = 0
        Set<String> gone = new HashSet<>()               // rows deleted (or, in a dry run, that would be), by rowKey
        Map<String, String> stored = [:]                  // table -> its stored name, null when absent
        Map<String, int[]> tally = new LinkedHashMap<>()  // table -> [deleted, kept, absent]
        String seedMark = null
        boolean seedMarkRead = false
        for (Map row in rows) {
            String table = row.table
            if (!stored.containsKey(table)) stored[table] = OrphanSchemaDrops.storedName(conn, table, null)
            int[] counts = tally.computeIfAbsent(table) { new int[3] }
            if (stored[table] == null) { counts[2]++; continue }
            Map<String, String> key = row.key as Map<String, String>
            String label = "${table} ${key.values().join('/')}".toString()
            Map<String, Object> found = readRow(conn, stored[table], key)
            if (found == null) { counts[2]++; continue }

            String keepWhy = null
            Map.Entry<String, String> mismatch = (row.match as Map<String, String>)?.find { String col, String want -> found[col] != want }
            if (mismatch) {
                keepWhy = "not the retired row (${mismatch.key} is ${found[mismatch.key]}, the retired row's was ${mismatch.value})"
            } else if (row.guard == "seedMark") {
                if (!seedMarkRead) { seedMark = currentSeedMark(conn); seedMarkRead = true }
                if (seedMark == null || found.SEED_MARK == seedMark) {
                    keepWhy = "still in this database's current seed (${seedMark ?: 'none recorded'}); the release that drops it has not loaded"
                } else if (table == "APP_CONTENT_ENTRY") {
                    // DAR-UI-167: hiding a seed entry is an edit too (HIDDEN Y; N is the default).
                    List<String> edits = EDIT_COLUMNS.findAll { it == "HIDDEN" ? found[it] == "Y" : found[it] }
                    if (edits) keepWhy = "edited in the admin app (${edits*.toLowerCase().join(', ')}); delete it there if it should go"
                }
            } else if (row.guard == "serviceGone" && serviceDefined.call(found.SERVICE_NAME as String)) {
                keepWhy = "its service ${found.SERVICE_NAME} is still defined; the release that deletes it has not shipped"
            }
            if (keepWhy == null) {
                List<String> users = []
                Set<String> seen = new HashSet<>()
                Set<String> userTables = new LinkedHashSet<>()
                for (Map ref in refs[table] ?: []) {
                    String refTable = stored.containsKey(ref.table) ? stored[ref.table] : (stored[ref.table] = OrphanSchemaDrops.storedName(conn, ref.table, null))
                    if (refTable == null) continue
                    Map<String, Object> where = (ref.columns as Map<String, String>).collectEntries { String refCol, String col -> [(refCol): found[col]] }
                    for (Map<String, Object> user in readRows(conn, refTable, ref.pk as List<String>, where)) {
                        Map<String, Object> userKey = (ref.pk as List<String>).collectEntries { [(it): user[it]] }
                        if (ref.table == table && userKey == key) continue             // the row itself (a self-relationship)
                        String userRow = rowKey(ref.table as String, userKey)
                        if (gone.contains(userRow)) continue                             // earlier on the list: deleted first
                        if (!seen.add(userRow)) continue                                 // two relationships, one row
                        users << userKey.values().join('/')
                        userTables << (ref.table as String)
                    }
                }
                if (users) keepWhy = "still used by ${users.size()} row(s) of ${userTables.join(', ')} (${users.take(5).join(', ')}${users.size() > 5 ? ', ...' : ''})"
            }
            if (keepWhy != null) {
                counts[1]++
                kept << label
                messages << "${label}: kept, ${keepWhy}.".toString()
                continue
            }
            if (!dryRun) deleteRow(conn, stored[table], key)
            gone << rowKey(table, key)
            counts[0]++
            if (!dryRun) deleted++
            messages << "${label}: ${dryRun ? 'would delete' : 'deleted'} (${row.why}).".toString()
        }
        tally.each { String table, int[] c ->
            if (stored[table] == null) {
                messages << "${table}: not in this database; nothing to do.".toString()
            } else {
                messages << ("${table}: ${c[0] + c[1] + c[2]} retired row(s): ${c[0]} ${dryRun ? 'would delete' : 'deleted'}, " +
                        "${c[1]} kept, ${c[2]} not in this database.").toString()
            }
        }
        return [messages: messages, errors: [], deleted: deleted, kept: kept]
    }

    private static String rowKey(String table, Map<String, Object> key) {
        return table + "|" + new TreeMap<String, Object>(key).collect { "${it.key}=${it.value}" }.join("|")
    }

    /** Shared with RekeyMascotActions. */
    static String currentSeedMark(Connection conn) {
        String table = OrphanSchemaDrops.storedName(conn, "APP_CONTENT_SEED", null)
        if (table == null) return null
        return readRow(conn, table, [SEED_ID: "CURRENT"])?.SEED_MARK as String
    }

    /** The row with this key, every column by its upper-case name; null when absent. */
    static Map<String, Object> readRow(Connection conn, String table, Map<String, ?> key) {
        List<Map<String, Object>> found = readRows(conn, table, null, key)
        return found ? found[0] : null
    }

    private static List<Map<String, Object>> readRows(Connection conn, String table, List<String> columns, Map<String, ?> where) {
        String select = columns ? columns.join(", ") : "*"
        PreparedStatement ps = conn.prepareStatement("SELECT ${select} FROM ${table} WHERE ${where.keySet().collect { "${it} = ?" }.join(' AND ')}".toString())
        try {
            where.values().eachWithIndex { Object v, int i -> ps.setObject(i + 1, v) }
            ResultSet rs = ps.executeQuery()
            try {
                List<Map<String, Object>> out = []
                int n = rs.metaData.columnCount
                while (rs.next()) {
                    Map<String, Object> r = [:]
                    for (int i = 1; i <= n; i++) r[rs.metaData.getColumnLabel(i).toUpperCase()] = rs.getObject(i)
                    out << r
                }
                return out
            } finally { rs.close() }
        } finally { ps.close() }
    }

    static void deleteRow(Connection conn, String table, Map<String, ?> key) {
        PreparedStatement ps = conn.prepareStatement("DELETE FROM ${table} WHERE ${key.keySet().collect { "${it} = ?" }.join(' AND ')}".toString())
        try {
            key.values().eachWithIndex { Object v, int i -> ps.setObject(i + 1, v) }
            ps.executeUpdate()
        } finally { ps.close() }
    }
}
