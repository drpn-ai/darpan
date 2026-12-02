package darpan.query

import groovy.json.JsonOutput
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-449, no Moqui: a finding's record fields come from its stored records as the finding page reads them, and a
 * row reads its records only when something asks for one of those fields.
 */
class AuditFindingQuerySourceUnitTests {
    // F-148874 (Gorjana R1, Backordered), trimmed: a HotWax item and its NetSuite sales order line.
    private static List<Map> storeBackorder() {
        return [
                [systemEnumId: "OMS", recordType: "orderItem", recordId: "M1309403/01", recordData: JsonOutput.toJson([
                        omsOrderId: "M1309403", omsOrderName: "#GOR197509643", sku: "246-008-185-G", facilityId: "152",
                        facilityName: "New Orleans", statusId: "ITEM_COMPLETED"])],
                [systemEnumId: "NETSUITE", recordType: "salesOrderLine", recordId: "SO7463345", recordData: JsonOutput.toJson([
                        orderId: "M1309403", lineLocation: "152", itemName: "246-008-185-G", quantityBackordered: "1",
                        backorderedItems: [[sku: "246-008-185-G", quantity: "1"], [sku: "246-007-185-G", quantity: "2"]]])],
        ]
    }

    @Test
    void aFindingsRecordsGiveItsOrderSkuLocationAndBackorderedItems() {
        Map fields = AuditFindingQuerySource.recordFields(storeBackorder())
        assertEquals("#GOR197509643", fields.orderName)
        assertEquals("246-008-185-G", fields.sku)
        assertEquals("152", fields.location)
        assertEquals("New Orleans", fields.locationName)
        assertEquals([[sku: "246-008-185-G", quantity: new BigDecimal("1")], [sku: "246-007-185-G", quantity: new BigDecimal("2")]], fields.backorderedItems)
    }

    @Test
    void theFirstRecordThatHasAFieldGivesIt() {
        // The NetSuite line first: its lineLocation is the location; the HotWax item still names the location and order.
        Map fields = AuditFindingQuerySource.recordFields(storeBackorder().reverse())
        assertEquals("152", fields.location)
        assertEquals("New Orleans", fields.locationName)
        assertEquals("#GOR197509643", fields.orderName)
    }

    @Test
    void recordsWithoutDataOrWithBadItemsGiveNothingForThem() {
        Map fields = AuditFindingQuerySource.recordFields([
                [systemEnumId: "NETSUITE", recordType: "creditMemo", recordId: "CM1", recordData: null],
                [systemEnumId: "NETSUITE", recordType: "salesOrderLine", recordId: "SO1", recordData: "not json"],
                [systemEnumId: "NETSUITE", recordType: "salesOrderLine", recordId: "SO2", recordData: JsonOutput.toJson([
                        backorderedItems: ["246-008-185-G", [sku: "", quantity: "1"], [sku: "A-1", quantity: "1E999999999"], [sku: "B-2"]]])],
        ])
        assertEquals(AuditFindingQuerySource.RECORD_FIELDS as Set, fields.keySet())
        assertNull(fields.sku)
        assertNull(fields.location)
        // A blank SKU is dropped; an amount past the bound or missing reads as no quantity, never a billion digits.
        assertEquals([[sku: "A-1", quantity: null], [sku: "B-2", quantity: null]], fields.backorderedItems)
    }

    @Test
    void noRecordsGiveEveryRecordFieldAsNull() {
        Map fields = AuditFindingQuerySource.recordFields([])
        assertEquals(AuditFindingQuerySource.RECORD_FIELDS as Set, fields.keySet())
        assertTrue(fields.values().every { it == null })
    }

    @Test
    void aRowReadsItsRecordsOnlyWhenARecordFieldIsAskedForAndOnce() {
        int loads = 0
        Map row = new AuditFindingQuerySource.FindingRow([recordKey: "M1309403\u001f01", conclusion: "Backordered"], { ->
            loads++
            return AuditFindingQuerySource.recordFields(storeBackorder())
        })
        assertEquals("Backordered", row.get("conclusion"))
        assertEquals(null, row.get("headline"))
        assertEquals(0, loads, "a finding field never reads the records")
        assertEquals("New Orleans", row.get("locationName"))
        assertEquals("246-008-185-G", row.get("sku"))
        assertEquals(1, loads, "the records are read once")
    }

    @Test
    void everyRecordFieldIsAFindingField() {
        assertTrue(AuditFindingQuerySource.FIELDS.containsAll(AuditFindingQuerySource.RECORD_FIELDS))
        assertTrue(AuditFindingQuerySource.FIELDS.containsAll(["recordKey", "conclusion", "headline"]))
    }
}
