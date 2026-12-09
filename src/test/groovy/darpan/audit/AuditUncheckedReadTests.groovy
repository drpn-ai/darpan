package darpan.audit

import org.junit.jupiter.api.Test

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-447 (4). Aditi 2026-12-02: "nothing should be left unchecked EVER". A side a verify pass left unchecked (a lookup
 * that failed twice, a sweep that could not finish) is read partial: the check closes nothing and reads again next run,
 * where it used to be a complete run with rows "left as reported".
 */
class AuditUncheckedReadTests {

    private static final Timestamp NOW = Timestamp.valueOf("2026-12-02 10:00:00")
    private static final Map OMS = [systemEnumId: "OMS_RETURNS_GQL"], SHOPIFY = [systemEnumId: "SHOPIFY_RETURN_REFS"]

    @Test
    void aSideLeftUncheckedIsReadPartialAndTheOtherSideIsNot() {
        Map reconcile = [uncheckedBySide: [FILE_1: ["The return presence check could not look up 22 order(s) in HotWax OMS."]]]
        List<Map> reads = AuditAutomationSupport.sourceReads(OMS, SHOPIFY, [recordCount: 10], [recordCount: 5], null, NOW,
                [reconcileResult: reconcile])
        assertEquals(["AUDSR_PARTIAL", "AUDSR_COMPLETE"], reads*.statusEnumId)
        assertEquals("The return presence check could not look up 22 order(s) in HotWax OMS.", reads[0].reason)
    }

    @Test
    void aGapOnNoSideMakesEveryReadPartialBesideAnOlderFindingNotReadAgain() {
        Map reconcile = [uncheckedBySide: [ANY: ["The exchange presence check could not finish."]]]
        List<Map> reads = AuditAutomationSupport.sourceReads(OMS, SHOPIFY, [recordCount: 10, recheckFailure: "3 older findings were not read again."],
                [recordCount: 5], null, NOW, [reconcileResult: reconcile])
        assertEquals(["AUDSR_PARTIAL", "AUDSR_PARTIAL"], reads*.statusEnumId)
        assertEquals("3 older findings were not read again. The exchange presence check could not finish.", reads[0].reason)
    }

    /** DAR-BE-401 (Q1, Aditi 2026-12-09): a pass that names the rows it could not check leaves the read complete, and says so. */
    @Test
    void aSideWhosePassNamedItsUncheckedRowsReadsCompleteWithTheReason() {
        Map reconcile = [uncheckedRowsBySide: [FILE_1: [reasons: ["The return presence check could not look up 22 order(s) in HotWax OMS."],
                                                        rowIds: ["R1"]]]]
        List<Map> reads = AuditAutomationSupport.sourceReads(OMS, SHOPIFY, [recordCount: 10], [recordCount: 5], null, NOW,
                [reconcileResult: reconcile])
        assertEquals(["AUDSR_COMPLETE", "AUDSR_COMPLETE"], reads*.statusEnumId)
        assertEquals("The return presence check could not look up 22 order(s) in HotWax OMS. Those records stay open.", reads[0].reason)
        Map status = AuditCheckStatus.derive(reads, null, [OMS_RETURNS_GQL: [enumTypeId: "DarpanSystemSource", parentEnumId: "OMS"],
                                                           SHOPIFY_RETURN_REFS: [enumTypeId: "DarpanSystemSource", parentEnumId: "SHOPIFY"]], "C")
        assertEquals("AUDCS_RAN", status.checkStatusEnumId)
        assertEquals("The OMS read: The return presence check could not look up 22 order(s) in HotWax OMS. Those records stay open.", status.reason)
    }

    @Test
    void aPassThatCheckedEverythingLeavesTheReadsComplete() {
        List<Map> reads = AuditAutomationSupport.sourceReads(OMS, SHOPIFY, [recordCount: 10], [recordCount: 5], null, NOW,
                [reconcileResult: [uncheckedBySide: [:]]])
        assertEquals(["AUDSR_COMPLETE", "AUDSR_COMPLETE"], reads*.statusEnumId)
    }
}
