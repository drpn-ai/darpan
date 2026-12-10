package darpan.migration

import darpan.facade.auth.support.MysqlLoginTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext
import org.moqui.jexl.script.ScriptBodyStore

import java.nio.file.Paths
import java.sql.Connection

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-466. SCRIPT_BODY_NULLABLE as prod runs it: Moqui on MySQL (mysql8 conf, Bitronix XA) with the
 * service called inside an active transaction, the way run#Migration calls it (the XA lesson of ACK_NOTE_NULLABLE, 3.5.1).
 * Then an insight saved the new way (its text in a
 * versioned dbresource file, its column empty), 6,000 characters long, which a database made before cannot hold.
 * Opt-in: `./gradlew :runtime:component:darpan:mysqlTest` with DARPAN_TEST_DB_* as in MysqlLoginTestSupport.
 */
@Tag("mysql")
class ScriptBodyNullableMoquiMysqlTests {

    static ExecutionContext ec
    static final String SVC = "migration.MigrationServices.migrate#ScriptBodyNullable"

    @BeforeAll
    static void setup() {
        ec = MysqlLoginTestSupport.initMoqui(Paths.get(System.getProperty("user.dir")).parent.parent.parent, "script-body-nullable")
        // Moqui creates the column nullable from today's entity; a database made before has it NOT NULL, VARCHAR(4095) as prod.
        ec.entity.find(ScriptBodyNullable.ENTITY).disableAuthz().count()
        withConnection { Connection c ->
            c.createStatement().execute("DELETE FROM ${table()} WHERE ${column()} IS NULL")
            c.createStatement().execute("ALTER TABLE ${table()} MODIFY ${column()} VARCHAR(4095) NOT NULL")
        }
    }

    @AfterAll
    static void teardown() {
        MysqlLoginTestSupport.cleanupMoqui(ec)
    }

    @Test
    void theServiceInsideATransactionMakesTheColumnNullableOnceAndALongInsightFits() {
        assertEquals("NO", nullable(), "starts NOT NULL, as a database made before has it")

        Map dry = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: true]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals("Would run: ALTER TABLE ${table()} MODIFY ${column()} VARCHAR(4095) NULL".toString(), (dry.messages as List)[0])
        assertEquals("NO", nullable(), "a dry run changes nothing")

        Map ran = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: false]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue(ran.ok as boolean, ran.toString())
        assertEquals("YES", nullable(), "nullable after the run")

        Map again = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: false]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue((again.messages as List)[0].toString().contains("already allows no value"), again.toString())

        // The row DAR-BE-466 writes: the text in its file (LONGBLOB on MySQL), the column empty, past the old 4,095 cap.
        String body = ("var n = 0;\n" + ("n = n + 1; // padding the insight well past the old column's 4,095 characters\n" * 80)) + "n"
        assertTrue(body.length() > 6_000)
        inTransaction {
            ec.artifactExecution.disableAuthz()
            try {
                // MySQL enforces the tenant's foreign key, which the H2 smoke database may not
                ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: "SBN_MYSQL_TENANT", description: "SBN_MYSQL_TENANT"]).createOrUpdate()
                ec.entity.makeValue(ScriptBodyNullable.ENTITY).setAll([userScriptId: "SBN_MYSQL_LONG", companyUserGroupId: "SBN_MYSQL_TENANT",
                        scriptName: "Long", scriptProfile: "QUERY", isActive: "Y", scriptBody: null,
                        scriptLocation: ScriptBodyStore.write(ec, "SBN_MYSQL_LONG", body)]).createOrUpdate()
            } finally {
                ec.artifactExecution.enableAuthz()
            }
            return [:]
        }
        def saved = ec.entity.find(ScriptBodyNullable.ENTITY).condition("userScriptId", "SBN_MYSQL_LONG").disableAuthz().useCache(false).one()
        assertNotNull(saved)
        assertEquals(body, ScriptBodyStore.read(ec, saved))
        ScriptBodyStore.delete(ec, saved)
        ec.artifactExecution.disableAuthz()
        saved.delete()
        ec.entity.find("moqui.security.UserGroup").condition("userGroupId", "SBN_MYSQL_TENANT").deleteAll()
        ec.artifactExecution.enableAuthz()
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

    private static String table() { ec.entity.getEntityDefinition(ScriptBodyNullable.ENTITY).getFullTableName() }

    private static String column() { ec.entity.getEntityDefinition(ScriptBodyNullable.ENTITY).getColumnName(ScriptBodyNullable.FIELD) }

    private static String nullable() {
        String out = null
        withConnection { Connection c ->
            def ps = c.prepareStatement("""SELECT IS_NULLABLE FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?""")
            ps.setString(1, table())
            ps.setString(2, column())
            def rs = ps.executeQuery()
            out = rs.next() ? rs.getString(1) : null
        }
        return out
    }

    /** A connection outside any transaction (DDL and information_schema reads). */
    private static void withConnection(Closure work) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection c = ec.entity.getConnection(ec.entity.getEntityGroupName(ScriptBodyNullable.ENTITY))
            try { work.call(c) } finally { c.close() }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }
}
