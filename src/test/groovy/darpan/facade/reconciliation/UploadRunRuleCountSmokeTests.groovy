package darpan.facade.reconciliation

import darpan.reconciliation.notification.RunNotificationVoice
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 S02 (OC20, no hollow green), moved to the staged path by DAR-BE-400b: a rule-set run of uploads carries the
 * rule stage's own counts to its caller and its row. reconcile#GenericFiles once returned neither ruleDifferenceCount nor
 * ruleExecutionFailed, so an upload run whose only differences were value mismatches read CLEAN; uploads now run through
 * run#SavedRunDiff's staged pipeline, and these hold there. Not @SharedMoqui: it starts Spark.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UploadRunRuleCountSmokeTests {
    private ExecutionContext ec

    // The same two products on both sides; only P200's sku differs.
    private static final String FILE_1 = '[{"data":{"products":[{"productId":"P100","sku":"SKU-A","price":"10.00"},{"productId":"P200","sku":"SKU-B","price":"20.00"}]}}]'
    private static final String FILE_2 = '[{"data":{"products":[{"productId":"P100","sku":"SKU-A","price":"10.00"},{"productId":"P200","sku":"SKU-B-ALT","price":"20.00"}]}}]'

    @BeforeAll
    void setup() {
        ec = ReconciliationSmokeTestSupport.initMoqui(ReconciliationSmokeTestSupport.resolveBackendRoot(), "upload-run-rule-count")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompareScopeFixtures(ec)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearErrors() {
        ec.message.clearErrors()
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
    }

    private Map<String, Object> runUploads(String ruleSetId) {
        Map<String, Object> out = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([savedRunId: ruleSetId, file1Name: "products-1.json", file1Text: FILE_1,
                             file2Name: "products-2.json", file2Text: FILE_2])
                .disableAuthz()
                .call()
        return (Map<String, Object>) out?.runResult
    }

    private def runRow(Map<String, Object> runResult) {
        return ec.entity.find("darpan.reconciliation.ReconciliationRunResult")
                .condition("reconciliationRunResultId", runResult.reconciliationRunResultId as String)
                .disableAuthz().useCache(false).one()
    }

    @Test
    void anUploadRunWithOnlyValueMismatchesCarriesItsRuleCountAndIsNotClean() {
        Map<String, Object> result = runUploads("DARPAN_TEST_PRODUCT_COMPARE_RS")

        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(0L, result.onlyInFile1Count as Long)
        assertEquals(0L, result.onlyInFile2Count as Long)
        assertEquals(1L, result.ruleDifferenceCount as Long, "the rule stage's count must reach the caller")
        assertEquals(["sku = sku"], (result.ruleDifferenceFields as List<Map>)*.field)
        assertEquals(0L, result.duplicateDifferenceCount as Long)
        assertEquals(ReconciliationOutputSupport.STATUS_SUCCEEDED, result.statusEnumId)
        def row = runRow(result)
        assertEquals(1L, row.ruleDifferenceCount as Long, "the run row stores the rule count (DAR-BE-404)")
        assertEquals(0L, row.duplicateDifferenceCount as Long)
        Map verdict = RunNotificationVoice.classify([onlyInFile1Count: result.onlyInFile1Count,
                onlyInFile2Count: result.onlyInFile2Count, ruleDifferenceCount: result.ruleDifferenceCount])
        assertNotEquals(RunNotificationVoice.BUCKET_CLEAN, verdict.bucket, "a value mismatch is not a clean run")
    }

    @Test
    void anUploadRunWhoseRuleSetDoesNotCompileFails() {
        Map<String, Object> result = runUploads("DARPAN_TEST_PRODUCT_BROKEN_RS")

        assertEquals(ReconciliationOutputSupport.STATUS_FAILED, result.statusEnumId,
                "a rule stage that did not run must not read as zero differences")
        assertEquals(ReconciliationOutputSupport.STATUS_FAILED, runRow(result).statusEnumId)
        assertTrue(!((result.ruleDifferenceFields ?: []) as List))
    }
}
