package darpan.agent.pipeline

import darpan.config.DarpanSettings
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/** DAR-OPS-034: what a self-starting loop may apply on its own (spec 2026-12-07-agent-loops-design.md section 6). Pure: no Moqui. */
class LoopApplyPolicyTests {

    private static LoopApplyPolicy.Settings settings(Map overrides = [:]) {
        Map base = [enabled: true, kinds: ["CONCLUSION_ROWS", "FIX_TEXT", "REASON_PRIORITY"] as Set, maxRecaused: 50, dailyCap: 5,
                    tenants: ["T1"] as Set]
        Map m = base + overrides
        return new LoopApplyPolicy.Settings(m.enabled as boolean, m.kinds as Set<String>, m.maxRecaused as int, m.dailyCap as int,
                m.tenants as Set<String>)
    }

    private static Map proposal(Map overrides = [:]) {
        return [kind: "CONCLUSION_ROWS", tenantId: "T1", provenanceStatus: "PASS", addedCodes: ["C1"] as Set, isRevert: false] + overrides
    }

    private static Map backtest(Map overrides = [:]) {
        return [supported: true, recaused: ["F1", "F2"], closed: [], opened: [], limits: ["LATEST_WINDOW_ONLY"]] + overrides
    }

    private static String refusal(Map p = proposal(), Map b = backtest(), int appliedToday = 0, Set<String> established = ["C1"] as Set,
                                  LoopApplyPolicy.Settings s = settings()) {
        return LoopApplyPolicy.refusal(p, b, appliedToday, established, s)
    }

    private static void refused(String reason) {
        assertNotNull(reason, "expected a refusal")
        assertTrue(reason.startsWith("LOOP_POLICY:"), reason)
    }

    @BeforeEach void setUp() { DarpanSettings.resetForTest(); DarpanSettings.rowLoader = { -> [:] as Map<String, Map> } }
    @AfterEach void tearDown() { DarpanSettings.resetForTest() }

    @Test void "allows the base case"() { assertNull(refusal()) }

    @Test void "refuses when disabled"() { refused(refusal(proposal(), backtest(), 0, ["C1"] as Set, settings(enabled: false))) }

    @Test void "refuses a tenant not enabled"() { refused(refusal(proposal(tenantId: "T2"))) }

    /** Final review B: the undo of a person's change is refused whatever else holds; the undo of an automatic one is not. */
    @Test void "refuses the revert of a person's change, even under every cap"() {
        String r = refusal(proposal(revertsPerson: true))
        refused(r)
        assertTrue(r.contains("never undoes a person's change"), r)
        assertNull(refusal(proposal(isRevert: true), backtest(), 99), "an automatic change's undo skips the cap")
    }

    @Test void "refuses a kind not listed"() { refused(refusal(proposal(kind: "EXPECTED_CAUSES"))) }

    @Test void "refuses blocked provenance"() { refused(refusal(proposal(provenanceStatus: "BLOCKED"))) }

    @Test void "refuses an unsupported backtest"() { refused(refusal(proposal(), backtest(supported: false, reason: "NEEDS_LIVE_LOOKUP", recaused: []))) }

    @Test void "refuses when any finding closes"() { refused(refusal(proposal(), backtest(closed: ["F9"]))) }

    @Test void "refuses when any finding opens"() { refused(refusal(proposal(), backtest(opened: ["K1"]))) }

    @Test void "refuses over max recaused"() { refused(refusal(proposal(), backtest(recaused: (1..51).collect { "F$it".toString() }))) }

    @Test void "allows exactly max recaused"() { assertNull(refusal(proposal(), backtest(recaused: (1..50).collect { "F$it".toString() }))) }

    @Test void "refuses zero recaused"() { refused(refusal(proposal(), backtest(recaused: []))) }

    @Test void noAuditRunCountsRecausedRecords() {
        // DAR-OPS-034 (B6): a run in no audit has no findings, so its records whose cause changes are what moves.
        Map noAudit = backtest(statements: [], recaused: [], recausedRecords: ["O-1", "O-2"])
        assertNull(refusal(proposal(), noAudit))
        refused(refusal(proposal(), backtest(statements: [], recaused: [], recausedRecords: [])))
        refused(refusal(proposal(), backtest(statements: [], recaused: [], recausedRecords: (1..51).collect { "O-$it".toString() })))
        assertNull(refusal(proposal(), backtest(statements: [], recaused: [], recausedRecords: (1..50).collect { "O-$it".toString() })))
        // A run that counts toward a statement still counts findings, whatever its records do; so does a backtest naming none.
        refused(refusal(proposal(), backtest(statements: ["S1"], recaused: [], recausedRecords: ["O-1"])))
        refused(refusal(proposal(), backtest(recaused: [], recausedRecords: ["O-1"])))
    }

    @Test void "refuses uncomputed limits"() {
        refused(refusal(proposal(), backtest(limits: ["OPENED_NOT_COMPUTED"])))
        refused(refusal(proposal(), backtest(limits: ["WIDENING_NOT_COMPUTED"])))
        refused(refusal(proposal(), backtest(reason: "OPENED_NOT_COMPUTED")))
    }

    @Test void "refuses a new cause code"() { refused(refusal(proposal(addedCodes: ["C2"] as Set))) }

    @Test void "refuses at the daily cap"() { refused(refusal(proposal(), backtest(), 5)) }

    @Test void "allows fix text, which is display only"() {
        assertNull(refusal(proposal(kind: "FIX_TEXT", addedCodes: [] as Set),
                [supported: true, reason: "DISPLAY_ONLY", recaused: [], closed: [], opened: [], limits: []]))
    }

    @Test void "a revert is allowed even at the cap and for a kind off the list"() {
        assertNull(refusal(proposal(isRevert: true, kind: "EXCLUSION_FILTER"), backtest(supported: false, recaused: []), 5,
                [] as Set, settings(dailyCap: 0)))
    }

    @Test void "a revert is still refused when loops are disabled"() {
        refused(refusal(proposal(isRevert: true), backtest(), 0, ["C1"] as Set, settings(enabled: false)))
    }

    @Test void "current reads the catalog defaults"() {
        LoopApplyPolicy.Settings s = LoopApplyPolicy.current()
        assertFalse(s.enabled)
        assertEquals(["CONCLUSION_ROWS", "FIX_TEXT", "REASON_PRIORITY"] as Set, s.kinds)
        assertEquals(50, s.maxRecaused)
        assertEquals(5, s.dailyCap)
        assertEquals([] as Set, s.tenants)
    }

    @Test void "current reads rows, trimming the lists"() {
        DarpanSettings.rowLoader = { -> [
                (LoopApplyPolicy.ENABLED): [settingValue: "true"],
                (LoopApplyPolicy.TENANTS): [settingValue: " T1, T2 ,"],
                (LoopApplyPolicy.KINDS)  : [settingValue: "FIX_TEXT"]] as Map<String, Map> }
        LoopApplyPolicy.Settings s = LoopApplyPolicy.current()
        assertTrue(s.enabled)
        assertEquals(["T1", "T2"] as Set, s.tenants)
        assertEquals(["FIX_TEXT"] as Set, s.kinds)
    }
}
