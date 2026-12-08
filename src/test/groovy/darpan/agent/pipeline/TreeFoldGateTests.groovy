package darpan.agent.pipeline

import darpan.facade.common.CliMethodAllowlist
import darpan.facade.common.LoopMethodAllowlist
import darpan.facade.common.RpcMethodFence
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonSlurper
import groovy.xml.XmlParser
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034 (A8). The fold's gate: a change that moves a cause from borrowing into the run's tree applies with no yes only
 * when no row's answer changes. Pure: no Moqui. The worked example is Malbon's RS_100714, whose $0 Shopify orders borrowed
 * CONC_100572 until node 40 (totalPrice LT 0.01) was saved by hand on 2026-12-08 (src/test/resources/agent/fold).
 */
class TreeFoldGateTests {

    private static final String RUN = "RS_100714"
    private static final String CODE = "CONC_100572"
    private static final long NOW = 1_765_200_000_000L
    private static final long DAY = 86_400_000L
    private static final TreeFoldGate.Settings ON = new TreeFoldGate.Settings(true, 1, 5, 7)

    private static List<Map> fixture(String name) {
        return (List<Map>) ((Map) new JsonSlurper().parse(TreeFoldGateTests.getResource("/agent/fold/RS_100714.${name}.json"))).conclusions
    }

    /** RS_100714 before and with node 40, 4 borrows of CONC_100572, the backtest saying nothing moves. */
    private static Map facts(Map overrides = [:]) {
        Map base = [savedRunId: RUN, code: CODE, kind: "CONCLUSION_ROWS", targetSavedRunId: RUN,
                    before: fixture("before"), after: fixture("applied"),
                    backtest: [supported: true, reason: null, closed: [], opened: [], recausedRecords: [],
                               borrowsBefore: [(CODE): 2], borrowsAfter: [:], treeRowsAfter: [(CODE): 2, CONC_100969: 3]],
                    borrowCount: 4, foldsTodayRun: 0, foldsTodayTenant: 0, lastRefusedAt: null, now: NOW]
        return base + overrides
    }

    private static Map backtestWith(Map changes) { return (Map) facts().backtest + changes }

    private static List<Map> copy(List<Map> tree) { return (List<Map>) new JsonSlurper().parseText(groovy.json.JsonOutput.toJson(tree)) }

    @Test
    void foldThatChangesNoAnswerApplies() {
        assertNull(TreeFoldGate.refusal(facts(), ON))
        // The prediction the next run is held to: rows the tree now concludes with the code, and its cap.
        assertEquals(2, TreeFoldGate.folded(facts().backtest as Map, CODE))
        assertEquals(7, TreeFoldGate.nextRunCap(2))
    }

    @Test
    void reorderThatRecausesARowRefused() {
        // A tree with no HIDE node, so the reorder is free; the backtest says one row would take another cause.
        List<Map> before = copy(fixture("before")).findAll { it.outcome != "HIDE" }
        List<Map> after = copy(fixture("applied")).findAll { it.outcome != "HIDE" }
        after = [after[1], after[0]]
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(before: before, after: after,
                backtest: backtestWith(recausedRecords: ["19066945929310"])), ON)
        assertEquals("RECAUSED", r?.code, r?.toString())
        assertFalse(r.held, "an invariant refusal is recorded and held off for retryAfterDays")
        // Without the recaused row, the same reorder applies.
        assertNull(TreeFoldGate.refusal(facts(before: before, after: after), ON))
        // A finding that would close or open is an answer that changes too.
        assertEquals("FINDINGS_MOVE", TreeFoldGate.refusal(facts(backtest: backtestWith(closed: ["F-1"])), ON)?.code)
    }

    @Test
    void foldLeavingABorrowRefused() {
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(backtest: backtestWith(borrowsAfter: [(CODE): 1])), ON)
        assertEquals("STILL_BORROWS", r?.code, r?.toString())
        // The last result must show the borrow at all, or the fold is not checked on it.
        assertEquals("NOT_ON_LAST_RESULT", TreeFoldGate.refusal(facts(backtest: backtestWith(borrowsBefore: [:])), ON)?.code)
        // An unsupported backtest checks nothing.
        assertEquals("BACKTEST_UNSUPPORTED", TreeFoldGate.refusal(facts(backtest: [supported: false, reason: "NO_LANDED_EXTRACT"]), ON)?.code)
    }

    @Test
    void foldAddingHideRefused() {
        List<Map> after = copy(fixture("applied"))
        after[3].outcome = "HIDE"
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(after: after), ON)
        assertEquals("HIDE_ADDED", r?.code, r?.toString())
        // A folded node takes the outcome the borrow gave: none here, since no CONC_100572 node was EXPECTED.
        after[3].outcome = "EXPECTED"
        assertEquals("OUTCOME_NOT_THE_BORROWS", TreeFoldGate.refusal(facts(after: after), ON)?.code)
    }

    @Test
    void foldAheadOfHideRefused() {
        // Node 40 placed before the HIDE node 30 moves node 30.
        List<Map> after = copy(fixture("applied"))
        after = [after[0], after[1], after[3], after[2]]
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(after: after), ON)
        assertEquals("AT_OR_AHEAD_OF_HIDE", r?.code, r?.toString())
        // Editing a node ahead of the last HIDE node is refused the same way.
        List<Map> edited = copy(fixture("applied"))
        edited[1].fix = "Something else"
        assertEquals("AT_OR_AHEAD_OF_HIDE", TreeFoldGate.refusal(facts(after: edited), ON)?.code)
        // A node under a HIDE node is refused.
        List<Map> under = copy(fixture("applied"))
        under[3].parent = "30"
        under[3].bucket = null
        assertEquals("UNDER_HIDE", TreeFoldGate.refusal(facts(after: under), ON)?.code)
    }

    @Test
    void otherCausesStayAsTheyAre() {
        // Only nodes of the folded code may be added or changed; another code's node is kept as it is, and none is removed.
        List<Map> before = copy(fixture("before")).findAll { it.outcome != "HIDE" }
        List<Map> after = copy(fixture("applied")).findAll { it.outcome != "HIDE" }
        after[0].conditions = []
        assertEquals("OTHER_NODE_CHANGED", TreeFoldGate.refusal(facts(before: before, after: after), ON)?.code)
        assertEquals("OTHER_NODE_CHANGED", TreeFoldGate.refusal(facts(before: before, after: [after[1]]), ON)?.code)
        // No node of the code changes: nothing is folded.
        assertEquals("NOTHING_FOLDED", TreeFoldGate.refusal(facts(after: fixture("before")), ON)?.code)
        // Only this run's conclusion rows.
        assertEquals("NOT_THIS_RUN", TreeFoldGate.refusal(facts(targetSavedRunId: "RS_1"), ON)?.code)
        assertEquals("NOT_THIS_RUN", TreeFoldGate.refusal(facts(kind: "FIX_TEXT"), ON)?.code)
    }

    @Test
    void threeBorrowsNotEnough() {
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(borrowCount: 3), ON)
        assertEquals("BORROWS", r?.code, r?.toString())
        assertTrue(r.held, "waiting for a fourth borrow is not a refusal to remember")
        assertNull(TreeFoldGate.refusal(facts(borrowCount: 4), ON))
        // Off refuses everything.
        assertEquals("OFF", TreeFoldGate.refusal(facts(), new TreeFoldGate.Settings(false, 1, 5, 7))?.code)
    }

    @Test
    void secondFoldSameDayRefused() {
        TreeFoldGate.Refusal run = TreeFoldGate.refusal(facts(foldsTodayRun: 1), ON)
        assertEquals("RUN_CAP", run?.code, run?.toString())
        assertTrue(run.held)
        assertEquals("TENANT_CAP", TreeFoldGate.refusal(facts(foldsTodayTenant: 5), ON)?.code)
        assertNull(TreeFoldGate.refusal(facts(foldsTodayTenant: 4), ON))
        assertNull(TreeFoldGate.refusal(facts(foldsTodayRun: 1), new TreeFoldGate.Settings(true, 2, 5, 7)))
    }

    @Test
    void refusedFoldNotRetriedForSevenDays() {
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(lastRefusedAt: NOW - 6 * DAY), ON)
        assertEquals("REFUSED_LATELY", r?.code, r?.toString())
        assertTrue(r.held)
        assertEquals("REFUSED_LATELY", TreeFoldGate.refusal(facts(lastRefusedAt: NOW - 7 * DAY + 1), ON)?.code)
        assertNull(TreeFoldGate.refusal(facts(lastRefusedAt: NOW - 7 * DAY), ON))
    }

    @Test
    void nextRunCapFormula() {
        assertEquals(5, TreeFoldGate.nextRunCap(0))
        assertEquals(7, TreeFoldGate.nextRunCap(2))
        assertEquals(10, TreeFoldGate.nextRunCap(5))
        assertEquals(40, TreeFoldGate.nextRunCap(20))
        assertEquals(50, TreeFoldGate.nextRunCap(30))
        assertFalse(TreeFoldGate.overCap(2, 7))
        assertTrue(TreeFoldGate.overCap(2, 8))
    }

    @Test
    void notInAnyCliAllowlist() {
        String method = TreeFold.SERVICE
        [CliMethodAllowlist.ALLOWED, CliMethodAllowlist.EXCLUDED, LoopMethodAllowlist.ALLOWED].each { Set<String> list ->
            assertFalse(list.contains(method), method)
        }
        // Not a remote namespace, so the JSON-RPC fence refuses it whatever key calls.
        assertNotNull(RpcMethodFence.rejection("/rpc/json", [method: method]))
        // And the service itself is in-JVM only.
        File xml = ReconciliationSmokeTestSupport.resolveBackendRoot()
                .resolve("runtime/component/darpan/service/audit/TreeFoldServices.xml").toFile()
        Node service = new XmlParser().parse(xml).service.find { it.@verb == "apply" && it.@noun == "TreeFold" } as Node
        assertNotNull(service, "apply#TreeFold is defined in ${xml}")
        assertEquals("false", service.@"allow-remote")
    }
}
