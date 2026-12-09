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

    /** The fix Malbon wrote for CONC_100572 (node 40), which the tenant's catalog of written fixes holds. */
    private static final String FIX_40 = (String) fixture("applied")[3].fix

    /**
     * RS_100714 with node 40 as a fold drafts it: the hand-saved node, its condition labelled by its own field, operator and
     * value (a fold writes no words of its own).
     */
    private static List<Map> folded() {
        List<Map> tree = copy(fixture("applied"))
        tree[3].conditions.each { Map c -> c.checkLabel = TreeFoldGate.checkLabelOf(c) }
        return tree
    }

    /** RS_100714 before and with node 40, 4 borrows of CONC_100572, the backtest saying nothing moves. */
    private static Map facts(Map overrides = [:]) {
        Map base = [savedRunId: RUN, code: CODE, before: fixture("before"), after: folded(), knownFixes: [FIX_40],
                    backtest: [supported: true, reason: null, closed: [], opened: [], recausedRecords: [],
                               borrowsBefore: [(CODE): 2], borrowsAfter: [:], treeRowsAfter: [(CODE): 2, CONC_100969: 3],
                               // the two $0 Shopify orders that borrowed CONC_100572, as the tree read them
                               borrowedSides: [(CODE): [[FILE_1: [presence: "KEPT", record: [totalPrice: "0.00", sourceName: "web"]], asOf: NOW],
                                                        [FILE_1: [presence: "KEPT", record: [totalPrice: "0.00", sourceName: "pos"]], asOf: NOW]]]],
                    borrowCount: 4, foldsTodayRun: 0, foldsTodayTenant: 0, lastRefusedAt: null, now: NOW]
        return base + overrides
    }

    private static TreeFoldGate.Refusal refused(List<Map> after, Map more = [:]) {
        return TreeFoldGate.refusal(facts([after: after] + more), ON)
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
        List<Map> after = copy(folded()).findAll { it.outcome != "HIDE" }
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
        assertEquals("ROWS_LEFT_UNFOLDED", r?.code, r?.toString())
        // The last result must show the borrow at all, or there is nothing to test the fold on.
        assertEquals("NOT_ON_LAST_RESULT", TreeFoldGate.refusal(facts(backtest: backtestWith(borrowsBefore: [:])), ON)?.code)
        // An unsupported backtest checks nothing.
        assertEquals("BACKTEST_UNSUPPORTED", TreeFoldGate.refusal(facts(backtest: [supported: false, reason: "NO_LANDED_EXTRACT"]), ON)?.code)
    }

    @Test
    void foldAddingHideRefused() {
        List<Map> after = copy(folded())
        after[3].outcome = "HIDE"
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(after: after), ON)
        assertEquals("HIDE_ADDED", r?.code, r?.toString())
        // A folded node takes the outcome the borrow gave: none here, since no CONC_100572 node was EXPECTED.
        after[3].outcome = "EXPECTED"
        assertEquals("OUTCOME_CHANGES", TreeFoldGate.refusal(facts(after: after), ON)?.code)
    }

    @Test
    void foldAheadOfHideRefused() {
        // Node 40 placed before the HIDE node 30 moves node 30.
        List<Map> after = copy(folded())
        after = [after[0], after[1], after[3], after[2]]
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(after: after), ON)
        assertEquals("AT_OR_AHEAD_OF_HIDE", r?.code, r?.toString())
        // Editing a node ahead of the last HIDE node is refused the same way.
        List<Map> edited = copy(folded())
        edited[1].fix = "Something else"
        assertEquals("AT_OR_AHEAD_OF_HIDE", TreeFoldGate.refusal(facts(after: edited), ON)?.code)
        // A node under a HIDE node is refused.
        List<Map> under = copy(folded())
        under[3].parent = "30"
        under[3].bucket = null
        assertEquals("UNDER_HIDE", TreeFoldGate.refusal(facts(after: under), ON)?.code)
    }

    @Test
    void otherCausesStayAsTheyAre() {
        // Only nodes of the folded code may be added or changed; another code's node is kept as it is, and none is removed.
        List<Map> before = copy(fixture("before")).findAll { it.outcome != "HIDE" }
        List<Map> after = copy(folded()).findAll { it.outcome != "HIDE" }
        after[0].conditions = []
        assertEquals("OTHER_NODE_CHANGED", TreeFoldGate.refusal(facts(before: before, after: after), ON)?.code)
        assertEquals("OTHER_NODE_CHANGED", TreeFoldGate.refusal(facts(before: before, after: [after[1]]), ON)?.code)
        // No node of the code changes: nothing is folded.
        assertEquals("NOTHING_FOLDED", TreeFoldGate.refusal(facts(after: fixture("before")), ON)?.code)
    }

    /** Fix round 1, item 1: a fold the next run would revert on the same rows is refused, not applied and reverted daily. */
    @Test
    void foldThatWouldHitTheCapRefused() {
        // 60 rows of the code on the last result alone: the next run's cap is min(50, 120) = 50, so the same rows revert it.
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(backtest: backtestWith(treeRowsAfter: [(CODE): 60])), ON)
        assertEquals("WOULD_REVERT", r?.code, r?.toString())
        assertFalse(r.held, "recorded, and the code is not tried on the run again for retryAfterDays")
        assertNull(TreeFoldGate.refusal(facts(backtest: backtestWith(treeRowsAfter: [(CODE): 50])), ON), "50 is within its own cap")
    }

    /** Fix round 1, item 2: a folded node sets its conditions, cause, bucket and outcome, and nothing that runs or reads as words. */
    @Test
    void foldedNodeWithEngineRefused() {
        List<Map> after = copy(folded())
        after[3].engine = "BRAIN"
        TreeFoldGate.Refusal r = refused(after)
        assertEquals("NOT_ONLY_CONDITIONS", r?.code, r?.toString())
        assertFalse(r.held)
        after[3].engine = null
        after[3].owner = "CHK_ORDERS"
        assertEquals("NOT_ONLY_CONDITIONS", refused(after)?.code, "an owner hands rows to another check")
        after[3].owner = null
        after[3].question = "Was the order free?"
        assertEquals("NOT_ONLY_CONDITIONS", refused(after)?.code, "a question is words the fold would write")
    }

    @Test
    void foldedNodeWithFilterRefused() {
        List<Map> after = copy(folded())
        after[3].suggestedFilterJson = '{"fileSide":"FILE_1","fieldExpression":"totalPrice","operator":"LT","values":["0.01"]}'
        assertEquals("NOT_ONLY_CONDITIONS", refused(after)?.code)
        // A node of the code a person already gave a question and filter keeps them when the fold widens it: the fold set neither.
        List<Map> before = copy(fixture("before")) + [narrower(question: "Was the order free?", suggestedFilterJson: '{"fileSide":"FILE_1"}')]
        List<Map> widened = copy(before)
        widened[3].conditions = [widened[3].conditions[0]]
        assertNull(refused(widened, [before: before]))
        widened[3].question = "Another question"
        assertEquals("NOT_ONLY_CONDITIONS", refused(widened, [before: before])?.code)
    }

    @Test
    void foldedNodeWithModelFixRefused() {
        List<Map> after = copy(folded())
        after[3].fix = "Ask the store why order {recordKey} was free, then send it to NetSuite."
        TreeFoldGate.Refusal r = refused(after)
        assertEquals("FIX_NOT_COPIED", r?.code, r?.toString())
        assertFalse(r.held)
        // The person's fix itself, when the tenant has written it nowhere: not copied from anything, so refused too.
        assertEquals("FIX_NOT_COPIED", refused(copy(folded()), [knownFixes: []])?.code)
        // A condition's label is words too: its own field, operator and value, or copied from the same condition in the tree.
        List<Map> labelled = copy(folded())
        labelled[3].conditions[0].checkLabel = "Order total is 0"
        assertEquals("CHECK_LABEL_NOT_COPIED", refused(labelled)?.code)
        assertEquals("totalPrice LT 0.01", TreeFoldGate.checkLabelOf(folded()[3].conditions[0] as Map))
        assertEquals("FILE_2 MISSING", TreeFoldGate.checkLabelOf([subject: "FILE_2", presence: "MISSING"]))
    }

    @Test
    void foldedNodeCopiesExistingFix() {
        // No fix at all applies.
        List<Map> blank = copy(folded())
        blank[3].fix = null
        assertNull(refused(blank, [knownFixes: []]))
        // The fix the tenant wrote for the code (its catalog of written fixes) applies, as in facts().
        assertNull(TreeFoldGate.refusal(facts(), ON))
        // A node of the code already in the tree: widening it keeps its fix, and its labels come from the same conditions.
        List<Map> before = copy(fixture("before")) + [narrower()]
        List<Map> widened = copy(before)
        widened[3].conditions = [widened[3].conditions[0]]
        assertNull(refused(widened, [before: before, knownFixes: []]))
        // A second node of the code copies that fix verbatim.
        List<Map> added = copy(before) + [[key: "new", parent: null, conclusion: CODE, bucket: "MISSING_FROM_FILE_2", fix: "Send it to NetSuite.",
                                           conditions: [[subject: "FILE_1", presence: "KEPT", field: "totalPrice", operator: "LT", values: ["0.01"],
                                                         checkLabel: "Order total is 0"]]]]
        assertNull(refused(added, [before: before, knownFixes: []]))
        added[4].fix = "Send it to NetSuite!"
        assertEquals("FIX_NOT_COPIED", refused(added, [before: before, knownFixes: []])?.code, "verbatim, or refused")
    }

    /**
     * Fix round 2, item 2: every value a fold writes in a list is needed, matching at least one row that borrowed the code on
     * the last result (the backtest's borrowedSides); a word the model added that matches no row is refused.
     */
    @Test
    void foldWithAnUnusedValueRefused() {
        List<Map> borrowed = [[FILE_1: [presence: "KEPT", record: [sourceName: "web", totalPrice: "0.00"]], asOf: NOW],
                              [FILE_1: [presence: "KEPT", record: [sourceName: "pos", totalPrice: "0.00"]], asOf: NOW]]
        Map backtest = backtestWith(borrowedSides: [(CODE): borrowed])
        List<Map> after = copy(folded())
        Map source = [subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "sourceName", operator: "IN",
                      values: ["web", "POS"]]
        after[3].conditions = after[3].conditions + [source + [checkLabel: TreeFoldGate.checkLabelOf(source)]]
        assertNull(refused(after, [backtest: backtest]), "both values match a borrowed row (IN reads case as the tree does)")

        after[3].conditions[1].values = ["web", "pos", "marketplace"]
        after[3].conditions[1].checkLabel = TreeFoldGate.checkLabelOf(after[3].conditions[1] as Map)
        TreeFoldGate.Refusal r = refused(after, [backtest: backtest])
        assertEquals("UNUSED_VALUE", r?.code, r?.toString())
        assertTrue(r.why.contains("marketplace"), r.why)
        assertFalse(r.held, "recorded, like any invariant refusal")
        // With no borrowed evidence at all, no value can be shown to be needed.
        assertEquals("UNUSED_VALUE", refused(after)?.code)
        // A NOT_IN value matches no borrowed row by its nature (the row would still borrow), so a fold writes none.
        List<Map> negated = copy(folded())
        Map notMarketplace = source + [operator: "NOT_IN", values: ["marketplace"]]
        negated[3].conditions = negated[3].conditions + [notMarketplace + [checkLabel: TreeFoldGate.checkLabelOf(notMarketplace)]]
        assertEquals("UNUSED_VALUE", refused(negated, [backtest: backtest])?.code)
        // Fix round 3, item 1: the value is read as the condition reads it. A KEPT condition's value is needed only when a
        // borrowed row's KEPT record carries it; here NetSuite's Closed record was set aside (EXCLUDED).
        List<Map> excludedOnly = [[FILE_1: [presence: "KEPT", record: [totalPrice: "0.00"]], FILE_2: [presence: "EXCLUDED", record: [status: "Closed"]], asOf: NOW]]
        Map backtest2 = backtestWith(borrowedSides: [(CODE): excludedOnly])
        Map keptClosed = [subject: "FILE_2", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "status", operator: "IN", values: ["Closed"]]
        List<Map> onFile2 = copy(folded())
        onFile2[3].conditions = onFile2[3].conditions + [keptClosed + [checkLabel: TreeFoldGate.checkLabelOf(keptClosed)]]
        assertEquals("UNUSED_VALUE", refused(onFile2, [backtest: backtest2])?.code, "it matches only an EXCLUDED record")
        Map excludedClosed = keptClosed + [presence: "EXCLUDED"]
        onFile2[3].conditions[1] = excludedClosed + [checkLabel: TreeFoldGate.checkLabelOf(excludedClosed)]
        assertNull(refused(onFile2, [backtest: backtest2]), "read as EXCLUDED, the same value is needed")
    }

    /**
     * Fix round 3, item 2: every operator that carries values is probed, not only lists: a single IN value (the tree's
     * equals) and a threshold each hold for a borrowed row, or the fold is refused.
     */
    @Test
    void foldWithAnUnusedEqValueRefused() {
        Map marketplace = [subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "sourceName", operator: "IN",
                           values: ["marketplace"]]
        List<Map> after = copy(folded())
        after[3].conditions = after[3].conditions + [marketplace + [checkLabel: TreeFoldGate.checkLabelOf(marketplace)]]
        TreeFoldGate.Refusal r = refused(after)
        assertEquals("UNUSED_VALUE", r?.code, r?.toString())
        assertTrue(r.why.contains("marketplace"), r.why)
        after[3].conditions[1] = marketplace + [values: ["web"], checkLabel: "sourceName IN web"]
        assertNull(refused(after), "web is a borrowed order's source")

        // RS_100714's own threshold: LT 0.01 lets the $0 orders under it; LT 0 lets none, so the 0 is a value no row needed.
        assertNull(TreeFoldGate.refusal(facts(), ON))
        List<Map> lower = copy(folded())
        lower[3].conditions[0].values = ["0"]
        lower[3].conditions[0].checkLabel = TreeFoldGate.checkLabelOf(lower[3].conditions[0] as Map)
        assertEquals("UNUSED_VALUE", refused(lower)?.code)
        assertEquals("UNUSED_VALUE", TreeFoldGate.refusal(facts(backtest: backtestWith(borrowedSides: [:])), ON)?.code,
                "with no borrowed evidence even LT 0.01 is not shown to be needed")
    }

    /**
     * Final review item 7: a borrowed row with no asOf (the instant it was concluded) vouches for no value: never read as now,
     * so UNUSED_VALUE fails closed. With its asOf the same fold applies.
     */
    @Test
    void borrowedRowWithoutAsOfVouchesForNothing() {
        List<Map> noAsOf = [[FILE_1: [presence: "KEPT", record: [totalPrice: "0.00", sourceName: "web"]]]]
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(backtest: backtestWith(borrowedSides: [(CODE): noAsOf])), ON)
        assertEquals("UNUSED_VALUE", r?.code, r?.toString())
        assertFalse(r.held)
        assertNull(TreeFoldGate.refusal(facts(backtest: backtestWith(borrowedSides: [(CODE): [noAsOf[0] + [asOf: NOW]]])), ON))
    }

    /** Final review A: what a refusal says names no borrow (Aditi 2026-12-08); a refused fold stores its code alone. */
    @Test
    void refusalWordsNameNoBorrow() {
        List<TreeFoldGate.Refusal> all = [TreeFoldGate.refusal(facts(borrowCount: 3), ON),
                TreeFoldGate.refusal(facts(backtest: backtestWith(borrowsAfter: [(CODE): 1])), ON),
                TreeFoldGate.refusal(facts(backtest: backtestWith(borrowsBefore: [:])), ON),
                TreeFoldGate.refusal(facts(backtest: backtestWith(borrowedSides: [:])), ON)]
        List<Map> expected = copy(folded())
        expected[3].outcome = "EXPECTED"
        all << TreeFoldGate.refusal(facts(after: expected), ON)
        all.each { TreeFoldGate.Refusal r ->
            assertNotNull(r)
            assertFalse(((r.code + " " + r.why + " " + r.stored()) =~ /(?i)borrow/).find(), r.toString())
            assertEquals("fold refused: ${r.code}".toString(), r.stored())
        }
    }

    /** A node of the code after the last HIDE node, narrower than node 40: free orders from the web only. */
    private static Map narrower(Map extra = [:]) {
        return [key: "40", parent: null, conclusion: CODE, bucket: "MISSING_FROM_FILE_2", fix: "Send it to NetSuite.", outcome: null,
                engine: null, suggestedFilterJson: null, owner: null, question: null,
                conditions: [[subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "totalPrice", operator: "LT",
                              values: ["0.01"], checkLabel: "Order total is 0"],
                             [subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "sourceName", operator: "IN",
                              values: ["web"], checkLabel: "Web order"]]] + extra
    }

    @Test
    void threeBorrowsNotEnough() {
        TreeFoldGate.Refusal r = TreeFoldGate.refusal(facts(borrowCount: 3), ON)
        assertEquals("NOT_PAST_THREE", r?.code, r?.toString())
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
