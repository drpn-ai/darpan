package darpan.audit

import org.junit.jupiter.api.Test

import java.time.ZoneId

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-453 (Aditi 2026-12-03: "dashes are unexeptable for information that is expected when order is created"). Every
 * read now carries an order's customer, sales channel, ship method and total under its own system's names; the card names
 * them whichever system's read it holds. Pure: no Moqui.
 */
class OrderBasicFactsTests {

    private static final ZoneId UTC = ZoneId.of("UTC")

    /** Malbon R11 #771030-L (HotWax 158480), as the order read keeps it once it always asks the basic facts. */
    @Test
    void aHotWaxOrderNamesItsCustomerChannelAndShipMethod() {
        Map facts = AuditRecordFacts.recordFacts([orderId: "158480", orderName: "#771030-L", statusId: "ORDER_COMPLETED", grandTotal: "246.10",
                currencyUomId: "USD", billToCustomer: [firstName: "Ada", lastName: "Lovelace"], salesChannelEnumId: "WEB_SALES_CHANNEL",
                shipGroups: [[shipGroupSeqId: "00001", shipmentMethodTypeId: "STANDARD"]]], "order", UTC)
        assertEquals(["Ada Lovelace", "Web", "STANDARD"], [facts.customer, facts.salesChannel, facts.shipMethod])
    }

    /** Shopify's ship method is its shipping line's title; its channel the app that created it (live malbon 2026-12-03). */
    @Test
    void aShopifyOrderNamesItsShipMethodAndCreatingApp() {
        Map facts = AuditRecordFacts.recordFacts([legacyResourceId: "1", name: "#971702", sourceName: "web", totalPrice: "120.00",
                currencyCode: "USD", shippingLine: [title: "Express Courier (Air)"], app: [name: "Online Store"]], "order", UTC)
        assertEquals(["Online Store", "Express Courier (Air)"], [facts.salesChannel, facts.shipMethod])
        // An app's opaque sourceName (Leap's "-L" orders) never stands in for a channel when the app is named.
        Map leap = AuditRecordFacts.recordFacts([name: "#771030-L", sourceName: "5806625", app: [name: "Leap"]], "order", UTC)
        assertEquals("Leap", leap.salesChannel)
        // A read without them says nothing, as before.
        assertEquals([null, null], AuditRecordFacts.recordFacts([name: "#1"], "order", UTC).with { [it.salesChannel, it.shipMethod] })
    }

    /**
     * Aditi 2026-12-03 on RS_100714 #772051-L ("ship method is still missing"): a Leap store sale has no shipping line, and
     * Shopify's null drops from the record. The read asks the line with the app, so an app and no line is "No shipping".
     */
    @Test
    void aShopifyOrderReadWithItsAppAndNoShippingLineHasNoShipping() {
        assertEquals("No shipping", AuditRecordFacts.recordFacts([legacyResourceId: "19054945960030", name: "#772051-L",
                app: [name: "Leap Retail"]], "order", UTC).shipMethod)
    }

    /** NetSuite's sales order query names its columns customerName, total, shipMethod and omsOrderName (tenant data). */
    @Test
    void aNetSuiteSalesOrderNamesItsCustomerTotalShipMethodAndOrder() {
        Map facts = AuditRecordFacts.recordFacts([tranId: "SO123", status: "Sales Order : Pending Fulfillment", customerName: "Ada Lovelace",
                total: "88.5", currencyCode: "USD", shipMethod: "Free Shipping", omsOrderName: "#971392", tranDate: "12/2/2026"], "order", UTC)
        assertEquals(["Ada Lovelace", [amount: "88.50", currency: "USD"], "Free Shipping", "#971392", "2026-12-02"],
                [facts.customer, facts.orderTotal, facts.shipMethod, facts.orderName, facts.orderDate])
    }

    /**
     * A sales order line query's total is its order's header total (foreigntotal; malbon R4 F-216987, SO1543975 713.71 beside
     * HotWax's 713.71 on 2026-12-03). A return document's total is its own, never an order's.
     */
    @Test
    void aSalesOrderLineCarriesItsOrdersTotalAndAReturnDoesNot() {
        Map line = AuditRecordFacts.recordFacts([tranId: "SO1543975", lineAmount: "30.60", total: "713.71"], "salesOrderLine", UTC)
        assertEquals([[amount: "713.71", currency: null], [amount: "30.60", currency: null]], [line.orderTotal, line.lineTotal])
        assertNull(AuditRecordFacts.recordFacts([tranId: "RMA1", total: "40.00"], "return", UTC).orderTotal)
    }
}
