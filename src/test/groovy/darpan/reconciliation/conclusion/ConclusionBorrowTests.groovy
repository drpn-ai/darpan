package darpan.reconciliation.conclusion

import darpan.facade.reconciliation.RunConclusionStep
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-034 (A6). Borrow in the conclusion session: a row the tree leaves at ROOT takes the cause an open audit finding
 * already gives a record it links to (KnownCause facts), through one generated BORROW rule at salience 0. The tree always
 * wins, a GENERIC or HANDOFF code is never borrowed, the highest rank wins. Aditi 2026-12-08: the row never says it was
 * borrowed; the trail is the conclude step's metadata only. Worked example: Malbon RS_100714, Shopify order 19066945929310
 * links to HotWax 166712, whose open finding F-220008 carries CONC_100572.
 */
class ConclusionBorrowTests {

    @TempDir
    File tempDir

    static final String ROW = "19066945929310"
    static final String ZERO_LABEL = "Order total 0, never sent to NetSuite"

    static Map c(Map m) {
        return [presence: "ANY", keyScope: "FULL", quantifier: "ALL", fieldExpression: null, operator: null,
                conditionValues: [], checkLabel: "check"] + m
    }

    /** RS_100714 before node 40: a refund node that does not match the $0 draft order. */
    static final List<Map> TREE = [
            [sequenceNum: 10, conclusionEnumId: "CONC_REFUNDED", label: "Refunded in Shopify", appliesToBucket: "MISSING_FROM_FILE_2",
             conditions: [c(subject: "FILE_1", fieldExpression: "financialStatus", operator: "IN", conditionValues: ["REFUNDED"],
                            checkLabel: "Refunded")]],
    ].asImmutable()
    /** RS_100714 with node 40 (saved by hand 2026-12-08): total 0 is CONC_100572. */
    static final List<Map> TREE_WITH_40 = (TREE + [
            [sequenceNum: 40, conclusionEnumId: "CONC_100572", label: ZERO_LABEL, appliesToBucket: "MISSING_FROM_FILE_2",
             conditions: [c(subject: "FILE_1", fieldExpression: "totalPrice", operator: "IN", conditionValues: ["0.00"],
                            checkLabel: "Order total")]],
    ]).asImmutable()

    static Map finding(String rowKey = ROW, String totalPrice = "0.00") {
        return [bucket: "MISSING_FROM_FILE_2", rowKey: rowKey,
                sides : [FILE_1: [presence: "KEPT", record: [id: rowKey, totalPrice: totalPrice, financialStatus: "PAID"]],
                         FILE_2: [presence: "ABSENT", record: null]]]
    }

    static Map known(String code, String findingId, String kind = "CAUSE", int rank = 1, String rowKey = ROW, String label = null) {
        return ConclusionTreeSupport.knownCause(rowKey, code, kind, rank, findingId, label ?: "${code} label".toString())
    }

    static List<Map> conclude(List<Map> rules, List<Map> findings, List<Map> knownCauses = []) {
        ConclusionTreeEngine engine = ConclusionTreeEngine.compile(rules)
        try {
            return engine.conclude(findings, null, knownCauses)
        } finally {
            engine.close()
        }
    }

    // ---------------------------------------------------------------- the session

    @Test
    void borrowsKnownCauseWhenTreeLeavesRowAtRoot() {
        Map r = conclude(TREE, [finding()], [known("CONC_100572", "F-220008", "CAUSE", 1, ROW, ZERO_LABEL)])[0]
        assertEquals("CONC_100572", r.code)
        assertEquals(ZERO_LABEL, r.label)
        assertEquals("F-220008", r.borrowedFrom, "the in-memory trail names the finding")

        // Through the run's conclude pass: the row carries the code, the step metadata carries the trail.
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"])])
        Map result = RunConclusionSupport.concludeRun(args(doc, TREE) + [knownCauses: { Collection<String> keys, Map sides ->
            assertEquals([ROW] as Set, keys as Set)
            [(ROW): [known("CONC_100572", "F-220008", "CAUSE", 1, ROW, ZERO_LABEL)]]
        }])
        Map written = rowsOf(doc)[0]
        assertEquals("CONC_100572", written.conclusion.code)
        assertEquals(1, result.counts.CONC_100572)
        Map metrics = RunConclusionStep.stepMetrics(result, [])
        assertEquals([[rowKey: ROW, code: "CONC_100572", findingId: "F-220008"]], metrics.borrows)
        assertEquals([CONC_100572: 1], metrics.borrowCounts)
    }

    @Test
    void treeNodeBeatsBorrow() {
        Map r = conclude(TREE_WITH_40, [finding()], [known("CONC_100600", "F-220009", "CAUSE", 9)])[0]
        assertEquals("CONC_100572", r.code, "node 40 matches: the tree wins")
        assertNull(r.borrowedFrom)
        assertEquals(["CONC_100572"], r.path*.code)
    }

    @Test
    void genericAndHandoffNeverBorrowed() {
        Map r = conclude(TREE, [finding()], [known("CONC_100474", "F-220004", "GENERIC", 5),
                                             known("CONC_R7_REPORTS", "F-220010", "HANDOFF", 6)])[0]
        assertEquals(ConclusionTreeSupport.UNEXPLAINED, r.code, "a catch-all is no reasoning: the row stays Unexplained")
        assertNull(r.borrowedFrom)
    }

    @Test
    void genericOutrankingACauseDoesNotHideTheCause() {
        Map r = conclude(TREE, [finding()], [known("CONC_100474", "F-220004", "GENERIC", 9), known("CONC_100572", "F-220008", "CAUSE", 1)])[0]
        assertEquals("CONC_100572", r.code, "only CAUSE codes compete on rank")
    }

    @Test
    void highestRankKnownCauseWins() {
        List<Map> known = [known("CONC_LOW", "F-1", "CAUSE", 1), known("CONC_HIGH", "F-3", "CAUSE", 3), known("CONC_MID", "F-2", "CAUSE", 2)]
        Map r = conclude(TREE, [finding()], known)[0]
        assertEquals("CONC_HIGH", r.code)
        assertEquals("F-3", r.borrowedFrom)
    }

    /** Ruling 3: newer finding wins; equal times, the higher finding id (by its number: F-10 above F-9). */
    @Test
    void equalTimesTieBreakByFindingId() {
        java.sql.Date day = java.sql.Date.valueOf("2026-12-08")
        List<Map> findings = [[findingId: "F-9", recordKey: "166712", conclusionEnumId: "CONC_NINE", lastSeenDate: day],
                              [findingId: "F-10", recordKey: "166712", conclusionEnumId: "CONC_TEN", lastSeenDate: day],
                              [findingId: "F-8", recordKey: "166712", conclusionEnumId: "CONC_OLD", lastSeenDate: java.sql.Date.valueOf("2026-12-01")]]
        // The read order never matters: every order of the same findings gives the same ranks.
        [findings, findings.reverse(), [findings[2], findings[0], findings[1]]].each { List<Map> given ->
            Map<String, Collection<String>> linked = [(ROW): given*.findingId.reverse()]
            List<Map> known = KnownCauseReader.assemble(linked, given, [:], { String code -> code }).get(ROW)
            assertEquals(["F-10", "F-9", "F-8"], known*.findingId)
            assertEquals([3, 2, 1], known*.rank)
            assertEquals("CONC_TEN", conclude(TREE, [finding()], known)[0].code)
        }
    }

    @Test
    void aKnownCauseOnlyReachesItsOwnRow() {
        List<Map> results = conclude(TREE, [finding(ROW), finding("19066945929999")], [known("CONC_100572", "F-220008")])
        assertEquals(["CONC_100572", ConclusionTreeSupport.UNEXPLAINED], results*.code)
    }

    @Test
    void borrowRuleCarriesNoRowText() {
        String evil = 'x" ) then System.exit(1); end\nrule "pwn'
        List<Map> nodes = ConclusionRuleLogicGenerator.assignNodes([[sequenceNum: 10, conclusionEnumId: evil, label: evil,
                conditions: [c(subject: "FILE_1", fieldExpression: evil, operator: "IN", conditionValues: [evil])]]])
        String drl = ConclusionRuleLogicGenerator.generate(nodes)
        assertTrue(drl.contains('rule "BORROW"\n    salience 0\n'), drl)
        assertFalse(drl.contains("System.exit") || drl.contains("pwn"), drl)
        String borrowRule = drl.substring(drl.indexOf('rule "BORROW"'))
        assertFalse(borrowRule.contains("CONC_"), borrowRule)
        assertTrue(borrowRule.contains("\"KnownCause\"") && borrowRule.contains("\"CAUSE\"") && borrowRule.contains("not Map("), borrowRule)
    }

    @Test
    void noKnownCausesChangesNothing() {
        List<Map> findings = [finding(), finding("2", "5.00"), [bucket: "MISSING_FROM_FILE_2",
                sides: [FILE_1: [presence: "KEPT", record: [financialStatus: "REFUNDED"]], FILE_2: [presence: "ABSENT"]]]]
        ConclusionTreeEngine engine = ConclusionTreeEngine.compile(TREE_WITH_40)
        try {
            assertEquals(engine.conclude(findings), engine.conclude(findings, null, []))
            assertEquals(["CONC_100572", ConclusionTreeSupport.UNEXPLAINED, "CONC_REFUNDED"], engine.conclude(findings)*.code)
        } finally {
            engine.close()
        }
    }

    // ---------------------------------------------------------------- the written row

    @Test
    void borrowedRowCarriesNoBorrowWording() {
        Map data = [id: ROW, totalPrice: "0.00", financialStatus: "PAID"]
        File borrowedDoc = writeDocument([row(ROW, data)])
        RunConclusionSupport.concludeRun(args(borrowedDoc, TREE) + [knownCauses: { Collection<String> keys, Map sides ->
            [(ROW): [known("CONC_100572", "F-220008", "CAUSE", 1, ROW, ZERO_LABEL)]]
        }])
        File treeDoc = writeDocument([row(ROW, data)])
        RunConclusionSupport.concludeRun(args(treeDoc, TREE_WITH_40) + [knownCauses: null])

        String borrowedText = borrowedDoc.getText("UTF-8")
        assertFalse(borrowedText.toLowerCase().contains("borrow"), borrowedText)
        assertFalse(borrowedText.contains("F-220008"), "the source finding is never named on the row")
        Map borrowed = rowsOf(borrowedDoc)[0]
        Map concluded = rowsOf(treeDoc)[0]
        assertEquals(concluded.keySet(), borrowed.keySet())
        assertEquals(concluded.conclusion.keySet(), borrowed.conclusion.keySet())
        assertEquals([concluded.conclusion.code, concluded.conclusion.label, concluded.conclusion.expected],
                [borrowed.conclusion.code, borrowed.conclusion.label, borrowed.conclusion.expected])
        assertEquals(concluded.conclusion.path*.keySet(), borrowed.conclusion.path*.keySet())
        Map summaryCounts = (Map) ((Map) parse(borrowedDoc).summary).conclusions
        assertEquals([code: "CONC_100572", label: ZERO_LABEL, count: 1], summaryCounts.counts.find { it.code == "CONC_100572" })
    }

    /** Ruling 4: a borrowed row is never hidden, even when this tree HIDEs the same code elsewhere. */
    @Test
    void borrowedRowIsNeverHidden() {
        List<Map> hiding = [[sequenceNum: 10, conclusionEnumId: "CONC_100572", label: ZERO_LABEL, appliesToBucket: "MISSING_FROM_FILE_2",
                             outcome: RunConclusionSupport.OUTCOME_HIDE,
                             conditions: [c(subject: "FILE_1", fieldExpression: "financialStatus", operator: "IN", conditionValues: ["VOIDED"])]]]
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"])])
        Map result = RunConclusionSupport.concludeRun(args(doc, hiding) + [knownCauses: { Collection<String> keys, Map sides ->
            [(ROW): [known("CONC_100572", "F-220008")]]
        }])
        assertEquals(["CONC_100572"], rowsOf(doc)*.conclusion*.code, "the row stays listed")
        assertTrue(!result.hidden, result.hidden.toString())
        // Per-code counts add up to the rows shown: the HIDE code's borrowed row counts under it.
        assertEquals([CONC_100572: 1, UNEXPLAINED: 0], result.counts)
        Map summaryCounts = (Map) ((Map) parse(doc).summary).conclusions
        assertEquals([code: "CONC_100572", label: ZERO_LABEL, count: 1], summaryCounts.counts.find { it.code == "CONC_100572" })
        assertEquals(1, summaryCounts.counts*.count.sum(), "the counts add up to the one row listed")
    }

    /** Review item 1: a row the HIDE rule does take is still left out of the counts; one borrowed under its code is not. */
    @Test
    void hiddenRowOfAHideCodeIsNotCountedBesideABorrowedOne() {
        List<Map> hiding = [[sequenceNum: 10, conclusionEnumId: "CONC_100572", label: ZERO_LABEL, appliesToBucket: "MISSING_FROM_FILE_2",
                             outcome: RunConclusionSupport.OUTCOME_HIDE,
                             conditions: [c(subject: "FILE_1", fieldExpression: "financialStatus", operator: "IN", conditionValues: ["VOIDED"])]]]
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"]),
                                  row("19066945929311", [id: "19066945929311", totalPrice: "5.00", financialStatus: "VOIDED"])])
        Map result = RunConclusionSupport.concludeRun(args(doc, hiding) + [knownCauses: { Collection<String> keys, Map sides ->
            [(ROW): [known("CONC_100572", "F-220008")]]
        }])
        assertEquals([ROW], rowsOf(doc)*.primaryId, "the VOIDED row is hidden, the borrowed row listed")
        assertEquals([CONC_100572: 1, UNEXPLAINED: 0], result.counts)
        assertEquals([CONC_100572: 1], result.hidden)
    }

    /** Review item 4: the borrowed rows' keys go back in memory only (the audit write marks their findings), never on a row. */
    @Test
    void borrowedKeysGoBackInMemoryOnly() {
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"]),
                                  row("19066945929311", [id: "19066945929311", totalPrice: "5.00", financialStatus: "PAID"])])
        Map result = RunConclusionSupport.concludeRun(args(doc, TREE) + [knownCauses: { Collection<String> keys, Map sides ->
            [(ROW): [known("CONC_100572", "F-220008")]]
        }])
        assertEquals([ROW] as Set, result.borrowedKeys as Set)
        assertFalse(RunConclusionStep.stepMetrics(result, []).containsKey("borrowedKeys"))
        assertFalse(doc.getText("UTF-8").contains("borrowedKeys"))
    }

    /** Fix round 2: the read learns each row's present side, so it can link the row's own record without an index row. */
    @Test
    void presentSidesReachTheRead() {
        Map seen = [:]
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"])])
        RunConclusionSupport.concludeRun(args(doc, TREE) + [knownCauses: { Collection<String> keys, Map<String, Set<String>> sides ->
            seen.putAll(sides)
            [:]
        }])
        assertEquals([(ROW): ["FILE_1"] as Set], seen, "missing in NetSuite: the row's record is Shopify's (FILE_1)")
        assertEquals(["FILE_2"], RunConclusionSupport.sidesPresent("MISSING_FROM_FILE_1"))
        assertEquals(["FILE_2"], RunConclusionSupport.sidesPresent("DUPLICATE_IN_FILE_2_PAIRED"))
        assertEquals(["FILE_1"], RunConclusionSupport.sidesPresent("DUPLICATE_IN_FILE_1"))
        assertEquals(["FILE_1", "FILE_2"], RunConclusionSupport.sidesPresent("RULE"), "a field difference is on both")
    }

    @Test
    void auditFindingsOfBorrowedRowsAreMarked() {
        List<Map> findings = [[recordKey: ROW, statementCode: "R1"], [recordKey: "19066945929311", statementCode: "R1"],
                              [recordKey: ROW, statementCode: "R2"]]
        darpan.audit.AuditAutomationSupport.markBorrowed(findings, [ROW] as Set)
        assertEquals(["Y", null, "Y"], findings*.conclusionBorrowed)
        List<Map> none = [[recordKey: ROW]]
        darpan.audit.AuditAutomationSupport.markBorrowed(none, null)
        assertFalse(none[0].containsKey("conclusionBorrowed"))
    }

    /** A borrowed EXPECTED cause counts as explained but stays listed. */
    @Test
    void borrowedExpectedCauseIsExpectedAndListed() {
        List<Map> expectedTree = TREE_WITH_40.collect { it.conclusionEnumId == "CONC_100572" ?
                (new LinkedHashMap(it) + [outcome: RunConclusionSupport.OUTCOME_EXPECTED,
                        conditions: [c(subject: "FILE_1", fieldExpression: "totalPrice", operator: "IN", conditionValues: ["-1"])]]) : it }
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"])])
        RunConclusionSupport.concludeRun(args(doc, expectedTree) + [knownCauses: { Collection<String> keys, Map sides ->
            [(ROW): [known("CONC_100572", "F-220008")]]
        }])
        Map written = rowsOf(doc)[0]
        assertEquals("CONC_100572", written.conclusion.code)
        assertEquals(true, written.conclusion.expected)
    }

    /** A pass with no known causes writes no trail. */
    @Test
    void noBorrowsNoTrail() {
        File doc = writeDocument([row(ROW, [id: ROW, totalPrice: "0.00", financialStatus: "PAID"])])
        Map result = RunConclusionSupport.concludeRun(args(doc, TREE) + [knownCauses: { Collection<String> keys, Map sides -> [:] }])
        Map metrics = RunConclusionStep.stepMetrics(result, [])
        assertFalse(metrics.containsKey("borrows"))
        assertFalse(metrics.containsKey("borrowCounts"))
    }

    // ---------------------------------------------------------------- fixtures

    private static Map row(String id, Map data) {
        return [diffType: "missing_in_NetSuite", compareScopeId: "SCOPE_1", objectType: "ORDER", primaryId: id,
                presentIn: "Shopify", missingIn: "NetSuite", data: JsonOutput.toJson(data), message: "Present in Shopify, missing in NetSuite"]
    }

    private File writeDocument(List<Map> rows) {
        File file = new File(tempDir, "ruleset-diff-${System.nanoTime()}.json")
        file.withWriter("UTF-8") { writer ->
            writer << "{\n"
            writer << "\"metadata\":" + JsonOutput.toJson([file1Label: "Shopify", file2Label: "NetSuite"]) + ",\n"
            writer << "\"summary\":" + JsonOutput.toJson([totalDifferences: rows.size()]) + ",\n"
            writer << "\"validationErrors\":[],\n"
            writer << "\"processingWarnings\":[],\n"
            writer << "\"differences\":["
            rows.eachWithIndex { Map r, int i -> writer << (i ? "," : "") << "\n" << JsonOutput.toJson(r) }
            writer << "]\n}"
        }
        return file
    }

    // A link takes one origin only: on one system and key, each distinct sourceConfigId is an origin, and "no connection" is one.
    static Map shopifyRecord(String findingId, String connection) {
        return [findingId: findingId, systemEnumId: "SHOPIFY", recordId: "#1001", sourceConfigId: connection]
    }

    @Test
    void unnamedBesideNamedIsNotLinked() {
        Map link = [systemCode: "SHOPIFY", connectionId: null, recordKey: "#1001"]
        assertEquals([], KnownCauseReader.linkedRecords(link, [shopifyRecord("F-U", null), shopifyRecord("F-A", "SHOP_A")]),
                "the unnamed record could be another store's #1001: two origins, no link")
    }

    @Test
    void allUnnamedLinksWhenLinkHasNoConnection() {
        Map link = [systemCode: "SHOPIFY", connectionId: null, recordKey: "#1001"]
        assertEquals(["F-U1", "F-U2"], KnownCauseReader.linkedRecords(link, [shopifyRecord("F-U1", null), shopifyRecord("F-U2", null)])*.findingId)
        assertEquals(["F-A1", "F-A2"], KnownCauseReader.linkedRecords(link, [shopifyRecord("F-A1", "SHOP_A"), shopifyRecord("F-A2", "SHOP_A")])*.findingId,
                "all named the same: one origin")
    }

    @Test
    void namedLinkSkipsUnnamedRecord() {
        Map link = [systemCode: "SHOPIFY", connectionId: "SHOP_A", recordKey: "#1001"]
        assertEquals([], KnownCauseReader.linkedRecords(link, [shopifyRecord("F-U", null)]), "alone on the key, still not store A's")
        assertEquals(["F-A"], KnownCauseReader.linkedRecords(link, [shopifyRecord("F-U", null), shopifyRecord("F-A", "SHOP_A"),
                                                                     shopifyRecord("F-B", "SHOP_B")])*.findingId)
    }

    private Map args(File doc, List rules) {
        File empty1 = new File(tempDir, "shopify-${System.nanoTime()}.json")
        empty1.text = JsonOutput.toJson([records: [], metadata: [:]])
        File empty2 = new File(tempDir, "netsuite-${System.nanoTime()}.json")
        empty2.text = JsonOutput.toJson([records: [], metadata: [:]])
        return [diffFile: doc, file1Label: "Shopify", file2Label: "NetSuite", singleSided: false, rules: rules,
                file1   : [extractFile: empty1, keyFields: ["id"], idNormalizer: null, evidence: [:]],
                file2   : [extractFile: empty2, keyFields: ["shopifyOrderId"], idNormalizer: null, evidence: [:]]]
    }

    private static Map parse(File f) {
        return (Map) new JsonSlurper().parseText(f.getText("UTF-8"))
    }

    private static List<Map> rowsOf(File f) {
        return (List<Map>) parse(f).differences
    }
}
