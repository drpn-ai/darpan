package darpan.reconciliation.conclusion

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-427. A cause that carries (carryNextRun Y; the CLI's node field is `carry`) holds its rows' keys for the next run.
 * Aditi 2026-12-09: a held row is shown as expected, so only an EXPECTED cause carries.
 */
class RunConclusionCarryTests {

    private static final Closure<String> LABELS = { String id -> id == "CONC_X" ? "Fulfilled in the last hour" : null }

    private static Map node(Map extra) {
        return [key: "80", conclusion: "CONC_X", bucket: "RULE",
                conditions: [[subject: "FILE_2", presence: "KEPT", checkLabel: "In Shopify"]]] + extra
    }

    @Test
    void anExpectedNodeSavesThatItCarries() {
        Map r = RunConclusionAuthoringSupport.toRows([node(outcome: "EXPECTED", carry: "y")], false, LABELS)
        assertEquals([], r.errors)
        assertEquals("Y", r.rows[0].carryNextRun)
        assertEquals("Y", RunConclusionAuthoringSupport.toRows([node(outcome: "EXPECTED", carry: true)], false, LABELS).rows[0].carryNextRun)
    }

    @Test
    void onlyAnExpectedNodeCarries() {
        // a hidden row is never shown, a counted row is a finding: neither is a held row
        ["HIDE", null].each { String outcome ->
            Map r = RunConclusionAuthoringSupport.toRows([node(outcome: outcome, carry: "Y")], false, LABELS)
            assertNull(r.rows)
            assertEquals(["'Fulfilled in the last hour' carries its rows to the next run, so its outcome is EXPECTED."], r.errors)
        }
    }

    @Test
    void aCarryOtherThanYOrNIsRefused() {
        Map r = RunConclusionAuthoringSupport.toRows([node(outcome: "EXPECTED", carry: "maybe")], false, LABELS)
        assertNull(r.rows)
        assertEquals(["'Fulfilled in the last hour' has carry 'maybe'; it is Y or N, or blank."], r.errors)
    }

    @Test
    void aNodeThatDoesNotNameItKeepsItsPriorCarryAndNClearsIt() {
        Map prior = ["80": [conclusionEnumId: "CONC_X", outcome: "EXPECTED", carryNextRun: "Y"]]
        assertEquals("Y", RunConclusionAuthoringSupport.toRows([node([:])], false, prior, LABELS).rows[0].carryNextRun)
        assertNull(RunConclusionAuthoringSupport.toRows([node(carry: "N")], false, prior, LABELS).rows[0].carryNextRun)
    }

    @Test
    void theRunReadsTheCarryOffTheRule() {
        List<Map> rules = darpan.facade.reconciliation.RunConclusionStep.buildRules(
                [[sequenceNum: 10, conclusionEnumId: "CONC_X", outcome: "EXPECTED", carryNextRun: "Y"],
                 [sequenceNum: 20, conclusionEnumId: "CONC_Y", outcome: "EXPECTED"]], [], [:])
        assertEquals(["Y", null], rules*.carryNextRun)
    }
}
