package darpan.migration

import darpan.facade.auth.support.MysqlLoginTestSupport
import darpan.facade.common.DataManagerSupport
import darpan.facade.reconciliation.ReconciliationOutputSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext
import org.moqui.impl.entity.EntityFacadeImpl

import java.nio.file.Paths
import java.sql.Connection

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-385: resultRemovedDate arrives on an existing MySQL ReconciliationRunResult table through Moqui's add-missing,
 * nullable; RUN_RESULT_REMOVED_FILES marks only the rows whose result file is gone, inside the caller's (Bitronix XA)
 * transaction as run#PendingMigrations runs it, and a second run marks nothing; the purge's mark and the list's query
 * (IS NULL, IS NOT NULL OR IN, newest first, paged) run on MySQL; its report tells a present RECRES_TENANT_CREATED from a
 * missing one.
 */
@Tag("mysql")
class RunResultRemovedFilesMoquiMysqlTests {
    static final String ENTITY = "darpan.reconciliation.ReconciliationRunResult"
    static final String GONE = "reconciliation-runs/RS_BE385/20261101-000000000/RS_BE385_gone_result.json"
    static final String HERE = "reconciliation-runs/RS_BE385/20261208-000000000/RS_BE385_here_result.json"
    static final String PURGED = "reconciliation-runs/RS_BE385/20261120-000000000/RS_BE385_purged_result.json"
    static final List<String> IDS = ["BE385_GONE", "BE385_HERE", "BE385_PURGED"].asImmutable()

    static ExecutionContext ec

    @BeforeAll
    static void setup() {
        ec = MysqlLoginTestSupport.initMoqui(Paths.get(System.getProperty("user.dir")).parent.parent.parent, "run-result-removed-files")
    }

    @AfterAll
    static void teardown() {
        if (ec != null) {
            // The column back first (a failed run may have left it dropped), then the rows: the test database is shared.
            def ed = ((EntityFacadeImpl) ec.entity).getEntityDefinition(ENTITY)
            def meta = ((EntityFacadeImpl) ec.entity).getEntityDbMeta()
            meta.forceCheckTableRuntime(ed)
            meta.checkTableStartup(ed)
            meta.createIndexes(ed, true, null)   // only the missing ones: the index test drops RECRES_TENANT_CREATED
            withConnection { Connection con ->
                con.createStatement().execute("DELETE FROM ${ed.getFullTableName()} WHERE ${ed.getColumnName('reconciliationRunResultId')} " +
                        "IN ('BE385_GONE', 'BE385_HERE', 'BE385_PURGED')")
            }
            DataManagerSupport.resolveDataManagerFile(ec, HERE, false)?.delete()
        }
        MysqlLoginTestSupport.cleanupMoqui(ec)
    }

    @Test
    void theColumnArrivesNullableAndTheMigrationMarksOnlyGoneFiles() {
        def ed = ((EntityFacadeImpl) ec.entity).getEntityDefinition(ENTITY)
        String table = ed.getFullTableName()
        String id = ed.getColumnName("reconciliationRunResultId")
        String path = ed.getColumnName("resultDataManagerPath")
        ec.entity.find(ENTITY).disableAuthz().count()   // the table exists, as on every live database
        withConnection { Connection con ->
            String removed = ed.getColumnName("resultRemovedDate")
            if (columnNullable(con, table, removed) != null) con.createStatement().execute("ALTER TABLE ${table} DROP COLUMN ${removed}")
            con.createStatement().execute("DELETE FROM ${table} WHERE ${id} IN ('BE385_GONE', 'BE385_HERE', 'BE385_PURGED')")
            [[IDS[0], GONE], [IDS[1], HERE], [IDS[2], PURGED]].each { List<String> r ->
                // No status: the test database has no run-status enumerations (a FK), and only a live status is left alone.
                con.createStatement().execute("INSERT INTO ${table} (${id}, ${path}) VALUES ('${r[0]}', '${r[1]}')")
            }
        }
        File here = DataManagerSupport.resolveDataManagerFile(ec, HERE, true)
        here.text = "{}"

        // Add-missing as a deploy runs it, at startup.
        def meta = ((EntityFacadeImpl) ec.entity).getEntityDbMeta()
        meta.forceCheckTableRuntime(ed)
        meta.checkTableStartup(ed)
        withConnection { Connection con -> assertEquals("YES", columnNullable(con, table, ed.getColumnName("resultRemovedDate"))) }

        // The purge's mark: the global IN on the text-long path column.
        boolean began = ec.transaction.begin(60)
        try {
            assertEquals(1L, ReconciliationOutputSupport.markResultsRemoved(ec, [PURGED], null))
            ec.transaction.commit(began)
        } catch (Throwable t) { ec.transaction.rollback(began, "mark failed", t); throw t }

        Map dry = migrate(true)
        assertEquals(1, dry.rowsUpdated)
        assertNull(row(IDS[0]).resultRemovedDate, "the dry run changes nothing")

        Map ran = migrate(false)
        assertEquals(1, ran.rowsUpdated)
        assertNotNull(row(IDS[0]).resultRemovedDate)
        assertNull(row(IDS[1]).resultRemovedDate, "a file that is there stays listed")
        assertNotNull(row(IDS[2]).resultRemovedDate)
        assertEquals(0, migrate(false).rowsUpdated, "a second run marks nothing")

        // The report reads the list's index through JDBC metadata, inside the migration's transaction.
        String present = "Index RECRES_TENANT_CREATED (companyUserGroupId, createdDate): present"
        assertTrue(dry.messages.contains(present), "${dry.messages}")
        withConnection { Connection con -> con.createStatement().execute("DROP INDEX RECRES_TENANT_CREATED ON ${table}") }
        try {
            assertTrue(migrate(true).messages.any { it.startsWith("Index RECRES_TENANT_CREATED (companyUserGroupId, createdDate): MISSING") },
                    "a table built before the index is reported")
        } finally {
            meta.createIndexes(ed, true, null)
        }
        assertTrue(migrate(true).messages.contains(present))

        // The list's query is valid SQL on MySQL (no active tenant here: the sentinel tenant, so no row).
        assertEquals(0L, ReconciliationOutputSupport.listedRunRowsFinder(ec, "RS_BE385").count())
        assertEquals([], ReconciliationOutputSupport.listedRunRowsFinder(ec, null)
                .orderBy("-createdDate").orderBy("-reconciliationRunResultId").offset(0).limit(25).list())
    }

    /** As run#PendingMigrations runs a migration: inside a transaction. */
    private static Map migrate(boolean dryRun) {
        boolean began = ec.transaction.begin(60)
        try {
            Map out = ec.service.sync().name("migration.MigrationServices.migrate#RunResultRemovedFiles")
                    .parameters([dryRun: dryRun]).disableAuthz().call()
            ec.transaction.commit(began)
            return out
        } catch (Throwable t) {
            ec.transaction.rollback(began, "migration failed", t)
            throw t
        }
    }

    private static def row(String rowId) {
        return ec.entity.find(ENTITY).condition("reconciliationRunResultId", rowId).disableAuthz().useCache(false).one()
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
