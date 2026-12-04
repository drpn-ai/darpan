package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-368 (Aditi 2026-11-25: "include the line item details, expecially the SKU", "show both shopify and HW"). An order
 * record lists its lines from what its read gave: Shopify's lineItems, HotWax's orderItems, each line keyed by the Shopify
 * line id so the two pair. Pure: no Moqui.
 */
class OrderLinesRecordFactsTests {

    @Test
    void aShopifyOrderSaysEachLinesSkuQuantityAndFulfilment() {
        Map facts = AuditRecordFacts.recordFacts([name: "#9281CAN", displayFulfillmentStatus: "UNFULFILLED", lineItems: [
                [id: "71", sku: "SKU-A", name: "Anorak", quantity: 2, currentQuantity: 2, unfulfilledQuantity: 2],
                [id: "72", sku: "SKU-B", name: "Cap", quantity: 3, currentQuantity: 3, unfulfilledQuantity: 1],
                [id: "73", sku: "SKU-C", name: "Belt", quantity: 1, currentQuantity: 1, unfulfilledQuantity: 0],
                [id: "74", sku: "SKU-D", name: "Sock", quantity: 1, currentQuantity: 0, unfulfilledQuantity: 0],
                [id: "75", sku: null, name: "Gift card", quantity: 1]]], "order")
        assertEquals([[id: "71", sku: "SKU-A", name: "Anorak", quantity: 2, status: "Unfulfilled", itemType: null],
                      [id: "72", sku: "SKU-B", name: "Cap", quantity: 3, status: "1 of 3 unfulfilled", itemType: null],
                      [id: "73", sku: "SKU-C", name: "Belt", quantity: 1, status: "Fulfilled", itemType: null],
                      [id: "74", sku: "SKU-D", name: "Sock", quantity: 1, status: "Removed", itemType: null],
                      [id: "75", sku: null, name: "Gift card", quantity: 1, status: null, itemType: null]], facts.lines)
    }

    @Test
    void aHotWaxOrderSaysEachItemsShopifyLineSkuQuantityAndStatus() {
        Map facts = AuditRecordFacts.recordFacts([orderName: "#9281CAN", statusId: "ORDER_COMPLETED", orderItems: [
                [orderItemSeqId: "00101", externalId: "71", productId: "P1", sku: "SKU-A", quantity: 2, statusId: "ITEM_COMPLETED"],
                [orderItemSeqId: "00102", externalId: null, productId: "P2", sku: null, quantity: 1, statusId: "ITEM_CANCELLED"]]], "order")
        assertEquals([[id: "71", sku: "SKU-A", name: null, quantity: 2, status: "Completed", itemType: null],
                      [id: "00102", sku: null, name: null, quantity: 1, status: "Cancelled", itemType: null]], facts.lines)
    }

    /**
     * DAR-BE-454 (Aditi 2026-12-04: digital goods "are automaticlly completed in HW which is why we see the fulfillment gap for
     * items like egc and warrenty"). Each line says what kind of item it is, so an eGC or warranty gap reads as one.
     */
    @Test
    void aShopifyLineSaysGiftCardDigitalOrPhysicalFromItsOwnFlags() {
        Map facts = AuditRecordFacts.recordFacts([name: "#1", lineItems: [
                [id: "81", name: "eGift card", quantity: 1, currentQuantity: 1, unfulfilledQuantity: 1, requiresShipping: false, isGiftCard: true],
                [id: "82", name: "Warranty", quantity: 1, currentQuantity: 1, unfulfilledQuantity: 1, requiresShipping: false, isGiftCard: false],
                [id: "83", sku: "SKU-A", quantity: 1, currentQuantity: 1, unfulfilledQuantity: 0, requiresShipping: true, isGiftCard: false]]], "order")
        assertEquals(["Gift card", "Digital good", "Physical good"], facts.lines*.itemType)
    }

    @Test
    void aHotWaxItemSaysItsProductTypeInWords() {
        Map facts = AuditRecordFacts.recordFacts([orderName: "#1", orderItems: [
                [orderItemSeqId: "00101", externalId: "81", productId: "P1", productTypeId: "DIGITAL_GOOD", quantity: 1, statusId: "ITEM_COMPLETED"],
                [orderItemSeqId: "00102", externalId: "83", productId: "P2", sku: "SKU-A", productTypeId: "FINISHED_GOOD", quantity: 1, statusId: "ITEM_COMPLETED"]]],
                "order")
        assertEquals(["Digital good", "Finished good"], facts.lines*.itemType)
    }

    @Test
    void aRecordWhoseReadGaveNoLinesHasNone() {
        assertNull(AuditRecordFacts.recordFacts([name: "#1", displayFulfillmentStatus: "FULFILLED"], "order").lines)
        assertEquals([], AuditRecordFacts.recordFacts([name: "#1", lineItems: []], "order").lines)
    }
}
