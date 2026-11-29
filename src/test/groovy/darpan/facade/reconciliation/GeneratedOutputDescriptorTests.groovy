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
                '"summary":{"totalDifferences":4,"onlyInFile1Count":1,"onlyInFile2Count":0},\n' +
                '"differences":[{"broken"'
        Map row = OutputDescriptorSupport.describeGeneratedOutput(doc, "reconciliation-runs/RS_ORDER/1/orders-result.json", NOW)
        assertEquals([4L, 1L, 0L], [row.totalDifferences, row.onlyInFile1Count, row.onlyInFile2Count])
        assertEquals(["KREWE", "RS_ORDER", "OMS", "SHOPIFY"], [row.companyUserGroupId, row.ruleSetId, row.file1Label, row.file2Label])
        assertEquals(doc.length(), row.sizeBytes)
        assertEquals(new Timestamp(doc.lastModified()), row.createdDate)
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
