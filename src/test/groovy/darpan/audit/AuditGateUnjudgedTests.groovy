package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-447 (9), Malbon RS_100511 run 104086: the missing-diff pass's 5% gate leaves out only the rows EVERY check of the
 * window leaves unjudged, so a row one check could raise a finding from is still counted and looked up.
 */
class AuditGateUnjudgedTests {

    @Test
    void onlyRowsEveryCheckLeavesUnjudgedAreLeftOut() {
        assertEquals(["E2"] as Set, AuditAutomationSupport.commonUnjudged([["E1", "E2"] as Set, ["E2", "E3"] as Set]))
    }

    @Test
    void aCheckThatJudgesEveryRowKeepsThemAll() {
        assertEquals([] as Set, AuditAutomationSupport.commonUnjudged([["E1"] as Set, [] as Set]))
        assertEquals([] as Set, AuditAutomationSupport.commonUnjudged([]))
    }

    @Test
    void oneCheckLeavesOutWhatItLeavesUnjudged() {
        assertEquals(["E1", "E2"] as Set, AuditAutomationSupport.commonUnjudged([["E1", "E2"] as Set]))
    }
}
