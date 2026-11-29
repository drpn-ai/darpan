package darpan.migration

import darpan.facade.auth.support.MysqlLoginTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext
import org.moqui.impl.entity.EntityFacadeImpl

import java.nio.file.Paths
import java.sql.Connection
import java.sql.SQLIntegrityConstraintViolationException

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-402. EXACT_RECORD_KEYS and text-medium-exact as prod runs them: Moqui on MySQL (mysql8 conf, Bitronix XA), the
 * migration called inside an active transaction the way run#Migration calls it (MySQL refuses DDL on a connection enlisted in
 * an XA transaction, prod 3.5.1). Each test makes its own starting state, since the database persists between runs:
 * <ul>
 *   <li>an old database (both columns utf8_general_ci) merges keys differing only by case or trailing space, refusing the
 *       second spelling as a duplicate (the pulse's lost 500-key chunk); after the migration each spelling is its own row,
 *       and a lookup that asks to ignore case still finds both cases;</li>
 *   <li>a table Moqui creates now is exact from the start: the field type keeps its own collation (the fork's
 *       EntityDbMeta.columnCharsetClause), so the CREATE TABLE has one COLLATE and the migration has nothing to do.</li>
 * </ul>
 * Opt-in: `./gradlew :runtime:component:darpan:mysqlTest` with DARPAN_TEST_DB_* as in MysqlLoginTestSupport.
 */
@Tag("mysql")
class ExactRecordKeysMoquiMysqlTests {

    static ExecutionContext ec
    static final String SVC = "migration.MigrationServices.migrate#ExactRecordKeys"
    static final String PAIR = "SP402"

    static final Map<String, String> TABLES = ["darpan.audit.AuditFinding": "AUDIT_FINDING", "darpan.pulse.SyncPulsePresentKey": "SYNC_PULSE_PRESENT_KEY"]

    @BeforeAll
    static void setup() {
        ec = MysqlLoginTestSupport.initMoqui(Paths.get(System.getProperty("user.dir")).parent.parent.parent, "exact-record-keys")
    }

    /** Either test may run first and one drops a table: each starts with both tables there. */
    @BeforeEach
    void bothTablesExist() {
        TABLES.each { String entityName, String table -> if (!tableExists(table)) createThroughMoqui(entityName) }
    }

    @AfterAll
    static void teardown() {
        if (ec != null) withConnection { Connection c -> clean(c) }
        MysqlLoginTestSupport.cleanupMoqui(ec)
    }

    @Test
    void anOldDatabaseMergesSpellingsAndTheMigrationInsideATransactionKeepsThemApart() {
        withConnection { Connection c ->
            clean(c)
            sql(c, "ALTER TABLE AUDIT_FINDING MODIFY COLUMN RECORD_KEY VARCHAR(255) CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL")
            sql(c, "ALTER TABLE SYNC_PULSE_PRESENT_KEY MODIFY COLUMN RECORD_KEY VARCHAR(255) CHARACTER SET utf8 COLLATE utf8_general_ci NOT NULL")
            sql(c, "SET FOREIGN_KEY_CHECKS = 0")   // this connection only: the rows need no tenant, check or pair
            finding(c, "F-402-1", "SO1")
            presentKey(c, "abc")
            assertThrows(SQLIntegrityConstraintViolationException) { finding(c, "F-402-2", "so1") }
            assertThrows(SQLIntegrityConstraintViolationException) { finding(c, "F-402-3", "SO1 ") }
            assertThrows(SQLIntegrityConstraintViolationException, { presentKey(c, "ABC") }, "the pulse's chunk dies here today")
            assertThrows(SQLIntegrityConstraintViolationException) { presentKey(c, "abc ") }
        }

        // MySQL 8.0.30+ reports the conf's utf8 / utf8_general_ci as utf8mb3_general_ci
        String before = collation("AUDIT_FINDING")
        assertEquals(["utf8mb3_general_ci", "utf8mb3_general_ci"], [before, collation("SYNC_PULSE_PRESENT_KEY")])
        long rows = 0L   // the test database persists: other classes' findings are in the table too
        withConnection { Connection c -> c.createStatement().withCloseable { def rs = it.executeQuery("SELECT COUNT(*) FROM AUDIT_FINDING"); rs.next(); rows = rs.getLong(1) } }
        Map dry = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: true]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        List<String> dryWords = dry.messages as List<String>
        assertTrue(dryWords.any { it.startsWith("AUDIT_FINDING.RECORD_KEY: would run ALTER TABLE AUDIT_FINDING MODIFY COLUMN RECORD_KEY " +
                "varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL, ALGORITHM=COPY, LOCK=SHARED (${rows} row(s), ") }, "${dryWords}")
        assertTrue(dryWords.every { it.contains("0 group(s) one key today and two exactly") && it.contains("0 key(s) ending in a space") &&
                it.contains("${before} -> utf8mb4_0900_bin") && it.contains("writes to it wait until the copy ends") }, "${dryWords}")
        assertEquals(before, collation("AUDIT_FINDING"), "a dry run changes nothing")

        Map ran = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: false]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue(ran.ok as boolean, ran.toString())
        assertEquals(2, ran.rowsUpdated, "${ran.messages}")
        assertEquals(["utf8mb4_0900_bin", "utf8mb4_0900_bin"], [collation("AUDIT_FINDING"), collation("SYNC_PULSE_PRESENT_KEY")])

        withConnection { Connection c ->
            sql(c, "SET FOREIGN_KEY_CHECKS = 0")
            finding(c, "F-402-2", "so1")
            finding(c, "F-402-3", "SO1 ")
            presentKey(c, "ABC")
            presentKey(c, "abc ")
        }
        def findings = { -> ec.entity.find("darpan.audit.AuditFinding").disableAuthz().condition("findingId", "like", "F-402-%") }
        assertEquals(["F-402-2"], findings().condition("recordKey", "so1").list()*.findingId, "the key itself compares exactly")
        def anyCase = ec.entity.conditionFactory.makeCondition("recordKey", org.moqui.entity.EntityCondition.IN, ["so1"]).ignoreCase()
        assertEquals(["F-402-1", "F-402-2"], findings().condition(anyCase).orderBy("findingId").list()*.findingId,
                "the lookup's ignoreCase finds both cases; a trailing space is still another key")
        assertEquals(3L, ec.entity.find("darpan.pulse.SyncPulsePresentKey").disableAuthz().condition("syncPairId", PAIR).count())

        Map again = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: false]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(0, again.rowsUpdated, "${again.messages}")
        assertTrue((again.messages as List<String>).every { it.endsWith("already utf8mb4_0900_bin; nothing to do.") }, "${again.messages}")
    }

    @Test
    void aTableMoquiCreatesNowIsExactFromTheStart() {
        withConnection { Connection c -> sql(c, "DROP TABLE IF EXISTS SYNC_PULSE_PRESENT_KEY") }
        createThroughMoqui("darpan.pulse.SyncPulsePresentKey")
        assertEquals("utf8mb4_0900_bin", collation("SYNC_PULSE_PRESENT_KEY"))

        Map dry = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: true]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue((dry.messages as List<String>).contains("SYNC_PULSE_PRESENT_KEY.RECORD_KEY: already utf8mb4_0900_bin; nothing to do."),
                "${dry.messages}")
    }

    private static void finding(Connection c, String id, String key) {
        c.prepareStatement("INSERT INTO AUDIT_FINDING (FINDING_ID, COMPANY_USER_GROUP_ID, STATEMENT_ID, CHECK_ID, RECORD_KEY, PERIOD, " +
                "STATE_ENUM_ID, HEADLINE, FIRST_FOUND_DATE, LAST_SEEN_DATE) VALUES (?, 'T402', 'ST402', 'CK402', ?, '2026-11', 'AUDFS_OPEN', " +
                "'h', '2026-11-29', '2026-11-29')").withCloseable { it.setString(1, id); it.setString(2, key); it.executeUpdate() }
    }

    private static void presentKey(Connection c, String key) {
        c.prepareStatement("INSERT INTO SYNC_PULSE_PRESENT_KEY (SYNC_PAIR_ID, RECORD_KEY, COMPANY_USER_GROUP_ID, SOURCE_CREATED_STAMP) " +
                "VALUES ('${PAIR}', ?, 'T402', NOW())").withCloseable { it.setString(1, key); it.executeUpdate() }
    }

    private static void clean(Connection c) {
        sql(c, "DELETE FROM AUDIT_FINDING WHERE FINDING_ID LIKE 'F-402-%'")
        sql(c, "DELETE FROM SYNC_PULSE_PRESENT_KEY WHERE SYNC_PAIR_ID = '${PAIR}'")
    }

    /**
     * The CREATE TABLE Moqui runs at startup (entity_add_missing_startup; runtime add-missing is off, so a find never creates
     * a table): the table with its column types and charset clauses, then its indexes and foreign keys.
     */
    private static void createThroughMoqui(String entityName) {
        EntityFacadeImpl efi = (EntityFacadeImpl) ec.entity
        def ed = efi.getEntityDefinition(entityName)
        def meta = efi.getEntityDbMeta()
        meta.createTable(ed, null)
        meta.createIndexes(ed, false, null)
        meta.createForeignKeys(ed, false, null, null)
    }

    private static boolean tableExists(String table) {
        boolean found = false
        withConnection { Connection c ->
            c.prepareStatement("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?").withCloseable {
                it.setString(1, table)
                def rs = it.executeQuery(); rs.next(); found = rs.getLong(1) > 0
            }
        }
        return found
    }

    private static String collation(String table) {
        String found = null
        withConnection { Connection c -> found = ExactRecordKeys.columnInfo(c, table, "RECORD_KEY").collation }
        return found
    }

    /** As run#Migration: the service runs inside a transaction the caller began. */
    private static Map inTransaction(Closure<Map> work) {
        boolean began = ec.transaction.begin(null)
        try {
            Map out = work.call()
            ec.transaction.commit(began)
            return out
        } catch (Throwable t) {
            ec.transaction.rollback(began, "test", t)
            throw t
        }
    }

    private static void sql(Connection c, String statement) { c.createStatement().withCloseable { it.execute(statement) } }

    /** A connection outside any transaction (DDL, raw rows, metadata reads). */
    private static void withConnection(Closure work) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection c = ec.entity.getConnection(ec.entity.getEntityGroupName(ExactRecordKeys.GROUP_ENTITY))
            try { work.call(c) } finally { c.close() }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }
}
