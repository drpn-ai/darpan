package darpan.facade.reconciliation

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * Audit 2026-06-11 #21 — locks the server-side diff classifier to the darpan-ui behaviour it replaces
 * (ReconciliationRunResultPage.vue + reconciliationDisplay.ts). Each expectation below is hand-derived
 * from the UI helpers; if the UI logic changes, re-check parity here and in the run-result page.
 */
class DiffDetailClassifierTests {

    private static final String F1 = "System A"
    private static final String F2 = "System B"

    /** DAR-BE-413: a document's rows through the one pass the result page reads them with, in document order. */
    private static Map pageOf(Map document, String file1Label, String file2Label, List<String> buckets, String ruleKey,
                              String search, int pageIndex, int pageSize, boolean includeFacets, String conclusionCode = null,
                              List rules = null) {
        DiffDetailClassifier.DifferencesPass pass = new DiffDetailClassifier.DifferencesPass(file1Label, file2Label, buckets, ruleKey,
                search, pageIndex, pageSize, includeFacets, conclusionCode)
        ((List<Map>) document.differences ?: []).each { Map row -> pass.accept(row) }
        return pass.page(rules)
    }

    private static Map summaryOf(Map document, String file1Label, String file2Label) {
        DiffDetailClassifier.DifferencesPass pass = new DiffDetailClassifier.DifferencesPass(file1Label, file2Label, null, null, null, 0, 1, false)
        ((List<Map>) document.differences ?: []).each { Map row -> pass.accept(row) }
        return pass.effectiveSummary((Map) document.summary)
    }

    // --- DAR-BE-427: expected rows never count ---

    private static Map missing(String id, String missingIn, Map conclusion) {
        return [diffType: "missing", primaryId: id, missingIn: missingIn, presentIn: missingIn == F2 ? F1 : F2] +
                (conclusion ? [conclusion: conclusion] : [:])
    }

    private static Map expectedDocument() {
        return [differences: [missing("O1", F2, [code: "CONC_PLACED_LAST_DAY", expected: true, counted: false]),
                              missing("O2", F2, [code: "CONC_NEVER_REACHED", expected: false]),
                              missing("O3", F1, [code: "CONC_PLACED_LAST_DAY", expected: true, counted: false])]]
    }

    /** Aditi 2026-12-09: an expected row stays in the result, visible as expected, and counts in none of the page's numbers. */
    @Test
    void anExpectedRowIsListedButCountsInNoFacet() {
        DiffDetailClassifier.DifferencesPass pass = new DiffDetailClassifier.DifferencesPass(F1, F2, null, null, null, 0, 50, true)
        ((List<Map>) expectedDocument().differences).each { pass.accept(it) }
        Map page = pass.page()
        assertEquals(3, ((List) page.differences).size(), "with no expected filter every row is listed, as before")
        assertEquals(1, page.totalDifferences)
        assertEquals(1, page.bucketCounts['file-2'])
        assertEquals(0, page.bucketCounts['file-1'])
        assertEquals([open: 1, acknowledged: 0, all: 1], page.stateCounts)
        assertEquals(2, page.expectedCount)
        assertEquals([true, false, true], page.differences.collect { it.expected })
        assertEquals(1, pass.effectiveSummary([:]).totalDifferences, "the fallback total counts only what counts")
    }

    @Test
    void theExpectedFilterListsEitherTheRowsThatCountOrTheExpectedOnes() {
        Closure<List> ids = { String mode ->
            DiffDetailClassifier.DifferencesPass pass = new DiffDetailClassifier.DifferencesPass(F1, F2, null, null, null, 0, 50, true)
                    .withExpected(mode)
            ((List<Map>) expectedDocument().differences).each { pass.accept(it) }
            Map page = pass.page()
            assertEquals(2, page.expectedCount, "the facets never shrink with the filter")
            ((List<Map>) page.differences)*.recordId
        }
        assertEquals(["O2"], ids("exclude"))
        assertEquals(["O1", "O3"], ids("only"))
        assertEquals(["O1", "O2", "O3"], ids(null))
    }

    @Test
    void aDocumentWrittenBeforeExpectedRowsStoppedCountingCountsThemAsItsStoredCountsDo() {
        // no `counted` flag: its run counted the expected row, and its page agrees with its stored counts
        DiffDetailClassifier.DifferencesPass pass = new DiffDetailClassifier.DifferencesPass(F1, F2, null, null, null, 0, 50, true)
        pass.accept(missing("O1", F2, [code: "CONC_PLACED_LAST_DAY", expected: true]))
        assertEquals(1, pass.page().totalDifferences)
        assertEquals(0, pass.page().expectedCount)
    }

    // --- normalize helpers ---

    /**
     * DAR-BE-120 (gorjana R12 F-100684, 2026-10-23): on a run whose two sides are the same system (NetSuite claims vs
     * NetSuite memos) both labels read "NetSuite SuiteQL", so a label cannot tell the sides apart; the compare's own diff
     * type does. Before, every such row read as missing from side 1 and no side-2 conclusion could apply.
     */
    @Test
    void theDiffTypeTellsTheSidesApartWhenBothSidesShareALabel() {
        Map row = [diffType: "MISSING_IN_FILE_2", presentIn: "NetSuite SuiteQL", missingIn: "NetSuite SuiteQL"]
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket(row, "NetSuite SuiteQL", "NetSuite SuiteQL"))
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket(row + [diffType: "MISSING_IN_FILE_1"], "NetSuite SuiteQL", "NetSuite SuiteQL"))
    }

    @Test
    void normalizeTextTrimsStringsAndDropsNonStrings() {
        assertEquals("hello", DiffDetailClassifier.normalizeText("  hello  "))
        assertEquals("", DiffDetailClassifier.normalizeText(42))
        assertEquals("", DiffDetailClassifier.normalizeText(null))
    }

    @Test
    void normalizeTokenLowercasesAndCollapsesSeparators() {
        assertEquals("system_a", DiffDetailClassifier.normalizeToken(" System A "))
        assertEquals("missing_in_system_b", DiffDetailClassifier.normalizeToken("Missing in System-B!!"))
        assertEquals("", DiffDetailClassifier.normalizeToken("***"))
    }

    // --- bucket classification ---

    @Test
    void missingInLabelMapsToBuckets() {
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket([missingIn: "System A"], F1, F2))
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket([missingIn: "System B"], F1, F2))
    }

    @Test
    void presentInLabelMapsToOppositeBucket() {
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket([presentIn: "System A"], F1, F2))
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket([presentIn: "System B"], F1, F2))
    }

    @Test
    void missingInTypeTokenMapsToBucket() {
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket([type: "missing_in_system_b"], F1, F2))
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket([diffType: "MISSING_IN_System_A"], F1, F2))
    }

    /**
     * S99-063: the run page's bucket and the verify passes' side (DiffDocumentStreamSupport.missingSide) are one reading
     * wherever missingSide names a side; the classifier only adds a display fallback where missingSide declines to guess.
     */
    @Test
    void theBucketAgreesWithTheVerifyPassesSideWheneverThatSideIsKnown() {
        List<Map> rows = [
                [diffType: "MISSING_IN_FILE_1"], [diffType: "MISSING_IN_FILE_2", missingIn: F1],
                [missingIn: F1], [missingIn: F2], [missingIn: F2, presentIn: F2],
                [type: "missing_in_system_a", missingIn: "elsewhere"], [type: "missing_in_system_b", missingIn: "elsewhere"],
                // the type names side 1 exactly while missingIn names side 2: the type's label wins, as in missingSide
                [type: "missing_in_system_a", missingIn: F2],
        ]
        rows.each { Map row ->
            String side = DiffDocumentStreamSupport.missingSide(row, F1, F2)
            assertEquals(side == DiffDocumentStreamSupport.FILE_1 ? "file-1" : "file-2",
                    DiffDetailClassifier.resolveDiffBucket(row, F1, F2), row.toString())
        }
    }

    /** S99-063: one label the start of the other ("OMS" / "OMS API"): a missing_in_oms_api type is side 2, not side 1. */
    @Test
    void aTypeNamingTheLongerLabelIsThatSideEvenWhenTheOtherLabelIsItsPrefix() {
        Map row = [type: "missing_in_oms_api", missingIn: "somewhere"]
        assertEquals(DiffDocumentStreamSupport.FILE_2, DiffDocumentStreamSupport.missingSide(row, "OMS", "OMS API"))
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket(row, "OMS", "OMS API"))
    }

    /** S99-063: where missingSide gives no side, the run page still places the row for display, as it always did. */
    @Test
    void theDisplayFallbackStillPlacesRowsTheVerifyPassesLeaveUnsided() {
        String shared = "NetSuite SuiteQL"
        // two sides share a label: missingIn and a label type read as side 1, presentIn as the other side
        assertNull(DiffDocumentStreamSupport.missingSide([missingIn: shared], shared, shared))
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket([missingIn: shared], shared, shared))
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket([type: "missing_in_netsuite_suiteql"], shared, shared))
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket([presentIn: shared], shared, shared))
        // no missingIn: a type naming a label inside a longer token, or presentIn alone
        assertNull(DiffDocumentStreamSupport.missingSide([type: "missing_in_system_b_records"], F1, F2))
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket([type: "missing_in_system_b_records"], F1, F2))
        assertEquals("file-1", DiffDetailClassifier.resolveDiffBucket([presentIn: F2], F1, F2))
        // one label blank: missingIn still matches the other
        assertNull(DiffDocumentStreamSupport.missingSide([missingIn: F2], "", F2))
        assertEquals("file-2", DiffDetailClassifier.resolveDiffBucket([missingIn: F2], "", F2))
        // nothing matches: the rule bucket
        assertEquals("rule", DiffDetailClassifier.resolveDiffBucket([missingIn: "elsewhere"], F1, F2))
    }

    @Test
    void nonMissingRecordsAreRuleBucket() {
        assertFalse(DiffDetailClassifier.isMissingDiffRecord([diffType: "VALUE_MISMATCH"]))
        assertEquals("rule", DiffDetailClassifier.resolveDiffBucket([diffType: "VALUE_MISMATCH", ruleId: "rule_1"], F1, F2))
    }

    // --- record id resolution ---

    @Test
    void recordIdPrefersIdThenPrimaryIdThenData() {
        assertEquals("X1", DiffDetailClassifier.resolveDiffRecordId([id: "X1", primaryId: "P1"], 0))
        assertEquals("P1", DiffDetailClassifier.resolveDiffRecordId([primaryId: "P1"], 0))
        assertEquals("CID", DiffDetailClassifier.resolveDiffRecordId([data: [compare_id: "CID"]], 0))
        assertEquals("row-3", DiffDetailClassifier.resolveDiffRecordId([:], 2))
        // classifyRow parses string data before id resolution (mirrors normalizeDiffDetailRows).
        assertEquals("JID", DiffDetailClassifier.classifyRow(
                [diffType: "VALUE_MISMATCH", ruleId: "rule_1", data: '{"recordId":"JID"}'], 0, F1, F2).recordId)
    }

    // --- rule descriptors / labels ---

    @Test
    void ruleDescriptorForBaseBucket() {
        Map descriptor = DiffDetailClassifier.resolveRuleDescriptor([missingIn: "System A"], "file-1", 0)
        assertEquals(DiffDetailClassifier.BASE_RULE_FILTER_KEY, descriptor.ruleFilterKey)
        assertEquals("Base comparison", descriptor.ruleLabel)
    }

    @Test
    void ruleDescriptorForRuleBucketUsesRuleIdAndDetail() {
        Map descriptor = DiffDetailClassifier.resolveRuleDescriptor([ruleId: "rule_2", field: "price"], "rule", 0)
        assertEquals("rule_2", descriptor.ruleFilterKey)
        assertEquals("rule_2", descriptor.ruleId)
        assertEquals("price", descriptor.ruleLabel)
    }

    @Test
    void fieldRuleLabelNamesBothSystems() {
        // DAR-BE-155: a field rule reads both ways, each side with its system.
        Map row = DiffDetailClassifier.classifyRow(
                [diffType: "FIELD_MISMATCH", ruleId: "100160", field: "isCompleted = isFulfilled"], 0, "HotWax", "Shopify")
        assertEquals("HotWax isCompleted = Shopify isFulfilled", row.ruleLabel)
    }

    @Test
    void ruleOptionLabelDerivation() {
        assertEquals("Rule 2", DiffDetailClassifier.resolveRuleOptionLabel("rule_2", 5))
        assertEquals("Rule 4", DiffDetailClassifier.resolveRuleOptionLabel("step-04", 9))
        assertEquals("Rule 7", DiffDetailClassifier.resolveRuleOptionLabel("anything", 7))
    }

    @Test
    void humanizeRuleIdentifierTitleCases() {
        assertEquals("Discount Check", DiffDetailClassifier.humanizeRuleIdentifier("discount_check"))
        assertEquals("Rule difference", DiffDetailClassifier.humanizeRuleIdentifier(""))
    }

    // --- facets ---

    @Test
    void bucketCountsAndRuleOptions() {
        Map document = [differences: [
                [missingIn: "System A"],
                [diffType: "VALUE_MISMATCH", ruleId: "rule_2", field: "price"],
                [diffType: "VALUE_MISMATCH", ruleId: "rule_2", field: "qty"],
                [diffType: "VALUE_MISMATCH", ruleId: "discount_check", field: "total"],
        ]]
        Map page = pageOf(document, F1, F2, null, "all", null, 0, 50, true)

        Map counts = (Map) page.bucketCounts
        assertEquals(1, counts.get("file-1"))
        assertEquals(0, counts.get("file-2"))
        assertEquals(3, counts.get("rule"))

        List<Map> options = (List<Map>) page.ruleOptions
        assertEquals(3, options.size())
        assertEquals(DiffDetailClassifier.BASE_RULE_FILTER_KEY, options[0].key)
        assertEquals("Rule 0", options[0].label)
        assertEquals(1, options[0].count)
        assertEquals("rule_2", options[1].key)
        assertEquals("Rule 2", options[1].label)
        assertEquals(2, options[1].count)
        assertEquals("price", options[1].detail)
        assertEquals("discount_check", options[2].key)
        assertEquals(1, options[2].count)
    }

    // DAR-BE-299: the picker shows a named rule by its name alone, matched by ruleId or by the DRL rule name its
    // stored logic declares (a rule saved before it had an id); an unnamed rule stays "Rule N" over its formula.
    @Test
    void ruleOptionsShowTheRuleNameOverTheFormula() {
        Map document = [differences: [
                [diffType: "VALUE_MISMATCH", ruleId: "RULE_3", field: "itemQuantity = itemQuantity"],
                [diffType: "VALUE_MISMATCH", ruleId: "FIELD_COMPARISON_1", field: "isFulfilled = isCompleted"],
                [diffType: "VALUE_MISMATCH", ruleId: "RULE_4", field: "total = total"],
        ]]
        List rules = [
                [ruleId: "RULE_3", ruleName: "Quantity Sync"],
                [ruleId: "100231", ruleName: "Fulfillment Sync", ruleLogic: 'rule "FIELD_COMPARISON_1"\nwhen\nthen\nend'],
                [ruleId: "RULE_4", ruleName: "  "],
        ]

        List<Map> options = (List<Map>) pageOf(document, F1, F2, null, "all", null, 0, 50, true, null, rules).ruleOptions

        assertEquals(["Quantity Sync", "Fulfillment Sync", "Rule 4"], options*.label)
        assertEquals(["", "", "${F1} total = ${F2} total".toString()], options*.detail)
    }

    // --- effective summary ---

    @Test
    void effectiveSummaryFallsBackToComputedMissingCounts() {
        Map document = [differences: [
                [missingIn: "System A"],
                [missingIn: "System B"],
                [missingIn: "System B"],
                [diffType: "VALUE_MISMATCH", ruleId: "rule_1"],
        ]]
        Map summary = summaryOf(document, F1, F2)
        // missing-from-A -> onlyInFile2; missing-from-B -> onlyInFile1
        assertEquals(2, summary.onlyInFile1Count)
        assertEquals(1, summary.onlyInFile2Count)
        assertEquals(4, summary.totalDifferences)
    }

    @Test
    void effectiveSummaryPrefersFileSummary() {
        Map document = [
                summary    : [totalDifferences: 99, onlyInFile1Count: 7, onlyInFile2Count: 3, ruleDifferenceCount: 12],
                differences: [[missingIn: "System A"]],
        ]
        Map summary = summaryOf(document, F1, F2)
        assertEquals(99, summary.totalDifferences)
        assertEquals(7, summary.onlyInFile1Count)
        assertEquals(3, summary.onlyInFile2Count)
        assertEquals(12, summary.ruleDifferenceCount)
    }

    // --- paging + filtering ---

    @Test
    void pagingSlicesAndReportsTotals() {
        List differences = (0..<12).collect { int i -> [id: "ID-${i}".toString(), diffType: "VALUE_MISMATCH", ruleId: "rule_1"] }
        Map document = [differences: differences]

        Map page0 = pageOf(document, F1, F2, null, "all", null, 0, 5, true)
        assertEquals(12, page0.totalDifferences)
        assertEquals(12, page0.totalFiltered)
        assertEquals(3, page0.pageCount)
        assertEquals(5, ((List) page0.differences).size())
        assertEquals("ID-0", ((List) page0.differences)[0].recordId)

        Map page2 = pageOf(document, F1, F2, null, "all", null, 2, 5, false)
        assertEquals(2, ((List) page2.differences).size())
        assertEquals("ID-10", ((List) page2.differences)[0].recordId)
        assertFalse(page2.containsKey("bucketCounts"))
    }

    @Test
    void pagingClampsOutOfRangeIndex() {
        Map document = [differences: [[id: "A", diffType: "X", ruleId: "rule_1"], [id: "B", diffType: "X", ruleId: "rule_1"]]]
        Map page = pageOf(document, F1, F2, null, "all", null, 99, 5, false)
        assertEquals(0, page.pageIndex)
        assertEquals(2, ((List) page.differences).size())
    }

    @Test
    void bucketAndRuleAndSearchFiltersNarrowTheFilteredSet() {
        Map document = [differences: [
                [id: "M1", missingIn: "System A"],
                [id: "R1", diffType: "VALUE_MISMATCH", ruleId: "rule_2"],
                [id: "R2", diffType: "VALUE_MISMATCH", ruleId: "rule_2"],
                [id: "R3", diffType: "VALUE_MISMATCH", ruleId: "rule_3"],
        ]]

        Map ruleOnly = pageOf(document, F1, F2, ["rule"], "all", null, 0, 50, false)
        assertEquals(3, ruleOnly.totalFiltered)
        assertEquals(4, ruleOnly.totalDifferences)

        Map rule2 = pageOf(document, F1, F2, null, "rule_2", null, 0, 50, false)
        assertEquals(2, rule2.totalFiltered)

        Map searched = pageOf(document, F1, F2, null, "all", "r1", 0, 50, false)
        assertEquals(1, searched.totalFiltered)
        assertEquals("R1", ((List) searched.differences)[0].recordId)
    }

    @Test
    void pageRowsCarryClassificationAndRawRecord() {
        Map document = [differences: [[id: "R1", diffType: "VALUE_MISMATCH", ruleId: "rule_2", field: "price", data: '{"x":1}']]]
        Map page = pageOf(document, F1, F2, null, "all", null, 0, 50, true)
        Map row = ((List) page.differences)[0]
        assertEquals("rule", row.bucket)
        assertEquals("rule_2", row.ruleFilterKey)
        assertEquals("R1", row.recordId)
        assertTrue(row.containsKey("record"))
        assertEquals('{"x":1}', ((Map) row.record).get("data"))
    }

    // DAR-UI-044: conclusion filter and facet. Facets ignore the conclusion filter, so every tile keeps
    // its whole-document count while one of them is selected.
    @Test
    void conclusionFilterAndFacet() {
        Map document = [differences: [
                [primaryId: "1", missingIn: F2, presentIn: F1, conclusion: [code: "A"]],
                [primaryId: "2", missingIn: F2, presentIn: F1, conclusion: [code: "B"]],
                [primaryId: "3", missingIn: F2, presentIn: F1, conclusion: [code: "A"]]]]
        Map page = pageOf(document, F1, F2, null, "all", null, 0, 50, true, "A")
        assertEquals(["1", "3"], ((List<Map>) page.differences)*.recordId)
        // DAR-OPS-029 S99-081: the conclusion-count facet had no reader and is no longer served.
        assertFalse(page.containsKey("conclusionCounts"))
        assertEquals("A", ((List<Map>) page.differences)[0].conclusionCode)
    }

    @Test
    void legacyRowsHaveNoConclusionAndAnEmptyFacet() {
        Map document = [differences: [[primaryId: "1", missingIn: F2, presentIn: F1]]]
        Map page = pageOf(document, F1, F2, null, "all", null, 0, 50, true, null)
        assertFalse(page.containsKey("conclusionCounts"))
        assertNull(((List<Map>) page.differences)[0].conclusionCode)
    }

    @Test
    void theEffectiveSummaryCarriesTheConclusions() {
        Map conclusions = [enabled: true, counts: [[code: "A", label: "A", count: 1]]]
        Map summary = summaryOf(
                [summary: [totalDifferences: 1, conclusions: conclusions], differences: []], F1, F2)
        assertEquals(conclusions, summary.conclusions)
        assertFalse(summaryOf([summary: [:], differences: []], F1, F2).containsKey("conclusions"),
                "a legacy document must not gain an empty conclusions block")
    }

    @Test
    void aDuplicateRowIsItsOwnBucketNotAMissingRecordOrARule() {
        // DAR-BE-063: presentIn is set on a duplicate row, which isMissingDiffRecord alone would read as
        // "missing from the other side". DAR-OPS-029 S20 (OC52): nor is it a rule row; the compare counts it in
        // duplicateDifferenceCount, so the page files it under its own bucket. Still one filter option per side.
        Map row = [type: "DUPLICATE_IN_FILE_2", id: "K2", presentIn: F2, missingIn: "", message: "Duplicated in System B"]
        assertEquals("duplicate", DiffDetailClassifier.resolveDiffBucket(row, F1, F2))
        Map a = DiffDetailClassifier.classifyRow(row, 0, F1, F2)
        Map b = DiffDetailClassifier.classifyRow(row + [id: "K9"], 7, F1, F2)
        assertEquals(a.ruleFilterKey, b.ruleFilterKey, "every duplicate row on a side is one filter option")
        assertEquals("duplicate_in_file_2", a.ruleFilterKey)
        assertEquals("duplicate", DiffDetailClassifier.resolveDiffBucket(
                [diffType: "DUPLICATE_IN_FILE_1_PAIRED", primaryId: "K3", presentIn: F2, missingIn: ""], F1, F2),
                "a duplicate's partner row (D5) is a duplicate too")
    }

    /**
     * DAR-OPS-029 S20 (OC52, S01a's rule): the three facets are disjoint and every row sits in exactly one, so the rule
     * facet equals the compare's ruleDifferenceCount, the duplicate facet its duplicateDifferenceCount, and the
     * missing facets its missingObjectDifferenceCount.
     */
    @Test
    void everyRowSitsInExactlyOneBucketAndTheBucketsMatchTheSummary() {
        Map document = [
                summary    : [missingObjectDifferenceCount: 2, duplicateDifferenceCount: 3, ruleDifferenceCount: 2, totalDifferences: 7],
                differences: [
                        [diffType: "MISSING_IN_FILE_1", primaryId: "M1", missingIn: F1, presentIn: F2],
                        [diffType: "MISSING_IN_FILE_2", primaryId: "M2", missingIn: F2, presentIn: F1],
                        [diffType: "DUPLICATE_IN_FILE_1", primaryId: "D1", presentIn: F1, missingIn: ""],
                        [diffType: "DUPLICATE_IN_FILE_1", primaryId: "D1", presentIn: F1, missingIn: ""],
                        [diffType: "DUPLICATE_IN_FILE_1_PAIRED", primaryId: "D1", presentIn: F2, missingIn: ""],
                        [diffType: "VALUE_MISMATCH", primaryId: "R1", ruleId: "rule_1", field: "qty"],
                        [diffType: "VALUE_MISMATCH", primaryId: "R2", ruleId: "rule_1", field: "qty"],
                ]]
        Map page = pageOf(document, F1, F2, null, "all", null, 0, 50, true)
        Map counts = (Map) page.bucketCounts
        Map summary = (Map) document.summary
        assertEquals(DiffDetailClassifier.BUCKET_ORDER, counts.keySet() as List)
        assertEquals(summary.missingObjectDifferenceCount, counts.get("file-1") + counts.get("file-2"))
        assertEquals(summary.duplicateDifferenceCount, counts.get("duplicate"))
        assertEquals(summary.ruleDifferenceCount, counts.get("rule"))
        assertEquals(summary.totalDifferences, counts.values().sum())
        assertEquals(7, page.totalFiltered, "an empty bucket request still lists every row")
        assertEquals(3, pageOf(document, F1, F2, ["duplicate"], "all", null, 0, 50, false).totalFiltered)
        assertEquals(2, pageOf(document, F1, F2, ["rule", "duplicate"], "rule_1", null, 0, 50, false).totalFiltered)
    }

    /**
     * DAR-OPS-029 S20: a document whose summary carries no side counts gets them from its rows. A duplicate row carries
     * presentIn, and the missing-side read alone counted it as a record only that side holds.
     */
    @Test
    void theFallbackSideCountsLeaveDuplicateRowsOut() {
        Map document = [summary: [:], differences: [
                [diffType: "MISSING_IN_FILE_1", primaryId: "M1", missingIn: F1, presentIn: F2],
                [diffType: "DUPLICATE_IN_FILE_2", primaryId: "D2", presentIn: F2, missingIn: ""],
                [diffType: "DUPLICATE_IN_FILE_2_PAIRED", primaryId: "D2", presentIn: F1, missingIn: ""],
        ]]
        Map summary = summaryOf(document, F1, F2)
        assertEquals(0, summary.onlyInFile1Count)
        assertEquals(1, summary.onlyInFile2Count)
    }

    /**
     * Compat until the run result page knows the duplicate bucket (S99 removes it): the page asks for the buckets it
     * knows, and it showed duplicates under "rule". A request naming "rule" but not "duplicate" still lists them, so a
     * page that has not caught up never loses them; one that names neither still hides them, as it always did.
     */
    @Test
    void anOldPageAskingForRuleStillSeesTheDuplicates() {
        Map document = [differences: [
                [diffType: "MISSING_IN_FILE_1", primaryId: "M1", missingIn: F1, presentIn: F2],
                [diffType: "DUPLICATE_IN_FILE_2", primaryId: "D2", presentIn: F2, missingIn: ""],
                [diffType: "VALUE_MISMATCH", primaryId: "R1", ruleId: "rule_1"],
        ]]
        assertEquals(3, pageOf(document, F1, F2, ["file-1", "file-2", "rule"], "all", null, 0, 50, false).totalFiltered)
        assertEquals(2, pageOf(document, F1, F2, ["rule"], "all", null, 0, 50, false).totalFiltered)
        assertEquals(1, pageOf(document, F1, F2, ["file-1"], "all", null, 0, 50, false).totalFiltered)
    }

    @Test
    void theDuplicateClassIsLabelledDuplicatesNotANumberedRule() {
        // Review I2: DUPLICATE_IN_FILE_2 ends in a digit, so it read "Rule 2" beside a real rule also
        // labelled "Rule 2". The class is not a numbered rule.
        assertEquals("Duplicates", DiffDetailClassifier.resolveRuleOptionLabel("DUPLICATE_IN_FILE_2", 3))
        assertEquals("Duplicates", DiffDetailClassifier.resolveRuleOptionLabel("duplicate_in_file_1", 1))
        assertEquals("Rule 2", DiffDetailClassifier.resolveRuleOptionLabel("GORJANA_SNB_AMOUNT", 2), "other rules unchanged")
    }

    /**
     * DAR-BE-450 (Aditi 2026-12-03: "bring back acknowledged, open and all filters"). The records a person acknowledged on
     * the saved run read as acknowledged; the state pills count every row, as the other facets do, and the state filter
     * narrows the page like the bucket and rule filters.
     */
    @Test
    void acknowledgedRecordsAreCountedAndFilteredByState() {
        Map document = [differences: [
                [diffType: "MISSING_IN_FILE_2", primaryId: "EX-3305", missingIn: F2, presentIn: F1],
                [diffType: "MISSING_IN_FILE_2", primaryId: "EX-3306", missingIn: F2, presentIn: F1],
                [diffType: "VALUE_MISMATCH", primaryId: "EX-3307", ruleId: "rule_1"],
        ]]
        Closure<Map> read = { String state ->
            DiffDetailClassifier.DifferencesPass pass = new DiffDetailClassifier.DifferencesPass(F1, F2, null, "all", null, 0, 50, true)
            pass.withAcknowledged(["EX-3306"] as Set<String>, state)
            ((List<Map>) document.differences).each { Map row -> pass.accept(row) }
            return pass.page()
        }

        Map all = read(null)
        assertEquals([open: 2, acknowledged: 1, all: 3], all.stateCounts)
        assertEquals([false, true, false], ((List<Map>) all.differences)*.acknowledged)
        assertEquals(["EX-3305", "EX-3307"], ((List<Map>) read("open").differences)*.recordId)
        assertEquals(["EX-3306"], ((List<Map>) read("acknowledged").differences)*.recordId)
        assertEquals(3, read("all").totalFiltered)
        // The counts do not shrink with the state picked.
        assertEquals([open: 2, acknowledged: 1, all: 3], read("acknowledged").stateCounts)
    }

    @Test
    void aRunWithNoAcknowledgementsReadsEveryRecordOpen() {
        Map document = [differences: [[diffType: "MISSING_IN_FILE_2", primaryId: "M1", missingIn: F2, presentIn: F1]]]
        Map page = pageOf(document, F1, F2, null, "all", null, 0, 50, true)
        assertEquals([open: 1, acknowledged: 0, all: 1], page.stateCounts)
        assertEquals([false], ((List<Map>) page.differences)*.acknowledged)
    }
}
