package darpan.reconciliation.conclusion

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-444 (d). A node that says "not mine" names the check that reports its rows (ownerCheckCode, its checkCode), so a row that check never
 * reports can stay with this one (gorjana R1 handed missing exchange orders to R7, which set exchanges aside: 19 orders
 * reported by no statement). Users never see it; the CLI's node field is `owner`.
 */
class RunConclusionOwnerTests {

    private static final Closure<String> LABELS = { String id -> id == "CONC_X" ? "Order not in NetSuite" : null }

    private static Map node(Map extra) {
        return [key: "80", conclusion: "CONC_X", bucket: "MISSING_FROM_FILE_2",
                conditions: [[subject: "FILE_1", presence: "KEPT", checkLabel: "In HotWax"]]] + extra
    }

    @Test
    void anExpectedNodeSavesTheCheckThatReportsItsRows() {
        Map r = RunConclusionAuthoringSupport.toRows([node(outcome: "EXPECTED", owner: " approved-orders ")], false, LABELS)
        assertEquals([], r.errors)
        assertEquals("approved-orders", r.rows[0].ownerCheckCode)
    }

    @Test
    void onlyAnExpectedNodeMayNameAnotherCheck() {
        // A counted row is this check's own finding; naming another check that reports it would report it twice.
        Map r = RunConclusionAuthoringSupport.toRows([node(owner: "approved-orders")], false, LABELS)
        assertNull(r.rows)
        assertEquals(["'Order not in NetSuite' names the check that reports its rows, so its outcome is EXPECTED."], r.errors)
    }

    @Test
    void aNodeThatDoesNotNameItKeepsItsPriorOwner() {
        Map prior = ["80": [conclusionEnumId: "CONC_X", outcome: "EXPECTED", ownerCheckCode: "approved-orders"]]
        Map r = RunConclusionAuthoringSupport.toRows([node([:])], false, prior, LABELS)
        assertEquals([], r.errors)
        assertEquals("approved-orders", r.rows[0].ownerCheckCode)
    }

    @Test
    void aBlankOwnerClearsIt() {
        Map prior = ["80": [conclusionEnumId: "CONC_X", outcome: "EXPECTED", ownerCheckCode: "approved-orders"]]
        Map r = RunConclusionAuthoringSupport.toRows([node(owner: "")], false, prior, LABELS)
        assertEquals([], r.errors)
        assertNull(r.rows[0].ownerCheckCode)
    }
}
