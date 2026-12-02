package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-444 (e). One order cause, two copies: gorjana R7 expected "Store sale returned in full right away" (CONC_100715) and
 * R1, over the same HotWax orders and NetSuite sales orders, did not, so R1 opened 150 $0 store sales R7 expected. Until the
 * brain owns order causes (DAR-BE-151), a cause one run expects that another run over the same two endpoints does not is
 * listed against the run that lacks it. Pure; no Moqui boot.
 */
class AuditCauseGapsTests {

    private static Map rule(int seq, String conclusion, String outcome = null) {
        return [sequenceNum: seq, conclusionEnumId: conclusion, appliesToBucket: "MISSING_FROM_FILE_2", outcome: outcome]
    }

    private static final String ORDERS = "NETSUITE_SALES_ORDER|OMS_ORDERS"

    @Test
    void aCauseOneRunExpectsIsListedAgainstTheSiblingThatLacksIt() {
        Map out = AuditSettingsSupport.causeGaps([R1: ORDERS, R7: ORDERS, R2: "NETSUITE_RMA|OMS_RETURNS"],
                [R1: [rule(10, "CONC_PLACED_TODAY", "EXPECTED")],
                 R7: [rule(10, "CONC_PLACED_TODAY", "EXPECTED"), rule(20, "CONC_100715", "EXPECTED")],
                 R2: [rule(10, "CONC_RETURN_OPEN", "EXPECTED")]])
        assertEquals([R1: [[conclusion: "CONC_100715", expectedOn: ["R7"]]]], out, "R2 reads other records: no sibling")
    }

    @Test
    void aSiblingThatOwesAFixForTheCauseLacksTheExpectation() {
        // R1 names the cause but counts it: the same order is expected on R7 and a finding on R1.
        Map out = AuditSettingsSupport.causeGaps([R1: ORDERS, R7: ORDERS],
                [R1: [rule(20, "CONC_100715")], R7: [rule(20, "CONC_100715", "EXPECTED")]])
        assertEquals([R1: [[conclusion: "CONC_100715", expectedOn: ["R7"]]]], out)
    }

    @Test
    void aRunWhoseSidesAreNotKnownHasNoSiblings() {
        assertEquals([:], AuditSettingsSupport.causeGaps([R1: null, R7: ORDERS], [R1: [], R7: [rule(20, "CONC_100715", "EXPECTED")]]))
    }
}
