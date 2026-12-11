package darpan.agent

import darpan.agent.pipeline.AuditChangePlanner
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp
import java.util.concurrent.CountDownLatch

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034 (A7 fix round 1). Core's triage writes against the real entities: a proposal stays DRAFT when an editor's
 * click started the run, an open proposal with the same change is found, and two triages claiming one run's rows at once
 * each get their own (the unique pair index). The backtest is stubbed (AuditChangePlanner.backtest, restored). Synthetic.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RunTriageSmokeTests {

    private static final String PROPOSAL = "darpan.agent.AuditChangeProposal"
    private static final String MINE = "KREWE"
    private static final String USER = "TEST_CUSTOMER_USER"
    private static final String USERNAME = "test.customer"
    private static final String KEPT = "CONC_RT_A"
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")

    private ExecutionContext ec
    private String runId

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "run-triage")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            upsert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            upsert(ec, "moqui.basic.Enumeration", [enumId: KEPT, enumTypeId: "DarpanConclusion", enumCode: KEPT, description: "Memo left open"])
            upsert(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "RT_AUTH", companyUserGroupId: MINE, authType: "NONE", isActive: "Y"])
            upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: "RT_Q", nsAuthConfigId: "RT_AUTH",
                    recordType: "CustCred", companyUserGroupId: MINE, isActive: "Y", description: "open credit memos"])
            [["tranId", "tranid"], ["status", "status"]].eachWithIndex { List f, int i ->
                upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField", [nsSuiteQlSourceQueryId: "RT_Q", recordFieldName: f[0],
                        sourceColumn: f[1], sequenceNum: (i + 1) as Long])
            }
        }
        actAs()
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Triage memos", scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "RT_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        runId = run.savedRun.savedRunId as String
        ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: runId,
                conclusions: [[key: "1", conclusion: KEPT, bucket: "FINDING", fix: "Close the memo",
                               conditions: [[field: "status", operator: "IN", values: ["Open"], checkLabel: "Open"]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
    }

    @AfterAll
    void cleanup() {
        AuditChangePlanner.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void reset() {
        actAs()
        asSystem(ec) {
            ec.entity.find(PROPOSAL).deleteAll()
            ec.entity.find(RunTriageSupport.ENTITY).deleteAll()
        }
        AuditChangePlanner.backtest = { def ctx, String tenantId, String kind, Map target, Map merged, Map current ->
            [supported: true, reason: null, closed: [], opened: [], unchanged: 0, limits: [], recaused: [], recausedRecords: []]
        }
    }

    @AfterEach
    void restore() { AuditChangePlanner.resetForTests() }

    /** An editor's Run button logs the editor into the triage's worker: its proposal still stays DRAFT, never planned for them. */
    @Test
    void editorClickTriageStillDrafts() {
        assertTrue(TenantAccessSupport.hasActiveTenantWriteAccessLive(ec), "the person signed in can write")
        Map row = [conclusionCode: KEPT, parentConclusionCode: null, bucket: null, fixActionTemplate: null,
                   conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Open,Pending"]]]
        Map made = RunTriageSupport.propose(ec, MINE, [savedRunId: runId, runResultId: "RT_RR1"], "M-1", row,
                "The run triage read 1 Unexplained row(s) (M-1) as ${KEPT}: pending memos.".toString(),
                [origin: "AGENT", runTriage: true, savedRunId: runId, runResultId: "RT_RR1", recordKeys: ["M-1"]])
        assertNull(made.error, made.toString())
        assertEquals("DRAFT", made.status, made.toString())
        def stored = proposal(made.proposalId)
        assertEquals("DRAFT", stored.status)
        assertNull(stored.planHash, "no plan was made for the person")
        assertEquals("AGENT", AuditChangePlanner.view(stored).origin)
        assertEquals(true, new JsonSlurper().parseText(stored.evidenceJson as String).runTriage)

        // The same change is found open; another change, or the same one once applied, is not.
        assertEquals(made.proposalId, RunTriageSupport.openProposal(ec, MINE, runId, row))
        assertNull(RunTriageSupport.openProposal(ec, MINE, runId, row + [conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Open"]]]))
        assertNull(RunTriageSupport.openProposal(ec, MINE, "OTHER_RUN", row))
        assertNull(RunTriageSupport.openProposal(ec, "OTHER_TENANT", runId, row), "another tenant's name finds nothing")
        asSystem(ec) { stored.set("status", "APPLIED"); stored.update() }
        assertNull(RunTriageSupport.openProposal(ec, MINE, runId, row))
    }

    /** Two triages of one run claim at once: every row goes to exactly one (the unique pair index), and only TRIED come back. */
    @Test
    void claimsHoldUnderConcurrency() {
        Map run = [savedRunId: runId, runResultId: "RT_RR1"]
        List<Map> rows = (1..8).collect { [recordKey: "M-${it}".toString(), dataHash: "h${it}".toString()] }
        CountDownLatch go = new CountDownLatch(1)
        List<List<Map>> claimed = Collections.synchronizedList([])
        List<Throwable> failures = Collections.synchronizedList([])
        List<Thread> threads = (1..2).collect {
            Thread.start {
                ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
                try {
                    tec.artifactExecution.disableAuthz()
                    go.await()
                    claimed << (List<Map>) TenantAccessSupport.withSystemTenant(MINE) { -> RunTriageSupport.claim(tec, MINE, run, rows, 8) }
                } catch (Throwable t) { failures << t } finally { tec.destroy() }
            }
        }
        go.countDown()
        threads*.join()
        assertEquals([], failures)
        List<String> all = claimed.collectMany { it*.recordKey }
        assertEquals(all.unique(false), all, "no row claimed twice: ${claimed*.recordKey}")
        assertEquals(rows*.recordKey as Set, all as Set)

        // A claimed row is nobody else's; a TRIED one is claimed again; a recorded one is seen.
        assertEquals([], RunTriageSupport.claim(ec, MINE, run, rows, 8))
        RunTriageSupport.release(ec, MINE, runId, rows.take(2), true)
        RunTriageSupport.release(ec, MINE, runId, [rows[2]], false)
        RunTriageSupport.store(ec, MINE, [savedRunId: runId, runResultId: "RT_RR1", recordKey: "M-4", dataHash: "h4", sort: "UNKNOWN", evidence: "{}"])
        Map states = RunTriageSupport.triaged(ec, MINE, runId, rows*.recordKey)
        assertEquals(["TRIED", "TRIED", null, "UNKNOWN", "CLAIMED"], ["M-1", "M-2", "M-3", "M-4", "M-5"].withIndex().collect { String k, int i ->
            states["${k}\u0000h${i + 1}".toString()]?.sort })
        assertEquals(["M-1", "M-2", "M-3"], RunTriageSupport.claim(ec, MINE, run, rows, 8)*.recordKey)
        assertEquals(1L, asSystem(ec) { ec.entity.find(RunTriageSupport.ENTITY).condition("recordKey", "M-4").count() }, "one row per pair")
    }

    /** 2026-12-11: a rejected proposal's rows read as TRIED and are claimed again; an open one's, and another tenant's, are not. */
    @Test
    void aRejectedProposalsRowsAreAskedAgain() {
        Map run = [savedRunId: runId, runResultId: "RT_RR1"]
        List<Map> rows = [[recordKey: "R-1", dataHash: "h1"], [recordKey: "R-2", dataHash: "h2"], [recordKey: "R-3", dataHash: "h3"]]
        asSystem(ec) {
            ec.entity.makeValue(PROPOSAL).setAll([proposalId: "RT_P_REJ", companyUserGroupId: MINE, kind: "CONCLUSION_ROWS", status: "REJECTED"]).create()
            ec.entity.makeValue(PROPOSAL).setAll([proposalId: "RT_P_OPEN", companyUserGroupId: MINE, kind: "CONCLUSION_ROWS", status: "PLANNED"]).create()
            ec.entity.makeValue(PROPOSAL).setAll([proposalId: "RT_P_ELSE", companyUserGroupId: "OTHER_TENANT", kind: "CONCLUSION_ROWS", status: "REJECTED"]).create()
        }
        ["RT_P_REJ", "RT_P_OPEN", "RT_P_ELSE"].eachWithIndex { String p, int i ->
            RunTriageSupport.store(ec, MINE, [savedRunId: runId, runResultId: "RT_RR1", recordKey: rows[i].recordKey, dataHash: rows[i].dataHash,
                                              sort: "CONC_X", evidence: "{}", proposalId: p])
        }
        Map states = RunTriageSupport.triaged(ec, MINE, runId, rows*.recordKey)
        assertEquals(["TRIED", "CONC_X", "CONC_X"], rows.collect { states["${it.recordKey}\u0000${it.dataHash}".toString()]?.sort },
                "only this tenant's rejected proposal frees its row")
        assertEquals(["R-1"], RunTriageSupport.claim(ec, MINE, run, rows, 8)*.recordKey)
        def claimed = asSystem(ec) { ec.entity.find(RunTriageSupport.ENTITY).condition("recordKey", "R-1").useCache(false).one() }
        assertEquals("CLAIMED", claimed.sort)
        assertNull(claimed.proposalId, "the turned-down proposal is no longer the row's")
    }

    /** Fix round 2, item 2: a claim that fails partway (not a lost race) gives back the rows it had claimed, and is rethrown. */
    @Test
    void claimFailureReleasesEarlierClaims() {
        Map run = [savedRunId: runId, runResultId: "RT_RR1"]
        List<Map> rows = [[recordKey: "F-1", dataHash: "h1"], [recordKey: "F-2", dataHash: "h2"],
                          [recordKey: "F-" + ("x" * 400), dataHash: "h3"]]
        assertThrows(Exception) { RunTriageSupport.claim(ec, MINE, run, rows, 8) }
        assertEquals([:], RunTriageSupport.triaged(ec, MINE, runId, rows*.recordKey), "no claim is left to wait out")
        assertEquals(["F-1", "F-2"], RunTriageSupport.claim(ec, MINE, run, rows.take(2), 8)*.recordKey, "claimable at once")
    }

    private def proposal(Object id) {
        return asSystem(ec) { ec.entity.find(PROPOSAL).condition("proposalId", id).useCache(false).one() }
    }

    /**
     * DAR-OPS-034: the keys of the audit's open Unexplained findings (no cause, or Unexplained) of the checks that run this saved
     * run, in this tenant only; null when no check of the tenant runs it.
     */
    @Test
    void theAuditsOpenUnexplainedFindingsOfTheRun() {
        String other = "RT_OTHER"
        asSystem(ec) {
            upsert(ec, "moqui.security.UserGroup", [userGroupId: other, description: "Other tenant"])
            upsert(ec, "darpan.audit.Audit", [auditId: "RT_AUDIT", companyUserGroupId: MINE, auditCode: "rt-close", auditName: "Close",
                    periodEnumId: "AUDP_MONTH"])
            upsert(ec, "darpan.audit.Audit", [auditId: "RT_AUDIT_O", companyUserGroupId: other, auditCode: "rt-close", auditName: "Close",
                    periodEnumId: "AUDP_MONTH"])
            upsert(ec, "darpan.audit.AuditStatement", [statementId: "RT_R1", companyUserGroupId: MINE, auditId: "RT_AUDIT",
                    statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "Memos close."])
            upsert(ec, "darpan.audit.AuditStatement", [statementId: "RT_R1_O", companyUserGroupId: other, auditId: "RT_AUDIT_O",
                    statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "Memos close."])
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "RT_CHECK", companyUserGroupId: MINE, checkCode: "memos", label: "Memos",
                    savedRunId: runId])
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "RT_CHECK_O", companyUserGroupId: other, checkCode: "memos", label: "Memos",
                    savedRunId: runId])
            Closure finding = { String id, String tenant, String key, String state, String cause ->
                upsert(ec, "darpan.audit.AuditFinding", [findingId: id, companyUserGroupId: tenant, statementId: tenant == MINE ? "RT_R1" : "RT_R1_O",
                        checkId: tenant == MINE ? "RT_CHECK" : "RT_CHECK_O", recordKey: key, period: "2026-12", stateEnumId: state,
                        headline: "Memo ${key}".toString(), firstFoundDate: java.sql.Date.valueOf("2026-12-01"),
                        lastSeenDate: java.sql.Date.valueOf("2026-12-11"), conclusionEnumId: cause])
            }
            finding("RT_F1", MINE, "M1", "AUDFS_OPEN", null)
            finding("RT_F2", MINE, "M2", "AUDFS_OPEN", KEPT)
            finding("RT_F3", MINE, "M3", "AUDFS_FIXED", null)
            finding("RT_F4", other, "M4", "AUDFS_OPEN", null)
        }
        try {
            assertEquals(["M1"] as Set, RunTriageSupport.auditUnexplainedKeys(ec, MINE, runId),
                    "open and without a cause; never a fixed one, an explained one, or another tenant's")
            assertNull(RunTriageSupport.auditUnexplainedKeys(ec, MINE, "NO_SUCH_RUN"), "no check runs it: not an audit run")
        } finally {
            asSystem(ec) {
                ec.entity.find("darpan.audit.AuditFinding").condition("findingId", "in", ["RT_F1", "RT_F2", "RT_F3", "RT_F4"]).deleteAll()
                ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "in", ["RT_CHECK", "RT_CHECK_O"]).deleteAll()
                ec.entity.find("darpan.audit.AuditStatement").condition("statementId", "in", ["RT_R1", "RT_R1_O"]).deleteAll()
                ec.entity.find("darpan.audit.Audit").condition("auditId", "in", ["RT_AUDIT", "RT_AUDIT_O"]).deleteAll()
            }
        }
    }

    private void actAs() {
        asSystem(ec) {
            upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: MINE, userId: USER,
                    permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: FROM])
        }
        assertTrue(ec.user.internalLoginUser(USERNAME), "could not log in")
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, MINE)
        TenantAccessSupport.syncUserContext(ec)
        ec.message.clearAll()
    }
}
