package darpan.config

import darpan.reconciliation.support.SharedMoqui
import darpan.admin.transfer.TransferSpecs
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.*
import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert

/**
 * DAR-BE-160 phase A. Automatic config versions. A committed write to any table a config version holds marks its tenant
 * pending, once per transaction, after the commit (a rolled-back save marks nothing). A minute job keeps a version for
 * each tenant quiet for 60 seconds, credited to whoever saved last, and writes none when nothing changed.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TenantConfigAutoVersionSmokeTests {

    private static final String SERVICES = "config.TenantConfigServices"
    private static final String VERSION = "darpan.config.TenantConfigVersion"
    private static final String PENDING = "darpan.config.TenantConfigPending"
    private static final String MINE = "KREWE"                // seedCompanyScope's tenant
    private static final String USER = "TEST_CUSTOMER_USER"   // and its editor
    private static final String OTHER = "TCA_OTHER"
    private static final String R2_ID = "${MINE}_R2".toString()
    private static final Timestamp T = Timestamp.valueOf("2026-10-30 10:00:00")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "tenant-config-auto-version")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            upsert(ec, "moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
            upsert(ec, "darpan.audit.Audit", [auditId: "${MINE}_MC".toString(), companyUserGroupId: MINE, auditCode: "month-close",
                    auditName: "Month close", periodEnumId: "AUDP_MONTH"])
            upsert(ec, "darpan.audit.AuditStatement", [statementId: R2_ID, companyUserGroupId: MINE, auditId: "${MINE}_MC".toString(),
                    statementCode: "R2", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 2L,
                    statementText: "Every invoice carries the Etail id.", isActive: "Y"])
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "${MINE}_INV".toString(), companyUserGroupId: MINE,
                    checkCode: "invoices-without-etail-id", label: "Invoices with no Etail id"])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: "${MINE}_INV".toString(), statementId: R2_ID,
                    companyUserGroupId: MINE, sequenceNum: 1L])
            upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: "TCA_QUERY", companyUserGroupId: MINE,
                    description: "Open credit memos", recordType: "creditmemo"])
        }
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void reset() {
        ec.message.clearErrors()
        settle()
        asSystem(ec) {
            ec.entity.find(VERSION).deleteAll()
            ec.entity.find(PENDING).deleteAll()
        }
    }

    @Test
    void aCommittedSaveMarksItsTenantPending() {
        inTransaction { setR2Text("Saved once.") }
        Map pending = waitForPending(MINE)
        assertNotNull(pending, "the save marked KREWE")
        assertEquals(USER, pending.lastChangedByUserId)
        assertEquals(1L, pending.changeCount as Long)
        assertNull(pendingOf(OTHER), "only the tenant that saved")
    }

    @Test
    void aRolledBackSaveMarksNothing() {
        assertThrows(RuntimeException) {
            inTransaction {
                setR2Text("Never committed.")
                throw new RuntimeException("the save fails")
            }
        }
        settle()
        assertNull(pendingOf(MINE))
    }

    @Test
    void oneSaveOfManyRowsCountsOnce() {
        inTransaction {
            setR2Text("Three rows, one save.")
            asSystem(ec) {
                ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "${MINE}_INV".toString()).one().set("label", "Invoices missing an Etail id").update()
                ec.entity.find("darpan.audit.Audit").condition("auditId", "${MINE}_MC".toString()).one().set("auditName", "Month-end close").update()
            }
        }
        Map pending = waitForPending(MINE)
        assertEquals(1L, pending.changeCount as Long, "one transaction, one mark")
    }

    // DAR-BE-318 final review I1: generate#PairFactType writes AuditCheck.pairFactTypeId on a replay; that is derived state, no config change.
    @Test
    void aReplayWritingAChecksPairFactTypeIdMarksNothingButARealEditStillDoes() {
        String checkId = "${MINE}_INV".toString()
        asSystem(ec) { ec.entity.find(PENDING).deleteAll() }
        try {
            inTransaction {
                asSystem(ec) { ec.entity.find("darpan.audit.AuditCheck").condition("checkId", checkId).one().set("pairFactTypeId", "TCA_FACT_1").update() }
            }
            settle()
            assertNull(pendingOf(MINE), "the first replay's pair fact type id is no config change")
            assertEquals("TCA_FACT_1", asSystem(ec) { ec.entity.find("darpan.audit.AuditCheck").condition("checkId", checkId).useCache(false).one().pairFactTypeId })

            inTransaction {
                asSystem(ec) { ec.entity.find("darpan.audit.AuditCheck").condition("checkId", checkId).one().setAll([pairFactTypeId: "TCA_FACT_2", label: "Invoices with no Etail id"]).update() }
            }
            assertNotNull(waitForPending(MINE), "a real edit beside it still marks the tenant")
        } finally {
            settle()
            asSystem(ec) {
                ec.entity.find("darpan.audit.AuditCheck").condition("checkId", checkId).one().setAll([pairFactTypeId: null, label: "Invoices missing an Etail id"]).update()
                ec.entity.find(PENDING).deleteAll()
            }
        }
    }

    // DAR-BE-237: a script or deployment save is a config change; a deployment's run (when it ran, how, when next) is not.
    @Test
    void aScriptSaveMarksItsTenantAndADeploymentRunDoesNot() {
        try {
            inTransaction {
                asSystem(ec) {
                    upsert(ec, "darpan.reconciliation.TenantChatSpace", [chatSpaceId: "TCA_SPACE", companyUserGroupId: MINE, spaceName: "Digest",
                            isActive: "Y"])
                    upsert(ec, "jexl.script.UserScript", [userScriptId: "TCA_SCRIPT", companyUserGroupId: MINE, scriptName: "Digest",
                            scriptProfile: "QUERY", scriptBody: "'hello'", isActive: "Y"])
                    upsert(ec, "jexl.script.UserScriptDeployment", [scriptDeploymentId: "TCA_DEPLOY", companyUserGroupId: MINE, userScriptId: "TCA_SCRIPT",
                            cronExpression: "0 0 9 * * ?", timeZone: "UTC", ownerUserId: ec.user.userId, isActive: "Y"])
                    upsert(ec, "jexl.script.UserScriptDeploymentDelivery", [scriptDeploymentId: "TCA_DEPLOY", deliverySeqId: "01",
                            deliveryServiceName: "query.QueryHostServices.deliver#QueryChat", parametersJson: '{"chatSpaceId":"TCA_SPACE"}', isActive: "Y"])
                }
            }
            assertNotNull(waitForPending(MINE), "saving a script marks its tenant")
            assertEquals(1L, call("snapshot#PendingTenantConfigs", [nowStamp: new Timestamp(System.currentTimeMillis() + 61_000L)])
                    .outcomes.count { it.tenant == MINE && it.outcome == "VERSIONED" })
            Map pack = TenantConfigVersionSupport.currentPack(ec, MINE)
            assertEquals(["Digest"], (pack.scripts as List<Map>)*.fields*.scriptName, "the version holds the script")

            asSystem(ec) { ec.entity.find(PENDING).deleteAll() }
            inTransaction {
                asSystem(ec) {
                    ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", "TCA_DEPLOY").one()
                            .setAll([lastRunDate: T, lastRunStatus: "SENT", lastRunMessage: "posted", nextRunDate: T,
                                     lastAuditRunStamp: "2026-12-02|2026-12"]).update()   // DAR-BE-449: an after-audit fire too
                    ec.entity.find("jexl.script.UserScriptDeploymentDelivery").condition([scriptDeploymentId: "TCA_DEPLOY", deliverySeqId: "01"]).one()
                            .setAll([lastOutcome: "SENT", lastMessage: "posted"]).update()
                }
            }
            settle()
            assertNull(pendingOf(MINE), "a run of the deployment changes no config")
        } finally {
            settle()
            asSystem(ec) {
                ec.entity.find("jexl.script.UserScriptDeploymentDelivery").condition("scriptDeploymentId", "TCA_DEPLOY").deleteAll()
                ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", "TCA_DEPLOY").deleteAll()
                ec.entity.find("jexl.script.UserScript").condition("userScriptId", "TCA_SCRIPT").deleteAll()
                ec.entity.find("darpan.reconciliation.TenantChatSpace").condition("chatSpaceId", "TCA_SPACE").deleteAll()
            }
        }
    }

    // DAR-BE-348: a reason's own priority is tenant config like its statement.
    @Test
    void aReasonPriorityChangeMarksItsTenant() {
        asSystem(ec) {
            upsert(ec, "moqui.basic.Enumeration", [enumId: "TCA_PRIO_CONC", enumTypeId: "AuditCategory", enumCode: "TCA_PRIO_CONC",
                    description: "Tracker test cause"])
        }
        asSystem(ec) { ec.entity.find(PENDING).deleteAll() }
        try {
            inTransaction {
                asSystem(ec) {
                    upsert(ec, "darpan.audit.AuditReasonPriority", [reasonPriorityId: "TCA_RP1", statementId: R2_ID, companyUserGroupId: MINE,
                            conclusionEnumId: "TCA_PRIO_CONC", priorityEnumId: "AUDP_KNOWN"])
                }
            }
            assertNotNull(waitForPending(MINE), "a reason's priority marks the statement's tenant")
        } finally {
            settle()
            asSystem(ec) {
                ec.entity.find("darpan.audit.AuditReasonPriority").condition("reasonPriorityId", "TCA_RP1").deleteAll()
                ec.entity.find(PENDING).deleteAll()
            }
        }
    }

    @Test
    void aRowWithoutATenantColumnIsTracedToItsParent() {
        inTransaction {
            asSystem(ec) {
                upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField", [nsSuiteQlSourceQueryId: "TCA_QUERY",
                        recordFieldName: "amountUnapplied", sourceColumn: "amountunapplied"])
            }
        }
        assertNotNull(waitForPending(MINE), "a query column marks the query's tenant")
    }

    // Two saves of one tenant that commit together mark it from two worker threads at once. Each must count: before, both
    // found no row, both created one, and the second failed on the duplicate key and lost its change.
    @Test
    void savesThatCommitTogetherAllCount() {
        int n = 8
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1)
        List<Throwable> failures = Collections.synchronizedList([])
        List<String> errors = Collections.synchronizedList([])
        List<Thread> threads = (1..n).collect { int i ->
            Thread.start {
                ExecutionContext tec = ec.factory.getExecutionContext()
                try {
                    tec.artifactExecution.disableAuthz()
                    start.await()
                    darpan.config.TenantConfigPendingSupport.markPending(tec, OTHER, USER)
                    if (tec.message.hasError()) errors << tec.message.errorsString
                } catch (Throwable t) {
                    failures << t
                } finally {
                    tec.destroy()
                }
            }
        }
        start.countDown()
        threads*.join(30_000L)
        assertTrue(failures.isEmpty(), "no mark may fail: ${failures*.toString()}")
        assertTrue(errors.isEmpty(), "no mark may report an error: ${errors}")
        assertEquals(n as Long, pendingOf(OTHER)?.changeCount as Long, "every save is counted")
    }

    @Test
    void theJobWaitsUntilTheTenantIsQuiet() {
        markPending(MINE, T)
        Map early = call("snapshot#PendingTenantConfigs", [nowStamp: new Timestamp(T.time + 30_000L)])
        assertEquals("NOT_QUIET", outcomeOf(early, MINE))
        assertEquals(0L, versionCount())
        assertNotNull(pendingOf(MINE))

        Map quiet = call("snapshot#PendingTenantConfigs", [nowStamp: new Timestamp(T.time + 61_000L)])
        assertEquals("VERSIONED", outcomeOf(quiet, MINE))
        def version = asSystem(ec) { ec.entity.find(VERSION).condition("companyUserGroupId", MINE).one() }
        assertEquals("SETTINGS_SAVE", version.changeSource)
        assertEquals(USER, version.createdByUserId, "credited to whoever saved last")
        assertNull(pendingOf(MINE), "done")
    }

    @Test
    void aSaveThatChangedNothingWritesNoVersion() {
        Map first = TenantConfigVersionSupport.snapshot(ec, MINE, "baseline")
        assertNotNull(first, ec.message.errorsString)
        markPending(MINE, T)
        Map out = call("snapshot#PendingTenantConfigs", [nowStamp: new Timestamp(T.time + 61_000L)])
        assertEquals("UNCHANGED", outcomeOf(out, MINE))
        assertEquals(1L, versionCount())
        assertNull(pendingOf(MINE))
    }

    @Test
    void aTenantThatFailsBacksOffAndSaysWhy() {
        markPending("TCA_NO_SUCH_TENANT", T)
        Map out = call("snapshot#PendingTenantConfigs", [nowStamp: new Timestamp(T.time + 61_000L)])
        assertEquals("FAILED", outcomeOf(out, "TCA_NO_SUCH_TENANT"))
        Map pending = pendingOf("TCA_NO_SUCH_TENANT")
        assertNotNull(pending, "kept, to try again")
        assertTrue((pending.lastErrorText as String).contains("not found"), pending.lastErrorText as String)
        Map again = call("snapshot#PendingTenantConfigs", [nowStamp: new Timestamp(T.time + 120_000L)])
        assertEquals("BACKING_OFF", outcomeOf(again, "TCA_NO_SUCH_TENANT"), "not retried every minute")
    }

    @Test
    void everyTableAVersionHoldsIsWatched() {
        Set<String> held = new TreeSet<String>()
        Closure walk
        walk = { Map spec ->
            held.add(spec.entityName as String)
            if (spec.links) held.add((spec.links as Map).entityName as String)
            ((spec.children ?: []) as List<Map>).each { walk(it) }
        }
        // A kind only a transfer carries (DAR-BE-188 chat spaces) is in no version, so no change to it owes one.
        TransferSpecs.KINDS.findAll { !it.notInVersion }.each { walk(it) }
        held.remove("moqui.basic.Enumeration")      // a conclusion code is the tenant's through TenantConclusion
        held.add("darpan.rule.TenantConclusion")
        held.add("darpan.rule.TenantConclusionKind")   // DAR-OPS-034: what the tenant says each code is
        // DAR-BE-318 plan 2: the judge's tenant config is watched from the day it exists; TransferSpecs carries it later.
        held.addAll(["darpan.judge.DecisionOutcome", "darpan.judge.CheckDecision", "darpan.judge.CheckParameterSet",
                "darpan.judge.CheckParameter", "darpan.judge.CheckAsk"])
        assertEquals(held, watchedEntities() as Set<String>,
                "a table a version holds but nothing watches would change without a version")
        asSystem(ec) {
            held.findAll { ec.entity.isEntityDefined(it) }.each { String entityName ->
                boolean stamped = ec.entity.getEntityDefinition(entityName).isField("companyUserGroupId")
                assertTrue(stamped || TenantConfigChangeTracker.PARENTS.containsKey(entityName), "${entityName} cannot name its tenant")
            }
        }
    }

    private Map call(String verbNoun, Map params) {
        Map out = ec.service.sync().name("${SERVICES}.${verbNoun}").parameters(params).call() ?: [:]
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return out
    }

    private static String outcomeOf(Map out, String tenant) {
        return ((out.outcomes as List<Map>).find { it.tenant == tenant })?.outcome as String
    }

    private void markPending(String tenant, Timestamp at) {
        asSystem(ec) {
            upsert(ec, PENDING, [companyUserGroupId: tenant, firstChangeDate: at, lastChangeDate: at, lastChangedByUserId: USER,
                    changeCount: 1L])
        }
    }

    private Map pendingOf(String tenant) {
        def row = asSystem(ec) { ec.entity.find(PENDING).condition("companyUserGroupId", tenant).useCache(false).one() }
        return row == null ? null : new HashMap(row.getMap())
    }

    /** The mark is written by an async service after the commit, so wait for it. */
    private Map waitForPending(String tenant) {
        long until = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < until) {
            Map row = pendingOf(tenant)
            if (row != null) return row
            sleep(100)
        }
        return null
    }

    /** Lets any async mark from an earlier save land before the next test looks. */
    private void settle() {
        sleep(500)
    }

    private long versionCount() {
        return asSystem(ec) { ec.entity.find(VERSION).condition("companyUserGroupId", MINE).count() }
    }

    private void setR2Text(String text) {
        asSystem(ec) { ec.entity.find("darpan.audit.AuditStatement").condition("statementId", R2_ID).one().set("statementText", text).update() }
    }

    /**
     * The entities the tenant config ECAs watch (create, update and delete), read from the files themselves: core's
     * TenantConfig.eecas.xml and, DAR-BE-177, each installed component's *TenantConfig.eecas.xml for its own tables.
     */
    private List<String> watchedEntities() {
        List<String> locations = ["component://darpan/entity/TenantConfig.eecas.xml"]
        ec.factory.componentBaseLocations.keySet().findAll { it != "darpan" }.sort().each { String name ->
            def dir = ec.resource.getLocationReference("component://${name}/entity")
            if (dir == null || !dir.exists || !dir.isDirectory()) return
            dir.directoryEntries.findAll { it.fileName.endsWith("TenantConfig.eecas.xml") }.each { locations << it.location }
        }
        List<String> out = []
        locations.each { String location ->
            String xml = ec.resource.getLocationText(location, false)
            def nodes = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new ByteArrayInputStream(xml.getBytes("UTF-8"))).getElementsByTagName("eeca")
            for (int i = 0; i < nodes.length; i++) {
                def e = nodes.item(i)
                if (["on-create", "on-update", "on-delete"].every { e.getAttribute(it) == "true" }) out.add(e.getAttribute("entity"))
            }
        }
        return out.unique().sort()
    }

    private void inTransaction(Closure work) {
        ec.transaction.runRequireNew(60, "test save", work)
    }
}
