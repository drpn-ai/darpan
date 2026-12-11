package darpan.reconciliation.conclusion

import darpan.reconciliation.source.KeepArtifacts
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-UI-044. The conclude pass over a real-shaped result document: evidence from both sides' kept
 * records and the sidecar of what their filters dropped, a conclusion per finding, and counts that
 * always add up to the rows written.
 */
class RunConclusionSupportTests {

    @TempDir
    File tempDir

    private static final String FILE1 = "HotWax"
    private static final String FILE2 = "NetSuite"
    private static final String SEP = "\u001F"

    private static Map cond(Map m) {
        return [presence: "ANY", keyScope: "FULL", fieldExpression: null, operator: null, conditionValues: []] + m
    }

    private static final List BACKORDER_RULES = [
            [conclusionEnumId: "CONC_NS_BACKORDERED", label: "Backordered in NetSuite", appliesToBucket: "MISSING_FROM_FILE_2",
             conditions: [cond(subject: "FILE_2", presence: "EXCLUDED", checkLabel: "NetSuite has the line"),
                          cond(subject: "FILE_2", fieldExpression: "quantityBackordered", operator: "GT_ZERO", checkLabel: "On backorder")]],
    ]
    private static final List NEVER_REACHED_RULES = [
            [conclusionEnumId: "CONC_NEVER_REACHED_NS", label: "Never reached NetSuite", appliesToBucket: "MISSING_FROM_FILE_2",
             conditions: [cond(subject: "FILE_2", presence: "ABSENT", keyScope: "FIRST_FIELD", checkLabel: "NetSuite has no line for the order")]],
    ]
    private static final Map HOTWAX_EVIDENCE = [system: "HotWax", state: "statusId",
                                                stateLabels: [ITEM_COMPLETED: "Completed"], facts: ["facilityId", "orderItemSeqId"]]
    private static final Map NETSUITE_EVIDENCE = [system: "NetSuite", state: "status",
                                                  stateLabels: [B: "Pending Fulfillment"], facts: ["orderLineId", "quantityShipped", "quantityBackordered"]]

    private static Map missingRow(String id, String presentIn, String missingIn, Map data = null) {
        return [diffType : "missing_in_${missingIn}".toString(), compareScopeId: "SCOPE_1", objectType: "ORDER_LINE_UNIT",
                primaryId: id, presentIn: presentIn, missingIn: missingIn,
                data     : JsonOutput.toJson(data ?: [omsOrderId: id.split(SEP)[0]]),
                message  : "Present in ${presentIn}, missing in ${missingIn}".toString()]
    }

    /** Mirrors ReconciliationServices.writeDiffDatasetOutput's writer exactly. */
    private File writeDiffDocument(List<Map> rows, Map summary = null, List warnings = null) {
        File file = new File(tempDir, "ruleset-diff-${System.nanoTime()}.json")
        file.withWriter("UTF-8") { writer ->
            writer << "{\n"
            writer << "\"metadata\":" + JsonOutput.toJson([file1Label: FILE1, file2Label: FILE2]) + ",\n"
            writer << "\"summary\":" + JsonOutput.toJson(summary ?: [totalDifferences: rows.size()]) + ",\n"
            writer << "\"validationErrors\":" + JsonOutput.toJson([]) + ",\n"
            writer << "\"processingWarnings\":" + JsonOutput.toJson(warnings ?: []) + ",\n"
            writer << "\"differences\":["
            boolean first = true
            rows.each { Map r ->
                if (!first) writer << ","
                writer << "\n" << JsonOutput.toJson(r)
                first = false
            }
            writer << "]\n}"
        }
        return file
    }

    private File extract(String name, List records, Map metadata = [:]) {
        File f = new File(tempDir, name)
        f.text = JsonOutput.toJson([records: records, metadata: metadata])
        return f
    }

    private static void sidecar(File extractFile, List records, boolean truncated = false) {
        Map c = ExcludedRecordsSidecar.newCollector()
        records.each { Map r -> ExcludedRecordsSidecar.collect(c, r, [sequenceNum: 1, fieldExpression: "quantityShipped"]) }
        c.truncated = truncated
        ExcludedRecordsSidecar.write(new File(extractFile.parentFile, ExcludedRecordsSidecar.fileNameFor(extractFile.name)), c, extractFile.name)
    }

    private Map args(File doc, List rules, File nsExtract = null, File omsExtract = null) {
        return [diffFile: doc, file1Label: FILE1, file2Label: FILE2, singleSided: false, rules: rules,
                file1   : [extractFile: omsExtract ?: extract("oms-${System.nanoTime()}.json", []), keyFields: ["omsOrderId", "orderItemSeqId"],
                           idNormalizer: null, evidence: HOTWAX_EVIDENCE],
                file2   : [extractFile: nsExtract ?: extract("ns-${System.nanoTime()}.json", []), keyFields: ["orderId", "orderLineId"],
                           idNormalizer: null, evidence: NETSUITE_EVIDENCE]]
    }

    private static Map parse(File f) {
        return (Map) new JsonSlurper().parseText(f.getText("UTF-8"))
    }

    /** DAR-BE-151: a scope in the brain takes the brain's conclusion where it has one and the tree's for the rest. */
    @Test
    void aBrainScopeWritesTheBrainsConclusionAndTheTreesForTheRest() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        File doc = writeDiffDocument([
                missingRow("M1088731${SEP}01", FILE1, FILE2, [omsOrderId: "M1088731", orderItemSeqId: "01", orderGrandTotal: 371.54]),
                missingRow("M2${SEP}01", FILE1, FILE2, [omsOrderId: "M2", orderItemSeqId: "01", orderGrandTotal: 50])])
        List asked = []
        Map a = args(doc, NEVER_REACHED_RULES) + [brain: [kind: "orderLine", tenantId: "T_BRAIN", labelFor: { String c -> c },
                fetchQuestion: { String q, List ids -> asked << ids; [M1088731: [orderId: "M1088731", paymentPreferenceSlotsFull: false,
                        paymentPreferences: [[paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_SETTLED", maxAmount: "10"],
                                             [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_REFUNDED", maxAmount: "10"]]]] }]]

        Map result = RunConclusionSupport.concludeRun(a)

        assertEquals([["M1088731", "M2"]], asked, "both orders are asked once, together")
        Map byId = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it.conclusion] }
        assertEquals("CONC_PARTIAL_PAYMENT_GIVEN_BACK", byId["M1088731${SEP}01".toString()].code)
        assertEquals("CONC_NEVER_REACHED_NS", byId["M2${SEP}01".toString()].code, "nothing found for M2: the tree concludes it")
        assertEquals(1, result.counts.CONC_PARTIAL_PAYMENT_GIVEN_BACK)
        assertEquals(1, result.counts.CONC_NEVER_REACHED_NS)
        assertEquals(2, result.brain.asked, "two orders asked in one call")
        // DAR-BE-228: the ledger travels with the counts.
        assertEquals(2, result.brain.questions.orderPayments.asked)
        assertEquals(1, result.brain.questions.orderPayments.batches)
    }

    // DAR-BE-464 (b) (Aditi 2026-12-11: "b", no new read): an R7 finding's HotWax record is the order header, so the finding
    // listed no lines. The brain already asked HotWax for the order's items (DAR-BE-373); that answer rides on the row's own
    // record as orderItems, so the finding lists every line (AuditRecordFacts.orderLines) beside the cause naming the bad one.
    private Map r7Args(File doc) {
        return [diffFile: doc, file1Label: FILE1, file2Label: FILE2, singleSided: false, rules: NEVER_REACHED_RULES,
                file1   : [extractFile: extract("oms-${System.nanoTime()}.json", []), keyFields: ["orderId"], idNormalizer: null,
                           evidence: HOTWAX_EVIDENCE],
                file2   : [extractFile: extract("ns-${System.nanoTime()}.json", []), keyFields: ["orderId"], idNormalizer: null,
                           evidence: NETSUITE_EVIDENCE]]
    }

    private static final List<Map> M1409181_ITEMS = [
            [orderItemSeqId: "00101", externalId: "501", productId: "12360", sku: "HG-NECK", productTypeId: "FINISHED_GOOD",
             quantity: 1, statusId: "ITEM_COMPLETED"],
            [orderItemSeqId: "00102", externalId: "502", productId: "10900", sku: "Diagnostics", productTypeId: "SERVICE",
             quantity: 1, statusId: "ITEM_COMPLETED"]]

    private static Closure r7Answers(List asked) {
        return { String q, List ids ->
            asked << q
            Map answers = [orderPayments    : [M1409181: [orderId: "M1409181", paymentPreferenceSlotsFull: false, paymentPreferences:
                                    [[paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_SETTLED", maxAmount: "10"]]]],
                           orderItems       : [M1409181: [orderId: "M1409181", orderItems: M1409181_ITEMS]],
                           productNetsuiteId: ["10900": [productId: "10900", internalName: "Diagnostics", netsuiteProductId: null],
                                               "12360": [productId: "12360", internalName: "HG-NECK", netsuiteProductId: "28792"]]]
            ids.collectEntries { [(it): ((Map) answers.get(q))?.get(it)] }.findAll { it.value != null }
        }
    }

    @Test
    void anR7FindingKeepsTheItemsTheBrainReadSoItListsEveryLine() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        File doc = writeDiffDocument([
                missingRow("M1409181", FILE1, FILE2, [orderId: "M1409181", orderName: "#GOR197603577", grandTotal: 10, statusId: "ORDER_COMPLETED"]),
                missingRow("M2", FILE1, FILE2, [orderId: "M2", orderName: "#GOR2", grandTotal: 10, statusId: "ORDER_COMPLETED"])])
        List asked = []
        Map result = RunConclusionSupport.concludeRun(r7Args(doc) + [brain: [kind: "order", tenantId: "T_464", labelFor: { String c -> c },
                fetchQuestion: r7Answers(asked)]])

        assertTrue(asked.contains("orderItems"), "the case is not hollow: the brain asked for the items")
        Map byId = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it] }
        Map row = (Map) byId.M1409181
        assertEquals("CONC_PRODUCT_NOT_IN_NETSUITE", ((Map) row.conclusion).code, "asked ${asked}; brain ${result.brain}")
        Map data = (Map) new JsonSlurper().parseText(row.data as String)
        assertEquals("#GOR197603577", data.orderName, "the read's own fields stay")
        assertEquals(M1409181_ITEMS, data.orderItems)
        assertEquals([["501", "HG-NECK", "Completed"], ["502", "Diagnostics", "Completed"]],
                darpan.audit.AuditRecordFacts.orderLines(data).collect { [it.id, it.sku, it.status] }, "every line, the fine one too")
        assertFalse(((Map) new JsonSlurper().parseText(((Map) byId.M2).data as String)).containsKey("orderItems"),
                "HotWax answered no items for M2: its record gains none")
    }

    @Test
    void aRecordThatAlreadyCarriesItsItemsKeepsThem() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        List<Map> own = [[orderItemSeqId: "00101", productId: "12360", sku: "HG-NECK", quantity: 2, statusId: "ITEM_APPROVED"]]
        File doc = writeDiffDocument([missingRow("M1409181", FILE1, FILE2, [orderId: "M1409181", grandTotal: 10, statusId: "ORDER_COMPLETED", orderItems: own])])
        List asked = []
        RunConclusionSupport.concludeRun(r7Args(doc) + [brain: [kind: "order", tenantId: "T_464_OWN", labelFor: { String c -> c },
                fetchQuestion: r7Answers(asked)]])

        assertFalse(asked.contains("orderItems"), "the record answered it (DAR-BE-227)")
        Map row = (Map) ((List<Map>) parse(doc).differences).find { it.primaryId == "M1409181" }
        assertEquals(own, ((Map) new JsonSlurper().parseText(row.data as String)).orderItems)
    }

    // DAR-BE-151 (prod gorjana R1, Nov 1-9: 25,295 rows, 24,635 of them billed lines HotWax's read does not cover): only
    // the rows the brain's statements read count toward its cap, so rows of another bucket listed first cannot use it up
    // ("The brain concluded 20000 of 25295 findings", asked 0).
    @Test
    void rowsOfABucketTheBrainNeverReadsDoNotUseUpItsCap() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        int saved = RunConclusionSupport.maxBrainFindings
        RunConclusionSupport.maxBrainFindings = 1
        try {
            Map paid = [orderId: "X", paymentPreferenceSlotsFull: false, paymentPreferences: [
                    [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_SETTLED", maxAmount: "10"],
                    [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_REFUNDED", maxAmount: "10"]]]
            File doc = writeDiffDocument([
                    missingRow("B1${SEP}01", FILE2, FILE1, [orderId: "B1", orderLineId: "01"]),
                    missingRow("M7${SEP}01", FILE1, FILE2, [omsOrderId: "M7", orderItemSeqId: "01", orderGrandTotal: 50])])
            Map a = args(doc, NEVER_REACHED_RULES) + [brain: [kind: "orderLine", tenantId: "T_BUCKET", labelFor: { String c -> c },
                    fetchQuestion: { String q, List ids -> ids.collectEntries { [(it): paid] } }]]
            Map result = RunConclusionSupport.concludeRun(a)
            Map byId = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it.conclusion.code] }
            assertEquals("CONC_PARTIAL_PAYMENT_GIVEN_BACK", byId["M7${SEP}01".toString()], "the brain still reaches its row")
            assertFalse(((List) result.brain.warnings).any { it.toString().contains(" of ") }, "the other bucket's row is not counted")
        } finally {
            RunConclusionSupport.maxBrainFindings = saved
        }
    }

    // DAR-BE-462 (prod gorjana R7, 2026-12-10): the DRL owes a fix for an order sold on a retired -OLD SKU; the tenant ruled it
    // expected on the run's BRAIN row (node 30, outcome EXPECTED), and the re-check of F-151748 (M1285839) still wrote it
    // "expected": false, because the BRAIN rows never reached the codes the run marks expected. The tenant's outcome on a brain
    // cause decides, as a tree rule's does: EXPECTED marks it (with the check that reports it), HIDE drops it.
    private Map retiredSkuRun(File doc, List<Map> brainOutcomes) {
        return args(doc, NEVER_REACHED_RULES) + [brainOutcomes: brainOutcomes, brain: [kind: "orderLine", tenantId: "T_OLD",
                labelFor: { String c -> c }, shareAnswers: false, fetchQuestion: { String q, List ids ->
                    q == "orderPayments" ? [M1285839: [paymentPreferenceSlotsFull: false, paymentPreferences: [
                            [paymentMethodTypeId: "EXT_SHOP_PAYMENTS", statusId: "PAYMENT_SETTLED", maxAmount: 413.4]]]] :
                    q == "productNetsuiteId" ? ["10274": [productId: "10274", internalName: "238-009-G-OLD", netsuiteProductId: null]] : [:]
                }]]
    }

    private File retiredSkuDoc() {
        return writeDiffDocument([missingRow("M1285839${SEP}01", FILE1, FILE2, [omsOrderId: "M1285839", orderItemSeqId: "01",
                orderGrandTotal: 413.4, productId: "10274", sku: "238-009-G-OLD"])])
    }

    @Test
    void aBrainCausesTreeOutcomeDecidesWhetherItIsExpected() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        File owed = retiredSkuDoc()
        RunConclusionSupport.concludeRun(retiredSkuRun(owed, []))
        Map fix = ((List<Map>) parse(owed).differences)[0].conclusion as Map
        assertEquals("CONC_RETIRED_SKU", fix.code, "the case is not hollow")
        assertFalse(fix.expected as boolean, "with no outcome on its row, the DRL's fix stands")

        darpan.conclusion.brain.BrainAnswerStore.clear()
        File ruled = retiredSkuDoc()
        RunConclusionSupport.concludeRun(retiredSkuRun(ruled, [[conclusionEnumId: "CONC_RETIRED_SKU", outcome: "EXPECTED", ownerCheckCode: "R9"]]))
        Map expected = ((List<Map>) parse(ruled).differences)[0].conclusion as Map
        assertEquals("CONC_RETIRED_SKU", expected.code)
        assertTrue(expected.expected as boolean, "the tenant's EXPECTED on the brain row marks it")
        assertEquals("R9", expected.owner, "and names the check that reports its rows")

        darpan.conclusion.brain.BrainAnswerStore.clear()
        File hidden = retiredSkuDoc()
        Map result = RunConclusionSupport.concludeRun(retiredSkuRun(hidden, [[conclusionEnumId: "CONC_RETIRED_SKU", outcome: "HIDE"]]))
        assertEquals([], parse(hidden).differences, "HIDE on the brain row drops it from the result")
        assertEquals(1, ((Map) result.hidden).CONC_RETIRED_SKU)
    }

    /** Security review 2026-10-28: the brain takes at most a bounded number of findings per run; the tree concludes the rest. */
    @Test
    void theBrainTakesABoundedNumberOfFindingsAndTheTreeTheRest() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        int saved = RunConclusionSupport.maxBrainFindings
        RunConclusionSupport.maxBrainFindings = 1
        try {
            Map paid = [orderId: "X", paymentPreferenceSlotsFull: false, paymentPreferences: [
                    [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_SETTLED", maxAmount: "10"],
                    [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_REFUNDED", maxAmount: "10"]]]
            File doc = writeDiffDocument([
                    missingRow("M7${SEP}01", FILE1, FILE2, [omsOrderId: "M7", orderItemSeqId: "01", orderGrandTotal: 50]),
                    missingRow("M8${SEP}01", FILE1, FILE2, [omsOrderId: "M8", orderItemSeqId: "01", orderGrandTotal: 50])])
            Map a = args(doc, NEVER_REACHED_RULES) + [brain: [kind: "orderLine", tenantId: "T_CAP", labelFor: { String c -> c },
                    fetchQuestion: { String q, List ids -> ids.collectEntries { [(it): paid] } }]]
            Map result = RunConclusionSupport.concludeRun(a)
            Map byId = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it.conclusion.code] }
            assertEquals("CONC_PARTIAL_PAYMENT_GIVEN_BACK", byId["M7${SEP}01".toString()])
            assertEquals("CONC_NEVER_REACHED_NS", byId["M8${SEP}01".toString()])
            assertTrue(((List) result.brain.warnings).any { it.toString().contains("1 of 2") })
        } finally {
            RunConclusionSupport.maxBrainFindings = saved
        }
    }

    // DAR-OPS-029 S03b OC198 (B3): past the cap, which findings the brain takes follows their keys, not the document's row
    // order: M7 sorts first, so the brain concludes it however the rows were listed.
    @Test
    void pastTheCapTheBrainTakesTheSameFindingsInAnyRowOrder() {
        darpan.conclusion.brain.BrainAnswerStore.clear()
        int saved = RunConclusionSupport.maxBrainFindings
        RunConclusionSupport.maxBrainFindings = 1
        try {
            Map paid = [orderId: "X", paymentPreferenceSlotsFull: false, paymentPreferences: [
                    [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_SETTLED", maxAmount: "10"],
                    [paymentMethodTypeId: "EXT_SHOP_CASH", statusId: "PAYMENT_REFUNDED", maxAmount: "10"]]]
            File doc = writeDiffDocument([
                    missingRow("M8${SEP}01", FILE1, FILE2, [omsOrderId: "M8", orderItemSeqId: "01", orderGrandTotal: 50]),
                    missingRow("M7${SEP}01", FILE1, FILE2, [omsOrderId: "M7", orderItemSeqId: "01", orderGrandTotal: 50])])
            Map a = args(doc, NEVER_REACHED_RULES) + [brain: [kind: "orderLine", tenantId: "T_CAP_ORDER", labelFor: { String c -> c },
                    fetchQuestion: { String q, List ids -> ids.collectEntries { [(it): paid] } }]]
            RunConclusionSupport.concludeRun(a)
            Map byId = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it.conclusion.code] }
            assertEquals("CONC_PARTIAL_PAYMENT_GIVEN_BACK", byId["M7${SEP}01".toString()], "the first key, not the first row")
            assertEquals("CONC_NEVER_REACHED_NS", byId["M8${SEP}01".toString()])
        } finally {
            RunConclusionSupport.maxBrainFindings = saved
        }
    }

    /**
     * DAR-BE-118 (gorjana R8, F-104609): a return whose order is backordered in NetSuite. Only the findings that reach the
     * rule reading the lookup are asked about, each id once, in one call; a found record names the cause, a miss falls through.
     */
    @Test
    void aLookupAsksOnlyForTheFindingsThatReachItsRuleAndConcludesWithTheAnswer() {
        List rules = [
                [conclusionEnumId: "C_NO_ORDER", label: "Its order never reached NetSuite", appliesToBucket: "MISSING_FROM_FILE_2",
                 conditions: [cond(subject: "FILE_1", fieldExpression: "orderNetsuiteId", operator: "BLANK", checkLabel: "No order id")]],
                [conclusionEnumId: "C_BACKORDER", label: "Its order is backordered in NetSuite", appliesToBucket: "MISSING_FROM_FILE_2",
                 conditions: [cond(subject: "FILE_1", fieldExpression: "orderInNetsuite.backordered", operator: "GT", conditionValues: ["0"],
                                   checkLabel: "Units backordered")]],
                [conclusionEnumId: "C_NOT_IN_NS", label: "Return not in NetSuite", appliesToBucket: "MISSING_FROM_FILE_2",
                 conditions: [cond(subject: "FILE_1", fieldExpression: "statusId", operator: "IN", conditionValues: ["RETURN_COMPLETED"],
                                   checkLabel: "Completed")]]]
        Closure row = { String id, String orderNs -> [diffType: "missing_in_${FILE2}".toString(), primaryId: id, presentIn: FILE1,
                missingIn: FILE2, data: JsonOutput.toJson([returnId: id, statusId: "RETURN_COMPLETED", orderNetsuiteId: orderNs])] }
        File doc = writeDiffDocument([row("R1", null), row("R2", "81"), row("R3", "82"), row("R4", "81")])
        List<List<String>> asked = []
        Map a = args(doc, rules)
        a.file1 = [extractFile: extract("oms-r.json", []), keyFields: ["returnId"], idNormalizer: null, evidence: HOTWAX_EVIDENCE]
        a.lookups = [[name: "orderInNetsuite", subject: "FILE_1", idField: "orderNetsuiteId", keyField: "internalId", systemEnumId: "NETSUITE_SUITEQL"]]
        a.fetchLookup = { Map lookup, List<String> ids -> asked.add(ids); return ["81": [internalId: "81", backordered: "2"]] }

        Map result = RunConclusionSupport.concludeRun(a)

        assertEquals([["81", "82"]], asked, "R1 is explained first; 81 and 82 are asked once, together")
        Map byId = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it.conclusion] }
        assertEquals(["C_NO_ORDER", "C_BACKORDER", "C_NOT_IN_NS", "C_BACKORDER"], ["R1", "R2", "R3", "R4"].collect { byId[it].code })
        assertEquals("2", ((List<Map>) byId.R2.checks).find { it.label == "Units backordered" }.value)
        assertEquals(2, result.counts.C_BACKORDER)
        // DAR-BE-372 rule 2: what the lookup found rides on the row, so the finding keeps the record its rules read.
        Map rows = ((List<Map>) parse(doc).differences).collectEntries { [(it.primaryId): it] }
        assertEquals([[name: "orderInNetsuite", systemEnumId: "NETSUITE_SUITEQL", record: [internalId: "81", backordered: "2"]]], rows.R2.lookedUp)
        assertEquals(null, rows.R3.lookedUp, "82 was asked and not found")
        assertEquals(null, rows.R1.lookedUp, "R1 names no NetSuite order")
    }

    /**
     * DAR-UI-099 (Aditi: "always make sure all lines are present within the order"): gorjana M1132010 line 01 is a finding;
     * line 02 is still approved, so R1's unitState filter set it aside. NetSuite's store-credit payment line has no HotWax
     * line id (SO7365765 "Store Credit - Redemption"). Every line of the order rides on the row, kept or set aside, with its key.
     */
    @Test
    void everyLineOfTheRowsOrderRidesOnTheRow() {
        File doc = writeDiffDocument([missingRow("M1132010${SEP}01", FILE1, FILE2, [omsOrderId: "M1132010", orderItemSeqId: "01"])])
        File oms = extract("oms-lines.json", [[omsOrderId: "M1132010", orderItemSeqId: "01", statusId: "ITEM_COMPLETED"],
                                             [omsOrderId: "M9", orderItemSeqId: "01", statusId: "ITEM_COMPLETED"]],
                [configuredExclusions: [[sequenceNum: 1]]])
        sidecar(oms, [[omsOrderId: "M1132010", orderItemSeqId: "02", statusId: "ITEM_APPROVED"]])
        File ns = extract("ns-lines.json", [], [configuredExclusions: [[sequenceNum: 1]]])
        sidecar(ns, [[orderId: "M1132010", itemType: "Payment", itemName: "Store Credit - Redemption", lineAmount: "-89.3"]])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns, oms))
        Map lines = (Map) ((Map) ((List) parse(doc).differences)[0]).firstKeyRecords
        assertEquals([["M1132010${SEP}01".toString(), "KEPT"], ["M1132010${SEP}02".toString(), "EXCLUDED"]],
                ((List<Map>) lines.file1).collect { [it.key, it.presence] }, "the other order's line M9 is not this order's")
        assertEquals([[null, "EXCLUDED", "Store Credit - Redemption"]],
                ((List<Map>) lines.file2).collect { [it.key, it.presence, ((Map) it.record).itemName] })
    }

    // DAR-OPS-029 S03a (handoff from S10, lens E2): past MAX_FIRST_KEY_RECORDS lines per side the rest are left off the row;
    // the row says how many, per side, so "every line of the order" never reads complete when it is not.
    @Test
    void linesPastTheCapAreCountedNotDroppedSilently() {
        int over = RunConclusionSupport.MAX_FIRST_KEY_RECORDS + 2
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2, [omsOrderId: "M1", orderItemSeqId: "01"])])
        File oms = extract("oms-many.json", (1..over).collect { int i -> [omsOrderId: "M1", orderItemSeqId: String.format("%02d", i)] })
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, null, oms))
        Map row = (Map) ((List) parse(doc).differences)[0]
        assertEquals(RunConclusionSupport.MAX_FIRST_KEY_RECORDS, ((List) ((Map) row.firstKeyRecords).file1).size())
        assertEquals([file1: 2], row.firstKeyRecordsOmitted)

        File under = writeDiffDocument([missingRow("M2${SEP}01", FILE1, FILE2, [omsOrderId: "M2", orderItemSeqId: "01"])])
        RunConclusionSupport.concludeRun(args(under, NEVER_REACHED_RULES, null, extract("oms-few.json", [[omsOrderId: "M2", orderItemSeqId: "01"]])))
        assertFalse(((Map) ((List) parse(under).differences)[0]).containsKey("firstKeyRecordsOmitted"), "nothing left off, no count")
    }

    /** Aditi on R1 F-100781: the NetSuite line the run screened out is the finding's NetSuite record; its ids ride on the row. */
    @Test
    void aFoundOtherSideRecordsIdsRideOnTheRow() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2, [omsOrderId: "M1", orderItemSeqId: "01"])])
        File ns = extract("ns-ids.json", [], [configuredExclusions: [[sequenceNum: 1]]])
        sidecar(ns, [[orderId: "M1", orderLineId: "01", tranId: "SO7330652", internalId: "81049165", quantityBackordered: "1", status: "B"]])
        RunConclusionSupport.concludeRun(args(doc, BACKORDER_RULES, ns))
        Map row = (Map) ((List) parse(doc).differences)[0]
        assertEquals([tranId: "SO7330652", internalId: "81049165"], ((Map) row.ids).file2)
    }

    @Test
    void noRulesLeavesTheDocumentByteIdentical() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2)])
        String before = doc.text
        assertFalse(RunConclusionSupport.concludeRun(args(doc, [])).ran as boolean)
        assertEquals(before, doc.text)
    }

    @Test
    void backorderedLineIsConcludedFromTheSidecar() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2,
                [omsOrderId: "M1", orderItemSeqId: "01", statusId: "ITEM_COMPLETED", facilityId: "217"])])
        File ns = extract("ns.json", [], [configuredExclusions: [[sequenceNum: 1]]])
        sidecar(ns, [[orderId: "M1", orderLineId: "01", quantityShipped: "0", quantityBackordered: "1", status: "B"]])

        Map result = RunConclusionSupport.concludeRun(args(doc, BACKORDER_RULES, ns))

        assertTrue(result.ran as boolean)
        Map conclusion = (Map) ((Map) ((List) parse(doc).differences)[0]).conclusion
        assertEquals("CONC_NS_BACKORDERED", conclusion.code)
        Map hotwax = (Map) ((List) conclusion.systems).find { it.side == "FILE_1" }
        Map netsuite = (Map) ((List) conclusion.systems).find { it.side == "FILE_2" }
        assertEquals(["KEPT", "HotWax", "Completed", ["217", "01"]], [hotwax.presence, hotwax.system, hotwax.state, hotwax.facts])
        assertEquals(["EXCLUDED", "Pending Fulfillment", ["01", "0", "1"]], [netsuite.presence, netsuite.state, netsuite.facts])
        assertEquals([[code: "CONC_NS_BACKORDERED", label: "Backordered in NetSuite", count: 1],
                      [code: "UNEXPLAINED", label: "Unexplained", count: 0]], parse(doc).summary.conclusions.counts)
        assertTrue(parse(doc).summary.conclusions.enabled as boolean)
    }

    /**
     * DAR-BE-159. The read-only pass a backtest uses reaches, row by row, exactly the conclusion the conclude step writes:
     * two sides, a filtered side whose excluded records sit in its sidecar, rows missing from either side.
     */
    @Test
    void concludeEachVisitsTheConclusionTheConcludeStepWrites() {
        List<Map> rows = [
                missingRow("M1${SEP}01", FILE1, FILE2, [omsOrderId: "M1", orderItemSeqId: "01", statusId: "ITEM_COMPLETED"]),
                missingRow("M5${SEP}01", FILE1, FILE2, [omsOrderId: "M5", orderItemSeqId: "01"]),
                missingRow("M6${SEP}02", FILE1, FILE2, [omsOrderId: "M6", orderItemSeqId: "02"]),
                missingRow("M7${SEP}01", FILE2, FILE1, [orderId: "M7", orderLineId: "01"])]
        File original = writeDiffDocument(rows)
        File copy = new File(tempDir, "copy-${original.name}")
        copy.bytes = original.bytes
        File ns = extract("ns-each.json", [[orderId: "M6", orderLineId: "01"]], [configuredExclusions: [[sequenceNum: 1]]])
        sidecar(ns, [[orderId: "M1", orderLineId: "01", quantityShipped: "0", quantityBackordered: "1", status: "B"]])
        File oms = extract("oms-each.json", [[omsOrderId: "M1", orderItemSeqId: "01"]])
        List rules = BACKORDER_RULES + NEVER_REACHED_RULES

        List<String> visited = []
        RunConclusionSupport.concludeEach(args(original, rules, ns, oms)) { Map row, Map conclusion -> visited << (conclusion.code as String) }
        RunConclusionSupport.concludeRun(args(copy, rules, ns, oms))

        List<String> written = ((List<Map>) parse(copy).differences).collect { ((Map) it.conclusion).code as String }
        assertEquals(written, visited)
        assertEquals(["CONC_NS_BACKORDERED", "CONC_NEVER_REACHED_NS", "UNEXPLAINED", "UNEXPLAINED"], visited, "the case is not hollow")
        assertFalse(original.text.contains("\"conclusion\""), "concludeEach leaves the document untouched")
    }

    // DAR-OPS-029 S03a (lens E3): the conclude pass and the read-only pass both read WITHIN_HOURS from args.asOf, the run's own
    // time, so a replay years later reaches the conclusion the run reached.
    @Test
    void withinHoursReadsTheRunsOwnTime() {
        List rules = [[conclusionEnumId: "CONC_NOT_BILLED_YET", label: "Not billed yet", appliesToBucket: "MISSING_FROM_FILE_2",
                       conditions: [cond(subject: "FILE_1", fieldExpression: "completedAt", operator: "WITHIN_HOURS",
                                         conditionValues: ["24"], checkLabel: "Completed in the last day")]]]
        Closure<File> doc = { -> writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2,
                [omsOrderId: "M1", orderItemSeqId: "01", completedAt: "2020-01-01T10:00:00Z"])]) }
        java.sql.Timestamp runAt = java.sql.Timestamp.from(java.time.Instant.parse("2020-01-01T12:00:00Z"))
        File replay = doc()
        RunConclusionSupport.concludeRun(args(replay, rules) + [asOf: runAt])
        assertEquals("CONC_NOT_BILLED_YET", onlyConclusion(replay).code)
        List<String> visited = []
        RunConclusionSupport.concludeEach(args(doc(), rules) + [asOf: runAt.time]) { Map row, Map c -> visited << (c.code as String) }
        assertEquals(["CONC_NOT_BILLED_YET"], visited, "the read-only pass reads the same instant")
        File today = doc()
        RunConclusionSupport.concludeRun(args(today, rules))
        assertEquals("UNEXPLAINED", onlyConclusion(today).code, "no run time: the clock, years later")
    }

    /** DAR-OPS-029 S99-018: a cut-off result document is no answer for the read-only pass either (the rewrite already refuses, OC56). */
    @Test
    void concludeEachRefusesACutOffDocument() {
        File whole = writeDiffDocument([missingRow("A${SEP}1", FILE1, FILE2), missingRow("B${SEP}1", FILE1, FILE2)])
        File cut = new File(tempDir, "cut-${whole.name}")
        String text = whole.text
        cut.text = text.substring(0, text.lastIndexOf("]"))
        List<String> visited = []
        IllegalStateException refused = assertThrows(IllegalStateException) {
            RunConclusionSupport.concludeEach(args(cut, BACKORDER_RULES)) { Map row, Map c -> visited << (c.code as String) }
        }
        assertTrue(refused.message.contains("cut off"), refused.message)
    }

    @Test
    void countsSumToTheRowsWritten() {
        File doc = writeDiffDocument([missingRow("A${SEP}1", FILE1, FILE2), missingRow("B${SEP}1", FILE1, FILE2),
                                      missingRow("C${SEP}1", FILE2, FILE1)])
        RunConclusionSupport.concludeRun(args(doc, BACKORDER_RULES))
        Map s = (Map) parse(doc).summary
        assertEquals(3, ((List) s.conclusions.counts).sum { it.count })
        assertEquals(s.totalDifferences, ((List) s.conclusions.counts).sum { it.count })
    }

    @Test
    void aTruncatedSidecarMakesTheMissingSideUnknownNotAbsent() {
        File doc = writeDiffDocument([missingRow("M9${SEP}01", FILE1, FILE2)])
        File ns = extract("ns.json", [], [configuredExclusions: [[sequenceNum: 1]]])
        sidecar(ns, [], true)
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        Map conclusion = (Map) ((Map) ((List) parse(doc).differences)[0]).conclusion
        assertEquals("UNEXPLAINED", conclusion.code)
        assertEquals("UNKNOWN", ((List) conclusion.systems).find { it.side == "FILE_2" }.presence)
    }

    @Test
    void aMissingSidecarOnAFilteredSideIsUnknownToo() {
        File doc = writeDiffDocument([missingRow("M9${SEP}01", FILE1, FILE2)])
        File ns = extract("ns.json", [], [filters: [configuredExclusions: [[sequenceNum: 1]]]])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("UNEXPLAINED", ((Map) ((Map) ((List) parse(doc).differences)[0]).conclusion).code)
    }

    @Test
    void absentOnTheFirstFieldConcludesNeverReached() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES,
                extract("ns.json", [[orderId: "M6", orderLineId: "01"]])))
        assertEquals("CONC_NEVER_REACHED_NS", ((Map) ((Map) ((List) parse(doc).differences)[0]).conclusion).code)
    }

    @Test
    void anOrderPresentOnAnotherLineIsNotNeverReached() {
        File doc = writeDiffDocument([missingRow("M5${SEP}02", FILE1, FILE2)])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES,
                extract("ns.json", [[orderId: "M5", orderLineId: "01"]])))
        assertEquals("UNEXPLAINED", ((Map) ((Map) ((List) parse(doc).differences)[0]).conclusion).code)
    }

    /**
     * DAR-BE-400b (Aditi 2026-11-29, Q3): an uploaded side is often a CSV; the conclude pass reads its records from the CSV's
     * header and rows, as the compare does, so a CSV side concludes like a JSON one (the conclusion engine is unchanged).
     */
    @Test
    void aCsvSideIsReadForItsRecordsAndConcludes() {
        File present = new File(tempDir, "ns-present.csv")
        present.text = "orderId,orderLineId\nM5,01\n"
        File onAnotherLine = writeDiffDocument([missingRow("M5${SEP}02", FILE1, FILE2)])
        RunConclusionSupport.concludeRun(args(onAnotherLine, NEVER_REACHED_RULES, present))
        assertEquals("UNEXPLAINED", ((Map) ((Map) ((List) parse(onAnotherLine).differences)[0]).conclusion).code,
                "the CSV's order M5 is read, so M5 line 02 is not never-reached")

        File other = new File(tempDir, "ns-other.csv")
        other.text = "orderId,orderLineId\n\"M6\",\"01\"\n"
        File neverReached = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        RunConclusionSupport.concludeRun(args(neverReached, NEVER_REACHED_RULES, other))
        assertEquals("CONC_NEVER_REACHED_NS", ((Map) ((Map) ((List) parse(neverReached).differences)[0]).conclusion).code)
    }

    @Test
    void singleSidedFindingsUseTheFindingBucket() {
        File doc = writeDiffDocument([[diffType: "FINDING", primaryId: "SO1", presentIn: FILE1,
                                       data: JsonOutput.toJson([internalId: "SO1", status: "F"])]])
        List rules = [[conclusionEnumId: "CONC_SHIPPED_NOT_INVOICED", label: "Shipped, never invoiced", appliesToBucket: "FINDING",
                       conditions: [cond(subject: "FILE_1", fieldExpression: "status", operator: "IN", conditionValues: ["F"], checkLabel: "Pending Billing")]]]
        RunConclusionSupport.concludeRun([diffFile: doc, file1Label: FILE1, file2Label: null, singleSided: true, rules: rules,
                                          file1   : [extractFile: extract("f1.json", []), keyFields: ["internalId"], evidence: NETSUITE_EVIDENCE],
                                          file2   : null])
        Map conclusion = (Map) ((Map) ((List) parse(doc).differences)[0]).conclusion
        assertEquals("CONC_SHIPPED_NOT_INVOICED", conclusion.code)
        assertEquals(1, ((List) conclusion.systems).size())
    }

    private static Map onlyConclusion(File doc) {
        return (Map) ((Map) ((List) parse(doc).differences)[0]).conclusion
    }

    // ---- DAR-BE-318 (3b2b-11): Keep in Spark. The extract holds every record; the set-aside artifact says which were set aside.

    private static final Map KEEP_COUNTS = [sequenceNum: 1, fieldExpression: "quantityShipped", excludedCount: 1, fieldAbsentCount: 0]

    private File keepExtract(String name, List records, List setAsideRows, List configured) {
        File f = extract(name, records)
        KeepArtifacts.writeSummary(f, [rules: [[id: "A:1", sequenceNum: 1, label: "quantityShipped"]],
                                       configuredExclusions: configured, keptCount: records.size() - setAsideRows.size(),
                                       setAsideCount: setAsideRows.size()])
        KeepArtifacts.writeRows(f, setAsideRows.collect { [it, "A:1"] }.iterator())
        return f
    }

    @Test
    void aSetAsideRecordIsNotKept() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        // Row 0 is set aside; it is the only record of order M5, so M5 must read as not found, not kept.
        File ns = keepExtract("ns.json", [[orderId: "M5", orderLineId: "01"], [orderId: "M6", orderLineId: "01"]], [0], [KEEP_COUNTS])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        Map f2 = (Map) ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }
        assertFalse(f2.presence == "KEPT")
    }

    @Test
    void aSideFileSideReadsItsSetAsideRecordsAsExcluded() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2,
                [omsOrderId: "M1", orderItemSeqId: "01", statusId: "ITEM_COMPLETED", facilityId: "217"])])
        File ns = keepExtract("ns.json", [[orderId: "M1", orderLineId: "01", quantityShipped: "0", quantityBackordered: "1", status: "B"]],
                [0], [KEEP_COUNTS])
        // the side file the Keep step writes: each set-aside record with _excludedBy "sequenceNum:label"
        Map collector = ExcludedRecordsSidecar.newCollector()
        KeepArtifacts.forEachSetAsideRecord(ns) { Map record, String ruleId ->
            ExcludedRecordsSidecar.collect(collector, record, [sequenceNum: 1, fieldExpression: "quantityShipped"])
        }
        ExcludedRecordsSidecar.write(new File(ns.parentFile, ExcludedRecordsSidecar.fileNameFor(ns.name)), collector, ns.name)
        RunConclusionSupport.concludeRun(args(doc, BACKORDER_RULES, ns))
        Map netsuite = (Map) ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }
        assertEquals("CONC_NS_BACKORDERED", onlyConclusion(doc).code)
        assertEquals("EXCLUDED", netsuite.presence)
    }

    @Test
    void aSideWithoutASideFileIsUnknownWhenSomethingWasSetAside() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]], [1], [KEEP_COUNTS])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code)
        assertEquals("UNKNOWN", ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }.presence)
    }

    // DAR-OPS-029 S03a (QA, lens E2): a record a BUILT-IN rule set aside is in the extract and named in the rows file. The
    // .keep.json lists tenant rules only, so with no side file the record read ABSENT ("Not found"); it reads EXCLUDED.
    @Test
    void aRecordABuiltInRuleSetAsideReadsExcludedNotAbsent() {
        File doc = writeDiffDocument([missingRow("M7${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]], [1], [])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("EXCLUDED", ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }.presence)
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code, "the order is on NetSuite, set aside: not 'never reached'")
    }

    // QA, lens E2: with the rows file lost the pass cannot tell kept from set aside, so no record is claimed KEPT.
    @Test
    void aLostRowsFileClaimsNoRecordKept() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M5", orderLineId: "01"], [orderId: "M6", orderLineId: "01"]], [0], [])
        KeepArtifacts.rowsFile(ns).delete()
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("UNKNOWN", ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }.presence,
                "M5 was set aside; with its row lost it must not read as kept")
    }

    // OC67 follow-up (NetSuiteOrderExtractionServiceContractTests parity): a record read from the rows file still says which
    // rule set it aside, "sequenceNum:label", exactly as the Keep step's side file tags it.
    @Test
    void aSetAsideRecordReadFromTheRowsFileSaysWhichRuleSetItAside() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M1", orderLineId: "01", quantityShipped: "0"]], [0], [KEEP_COUNTS])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        Map row = (Map) ((List) parse(doc).differences)[0]
        assertEquals([["EXCLUDED", "1:quantityShipped"]],
                ((List<Map>) ((Map) row.firstKeyRecords).file2).collect { [it.presence, ((Map) it.record)._excludedBy] })
    }

    // DAR-BE-444 (b), gorjana R1 Dec 1 full read (about 281,000 lines a side): the Keep's set-aside records filled the side
    // file past its 50,000 cap. The rows file still names every one and the extractor's own part (the records the extract
    // lacks) was whole, so an absent record is absent: before, the whole side read UNKNOWN and 170 orders read Unexplained.
    @Test
    void aSideFileFilledOnlyByTheKeepLeavesPresenceKnown() {
        assertEquals("CONC_NEVER_REACHED_NS", concludeOverTruncatedSideFile([total: 0, kept: 0, truncated: false]).code)
    }

    // ...while an extractor part that hit the cap may hold the record: unknown, as before.
    @Test
    void aSideFileWhoseExtractorPartHitTheCapStaysUnknown() {
        Map conclusion = concludeOverTruncatedSideFile([total: 60000, kept: 50000, truncated: true])
        assertEquals("UNKNOWN", ((List) conclusion.systems).find { it.side == "FILE_2" }.presence)
    }

    private Map concludeOverTruncatedSideFile(Map extractorPart) {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns-${System.nanoTime()}.json", [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]], [1], [KEEP_COUNTS])
        KeepArtifacts.writeSummary(ns, parse(KeepArtifacts.keepFile(ns)) + [extractorSideFile: extractorPart])
        sidecar(ns, [[orderId: "M7", orderLineId: "01"]], true)
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        return onlyConclusion(doc)
    }

    @Test
    void zeroSetAsideIsKnown() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"]], [], [[sequenceNum: 1, excludedCount: 0, fieldAbsentCount: 0]])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("CONC_NEVER_REACHED_NS", onlyConclusion(doc).code)
    }

    @Test
    void builtInsAloneLeaveTheSideKnown() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        // Built-ins never appear in configuredExclusions: the summary lists no tenant rule, so nothing can be unknown.
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]], [1], [])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("CONC_NEVER_REACHED_NS", onlyConclusion(doc).code)
    }

    @Test
    void theKeepSummaryOutranksStaleZeroMetadata() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]], [1], [KEEP_COUNTS])
        // An extractor that no longer filters writes zero counts; the summary still says one record was set aside.
        ns.text = JsonOutput.toJson([records: [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]],
                                     metadata: [configuredExclusions: [[sequenceNum: 1, excludedCount: 0, fieldAbsentCount: 0]]]])
        // DAR-BE-418: the summary describes the extract as landed (its identity), so it is written again over the new text
        KeepArtifacts.writeSummary(ns, parse(KeepArtifacts.keepFile(ns)))
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code)
        assertEquals("UNKNOWN", ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }.presence)
    }

    @Test
    void anEmptyKeepSummaryOutranksMetadataCounts() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"]], [], [])
        ns.text = JsonOutput.toJson([records: [[orderId: "M6", orderLineId: "01"]],
                                     metadata: [configuredExclusions: [[sequenceNum: 1, excludedCount: 4, fieldAbsentCount: 0]]]])
        KeepArtifacts.writeSummary(ns, parse(KeepArtifacts.keepFile(ns)))
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("CONC_NEVER_REACHED_NS", onlyConclusion(doc).code)
    }

    @Test
    void aSummaryThatLostItsRowsFileIsUnknown() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = keepExtract("ns.json", [[orderId: "M6", orderLineId: "01"], [orderId: "M7", orderLineId: "01"]], [1], [])
        KeepArtifacts.rowsFile(ns).delete()
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code)
    }

    @Test
    void anOldExtractWithMetadataCountsReadsAsBefore() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = extract("ns.json", [[orderId: "M6", orderLineId: "01"]], [configuredExclusions: [[sequenceNum: 1, excludedCount: 0, fieldAbsentCount: 0]]])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("CONC_NEVER_REACHED_NS", onlyConclusion(doc).code)
        // And with no .keep.json at all, an unfiltered extract keeps every record, exactly as today.
        File plain = extract("plain.json", [[orderId: "M5", orderLineId: "01"]])
        File doc2 = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        RunConclusionSupport.concludeRun(args(doc2, NEVER_REACHED_RULES, plain))
        assertEquals("KEPT", ((List) onlyConclusion(doc2).systems).find { it.side == "FILE_2" }.presence)
    }

    // Final review I2: extractors write no sidecar when nothing was excluded, so a filtered side whose
    // own metadata PROVES it dropped nothing must still be able to read as absent.
    @Test
    void aFilteredSideThatProvablyExcludedNothingCanStillBeAbsent() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = extract("ns.json", [[orderId: "M6", orderLineId: "01"]],
                [configuredExclusions: [[sequenceNum: 1, excludedCount: 0, fieldAbsentCount: 0]]])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("CONC_NEVER_REACHED_NS", onlyConclusion(doc).code)
    }

    @Test
    void aSideThatExcludedRowsButLostItsSidecarStaysUnknown() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        File ns = extract("ns.json", [], [filters: [configuredExclusions: [[sequenceNum: 1, excludedCount: 0, fieldAbsentCount: 2]]]])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code)
    }

    // Final review I1: a side whose key the pass cannot rebuild is unknown, never "Not found".
    @Test
    void aSideWhoseKeyCannotBeRebuiltIsUnknownNotAbsent() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2)])
        Map a = args(doc, NEVER_REACHED_RULES)
        ((Map) a.file2).keyReliable = false
        RunConclusionSupport.concludeRun(a)
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code)
        assertEquals("UNKNOWN", ((List) onlyConclusion(doc).systems).find { it.side == "FILE_2" }.presence)
    }

    // Final review I3: the compare collapses duplicate keys to ONE arbitrary record, so a field
    // condition on the present side must hold for EVERY record the side has under that key.
    private static final List GIFT_CARD_RULES = [
            [conclusionEnumId: "CONC_GIFT_CARD", label: "Gift card", appliesToBucket: "MISSING_FROM_FILE_2",
             conditions: [cond(subject: "FILE_1", fieldExpression: "facilityId", operator: "IN", conditionValues: ["_NA_"], checkLabel: "Not fulfilled from a facility")]],
    ]

    @Test
    void aMixedOrderIsNotConcludedFromOneArbitraryUnit() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2, [omsOrderId: "M1", orderItemSeqId: "01", facilityId: "_NA_"])])
        File oms = extract("oms-mixed.json", [[omsOrderId: "M1", orderItemSeqId: "01", facilityId: "_NA_"],
                                              [omsOrderId: "M1", orderItemSeqId: "01", facilityId: "217"]])
        RunConclusionSupport.concludeRun(args(doc, GIFT_CARD_RULES, null, oms))
        assertEquals("UNEXPLAINED", onlyConclusion(doc).code)
    }

    @Test
    void anOrderWhoseEveryUnitAgreesIsConcluded() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2, [omsOrderId: "M1", orderItemSeqId: "01", facilityId: "_NA_"])])
        File oms = extract("oms-giftcard.json", [[omsOrderId: "M1", orderItemSeqId: "01", facilityId: "_NA_"],
                                                 [omsOrderId: "M1", orderItemSeqId: "01", facilityId: "_NA_"]])
        RunConclusionSupport.concludeRun(args(doc, GIFT_CARD_RULES, null, oms))
        assertEquals("CONC_GIFT_CARD", onlyConclusion(doc).code)
        assertEquals(["_NA_"], onlyConclusion(doc).checks*.value)
    }

    // DAR-BE-095: an extract is streamed, never parsed whole, so a large one is indexed rather than read as unknown, and
    // only the records a finding needs stay in memory (a month of invoices once ran a 512 MB JVM out of heap here).
    @Test
    void aLargeExtractIsStreamedAndIndexed() {
        File doc = writeDiffDocument([missingRow("M5${SEP}01", FILE1, FILE2), missingRow("M6${SEP}02", FILE1, FILE2)])
        List<Map> lines = (1..100000).collect { int i -> [orderId: "N${i}".toString(), orderLineId: "01"] } + [[orderId: "M6", orderLineId: "01"]]
        File ns = extract("ns-big.json", lines)
        Map result = RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES, ns))
        assertFalse(((List) result.unknownSides).contains("FILE_2"), "a large extract is read, not given up on")
        List rows = (List) parse(doc).differences
        assertEquals("CONC_NEVER_REACHED_NS", ((Map) ((Map) rows[0]).conclusion).code, "M5: NetSuite has no line for the order")
        assertEquals("UNEXPLAINED", ((Map) ((Map) rows[1]).conclusion).code, "M6: NetSuite has the order, on another line")
    }

    @Test
    void anUncompilableTreeFailsTheStepNotTheRun() {
        // DAR-BE-063. A tree whose parents form a cycle must refuse to conclude — concludeRun throws, and
        // RunConclusionStep (which catches every Throwable) ends the step FAILED. The contract here is only
        // that it THROWS before touching the document, rather than writing conclusions from a broken tree.
        List cyclic = [
                [sequenceNum: 10, parentSequenceNum: 20, conclusionEnumId: "A", label: "A", appliesToBucket: null, conditions: []],
                [sequenceNum: 20, parentSequenceNum: 10, conclusionEnumId: "B", label: "B", appliesToBucket: null, conditions: []],
        ]
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2)])
        String before = doc.text
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException) {
            RunConclusionSupport.concludeRun(args(doc, cyclic))
        }
        assertEquals(before, doc.text, "the document is untouched when the tree does not compile")
    }

    @Test
    void everyConcludedRowCarriesItsPath() {
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2)])
        RunConclusionSupport.concludeRun(args(doc, NEVER_REACHED_RULES))
        Map row = (Map) ((List) parse(doc).differences)[0]
        assertEquals(["CONC_NEVER_REACHED_NS"], ((List) ((Map) row.conclusion).path)*.code)
    }

    @Test
    void aDuplicateRowConcludesInItsOwnBucketWithItsOwnSidePresent() {
        List rules = [[sequenceNum: 10, conclusionEnumId: "DUP", label: "Duplicate", appliesToBucket: "DUPLICATE_IN_FILE_2",
                       conditions: [cond(subject: "FILE_2", presence: "KEPT", checkLabel: "NetSuite holds it")]]]
        Map row = [diffType: "DUPLICATE_IN_FILE_2", compareScopeId: "SCOPE_1", objectType: "ORDER",
                   primaryId: "M1${SEP}01", presentIn: FILE2, missingIn: "",
                   data: JsonOutput.toJson([orderId: "M1", orderLineId: "01"]), message: "Duplicated in ${FILE2}".toString()]
        File doc = writeDiffDocument([row])
        RunConclusionSupport.concludeRun(args(doc, rules))
        Map concluded = (Map) ((Map) ((List) parse(doc).differences)[0]).conclusion
        assertEquals("DUP", concluded.code)
    }

    // DAR-BE-157 (Aditi 2026-10-29: expected rows should not show in the product run): a rule whose outcome is HIDE drops
    // the rows it concludes from the result, takes them off the summary's totals, and says what it hid.
    @Test
    void aHideRuleDropsItsRowsAndSaysWhatItHid() {
        List rules = [BACKORDER_RULES[0], NEVER_REACHED_RULES[0] + [outcome: "HIDE"]]
        File nsExtract = extract("ns-hide.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0])
        Map out = RunConclusionSupport.concludeRun(args(doc, rules, nsExtract))
        Map d = (Map) new JsonSlurper().parse(doc)
        assertEquals(["O1${SEP}1".toString()], d.differences*.primaryId)
        assertEquals([totalDifferences: 1, onlyInFile1Count: 1, onlyInFile2Count: 0], d.summary.subMap(["totalDifferences", "onlyInFile1Count", "onlyInFile2Count"]))
        assertEquals([[code: "CONC_NEVER_REACHED_NS", label: "Never reached NetSuite", count: 1]], d.summary.conclusions.hidden)
        assertFalse(d.summary.conclusions.counts*.code.contains("CONC_NEVER_REACHED_NS"), "a hidden cause is not among the shown ones")
        assertEquals([MISSING_FROM_FILE_2: 1], out.hiddenByBucket)
        // DAR-BE-404: the rows the pass kept, per counts bucket, so the run checks its record against them (shown + hidden = before)
        assertEquals([MISSING_IN_FILE_1: 0L, MISSING_IN_FILE_2: 1L, RULE: 0L, DUPLICATE: 0L], out.shownByBucket)
    }

    // ---- Aditi D7 (2026-11-28): a key repeated on one side is shown with the other side's partner row, typed
    // DUPLICATE_IN_FILE_y_PAIRED (a FILE_y record). Hiding the repeats of key K hides K's partner too.

    private static Map repeatRow(String type, String id, String presentIn, Map data) {
        return [diffType: type, compareScopeId: "SCOPE_1", objectType: "RETURN", primaryId: id, presentIn: presentIn, missingIn: "",
                data: JsonOutput.toJson(data), message: "Repeated key"]
    }

    private static final List SPLIT_RMA_HIDE = [[conclusionEnumId: "CONC_SPLIT_RMA", label: "One RMA per resolution", outcome: "HIDE",
            appliesToBucket: "DUPLICATE_IN_FILE_2",
            conditions: [cond(subject: "FILE_2", fieldExpression: "reason", operator: "IN", conditionValues: ["split"], checkLabel: "Split")]]]

    /** The compare's repeated-key warning as RuleSetCompareScopeAdapter words it, and one unrelated warning. */
    private static final String REPEATS_WARNING = "Compare scope 'Returns' FILE_2 (NetSuite) has 1 key(s) on more than one record; " +
            darpan.reconciliation.core.RuleSetCompareScopeAdapter.DUPLICATE_KEY_WARNING_TAIL
    private static final String OTHER_WARNING = "The NetSuite read stopped at its row cap."

    private static List<Map> repeatedOnFile2(String key, String reason) {
        return [repeatRow("DUPLICATE_IN_FILE_1_PAIRED", key, FILE1, [omsOrderId: key]),
                repeatRow("DUPLICATE_IN_FILE_2", key, FILE2, [orderId: key, reason: reason, rma: "${key}-A".toString()]),
                repeatRow("DUPLICATE_IN_FILE_2", key, FILE2, [orderId: key, reason: reason, rma: "${key}-B".toString()])]
    }

    @Test
    void hidingAKeysRepeatsHidesItsPartnerRowAndTheWarning() {
        // The partner row comes first: the repeats that decide it are read later in the document.
        File doc = writeDiffDocument(repeatedOnFile2("K", "split"), [totalDifferences: 3], [REPEATS_WARNING, OTHER_WARNING])
        Map out = RunConclusionSupport.concludeRun(args(doc, SPLIT_RMA_HIDE))
        Map d = parse(doc)
        assertEquals([], d.differences)
        // OC71: the document's own warnings agree with the run counts: the repeated-key one goes, the other stays.
        assertEquals([OTHER_WARNING], d.processingWarnings)
        assertEquals([DUPLICATE_IN_FILE_1_PAIRED: 1, DUPLICATE_IN_FILE_2: 2], out.hiddenByBucket)
        assertEquals(0, d.summary.totalDifferences)
        // The stored run counts (the compare's result, as the run paths hand them to applyHidden) carry the duplicate count
        // and the warning; both go once every repeat and its partner are hidden.
        Map runCounts = [differenceCount: 3, duplicateDifferenceCount: 3, processingWarnings: [REPEATS_WARNING, OTHER_WARNING]]
        RunConclusionSupport.applyHidden(runCounts, (Map) out.hiddenByBucket)
        assertEquals([differenceCount: 0, duplicateDifferenceCount: 0, processingWarnings: [OTHER_WARNING]], runCounts)
        assertEquals([[code: "CONC_SPLIT_RMA", label: "One RMA per resolution", count: 3]], d.summary.conclusions.hidden)
    }

    /**
     * DAR-OPS-029 S99-015 (S01b F-H1): each side's repeated-key warning goes with that side's repeats. With repeats on both
     * sides and a rule that explains only FILE_2's, FILE_2's warning goes and FILE_1's stays (both stayed before).
     */
    @Test
    void eachSidesRepeatedKeyWarningGoesWithThatSidesRepeats() {
        String file1Repeats = "Compare scope 'Returns' FILE_1 (HotWax) has 1 key(s) on more than one record; " +
                darpan.reconciliation.core.RuleSetCompareScopeAdapter.DUPLICATE_KEY_WARNING_TAIL
        List<Map> rows = repeatedOnFile2("K", "split") +
                [repeatRow("DUPLICATE_IN_FILE_2_PAIRED", "J", FILE2, [orderId: "J"]),
                 repeatRow("DUPLICATE_IN_FILE_1", "J", FILE1, [omsOrderId: "J", seq: "1"]),
                 repeatRow("DUPLICATE_IN_FILE_1", "J", FILE1, [omsOrderId: "J", seq: "2"])]
        File doc = writeDiffDocument(rows, [totalDifferences: 6], [file1Repeats, REPEATS_WARNING, OTHER_WARNING])
        Map out = RunConclusionSupport.concludeRun(args(doc, SPLIT_RMA_HIDE))
        assertEquals(["FILE_2"], out.repeatSidesCleared)
        assertEquals([file1Repeats, OTHER_WARNING], parse(doc).processingWarnings, "the document keeps FILE_1's warning only")

        Map runCounts = [differenceCount: 6, duplicateDifferenceCount: 6, processingWarnings: [file1Repeats, REPEATS_WARNING, OTHER_WARNING]]
        RunConclusionSupport.applyHidden(runCounts, (Map) out.hiddenByBucket, "differenceCount", (Collection) out.repeatSidesCleared)
        assertEquals([file1Repeats, OTHER_WARNING], runCounts.processingWarnings, "the run counts agree with the document")
    }

    @Test
    void aKeyWhoseRepeatsAreNotHiddenKeepsItsPartnerRow() {
        File doc = writeDiffDocument(repeatedOnFile2("K", "split") + repeatedOnFile2("J", "other"), [totalDifferences: 6], [REPEATS_WARNING])
        Map out = RunConclusionSupport.concludeRun(args(doc, SPLIT_RMA_HIDE))
        Map d = parse(doc)
        assertEquals([["J", "DUPLICATE_IN_FILE_1_PAIRED"], ["J", "DUPLICATE_IN_FILE_2"], ["J", "DUPLICATE_IN_FILE_2"]],
                ((List<Map>) d.differences).collect { [it.primaryId, it.diffType] })
        assertEquals([DUPLICATE_IN_FILE_1_PAIRED: 1, DUPLICATE_IN_FILE_2: 2], out.hiddenByBucket)
        assertEquals(3, d.summary.totalDifferences)
        assertEquals([REPEATS_WARNING], d.processingWarnings, "J's repeats are still shown: the warning stays")
    }

    // Aditi D7' (2026-11-28, "EVERY repeat hidden"): while any repeat of a key is still shown, its partner row stays with it.
    @Test
    void aPartnerRowStaysWhileAnyRepeatOfItsKeyIsShown() {
        File doc = writeDiffDocument([repeatRow("DUPLICATE_IN_FILE_1_PAIRED", "K", FILE1, [omsOrderId: "K"]),
                                      repeatRow("DUPLICATE_IN_FILE_2", "K", FILE2, [orderId: "K", reason: "split", rma: "K-A"]),
                                      repeatRow("DUPLICATE_IN_FILE_2", "K", FILE2, [orderId: "K", reason: "other", rma: "K-B"])],
                [totalDifferences: 3], [REPEATS_WARNING])
        Map out = RunConclusionSupport.concludeRun(args(doc, SPLIT_RMA_HIDE))
        Map d = parse(doc)
        assertEquals([REPEATS_WARNING], d.processingWarnings, "one repeat is still shown")
        assertEquals([["DUPLICATE_IN_FILE_1_PAIRED", null], ["DUPLICATE_IN_FILE_2", "K-B"]],
                ((List<Map>) d.differences).collect { [it.diffType, new JsonSlurper().parseText((String) it.data).rma] })
        assertEquals([DUPLICATE_IN_FILE_2: 1], out.hiddenByBucket, "only the repeat the rule explains is hidden")
        assertEquals(2, d.summary.totalDifferences)
    }

    /**
     * DAR-OPS-034 (A8, fix round 1 item 3): the rows a fold's prediction counts are the rows the run shows. concludeEach with
     * markHidden names the rows the pass would hide (a HIDE code, and a partner row that goes with its hidden repeats, D7), and
     * the backtest's tally (AuditChangeBacktest.tallyTreeRow) leaves them out, so on the same document it counts what
     * concludeRun's counts show.
     */
    @Test
    void treeRowsLeaveOutWhatTheRunHides() {
        List rules = SPLIT_RMA_HIDE + [[conclusionEnumId: "CONC_PARTNER", label: "Partner", appliesToBucket: "DUPLICATE_IN_FILE_1_PAIRED",
                conditions: [cond(subject: "FILE_1", presence: "KEPT", fieldExpression: "omsOrderId", operator: "IN", conditionValues: ["K", "J"],
                                  checkLabel: "Partner")]]]
        File doc = writeDiffDocument(repeatedOnFile2("K", "split") + repeatedOnFile2("J", "other"), [totalDifferences: 6], [REPEATS_WARNING])
        Map<String, Integer> predicted = new TreeMap<String, Integer>()
        Map<String, Integer> unmarked = new TreeMap<String, Integer>()
        RunConclusionSupport.concludeEach(args(doc, rules) + [markHidden: true]) { Map row, Map c -> darpan.agent.pipeline.AuditChangeBacktest.tallyTreeRow(predicted, c) }
        RunConclusionSupport.concludeEach(args(doc, rules)) { Map row, Map c -> darpan.agent.pipeline.AuditChangeBacktest.tallyTreeRow(unmarked, c) }
        Map out = RunConclusionSupport.concludeRun(args(doc, rules))
        assertEquals([CONC_PARTNER: 1, UNEXPLAINED: 2], predicted, "K's partner goes with K's hidden repeats; J's stays")
        assertEquals(new TreeMap(((Map<String, Integer>) out.counts).findAll { it.value > 0 }), predicted)
        assertEquals([CONC_PARTNER: 2, CONC_SPLIT_RMA: 2, UNEXPLAINED: 2], unmarked, "unmarked, the pass counts the rows the run hides")
    }

    // A DUPLICATE_IN_FILE_2_PAIRED row is FILE_2's record: a rule reading FILE_2's field on it holds (read as FILE_1's, FILE_2
    // would be looked up instead and the rule could not hold).
    @Test
    void aFile2PartnerRowReadsAsFile2sRecord() {
        File doc = writeDiffDocument([repeatRow("DUPLICATE_IN_FILE_2_PAIRED", "P", FILE2, [orderId: "P", reason: "split"])])
        List rules = [[conclusionEnumId: "CONC_PARTNER", label: "Partner", appliesToBucket: "DUPLICATE_IN_FILE_2_PAIRED",
                       conditions: [cond(subject: "FILE_2", presence: "KEPT", fieldExpression: "reason", operator: "IN",
                                         conditionValues: ["split"], checkLabel: "Split")]]]
        RunConclusionSupport.concludeRun(args(doc, rules))
        assertEquals("CONC_PARTNER", onlyConclusion(doc).code)
    }

    // DAR-BE-196: an EXPECTED rule keeps its rows (unlike HIDE) and marks each conclusion expected, which no audit statement
    // counts; any other cause, and Unexplained, is not expected.
    @Test
    void anExpectedRuleKeepsItsRowsAndMarksThemExpected() {
        List rules = [BACKORDER_RULES[0], NEVER_REACHED_RULES[0] + [outcome: "EXPECTED"]]
        File nsExtract = extract("ns-expected.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0])
        RunConclusionSupport.concludeRun(args(doc, rules, nsExtract))
        Map d = (Map) new JsonSlurper().parse(doc)
        assertEquals(["O1${SEP}1".toString(), "O2${SEP}1".toString()], d.differences*.primaryId, "an expected row stays in the result")
        assertEquals([false, true], d.differences.collect { ((Map) it.conclusion).expected })
        assertEquals("CONC_NEVER_REACHED_NS", ((Map) ((Map) d.differences[1]).conclusion).code)
    }

    // DAR-BE-427 (Aditi 2026-12-09): an EXPECTED cause that carries keeps its rows as expected (shown, no finding) and names
    // each row's first key, held for the automation's next run; the "in flight" graces carry as the fulfillment buffer does.
    @Test
    void anInFlightGraceThatCarriesHoldsItsRowsKeysAndShowsThemExpected() {
        List rules = [[conclusionEnumId: "CONC_PLACED_LAST_DAY", label: "Placed in the last 24 hours", appliesToBucket: "MISSING_FROM_FILE_2",
                       outcome: "EXPECTED", carryNextRun: "Y",
                       conditions: [cond(subject: "FILE_1", fieldExpression: "orderDate", operator: "WITHIN_HOURS",
                                         conditionValues: ["24"], checkLabel: "Placed in the last day")]]]
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2, [omsOrderId: "M1", orderDate: "2026-12-09T05:00:00Z"]),
                                      missingRow("M1${SEP}02", FILE1, FILE2, [omsOrderId: "M1", orderDate: "2026-12-09T05:00:00Z"]),
                                      missingRow("M2${SEP}01", FILE1, FILE2, [omsOrderId: "M2", orderDate: "2026-12-01T05:00:00Z"])],
                [totalDifferences: 3, onlyInFile1Count: 3, onlyInFile2Count: 0])
        Map out = RunConclusionSupport.concludeRun(args(doc, rules) +
                [asOf: java.sql.Timestamp.from(java.time.Instant.parse("2026-12-09T07:00:00Z"))])
        Map d = (Map) new JsonSlurper().parse(doc)
        assertEquals(3, d.differences.size(), "a held row stays in the result")
        assertEquals([true, true, false], d.differences.collect { ((Map) it.conclusion).expected })
        assertEquals([[key: "M1", code: "CONC_PLACED_LAST_DAY"]], out.held, "an order's lines hold its first key once")
    }

    @Test
    void theFulfillmentBufferCarriesFromShopifysFulfillmentTime() {
        List rules = [[conclusionEnumId: "CONC_FULFILLED_LAST_HOUR", label: "Fulfilled in Shopify in the hour before the read",
                       appliesToBucket: "RULE", outcome: "EXPECTED", carryNextRun: "Y",
                       conditions: [cond(subject: "FILE_2", fieldExpression: "lastFulfillmentAt", operator: "WITHIN_HOURS",
                                         conditionValues: ["1"], checkLabel: "Fulfilled in the last hour")]]]
        File doc = writeDiffDocument([missingRow("1001", FILE2, FILE1, [id: "1001", lastFulfillmentAt: "2026-11-29T06:57:00Z"])],
                [totalDifferences: 1, onlyInFile1Count: 0, onlyInFile2Count: 1])
        Map out = RunConclusionSupport.concludeRun(args(doc, [rules[0] + [appliesToBucket: "MISSING_FROM_FILE_1"]]) +
                [asOf: java.sql.Timestamp.from(java.time.Instant.parse("2026-11-29T07:00:00Z"))])
        assertEquals([[key: "1001", code: "CONC_FULFILLED_LAST_HOUR"]], out.held)
    }

    @Test
    void anExpectedCauseThatDoesNotCarryHoldsNothing() {
        List rules = [NEVER_REACHED_RULES[0] + [outcome: "EXPECTED"]]
        File doc = writeDiffDocument([missingRow("O2${SEP}1", FILE1, FILE2)], [totalDifferences: 1, onlyInFile1Count: 1, onlyInFile2Count: 0])
        Map out = RunConclusionSupport.concludeRun(args(doc, rules, extract("ns-nocarry.json", [])))
        assertEquals([], out.held)
    }

    // DAR-BE-427 (Aditi 2026-12-09 12:17): "Expected is not shown as a finding, it should not be affecting the numbers." An
    // expected row stays in the result, marked expected and not counted; every count, the run card and its verdict leave it
    // out, as they leave out a hidden row.
    @Test
    void aRunWhoseRowsAreAllExpectedCountsNothingAndReadsClean() {
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0, ruleDifferenceCount: 0])
        Map out = RunConclusionSupport.concludeRun(args(doc, [NEVER_REACHED_RULES[0] + [outcome: "EXPECTED"]], extract("ns-all-expected.json", [])))
        Map d = parse(doc)
        assertEquals(2, ((List) d.differences).size(), "expected rows stay in the result")
        assertEquals([[true, false], [true, false]], d.differences.collect { [((Map) it.conclusion).expected, ((Map) it.conclusion).counted] })
        assertEquals(0, d.summary.totalDifferences)
        assertEquals(0, d.summary.onlyInFile1Count)

        Map result = [differenceCount: 2, onlyInFile1Count: 2, onlyInFile2Count: 0, ruleDifferenceCount: 0]
        RunConclusionSupport.applyConcluded(result, out)
        assertEquals([differenceCount: 0, onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 0], result)
        darpan.reconciliation.core.RunCounts record = darpan.reconciliation.core.RunCounts.ofCompareResult(result + [hiddenByBucket: out.hiddenByBucket])
        assertEquals(0L, record.total)
        assertEquals(0L, record.hidden, "an expected row is not a hidden one")
        assertNull(record.checkAgainst((Map) out.shownByBucket, "R1", "CONCLUDE"), "the rows that count agree with the record")
        Map card = darpan.reconciliation.notification.RunNotificationVoice.classify(record.toNotificationCounts())
        assertEquals(darpan.reconciliation.notification.RunNotificationVoice.BUCKET_CLEAN, card.bucket, "clean stays clean")
    }

    // Aditi 2026-12-09 12:59: "unexplained rows keep counting". A row expected only because its run marks its Unexplained
    // expected (DAR-BE-198 b) still counts, and still reads expected to the audit; a row a rule concludes EXPECTED does not.
    @Test
    void anUnexplainedRowTheRunMarksExpectedStillCountsWhereARuleExpectedRowDoesNot() {
        List rules = [BACKORDER_RULES[0] + [outcome: "EXPECTED"]]
        File nsExtract = extract("ns-run-expected.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0, ruleDifferenceCount: 0])
        Map out = RunConclusionSupport.concludeRun(args(doc, rules, nsExtract) + [unexplainedExpected: true])
        List<Map> conclusions = parse(doc).differences.collect { (Map) it.conclusion }
        assertEquals([true, true], conclusions*.expected, "both read expected to the audit, as before")
        assertEquals([false, null], conclusions*.counted, "only the rule-expected row stops counting")
        assertEquals(1, parse(doc).summary.totalDifferences)
        Map result = [differenceCount: 2, onlyInFile1Count: 2, onlyInFile2Count: 0, ruleDifferenceCount: 0]
        RunConclusionSupport.applyConcluded(result, out)
        assertEquals(1, result.differenceCount)
        assertNull(darpan.reconciliation.core.RunCounts.ofCompareResult(result).checkAgainst((Map) out.shownByBucket, "R3", "CONCLUDE"))
    }

    @Test
    void aMixedRunCountsOnlyTheRowsThatAreNotExpected() {
        List rules = [BACKORDER_RULES[0] + [outcome: "EXPECTED"], NEVER_REACHED_RULES[0]]
        File nsExtract = extract("ns-mixed.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0, ruleDifferenceCount: 0])
        Map out = RunConclusionSupport.concludeRun(args(doc, rules, nsExtract))
        Map d = parse(doc)
        assertEquals(["O1${SEP}1".toString(), "O2${SEP}1".toString()], d.differences*.primaryId)
        assertEquals(1, d.summary.totalDifferences)
        assertEquals([MISSING_FROM_FILE_2: 1], out.expectedByBucket)
        Map result = [differenceCount: 2, onlyInFile1Count: 2, onlyInFile2Count: 0, ruleDifferenceCount: 0]
        RunConclusionSupport.applyConcluded(result, out)
        assertEquals(1, result.differenceCount)
        assertEquals(1, result.onlyInFile1Count)
        darpan.reconciliation.core.RunCounts record = darpan.reconciliation.core.RunCounts.ofCompareResult(result)
        assertNull(record.checkAgainst((Map) out.shownByBucket, "R2", "CONCLUDE"))
        Map card = darpan.reconciliation.notification.RunNotificationVoice.classify(record.toNotificationCounts())
        assertEquals([1, 1], [card.totalCount, card.missingFromFile2Count])
    }

    // DAR-BE-432 for expected rows: the card's per-rule line counts only the rows that count ("Fulfillment Sync Mismatch: 4"
    // over "4 to dig into", never 10), and its words say what the counts say.
    @Test
    void theCardsPerRuleLineLeavesExpectedRowsOut() {
        Closure<Map> ruleRow = { String id, String when ->
            [diffType: "RULE_1", compareScopeId: "SCOPE_1", objectType: "ORDER", primaryId: id, presentIn: "", missingIn: "",
             ruleId: "100003", field: "isCompleted", data: JsonOutput.toJson([omsOrderId: id, lastFulfillmentAt: when]),
             message: "isCompleted = isFulfilled"]
        }
        List<Map> rows = (1..6).collect { ruleRow("E${it}", "2026-11-30T06:30:00Z") } + (1..4).collect { ruleRow("R${it}", "2026-11-29T01:00:00Z") }
        File doc = writeDiffDocument(rows, [totalDifferences: 10, onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 10])
        List rules = [[conclusionEnumId: "CONC_FULFILLED_LAST_HOUR", label: "Fulfilled in the last hour", appliesToBucket: "RULE", outcome: "EXPECTED",
                       conditions: [cond(subject: "FILE_1", fieldExpression: "lastFulfillmentAt", operator: "WITHIN_HOURS",
                                         conditionValues: ["1"], checkLabel: "Fulfilled in the last hour")]]]
        Map out = RunConclusionSupport.concludeRun(args(doc, rules) + [asOf: java.sql.Timestamp.from(java.time.Instant.parse("2026-11-30T07:00:00Z"))])
        assertEquals([RULE: 6], out.expectedByBucket, "the case is not hollow: six rows are expected")
        assertEquals(["R:100003": 6], out.expectedByRule)
        Map counts = [differenceCount: 10, onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 10,
                      ruleDifferenceFields: [[ruleId: "100003", field: "isCompleted", ruleName: "Fulfillment Sync", count: 10, sameValues: false]]]
        RunConclusionSupport.applyConcluded(counts, out)
        assertEquals(4, counts.differenceCount)
        assertEquals([["100003", 4]], ((List<Map>) counts.ruleDifferenceFields).collect { [it.ruleId, it.count] })
        Map classified = darpan.reconciliation.notification.RunNotificationVoice.classify(counts)
        List<String> card = darpan.reconciliation.notification.RunNotificationVoice.renderLines([bucket: classified.bucket,
                runName: "Daily Order Reconciliation", file1SystemLabel: "Shopify", file2SystemLabel: "HotWax",
                mismatchCount: classified.mismatchCount, totalCount: classified.totalCount, missingFromFile1Count: 0,
                missingFromFile2Count: 0, duplicateCount: 0, mismatchFields: counts.ruleDifferenceFields])
        assertTrue(card.contains("Fulfillment Sync Mismatch: 4"), card.toString())
        assertFalse(card.any { it.contains("Mismatch: 10") || it.contains(" 10 ") }, card.toString())
    }

    // Audit findings do not change: an expected row stays in the document exactly as before, still marked expected (no
    // statement counts it, DAR-BE-196), and a counted row is untouched; only the counts leave the expected row out.
    @Test
    void theRowsTheAuditReadsAreUnchanged() {
        List rules = [BACKORDER_RULES[0] + [outcome: "EXPECTED"], NEVER_REACHED_RULES[0]]
        File nsExtract = extract("ns-audit.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0])
        RunConclusionSupport.concludeRun(args(doc, rules, nsExtract))
        List<Map> rows = (List<Map>) parse(doc).differences
        assertEquals([["CONC_NS_BACKORDERED", true], ["CONC_NEVER_REACHED_NS", false]],
                rows.collect { [((Map) it.conclusion).code, ((Map) it.conclusion).expected] })
        assertEquals([false, null], rows.collect { ((Map) it.conclusion).counted }, "only the expected row says it is not counted")
        rows.each { Map r -> assertEquals(["diffType", "missingIn", "presentIn", "primaryId"].collect { r[it] },
                ["missing_in_${FILE2}".toString(), FILE2, FILE1, r.primaryId]) }
    }

    // D7 for expected repeats: a key whose every repeat is expected stops counting its partner row too, and its repeated-key
    // warning goes, so the card does not read "issues". The rows all stay, the partner with its own cause (the audit's).
    @Test
    void aKeyWhoseRepeatsAreAllExpectedCountsNoneOfItsRowsAndDropsTheWarning() {
        List rules = [SPLIT_RMA_HIDE[0] + [outcome: "EXPECTED"]]
        File doc = writeDiffDocument(repeatedOnFile2("K", "split"), [totalDifferences: 3, duplicateDifferenceCount: 3], [REPEATS_WARNING, OTHER_WARNING])
        Map out = RunConclusionSupport.concludeRun(args(doc, rules))
        Map d = parse(doc)
        assertEquals(3, ((List) d.differences).size(), "every row stays")
        assertEquals([false, false, false], d.differences.collect { ((Map) it.conclusion).counted })
        assertEquals([false, true, true], d.differences.collect { ((Map) it.conclusion).expected }, "the partner keeps its own cause")
        assertEquals([OTHER_WARNING], d.processingWarnings)
        assertEquals(0, d.summary.totalDifferences)
        Map runCounts = [differenceCount: 3, duplicateDifferenceCount: 3, processingWarnings: [REPEATS_WARNING, OTHER_WARNING]]
        RunConclusionSupport.applyConcluded(runCounts, out)
        assertEquals([differenceCount: 0, duplicateDifferenceCount: 0, processingWarnings: [OTHER_WARNING]], runCounts)
    }

    // DAR-BE-444 (d): an EXPECTED "not mine" rule's rows say which check reports them, so the audit can keep a row that check
    // never reports (gorjana R1 -> R7, exchange orders); a row of an expected rule without an owner, and a counted row, say none.
    @Test
    void aNotMineRulesRowsNameTheCheckThatReportsThem() {
        List rules = [BACKORDER_RULES[0] + [outcome: "EXPECTED"],
                      NEVER_REACHED_RULES[0] + [outcome: "EXPECTED", ownerCheckCode: "approved-orders-not-in-netsuite"]]
        File nsExtract = extract("ns-owner.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        File doc = writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0])
        RunConclusionSupport.concludeRun(args(doc, rules, nsExtract))
        Map d = (Map) new JsonSlurper().parse(doc)
        assertEquals([null, "approved-orders-not-in-netsuite"], d.differences.collect { ((Map) it.conclusion).owner })
    }

    // DAR-BE-198 (b): a run whose Unexplained is expected (gorjana R6: an HG credit memo that is not the tax-counted-twice
    // case is not a finding) marks those rows expected, with the marker the audit reads; a named cause is unchanged, and a
    // run that does not say so keeps Unexplained counted (DAR-BE-196).
    @Test
    void aRunCanMarkItsUnexplainedRowsExpected() {
        List rules = [BACKORDER_RULES[0]]
        File nsExtract = extract("ns-unexplained.json", [])
        sidecar(nsExtract, [[orderId: "O1", orderLineId: "1", quantityBackordered: "2"]])
        Closure<File> doc = { -> writeDiffDocument([missingRow("O1${SEP}1", FILE1, FILE2), missingRow("O2${SEP}1", FILE1, FILE2)],
                [totalDifferences: 2, onlyInFile1Count: 2, onlyInFile2Count: 0]) }
        File marked = doc()
        RunConclusionSupport.concludeRun(args(marked, rules, nsExtract) + [unexplainedExpected: true])
        List<Map> conclusions = ((Map) new JsonSlurper().parse(marked)).differences.collect { (Map) it.conclusion }
        assertEquals(["CONC_NS_BACKORDERED", "UNEXPLAINED"], conclusions*.code)
        assertEquals([false, true], conclusions*.expected)
        assertEquals([null, true], conclusions*.unexplainedExpected)
        File plain = doc()
        RunConclusionSupport.concludeRun(args(plain, rules, nsExtract))
        List<Map> counted = ((Map) new JsonSlurper().parse(plain)).differences.collect { (Map) it.conclusion }
        assertEquals([false, false], counted*.expected, "a run that does not say so still counts Unexplained")
    }

    // DAR-BE-157: a HotWax product sharing a NetSuite id is keyed DUPLICATE:22139:M100880, which NetSuite never has; its
    // evidence names the field holding NetSuite's key, so the NetSuite panel shows item 22139 instead of "Not found".
    @Test
    void theEvidenceFindsTheOtherSidesRecordByTheIdItNames() {
        Map nsEvidence = [system: "NetSuite", facts: ["sku"]]
        Map hwEvidence = [system: "HotWax", facts: ["internalName", "productId"], otherSideKeyField: "netsuiteProductId"]
        Closure<Map> row = { String key, String nsId ->
            [diffType: "missing_in_netsuite", compareScopeId: "SCOPE_1", objectType: "PRODUCT", primaryId: key,
             presentIn: "HotWax products", missingIn: "NetSuite",
             data: JsonOutput.toJson([nsKey: key, netsuiteProductId: nsId, productId: key.tokenize(":").last(), internalName: "GORSDED-23-2100"]),
             message: "Present in HotWax products, missing in NetSuite"]
        }
        File doc = writeDiffDocument([row("DUPLICATE:22139:M100880", "22139"), row("DUPLICATE:99999:M1", "99999")])
        List rules = [[conclusionEnumId: "CONC_PRODUCT_NS_ID_SHARED", label: "One NetSuite id on several HotWax products",
                       appliesToBucket: "MISSING_FROM_FILE_1", conditions: [cond(subject: "FILE_2", checkLabel: "A HotWax product")]]]
        RunConclusionSupport.concludeRun([diffFile: doc, file1Label: "NetSuite", file2Label: "HotWax products", singleSided: false, rules: rules,
                file1: [extractFile: extract("ns-items.json", [[id: "22139", sku: "GORSDED-23-2100"]]), keyFields: ["id"], idNormalizer: null, evidence: nsEvidence],
                file2: [extractFile: extract("hw-products.json", []), keyFields: ["nsKey"], idNormalizer: null, evidence: hwEvidence]])
        List<Map> rows = (List<Map>) parse(doc).differences
        Map<String, Map> shared = ((List<Map>) rows[0].conclusion.systems).collectEntries { [(it.side): it] }
        assertEquals([side: "FILE_1", system: "NetSuite", presence: "KEPT", state: null, facts: ["GORSDED-23-2100"]], shared.FILE_1)
        assertEquals(["GORSDED-23-2100", "M100880"], shared.FILE_2.facts)
        assertEquals("CONC_PRODUCT_NS_ID_SHARED", rows[0].conclusion.code, "the rules still read the row's own key")
        Map gone = ((List<Map>) rows[1].conclusion.systems).find { it.side == "FILE_1" }
        assertEquals("ABSENT", gone.presence, "an id NetSuite does not have stays Not found")
    }

    @Test
    void hiddenRowsComeOffTheRunsStoredCounts() {
        Map counts = [differenceCount: 10, onlyInFile1Count: 6, onlyInFile2Count: 4, missingInFile2Count: 6, missingInFile1Count: 4,
                      missingObjectDifferenceCount: 10]
        RunConclusionSupport.applyHidden(counts, [MISSING_FROM_FILE_2: 5, MISSING_FROM_FILE_1: 1])
        assertEquals([differenceCount: 4, onlyInFile1Count: 1, onlyInFile2Count: 3, missingInFile2Count: 1, missingInFile1Count: 3,
                      missingObjectDifferenceCount: 4], counts, "the run result page reads missingObjectDifferenceCount")
        Map untouched = [differenceCount: 3]
        RunConclusionSupport.applyHidden(untouched, null)
        assertEquals([differenceCount: 3], untouched)
    }

    // DAR-OPS-029 S03a (lens E1, conservation): a hidden field-difference row comes off the rule count as well as the total,
    // so the total stays the sum of its buckets. Before, it came off the total only.
    @Test
    void aHiddenRuleRowComesOffTheRuleCount() {
        Map counts = [differenceCount: 5, onlyInFile1Count: 1, onlyInFile2Count: 1, ruleDifferenceCount: 3, missingObjectDifferenceCount: 2]
        RunConclusionSupport.applyHidden(counts, [RULE: 2])
        assertEquals([differenceCount: 3, onlyInFile1Count: 1, onlyInFile2Count: 1, ruleDifferenceCount: 1, missingObjectDifferenceCount: 2], counts)
    }

    /**
     * DAR-BE-432 (DOLLS_KILL Daily Order Reconciliation, 2026-11-30, run result 103533): the card said "4 to dig into" and
     * "Fulfillment Sync Mismatch: 10". Ten rows failed the rule; a HIDE cause (Shopify fulfilled under 1 h ago) took six;
     * the per-rule tally was counted at compare and never lost them. Hidden rows come off their own rule's line too.
     */
    @Test
    void hiddenRuleRowsComeOffTheirRulesMismatchLine() {
        Map counts = [differenceCount: 12, ruleDifferenceCount: 12, ruleDifferenceFields: [
                [field: "isFulfilled", label: "Fulfillment Sync", ruleId: "100003", ruleName: "Fulfillment Sync", count: 10,
                 file1Value: null, file2Value: null, sameValues: false],
                [field: "total", label: "Total", ruleId: "100004", ruleName: "Order Total", count: 2, file1Value: null, file2Value: null,
                 sameValues: false]]]
        RunConclusionSupport.applyHidden(counts, [RULE: 8], "differenceCount", null, ["R:100003": 6, "R:100004": 2])
        assertEquals(4, counts.ruleDifferenceCount)
        assertEquals([["100003", 4]], ((List<Map>) counts.ruleDifferenceFields).collect { [it.ruleId, it.count] },
                "six of Fulfillment Sync's ten were hidden; Order Total's two all were, so its line goes")

        List<String> card = darpan.reconciliation.notification.RunNotificationVoice.renderLines([bucket: "VALUE_DRIFT", runName: "Daily Order Reconciliation",
                file1SystemLabel: "Shopify", file2SystemLabel: "HotWax", mismatchCount: 4, totalCount: 4, missingFromFile1Count: 0,
                missingFromFile2Count: 0, duplicateCount: 0, mismatchFields: counts.ruleDifferenceFields])
        assertTrue(card.contains("Fulfillment Sync Mismatch: 4"), card.toString())
        assertFalse(card.any { it.contains("Mismatch: 10") || it.contains("Order Total") }, card.toString())
    }

    // Lens E1 end to end: after a HIDE rule takes a rule row, the written summary's total is the sum of its buckets and the
    // number of rows the document holds.
    @Test
    void afterHidingTheSummaryStillAddsUpToTheRowsWritten() {
        Closure<Map> ruleRow = { String id, String reason ->
            [diffType: "RULE_1", compareScopeId: "SCOPE_1", objectType: "ORDER_LINE_UNIT", primaryId: id, presentIn: "", missingIn: "",
             ruleId: "RULE_${reason.toUpperCase()}".toString(), field: "quantity",
             data: JsonOutput.toJson([omsOrderId: id.split(SEP)[0], reason: reason]), message: "Quantity differs"]
        }
        File doc = writeDiffDocument([missingRow("M1${SEP}01", FILE1, FILE2), ruleRow("M2${SEP}01", "retired"), ruleRow("M3${SEP}01", "live")],
                // The document summary as runSavedRunDiff writes it: no duplicateDifferenceCount (none here to count).
                [totalDifferences: 3, onlyInFile1Count: 1, onlyInFile2Count: 0, ruleDifferenceCount: 2, missingObjectDifferenceCount: 1])
        List rules = [[conclusionEnumId: "CONC_RETIRED_ITEM", label: "Retired item", appliesToBucket: "RULE", outcome: "HIDE",
                       conditions: [cond(subject: "FILE_1", fieldExpression: "reason", operator: "IN", conditionValues: ["retired"], checkLabel: "Retired")]]]
        Map out = RunConclusionSupport.concludeRun(args(doc, rules))
        Map d = parse(doc)
        Map s = (Map) d.summary
        assertEquals([RULE: 1], out.hiddenByBucket, "the case is not hollow: one rule row was hidden")
        assertEquals(["R:RULE_RETIRED": 1], out.hiddenByRule, "DAR-BE-432: counted under its own rule")
        assertEquals(2, ((List) d.differences).size())
        assertEquals(1, s.ruleDifferenceCount)
        assertEquals(s.totalDifferences, s.onlyInFile1Count + s.onlyInFile2Count + s.ruleDifferenceCount)
        assertEquals(((List) d.differences).size(), s.totalDifferences)
    }

    // DAR-BE-337: gorjana's split Happiness Guarantee RMAs. A rule that hides every repeated-key row takes the warning with it;
    // one repeat it does not explain keeps the warning, so the run still says it did not finish cleanly.
    @Test
    void theRepeatedKeyWarningGoesOnlyWhenARuleHidEveryRepeat() {
        String repeats = "Compare scope 'Returns' FILE_2 (NetSuite SuiteQL) has 38 key(s) on more than one record; " +
                darpan.reconciliation.core.RuleSetCompareScopeAdapter.DUPLICATE_KEY_WARNING_TAIL
        String other = "The NetSuite read stopped at its row cap."
        Map all = [differenceCount: 127, onlyInFile1Count: 51, duplicateDifferenceCount: 76, processingWarnings: [repeats, other]]
        RunConclusionSupport.applyHidden(all, [DUPLICATE_IN_FILE_2: 76])
        assertEquals([differenceCount: 51, onlyInFile1Count: 51, duplicateDifferenceCount: 0, processingWarnings: [other]], all)

        Map some = [differenceCount: 78, duplicateDifferenceCount: 78, processingWarnings: [repeats]]
        RunConclusionSupport.applyHidden(some, [DUPLICATE_IN_FILE_2: 76])
        assertEquals([differenceCount: 2, duplicateDifferenceCount: 2, processingWarnings: [repeats]], some,
                "two rows of a repeat no rule explains keep the warning")

        Map missingOnly = [differenceCount: 5, duplicateDifferenceCount: 0, processingWarnings: [repeats]]
        RunConclusionSupport.applyHidden(missingOnly, [MISSING_FROM_FILE_2: 5])
        assertEquals([repeats], missingOnly.processingWarnings, "hiding missing rows says nothing about repeats")
    }
}
