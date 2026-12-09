package darpan.facade.reconciliation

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
 * DAR-BE-413: the run result page and the CSV, read in one streamed pass, answer exactly what the whole-document reads
 * answered ({@link LegacyWholeDocumentReads}, the old code verbatim) on the same result files, for every filter, page and
 * facet combination; and a cut-off file, which the old reads failed on, is reported and never served as a smaller result.
 */
class ResultStreamParityTests {

    @TempDir
    File dir

    /** A result file in writeDiffDatasetOutput's exact shape: header lines, then one row per line. */
    private File resultFile(String name, Map metadata, Map summary, List<Map> rows) {
        File f = new File(dir, name)
        f.withWriter("UTF-8") { Writer w ->
            w << "{\n"
            w << "\"metadata\":" + JsonOutput.toJson(metadata) + ",\n"
            if (summary != null) w << "\"summary\":" + JsonOutput.toJson(summary) + ",\n"
            w << "\"validationErrors\":[],\n"
            w << "\"processingWarnings\":[],\n"
            w << "\"differences\":["
            rows.eachWithIndex { Map row, int i -> w << (i > 0 ? "," : "") << "\n" << JsonOutput.toJson(row) }
            w << "]\n}"
        }
        return f
    }

    /** A rule-set result between two systems: every bucket, named and unnamed rules, conclusions, id fallbacks, CSV traps. */
    private File ruleSetResult() {
        String s = "Shopify", h = "HotWax"
        List<Map> rows = []
        (1..9).each { int i ->
            rows << [diffType: "MISSING_IN_FILE_1", primaryId: "P${i}".toString(), presentIn: h, missingIn: s,
                     message: "Present in ${h}, missing in ${s}".toString(), data: JsonOutput.toJson([orderId: "P${i}", notes: "comma,value"]),
                     conclusion: i % 3 == 0 ? [code: "A"] : null]
            rows << [diffType: "MISSING_IN_FILE_2", primaryId: "Q${i}".toString(), presentIn: s, missingIn: h, data: [orderId: "Q${i}", tags: ["vip"]]]
            rows << [diffType: "VALUE_MISMATCH", primaryId: "R${i}".toString(), field: "total", file1Value: "-${i}".toString(),
                     file2Value: "=HYPERLINK(\"x\")", ruleId: i % 2 ? "rule_2" : "FIELD_COMPARISON_1", severity: "WARN",
                     message: i % 4 == 0 ? "@sum\ttab" : "quote \" and\nnewline", conclusion: [code: i % 2 ? "A" : "B"]]
        }
        rows << [diffType: "DUPLICATE_IN_FILE_1", primaryId: "D1", presentIn: s, missingIn: ""]
        rows << [diffType: "DUPLICATE_IN_FILE_1", primaryId: "D1", presentIn: s, missingIn: ""]
        rows << [diffType: "DUPLICATE_IN_FILE_1_PAIRED", primaryId: "D1", presentIn: h, missingIn: ""]
        rows << [ruleName: "Unnamed check", message: "no id at all"]
        rows << [diffType: "VALUE_MISMATCH", data: [compare_id: "C77"], ruleId: "rule_9", field: "qty"]
        rows << [missingIn: s, presentIn: h, primaryId: "L1"]
        rows << [diffType: "VALUE_MISMATCH", primaryId: "U1", ruleId: "rule_2", field: "ünïcode ✓"]
        return resultFile("RS_PARITY_result.json", [file1Label: s, file2Label: h, companyUserGroupId: "ACME"],
                [totalDifferences: rows.size(), ruleDifferenceCount: 20, missingObjectDifferenceCount: 19,
                 conclusions: [enabled: true, counts: [[code: "A", count: 8]]]], rows)
    }

    /** A legacy generic result between two sides sharing a label, with no summary line: the side counts come from the rows. */
    private File genericSharedLabelResult() {
        List<Map> rows = (1..6).collect { int i ->
            [type: i % 2 ? "missing_in_NetSuite" : "MISSING_IN_FILE_2", id: "G${i}".toString(), presentIn: "NetSuite", missingIn: "NetSuite",
             note: i == 3 ? null : "note ${i}".toString(), data: [n: i]]
        } as List<Map>
        rows << [type: "DUPLICATE_IN_FILE_2", id: "K2", presentIn: "NetSuite", missingIn: ""]
        return resultFile("RS_GENERIC_result.json", [file1Label: "NetSuite", file2Label: "NetSuite"], null, rows)
    }

    private File emptyResult() {
        return resultFile("RS_EMPTY_result.json", [file1Label: "A", file2Label: "B"], [totalDifferences: 0], [])
    }

    private static Map oldPage(File f, List<String> buckets, String ruleKey, String search, int pageIndex, int pageSize,
                               boolean facets, String conclusion, List rules) {
        Map document = (Map) new JsonSlurper().parseText(f.getText("UTF-8"))
        Map metadata = (Map) document.metadata
        String f1 = DiffDetailClassifier.normalizeText(metadata.get("file1Label")) ?: "File 1"
        String f2 = DiffDetailClassifier.normalizeText(metadata.get("file2Label")) ?: "File 2"
        return [metadata: metadata, summary: LegacyWholeDocumentReads.buildEffectiveSummary(document, f1, f2),
                page    : LegacyWholeDocumentReads.buildDifferencesPage(document, f1, f2, buckets, ruleKey, search, pageIndex, pageSize,
                        facets, conclusion, rules)]
    }

    /**
     * DAR-BE-450 and DAR-BE-427: the whole-document reader predates acknowledgement and expected rows, so the page is
     * compared without them. With no acknowledgements given, every row reads not acknowledged and every record counts as
     * open; with no conclusion marking a row counted false (none in these fixtures), every row reads not expected and the
     * expected facet is 0 (DRP-230).
     */
    private static Map withoutAcknowledgement(Map page, boolean facets, String where) {
        Map copy = new LinkedHashMap(page)
        List<Map> rows = ((List<Map>) copy.differences).collect { Map row ->
            assertEquals(false, row.acknowledged, where)
            assertEquals(false, row.expected, where)
            Map r = new LinkedHashMap(row); r.remove('acknowledged'); r.remove('expected'); r
        }
        copy.differences = rows
        Map counts = (Map) copy.remove('stateCounts')
        Object expectedCount = copy.remove('expectedCount')
        if (facets) {
            assertEquals([open: copy.totalDifferences, acknowledged: 0, all: copy.totalDifferences], counts, where)
            assertEquals(0, expectedCount, where)
        } else {
            assertNull(counts, where)
            assertNull(expectedCount, where)
        }
        return copy
    }

    private static final List RULES = [[ruleId: "FIELD_COMPARISON_1", ruleName: "Total Sync"], [ruleId: "rule_2", ruleName: " "]]

    @Test
    void theStreamedPageMatchesTheWholeDocumentPageForEveryFilterPageAndFacet() {
        int compared = 0
        [ruleSetResult(), genericSharedLabelResult(), emptyResult()].each { File f ->
            [null, ["rule"], ["file-1"], ["file-2"], ["duplicate"], ["file-1", "file-2"], ["nonsense"]].each { List<String> buckets ->
                ["all", "base-diff", "rule_2", "duplicate_in_file_1", "unnamed_check", "nope"].each { String ruleKey ->
                    [null, "", "p1", "ZZZ", "row-"].each { String search ->
                        [[0, 1], [3, 1], [1, 7], [99, 7], [0, 50]].each { List<Integer> paging ->
                            [true, false].each { boolean facets ->
                                [null, "A"].each { String conclusion ->
                                    List rules = facets ? RULES : null
                                    Map expected = oldPage(f, buckets, ruleKey, search, paging[0], paging[1], facets, conclusion, rules)
                                    Map actual = ReconciliationOutputSupport.readDifferencesPage(f, buckets, ruleKey, search, paging[0],
                                            paging[1], facets, conclusion, rules)
                                    String where = "${f.name} buckets=${buckets} rule=${ruleKey} search=${search} page=${paging} facets=${facets} conclusion=${conclusion}"
                                    assertTrue(((DiffDocumentStreamSupport.DiffRowScan) actual.scan).complete, where)
                                    assertEquals(expected.metadata, actual.metadata, where)
                                    assertEquals(expected.summary, actual.summary, where)
                                    assertEquals(expected.page, withoutAcknowledgement((Map) actual.page, facets, where), where)
                                    compared++
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(3 * 7 * 6 * 5 * 5 * 2 * 2, compared)
    }

    /** The grid's own sanity: the fixtures do reach every bucket, a clamped page, a named rule and the summary fallback. */
    @Test
    void theFixturesExerciseWhatTheParityClaims() {
        Map ruleSet = ReconciliationOutputSupport.readDifferencesPage(ruleSetResult(), null, "all", null, 99, 7, true, null, RULES)
        Map page = (Map) ruleSet.page
        assertEquals([("file-1"): 10, ("file-2"): 9, duplicate: 3, rule: 12], page.bucketCounts)
        assertEquals(4, page.pageIndex, "a page past the end is the last page")
        assertEquals(6, ((List) page.differences).size())
        assertTrue(((List<Map>) page.ruleOptions)*.label.contains("Total Sync"))

        Map generic = ReconciliationOutputSupport.readDifferencesPage(genericSharedLabelResult(), null, "all", null, 0, 50, true, null, null)
        assertEquals(7, ((Map) generic.summary).totalDifferences, "no summary line: the total is the rows'")
        assertEquals(3, ((Map) generic.summary).onlyInFile1Count, "missing from side 2 by diffType, shared labels")
    }

    @Test
    void theStreamedCsvIsByteForByteTheWholeDocumentCsv() {
        [ruleSetResult(), genericSharedLabelResult(), emptyResult()].each { File f ->
            String expected = LegacyWholeDocumentReads.renderDifferencesCsv((Map) new JsonSlurper().parseText(f.getText("UTF-8")))
            StringBuilder actual = new StringBuilder()
            DiffDocumentStreamSupport.DiffRowScan scan = OutputDescriptorSupport.writeDifferencesCsv(f, actual)
            assertTrue(scan.complete, f.name)
            assertEquals(expected, actual.toString(), f.name)
        }
        StringBuilder csv = new StringBuilder()
        OutputDescriptorSupport.writeDifferencesCsv(ruleSetResult(), csv)
        List<String> lines = csv.toString().readLines()
        assertEquals("diffType,primaryId,field,file1Value,file2Value,presentIn,missingIn,ruleId,severity,message,data", lines[0],
                "rule-set columns, from the first row")
        assertTrue(csv.contains('"\'=HYPERLINK(""x"")"'), "formula guard and quote escape")
        assertTrue(csv.contains('"\'-1"'), "a leading minus is guarded")
    }

    /** Cut-offs the old reads failed on (a JSON parse error) are reported by the streamed reads, never served short. */
    @Test
    void aCutOffResultIsReportedAndNeverServedAsComplete() {
        String whole = ruleSetResult().getText("UTF-8")
        List<String> lines = whole.readLines()
        Map<String, String> cuts = [
                "between rows"          : lines.subList(0, 12).join("\n"),
                // line 7 is the first Q row, whose tags list closes with "]" mid-row
                "inside a row after ']'": lines.subList(0, 7).join("\n") + "\n" + lines[7].substring(0, lines[7].indexOf("]") + 1),
                "before the rows"       : lines.subList(0, 3).join("\n"),
        ]
        cuts.each { String where, String text ->
            File cut = new File(dir, "RS_CUT_result.json")
            cut.setText(text, "UTF-8")
            assertThrows(Exception) { new JsonSlurper().parseText(cut.getText("UTF-8")) }

            Map read = ReconciliationOutputSupport.readDifferencesPage(cut, null, "all", null, 0, 50, true, null, null)
            DiffDocumentStreamSupport.DiffRowScan scan = (DiffDocumentStreamSupport.DiffRowScan) read.scan
            assertFalse(scan.complete, where)
            assertTrue(scan.problem() != null, where)
            assertNull(read.page, "${where}: no page is served".toString())
            assertNull(read.summary, where)

            assertFalse(OutputDescriptorSupport.writeDifferencesCsv(cut, new StringBuilder()).complete, "${where}: no CSV".toString())
        }
    }
}
