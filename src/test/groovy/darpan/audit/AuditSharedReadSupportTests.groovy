package darpan.audit

import groovy.json.JsonOutput
import darpan.reconciliation.automation.AutomationExtractStep
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotEquals

/**
 * DAR-BE-320. The shared morning read's key and stored result, without Moqui (the single flight itself is proved by
 * AuditMorningsSmokeTests.twoChecksOfOneMorningReadingTheSameSourceShareOneRead).
 */
class AuditSharedReadSupportTests {

    @AfterEach
    void reset() {
        AuditSharedReadSupport.resetForTests()
    }

    /** Two checks share a read only when everything the read depends on agrees: one day or one query apart, they do not. */
    @Test
    void theKeyHoldsEverythingTheReadDependsOn() {
        Timestamp from = Timestamp.valueOf("2026-11-01 00:00:00"), to = Timestamp.valueOf("2026-11-26 00:00:00")
        Timestamp start = Timestamp.valueOf("2026-11-25 00:00:00")
        List<Object> r10 = ["GORJANA", "extract#NetSuiteOrders", "NETSUITE_SUITEQL", '{"parameters":{"nsSuiteQlSourceQueryId":"100256"}}',
                            from, to, start]
        assertEquals(AuditSharedReadSupport.key(r10), AuditSharedReadSupport.key(new ArrayList<Object>(r10)), "R11 reading the same query")
        assertEquals(64, AuditSharedReadSupport.key(r10).length())
        assertNotEquals(AuditSharedReadSupport.key(r10), AuditSharedReadSupport.key(r10[0..5] + [Timestamp.valueOf("2026-11-24 00:00:00")]),
                "a check that lagged a day reads on its own")
        assertNotEquals(AuditSharedReadSupport.key(r10), AuditSharedReadSupport.key(r10[0..2] + ['{"parameters":{"nsSuiteQlSourceQueryId":"100257"}}'] + r10[4..6]),
                "another query")
        assertNotEquals(AuditSharedReadSupport.key(["A", null, "B"]), AuditSharedReadSupport.key(["A", "B", null]), "a part never slides into the next")
    }

    /**
     * DAR-BE-430 (gorjana 2026-11-30): R10 and R11's sources store {"extractServiceName":...,"parameters":{query 100307}},
     * R12's only {"parameters":{query 100307}}. The raw text keyed R12 apart, so it read the same lines on its own. The key
     * takes the metadata's parameters alone (the resolved extract service is a key part already); another query still differs.
     */
    @Test
    void aSourceKeysByItsParametersNotHowItsMetadataIsWritten() {
        Map r10 = [systemEnumId: "NETSUITE_SUITEQL", safeMetadataJson:
                '{"extractServiceName":"reconciliation.NetSuiteOrderExtractionServices.extract#NetSuiteOrders","parameters":{"nsSuiteQlSourceQueryId":"100307"}}']
        Map r12 = [systemEnumId: "NETSUITE_SUITEQL", safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"100307"}}']
        Map r8 = [systemEnumId: "NETSUITE_SUITEQL", safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"100154"}}']
        Map reordered = [systemEnumId: "NETSUITE_SUITEQL", safeMetadataJson: '{"parameters":{"b":"2","nsSuiteQlSourceQueryId":"100307"}}']
        Map ordered = [systemEnumId: "NETSUITE_SUITEQL", safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"100307","b":"2"}}']
        assertEquals(AutomationExtractStep.sharedReadSourceParts(r10), AutomationExtractStep.sharedReadSourceParts(r12))
        assertNotEquals(AutomationExtractStep.sharedReadSourceParts(r10), AutomationExtractStep.sharedReadSourceParts(r8), "another query")
        assertEquals(AutomationExtractStep.sharedReadSourceParts(reordered), AutomationExtractStep.sharedReadSourceParts(ordered), "key order")
        assertNotEquals(AutomationExtractStep.sharedReadSourceParts(r12), AutomationExtractStep.sharedReadSourceParts(ordered), "another parameter")
        assertEquals(AutomationExtractStep.sharedReadSourceParts([systemEnumId: "X", safeMetadataJson: "not json"]),
                AutomationExtractStep.sharedReadSourceParts([systemEnumId: "X", safeMetadataJson: "not json"]), "unreadable text keys as itself")
    }

    /**
     * DAR-BE-430 regression (GORJANA 2026-12-01): R10, R11 and R12 read one NetSuite query, but R12 filters it to closed
     * lines (lineState IN CLOSED) and R10/R11 do not. The key held only the source, so R12 took R10's read, its filter
     * never ran, and its cause tree (which trusts the filter) called ~40,000 open lines "closed in NetSuite". Checks
     * share a read only when they also read with the same filters; their order and numbering do not matter.
     */
    @Test
    void checksShareARead_onlyWithTheSameFilters() {
        List<Map> r10 = [[sequenceNum: 2, fieldExpression: "itemType", operator: "EXCLUDE_IN", filterValues: "Discount"]]
        List<Map> r11 = [[sequenceNum: 5, fieldExpression: "itemType", operator: "EXCLUDE_IN", filterValues: "Discount"]]
        List<Map> r12 = [[sequenceNum: 1, fieldExpression: "lineState", operator: "INCLUDE_IN", filterValues: "CLOSED"],
                         [sequenceNum: 2, fieldExpression: "itemType", operator: "EXCLUDE_IN", filterValues: "Discount"]]
        List<Map> r12Reordered = [r12[1], r12[0]]
        assertEquals(AutomationExtractStep.sharedReadFilterKey(r10), AutomationExtractStep.sharedReadFilterKey(r11),
                "the same filter under another number shares")
        assertNotEquals(AutomationExtractStep.sharedReadFilterKey(r10), AutomationExtractStep.sharedReadFilterKey(r12),
                "R12 reads closed lines only: never R10's read")
        assertEquals(AutomationExtractStep.sharedReadFilterKey(r12), AutomationExtractStep.sharedReadFilterKey(r12Reordered), "rule order")
        assertEquals(AutomationExtractStep.sharedReadFilterKey([[fieldExpression: "s", operator: "INCLUDE_IN", filterValues: "B, A"]]),
                AutomationExtractStep.sharedReadFilterKey([[fieldExpression: "s", operator: "INCLUDE_IN", filterValues: "A,B"]]), "value order")
        assertNotEquals(AutomationExtractStep.sharedReadFilterKey([[fieldExpression: "s", operator: "INCLUDE_IN", filterValues: "A"]]),
                AutomationExtractStep.sharedReadFilterKey([[fieldExpression: "s", operator: "EXCLUDE_IN", filterValues: "A"]]), "operator")
        assertEquals(AutomationExtractStep.sharedReadFilterKey([]), AutomationExtractStep.sharedReadFilterKey(null), "no filters")
        assertNotEquals(AutomationExtractStep.sharedReadFilterKey([]), AutomationExtractStep.sharedReadFilterKey(r10), "a filter against none")
    }

    /** The read report takes a side's read window as dates: they survive the stored JSON; other values stay as they were. */
    @Test
    void aStoredResultKeepsItsDates() {
        Timestamp from = Timestamp.valueOf("2026-11-01 00:00:00")
        Map stored = (Map) new JsonSlurper().parseText(JsonOutput.toJson(AuditSharedReadSupport.withDatesKept(
                [readWindowFrom: from, recordCount: 12, requestMetadata: [calls: [suiteQl: 30]], fileLocation: "x"])))
        Map back = AuditSharedReadSupport.withDatesRestored(stored)
        assertEquals(from, back.readWindowFrom)
        assertEquals(12, back.recordCount)
        assertEquals([calls: [suiteQl: 30]], back.requestMetadata)
        assertEquals([:], AuditSharedReadSupport.withDatesRestored(null))
    }
}
