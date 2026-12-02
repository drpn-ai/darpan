package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-444 (e). One order cause, two copies: gorjana R7 expected "Store sale returned in full right away" (CONC_100715) and
 * R1, over the same orders, did not, so R1 opened 150 $0 store sales R7 expected. Until the brain owns order causes
 * (DAR-BE-151), a cause one run expects that a sibling run does not is listed against the run that lacks it. Siblings read the
 * same systems about the same subject: R7 reads HotWax orders (OMS_GQL) and R1 HotWax order lines (OMS_ORDER_ITEMS_GQL), two
 * endpoints, but both are about orders. Pure; no Moqui boot.
 */
class AuditCauseGapsTests {

    private static Map rule(int seq, String conclusion, String outcome = null, String bucket = "MISSING_FROM_FILE_2", String owner = null) {
        return [sequenceNum: seq, conclusionEnumId: conclusion, appliesToBucket: bucket, outcome: outcome, ownerCheckCode: owner]
    }

    /** Each side as its root system and its check's record type, as gorjana's checks name them. */
    private static List<Map> sides(String type1, String system1, String type2, String system2) {
        return [[systemEnumId: system1, recordType: type1], [systemEnumId: system2, recordType: type2]]
    }

    private static final List<Map> R7 = sides("order", "OMS_GQL", "salesOrder", "NETSUITE_SUITEQL")
    private static final List<Map> R1 = sides("orderItem", "OMS_ORDER_ITEMS_GQL", "salesOrderLine", "NETSUITE_SUITEQL")
    private static final List<Map> R2 = sides("return", "OMS_RETURNS_GQL", null, "NETSUITE_SUITEQL")
    private static final List<Map> R9 = sides("return", "OMS_RETURNS_GQL", "creditMemo", "NETSUITE_SUITEQL")

    @Test
    void anOrderLineRunAndAnOrderRunAreSiblingsThoughTheyReadOtherEndpoints() {
        // The gap prod had on 2026-12-02: R7 expects CONC_100715, R1 lacked it.
        Map out = AuditSettingsSupport.causeGaps([R1: AuditSettingsSupport.sidesKey(R1), R7: AuditSettingsSupport.sidesKey(R7),
                                                  R2: AuditSettingsSupport.sidesKey(R2)],
                [R1: [rule(10, "CONC_PLACED_TODAY", "EXPECTED")],
                 R7: [rule(10, "CONC_PLACED_TODAY", "EXPECTED"), rule(20, "CONC_100715", "EXPECTED")],
                 R2: [rule(10, "CONC_RETURN_OPEN", "EXPECTED")]])
        assertEquals([R1: [[conclusion: "CONC_100715", expectedOn: ["R7"]]]], out, "R2 is about returns: no sibling of R1 or R7")
    }

    @Test
    void aSideWhoseRecordTypeIsNotNamedDoesNotSplitSiblings() {
        // R2 names no NetSuite record type; its HotWax side is about returns, as R9's is.
        Map out = AuditSettingsSupport.causeGaps([R2: AuditSettingsSupport.sidesKey(R2), R9: AuditSettingsSupport.sidesKey(R9)],
                [R2: [rule(10, "CONC_DC_PULLBACK", "EXPECTED")], R9: []])
        assertEquals([R9: [[conclusion: "CONC_DC_PULLBACK", expectedOn: ["R2"]]]], out)
    }

    @Test
    void aSiblingThatOwesAFixForTheCauseLacksTheExpectation() {
        // R1 names the cause but counts it: the same order is expected on R7 and a finding on R1.
        Map out = AuditSettingsSupport.causeGaps([R1: AuditSettingsSupport.sidesKey(R1), R7: AuditSettingsSupport.sidesKey(R7)],
                [R1: [rule(20, "CONC_100715")], R7: [rule(20, "CONC_100715", "EXPECTED")]])
        assertEquals([R1: [[conclusion: "CONC_100715", expectedOn: ["R7"]]]], out)
    }

    @Test
    void runsOverOtherSystemsOrNoNamedSubjectHaveNoSiblings() {
        List<Map> shopify = sides("order", "OMS_GQL", "order", "SHOPIFY")
        List<Map> untyped = sides(null, "OMS_GQL", null, "NETSUITE_SUITEQL")
        Map rules = [R7: [rule(20, "CONC_100715", "EXPECTED")], R4: [], NEW: []]
        assertEquals([:], AuditSettingsSupport.causeGaps([R7: AuditSettingsSupport.sidesKey(R7), R4: AuditSettingsSupport.sidesKey(shopify),
                                                          NEW: AuditSettingsSupport.sidesKey(untyped)], rules),
                "Shopify is another system; a check naming no record type says nothing about its subject")
    }

    @Test
    void aOneSidedRunHasNoSiblings() {
        assertNull(AuditSettingsSupport.sidesKey([[systemEnumId: "NETSUITE_SUITEQL", recordType: "salesOrderLine"]]))
        assertEquals([:], AuditSettingsSupport.causeGaps([R10: null, R7: AuditSettingsSupport.sidesKey(R7)],
                [R10: [], R7: [rule(20, "CONC_100715", "EXPECTED")]]))
    }

    @Test
    void aHandOffIsNotACauseItsSiblingsShare() {
        // R1's "Order not in NetSuite (R7 reports it)" names R7 as the check that reports those rows: R7 must not expect it.
        Map out = AuditSettingsSupport.causeGaps([R1: AuditSettingsSupport.sidesKey(R1), R7: AuditSettingsSupport.sidesKey(R7)],
                [R1: [rule(80, "CONC_100765", "EXPECTED", "MISSING_FROM_FILE_2", "approved-orders-not-in-netsuite")],
                 R7: [rule(170, "CONC_100040")]])
        assertEquals([:], out)
    }

    @Test
    void aCauseOnASideTheRunNeverJudgesIsNotLacking() {
        // R7 says every approved order reaches NetSuite (one direction): it has no node for NetSuite orders HotWax lacks, so
        // R1's "Billed, not completed" (MISSING_FROM_FILE_1) is not R7's to expect. Its own direction still is.
        Map out = AuditSettingsSupport.causeGaps([R1: AuditSettingsSupport.sidesKey(R1), R7: AuditSettingsSupport.sidesKey(R7)],
                [R1: [rule(70, "CONC_100715", "EXPECTED"), rule(90, "CONC_100026", "EXPECTED", "MISSING_FROM_FILE_1")],
                 R7: [rule(170, "CONC_100040")]])
        assertEquals([R7: [[conclusion: "CONC_100715", expectedOn: ["R1"]]]], out)
    }

    @Test
    void aRecordTypeReadsAsItsSubject() {
        assertEquals("order", AuditSettingsSupport.subjectOf("orderItem"))
        assertEquals("order", AuditSettingsSupport.subjectOf("salesOrderLine"))
        assertEquals("order", AuditSettingsSupport.subjectOf("salesOrder"))
        assertEquals("return", AuditSettingsSupport.subjectOf("rma"))
        assertEquals("creditMemo", AuditSettingsSupport.subjectOf("creditMemo"))
        assertNull(AuditSettingsSupport.subjectOf(" "))
    }
}
