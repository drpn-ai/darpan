package darpan.migration

import darpan.facade.auth.support.MysqlLoginTestSupport
import darpan.reconciliation.core.RunCounts
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext
import org.moqui.impl.entity.EntityFacadeImpl

import java.nio.file.Paths
import java.sql.Connection

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-404: the counts record's six columns arrive on an existing MySQL ReconciliationRunResult table through Moqui's
 * add-missing, nullable, and a run stored before them reads RunCounts' computed fallback (no backfill, Aditi 2026-11-29).
 */
@Tag("mysql")
class RunCountsColumnsMoquiMysqlTests {
    static final String ENTITY = "darpan.reconciliation.ReconciliationRunResult"
    static final List<String> COLUMNS = ["ruleDifferenceCount", "duplicateDifferenceCount", "hiddenMissingInFile1Count",
                                         "hiddenMissingInFile2Count", "hiddenRuleCount", "hiddenDuplicateCount"].asImmutable()

    static ExecutionContext ec

    @BeforeAll
    static void setup() {
        ec = MysqlLoginTestSupport.initMoqui(Paths.get(System.getProperty("user.dir")).parent.parent.parent, "run-counts-columns")
    }

    @AfterAll
    static void teardown() {
        MysqlLoginTestSupport.cleanupMoqui(ec)
    }

    @Test
    void anOldRunTableGetsTheCountColumnsNullableAndAnOldRowReadsTheFallback() {
        def ed = ((EntityFacadeImpl) ec.entity).getEntityDefinition(ENTITY)
        String table = ed.getFullTableName()
        ec.entity.find(ENTITY).disableAuthz().count()   // the table exists, as on every live database
        String id = ed.getColumnName("reconciliationRunResultId")
        withConnection { Connection con ->
            COLUMNS.each { String f ->
                if (columnNullable(con, table, ed.getColumnName(f)) != null) con.createStatement().execute("ALTER TABLE ${table} DROP COLUMN ${ed.getColumnName(f)}")
            }
            con.createStatement().execute("DELETE FROM ${table} WHERE ${id} = 'COUNTS_COLS_OLD'")
            con.createStatement().execute("INSERT INTO ${table} (${id}, ${ed.getColumnName('differenceCount')}, " +
                    "${ed.getColumnName('onlyInFile1Count')}, ${ed.getColumnName('onlyInFile2Count')}) VALUES ('COUNTS_COLS_OLD', 10, 3, 2)")
        }

        // Add-missing as a deploy runs it: at startup (the test datasource leaves runtime add-missing off, so
        // forceCheckTableRuntime alone adds nothing; it only forgets that this table was checked).
        def meta = ((EntityFacadeImpl) ec.entity).getEntityDbMeta()
        meta.forceCheckTableRuntime(ed)
        meta.checkTableStartup(ed)

        withConnection { Connection con ->
            COLUMNS.each { String f -> assertEquals("YES", columnNullable(con, table, ed.getColumnName(f)), f) }
        }
        def old = ec.entity.find(ENTITY).condition("reconciliationRunResultId", "COUNTS_COLS_OLD").disableAuthz().useCache(false).one()
        COLUMNS.each { String f -> assertEquals(null, old.get(f), "${f} on a run from before the record") }
        // no stored rule or duplicate count and no summary: the duplicates are what the total holds beyond the missing ones
        assertEquals(RunCounts.of(true, 2, 3, 0, 5), RunCounts.ofStored(old.getMap(), null))
        // the record written to the row round-trips
        RunCounts written = RunCounts.of(true, 2, 3, 4, 1).hide([RULE: 2, DUPLICATE_IN_FILE_1: 1])
        old.setAll(written.toRunRowFields())
        old.update()
        def reread = ec.entity.find(ENTITY).condition("reconciliationRunResultId", "COUNTS_COLS_OLD").disableAuthz().useCache(false).one()
        assertEquals(written, RunCounts.ofStored(reread.getMap(), null))
        reread.delete()
    }

    private static String columnNullable(Connection c, String table, String column) {
        def ps = c.prepareStatement("""SELECT IS_NULLABLE FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?""")
        ps.setString(1, table)
        ps.setString(2, column)
        def rs = ps.executeQuery()
        return rs.next() ? rs.getString(1) : null
    }

    /** A connection outside any transaction (DDL and information_schema reads). */
    private static void withConnection(Closure work) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection c = ec.entity.getConnection(ec.entity.getEntityGroupName(ENTITY))
            try { work.call(c) } finally { c.close() }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }
}
