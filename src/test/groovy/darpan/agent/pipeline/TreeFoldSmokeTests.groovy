package darpan.agent.pipeline

import darpan.config.DarpanSettings
import darpan.facade.common.TenantAccessSupport
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034 (A8). apply#TreeFold wired end to end: the gate's facts read from the run's stored conclude steps and the
 * tenant's fold rows, the change saved with no person and recorded as an AuditChange of origin FOLD, revertible by a person
 * like any change (on a tree with a HIDE node), and the next run's check that reverts an over-cap fold and tells the alerts
 * room once. The backtest is stubbed through AuditChangePlanner.backtest (restored after each test and the class); the real
 * one's borrow counts are proven in AuditChangeBacktestSmokeTests.backtestSeesBorrows. Tenants and rows are synthetic.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TreeFoldSmokeTests {

    private static final String PROPOSAL = "darpan.agent.AuditChangeProposal"
    private static final String VERSION = "darpan.config.TenantConfigVersion"
    private static final String RESULT = "darpan.reconciliation.ReconciliationRunResult"
    private static final String STEP = "darpan.reconciliation.ReconciliationRunStep"
    private static final String MINE = "KREWE"
    private static final String USER = "TEST_CUSTOMER_USER"
    private static final String USERNAME = "test.customer"
    private static final String HIDDEN = "CONC_TF_H"
    private static final String KEPT = "CONC_TF_A"
    private static final String FOLDED = "CONC_TF_Z"
    private static final String WEBHOOK = "https://chat.example.invalid/tf"
    private static final List<String> KEYS = [TreeFoldGate.ENABLED, TreeFoldGate.MAX_PER_RUN_PER_DAY, TreeFoldGate.MAX_PER_TENANT_PER_DAY,
                                              TreeFoldGate.RETRY_AFTER_DAYS, ErrorChatSupport.WEBHOOK_SETTING]
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")

    private ExecutionContext ec
    private String runId
    private List<Map> backtestCalls = []
    private List<String> alerts = []

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "tree-fold")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            upsert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            [(HIDDEN): "Voided memo", (KEPT): "Memo left open", (FOLDED): "Order total 0"].each { String id, String label ->
                upsert(ec, "moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
            upsert(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "TF_AUTH", companyUserGroupId: MINE, authType: "NONE", isActive: "Y"])
            upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: "TF_Q", nsAuthConfigId: "TF_AUTH",
                    recordType: "CustCred", companyUserGroupId: MINE, isActive: "Y", description: "open credit memos"])
            [["tranId", "tranid"], ["status", "status"], ["total", "total"]].eachWithIndex { List f, int i ->
                upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField", [nsSuiteQlSourceQueryId: "TF_Q", recordFieldName: f[0],
                        sourceColumn: f[1], sequenceNum: (i + 1) as Long])
            }
        }
        actAs()
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Fold memos", scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TF_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        runId = run.savedRun.savedRunId as String
    }

    @AfterAll
    void cleanup() {
        AuditChangePlanner.resetForTests()
        ErrorChatSupport.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @AfterEach
    void restore() {
        AuditChangePlanner.resetForTests()
        ErrorChatSupport.resetForTests()
        asSystem(ec) { ec.entity.find(DarpanSettings.ENTITY).condition("settingKey", "in", KEYS).deleteAll() }
        DarpanSettings.expire()
    }

    /** A tree with a HIDE node first; two stored conclude steps that borrowed FOLDED twice each; folds on; a stub backtest. */
    @BeforeEach
    void reset() {
        actAs()
        asSystem(ec) {
            ec.entity.find(PROPOSAL).deleteAll()
            ec.entity.find(VERSION).deleteAll()
            ec.entity.find(STEP).condition("companyUserGroupId", MINE).deleteAll()
            ec.entity.find(RESULT).condition("companyUserGroupId", MINE).deleteAll()
        }
        Map saved = ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: runId,
                conclusions: [
                        [key: "1", conclusion: HIDDEN, bucket: "FINDING", outcome: "HIDE",
                         conditions: [[field: "status", operator: "IN", values: ["Voided"], checkLabel: "Voided"]]],
                        [key: "2", conclusion: KEPT, bucket: "FINDING", fix: "Close the memo",
                         conditions: [[field: "status", operator: "IN", values: ["Open"], checkLabel: "Open"]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertNotNull(saved)
        borrowSteps([2, 2])
        settings((TreeFoldGate.ENABLED): "true", (ErrorChatSupport.WEBHOOK_SETTING): WEBHOOK)
        backtestCalls.clear()
        alerts.clear()
        stubBacktest([:])
        ErrorChatSupport.postHook = { String url, Map payload -> alerts << (payload.text as String); [ok: true] }
        ec.message.clearAll()
    }

    // ------------------------------------------------------------------ apply

    @Test
    void foldAppliesAndAPersonRevertsItLikeAnyChange() {
        List<Map> before = tree()
        Map out = fold(candidate())
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("APPLIED", out.status, out.toString())
        assertEquals(1, backtestCalls.size())
        assertEquals(["10", "20", "30"], tree()*.key)
        assertEquals([HIDDEN, KEPT, FOLDED], tree()*.conclusion)
        assertEquals("HIDE", tree()[0].outcome, "the HIDE node keeps its outcome")

        def row = proposal(out.proposalId)
        assertEquals("CONCLUSION_ROWS", row.kind)
        assertEquals("APPLIED", row.status)
        Map evidence = parse(row.evidenceJson)
        assertEquals("FOLD", evidence.origin)
        assertEquals(FOLDED, evidence.code)
        assertEquals(4, evidence.borrowCount)
        assertEquals([folded: 2, cap: 7], evidence.prediction)
        assertEquals([savedRunId: runId], parse(row.targetJson))
        assertNotNull(row.beforeVersionId)
        assertNotNull(row.appliedVersionId)
        assertEquals("FOLD", AuditChangePlanner.view(row).origin)

        // A person reverts it through the same path as any change, on a tree with a HIDE node.
        Map revert = call("revert#AuditChange", [proposalId: out.proposalId])
        assertFalse(revert.hadError as boolean, revert.errorText as String)
        assertEquals("PLANNED", revert.status, revert.statusMessage as String)
        Map applied = call("apply#AuditChange", [proposalId: revert.newProposalId, planHash: revert.planHash])
        assertFalse(applied.hadError as boolean, applied.errorText as String)
        assertEquals("APPLIED", applied.status)
        assertEquals(strip(before), strip(tree()), "the tree is back as it was, HIDE node included")
        assertEquals("REVERTED", proposal(out.proposalId).status)
    }

    /** The in-run triage calls it after a run, where no one is signed in: the tenant it names is the one it works in. */
    @Test
    void foldAppliesWithNoOneSignedIn() {
        List<Map> conclusions = candidate()
        ec.user.logoutUser()
        try {
            Map out = fold(conclusions)
            assertFalse(out.hadError as boolean, out.errorText as String)
            assertEquals("APPLIED", out.status, out.toString())
            // Another tenant's name does not reach this one's run.
            Map other = ec.service.sync().name(TreeFold.SERVICE).parameters([companyUserGroupId: "TF_NOBODY", savedRunId: runId,
                    code: FOLDED, conclusions: conclusions]).call() ?: [:]
            assertTrue(ec.message.hasError(), "a run of another tenant is not found")
            ec.message.clearAll()
            assertNull(other.status)
        } finally {
            actAs()
        }
        assertEquals([HIDDEN, KEPT, FOLDED], tree()*.conclusion)
        assertEquals(1L, proposalCount())
    }

    @Test
    void foldOffRefused() {
        restore()
        stubBacktest([:])
        Map out = fold(candidate())
        assertTrue(out.hadError as boolean, "off refuses")
        assertEquals(0, backtestCalls.size())
        assertEquals(0L, proposalCount())
        assertEquals(2, tree().size())
    }

    @Test
    void threeBorrowsHeldWithNothingRecorded() {
        asSystem(ec) {
            ec.entity.find(STEP).condition("companyUserGroupId", MINE).deleteAll()
            ec.entity.find(RESULT).condition("companyUserGroupId", MINE).deleteAll()
        }
        borrowSteps([2, 1])
        Map out = fold(candidate())
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("HELD", out.status)
        assertEquals("BORROWS", out.refusal)
        assertEquals(0, backtestCalls.size(), "no backtest while it waits")
        assertEquals(0L, proposalCount())
    }

    @Test
    void invariantRefusalIsRecordedAndHeldForSevenDays() {
        stubBacktest([recausedRecords: ["M-1"]])
        Map out = fold(candidate())
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("REFUSED", out.status)
        assertEquals("RECAUSED", out.refusal)
        assertEquals(2, tree().size(), "nothing applied")
        def row = proposal(out.proposalId)
        assertEquals("REJECTED", row.status)
        assertEquals("FOLD", parse(row.evidenceJson).origin)
        assertEquals("RECAUSED", parse(row.evidenceJson).refusal)

        stubBacktest([:])
        Map again = fold(candidate())
        assertEquals("HELD", again.status)
        assertEquals("REFUSED_LATELY", again.refusal)
        assertEquals(1, backtestCalls.size(), "a held fold runs no backtest")
        assertEquals(1L, proposalCount())
    }

    @Test
    void secondFoldSameDayRefused() {
        assertEquals("APPLIED", fold(candidate()).status)
        List<Map> more = tree() + [[key: "9", conclusion: FOLDED, bucket: "FINDING",
                                     conditions: [[field: "total", operator: "LT", values: ["1"], checkLabel: "Small"]]]]
        Map out = fold(more)
        assertEquals("HELD", out.status)
        assertEquals("RUN_CAP", out.refusal)
        assertEquals(3, tree().size())
    }

    // ------------------------------------------------------------------ the next run

    @Test
    void nextRunOverCapReverts() {
        List<Map> before = tree()
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status)
        long after = System.currentTimeMillis() + 1000L
        runResult("TF_NEXT"); runResult("TF_NEXT2")
        // folded 2, so the cap is 7: 8 tree rows of the code (9 shown, 1 borrowed) is over it.
        TreeFold.checkAfterConclude(ec, "TF_NEXT", [counts: [(FOLDED): 9, (KEPT): 4], borrowCounts: [(FOLDED): 1]], after)
        def fold = proposal(out.proposalId)
        assertEquals("REVERTED", fold.status)
        Map checked = parse(fold.evidenceJson).nextRun as Map
        assertEquals([runResultId: "TF_NEXT", rows: 8, cap: 7, reverted: true], checked.subMap(["runResultId", "rows", "cap", "reverted"]))
        def undo = asSystem(ec) { ec.entity.find(PROPOSAL).condition("revertOfProposalId", out.proposalId).useCache(false).one() }
        assertEquals("APPLIED", undo.status)
        assertEquals("FOLD", parse(undo.evidenceJson).origin)
        assertEquals(strip(before), strip(tree()))
        assertEquals(1, alerts.size(), alerts.toString())
        assertTrue(alerts[0].contains(runId) && alerts[0].contains(FOLDED) && alerts[0].contains("8") && alerts[0].contains("2"), alerts[0])

        // Checked once: another run does nothing more.
        TreeFold.checkAfterConclude(ec, "TF_NEXT2", [counts: [(FOLDED): 30]], after + 1000L)
        assertEquals(1, alerts.size())
        assertEquals(1L, asSystem(ec) { ec.entity.find(PROPOSAL).condition("revertOfProposalId", out.proposalId).count() })
    }

    @Test
    void nextRunWithinCapKeepsTheFold() {
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status)
        runResult("TF_EARLY"); runResult("TF_NEXT")
        // A conclude that started before the fold was applied does not check it.
        TreeFold.checkAfterConclude(ec, "TF_EARLY", [counts: [(FOLDED): 40]], System.currentTimeMillis() - 60_000L)
        assertEquals("APPLIED", proposal(out.proposalId).status)
        assertNull(parse(proposal(out.proposalId).evidenceJson).nextRun)

        TreeFold.checkAfterConclude(ec, "TF_NEXT", [counts: [(FOLDED): 7]], System.currentTimeMillis() + 1000L)
        def fold = proposal(out.proposalId)
        assertEquals("APPLIED", fold.status)
        assertEquals([runResultId: "TF_NEXT", rows: 7, cap: 7, reverted: false],
                (parse(fold.evidenceJson).nextRun as Map).subMap(["runResultId", "rows", "cap", "reverted"]))
        assertEquals(3, tree().size())
        assertEquals([], alerts)
    }

    // ------------------------------------------------------------------ helpers

    /** The live tree plus a node of FOLDED. */
    private List<Map> candidate() {
        return tree() + [[key: "new", conclusion: FOLDED, bucket: "FINDING",
                          conditions: [[subject: "FILE_1", presence: "KEPT", field: "total", operator: "LT", values: ["0.01"], checkLabel: "Total is 0"]]]]
    }

    private Map fold(List<Map> conclusions) {
        Map out = ec.service.sync().name(TreeFold.SERVICE).parameters([companyUserGroupId: MINE, savedRunId: runId, code: FOLDED,
                conclusions: conclusions]).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearAll()
        return result
    }

    private void stubBacktest(Map changes) {
        AuditChangePlanner.backtest = { def ctx, String tenantId, String kind, Map target, Map merged, Map current ->
            backtestCalls << [kind: kind, target: target, merged: merged]
            return [supported: true, reason: null, basisExecutionId: "TF_EXEC", closed: [], opened: [], unchanged: 0,
                    limits: ["LATEST_WINDOW_ONLY", "TODAYS_FINDINGS"], recaused: [], recausedRecords: [],
                    borrowsBefore: [(FOLDED): 2], borrowsAfter: [:], treeRowsAfter: [(FOLDED): 2, (KEPT): 4]] + changes
        }
    }

    /** One stored run result per entry, each with a CONCLUDE step that borrowed FOLDED that many times. */
    private void borrowSteps(List<Integer> counts) {
        asSystem(ec) {
            counts.eachWithIndex { Integer n, int i ->
                String id = "TF_RR${i}".toString()
                upsert(ec, RESULT, [reconciliationRunResultId: id, savedRunId: runId, savedRunType: "ruleset", companyUserGroupId: MINE])
                upsert(ec, STEP, [reconciliationRunStepId: "TF_ST${i}".toString(), reconciliationRunResultId: id, companyUserGroupId: MINE,
                        stageCode: "CONCLUDE", statusEnumId: "AUT_STAT_SUCCESS",
                        metricsJson: JsonOutput.toJson([borrows: [], borrowCounts: [(FOLDED): n], borrowsOmitted: n])])
            }
        }
    }

    /** A later run result of the run, as the next run's CONCLUDE step names it. */
    private void runResult(String id) {
        asSystem(ec) { upsert(ec, RESULT, [reconciliationRunResultId: id, savedRunId: runId, savedRunType: "ruleset", companyUserGroupId: MINE]) }
    }

    private void settings(Map<String, String> values) {
        asSystem(ec) { values.each { String k, String v -> upsert(ec, DarpanSettings.ENTITY, [settingKey: k, settingValue: v]) } }
        DarpanSettings.expire()
    }

    private Map call(String verbNoun, Map params) {
        Map out = ec.service.sync().name("facade.AgentChangeFacadeServices.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearAll()
        return result
    }

    private List<Map> tree() {
        Map out = ec.service.sync().name("facade.RunConclusionFacadeServices.get#RunConclusions").parameters([savedRunId: runId]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
        return (List<Map>) out.conclusions.conclusions
    }

    /** A tree as compared: no labels (read from the catalog). */
    private static List<Map> strip(List<Map> nodes) {
        return nodes.collect { Map n -> n.findAll { it.key != "label" } }
    }

    private def proposal(Object id) {
        return asSystem(ec) { ec.entity.find(PROPOSAL).condition("proposalId", id).useCache(false).one() }
    }

    private long proposalCount() {
        return asSystem(ec) { ec.entity.find(PROPOSAL).condition("companyUserGroupId", MINE).count() }
    }

    private static Map parse(Object json) {
        return json ? (Map) new JsonSlurper().parseText(json as String) : [:]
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
