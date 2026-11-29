package darpan.facade.reconciliation

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * A run's own result document is described from its bounded header (metadata and summary, written before "differences"),
 * never parsed whole: run#SavedRunDiff used to read every difference after every run only to fill these few fields.
 */
class GeneratedOutputDescriptorTests {

    @TempDir
    File dir

    private static final Timestamp NOW = Timestamp.valueOf("2026-11-29 20:00:00")

    @Test
    void theDescriptorIsBuiltFromTheHeaderWithoutReadingTheDifferences() {
        File doc = new File(dir, "orders-result.json")
        // a differences section a whole-document parse cannot read: only the header can have given the counts
        doc.text = '{"metadata":{"companyUserGroupId":"KREWE","ruleSetId":"RS_ORDER","file1Label":"OMS","file2Label":"SHOPIFY"},\n' +
                '"summary":{"totalDifferences":4,"onlyInFile1Count":1,"onlyInFile2Count":0,"ruleDifferenceCount":3},\n' +
                '"differences":[{"broken"'
        Map row = OutputDescriptorSupport.describeGeneratedOutput(doc, "reconciliation-runs/RS_ORDER/1/orders-result.json", NOW)
        assertEquals([4L, 1L, 0L], [row.totalDifferences, row.onlyInFile1Count, row.onlyInFile2Count])
        assertEquals(["KREWE", "RS_ORDER", "OMS", "SHOPIFY"], [row.companyUserGroupId, row.ruleSetId, row.file1Label, row.file2Label])
        assertEquals(doc.length(), row.sizeBytes)
        assertEquals(new Timestamp(doc.lastModified()), row.createdDate)
        // DAR-BE-404: the counts record the summary describes (the tile contract's counts)
        assertEquals([total: 4L, twoSided: true, missingInFile1: 0L, missingInFile2: 1L, rule: 3L, duplicate: 0L, hidden: 0L,
                      hiddenByBucket: [MISSING_IN_FILE_1: 0L, MISSING_IN_FILE_2: 0L, RULE: 0L, DUPLICATE: 0L]], row.counts)
    }

    /**
     * DAR-BE-404 OC-4: a run's descriptor (history, diff page, search) shows the run's stored counts record, the one the
     * result page's tiles read, before the document's summary; an old row reads the computed fallback; a live run with no
     * counts yet keeps them absent, never 0.
     */
    @Test
    void aRunsDescriptorShowsItsStoredCountsRecord() {
        File doc = new File(dir, "run-result.json")
        doc.text = '{"metadata":{"companyUserGroupId":"KREWE"},\n"summary":{"totalDifferences":9,"onlyInFile1Count":9,"onlyInFile2Count":0},\n"differences":[]}'
        Map document = [metadata: [companyUserGroupId: "KREWE"], summary: [totalDifferences: 9, onlyInFile1Count: 9, onlyInFile2Count: 0]]
        Map stored = [reconciliationRunResultId: "R1", resultDataManagerPath: "run-result.json", differenceCount: 7, onlyInFile1Count: 4,
                      onlyInFile2Count: 1, ruleDifferenceCount: 2, duplicateDifferenceCount: 0, hiddenMissingInFile1Count: 0,
                      hiddenMissingInFile2Count: 2, hiddenRuleCount: 0, hiddenDuplicateCount: 0]
        Map row = OutputDescriptorSupport.buildRunResultDescriptor(null, stored, doc, document)
        assertEquals([7L, 4L, 1L], [row.totalDifferences, row.onlyInFile1Count, row.onlyInFile2Count], "the stored record, not the summary's 9")
        assertEquals([7L, 2L, 2L], [row.counts.total, row.counts.rule, row.counts.hidden])

        Map old = OutputDescriptorSupport.buildRunResultDescriptor(null, [reconciliationRunResultId: "R2", resultDataManagerPath: "run-result.json",
                differenceCount: 5, onlyInFile1Count: 3, onlyInFile2Count: 0], doc, [summary: [ruleDifferenceCount: 2]])
        assertEquals([5L, 3L, 0L, 2L, 0L], [old.totalDifferences, old.onlyInFile1Count, old.onlyInFile2Count, old.counts.rule, old.counts.duplicate])

        Map live = OutputDescriptorSupport.buildRunResultDescriptor(null, [reconciliationRunResultId: "R3", statusEnumId: "AUT_STAT_RUNNING"], null, [:])
        assertNull(live.totalDifferences)
        assertNull(live.counts)
    }

    @Test
    void aMissingOrUnreadableDocumentHasNoCounts() {
        Map missing = OutputDescriptorSupport.describeGeneratedOutput(new File(dir, "gone.json"), "gone.json", NOW)
        assertEquals([0L, NOW], [missing.sizeBytes, missing.createdDate])
        assertNull(missing.totalDifferences)
        File garbled = new File(dir, "garbled.json")
        garbled.text = "not json at all"
        assertNull(OutputDescriptorSupport.describeGeneratedOutput(garbled, "garbled.json", NOW).totalDifferences)
    }
}
