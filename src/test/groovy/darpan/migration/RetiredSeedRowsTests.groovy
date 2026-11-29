package darpan.migration

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import java.sql.Connection
import java.sql.DriverManager

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029. RetiredSeedRows on a bare H2 database, through its seam (a connection, the referrer specs and a service
 * check), with no Moqui. RetiredSeedRowsMoquiMysqlTests runs the registered service on MySQL as prod would.
 */
class RetiredSeedRowsTests {

    private Connection conn
    private static int dbSeq = 0

    /** As run() builds them from the live model: the two declared relationships that store these enums. */
    private static final Map<String, List<Map>> REFS = RetiredSeedRows.EXTRA_REFS + [
            ENUMERATION: [
                    [table: "RECONCILIATION_AUTOMATION", columns: [RELATIVE_WINDOW_TYPE_ENUM_ID: "ENUM_ID"], pk: ["AUTOMATION_ID"]],
                    [table: "CHECK_DECISION", columns: [STAGE_ENUM_ID: "ENUM_ID"], pk: ["CHECK_ID", "STAGE_ENUM_ID"]],
            ],
    ]

    /** The release that deletes the retired migrations' services has shipped: none of them is defined. */
    private static final Closure<Boolean> SERVICES_GONE = { String name -> name == "migration.MigrationServices.migrate#Live" }

    @BeforeEach
    void open() {
        conn = DriverManager.getConnection("jdbc:h2:mem:retired_seed_${dbSeq++};DB_CLOSE_DELAY=-1".toString(), "sa", "")
        sql("CREATE TABLE ENUMERATION (ENUM_ID VARCHAR(40) PRIMARY KEY, ENUM_TYPE_ID VARCHAR(40))")
        sql("CREATE TABLE DARPAN_MIGRATION (MIGRATION_ID VARCHAR(40) PRIMARY KEY, SERVICE_NAME VARCHAR(255))")
        sql("CREATE TABLE APP_CONTENT_SEED (SEED_ID VARCHAR(40) PRIMARY KEY, SEED_MARK VARCHAR(40))")
        sql("CREATE TABLE APP_CONTENT_ENTRY (CONTENT_KIND VARCHAR(40), CONTENT_KEY VARCHAR(255), SOURCE VARCHAR(40), SEED_MARK VARCHAR(40), " +
                "TITLE VARCHAR(255), BODY VARCHAR(255), ALIASES VARCHAR(255), ROUTE_NAME VARCHAR(255), ANCHOR_TEST_ID VARCHAR(255), " +
                "PRIMARY KEY (CONTENT_KIND, CONTENT_KEY))")
        sql("CREATE TABLE APP_ROUTE (ROUTE_NAME VARCHAR(255) PRIMARY KEY, SEED_MARK VARCHAR(40))")
        sql("CREATE TABLE APP_ROUTE_ANCHOR (ROUTE_NAME VARCHAR(255), ANCHOR_TEST_ID VARCHAR(255), SEED_MARK VARCHAR(40), " +
                "PRIMARY KEY (ROUTE_NAME, ANCHOR_TEST_ID))")
        sql("CREATE TABLE RECONCILIATION_AUTOMATION (AUTOMATION_ID VARCHAR(40) PRIMARY KEY, RELATIVE_WINDOW_TYPE_ENUM_ID VARCHAR(40))")
        sql("CREATE TABLE CHECK_DECISION (CHECK_ID VARCHAR(40), STAGE_ENUM_ID VARCHAR(40), PRIMARY KEY (CHECK_ID, STAGE_ENUM_ID))")

        // A database the release has loaded: the seed mark moved on (M2), the retired rows still carry the old one (M1).
        sql("INSERT INTO APP_CONTENT_SEED VALUES ('CURRENT', 'M2')")
        sql("INSERT INTO ENUMERATION VALUES ('AUT_WIN_STATE', 'AutomationRelWindow'), ('CDS_KEEP_FILE_1', 'CheckDecisionStage'), " +
                "('CDS_KEEP_FILE_2', 'CheckDecisionStage'), ('AUT_WIN_DAY', 'AutomationRelWindow')")
        sql("INSERT INTO DARPAN_MIGRATION VALUES ('STATEMENT_LINK_EXPECTED', 'migration.MigrationServices.migrate#StatementLinkExpected'), " +
                "('ORPHAN_SCHEMA_DROPS', 'migration.MigrationServices.migrate#OrphanSchemaDrops')")
        sql("INSERT INTO APP_ROUTE VALUES ('roadmap-reconciliation', 'M1'), ('settings-netsuite-endpoints-edit', 'M1'), ('settings-oms', 'M2')")
        sql("INSERT INTO APP_ROUTE_ANCHOR VALUES ('settings-netsuite-endpoints-edit', 'wizard-next', 'M1'), " +
                "('settings-oms', 'settings-create-action', 'M1'), ('settings-oms', 'oms-tile', 'M2')")
        // A retired hint that points at a retired anchor: both go, the hint first.
        sql("INSERT INTO APP_CONTENT_ENTRY (CONTENT_KIND, CONTENT_KEY, SOURCE, SEED_MARK, ROUTE_NAME, ANCHOR_TEST_ID) VALUES " +
                "('MASCOT_HINT', 'settings-netsuite-endpoints-edit.save-netsuite-endpoint', 'SEED', 'M1', 'settings-netsuite-endpoints-edit', 'wizard-next')")
        sql("INSERT INTO APP_CONTENT_ENTRY (CONTENT_KIND, CONTENT_KEY, SOURCE, SEED_MARK) VALUES ('MASCOT_GLOSSARY', 'httpMethod', 'SEED', 'M1')")
    }

    @AfterEach
    void close() { conn?.close() }

    private void sql(String statement) { conn.createStatement().withCloseable { it.execute(statement) } }

    private long count(String query) {
        conn.createStatement().withCloseable { def st -> def rs = st.executeQuery(query); rs.next() ? rs.getLong(1) : 0L }
    }

    private Map run(boolean dryRun) { RetiredSeedRows.apply(conn, RetiredSeedRows.ROWS, REFS, SERVICES_GONE, dryRun) }

    @Test
    void aDryRunCountsEachTableAndNamesEachRowButChangesNothing() {
        Map out = run(true)
        assertEquals([], out.errors)
        assertEquals(0, out.deleted)
        List<String> words = out.messages as List<String>
        assertTrue(words.contains("ENUMERATION AUT_WIN_STATE: would delete (${RetiredSeedRows.WHY_STATE_WINDOW}).".toString()), "${words}")
        assertTrue(words.contains("APP_ROUTE: 3 retired row(s): 2 would delete, 0 kept, 1 not in this database."), "${words}")
        assertTrue(words.contains("ENUMERATION: 3 retired row(s): 3 would delete, 0 kept, 0 not in this database."), "${words}")
        assertTrue(words.any { it.startsWith("APP_ROUTE_ANCHOR: 63 retired row(s): 2 would delete, 0 kept, 61 not in this database.") }, "${words}")
        assertEquals(4L, count("SELECT COUNT(*) FROM ENUMERATION"), "a dry run deletes nothing")
        assertEquals(3L, count("SELECT COUNT(*) FROM APP_ROUTE_ANCHOR"))
    }

    @Test
    void aRunDeletesOnlyTheRetiredRowsAndASecondRunHasNothingToDo() {
        Map first = run(false)
        assertEquals([], first.errors)
        assertEquals(10, first.deleted, "3 enums, 1 migration, 2 routes, 2 anchors, 2 entries: ${first.messages}")
        assertEquals(1L, count("SELECT COUNT(*) FROM ENUMERATION WHERE ENUM_ID = 'AUT_WIN_DAY'"), "a live enum stays")
        assertEquals(0L, count("SELECT COUNT(*) FROM ENUMERATION WHERE ENUM_ID <> 'AUT_WIN_DAY'"))
        assertEquals(1L, count("SELECT COUNT(*) FROM DARPAN_MIGRATION"), "only the retired migration's row goes")
        assertEquals(1L, count("SELECT COUNT(*) FROM APP_ROUTE WHERE ROUTE_NAME = 'settings-oms'"), "a live route stays")
        assertEquals(1L, count("SELECT COUNT(*) FROM APP_ROUTE_ANCHOR WHERE ANCHOR_TEST_ID = 'oms-tile'"), "a live anchor stays")
        assertEquals(0L, count("SELECT COUNT(*) FROM APP_CONTENT_ENTRY"))
        assertTrue((first.messages as List<String>).contains("ENUMERATION AUT_WIN_STATE: deleted (${RetiredSeedRows.WHY_STATE_WINDOW}).".toString()))

        Map second = run(false)
        assertEquals(0, second.deleted)
        assertEquals([], second.errors)
        assertTrue((second.messages as List<String>).every { it.endsWith(" 0 kept, ${it.find(/\d+(?= retired)/)} not in this database.") },
                "${second.messages}")
    }

    @Test
    void anEnumAStoredRowStillUsesIsKeptAndNamed() {
        sql("INSERT INTO RECONCILIATION_AUTOMATION VALUES ('AUTO_STATE', 'AUT_WIN_STATE')")
        sql("INSERT INTO CHECK_DECISION VALUES ('CHK_1', 'CDS_KEEP_FILE_2')")
        Map out = run(false)
        List<String> words = out.messages as List<String>
        assertTrue(words.contains("ENUMERATION AUT_WIN_STATE: kept, still used by 1 row(s) of RECONCILIATION_AUTOMATION (AUTO_STATE)."), "${words}")
        assertTrue(words.contains("ENUMERATION CDS_KEEP_FILE_2: kept, still used by 1 row(s) of CHECK_DECISION (CHK_1/CDS_KEEP_FILE_2)."), "${words}")
        assertTrue(words.contains("ENUMERATION: 3 retired row(s): 1 deleted, 2 kept, 0 not in this database."), "${words}")
        assertEquals(["ENUMERATION AUT_WIN_STATE", "ENUMERATION CDS_KEEP_FILE_2"], out.kept)
        assertEquals(1L, count("SELECT COUNT(*) FROM ENUMERATION WHERE ENUM_ID = 'AUT_WIN_STATE'"))
    }

    @Test
    void aRowLaterOnTheListIsNotKeptByOneEarlierOnIt() {
        // The retired hint names the retired anchor; the dry run counts the anchor as deletable, as the real run will.
        Map dry = run(true)
        assertTrue((dry.messages as List<String>).contains(
                "APP_ROUTE_ANCHOR settings-netsuite-endpoints-edit/wizard-next: would delete (${RetiredSeedRows.WHY_RESTLET}).".toString()), "${dry.messages}")
        // A hint that is NOT retired still names it: the anchor stays.
        sql("INSERT INTO APP_CONTENT_ENTRY (CONTENT_KIND, CONTENT_KEY, SOURCE, SEED_MARK, ROUTE_NAME, ANCHOR_TEST_ID) VALUES " +
                "('MASCOT_HINT', 'admin:keep-me', 'ADMIN', NULL, 'settings-netsuite-endpoints-edit', 'wizard-next')")
        Map out = run(false)
        assertTrue((out.messages as List<String>).contains("APP_ROUTE_ANCHOR settings-netsuite-endpoints-edit/wizard-next: kept, still used by 1 row(s) " +
                "of APP_CONTENT_ENTRY (MASCOT_HINT/admin:keep-me)."), "${out.messages}")
        assertTrue((out.messages as List<String>).contains("APP_ROUTE settings-netsuite-endpoints-edit: kept, still used by 2 row(s) of " +
                "APP_CONTENT_ENTRY, APP_ROUTE_ANCHOR (MASCOT_HINT/admin:keep-me, settings-netsuite-endpoints-edit/wizard-next)."), "${out.messages}")
    }

    @Test
    void nothingGoesBeforeTheReleaseThatRetiresIt() {
        // The seed load of the release that drops these rows has not run here: their mark is still CURRENT's.
        sql("UPDATE APP_CONTENT_SEED SET SEED_MARK = 'M1'")
        // That release's code is not here either: the retired migration's service is still defined.
        Map out = RetiredSeedRows.apply(conn, RetiredSeedRows.ROWS, REFS, { String name -> true }, false)
        List<String> words = out.messages as List<String>
        assertTrue(words.contains("APP_ROUTE roadmap-reconciliation: kept, still in this database's current seed (M1); the release that drops it has not loaded."), "${words}")
        assertTrue(words.contains("DARPAN_MIGRATION STATEMENT_LINK_EXPECTED: kept, its service migration.MigrationServices.migrate#StatementLinkExpected " +
                "is still defined; the release that deletes it has not shipped."), "${words}")
        assertEquals(3, out.deleted, "only the enums go: ${words}")
    }

    @Test
    void anAdminEditOrAnotherTypesRowIsNotTheRetiredRow() {
        sql("UPDATE APP_CONTENT_ENTRY SET BODY = 'our words' WHERE CONTENT_KEY = 'httpMethod'")
        sql("UPDATE ENUMERATION SET ENUM_TYPE_ID = 'SomethingElse' WHERE ENUM_ID = 'CDS_KEEP_FILE_1'")
        Map out = run(false)
        List<String> words = out.messages as List<String>
        assertTrue(words.contains("APP_CONTENT_ENTRY MASCOT_GLOSSARY/httpMethod: kept, edited in the admin app (body); delete it there if it should go."), "${words}")
        assertTrue(words.contains("ENUMERATION CDS_KEEP_FILE_1: kept, not the retired row (ENUM_TYPE_ID is SomethingElse, the retired row's was CheckDecisionStage)."), "${words}")
        assertEquals(1L, count("SELECT COUNT(*) FROM APP_CONTENT_ENTRY WHERE CONTENT_KEY = 'httpMethod'"))
    }

    // DAR-UI-167 (Coordinator: a hidden-only edit is an edit). A retired seed entry an admin only hid is kept like an edited one.
    @Test
    void aRetiredEntryAnAdminOnlyHidIsKept() {
        sql("ALTER TABLE APP_CONTENT_ENTRY ADD COLUMN HIDDEN CHAR(1)")
        sql("UPDATE APP_CONTENT_ENTRY SET HIDDEN = 'Y' WHERE CONTENT_KEY = 'httpMethod'")
        Map out = run(false)
        List<String> words = out.messages as List<String>
        assertTrue(words.contains("APP_CONTENT_ENTRY MASCOT_GLOSSARY/httpMethod: kept, edited in the admin app (hidden); delete it there if it should go."), "${words}")
        assertEquals(1L, count("SELECT COUNT(*) FROM APP_CONTENT_ENTRY WHERE CONTENT_KEY = 'httpMethod'"))
        // Hidden N is the default, not an edit: that row still goes.
        sql("UPDATE APP_CONTENT_ENTRY SET HIDDEN = 'N' WHERE CONTENT_KEY = 'httpMethod'")
        run(false)
        assertEquals(0L, count("SELECT COUNT(*) FROM APP_CONTENT_ENTRY WHERE CONTENT_KEY = 'httpMethod'"))
    }

    @Test
    void aDatabaseWithoutATableSaysSo() {
        sql("DROP TABLE APP_ROUTE_ANCHOR")
        Map out = run(true)
        assertEquals([], out.errors)
        assertTrue((out.messages as List<String>).contains("APP_ROUTE_ANCHOR: not in this database; nothing to do."), "${out.messages}")
    }
}
