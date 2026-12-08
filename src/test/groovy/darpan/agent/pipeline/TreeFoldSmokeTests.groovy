package darpan.agent.pipeline

import darpan.config.DarpanSettings
import darpan.facade.auth.CliAuthSupport
import darpan.facade.reconciliation.RunConclusionStep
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
                                              TreeFoldGate.RETRY_AFTER_DAYS, ErrorChatSupport.WEBHOOK_SETTING, LoopApplyPolicy.ENABLED,
                                              LoopApplyPolicy.TENANTS, LoopApplyPolicy.DAILY_CAP]
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")
    private static final long DAY = 86_400_000L

    private ExecutionContext ec
    private String runId
    /** Another run of the tenant, with its own tree: no fold of runId's may touch it. */
    private String otherRunId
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
        Map other = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Other memos", scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TF_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        otherRunId = other.savedRun.savedRunId as String
    }

    @AfterAll
    void cleanup() {
        AuditChangePlanner.resetForTests()
        ErrorChatSupport.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @AfterEach
    void restore() {
        CliAuthSupport.sharedMap(ec)?.remove(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY)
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
        ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: otherRunId,
                conclusions: [[key: "1", conclusion: FOLDED, bucket: "FINDING", fix: "Close the memo",
                               conditions: [[field: "status", operator: "IN", values: ["Open"], checkLabel: "Open"]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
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
        // Fix round 1, item 7: listed under FOLD, not under PERSON.
        assertEquals([out.proposalId], call("list#AuditChangeProposals", [origin: "FOLD"]).proposals*.proposalId)
        assertFalse((call("list#AuditChangeProposals", [origin: "PERSON"]).proposals*.proposalId).contains(out.proposalId))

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
        assertEquals("NOT_PAST_THREE", out.refusal)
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

    /**
     * DAR-OPS-034 A7 fix round 1: two in-run triages hand the same fold over at once, each on a worker with no one signed in
     * and authz off as Moqui's async runner has it. The tenant lock serialises them: one applies, the other waits on the
     * run's daily cap.
     */
    @Test
    void twoFoldsAtOnceOneApplies() {
        List<Map> conclusions = candidate()
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1)
        List<Map> answers = Collections.synchronizedList([])
        List<Throwable> failures = Collections.synchronizedList([])
        List<Thread> threads = (1..2).collect {
            Thread.start {
                ExecutionContext tec = org.moqui.Moqui.getExecutionContextFactory().getExecutionContext()
                try {
                    tec.artifactExecution.disableAuthz()
                    go.await()
                    Map out = tec.service.sync().name(TreeFold.SERVICE).parameters([companyUserGroupId: MINE, savedRunId: runId, code: FOLDED,
                            conclusions: conclusions]).call() ?: [:]
                    answers << (out + [error: tec.message.errorsString])
                } catch (Throwable t) { failures << t } finally { tec.destroy() }
            }
        }
        go.countDown()
        threads*.join()
        assertEquals([], failures)
        assertEquals(["APPLIED", "HELD"], answers*.status.sort(), answers.toString())
        assertEquals("RUN_CAP", answers.find { it.status == "HELD" }.refusal)
        assertEquals([HIDDEN, KEPT, FOLDED], tree()*.conclusion, "folded once")
        assertEquals(1L, proposalCount())
    }

    @Test
    void secondFoldSameDayRefused() {
        assertEquals("APPLIED", fold(candidate()).status)
        List<Map> more = tree() + [[key: "9", conclusion: FOLDED, bucket: "FINDING",
                                     conditions: [[field: "total", operator: "LT", values: ["1"], checkLabel: "total LT 1"]]]]
        Map out = fold(more)
        assertEquals("HELD", out.status)
        assertEquals("RUN_CAP", out.refusal)
        assertEquals(3, tree().size())
    }

    /**
     * Final review A (Aditi 2026-12-08: "the user does not care that it is borrowed"): what a tenant reads of a fold, applied
     * or refused, names no borrow. The count stays in evidenceJson.
     */
    @Test
    void foldReasonHasNoBorrowWording() {
        Map applied = fold(candidate())
        assertEquals("APPLIED", applied.status, applied.toString())
        def row = proposal(applied.proposalId)
        assertEquals("Fold of ${FOLDED} into run ${runId}'s tree (2 rows)".toString(), row.reasonText)
        assertEquals(4, parse(row.evidenceJson).borrowCount, "the count is kept where no tenant reads it")

        asSystem(ec) { ec.entity.find(PROPOSAL).deleteAll() }
        stubBacktest([recausedRecords: ["M-1"]])
        settings((TreeFoldGate.MAX_PER_RUN_PER_DAY): "5", (TreeFoldGate.MAX_PER_TENANT_PER_DAY): "5")
        Map refused = fold(tree() + [[key: "9", conclusion: FOLDED, bucket: "FINDING",
                                      conditions: [[field: "total", operator: "LT", values: ["1"], checkLabel: "total LT 1"]]]])
        assertEquals("REFUSED", refused.status, refused.toString())
        def no = proposal(refused.proposalId)
        assertEquals("fold refused: RECAUSED", no.statusMessage)
        assertEquals("RECAUSED", parse(no.evidenceJson).refusal)

        [row, no].each { def r ->
            Map shown = AuditChangePlanner.view(r)
            [r.reasonText, r.statusMessage, shown.reasonText, shown.statusMessage].each { Object text ->
                assertFalse(((text ?: "") as String).toLowerCase().contains("borrow"), "a tenant reads: ${text}")
            }
        }
        asSystem(ec) { ec.entity.find(VERSION).condition("companyUserGroupId", MINE).useCache(false).list() }.each { v ->
            assertFalse(((v.reasonText ?: "") as String).toLowerCase().contains("borrow"), v.reasonText as String)
        }
    }

    /** Final review minor 4: list#AuditChangeProposals' FOLD filter (EVIDENCE_LIKE) needs origin as evidenceJson's first key. */
    @Test
    void foldEvidenceStartsWithOrigin() {
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status, out.toString())
        long after = System.currentTimeMillis() + 1000L
        runResult("TF_NEXT")
        TreeFold.checkAfterConclude(ec, "TF_NEXT", [counts: [(FOLDED): 9, (KEPT): 4], borrowCounts: [(FOLDED): 1]], after)
        assertEquals("REVERTED", proposal(out.proposalId).status, "rewritten by the next-run check")
        // A refused fold, on the tenant's other run (this run's code was just reverted, so it waits there).
        asSystem(ec) {
            upsert(ec, RESULT, [reconciliationRunResultId: "TF_OTHER_RR", savedRunId: otherRunId, savedRunType: "ruleset", companyUserGroupId: MINE])
            upsert(ec, STEP, [reconciliationRunStepId: "TF_OTHER_ST", reconciliationRunResultId: "TF_OTHER_RR", companyUserGroupId: MINE,
                    stageCode: "CONCLUDE", statusEnumId: "AUT_STAT_SUCCESS", metricsJson: JsonOutput.toJson([borrowCounts: [(FOLDED): 4]])])
        }
        stubBacktest([recausedRecords: ["M-1"]])
        Map refused = ec.service.sync().name(TreeFold.SERVICE).parameters([companyUserGroupId: MINE, savedRunId: otherRunId, code: FOLDED,
                conclusions: tree(otherRunId) + [[key: "new", conclusion: FOLDED, bucket: "FINDING", conditions: [[subject: "FILE_1",
                        presence: "KEPT", field: "total", operator: "LT", values: ["0.01"], checkLabel: "total LT 0.01"]]]]]).call() ?: [:]
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
        assertEquals("REFUSED", refused.status, refused.toString())
        List rows = asSystem(ec) { ec.entity.find(PROPOSAL).condition("companyUserGroupId", MINE).useCache(false).list() }
        assertEquals(3, rows.size(), "the fold, its next-run revert and a refused fold")
        rows.each { r -> assertTrue((r.evidenceJson as String).startsWith('{"origin":"FOLD"'), r.evidenceJson as String) }
        assertEquals(rows*.proposalId.sort(), call("list#AuditChangeProposals", [origin: "FOLD"]).proposals*.proposalId.sort())
    }

    /** Final review B: a fold is an automatic change, so the loop may undo it with no yes, outside its daily cap. */
    @Test
    void loopRevertsAFold() {
        List<Map> before = tree()
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status, out.toString())
        settings((LoopApplyPolicy.ENABLED): "true", (LoopApplyPolicy.TENANTS): MINE, (LoopApplyPolicy.DAILY_CAP): "0")
        loopOn()
        Map revert = call("revert#AuditChange", [proposalId: out.proposalId])
        assertFalse(revert.hadError as boolean, revert.errorText as String)
        assertEquals("LOOP", AuditChangePlanner.view(proposal(revert.newProposalId)).origin)
        Map applied = call("apply#AuditChange", [proposalId: revert.newProposalId, planHash: revert.planHash])
        assertFalse(applied.hadError as boolean, applied.errorText as String)
        assertEquals("APPLIED", applied.status)
        assertEquals("REVERTED", proposal(out.proposalId).status)
        assertEquals(strip(before), strip(tree()))
        Map stamp = parse(proposal(revert.newProposalId).evidenceJson)
        assertEquals([appliedByLoop: true, loopUndo: true], stamp.subMap(["appliedByLoop", "loopUndo"]))
    }

    /** Final review minor 1 (caps combine): a fold uses the tenant's one daily budget of automatic tree changes. */
    @Test
    void foldsCountTowardTheLoopDailyCap() {
        assertEquals("APPLIED", fold(candidate()).status)
        settings((LoopApplyPolicy.ENABLED): "true", (LoopApplyPolicy.TENANTS): MINE, (LoopApplyPolicy.DAILY_CAP): "1")
        loopOn()
        // On the other run: this run's tree holds a HIDE row, which R29 refuses any FIX_TEXT on. The cap is the tenant's.
        Map p = call("propose#AuditChange", [kind: "FIX_TEXT", target: [savedRunId: otherRunId, conclusionCode: FOLDED],
                after: [fixActionTemplate: "Close the memo today"], personWords: "loop: close the memo today", reasonText: "test"])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        String hash = AuditChangePlanner.view(proposal(p.proposalId)).planHash as String
        Map refused = call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash])
        assertTrue((refused.errorText as String)?.contains("LOOP_POLICY: today's 1 loop changes"), refused.errorText as String)
        settings((LoopApplyPolicy.DAILY_CAP): "2")
        Map applied = call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash])
        assertFalse(applied.hadError as boolean, "the fold is one change, not more: ${applied.errorText}")
        assertEquals("APPLIED", applied.status)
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

    /** Fix round 1, item 5: the fold saves this run's tree and no other's, whatever the other holds. */
    @Test
    void foldWritesOnlyThisRunsTree() {
        List<Map> other = tree(otherRunId)
        assertEquals([FOLDED], other*.conclusion, "the other run already concludes the code")
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status, out.toString())
        assertEquals([HIDDEN, KEPT, FOLDED], tree()*.conclusion)
        assertEquals(strip(other), strip(tree(otherRunId)), "the other run's tree is as it was")
        assertEquals([savedRunId: runId], parse(proposal(out.proposalId).targetJson))
    }

    /**
     * Fix round 1, item 1 (b): a fold the next run reverted counts as a refusal, from when it was reverted, so the code is
     * not folded into the run again for retryAfterDays; and it counts in the run's daily cap on the day it was reverted.
     */
    @Test
    void revertedFoldNotReappliedForSevenDays() {
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status)
        // Applied two days ago, reverted by today's run.
        asSystem(ec) {
            def row = ec.entity.find(PROPOSAL).condition("proposalId", out.proposalId).useCache(false).one()
            row.set("approvedDate", new Timestamp(System.currentTimeMillis() - 2 * DAY))
            row.update()
        }
        runResult("TF_NEXT")
        TreeFold.checkAfterConclude(ec, "TF_NEXT", [counts: [(FOLDED): 30]], System.currentTimeMillis() + 1000L)
        def reverted = proposal(out.proposalId)
        assertEquals("REVERTED", reverted.status)
        long revertedAt = parse(reverted.evidenceJson).nextRun.at as long

        Map counts = TreeFold.counts(ec, MINE, runId, FOLDED, TreeFoldGate.current())
        assertEquals(revertedAt, counts.lastRefusedAt, "refused as of its revert")
        assertEquals(1, counts.foldsTodayRun, "today's by its revert, though applied two days ago")
        backtestCalls.clear()
        Map again = fold(candidate())
        assertEquals("HELD", again.status, again.toString())
        assertEquals("REFUSED_LATELY", again.refusal)
        assertEquals(0, backtestCalls.size(), "a held fold runs no backtest")
        assertEquals(2L, proposalCount(), "the fold and its revert; nothing more recorded")
        assertEquals(2, tree().size())
        // Another code on the run is not held by it.
        assertNull(TreeFold.counts(ec, MINE, runId, KEPT, TreeFoldGate.current()).lastRefusedAt)
    }

    /**
     * Fix round 1, item 6: the next-run check on a scheduled run. The scheduler signs in no one (anonymous) and publishes the
     * automation's tenant around the run (AutomationExecutionSupport.executeAutomation: TenantAccessSupport.withSystemTenant),
     * so the CONCLUDE step, and the check after it, read that tenant. With none published, the check takes the run's own tenant
     * (the scope's owner the step read) rather than passing silently.
     */
    @Test
    void nextRunCheckRunsOnScheduledRun() {
        List<Map> before = tree()
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status)
        runResult("TF_SCHED")
        asScheduler {
            assertEquals(MINE, TenantAccessSupport.withSystemTenant(MINE) { TenantAccessSupport.currentActiveTenantUserGroupId(ec) })
            TenantAccessSupport.withSystemTenant(MINE) {
                TreeFold.checkAfterConclude(ec, "TF_SCHED", [counts: [(FOLDED): 30]], System.currentTimeMillis() + 1000L, MINE)
            }
        }
        assertEquals("REVERTED", proposal(out.proposalId).status)
        assertEquals(strip(before), strip(tree()))
        assertEquals(1, alerts.size(), alerts.toString())

        // No tenant published: the run's own.
        asSystem(ec) { ec.entity.find(PROPOSAL).deleteAll() }
        Map again = fold(candidate())
        assertEquals("APPLIED", again.status, again.toString())
        runResult("TF_SCHED2")
        asScheduler {
            assertNull(TenantAccessSupport.currentActiveTenantUserGroupId(ec), "no one signed in and no tenant published")
            TreeFold.checkAfterConclude(ec, "TF_SCHED2", [counts: [(FOLDED): 30]], System.currentTimeMillis() + 1000L, MINE)
        }
        assertEquals("REVERTED", proposal(again.proposalId).status)
        assertEquals(strip(before), strip(tree()))
        assertEquals(2, alerts.size(), alerts.toString())
    }

    /**
     * Fix round 2, item 1: a fold whose check fails in both its transactions (here an unreadable prediction) is left for the
     * next run, and the folds after it on the run are still checked, each alert posted as it is known.
     */
    @Test
    void oneFailingCheckDoesNotStopTheOthers() {
        List<Map> before = tree()
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status)
        // Applied an hour earlier, so it is checked first.
        asSystem(ec) {
            upsert(ec, PROPOSAL, [proposalId: "TF_BROKEN", companyUserGroupId: MINE, kind: "CONCLUSION_ROWS", status: "APPLIED",
                    targetJson: JsonOutput.toJson([savedRunId: runId]), beforeJson: "{}", afterJson: '{"tree":[]}', reasonText: "broken",
                    provenanceStatus: "PASS", blockedIds: "[]", proposedForUserId: USER, approvedByUserId: USER,
                    approvedDate: new Timestamp(System.currentTimeMillis() - 3_600_000L),
                    evidenceJson: JsonOutput.toJson([origin: "FOLD", code: KEPT, prediction: [folded: "not a number"]])])
        }
        runResult("TF_NEXT")
        TreeFold.checkAfterConclude(ec, "TF_NEXT", [counts: [(FOLDED): 30, (KEPT): 30]], System.currentTimeMillis() + 1000L)

        def broken = proposal("TF_BROKEN")
        assertEquals("APPLIED", broken.status)
        assertNull(parse(broken.evidenceJson).nextRun, "its check failed whole: the next run checks it again")
        assertEquals("REVERTED", proposal(out.proposalId).status, "the fold after it was still checked")
        assertEquals(strip(before), strip(tree()))
        assertEquals(1, alerts.size(), alerts.toString())
        assertTrue(alerts[0].contains(out.proposalId as String), alerts[0])
    }

    /**
     * Fix round 2, item 4: the real CONCLUDE step, as a scheduled automation runs it (no one signed in, the run's tenant
     * published by withSystemTenant), concludes the run's result with the folded tree and reverts the fold over its cap.
     */
    @Test
    void nextRunCheckRunsThroughConcludeStep() {
        List<Map> before = tree()
        Map out = fold(candidate())
        assertEquals("APPLIED", out.status)
        String compareScopeId = asSystem(ec) {
            ec.entity.find("darpan.rule.RuleSetCompareScope").condition("ruleSetId", runId).useCache(false).list().find().compareScopeId as String
        }
        runResult("TF_STEP")
        // Ten closed memos with a total of 0: the folded node concludes them all (folded 2, so the cap is 7).
        File doc = File.createTempFile("tree-fold-step", ".json")
        List<String> rows = (1..10).collect { int i ->
            JsonOutput.toJson([diffType: "FINDING", primaryId: "M-${i}".toString(), data: [tranId: "M-${i}".toString(), status: "Closed", total: "0"]])
        }
        doc.text = '{\n"metadata":{"file1Label":"NetSuite"},\n"summary":{"totalDifferences":10},\n"differences":[\n' + rows.join(",\n") + "]\n}\n"
        Map concluded = null
        try {
            asScheduler {
                assertNull(TenantAccessSupport.currentActiveTenantUserGroupId(ec), "no one signed in")
                concluded = (Map) TenantAccessSupport.withSystemTenant(MINE) { ->
                    RunConclusionStep.runIfConfigured([ec: ec, compareScopeId: compareScopeId, diffFile: doc, runResultId: "TF_STEP",
                            stepCtx: [companyUserGroupId: MINE]])
                }
            }
        } finally {
            doc.delete()
        }
        assertEquals(10, (concluded?.counts as Map)?.get(FOLDED), concluded?.toString())
        assertEquals("REVERTED", proposal(out.proposalId).status)
        assertEquals(strip(before), strip(tree()))
        assertEquals(1, alerts.size(), alerts.toString())
        assertTrue(alerts[0].contains("10 rows of ${FOLDED}"), alerts[0])
        def step = asSystem(ec) {
            ec.entity.find(STEP).condition("reconciliationRunResultId", "TF_STEP").condition("stageCode", "CONCLUDE").useCache(false).list().find()
        }
        assertEquals("AUT_STAT_SUCCESS", step?.statusEnumId, "the conclude step itself succeeded")
    }

    // ------------------------------------------------------------------ helpers

    /** The LOOP session as isLoopCliSession reads it (its shared-map memo); restore removes it. */
    private void loopOn() { CliAuthSupport.sharedMap(ec).put(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY, true) }

    /** As the scheduler runs a job: no one signed in, anonymous; the test's session is put back after. */
    private void asScheduler(Closure work) {
        ec.user.logoutUser()
        ec.user.loginAnonymousIfNoUser()
        try {
            work.call()
        } finally {
            actAs()
        }
    }

    /** The live tree plus a node of FOLDED. */
    private List<Map> candidate() {
        return tree() + [[key: "new", conclusion: FOLDED, bucket: "FINDING",
                          conditions: [[subject: "FILE_1", presence: "KEPT", field: "total", operator: "LT", values: ["0.01"], checkLabel: "total LT 0.01"]]]]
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
                    borrowsBefore: [(FOLDED): 2], borrowsAfter: [:], treeRowsAfter: [(FOLDED): 2, (KEPT): 4],
                    borrowedSides: [(FOLDED): [[FILE_1: [presence: "KEPT", record: [tranId: "M-1", status: "Closed", total: "0"]], asOf: System.currentTimeMillis()]]]] + changes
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

    private List<Map> tree(String savedRunId = runId) {
        Map out = ec.service.sync().name("facade.RunConclusionFacadeServices.get#RunConclusions").parameters([savedRunId: savedRunId]).call()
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
