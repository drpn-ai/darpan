package darpan.migration

import darpan.facade.auth.support.MysqlLoginTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext

import java.nio.file.Paths

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029. RETIRED_SEED_ROWS as prod runs it: Moqui on MySQL (mysql8 conf, Bitronix XA) with the service called inside an
 * active transaction, the way run#Migration calls it. Setup writes retired rows as a database that loaded the old seed has
 * them, with the app's seed mark moved on; one retired enum is still named by a stored row (another enum's parent, a
 * relationship the live model declares), so it is kept. Opt-in: `./gradlew :runtime:component:darpan:mysqlTest` with
 * DARPAN_TEST_DB_* as in MysqlLoginTestSupport. The database persists between runs, so setup makes its own starting state.
 */
@Tag("mysql")
class RetiredSeedRowsMoquiMysqlTests {

    static ExecutionContext ec
    static final String SVC = "migration.MigrationServices.migrate#RetiredSeedRows"
    static final String OLD_MARK = "S06_OLD_MARK"
    static final String NEW_MARK = "S06_NEW_MARK"
    static final String CHILD_ENUM = "S06_TEST_CHILD_OF_KEEP"
    static String priorMark

    @BeforeAll
    static void setup() {
        ec = MysqlLoginTestSupport.initMoqui(Paths.get(System.getProperty("user.dir")).parent.parent.parent, "retired-seed-rows")
        inTransaction {
            priorMark = ec.entity.find("darpan.content.AppContentSeed").condition("seedId", "CURRENT").disableAuthz().one()?.getString("seedMark")
            save("darpan.content.AppContentSeed", [seedId: "CURRENT", seedMark: NEW_MARK])
            save("moqui.basic.EnumerationType", [enumTypeId: "AutomationRelWindow", description: "test"])
            save("moqui.basic.EnumerationType", [enumTypeId: "CheckDecisionStage", description: "test"])
            save("moqui.basic.Enumeration", [enumId: "AUT_WIN_STATE", enumTypeId: "AutomationRelWindow", description: "State based"])
            save("moqui.basic.Enumeration", [enumId: "CDS_KEEP_FILE_1", enumTypeId: "CheckDecisionStage", description: "Keep, file 1"])
            save("moqui.basic.Enumeration", [enumId: "CDS_KEEP_FILE_2", enumTypeId: "CheckDecisionStage", description: "Keep, file 2"])
            save("moqui.basic.Enumeration", [enumId: CHILD_ENUM, enumTypeId: "CheckDecisionStage", parentEnumId: "CDS_KEEP_FILE_2", description: "test"])
            save("darpan.migration.DarpanMigration", [migrationId: "STATEMENT_LINK_EXPECTED", componentName: "darpan", sequenceNum: 999,
                    serviceName: "migration.MigrationServices.migrate#StatementLinkExpected"])
            save("darpan.content.AppRoute", [routeName: "roadmap-reconciliation", routePath: "/roadmap/reconciliation", seedMark: OLD_MARK])
            save("darpan.content.AppRouteAnchor", [routeName: "settings-oms", anchorTestId: "settings-create-action", seedMark: OLD_MARK])
            save("darpan.content.AppContentEntry", [contentKind: "MASCOT_GLOSSARY", contentKey: "httpMethod", source: "SEED", seedMark: OLD_MARK,
                    defaultTitle: "HTTP method", title: null, body: null, aliases: null])
        }
    }

    @AfterAll
    static void teardown() {
        if (ec != null) inTransaction {
            ec.entity.find("moqui.basic.Enumeration").condition("enumId", CHILD_ENUM).disableAuthz().deleteAll()
            if (priorMark) save("darpan.content.AppContentSeed", [seedId: "CURRENT", seedMark: priorMark])
            else ec.entity.find("darpan.content.AppContentSeed").condition("seedId", "CURRENT").disableAuthz().deleteAll()
        }
        MysqlLoginTestSupport.cleanupMoqui(ec)
    }

    @Test
    void theTablesItNamesAreTheModelsTables() {
        RetiredSeedRows.ENTITIES.each { String table, String entity ->
            assertEquals(table, (ec.entity.getEntityDefinition(entity).getTableName() as String).toUpperCase(), entity)
        }
        Map<String, List<Map>> refs = RetiredSeedRows.referrers(ec)
        assertTrue(refs.ENUMERATION.any { it.table == "RECONCILIATION_AUTOMATION" && it.columns == [RELATIVE_WINDOW_TYPE_ENUM_ID: "ENUM_ID"] },
                "the automation's window enum is a declared referrer: ${refs.ENUMERATION}")
        assertTrue(refs.ENUMERATION.any { it.table == "CHECK_DECISION" && it.columns == [STAGE_ENUM_ID: "ENUM_ID"] }, "${refs.ENUMERATION}")
    }

    @Test
    void theServiceInsideATransactionDeletesTheRetiredRowsOnceAndKeepsAReferencedOne() {
        Map dry = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: true]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        List<String> dryWords = dry.messages as List<String>
        assertTrue(dryWords.contains("ENUMERATION AUT_WIN_STATE: would delete (${RetiredSeedRows.WHY_STATE_WINDOW}).".toString()), "${dryWords}")
        assertTrue(dryWords.contains("ENUMERATION CDS_KEEP_FILE_2: kept, still used by 1 row(s) of ENUMERATION (${CHILD_ENUM}).".toString()), "${dryWords}")
        assertTrue(dryWords.contains("APP_ROUTE roadmap-reconciliation: would delete (${RetiredSeedRows.WHY_ROADMAP}).".toString()), "${dryWords}")
        assertTrue(dryWords.contains("DARPAN_MIGRATION STATEMENT_LINK_EXPECTED: would delete (${RetiredSeedRows.WHY_APPLIED}).".toString()), "${dryWords}")
        assertTrue(dryWords.any { it.startsWith("ENUMERATION: 3 retired row(s): 2 would delete, 1 kept") }, "${dryWords}")
        assertNotNull(find("moqui.basic.Enumeration", [enumId: "AUT_WIN_STATE"]), "a dry run deletes nothing")

        Map ran = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: false]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertTrue(ran.ok as boolean, ran.toString())
        assertTrue((ran.rowsUpdated as int) >= 6, "at least the six setup rows that are not kept: ${ran.messages}")
        assertNull(find("moqui.basic.Enumeration", [enumId: "AUT_WIN_STATE"]), "the cache was cleared and the row is gone")
        assertNull(find("moqui.basic.Enumeration", [enumId: "CDS_KEEP_FILE_1"]))
        assertNotNull(find("moqui.basic.Enumeration", [enumId: "CDS_KEEP_FILE_2"]), "a referenced enum stays")
        assertNull(find("darpan.migration.DarpanMigration", [migrationId: "STATEMENT_LINK_EXPECTED"]))
        assertNull(find("darpan.content.AppRoute", [routeName: "roadmap-reconciliation"]))
        assertNull(find("darpan.content.AppRouteAnchor", [routeName: "settings-oms", anchorTestId: "settings-create-action"]))
        assertNull(find("darpan.content.AppContentEntry", [contentKind: "MASCOT_GLOSSARY", contentKey: "httpMethod"]))

        Map again = inTransaction { ec.service.sync().name(SVC).parameters([dryRun: false]).call() }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(0, again.rowsUpdated, "a second run deletes nothing: ${again.messages}")
        assertTrue((again.messages as List<String>).contains("ENUMERATION CDS_KEEP_FILE_2: kept, still used by 1 row(s) of ENUMERATION (${CHILD_ENUM}).".toString()))
    }

    private static def find(String entity, Map key) {
        return ec.entity.find(entity).condition(key).useCache(true).disableAuthz().one()
    }

    private static void save(String entity, Map fields) {
        ec.entity.makeValue(entity).setAll(fields).createOrUpdate()
    }

    /** As run#Migration: the work runs inside a transaction the caller began. */
    private static Map inTransaction(Closure work) {
        boolean began = ec.transaction.begin(null)
        try {
            boolean wasDisabled = ec.artifactExecution.disableAuthz()
            Object out
            try { out = work.call() } finally { if (!wasDisabled) ec.artifactExecution.enableAuthz() }
            ec.transaction.commit(began)
            return out instanceof Map ? out as Map : null
        } catch (Throwable t) {
            ec.transaction.rollback(began, "test", t)
            throw t
        }
    }
}
