package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * A check with no headline template (an agent's new check has none) names a mismatch by each system's value, not by the
 * engine's "Field comparison failed: billing_status = billing_status". A template still wins; a missing record keeps the
 * engine's note.
 */
class AuditDefaultHeadlineTests {

    private static final List<Map> PAIR = [[systemEnumId: "OMS_DB", recordType: "record", recordId: "ACME-1120"],
                                           [systemEnumId: "NETSUITE", recordType: "record", recordId: "ACME-1120"]]

    @Test
    void "a mismatch with no template names each system with its value, HotWax for the OMS"() {
        Map row = [id: "ACME-1120", type: "FIELD_MISMATCH", note: "Field comparison failed: billing_status = billing_status",
                   file1Value: "Billed", file2Value: "Pending Billing"]
        assertEquals("ACME-1120: Billed in HotWax, Pending Billing in NetSuite", AuditAutomationSupport.headline([:], row, PAIR))
    }

    @Test
    void "a template still wins, and a missing record keeps the engine's note"() {
        Map row = [id: "ACME-1120", type: "FIELD_MISMATCH", note: "n", file1Value: "Billed", file2Value: "Pending Billing"]
        assertEquals("Order ACME-1120 is not billed", AuditAutomationSupport.headline([headlineTemplate: "Order {recordKey} is not billed"], row, PAIR))
        Map missing = [id: "RF-7703", type: "MISSING_IN_FILE_2", note: "Present in Shopify, missing in NetSuite"]
        assertEquals("RF-7703: Present in Shopify, missing in NetSuite",
                AuditAutomationSupport.headline([:], missing, [[systemEnumId: "SHOPIFY_DB", recordType: "record", recordId: "RF-7703"]]))
    }

    @Test
    void "a template naming a value the finding has none of falls back instead of showing the braces (DAR-BE-392)"() {
        Map check = [headlineTemplate: "Order {recordKey}: total {file1Value} in Shopify, {file2Value} in HotWax"]
        Map missing = [id: "8H-24549", type: "MISSING_IN_FILE_2", note: "Present in Shopify, missing in HotWax"]
        assertEquals("8H-24549: Present in Shopify, missing in HotWax",
                AuditAutomationSupport.headline(check, missing, [[systemEnumId: "SHOPIFY_DB", recordType: "record", recordId: "8H-24549"]]))
        Map mismatch = [id: "ACME-1120", type: "FIELD_MISMATCH", note: "n", file1Value: "Billed", file2Value: "Pending Billing"]
        assertEquals("ACME-1120: Billed in HotWax, Pending Billing in NetSuite",
                AuditAutomationSupport.headline([headlineTemplate: "Order {recordKey}: bill {orderInNetsuite.tranId}"], mismatch, PAIR))
        assertEquals("Order 8H-24550: total 120.00 in Shopify, 110.00 in HotWax", AuditAutomationSupport.headline(check,
                [id: "8H-24550", type: "FIELD_MISMATCH", note: "n", file1Value: "120.00", file2Value: "110.00"], PAIR))
    }

    @Test
    void "a record with no named type is shown by the side's key field, and a path or composite key keeps record"() {
        assertEquals("orderName", AuditAutomationSupport.keyRecordType("order_name"))
        assertEquals("refundId", AuditAutomationSupport.keyRecordType("refund_id"))
        assertEquals("tranId", AuditAutomationSupport.keyRecordType("tranId"))
        assertEquals(null, AuditAutomationSupport.keyRecordType("lines[0].sku"))
        assertEquals(null, AuditAutomationSupport.keyRecordType(null))
    }

    @Test
    void "a mismatch with only one side's record keeps the engine's note"() {
        Map row = [id: "ACME-1212", type: "FIELD_MISMATCH", note: "Field comparison failed: total_price = total_price",
                   file1Value: "227.95", file2Value: "217.95"]
        assertEquals("ACME-1212: Field comparison failed: total_price = total_price",
                AuditAutomationSupport.headline([:], row, [PAIR[0]]))
    }
    // DAR-BE-448 (Aditi 2026-12-09, Dolls Kill F-217088 / DK5204068, CONC_100828): a finding's headline follows its cause.
    @Test
    void "a cause's headline replaces the check's, filled from the same values"() {
        Map check = [headlineTemplate: "Order {recordKey} is not billed"]
        Map row = [id: "DK5204068", type: "FIELD_MISMATCH", note: "n", file1Value: "COMPLETED", file2Value: "CANCELLED"]
        assertEquals("Shopify order DK5204068 was cancelled and refunded; HotWax shows it completed because only its add-on completed",
                AuditAutomationSupport.headline(check, row, PAIR,
                        "Shopify order {recordKey} was cancelled and refunded; HotWax shows it completed because only its add-on completed"))
        assertEquals("DK5204068: HotWax COMPLETED, Shopify CANCELLED",
                AuditAutomationSupport.headline(check, row, PAIR, "{recordKey}: HotWax {file1Value}, Shopify {file2Value}"),
                "the same values the check's template takes")
        assertEquals("Order DK5204068 is not billed", AuditAutomationSupport.headline(check, row, PAIR, null),
                "a cause with no headline keeps the check's")
    }

    @Test
    void "a cause headline naming a value the row has none of is not used and never shows braces"() {
        Map check = [headlineTemplate: "Order {recordKey} is not billed"]
        Map missing = [id: "DK5204068", type: "MISSING_IN_FILE_2", note: "Present in Shopify, missing in HotWax"]
        assertEquals("Order DK5204068 is not billed",
                AuditAutomationSupport.headline(check, missing, PAIR, "Order {recordKey}: {file2Value} in HotWax"))
        assertEquals("DK5204068: Present in Shopify, missing in HotWax",
                AuditAutomationSupport.headline([:], missing, PAIR, "Order {recordKey}: {noSuchField}"),
                "neither fills: the row's own note, no braces")
    }
}
