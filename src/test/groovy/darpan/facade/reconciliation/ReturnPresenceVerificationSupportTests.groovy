package darpan.facade.reconciliation

import darpan.reconciliation.source.KeepArtifacts
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-018, reduced 2026-08-18 (returns-refund-grain-alignment plan, Task 3): with Shopify and OMS
 * now sitting at the same grain (one row per EVENT — refundOrReturnId matches OMS externalId directly), the
 * generic ruleset compare finds real missing-in-Shopify / missing-in-OMS rows on its own via an
 * ordinary join. This class no longer re-derives presence — it GRADES the rows the compare already
 * wrote to the diff document: a one-sided event younger than graceHours is pending (removed from the
 * diff), and a missing-in-OMS event that predates the run's reporting windowStartMillis is excluded
 * outright (it only exists because of the Shopify extractor's own lookback widening).
 *
 * The retired id-matching behaviour (byOrder index, refund-then-return fallback, matchedCount,
 * ordersMatchedForward/per-order forward-match suppression) had its own test coverage in the prior
 * revision of this file; none of it survives here because none of it survives in the class — the
 * generic compare's join replaced it entirely. See the class doc for the reasoning, including why the
 * per-order suppression specifically was retired rather than narrowed.
 *
 * Fixtures reproduce the {@code ReconciliationServices.writeDiffDatasetOutput} line-oriented format,
 * with each row's {@code data} column itself JSON-encoded a second time — exactly how
 * {@code CompareDatasetSupport.convertMissingDiffToRuleSetDiffDataset} writes a "missing" row's
 * present-side record (a {@code to_json(struct(col("*")))} column) — since that embedded record is
 * this class's only source for the grace/window date now.
 */
class ReturnPresenceVerificationSupportTests {

    @TempDir
    File tempDir

    private static final String OMS_LABEL = "HotWax OMS"
    private static final String SHOPIFY_LABEL = "Shopify"

    private static final long NOW = 1_800_000_000_000L
    private static final long OLD = NOW - 24L * 3600_000L      // well outside the 3h default grace
    private static final long RECENT = NOW - 30L * 60_000L     // inside the 3h default grace
    private static final String DEFAULT_ORDER_ID = "7025799037059"

    /**
     * Stands in for lookup#HotWaxOmsOrdersByExternalId, whose real contract is
     * [ok, ordersByExternalId, errors] with each value an order GROUP (a List of order Maps, each
     * carrying statusId) — see OmsPairLookupSupport (darpan-hotwax).
     */
    private static Closure lookupReturning(Map<String, Object> ordersByExternalId, boolean ok = true) {
        return { List ids ->
            [ok: ok, ordersByExternalId: ok ? ordersByExternalId.subMap(ids) : [:],
             errors: ok ? [] : ["OMS returned HTTP 503"]]
        }
    }

    private Map verifyWithLookup(File file, Closure cancelledOrderLookup) {
        Map args = [
                diffFile            : file,
                file1Label          : SHOPIFY_LABEL,
                file2Label          : OMS_LABEL,
                omsSideLabel        : OMS_LABEL,
                shopifySideLabel    : SHOPIFY_LABEL,
                nowMillis           : NOW,
                cancelledOrderLookup: cancelledOrderLookup,
        ]
        return ReturnPresenceVerificationSupport.verifyReturnPresenceForRun(args)
    }

    /** A "missing in Shopify" row: the OMS return is present, data carries the OMS record (entryDate). */
    private static Map missingInShopifyRow(String id, long entryDateMillis) {
        return [
                diffType : "MISSING_IN_FILE_1",
                primaryId: id,
                presentIn: OMS_LABEL,
                missingIn: SHOPIFY_LABEL,
                data     : JsonOutput.toJson([externalId: id, orderExternalId: "7025799037059",
                        entryDate: entryDateMillis, returnId: "R-${id}".toString()]),
                message  : "Present in ${OMS_LABEL}, missing in ${SHOPIFY_LABEL}".toString(),
        ]
    }

    /** A "missing in OMS" row: the Shopify event is present, data carries the Shopify record (createdAt). */
    private static Map missingInOmsRow(String id, long createdAtMillis, String refundOrReturnType = "REFUND",
                                       String orderId = DEFAULT_ORDER_ID) {
        return [
                diffType : "MISSING_IN_FILE_2",
                primaryId: id,
                presentIn: SHOPIFY_LABEL,
                missingIn: OMS_LABEL,
                data     : JsonOutput.toJson([refundOrReturnId: id, refundOrReturnType: refundOrReturnType, orderId: orderId,
                        createdAt: isoInstant(createdAtMillis)]),
                message  : "Present in ${SHOPIFY_LABEL}, missing in ${OMS_LABEL}".toString(),
        ]
    }

    /**
     * A row from an extract that CARRIES the orderCancelledAt field. `orderCancelledAt: null` is a
     * real, meaningful state here (order not cancelled) and must serialize as a present-but-null key
     * — distinct from missingInOmsRow above, which models an OLDER extract where the key is ABSENT.
     */
    private static Map missingInOmsRowWithCancellationField(String id, long createdAtMillis, String orderCancelledAt,
                                                            String refundOrReturnType = "REFUND",
                                                            String orderId = DEFAULT_ORDER_ID) {
        return [
                diffType : "MISSING_IN_FILE_2",
                primaryId: id,
                presentIn: SHOPIFY_LABEL,
                missingIn: OMS_LABEL,
                data     : JsonOutput.toJson([refundOrReturnId: id, refundOrReturnType: refundOrReturnType, orderId: orderId,
                        createdAt: isoInstant(createdAtMillis), orderCancelledAt: orderCancelledAt]),
                message  : "Present in ${SHOPIFY_LABEL}, missing in ${OMS_LABEL}".toString(),
        ]
    }

    /** Minimal OMS extract carrying only what the superseded-sibling rule scans for. */
    private File writeOmsExtract(List<String> orderExternalIds) {
        File file = new File(tempDir, "oms-extract-${System.nanoTime()}.json")
        file.setText('{"records":[' + orderExternalIds.collect {
            JsonOutput.toJson([returnId: "M1", externalId: "x", orderExternalId: it])
        }.join(",") + '],"metadata":{}}', "UTF-8")
        return file
    }

    private Map verifyWithOmsExtract(File diff, File omsExtract) {
        return ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : diff,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : NOW,
                omsExtractFile   : omsExtract,
        ])
    }

    /** Missing-in-OMS REFUND row carrying the tri-state cancelled-item verdict. */
    private static Map missingInOmsRefundWithFulfilment(String id, long createdAtMillis, Boolean everFulfilled,
                                                        String orderId = DEFAULT_ORDER_ID) {
        Map data = [refundOrReturnId: id, refundOrReturnType: "REFUND", orderId: orderId,
                    createdAt: isoInstant(createdAtMillis), refundLineEverFulfilled: everFulfilled]
        return [diffType : "MISSING_IN_FILE_2", primaryId: id, presentIn: SHOPIFY_LABEL, missingIn: OMS_LABEL,
                data     : JsonOutput.toJson(data),
                message  : "Present in ${SHOPIFY_LABEL}, missing in ${OMS_LABEL}".toString()]
    }

    private static String isoInstant(long millis) {
        return new Date(millis).toInstant().toString()
    }

    private File writeDiffDocument(List<Map> rows, Map summaryOverride = null) {
        File file = new File(tempDir, "returns-diff-${System.nanoTime()}.json")
        Map metadata = [file1Label: SHOPIFY_LABEL, file2Label: OMS_LABEL, reconciliation: "RULESET"]
        // file1 = Shopify, file2 = OMS: "only in file1" = present in Shopify only = missing in OMS;
        // "only in file2" = present in OMS only = missing in Shopify. Mirrors writeRuleSetOutput's own
        // onlyInFile1Count/onlyInFile2Count <-> missingInFile2Count/missingInFile1Count mapping.
        int missingInOmsCount = rows.count { it.missingIn == OMS_LABEL } as int
        int missingInShopifyCount = rows.count { it.missingIn == SHOPIFY_LABEL } as int
        Map summary = summaryOverride ?: [
                totalDifferences            : rows.size(),
                onlyInFile1Count            : missingInOmsCount,
                onlyInFile2Count            : missingInShopifyCount,
                missingObjectDifferenceCount: rows.size(),
        ]
        file.withWriter("UTF-8") { writer ->
            writer << "{\n"
            writer << "\"metadata\":" + JsonOutput.toJson(metadata) + ",\n"
            writer << "\"summary\":" + JsonOutput.toJson(summary) + ",\n"
            writer << "\"validationErrors\":" + JsonOutput.toJson([]) + ",\n"
            writer << "\"processingWarnings\":" + JsonOutput.toJson(["compare warning"]) + ",\n"
            writer << "\"differences\":["
            boolean first = true
            rows.each { Map row ->
                if (!first) writer << ","
                writer << "\n" << JsonOutput.toJson(row)
                first = false
            }
            writer << "]\n}"
        }
        return file
    }

    private static Map parseDocument(File file) {
        return (Map) new JsonSlurper().parseText(file.getText("UTF-8"))
    }

    private Map verify(File file, Long windowStartMillis = null) {
        return ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : file,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : NOW,
                windowStartMillis: windowStartMillis,
        ])
    }

    // --- R1 (S21a): fixtures name each row's side as the compare does: file1 = Shopify, file2 = OMS, so a row missing in
    // OMS is MISSING_IN_FILE_2. The pass reads the side from it, and the summary drops by the rows actually removed.

    /** S20 F6: an id repeated on one side is every one of its rows; the summary must drop by both, not by one id. */
    @Test
    void aRepeatedIdLowersTheSummaryByEveryRowItRemoves() {
        File file = writeDiffDocument([missingInShopifyRow("7777", RECENT), missingInShopifyRow("7777", RECENT)])

        Map result = verify(file)

        assertEquals(2, result.removedCount)
        assertEquals(2, result.removedMissingInFile1, "both rows are missing from Shopify, file 1")
        assertEquals(0, result.removedMissingInFile2)
        Map document = parseDocument(file)
        assertEquals([], document.differences)
        assertEquals(0, ((Map) document.summary).totalDifferences)
        assertEquals(0, ((Map) document.summary).onlyInFile2Count)
    }

    // --- GRACE: the behaviour this task exists to keep ---

    @Test
    void aOneSidedReturnYoungerThanGraceIsNotReportedMissing() {
        File file = writeDiffDocument([missingInShopifyRow("7777", RECENT)])

        Map result = verify(file)

        assertTrue((Boolean) result.performed)
        assertTrue((Boolean) result.rewritten)
        assertEquals(1, result.pendingCount)
        assertEquals(1, result.removedCount)

        Map document = parseDocument(file)
        assertEquals([], ((List) document.differences))
        assertEquals(0, ((Map) document.summary).totalDifferences)
    }

    @Test
    void aOneSidedReturnOlderThanGraceIsStillReportedMissing() {
        File file = writeDiffDocument([missingInShopifyRow("7777", OLD)])

        Map result = verify(file)

        assertTrue((Boolean) result.performed)
        assertFalse((Boolean) result.rewritten)
        assertEquals(0, result.pendingCount)
        assertEquals(0, result.removedCount)

        Map document = parseDocument(file)
        assertEquals(["7777"], ((List) document.differences).collect { it.primaryId })
        assertEquals(1, ((Map) document.summary).totalDifferences)
    }

    @Test
    void aRecentMissingInOmsShopifyEventIsHeldAsPendingNotMissing() {
        // Same grace behaviour, other direction: the Shopify side is present, OMS hasn't caught up yet.
        File file = writeDiffDocument([missingInOmsRow("5001", RECENT)])

        Map result = verify(file)

        assertTrue((Boolean) result.rewritten)
        assertEquals(1, result.pendingCount)
        Map document = parseDocument(file)
        assertEquals([], (List) document.differences)
    }

    @Test
    void anOldMissingInOmsShopifyEventIsStillReportedMissing() {
        File file = writeDiffDocument([missingInOmsRow("5001", OLD)])

        Map result = verify(file)

        assertFalse((Boolean) result.rewritten)
        assertEquals(0, result.pendingCount)
        Map document = parseDocument(file)
        assertEquals(["5001"], ((List) document.differences).collect { it.primaryId })
    }

    @Test
    void gradesEachRowIndependentlyLeavingOldOnesAndRemovingYoungOnes() {
        File file = writeDiffDocument([
                missingInShopifyRow("7777", OLD),
                missingInShopifyRow("7778", RECENT),
                missingInOmsRow("5001", OLD),
                missingInOmsRow("5002", RECENT),
        ], [
                totalDifferences            : 4,
                onlyInFile1Count            : 2,
                onlyInFile2Count            : 2,
                missingObjectDifferenceCount: 4,
        ])

        Map result = verify(file)

        assertEquals(2, result.pendingCount)
        assertEquals(2, result.removedCount)
        Map document = parseDocument(file)
        assertEquals(["7777", "5001"] as Set, (((List) document.differences).collect { it.primaryId } as Set))
        assertEquals(2, ((Map) document.summary).totalDifferences)
        assertEquals(1, ((Map) document.summary).onlyInFile1Count)
        assertEquals(1, ((Map) document.summary).onlyInFile2Count)
        assertEquals(2, ((Map) document.summary).missingObjectDifferenceCount)
    }

    // --- WINDOW-START GATE: the other behaviour this task exists to keep ---

    @Test
    void aPreWindowMissingInOmsEventIsExcludedEvenThoughItIsOldEnoughToBeGraceEligible() {
        long windowStart = 1_800_000_000_000L
        long eventCreated = windowStart - 30 * 60_000L // before windowStart, and outside grace too

        File file = writeDiffDocument([missingInOmsRow("5001", eventCreated)])

        Map result = ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : file,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : windowStart + 4 * 3600_000L,
                windowStartMillis: windowStart,
        ])

        assertTrue((Boolean) result.rewritten)
        assertEquals(1, result.removedCount)
        // Gated out before the grace check — not counted as pending.
        assertEquals(0, result.pendingCount)
        assertEquals(1, result.preWindowSuppressedCount)
        Map document = parseDocument(file)
        assertEquals([], (List) document.differences)
    }

    @Test
    void theWindowStartGateNeverAppliesToTheMissingInShopifyDirection() {
        // A pre-window OMS return has no lookback-driven artifact to correct for — only the
        // missing-in-OMS direction is gated. This one is old enough to be genuinely missing.
        long windowStart = 1_800_000_000_000L
        long entryDate = windowStart - 30 * 60_000L

        File file = writeDiffDocument([missingInShopifyRow("7777", entryDate)])

        Map result = ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : file,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : windowStart + 4 * 3600_000L,
                windowStartMillis: windowStart,
        ])

        assertFalse((Boolean) result.rewritten)
        assertEquals(0, result.removedCount)
        Map document = parseDocument(file)
        assertEquals(["7777"], ((List) document.differences).collect { it.primaryId })
    }

    @Test
    void degradesToGraceOnlyBehaviourWhenNoWindowStartIsSupplied() {
        File file = writeDiffDocument([missingInOmsRow("5001", OLD)])

        Map result = verify(file, null)

        assertFalse((Boolean) result.rewritten)
        assertEquals(0, result.preWindowSuppressedCount)
        Map document = parseDocument(file)
        assertEquals(["5001"], ((List) document.differences).collect { it.primaryId })
    }

    // --- Non-returns rows and rule rows must never be touched ---

    @Test
    void leavesRuleDiffRowsAndOtherSidesUntouched() {
        Map ruleRow = [diffType: "rule_diff", primaryId: "3001", field: "grandTotal",
                       file1Value: "10.00", file2Value: "12.00", ruleId: "rule_1", message: "grandTotal mismatch"]
        File file = writeDiffDocument([missingInShopifyRow("7777", RECENT), ruleRow], [
                totalDifferences            : 2,
                onlyInFile1Count            : 0,
                onlyInFile2Count            : 1,
                missingObjectDifferenceCount: 1,
                ruleDifferenceCount         : 1,
        ])

        Map result = verify(file)

        assertTrue((Boolean) result.rewritten)
        Map document = parseDocument(file)
        assertEquals(["3001"], ((List) document.differences).collect { it.primaryId })
        assertEquals(1, ((Map) document.summary).totalDifferences)
        assertEquals(1, ((Map) document.summary).ruleDifferenceCount)
    }

    // --- Malformed / degraded-input posture ---

    @Test
    void aRowWithNoParseableOwnDateIsLeftAsReportedAndCountedMalformed() {
        Map row = [diffType: "MISSING_IN_FILE_1", primaryId: "7777", presentIn: OMS_LABEL, missingIn: SHOPIFY_LABEL,
                   data: JsonOutput.toJson([externalId: "7777", orderExternalId: "7025799037059"]) /* no entryDate */,
                   message: "Present in ${OMS_LABEL}, missing in ${SHOPIFY_LABEL}".toString()]
        File file = writeDiffDocument([row])

        Map result = verify(file)

        assertFalse((Boolean) result.rewritten)
        assertEquals(1, result.malformedCount)
        assertTrue(((List) result.warnings).any { it.toString().contains("could not grade") })
        Map document = parseDocument(file)
        assertEquals(["7777"], ((List) document.differences).collect { it.primaryId })
    }

    @Test
    void degradesToAWarningWhenTheDiffFileIsMissing() {
        Map result = ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile        : new File(tempDir, "nonexistent.json"),
                file1Label      : SHOPIFY_LABEL,
                file2Label      : OMS_LABEL,
                omsSideLabel    : OMS_LABEL,
                shopifySideLabel: SHOPIFY_LABEL,
                nowMillis       : NOW,
        ])

        assertEquals(false, result.performed)
        assertTrue(((List) result.warnings).size() > 0, "a skipped check must say so")
    }

    // --- Audit note: always shows its work, window-start clause only when it applies ---

    @Test
    void auditNoteAlwaysShowsItsWorkEvenWhenNothingIsPending() {
        File file = writeDiffDocument([missingInShopifyRow("7777", OLD)])

        Map result = verify(file)

        String note = result.auditNote as String
        assertTrue(note.startsWith(ReturnPresenceVerificationSupport.AUDIT_NOTE_PREFIX), "note: ${note}")
        assertTrue(note.contains("0 pending"), "operator always gets a sentence: ${note}")
        assertTrue(note.contains("3h"), "the grace must be stated: ${note}")
        assertFalse(note.contains("pre-window"), "no window-start suppression occurred: ${note}")
    }

    @Test
    void auditNoteStatesThePreWindowClauseOnlyWhenItApplies() {
        long windowStart = 1_800_000_000_000L
        File file = writeDiffDocument([missingInOmsRow("5001", windowStart - 30 * 60_000L)])

        Map result = ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : file,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : windowStart + 4 * 3600_000L,
                windowStartMillis: windowStart,
        ])

        String note = result.auditNote as String
        assertTrue(note.contains("pre-window"), "a window-start suppression must be disclosed: ${note}")
    }

    // --- Real captured OMS shape: entryDate as epoch-millis (Number) and as an all-digits String ---

    @Test
    void gradesAnEpochMillisNumberEntryDateTheSameAsAnIsoString() {
        File file = writeDiffDocument([missingInShopifyRow("7777", RECENT)])
        Map result = verify(file)
        assertTrue((Boolean) result.rewritten)
        assertEquals(1, result.pendingCount)
    }

    @Test
    void gradesAnAllDigitsStringEntryDateTheSameAsANumber() {
        Map row = [diffType: "MISSING_IN_FILE_1", primaryId: "7778", presentIn: OMS_LABEL, missingIn: SHOPIFY_LABEL,
                   data: JsonOutput.toJson([externalId: "7778", orderExternalId: "7025799037059",
                           entryDate: String.valueOf(RECENT), returnId: "R-7778"]),
                   message: "Present in ${OMS_LABEL}, missing in ${SHOPIFY_LABEL}".toString()]
        File file = writeDiffDocument([row])

        Map result = verify(file)

        assertTrue((Boolean) result.rewritten)
        assertEquals(1, result.pendingCount)
    }

    // --- CANCELLATION-REFUND SUPPRESSION (2026-08-18): a Shopify REFUND against an ORDER_CANCELLED
    // HotWax order can never have an OMS counterpart, because OMS books a cancellation, not a return.

    @Test
    void suppressesAMissingInOmsRefundWhoseOrderIsCancelled() {
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff,
                lookupReturning(["7120801431683": [[statusId: "ORDER_CANCELLED"]]]))

        assertEquals(1, result.cancelledRefundSuppressedCount)
        assertEquals(1, result.removedCount)
        assertEquals(1, result.removedMissingInFile2)
        // OLD is 24h back against a 3h grace: this row is suppressed by cancellation, NOT by grace.
        assertEquals(0, result.pendingCount)
        assertTrue((result.auditNote as String).contains("cancellation refund"))
        assertEquals([], (List) parseDocument(diff).differences)
    }

    @Test
    void keepsAMissingInOmsReturnEvenWhenItsOrderIsCancelled() {
        // Live data: 21 REFUND / 0 RETURN on cancelled orders. A qualifying RETURN means the assumption
        // broke; suppressing it would hide exactly the signal that tells us so.
        File diff = writeDiffDocument([missingInOmsRow("26947223683", OLD, "RETURN", "7120801431683")])

        Map result = verifyWithLookup(diff,
                lookupReturning(["7120801431683": [[statusId: "ORDER_CANCELLED"]]]))

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["26947223683"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void neverSuppressesTheMissingInShopifyDirection() {
        // The same rule applied to missing-in-Shopify explained 1 of 579 — indistinguishable from
        // control. The lookup must not even be consulted for that direction.
        File diff = writeDiffDocument([missingInShopifyRow("26949222531", OLD)])

        Map result = verifyWithLookup(diff, { List ids ->
            throw new IllegalStateException("the missing-in-Shopify direction must not be looked up")
        })

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["26949222531"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void suppressesWhenAnyRecordInTheOrderGroupIsCancelled() {
        // Real groups carry several records (1,093 status values across 579 orders in the live probe).
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff, lookupReturning(["7120801431683":
                [[statusId: "ORDER_COMPLETED"], [statusId: "ORDER_CANCELLED"]]]))

        assertEquals(1, result.cancelledRefundSuppressedCount)
    }

    @Test
    void leavesARefundAloneWhenNoRecordInTheGroupIsCancelled() {
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff, lookupReturning(["7120801431683":
                [[statusId: "ORDER_COMPLETED"], [statusId: "ORDER_APPROVED"]]]))

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
    }

    @Test
    void suppressesNothingWhenTheLookupReportsNotOk() {
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff,
                lookupReturning(["7120801431683": [[statusId: "ORDER_CANCELLED"]]], false))

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        assertTrue(((List) result.warnings).any { it.toString().contains("Cancellation-refund lookup") })
        assertEquals(["954742210691"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void suppressesNothingWhenTheLookupThrows() {
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff, { List ids -> throw new RuntimeException("OMS unreachable") })

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        // OC97b: the lookup's own words go to Darpan's alerts room, never into the run's warnings.
        assertFalse(((List) result.warnings).any { it.toString().contains("OMS unreachable") }, "${result.warnings}")
        assertTrue(((List) result.warnings).any { it.toString().contains("Cancellation-refund lookup failed") }, "${result.warnings}")
        assertTrue(((List) result.failureDetails).any { it.toString().contains("OMS unreachable") }, "${result.failureDetails}")
        assertEquals(["The return presence check could not look up 1 order(s) in HotWax OMS."], result.unchecked)
    }

    @Test
    void omitsTheCancellationSentenceWhenNothingWasSuppressed() {
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff,
                lookupReturning(["7120801431683": [[statusId: "ORDER_COMPLETED"]]]))

        assertFalse((result.auditNote as String).contains("cancellation refund"))
    }

    @Test
    void chunksOrderLookupsAtTheServiceCap() {
        // lookup#HotWaxOmsOrdersByExternalId enforces PAIR_LOOKUP_MAX_IDS = 100 and returns ok=false for
        // the WHOLE batch on any single failure, so oversized calls fail wholesale.
        List rows = (1..150).collect { int i ->
            missingInOmsRow("refund-${i}".toString(), OLD, "REFUND", "order-${i}".toString())
        }
        List<Integer> chunkSizes = []
        File diff = writeDiffDocument(rows)

        verifyWithLookup(diff, { List ids ->
            chunkSizes.add(ids.size()); [ok: true, ordersByExternalId: [:], errors: []]
        })

        assertEquals([100, 50], chunkSizes)
    }

    @Test
    void aChunkThatFailsOnceIsAskedAgain() {
        // DAR-BE-447 (4): a lookup that does not answer is asked once more before anything is left unchecked.
        List rows = (1..150).collect { int i ->
            missingInOmsRow("refund-${i}".toString(), OLD, "REFUND", "order-${i}".toString())
        }
        File diff = writeDiffDocument(rows)
        int calls = 0

        Map result = verifyWithLookup(diff, { List ids ->
            calls++
            if (calls == 1) return [ok: false, ordersByExternalId: [:], errors: ["boom"]]
            return [ok: true, ordersByExternalId: ids.collectEntries { [(it): [[statusId: "ORDER_CANCELLED"]]] },
                    errors: []]
        })

        assertEquals(3, calls)
        assertEquals(150, result.cancelledRefundSuppressedCount)
        assertEquals([], result.unchecked)
        assertEquals(0, ((List) parseDocument(diff).differences).size())
    }

    @Test
    void aChunkThatFailsTwiceIsLeftUncheckedAndSaysSo() {
        List rows = (1..150).collect { int i ->
            missingInOmsRow("refund-${i}".toString(), OLD, "REFUND", "order-${i}".toString())
        }
        File diff = writeDiffDocument(rows)

        Map result = verifyWithLookup(diff, { List ids ->
            if (ids.contains("order-1")) return [ok: false, ordersByExternalId: [:], errors: ["boom"]]
            return [ok: true, ordersByExternalId: ids.collectEntries { [(it): [[statusId: "ORDER_CANCELLED"]]] },
                    errors: []]
        })

        // The succeeding chunk is kept; the failed one is named, and the pass says what it left unchecked.
        assertEquals(50, result.cancelledRefundSuppressedCount)
        assertTrue(((List) result.warnings).any { it.toString().contains("did not complete") }, "${result.warnings}")
        assertFalse(((List) result.warnings).any { it.toString().contains("boom") }, "${result.warnings}")
        assertTrue(((List) result.failureDetails).any { it.toString().contains("boom") }, "${result.failureDetails}")
        assertEquals(["The return presence check could not look up 100 order(s) in HotWax OMS."], result.unchecked)
        assertEquals(100, ((List) parseDocument(diff).differences).size())
    }

    @Test
    void everyCandidateOrderIsLookedUpHoweverManyThereAre() {
        // DAR-BE-447 (Aditi 2026-12-02: "nothing should be left unchecked EVER"): gorjana's monthly returns run 103840
        // checked 1,000 of 1,022 orders and left 22 as reported. Every order is looked up, in chunks.
        List rows = (1..1022).collect { int i ->
            missingInOmsRow("refund-${i}".toString(), OLD, "REFUND", "order-${i}".toString())
        }
        File diff = writeDiffDocument(rows)
        List<String> looked = []

        Map result = verifyWithLookup(diff, { List ids ->
            looked.addAll(ids)
            [ok: true, ordersByExternalId: ids.collectEntries { [(it): [[statusId: "ORDER_CANCELLED"]]] }, errors: []]
        })

        assertEquals(1022, looked.unique().size())
        assertEquals(1022, result.cancelledRefundSuppressedCount)
        assertEquals(0, ((List) parseDocument(diff).differences).size())
        assertFalse(((List) result.warnings).any { it.toString().contains("covered") }, "${result.warnings}")
    }

    @Test
    void skipsTheLookupEntirelyWhenNoClosureIsSupplied() {
        // Absent closure = the connector declares no orderStateLookupServiceName. Behaviour must be
        // byte-identical to before this feature existed.
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verify(diff)

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        assertTrue(((List) result.warnings).isEmpty())
        assertEquals(["954742210691"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    // --- FIELD-FIRST CANCELLATION (2026-08-20): the Shopify extract now stamps the order's own
    // cancelledAt on every event row, so the row decides itself and the lookup is the fallback.

    @Test
    void suppressesAMissingInOmsRefundFromTheRowsOwnCancellationFieldWithNoLookupAtAll() {
        // No cancelledOrderLookup is supplied. Before the field existed this row could not have been
        // suppressed at all — that is the whole point of moving the evidence into the extract.
        File diff = writeDiffDocument([
                missingInOmsRowWithCancellationField("954742210691", OLD, "2026-08-15T10:00:00Z")])

        Map result = verify(diff)

        assertEquals(1, result.cancelledRefundSuppressedCount)
        assertEquals(1, result.removedCount)
        assertEquals(1, result.removedMissingInFile2)
        assertEquals(0, result.pendingCount)
        assertTrue((result.auditNote as String).contains("cancellation refund"))
        assertEquals([], (List) parseDocument(diff).differences)
    }

    @Test
    void trustsAPresentButNullCancellationFieldAndNeverConsultsTheLookup() {
        // Key present, value null = "this order is NOT cancelled", proven by the extract. The lookup
        // would say otherwise; it must never be asked, or the field buys us nothing.
        boolean[] lookupCalled = [false]
        File diff = writeDiffDocument([
                missingInOmsRowWithCancellationField("954742210691", OLD, null)])

        Map result = verifyWithLookup(diff) { List ids ->
            lookupCalled[0] = true
            return [ok: true, ordersByExternalId: [(DEFAULT_ORDER_ID): [[statusId: "ORDER_CANCELLED"]]], errors: []]
        }

        assertFalse(lookupCalled[0], "a row carrying the field must not trigger the point lookup")
        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["954742210691"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void fallsBackToTheLookupOnlyForRowsWhoseExtractPredatesTheField() {
        // Key ABSENT (old artifact) -> the lookup still has to answer, so saved-run replays of stored
        // files keep working exactly as before.
        boolean[] lookupCalled = [false]
        File diff = writeDiffDocument([missingInOmsRow("954742210691", OLD, "REFUND", "7120801431683")])

        Map result = verifyWithLookup(diff) { List ids ->
            lookupCalled[0] = true
            return [ok: true, ordersByExternalId: ["7120801431683": [[statusId: "ORDER_CANCELLED"]]], errors: []]
        }

        assertTrue(lookupCalled[0], "a row without the field must still fall back to the lookup")
        assertEquals(1, result.cancelledRefundSuppressedCount)
        assertEquals(1, result.removedCount)
    }

    @Test
    void neverSuppressesAReturnRowFromTheCancellationFieldEither() {
        // REFUND-ONLY holds on the field path too: live data showed 21 REFUND / 0 RETURN on cancelled
        // orders, so a qualifying RETURN is a broken assumption that must stay visible.
        File diff = writeDiffDocument([
                missingInOmsRowWithCancellationField("26947223683", OLD, "2026-08-15T10:00:00Z", "RETURN")])

        Map result = verify(diff)

        assertEquals(0, result.cancelledRefundSuppressedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["26947223683"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void countsFieldSuppressedAndLookupSuppressedRowsTogether() {
        // Mixed artifact: one row carries the field, one predates it. Both must land in the same
        // count and the same removal set, or the summary arithmetic drifts from the rewritten file.
        File diff = writeDiffDocument([
                missingInOmsRowWithCancellationField("111", OLD, "2026-08-15T10:00:00Z", "REFUND", "9001"),
                missingInOmsRow("222", OLD, "REFUND", "9002")])

        Map result = verifyWithLookup(diff,
                lookupReturning(["9002": [[statusId: "ORDER_CANCELLED"]]]))

        assertEquals(2, result.cancelledRefundSuppressedCount)
        assertEquals(2, result.removedCount)
        assertEquals([], (List) parseDocument(diff).differences)
    }

    // --- SUPERSEDED-SIBLING SUPPRESSION (2026-08-20). Shopify keeps every Return object ever created
    // on an order, including drafts superseded before any refund; OMS books one per settled outcome.

    @Test
    void suppressesAMissingInOmsReturnWhoseOrderOmsAlreadyBooked() {
        // Live case, order 6950050758787: Shopify held three Returns, OMS one row keyed on the refund.
        File diff = writeDiffDocument([missingInOmsRow("27051229315", OLD, "RETURN", "6950050758787")])

        Map result = verifyWithOmsExtract(diff, writeOmsExtract(["6950050758787"]))

        assertEquals(1, result.siblingReturnSuppressedCount)
        assertEquals(1, result.removedCount)
        assertTrue((result.auditNote as String).contains("superseded return"))
        assertEquals([], (List) parseDocument(diff).differences)
    }

    @Test
    void keepsAMissingInOmsRefundEvenWhenTheOrderWasBooked() {
        // RETURN-only: a second refund on an already-reconciled order is a real event. Validated on
        // the live 14, where exactly one REFUND sibling had to stay reported.
        File diff = writeDiffDocument([missingInOmsRow("954982236291", OLD, "REFUND", "7005613588611")])

        Map result = verifyWithOmsExtract(diff, writeOmsExtract(["7005613588611"]))

        assertEquals(0, result.siblingReturnSuppressedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["954982236291"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void keepsAMissingInOmsReturnWhenOmsBookedNothingForThatOrder() {
        File diff = writeDiffDocument([missingInOmsRow("27103363203", OLD, "RETURN", "6945586774147")])

        Map result = verifyWithOmsExtract(diff, writeOmsExtract(["9999999999"]))

        assertEquals(0, result.siblingReturnSuppressedCount)
        assertEquals(0, result.removedCount)
    }

    @Test
    void suppressesNothingWhenTheOmsExtractIsAbsent() {
        // Fail OPEN on knowledge, CLOSED on suppression: no extract means an empty set, so the rule
        // cannot fire on incomplete knowledge.
        File diff = writeDiffDocument([missingInOmsRow("27051229315", OLD, "RETURN", "6950050758787")])

        Map result = verifyWithOmsExtract(diff, new File(tempDir, "does-not-exist.json"))

        assertEquals(0, result.siblingReturnSuppressedCount)
        assertEquals(0, result.removedCount)
    }

    // --- DAR-BE-318 (Ruling 3b2b-11): an OMS return Keep set aside booked nothing -----------------
    // Under Spark Keep the OMS extract holds the returns Keep set aside too (HotWax's cancelled and
    // no-ref returns, once its extract stops dropping them); as when the extract dropped them, they
    // give the sibling rule no order.

    @Test
    void anOmsReturnKeepSetAsideBooksNoOrder() {
        File extract = writeOmsExtract(["6950050758787", "7005613588611", "6945586774147"])
        File diff = writeDiffDocument([missingInOmsRow("27051229315", OLD, "RETURN", "7005613588611")])
        keep(extract, [1L])

        assertEquals(["6950050758787", "6945586774147"] as Set, ReturnPresenceVerificationSupport.readOmsOrderIds(extract))
        Map result = verifyWithOmsExtract(diff, extract)
        assertEquals(0, result.siblingReturnSuppressedCount, "the order's only OMS return was set aside: it booked nothing")
        assertEquals(["27051229315"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    /**
     * DAR-OPS-029 S20: an OMS extract that is there but cannot be read switched the superseded-return rule off with no
     * word, so the run over-reported with nothing saying why. It still suppresses nothing; now it says so.
     */
    @Test
    void anUnreadableOmsExtractSuppressesNothingAndSaysSo() {
        File extract = writeOmsExtract(["7005613588611"])
        File diff = writeDiffDocument([missingInOmsRow("27051229315", OLD, "RETURN", "7005613588611")])
        assertTrue(extract.setReadable(false), "the fixture must be unreadable")
        try {
            Map result = verifyWithOmsExtract(diff, extract)
            assertEquals(0, result.siblingReturnSuppressedCount)
            assertEquals(["27051229315"], ((List) parseDocument(diff).differences).collect { it.primaryId })
            assertTrue((result.warnings as List).any { it.toString().contains("could not read the OMS extract") },
                    "warnings: ${result.warnings}")
            // DAR-BE-447 (4): the rows it could not judge make the side partial, not a complete read.
            assertEquals(["The return presence check could not read the HotWax OMS extract, so its superseded-return rule did not run."],
                    result.unchecked)
        } finally {
            extract.setReadable(true)
        }
    }

    /** With no .keep.json the scan is today's, even beside a rows file. */
    @Test
    void withNoKeepSummaryTheOrderScanIsTodays() {
        File extract = writeOmsExtract(["6950050758787", "7005613588611"])
        Set<String> today = ReturnPresenceVerificationSupport.readOmsOrderIds(extract)
        KeepArtifacts.writeRows(extract, [[1L, "A:1"]].iterator())

        assertEquals(["6950050758787", "7005613588611"] as Set, today)
        assertEquals(today, ReturnPresenceVerificationSupport.readOmsOrderIds(extract))
    }

    /** The kept-record walk finds exactly what the text scan finds, at any depth, in the records and beside them. */
    @Test
    void theKeptRecordReadFindsWhatTheScanFinds() {
        File extract = new File(tempDir, "oms-shapes.json")
        extract.setText(JsonOutput.toJson([metadata: [orderExternalId: "HEAD-1"], records: [
                [orderExternalId: "A1"],
                [order: [orderExternalId: "N1", items: [[orderExternalId: "N2"]]]],
                [orderExternalId: 12345],
                [orderExternalId: ""],
                [orderExternalId: null],
                [orderExternalId: [orderExternalId: "N3"]],
                [note: "orderExternalId", orderExternalIds: "X"]]]), "UTF-8")
        Set<String> scanned = ReturnPresenceVerificationSupport.readOmsOrderIds(extract)
        keep(extract, [])

        assertEquals(["HEAD-1", "A1", "N1", "N2", "N3"] as Set, scanned)
        assertEquals(scanned, ReturnPresenceVerificationSupport.readOmsOrderIds(extract), "nothing set aside: the same orders")
    }

    /** The artifact a Spark Keep leaves beside file: its summary, and these rows set aside. */
    private static void keep(File file, List<Long> rows) {
        KeepArtifacts.writeSummary(file, [sourceFileName: file.name, rules: [[id: "BUILT_IN:1", sequenceNum: 1, label: "cancelled", source: "BUILT_IN"]],
                                          configuredExclusions: [], builtIn: [[sequenceNum: 1, label: "cancelled", setAsideCount: rows.size()]],
                                          setAsideCount: rows.size()])
        KeepArtifacts.writeRows(file, rows.collect { [it, "BUILT_IN:1"] }.iterator())
    }

    @Test
    void readsOrderIdsFromAnExtractLargerThanOneReadChunk() {
        // The scan is a streaming read, not a parse — a match must still resolve when it straddles a
        // chunk boundary.
        List<String> ids = (1..900).collect { "order${it}".toString() }
        File extract = writeOmsExtract(ids)
        assertTrue(extract.length() > 8192, "fixture must exceed one read chunk: ${extract.length()}")

        Set<String> read = ReturnPresenceVerificationSupport.readOmsOrderIds(extract)

        assertEquals(900, read.size())
        assertTrue(read.contains("order1") && read.contains("order900"))
    }

    // --- REASON TALLIES MUST SUM TO THE ROWS ACTUALLY REMOVED (2026-08-28) --------------------
    // The audit note's per-reason counts are what an operator adds up, so they have to reconcile with
    // removedCount. They did not. A refund whose line never shipped AND whose order turns out to be
    // cancelled is ONE row, and it takes two paths: the cancelled-item branch removes it inline
    // (line 336) while it is ALREADY sitting in candidateRowIdsByOrderId (line 316, collected before
    // that branch runs). Pass 1.5 then re-adds the same id to a Set -- a no-op -- but increments
    // cancelledRefundCount by rowIds.size() unconditionally. Live 2026-08-28 on a returns run:
    // 37 + 15 + 2 = 54 reasons reported against 48 rows removed, an excess of exactly the overlap.

    @Test
    void doesNotReportOneRemovedRowUnderTwoSuppressionReasons() {
        File diff = writeDiffDocument([missingInOmsRefundWithFulfilment("955076870275", OLD, Boolean.FALSE)])

        Map result = verifyWithLookup(diff,
                lookupReturning([(DEFAULT_ORDER_ID): [[statusId: "ORDER_CANCELLED"]]]))

        assertEquals(1, result.removedCount)
        int reasonTotal = (result.pendingCount as int) + (result.preWindowSuppressedCount as int) +
                (result.cancelledRefundSuppressedCount as int) + (result.siblingReturnSuppressedCount as int) +
                (result.cancelledItemSuppressedCount as int)
        assertEquals(result.removedCount, reasonTotal,
                "every removed row must be reported under exactly one reason; note said: ${result.auditNote}")
    }

    // --- CANCELLED-ITEM SUPPRESSION (2026-08-21): a refund whose lines never shipped cannot be a
    // return. Measured 22/25 on unmatched refunds and 0/8 on matched ones.

    @Test
    void suppressesAMissingInOmsRefundWhoseLineWasNeverShipped() {
        File diff = writeDiffDocument([missingInOmsRefundWithFulfilment("955076870275", OLD, Boolean.FALSE)])

        Map result = verify(diff)

        assertEquals(1, result.cancelledItemSuppressedCount)
        assertEquals(1, result.removedCount)
        assertTrue((result.auditNote as String).contains("cancelled-item refund"))
        assertEquals([], (List) parseDocument(diff).differences)
    }

    @Test
    void keepsAMissingInOmsRefundWhoseLineWasShipped() {
        File diff = writeDiffDocument([missingInOmsRefundWithFulfilment("955071692931", OLD, Boolean.TRUE)])

        Map result = verify(diff)

        assertEquals(0, result.cancelledItemSuppressedCount)
        assertEquals(0, result.removedCount)
    }

    @Test
    void treatsAnUnknownFulfilmentVerdictAsKeepNotSuppress() {
        // null means the fulfillment view was truncated or unreadable. Suppressing on ignorance is the
        // one direction that hides real differences, so unknown must never collapse into "cancelled".
        File diff = writeDiffDocument([missingInOmsRefundWithFulfilment("955180187779", OLD, null)])

        Map result = verify(diff)

        assertEquals(0, result.cancelledItemSuppressedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["955180187779"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void neverAppliesTheCancelledItemRuleToTheMissingInShopifyDirection() {
        // Direction gate, same as every other rule here: an OMS return with no Shopify event is a
        // different question entirely, and the field does not even exist on that side's rows.
        File diff = writeDiffDocument([missingInShopifyRow("26949222531", OLD)])

        Map result = verify(diff)

        assertEquals(0, result.cancelledItemSuppressedCount)
        assertEquals(["26949222531"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void countsCancelledItemAndSupersededSuppressionsSeparately() {
        File diff = writeDiffDocument([
                missingInOmsRefundWithFulfilment("955076870275", OLD, Boolean.FALSE, "8001"),
                missingInOmsRowWithCancellationField("27051229315", OLD, null, "RETURN", "8002")])

        Map result = verifyWithOmsExtract(diff, writeOmsExtract(["8002"]))

        assertEquals(1, result.cancelledItemSuppressedCount)
        assertEquals(1, result.siblingReturnSuppressedCount)
        assertEquals(2, result.removedCount)
    }

    // --- ORDER + LINE PAIRING (DAR-BE-085, DAR-BE-086) -------------------------------------------
    // Fixtures are the gorjana records probed live 2026-10-19.

    private static Map lineRow(String id, long createdAtMillis, String type, String orderId, String lineIds,
                               Boolean orderReadable = null) {
        Map data = [refundOrReturnId: id, refundOrReturnType: type, orderId: orderId,
                    createdAt: isoInstant(createdAtMillis), orderCancelledAt: null, lineIds: lineIds]
        if (orderReadable != null) data.orderReadable = orderReadable
        return [diffType : "MISSING_IN_FILE_2", primaryId: id, presentIn: SHOPIFY_LABEL, missingIn: OMS_LABEL,
                data     : JsonOutput.toJson(data),
                message  : "Present in ${SHOPIFY_LABEL}, missing in ${OMS_LABEL}".toString()]
    }

    private static Map omsLine(String returnId, String lineId, boolean shopifyKeyed, long entryMillis, String seq = "01") {
        return [returnId: returnId, returnItemSeqId: seq, lineId: lineId, returnStatusId: "RETURN_COMPLETED",
                returnExternalId: shopifyKeyed ? "26947223683" : "WARRANTY-8f0fa38a-REFUND",
                returnChannelEnumId: shopifyKeyed ? "AFTSHIP_RTN_CHANNEL" : "AFTSHP_OL_WTY",
                entryDate: isoInstant(entryMillis), shopifyKeyed: shopifyKeyed]
    }

    private List<List<String>> lineLookupCalls = []

    private Closure linesLookup(Map<String, List<Map>> linesByOrder, boolean ok = true) {
        return { List<String> ids ->
            lineLookupCalls.add(ids)
            ok ? [ok: true, returnLinesByExternalId: ids.collectEntries { [(it): linesByOrder[it] ?: []] }, errors: []] :
                    [ok: false, returnLinesByExternalId: [:], errors: ["OMS return-lines lookup failed [THROTTLED]"]]
        }
    }

    private Map verifyWithLines(File file, Closure returnLinesLookup) {
        return ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : file,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : NOW,
                returnLinesLookup: returnLinesLookup,
        ])
    }

    @Test
    void aWarrantyRefundPairsWithTheUnkeyedOmsReturnOnItsLine() {
        // M1019398: Shopify refund 1113004081283 on line 16502340714627; OMS warranty return M240616 on
        // the same line, keyed WARRANTY-<uuid>, entered three weeks BEFORE the refund.
        File diff = writeDiffDocument([lineRow("1113004081283", OLD, "REFUND", "7187329777795", "16502340714627")])

        Map result = verifyWithLines(diff, linesLookup(["7187329777795": [
                omsLine("M240616", "16502340714627", false, OLD - 19L * 86_400_000L)]]))

        assertEquals(1, result.linePairedCount)
        assertEquals(1, result.removedCount)
        assertTrue((result.auditNote as String).contains("same order line"), result.auditNote as String)
        assertEquals([], (List) parseDocument(diff).differences)
    }

    /**
     * OC185 (S20 F12): one HotWax return line accounts for one Shopify event. Rebuilt pairing runs first and spends lines;
     * Pass 1.6 starts from those, so a line already spent cannot absorb a second event.
     */
    @Test
    void aReturnLineRebuiltPairingAlreadySpentDoesNotPairASecondEvent() {
        File diff = writeDiffDocument([lineRow("1113004081283", OLD, "REFUND", "7187329777795", "16502340714627")])

        Map result = ReturnPresenceVerificationSupport.verifyReturnPresenceForRun([
                diffFile         : diff,
                file1Label       : SHOPIFY_LABEL,
                file2Label       : OMS_LABEL,
                omsSideLabel     : OMS_LABEL,
                shopifySideLabel : SHOPIFY_LABEL,
                nowMillis        : NOW,
                returnLinesLookup: linesLookup(["7187329777795": [omsLine("M240616", "16502340714627", false, OLD - 19L * 86_400_000L)]]),
                spentReturnLines : ["M240616|01"],
        ])

        assertEquals(0, result.linePairedCount)
        assertEquals(["1113004081283"], ((List) parseDocument(diff).differences).collect { it.primaryId })
    }

    @Test
    void aRefundDoesNotPairWithAShopifyKeyedOmsReturnOnTheSameLine() {
        // That OMS return carries a numeric Shopify id, so the id join already accounted for it against
        // ITS refund. This refund is a second one and must stay visible.
        File diff = writeDiffDocument([lineRow("1113004081283", OLD, "REFUND", "7187329777795", "16502340714627")])

        Map result = verifyWithLines(diff, linesLookup(["7187329777795": [
                omsLine("M202525", "16502340714627", true, OLD)]]))

        assertEquals(0, result.linePairedCount)
        assertEquals(1, ((List) parseDocument(diff).differences).size())
    }

    @Test
    void aRebuiltReturnOnAnOrderOmsBookedNothingForStaysReportedMissing() {
        // THE FALSE NEGATIVE: 6872256348291 (created 2026-06-14) had a return on 2026-10-16 that Shopify
        // would only show through its event; OMS M528328 has no return items. It must reach the report.
        File diff = writeDiffDocument([lineRow("301523693011075", OLD, "RETURN", "6872256348291", "15542749593731", false)])

        Map result = verifyWithLines(diff, linesLookup(["6872256348291": []]))

        assertEquals(0, result.linePairedCount)
        assertEquals(0, result.removedCount)
        assertEquals(["301523693011075"], ((List<Map>) parseDocument(diff).differences)*.primaryId)
        assertEquals([["6872256348291"]], lineLookupCalls)
    }

    @Test
    void aRebuiltReturnPairsWithAnyRecentOmsReturnOnItsLineButNotAnAncientOne() {
        File diff = writeDiffDocument([
                lineRow("901", OLD, "RETURN", "6000000000001", "11", false),
                lineRow("902", OLD, "RETURN", "6000000000002", "22", false),
        ])

        Map result = verifyWithLines(diff, linesLookup([
                // Keyed or not does not matter here: the rebuilt row has no id to have matched it by.
                "6000000000001": [omsLine("M1", "11", true, OLD + 40L * 60_000L)],
                // Entered 90 days before the event: an earlier return cycle on the same line, not this one.
                "6000000000002": [omsLine("M2", "22", false, OLD - 90L * 86_400_000L)],
        ]))

        assertEquals(1, result.linePairedCount)
        assertEquals(["902"], ((List<Map>) parseDocument(diff).differences)*.primaryId)
    }

    @Test
    void oneOmsReturnLineAccountsForOneShopifyEventOnly() {
        File diff = writeDiffDocument([
                lineRow("1001", OLD, "REFUND", "7187329777795", "16502340714627"),
                lineRow("1002", OLD + 60_000L, "REFUND", "7187329777795", "16502340714627"),
        ])

        Map result = verifyWithLines(diff, linesLookup(["7187329777795": [
                omsLine("M240616", "16502340714627", false, OLD)]]))

        assertEquals(1, result.linePairedCount, "the older refund takes the only OMS line")
        assertEquals(["1002"], ((List<Map>) parseDocument(diff).differences)*.primaryId)
    }

    @Test
    void anEventIsPairedOnlyWhenEveryLineItTouchedIsCovered() {
        File diff = writeDiffDocument([lineRow("1101", OLD, "REFUND", "7187329777795", "16502340681859,16502340714627")])

        Map result = verifyWithLines(diff, linesLookup(["7187329777795": [
                omsLine("M240616", "16502340714627", false, OLD)]]))

        assertEquals(0, result.linePairedCount, "half a refund accounted for is not a match")
    }

    @Test
    void aFailedLineLookupPairsNothingAndSaysSo() {
        File diff = writeDiffDocument([lineRow("1113004081283", OLD, "REFUND", "7187329777795", "16502340714627")])

        Map result = verifyWithLines(diff, linesLookup([:], false))

        assertEquals(0, result.linePairedCount)
        assertEquals(1, ((List) parseDocument(diff).differences).size())
        assertFalse(((List) result.warnings).any { it.toString().contains("THROTTLED") }, "${result.warnings}")
        assertTrue(((List) result.warnings).any { it.toString().contains("Order-line pairing lookup did not complete") }, "${result.warnings}")
        assertTrue(((List) result.failureDetails).any { it.toString().contains("THROTTLED") }, "${result.failureDetails}")
        assertEquals(2, lineLookupCalls.size(), "asked once more before it is left unchecked")
        assertEquals(["The return presence check could not look up 1 order(s) in HotWax OMS."], result.unchecked)
    }

    @Test
    void aReadableReturnRowIsNeverLinePairedAndNeverLookedUp() {
        // An ordinary RETURN row has a real Shopify return id; line pairing is reserved for rows that
        // cannot have one.
        File diff = writeDiffDocument([lineRow("38121701507", OLD, "RETURN", "6872256348291", "15542749593731")])

        Map result = verifyWithLines(diff, linesLookup(["6872256348291": [omsLine("M9", "15542749593731", false, OLD)]]))

        assertEquals(0, result.linePairedCount)
        assertEquals([], lineLookupCalls)
    }

    @Test
    void aRowAnotherRuleAlreadyRemovedIsNotLookedUpForPairing() {
        File diff = writeDiffDocument([lineRow("1201", RECENT, "REFUND", "7187329777795", "16502340714627")])

        Map result = verifyWithLines(diff, linesLookup(["7187329777795": [omsLine("M240616", "16502340714627", false, OLD)]]))

        assertEquals(1, result.pendingCount)
        assertEquals(0, result.linePairedCount)
        assertEquals([], lineLookupCalls, "a pending row needs no second reason, and no HTTP call")
        assertEquals(result.removedCount, (result.pendingCount as int) + (result.linePairedCount as int))
    }
}
