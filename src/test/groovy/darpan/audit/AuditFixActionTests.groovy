package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-120. The fix a finding shows is its cause's (Aditi 2026-10-23: "conclusions that truely help the user"): a
 * return whose order is backordered is fixed by fulfilling that order in NetSuite, not by re-running the return sync.
 * A cause's fix may name a fact its own conditions read, by field, filled from the finding's evidence.
 */
class AuditFixActionTests {

    private static final String FIX = "Fulfil {orderInNetsuite.tranId} in NetSuite; return {recordKey} syncs once its order is fulfilled."
    private static final List<Map> CONDITIONS = [
            [sequenceNum: 10, fieldExpression: "statusId", checkLabel: "The return is completed"],
            [sequenceNum: 10, fieldExpression: "orderInNetsuite.tranId", checkLabel: "NetSuite holds its order with units backordered"]]
    private static final List<Map> EVIDENCE = [
            [label: "The return is completed", checkValue: "RETURN_COMPLETED"],
            [label: "NetSuite holds its order with units backordered", checkValue: "SO7323719"]]

    @Test
    void theCausesFixNamesTheFactItsConditionsRead() {
        assertEquals("Fulfil SO7323719 in NetSuite; return M262129 syncs once its order is fulfilled.",
                AuditFindingDocument.causeFix(FIX, CONDITIONS, EVIDENCE, [recordKey: "M262129"]))
    }

    // DAR-BE-294 (gorjana R10 F-126473 read "Re-route order {orderName}"): a field the finding's record carries fills
    // the fix though no condition reads it; a condition's evidence and the check's values still come first.
    @Test
    void aFieldTheFindingsRecordCarriesFillsTheFix() {
        List<Map> rows = [[recordType: "order", recordId: "SO7373140",
                           recordData: '{"orderName":"EXC-#GOR196892531-1","tranId":"SO7373140","lines":[1],"omsOrder":{"orderId":"M1"}}'],
                          [recordType: "order", recordId: "M1213406", recordData: '{"orderName":"ignored: first record wins"}']]
        Map<String, String> fromRecords = AuditFindingDocument.recordFieldValues(rows)
        assertEquals([orderName: "EXC-#GOR196892531-1", tranId: "SO7373140"], fromRecords,
                "scalar fields only, first record wins")
        assertEquals("Re-route order EXC-#GOR196892531-1 (SO7323719) for M262129.",
                AuditFindingDocument.causeFix("Re-route order {orderName} ({orderInNetsuite.tranId}) for {recordKey}.",
                        CONDITIONS, EVIDENCE, [recordKey: "M262129"], fromRecords))
        assertEquals("Fulfil SO7323719", AuditFindingDocument.causeFix("Fulfil {orderInNetsuite.tranId}", CONDITIONS, EVIDENCE,
                [:], ["orderInNetsuite.tranId": "from the record"]), "a condition's evidence outranks the record")
    }

    /** The run update's group fix reads the cause's fix unfilled (AuditRunUpdateSupport.fixTextOf): names stay as written. */
    @Test
    void aFactTheFindingDoesNotCarryStaysNamed() {
        assertEquals("Fulfil {orderInNetsuite.tranId} in NetSuite; return M1 syncs once its order is fulfilled.",
                AuditFindingDocument.causeFix(FIX, CONDITIONS, [], [recordKey: "M1"]),
                "a fact the finding does not carry stays named, never guessed")
    }

    /** DAR-BE-392 part 2. One finding's "Do this" fills its fix whole or not at all, so the page never shows braces. */
    @Test
    void filledWholeAFixWithAFactTheFindingDoesNotCarryIsNotUsed() {
        assertNull(AuditFindingDocument.causeFix(FIX, CONDITIONS, [], [recordKey: "M1"], [:], true))
        assertEquals("Fulfil SO7323719 in NetSuite; return M262129 syncs once its order is fulfilled.",
                AuditFindingDocument.causeFix(FIX, CONDITIONS, EVIDENCE, [recordKey: "M262129"], [:], true))
    }

    // DAR-BE-474 (Malbon R8 F-220807 read "Import the NetSuite fulfillment ([]) of line 164372/01"): a list fills as its
    // items, and an empty one is no value, so the cause's fix is passed over rather than shown with empty brackets.
    @Test
    void aListFillsAsItsItemsAndAnEmptyOneIsNoValue() {
        List<Map> conditions = [[sequenceNum: 10, fieldExpression: "fulfillments", checkLabel: "NetSuite fulfillments"]]
        String fix = "Import the NetSuite fulfillment ({fulfillments}) of line {recordKey} into HotWax."
        assertEquals("Import the NetSuite fulfillment (IF1526663) of line 146136/01 into HotWax.", AuditFindingDocument.causeFix(fix,
                conditions, [[label: "NetSuite fulfillments", checkValue: "[IF1526663]"]], [recordKey: "146136/01"], [:], true))
        assertEquals("Import the NetSuite fulfillment (IF1, IF2) of line 1/01 into HotWax.", AuditFindingDocument.causeFix(fix,
                conditions, [[label: "NetSuite fulfillments", checkValue: "IF1, IF2"]], [recordKey: "1/01"], [:], true))
        assertNull(AuditFindingDocument.causeFix(fix, conditions, [[label: "NetSuite fulfillments", checkValue: "[]"]],
                [recordKey: "164372/01"], [:], true))
        assertEquals("IF1, IF2", AuditFindingDocument.evidenceValue(["IF1", "IF2"]))
        assertNull(AuditFindingDocument.evidenceValue([]))
        assertEquals("IF1, IF2", AuditAutomationSupport.checksOf([[label: "x", passed: true, value: ["IF1", "IF2"]]])[0].value)
        assertNull(AuditAutomationSupport.checksOf([[label: "x", passed: true, value: []]])[0].value)
    }
}
