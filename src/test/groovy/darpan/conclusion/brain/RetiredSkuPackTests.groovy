package darpan.conclusion.brain

import darpan.conclusion.brain.fact.Ask
import darpan.conclusion.brain.fact.BestCause
import darpan.conclusion.brain.fact.Cause
import darpan.conclusion.brain.fact.Conclusion
import darpan.conclusion.brain.fact.Order
import darpan.conclusion.brain.fact.Product
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-186. gorjana R1, October 2026, as probed live on 2026-11-03: M1090448 (#GOR197325417, Park Meadows) sold 2 x
 * 238-007-G-OLD, product 10273, which has no NETSUITE_PRODUCT_ID; its live twin 238-007-G (10278, same UPC) carries 28792.
 * The order never reached NetSuite and R1 said only "Not in NetSuite". The brain asks for the item's product, and concludes
 * "Sold on a retired SKU" (66) over the plain "Product not in NetSuite" (65).
 */
class RetiredSkuPackTests {

    @AfterEach
    void forget() { BrainAnswerStore.clear() }

    private static Map r1(String orderId, String productId, String sku, String seq = "01") {
        return [key: "${orderId}/${seq}".toString(), bucket: "MISSING_FROM_FILE_2", sides: [
                FILE_1: [presence: "KEPT", record: [omsOrderId: orderId, orderItemSeqId: seq, orderGrandTotal: 697.06,
                                                   productId: productId, sku: sku]],
                FILE_2: [presence: "ABSENT", firstFieldPresence: "ABSENT"]]]
    }

    private static Map product(String productId, String sku, String netsuiteId) {
        return [productId: productId, internalName: sku, netsuiteProductId: netsuiteId]
    }

    private static Map paidInFull(Object amount) {
        return [paymentPreferences: [[paymentMethodTypeId: "EXT_SHOP_PAYMENTS", statusId: "PAYMENT_SETTLED", maxAmount: amount]],
                paymentPreferenceSlotsFull: false]
    }

    private static Map fire(List<Map> findings, Map payments, Map products) {
        Map world = [:]
        return BrainEngine.forPacks(["oms-netsuite"]).fire(findings.collectMany {
            BrainFactAdapter.facts("orderLine", it, payments, world, products)
        } as List<Object>)
    }

    private static List<String> codes(Map fired) { ((List<Conclusion>) fired.conclusions).collect { it.cause.code } }

    @Test
    void anOrderNotInNetsuiteAsksForItsItemsProducts() {
        Map fired = fire([r1("M1090448", "10273", "238-007-G-OLD")], [:], [:])
        Ask ask = ((List<Ask>) fired.asks).find { it.question == "productNetsuiteId" }
        assertEquals("10273", ((Product) ask.subject).productId)
        assertEquals("M1090448", ask.forOrder.orderId, "the order's best cause decides whether the answer can still matter")
        assertEquals([], codes(fired))
    }

    @Test
    void aRetiredOldSkuWithNoNetsuiteIdConcludesSoldOnARetiredSku() {
        Map fired = fire([r1("M1090448", "10273", "238-007-G-OLD", "01"), r1("M1090448", "10273", "238-007-G-OLD", "02")],
                [M1090448: paidInFull(697.06)], ["10273": product("10273", "238-007-G-OLD", null)])
        assertEquals(["CONC_RETIRED_SKU", "CONC_RETIRED_SKU"], codes(fired), "both lines take their order's cause")
        Cause c = ((List<Conclusion>) fired.conclusions)[0].cause
        assertEquals(66, c.rank)
        assertFalse(c.expected, "a fix is owed in HotWax")
        assertEquals("238-007-G-OLD -> 238-007-G",
                BrainConclude.fill("{product.sku} -> {liveSku}", c.because.find { it.getClass().simpleName == "SoldOnRetiredSku" }))
    }

    // DAR-OPS-029 S03b (lens E3): the same findings in another document order conclude the same, evidence included. An order
    // with two retired SKUs keeps ONE cause (Cause is equal on subject and code), so which SKU it names must not depend on
    // which line the read listed first.
    @Test
    void twoRetiredSkusOnOneOrderConcludeTheSameInAnyRowOrder() {
        Map answers = [orderPayments    : [M2: paidInFull(697.06)],
                       productNetsuiteId: ["20001": product("20001", "AAA-OLD", null), "20002": product("20002", "BBB-OLD", null)]]
        Closure<Map> conclude = { List<Map> findings ->
            BrainConclude.run([kind: "orderLine", tenantId: "T_ORDER", findings: findings, shareAnswers: false,
                    fetchQuestion: { String q, List ids -> ids.collectEntries { [(it): ((Map) answers.get(q))?.get(it)] } }]).byKey as Map
        }
        Map a = r1("M2", "20001", "AAA-OLD", "01")
        Map b = r1("M2", "20002", "BBB-OLD", "02")
        Map forward = conclude([a, b])
        Map backward = conclude([b, a])
        assertEquals("CONC_RETIRED_SKU", ((Map) forward.get(a.key)).code, "the case is not hollow")
        assertEquals(forward, backward)
    }

    // DAR-OPS-029 S03b (lens E3): a statement's Conclusion stands only while its BestCause does. When a higher cause arrives
    // after a statement fired, the stale Conclusion goes with the retracted BestCause, so a finding never holds two causes.
    @Test
    void aRetractedBestCauseTakesItsConclusionWithIt() {
        org.kie.api.runtime.KieContainer container = BrainEngine.forPacks(["oms-netsuite"]).@container
        org.kie.api.runtime.KieSession session = container.newKieSession()
        try {
            BrainEngine.params([:]).each { session.insert(it) }
            Map world = [:]
            BrainFactAdapter.facts("orderLine", r1("M3", "30001", "PLAIN-SKU"), [M3: paidInFull(697.06)], world,
                    ["30001": product("30001", "PLAIN-SKU", null)]).each { session.insert(it) }
            session.fireAllRules()
            Closure<List<String>> concluded = { ->
                session.getObjects(new org.kie.api.runtime.ClassObjectFilter(Conclusion)).collect { ((Conclusion) it).cause.code }.sort()
            }
            assertEquals(["CONC_PRODUCT_NOT_IN_NETSUITE"], concluded(), "the case is not hollow")
            org.kie.api.definition.type.FactType inFlight =
                    container.kieBase.getFactType("darpan.conclusion.brain.omsnetsuite", "OrderInFlightToNetsuite")
            Object young = inFlight.newInstance()
            inFlight.set(young, "order", world.get("M3"))
            inFlight.set(young, "hours", new BigDecimal("24"))
            session.insert(young)
            session.fireAllRules()
            assertEquals(["NS_IN_FLIGHT"], concluded(), "the finding takes the new best cause, and only it")
        } finally {
            session.dispose()
        }
    }

    @Test
    void theSkuCanComeFromTheAnswerWhenTheLineHadNone() {
        assertEquals(["CONC_RETIRED_SKU"], codes(fire([r1("M1100892", "10274", null)], [M1100892: paidInFull(856.05)],
                ["10274": product("10274", "238-009-G-OLD", null)])))
    }

    @Test
    void aProductWithNoNetsuiteIdAndALiveSkuIsProductNotInNetsuite() {
        assertEquals(["CONC_PRODUCT_NOT_IN_NETSUITE"], codes(fire([r1("M1", "12360", "HG-NECK")], [M1: paidInFull(10)],
                ["12360": product("12360", "HG-NECK", null)])))
    }

    @Test
    void controlsDoNotConclude() {
        // 10278 238-007-G carries its NetSuite id; a product HotWax does not have at all answers nothing (absent) and stays unanswered.
        assertEquals([], codes(fire([r1("M2", "10278", "238-007-G")], [M2: paidInFull(10)], ["10278": product("10278", "238-007-G", "28792")])))
        Map inNetsuite = r1("M1090448", "10273", "238-007-G-OLD")
        inNetsuite.sides.FILE_2.firstFieldPresence = "KEPT"
        Map fired = fire([inNetsuite], [:], [:])
        assertEquals([], fired.asks, "an order NetSuite has asks nothing about its products")
    }

    @Test
    void partialPaymentGivenBackStillOutranksARetiredSku() {
        Map payments = [M1090448: [paymentPreferences: [
                [paymentMethodTypeId: "EXT_SHOP_GFT_CARD", statusId: "PAYMENT_SETTLED", maxAmount: 100],
                [paymentMethodTypeId: "EXT_SHOP_GFT_CARD", statusId: "PAYMENT_REFUNDED", maxAmount: 100]], paymentPreferenceSlotsFull: false]]
        Map fired = fire([r1("M1090448", "10273", "238-007-G-OLD")], payments, ["10273": product("10273", "238-007-G-OLD", null)])
        assertEquals(["CONC_PARTIAL_PAYMENT_GIVEN_BACK"], codes(fired))
        assertTrue(((Map) fired.bestCauses).values().every { ((Cause) it).rank == 80 })
    }

    @Test
    void theProductQuestionUnlocksUpToRank66() {
        assertEquals(66, BrainQuestions.mayEnableRanks(BrainEngine.forPacks(["oms-netsuite"])).productNetsuiteId)
    }

    @Test
    void aProductAskDroppedForOneOrderIsStillAskedForAnother() {
        Order settled = new Order(orderId: "M1")
        Order open = new Order(orderId: "M2")
        Product old = new Product(productId: "10273")
        Map plan = BrainAskPlanner.plan([new Ask("productNetsuiteId", old, settled), new Ask("productNetsuiteId", old, open)],
                [(settled): Cause.expected(settled, "CONC_PARTIAL_PAYMENT_GIVEN_BACK", 80)], "GORJANA", [productNetsuiteId: 66])
        assertEquals([productNetsuiteId: ["10273"]], plan.toFetch)
        assertEquals(1, plan.dropped)
    }

    @Test
    void theDefaultLookupReadsHotwaxProductsById() {
        Map lookup = BrainQuestions.defaultLookup("productNetsuiteId", "gorjana_oms")
        assertEquals("OMS_PRODUCTS_GQL", lookup.systemEnumId)
        assertEquals("productId", lookup.keyField)
        assertEquals("gorjana_oms", lookup.sourceConfigId)
    }

    @Test
    void theR1ExtractKeepsTheItemsProductAndSku() {
        assertTrue(BrainFactAdapter.recordFieldsFor("ORDER_LINE", "FILE_1").containsAll(["productId", "sku"]))
    }

    // ---- DAR-BE-373 (Aditi 2026-11-26): R7 is the one presence check for orders, so it must reach the product causes R1
    // reached from its lines. The same order as an R7 finding: its read is the order header, with no items.

    private static Map r7(String orderId) {
        return [key: orderId, bucket: "MISSING_FROM_FILE_2", sides: [
                FILE_1: [presence: "KEPT", record: [orderId: orderId, orderName: "#GOR197325417", grandTotal: 697.06,
                                                   statusId: "ORDER_COMPLETED"]],
                FILE_2: [presence: "ABSENT", firstFieldPresence: "ABSENT"]]]
    }

    private static Map items(String orderId, List<Map> lines) { [(orderId): [orderId: orderId, orderItems: lines]] }

    private static Map fireR7(Map finding, Map payments, Map products, Map orderItems) {
        return BrainEngine.forPacks(["oms-netsuite"]).fire(BrainFactAdapter.facts("order", finding, payments, [:], products,
                orderItems == null ? null : [orderItems: orderItems]) as List<Object>)
    }

    private static List<String> asked(Map fired) { ((List<Ask>) fired.asks).collect { it.question }.unique().sort() }

    @Test
    void anR7OrderNotInNetsuiteAsksForItsItemsFirst() {
        Map fired = fireR7(r7("M1090448"), [:], [:], null)
        Ask ask = ((List<Ask>) fired.asks).find { it.question == "orderItems" }
        assertEquals("M1090448", ((Order) ask.subject).orderId)
        assertFalse(asked(fired).contains("productNetsuiteId"), "no item yet, so no product to ask about")
    }

    @Test
    void itsItemsAskForTheirProductsAndNotForTheItemsAgain() {
        Map fired = fireR7(r7("M1090448"), [:], [:], items("M1090448", [[productId: "10273", sku: "238-007-G-OLD"]]))
        assertTrue(asked(fired).contains("productNetsuiteId"))
        assertFalse(asked(fired).contains("orderItems"))
        assertEquals("10273", ((Product) ((List<Ask>) fired.asks).find { it.question == "productNetsuiteId" }.subject).productId)
    }

    @Test
    void anR7OrderWithARetiredSkuConcludesSoldOnARetiredSku() {
        Map fired = fireR7(r7("M1090448"), [M1090448: paidInFull(697.06)], ["10273": product("10273", "238-007-G-OLD", null)],
                items("M1090448", [[productId: "10273", sku: "238-007-G-OLD"], [productId: "10278", sku: "238-007-G"]]))
        assertEquals(["CONC_RETIRED_SKU"], codes(fired), "one finding per order, with its retired SKU's cause")
    }

    @Test
    void anR7OrderWhoseProductHasNoNetsuiteIdIsProductNotInNetsuite() {
        assertEquals(["CONC_PRODUCT_NOT_IN_NETSUITE"], codes(fireR7(r7("M1"), [M1: paidInFull(10)],
                ["12360": product("12360", "HG-NECK", null)], items("M1", [[productId: "12360", sku: "HG-NECK"]]))))
    }

    // DAR-BE-464 (forum request, Aditi set it to Planned 2026-12-10): gorjana F-217858, M1409181 (#GOR197603577), said
    // "The item's product has no NetSuite id in HotWax: Diagnostics" and nothing more, so the reader took "Diagnostics" for a
    // label and checked every line by hand. It was the line's SKU (HotWax's internalName for the product). The evidence names
    // each product of the order that has no NetSuite id, by SKU and HotWax product id, in SKU order, and no other product.
    private static List<String> productLines(Map fired) {
        Cause c = ((List<Conclusion>) fired.conclusions).find { it.cause.code == "CONC_PRODUCT_NOT_IN_NETSUITE" }?.cause
        assertNotNull(c, "the case is not hollow: ${codes(fired)}")
        BrainEngine engine = BrainEngine.forPacks(["oms-netsuite"])
        return c.because.findAll { it.getClass().simpleName == "ProductNotInNetsuite" }.collect {
            BrainConclude.fill(engine.factMetadata(it).value, it)
        }
    }

    @Test
    void theEvidenceNamesTheProductWithNoNetsuiteIdBySkuAndHotwaxProduct() {
        Map fired = fireR7(r7("M1409181"), [M1409181: paidInFull(10)],
                ["10900": product("10900", "Diagnostics", null), "12360": product("12360", "HG-NECK", "28792")],
                items("M1409181", [[productId: "12360", sku: "HG-NECK"], [productId: "10900", sku: "Diagnostics"]]))
        assertEquals(["SKU Diagnostics, HotWax product 10900"], productLines(fired), "the product with a NetSuite id is not named")
    }

    @Test
    void everyProductWithNoNetsuiteIdIsNamedInSkuOrderWhateverTheLineOrder() {
        Map products = ["20002": product("20002", "BBB-1", null), "20001": product("20001", "AAA-1", null),
                        "20003": product("20003", "CCC-1", "555")]
        List<Map> lines = [[productId: "20002", sku: "BBB-1"], [productId: "20003", sku: "CCC-1"], [productId: "20001", sku: "AAA-1"]]
        List<String> forward = productLines(fireR7(r7("M2"), [M2: paidInFull(10)], products, items("M2", lines)))
        List<String> backward = productLines(fireR7(r7("M2"), [M2: paidInFull(10)], products, items("M2", lines.reverse())))
        assertEquals(["SKU AAA-1, HotWax product 20001", "SKU BBB-1, HotWax product 20002"], forward)
        assertEquals(forward, backward)
    }

    @Test
    void anOrderHotwaxAnsweredWithNoItemsAsksNothingMoreAndConcludesNoProductCause() {
        Map fired = fireR7(r7("M1"), [M1: paidInFull(10)], [:], [M1: null])
        assertEquals([], asked(fired).findAll { it in ["orderItems", "productNetsuiteId"] })
        assertFalse(codes(fired).any { it in ["CONC_RETIRED_SKU", "CONC_PRODUCT_NOT_IN_NETSUITE"] })
    }

    @Test
    void anR1LineNeverAsksForItsOrdersItems() {
        assertFalse(asked(fire([r1("M1090448", "10273", "238-007-G-OLD")], [:], [:])).contains("orderItems"))
    }

    @Test
    void controlAnR7OrderNetsuiteHasAsksNothing() {
        Map inNetsuite = r7("M2")
        inNetsuite.bucket = "MATCHED"
        assertEquals([], asked(fireR7(inNetsuite, [:], [:], null)))
    }

    @Test
    void theItemsQuestionUnlocksUpToRank66() {
        assertEquals(66, BrainQuestions.mayEnableRanks(BrainEngine.forPacks(["oms-netsuite"])).orderItems)
    }

    @Test
    void theItemsLookupReadsHotwaxOrdersByIdAndSurvivesTheParameterFilter() {
        Map lookup = BrainQuestions.defaultLookup("orderItems", "gorjana_oms")
        assertEquals("OMS_GQL", lookup.systemEnumId)
        assertEquals("orderId", lookup.keyField)
        assertEquals("gorjana_oms", lookup.sourceConfigId)
        // Only keepRecordFields reaches an extract (DAR-BE-174); asking for orderItems there is what attaches the items.
        assertEquals([keepRecordFields: ["orderId", "orderItems"]],
                darpan.reconciliation.conclusion.ConclusionLookupSupport.safeParameters(lookup))
    }

    @Test
    void aReadThatKeptOrderItemsAnswersFromTheRecord() {
        Map finding = r7("M1")
        finding.sides.FILE_1.record.orderItems = [[productId: "12360", sku: "HG-NECK"]]
        Map answers = BrainConclude.answersInRecords("order", [finding], BrainQuestionCatalog.ENTRIES)
        assertEquals([orderItems: [[productId: "12360", sku: "HG-NECK"]]], answers.orderItems.M1)
    }
}
