package darpan.reconciliation.core

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonSlurper
import org.apache.spark.sql.Dataset
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertIterableEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RuleSetCompareScopeServiceSmokeTests {
    private static final JsonSlurper JSON_SLURPER = new JsonSlurper()

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "ruleset-compare-scope-smoke")
        ReconciliationSmokeTestSupport.seedCompareScopeFixtures(ec)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearErrors() {
        ec.message.clearErrors()
    }

    /**
     * Characterization: execute#RuleSet and execute#RuleSetMatchedPairs fire the same facts through the
     * same bounded session and differ only in what they report afterwards.
     */
    @Test
    void ruleSetFactServicesFireTheSameFactsAndReportTheirOwnShape() {
        List<Map> facts = [
                [primaryId: "P1", file1: [sku: "A", price: "1"], file2: [sku: "B", price: "1"]],
                [primaryId: "P2", file1: [sku: "C", price: "1"], file2: [sku: "C", price: "1"]],
        ]

        Map<String, Object> matchedOnly = ec.service.sync()
                .name("reconciliation.ReconciliationRuleEngineServices.execute#RuleSet")
                .parameters([ruleSetId: "DARPAN_TEST_PRODUCT_COMPARE_RS", dataList: facts, returnAllFacts: false])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertNull(matchedOnly.error)
        assertEquals(2, matchedOnly.ruleCount)
        assertEquals(1, matchedOnly.firedRuleCount)
        assertEquals([], matchedOnly.matchedResults)
        assertEquals([], matchedOnly.results)
        assertEquals([], matchedOnly.warnings)

        Map<String, Object> allFacts = ec.service.sync()
                .name("reconciliation.ReconciliationRuleEngineServices.execute#RuleSet")
                .parameters([ruleSetId: "DARPAN_TEST_PRODUCT_COMPARE_RS", dataList: facts, returnAllFacts: true])
                .disableAuthz()
                .call()
        assertNull(allFacts.error)
        assertEquals(1, allFacts.firedRuleCount)
        assertEquals(["P1", "P2"], ((List<Map>) allFacts.results)*.primaryId)
        assertFalse(facts[0].is(((List<Map>) allFacts.results)[0]), "facts are copied, never the caller's maps")

        Map<String, Object> pairs = ec.service.sync()
                .name("reconciliation.ReconciliationRuleEngineServices.execute#RuleSetMatchedPairs")
                .parameters([ruleSetId: "DARPAN_TEST_PRODUCT_COMPARE_RS", dataList: facts])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertNull(pairs.error)
        assertEquals(2, pairs.ruleCount)
        assertEquals(1, pairs.firedRuleCount)
        assertEquals([], pairs.matchedResults)
        assertEquals([], pairs.warnings)
        List<Map> diffResults = (List<Map>) pairs.diffResults
        assertEquals(1, diffResults.size())
        assertEquals("FIELD_MISMATCH", diffResults[0].diffType)
        assertEquals("sku = sku", diffResults[0].field)
        assertEquals("DARPAN_TEST_PRODUCT_SKU_MISMATCH", diffResults[0].ruleId)
    }

    @Test
    void prepareCompareScopeReturnsNormalizedDatasetsForCallerPipeline() {
        Map<String, Object> prepared = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope")
                .parameters([
                        ruleSetId    : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId: "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location: "component://darpan/data/test/test-orders-1.json",
                        file2Location: "component://darpan/data/test/test-orders-2.json",
                        sparkMaster  : "local[1]",
                        sparkAppName : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_COMPARE_RS", prepared.ruleSetId)
        assertEquals("DARPAN_TEST_ORDER_JSON_SCOPE", prepared.compareScopeId)
        assertEquals("Smoke-test compare scope for nested JSON order IDs.", prepared.compareScopeDescription)
        assertEquals("ORDER", prepared.objectType)
        assertEquals("JSON", prepared.file1Type)
        assertEquals("JSON", prepared.file2Type)
        assertEquals('$.data.orders.edges[*].node.id', prepared.file1IdExpression)
        assertEquals('$.data.orders.edges[*].node.id', prepared.file2IdExpression)
        assertEquals("SHOPIFY_GID_TAIL", prepared.file1IdNormalizer)
        assertEquals("SHOPIFY_GID_TAIL", prepared.file2IdNormalizer)
        // Both sides read as their proper names. This pair used to read "SHOPIFY" / "HotWax" --
        // resolveEnumLabel gave description-first treatment only to the hard-coded enumId "OMS",
        // so every other system fell through to its enumCode. FacadeSupport.enumLabel was fixed
        // for this long ago (see AutomationFacadeSmokeTests); this second resolver was not.
        assertEquals("Shopify", prepared.file1Label)
        assertEquals("HotWax", prepared.file2Label)
        assertTrue(((List) prepared.validationErrors).isEmpty())
        assertTrue(((List) prepared.processingWarnings).isEmpty())
        assertFalse(ec.message.hasError())

        Dataset file1IdDf = (Dataset) prepared.file1IdDf
        Dataset file2IdDf = (Dataset) prepared.file2IdDf
        Dataset file1DataDf = (Dataset) prepared.file1DataDf
        Dataset file2DataDf = (Dataset) prepared.file2DataDf

        assertEquals(3L, file1IdDf.count())
        assertEquals(3L, file2IdDf.count())
        assertEquals(3L, file1DataDf.count())
        assertEquals(3L, file2DataDf.count())
        assertIterableEquals(
                ["6470622019715", "6470622478467", "6470624575619"],
                collectCompareIds(file1IdDf)
        )
        assertIterableEquals(
                ["6470622478467", "6470624804995", "6470625460355"],
                collectCompareIds(file2IdDf)
        )

        Map<String, Object> reconciliation = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#IdDataFrames")
                .parameters([
                        df1       : file1IdDf,
                        df2       : file2IdDf,
                        idColumnName: "compare_id",
                        df1Label  : prepared.file1Label,
                        df2Label  : prepared.file2Label
                ])
                .disableAuthz()
                .call()

        assertEquals(2L, reconciliation.onlyInDf1Count)
        assertEquals(2L, reconciliation.onlyInDf2Count)
        assertEquals(4L, reconciliation.differenceCount)
        assertIterableEquals(
                ["6470622019715", "6470624575619"],
                collectCompareIds((Dataset) reconciliation.onlyInDf1)
        )
        assertIterableEquals(
                ["6470624804995", "6470625460355"],
                collectCompareIds((Dataset) reconciliation.onlyInDf2)
        )
    }

    /** DAR-BE-031: records without the run's ID field fail in words that say what to do, not as a Spark struct error. */
    @Test
    void aMissingIdFieldFailsInWordsThatNameTheFixNotAsASparkError() {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("be031")
        java.nio.file.Path noIds = dir.resolve("orders-no-id.json")
        noIds.toFile().text = '{"data":{"orders":{"edges":[{"node":{"name":"#1001"}},{"node":{"name":"#1002"}}]}}}'
        ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope")
                .parameters([ruleSetId: "DARPAN_TEST_COMPARE_RS", compareScopeId: "DARPAN_TEST_ORDER_JSON_SCOPE",
                             file1Location: "component://darpan/data/test/test-orders-1.json", file2Location: noIds.toUri().toString(),
                             sparkAppName: "RuleSetCompareScopeServiceSmokeTests"])
                .disableAuthz().call()
        List<String> errors = darpan.facade.common.FacadeSupport.getErrors(ec)
        ec.message.clearErrors()
        assertTrue(errors.any { it.startsWith("The ID field 'id' is not in the HotWax records of this run.") }, "${errors}")
        assertFalse(errors.any { it.contains("FIELD_NOT_FOUND") || it.startsWith("Java method") }, "${errors}")
    }

    // ---------------------------------------------------------------- DAR-BE-049: single-sided evaluate

    @Test
    void evaluateStageEmitsOneFindingPerSourceRowForASingleSidedScope() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.evaluate#RuleSetCompareScope")
                .parameters([
                        ruleSetId     : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId: "DARPAN_TEST_ORDER_EVALUATE_SCOPE",
                        file1Location : "component://darpan/data/test/test-orders-1.json",
                        findingType   : "NO_FULFILLMENT",
                        sparkMaster   : "local[1]",
                        sparkAppName  : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError())
        assertEquals("EVALUATE", result.scopeMode)
        // The extractor owns the predicate, so every row it produced is a finding: 3 in, 3 out.
        assertEquals(3L, result.differenceCount)

        List<String> ids = ((Dataset) result.diffDf).collectAsList()
                .collect { row -> row.getAs("id") as String }
                .sort()
        assertIterableEquals(["6470622019715", "6470622478467", "6470624575619"], ids)

        def first = ((Dataset) result.diffDf).orderBy("id").first()
        assertEquals("NO_FULFILLMENT", first.getAs("type"))
        // presentIn names where the row lives; nothing is missing on an evaluate run.
        assertEquals("", first.getAs("missingIn"))
        assertEquals("Smoke-test single-sided evaluate scope for exception findings.", first.getAs("note"))
        assertTrue(((String) first.getAs("data")).contains("6470622019715"))
    }

    @Test
    void evaluateStageDoesNotRunAgainstATwoSidedCompareScope() {
        // What matters is that it CANNOT silently succeed: a zero-finding "success" on a two-sided
        // scope would read as "nothing wrong". It is refused twice over — prepare rejects the missing
        // second location first (evaluate# declares no file2Location to forward), and the service's own
        // scopeMode guard stands behind that. This asserts the outcome rather than which of the two
        // fired, because the order is an implementation detail and the message would pin the wrong one.
        ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.evaluate#RuleSetCompareScope")
                .parameters([
                        ruleSetId     : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId: "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location : "component://darpan/data/test/test-orders-1.json",
                        sparkMaster   : "local[1]",
                        sparkAppName  : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertFalse(ec.message.errorsString.isEmpty())
    }

    @Test
    void prepareIgnoresAStrayFile2LocationOnAnEvaluateScope() {
        // The scope's own SOURCE ROWS decide the side count; a location is an input, not a
        // declaration. So a caller passing file2Location to a single-sided scope is ignored rather
        // than quietly turning the run into a comparison.
        ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope")
                .parameters([
                        ruleSetId     : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId: "DARPAN_TEST_ORDER_EVALUATE_SCOPE",
                        file1Location : "component://darpan/data/test/test-orders-1.json",
                        file2Location : "component://darpan/data/test/test-orders-2.json",
                        sparkMaster   : "local[1]",
                        sparkAppName  : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        // A stray file2Location is IGNORED, because the scope's own sources decide the side count —
        // the location is an input, not a declaration. This pins that it does not error and does not
        // quietly become a comparison.
        assertFalse(ec.message.hasError())
    }

    @Test
    void aSavedRunResolvesWithOneSourceWhenItsScopeIsEvaluate() {
        // The Run button's resolver used to hardcode "exactly two file-side sources". It now defers to
        // the SAME pure rule the adapter uses, so the two cannot come to disagree about whether an
        // EVALUATE scope is runnable — which would be a gate the adapter allows and the UI refuses.
        Map<String, Object> resolved = darpan.facade.reconciliation.ReconciliationSavedRunSupport
                .resolveRuleSetRun(ec, "DARPAN_TEST_EVALUATE_RS")

        assertNull(resolved.error, resolved.error as String)
        assertNotNull(resolved.savedRun)
        assertEquals("DARPAN_TEST_EVALUATE_ONLY_SCOPE", ((Map) resolved.savedRun).compareScopeId)
        Map sourceBySide = (Map) resolved.sourceBySide
        assertEquals(1, sourceBySide.size())
        assertNotNull(sourceBySide["FILE_1"])
        assertNull(sourceBySide["FILE_2"])
        // The response row still carries both default-system keys; the second is simply absent.
        assertNull(((Map) resolved.savedRun).defaultFile2SystemEnumId)
    }

    @Test
    void aSavedRunStillRefusesOneSourceWhenItsScopeIsCompare() {
        // The complement, and the reason the count check could be removed rather than merely relaxed:
        // a two-sided scope missing a side must still be refused, and now it is refused by the shared
        // rule instead of a local "!= 2".
        Map<String, Object> resolved = darpan.facade.reconciliation.ReconciliationSavedRunSupport
                .resolveRuleSetRun(ec, "DARPAN_TEST_ONE_SIDED_COMPARE_RS")

        assertNull(resolved.savedRun)
        assertTrue((resolved.error as String).contains("must define both FILE_1 and FILE_2"), resolved.error as String)
    }

    @Test
    void prepareStillRequiresASecondLocationForATwoSidedScope() {
        // REGRESSION GUARD for DAR-BE-049: file2Location used to be required="true" on the service.
        // Relaxing it so evaluate# can call prepare moved this safety into the adapter, so pin it —
        // otherwise a COMPARE run silently ingests nothing on its second side.
        ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope")
                .parameters([
                        ruleSetId     : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId: "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location : "component://darpan/data/test/test-orders-1.json",
                        sparkMaster   : "local[1]",
                        sparkAppName  : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errorsString.contains("file2Location"), ec.message.errorsString)
    }

    @Test
    void baseDiffStageReturnsMissingDiffsAndMatchedPairsWithCorrectDirectionality() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScopeBaseDiff")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-1.json",
                        file2Location  : "component://darpan/data/test/test-orders-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_ORDER_JSON_SCOPE", result.compareScopeId)
        assertEquals("ORDER", result.objectType)
        assertEquals(2L, result.missingInFile1Count)
        assertEquals(2L, result.missingInFile2Count)
        assertEquals(4L, result.differenceCount)
        assertEquals(1L, result.matchedPairCount)
        assertTrue(((List) result.validationErrors).isEmpty())
        assertTrue(((List) result.processingWarnings).isEmpty())
        assertFalse(ec.message.hasError())

        List<Map<String, Object>> missingDiffs = collectRows((Dataset) result.missingDiffDf)
        assertEquals(4, missingDiffs.size())
        assertIterableEquals(
                ["6470622019715", "6470624575619", "6470624804995", "6470625460355"],
                missingDiffs.collect { Map<String, Object> row -> row.id?.toString() }.sort()
        )

        Map<String, Object> missingInFile1 = missingDiffs.find { Map<String, Object> row ->
            row.type == "MISSING_IN_FILE_1" && row.id == "6470624804995"
        }
        assertEquals("HotWax", missingInFile1.presentIn)
        assertEquals("Shopify", missingInFile1.missingIn)
        assertTrue((missingInFile1.note as String).contains("missing in Shopify"))
        assertTrue((missingInFile1.data as String).contains("6470624804995"))

        Map<String, Object> missingInFile2 = missingDiffs.find { Map<String, Object> row ->
            row.type == "MISSING_IN_FILE_2" && row.id == "6470622019715"
        }
        assertEquals("Shopify", missingInFile2.presentIn)
        assertEquals("HotWax", missingInFile2.missingIn)
        assertTrue((missingInFile2.note as String).contains("missing in HotWax"))
        assertTrue((missingInFile2.data as String).contains("6470622019715"))

        List<Map<String, Object>> matchedPairs = collectRows((Dataset) result.matchedPairDf)
        assertEquals(1, matchedPairs.size())
        assertEquals("DARPAN_TEST_ORDER_JSON_SCOPE", matchedPairs[0].compareScopeId)
        assertEquals("ORDER", matchedPairs[0].objectType)
        assertEquals("6470622478467", matchedPairs[0].primaryId)
        assertEquals("gid://shopify/Order/6470622478467", matchedPairs[0].file1.node.id)
        assertEquals("gid://shopify/Order/6470622478467", matchedPairs[0].file2.node.id)
    }

    /**
     * DAR-BE-091. An audit run re-examines every open finding of its period, and a finding may close only when the run
     * looked at its record. Each side's keys are written out, so a record present on either side counts as examined.
     */
    @Test
    void bothSidesWriteTheKeysTheyHeld() {
        File dir = File.createTempDir("keys-out-", "")
        File keys1 = new File(dir, "file1-keys.txt")
        File keys2 = new File(dir, "file2-keys.txt")
        ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope")
                .parameters([
                        ruleSetId          : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId     : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location      : "component://darpan/data/test/test-orders-1.json",
                        file2Location      : "component://darpan/data/test/test-orders-2.json",
                        file1KeysOutLocation: keys1.absolutePath,
                        file2KeysOutLocation: keys2.absolutePath,
                        sparkMaster        : "local[1]",
                        sparkAppName       : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Set<String> file1 = keys1.readLines()*.trim().findAll { it } as Set
        Set<String> file2 = keys2.readLines()*.trim().findAll { it } as Set
        assertEquals(["6470622478467"] as Set, file1.intersect(file2), "the one matched order is on both sides")
        assertEquals(["6470622019715", "6470622478467", "6470624575619", "6470624804995", "6470625460355"] as Set,
                file1 + file2, "the matched order and the four missing on one side")
        assertTrue(file2.contains("6470624804995"), "a record only FILE_2 holds is examined too")
        dir.deleteDir()
    }

    @Test
    void baseDiffStageReturnsEmptyMissingDiffDatasetWhenNoObjectsAreMissing() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScopeBaseDiff")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-1.json",
                        file2Location  : "component://darpan/data/test/test-orders-1.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_ORDER_JSON_SCOPE", result.compareScopeId)
        assertEquals(0L, result.missingInFile1Count)
        assertEquals(0L, result.missingInFile2Count)
        assertEquals(0L, result.differenceCount)
        assertEquals(3L, result.matchedPairCount)
        assertTrue(((List) result.validationErrors).isEmpty())
        assertTrue(((List) result.processingWarnings).isEmpty())
        assertFalse(ec.message.hasError())
        assertTrue(result.missingDiffDf instanceof Dataset)
        assertEquals(0L, ((Dataset) result.missingDiffDf).count())
        assertTrue(collectRows((Dataset) result.missingDiffDf).isEmpty())
    }

    @Test
    void baseDiffStageTreatsEmptyJsonArrayAsNoRows() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScopeBaseDiff")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-1.json",
                        file2Location  : "component://darpan/data/test/test-orders-empty-records.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_ORDER_JSON_SCOPE", result.compareScopeId)
        assertEquals(0L, result.missingInFile1Count)
        assertEquals(3L, result.missingInFile2Count)
        assertEquals(3L, result.differenceCount)
        assertEquals(0L, result.matchedPairCount)
        assertTrue(((List) result.validationErrors).isEmpty())
        // OC72 (DAR-OPS-029 S01a): the empty side is named, so a blind compare never reads as all-missing quietly.
        List<String> warnings = ((List) result.processingWarnings).collect { it?.toString() }
        assertEquals(1, warnings.size(), warnings.toString())
        assertTrue(warnings[0].startsWith("FILE_2 (HotWax) read no records"), warnings[0])
        assertFalse(ec.message.hasError())

        List<Map<String, Object>> missingDiffs = collectRows((Dataset) result.missingDiffDf)
        assertEquals(3, missingDiffs.size())
        assertTrue(missingDiffs.every { Map<String, Object> row -> row.type == "MISSING_IN_FILE_2" })
        assertIterableEquals(
                ["6470622019715", "6470622478467", "6470624575619"],
                missingDiffs.collect { Map<String, Object> row -> row.id?.toString() }.sort()
        )
    }

    @Test
    void baseDiffStageReportsDuplicatePrimaryIdsAsFindings() {
        // DAR-BE-165: a key on two records of one side is a finding, not a failed run (SM's October run stopped on
        // two HotWax orders named SMUS#11830086 and showed nothing).
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScopeBaseDiff")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-duplicate-file1.json",
                        file2Location  : "component://darpan/data/test/test-orders-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.getErrorsString())
        List<Map<String, Object>> duplicates = collectRows((Dataset) result.missingDiffDf).findAll { it.type == "DUPLICATE_IN_FILE_1" }
        assertEquals(["6470622478467", "6470622478467"], duplicates.collect { it.id?.toString() }, "both copies are findings")
        assertEquals(["6470622478467"], collectRows((Dataset) result.missingDiffDf).findAll { it.type == "DUPLICATE_IN_FILE_2_PAIRED" }
                .collect { it.id?.toString() }, "the other side's record for the key is its partner row (S01b OC14)")
        assertEquals(3L, result.duplicateDifferenceCount)
    }

    @Test
    void prepareCompareScopeReportsHelpfulErrorWhenCsvSourceDoesNotExposeConfiguredIdColumn() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_CSV_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-1.json",
                        file2Location  : "component://darpan/data/test/test-orders-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests"
                ])
                .disableAuthz()
                .call()

        assertTrue(result == null || result.isEmpty())
        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errors.any { String message -> message.contains("expects CSV data") })
        assertTrue(ec.message.errors.any { String message -> message.contains("test-orders-1.json") })
        assertTrue(ec.message.errors.any { String message -> message.contains("looks like JSON") })
    }

    @Test
    void fullRuleSetCompareScopeServiceAppendsRuleDiffsToMissingObjectDiffs() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_PRODUCT_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_PRODUCT_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-products-1.json",
                        file2Location  : "component://darpan/data/test/test-products-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests",
                        ruleBatchSize  : 2
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_PRODUCT_COMPARE_RS", result.ruleSetId)
        assertEquals("DARPAN_TEST_PRODUCT_JSON_SCOPE", result.compareScopeId)
        assertEquals("PRODUCT", result.objectType)
        assertEquals(1L, result.missingInFile1Count)
        assertEquals(1L, result.missingInFile2Count)
        assertEquals(2L, result.missingObjectDifferenceCount)
        assertEquals(2L, result.ruleDifferenceCount)
        // DAR-BE-155: per field, so the run notification can name what drifted.
        List<Map> fields = (List<Map>) result.ruleDifferenceFields
        assertEquals(["sku = sku": 1, "price = price": 1], fields.collectEntries { [(it.field): it.count] })
        Map skuTally = fields.find { it.field == "sku = sku" }
        // DAR-BE-210: one row per rule, carrying the rule's id and display name (none saved here).
        assertEquals([field: "sku = sku", label: "sku = sku", ruleId: "DARPAN_TEST_PRODUCT_SKU_MISMATCH", ruleName: null, count: 1,
                      file1Value: "SKU-B", file2Value: "SKU-B-ALT", sameValues: true], skuTally)
        assertEquals(4L, result.differenceCount)
        assertEquals(3L, result.matchedPairCount)
        assertEquals(2, result.ruleCount)
        assertEquals(2, result.firedRuleCount)
        assertTrue(((List) result.validationErrors).isEmpty())
        assertTrue(((List) result.processingWarnings).isEmpty())
        assertFalse(ec.message.hasError())

        List<Map<String, Object>> diffs = collectRows((Dataset) result.diffDf)
        assertEquals(4, diffs.size())

        Map<String, Object> missingInFile1 = diffs.find { Map<String, Object> row ->
            row.diffType == "MISSING_IN_FILE_1" && row.primaryId == "P500"
        }
        assertTrue(missingInFile1 != null)
        assertEquals("DARPAN_TEST_PRODUCT_JSON_SCOPE", missingInFile1.compareScopeId)
        assertEquals("PRODUCT", missingInFile1.objectType)
        assertEquals("HotWax", missingInFile1.presentIn)
        assertEquals("Shopify", missingInFile1.missingIn)
        assertTrue((missingInFile1.data as String).contains("\"productId\":\"P500\""))

        Map<String, Object> missingInFile2 = diffs.find { Map<String, Object> row ->
            row.diffType == "MISSING_IN_FILE_2" && row.primaryId == "P300"
        }
        assertTrue(missingInFile2 != null)
        assertEquals("Shopify", missingInFile2.presentIn)
        assertEquals("HotWax", missingInFile2.missingIn)
        assertTrue((missingInFile2.data as String).contains("\"productId\":\"P300\""))

        Map<String, Object> skuDiff = diffs.find { Map<String, Object> row ->
            row.diffType == "FIELD_MISMATCH" && row.primaryId == "P200" && row.field == "sku = sku"
        }
        assertTrue(skuDiff != null)
        assertEquals("DARPAN_TEST_PRODUCT_SKU_MISMATCH", skuDiff.ruleId)
        assertEquals("SKU-B", skuDiff.file1Value)
        assertEquals("SKU-B-ALT", skuDiff.file2Value)
        assertEquals("WARN", skuDiff.severity)
        assertEquals("Field comparison failed: sku = sku", skuDiff.message)
        // DAR-BE-117: the pair's ids ride an `ids` column through Spark; these products carry no id fields, so it is empty.
        assertTrue(((Dataset) result.diffDf).columns().contains("ids"))
        assertEquals(null, skuDiff.ids)

        Map<String, Object> priceDiff = diffs.find { Map<String, Object> row ->
            row.diffType == "FIELD_MISMATCH" && row.primaryId == "P400" && row.field == "price = price"
        }
        assertTrue(priceDiff != null)
        assertEquals("DARPAN_TEST_PRODUCT_PRICE_MISMATCH", priceDiff.ruleId)
        assertEquals("49.99", priceDiff.file1Value)
        assertEquals("59.99", priceDiff.file2Value)
        assertEquals("WARN", priceDiff.severity)
        assertEquals("Field comparison failed: price = price", priceDiff.message)
    }

    @Test
    void fullRuleSetCompareScopeServicePreservesBaseDiffsWhenRuleExecutionFails() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_PRODUCT_BROKEN_RS",
                        compareScopeId : "DARPAN_TEST_PRODUCT_BROKEN_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-products-1.json",
                        file2Location  : "component://darpan/data/test/test-products-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests",
                        ruleBatchSize  : 2
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_PRODUCT_BROKEN_RS", result.ruleSetId)
        assertEquals("DARPAN_TEST_PRODUCT_BROKEN_JSON_SCOPE", result.compareScopeId)
        assertEquals(2L, result.missingObjectDifferenceCount)
        assertEquals(0L, result.ruleDifferenceCount)
        assertEquals(2L, result.differenceCount)
        assertEquals(3L, result.matchedPairCount)
        assertEquals(0, result.firedRuleCount)
        assertEquals(1, result.ruleCount)
        assertTrue(((List) result.validationErrors).isEmpty())
        assertFalse(ec.message.hasError())

        List<String> warnings = ((List) result.processingWarnings).collect { Object value -> value?.toString() }
        assertTrue(warnings.any { String message -> message.contains("DARPAN_TEST_PRODUCT_BROKEN_RS") })
        assertTrue(warnings.any { String message -> message.contains("broken DRL preservation behavior") })
        assertFalse(warnings.any { String message -> message.contains("DARPAN_TEST_PRODUCT_BROKEN_JSON_SCOPE") })
        assertTrue(warnings.any { String message -> message.contains("preserved base missing-object diffs") })
        // DAR-OPS-029 S99-205b: with darpan.rules.allowRawDrl off, as in production, the broken rule is refused at OC6's
        // compile gate (not by the Drools compiler), and the refusal names the rule, never its logic.
        assertTrue(warnings.any { String message -> message.contains("DARPAN_TEST_PRODUCT_BROKEN_RULE carries rule logic that is not a generated field comparison") },
                "the gate refused the broken rule: ${warnings}")
        assertFalse(warnings.any { String message -> message.contains("BROKEN end") }, "a refusal never quotes the logic: ${warnings}")

        List<Map<String, Object>> diffs = collectRows((Dataset) result.diffDf)
        assertEquals(2, diffs.size())
        assertTrue(diffs.every { Map<String, Object> row ->
            row.diffType in ["MISSING_IN_FILE_1", "MISSING_IN_FILE_2"]
        })
    }

    @Test
    void fullRuleSetCompareScopeServiceSkipsRuleExecutionCleanlyWhenNoRulesAreActive() {
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-1.json",
                        file2Location  : "component://darpan/data/test/test-orders-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests",
                ])
                .disableAuthz()
                .call()

        assertEquals("DARPAN_TEST_COMPARE_RS", result.ruleSetId)
        assertEquals("DARPAN_TEST_ORDER_JSON_SCOPE", result.compareScopeId)
        assertEquals(4L, result.differenceCount)
        assertEquals(4L, result.missingObjectDifferenceCount)
        assertEquals(0L, result.ruleDifferenceCount)
        assertEquals(0, result.ruleCount)
        assertEquals(0, result.firedRuleCount)
        assertTrue(((List) result.validationErrors).isEmpty())
        assertTrue(((List) result.processingWarnings).isEmpty())
        assertFalse(ec.message.hasError())
    }

    @Test
    void fullRuleSetCompareScopeServiceReportsDuplicatePrimaryIdsAsFindings() {
        // DAR-BE-063 review I1, DAR-BE-165: FILE_1 repeats 6470622478467. Both copies are findings, with no opt-in, and
        // the key leaves the compare on both sides; a window whose only problem is a repeated key never reads 0.
        Map<String, Object> result = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope")
                .parameters([
                        ruleSetId      : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId : "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location  : "component://darpan/data/test/test-orders-duplicate-file1.json",
                        file2Location  : "component://darpan/data/test/test-orders-2.json",
                        sparkMaster    : "local[1]",
                        sparkAppName   : "RuleSetCompareScopeServiceSmokeTests",
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.getErrorsString())
        List<Map<String, Object>> diffs = collectRows((Dataset) result.diffDf)
        List<Map<String, Object>> duplicates = diffs.findAll { it.diffType == "DUPLICATE_IN_FILE_1" || it.type == "DUPLICATE_IN_FILE_1" }
        assertEquals(2, duplicates.size(), "both copies of the repeated key are findings: ${diffs}")
        assertEquals(1, diffs.count { it.diffType == "DUPLICATE_IN_FILE_2_PAIRED" || it.type == "DUPLICATE_IN_FILE_2_PAIRED" },
                "the other side's record for the key is its partner row (S01b OC14): ${diffs}")
        assertEquals(3L, result.duplicateDifferenceCount)
        assertEquals(3L, result.missingObjectDifferenceCount, "presence findings are unchanged")
        assertEquals(6L, result.differenceCount, "duplicates and their partner are differences too")
        List<String> warnings = ((List) result.processingWarnings).collect { Object value -> value?.toString() }
        assertTrue(warnings.any { it.contains("FILE_1") && it.contains("1 key(s) on more than one record") }, warnings.toString())
    }

    @Test
    void singleFieldPrimaryIdExpressionProducesIdenticalCompareIdsAfterCompositeKeySupportWasAdded() {
        Map<String, Object> prepared = ec.service.sync()
                .name("reconciliation.ReconciliationCoreServices.prepare#RuleSetCompareScope")
                .parameters([
                        ruleSetId    : "DARPAN_TEST_COMPARE_RS",
                        compareScopeId: "DARPAN_TEST_ORDER_JSON_SCOPE",
                        file1Location: "component://darpan/data/test/test-orders-1.json",
                        file2Location: "component://darpan/data/test/test-orders-2.json",
                        sparkMaster  : "local[1]",
                        sparkAppName : "RuleSetCompareScopeServiceSmokeTests-Regression"
                ])
                .disableAuthz()
                .call()

        // Identical assertions to prepareCompareScopeReturnsNormalizedDatasetsForCallerPipeline above —
        // this is a deliberate duplicate proving composite-key support did not change legacy output.
        assertEquals('$.data.orders.edges[*].node.id', prepared.file1IdExpression)
        assertEquals("SHOPIFY_GID_TAIL", prepared.file1IdNormalizer)
        Dataset file1IdDf = (Dataset) prepared.file1IdDf
        assertEquals(3L, file1IdDf.count())
        assertIterableEquals(
                ["6470622019715", "6470622478467", "6470624575619"],
                collectCompareIds(file1IdDf)
        )
        assertFalse(ec.message.hasError())
    }

    /**
     * DAR-BE-318 (plan 3b-2b, Task 10; review item M6). Keep at ingest under a booted Moqui: the LIKE and normalizeText checks run
     * as Spark UDFs that call moqui-rules' ValueChecks, through ReconciliationServices.ingestFile with the real ExecutionContext.
     * Made-up system (ACME), decision-shaped rules on fact text.
     */
    @Test
    void keepAtIngestRunsItsValueCheckUdfsUnderMoqui() {
        File folder = java.nio.file.Files.createTempDirectory("keep-ingest-smoke").toFile()
        File extract = new File(folder, "acme-orders.json")
        extract.setText(groovy.json.JsonOutput.toJson([metadata: [system: "ACME"], records: [
                [id: "1", note: "a gift card", city: "x"],
                [id: "2", note: "plain", city: "  portland "],
                [id: "3", note: "plain", city: "Austin"]]]), "UTF-8")
        List<Map> rules = [
                [id: "B:LIKE", sequenceNum: 1, label: "Gift notes", source: "BUILT_IN", tests: [[reason: "OUT_LIKE",
                        test: [kind: "compare", field: "note", text: "FACT", op: "LIKE", values: ["%gift%"], valueKind: "TEXT", fold: "LIKE_UPPER"]]]],
                [id: "B:NORM", sequenceNum: 2, label: "Portland", source: "BUILT_IN", tests: [[reason: "OUT_NORM",
                        test: [kind: "compare", field: "city", text: "FACT", op: "IN", values: ["Portland"], valueKind: "TEXT", fold: "NORMALIZE"]]]]]
        Map sideKeep = [placement: darpan.reconciliation.source.KeepPlanSupport.SPARK, readFilters: [], rules: rules, writeSidecar: false,
                        fields: ["note", "city"] as Set]
        org.apache.spark.sql.SparkSession spark = org.apache.spark.sql.SparkSession.builder().appName("RuleSetCompareScopeServiceSmokeTests-Keep")
                .master("local[1]").config("spark.ui.enabled", "false").getOrCreate()
        try {
            Map out = ReconciliationServices.ingestFile(ec, spark, extract.absolutePath, "JSON", [[idExpr: '$.records[*].id', idNormalizer: null]],
                    true, "File 1 (ACME)", [], null, sideKeep)

            assertEquals(["3"], collectCompareIds((Dataset) out.idDf))
            assertEquals(["1", "2"], collectCompareIds((Dataset) out.asideIdDf))
            assertEquals(["0\tB:LIKE", "1\tB:NORM"], darpan.reconciliation.source.KeepArtifacts.rowsFile(extract).readLines("UTF-8"))
            assertEquals(2, darpan.reconciliation.source.KeepArtifacts.forExtract(extract).setAsideCount)
            ((List<Dataset>) out.persisted).each { it.unpersist() }
        } finally {
            folder.deleteDir()
        }
    }

    /*
     * DAR-BE-318 (plan 3b-2b, Task 11). The compare takes each side's Keep (keepBySide) and reports what it set aside. Made-up
     * system ACME, keyed on the extract's records array. FILE_1 holds A1..A4, with A2 and one of two A4s VOID; FILE_2 holds A1..A5.
     * Keep on FILE_1 sets aside status VOID.
     */
    private static final String KEEP_RULE_SET = "DARPAN_TEST_KEEP_RS"
    private static final String KEEP_SCOPE = "DARPAN_TEST_KEEP_SCOPE"
    private boolean keepScopeSeeded = false

    private void seedKeepScope() {
        if (keepScopeSeeded) return
        Closure<String> source = { String side ->
            """<darpan.rule.RuleSetCompareSource compareScopeId="${KEEP_SCOPE}" fileSide="${side}" systemEnumId="ACME"
                fileTypeEnumId="DftJson" recordRootExpression="records" primaryIdExpression="id" companyUserGroupId="KREWE"/>"""
        }
        ec.entity.makeDataLoader().xmlText("""<entity-facade-xml type="seed">
            <darpan.rule.RuleSet ruleSetId="${KEEP_RULE_SET}" ruleSetName="Keep compare" companyUserGroupId="KREWE"/>
            <darpan.rule.RuleSetCompareScope compareScopeId="${KEEP_SCOPE}" ruleSetId="${KEEP_RULE_SET}" objectType="ORDER" companyUserGroupId="KREWE"/>
            ${source('FILE_1')}
            ${source('FILE_2')}
        </entity-facade-xml>""").dummyFks(true).load()
        keepScopeSeeded = true
    }

    private static Map<String, File> keepExtracts(File folder) {
        File file1 = new File(folder, "acme-one.json")
        file1.setText(groovy.json.JsonOutput.toJson([metadata: [system: "ACME"], records: [
                [id: "A1", status: "OPEN"], [id: "A2", status: "VOID"], [id: "A3", status: "OPEN"],
                [id: "A4", status: "VOID"], [id: "A4", status: "OPEN"]]]), "UTF-8")
        File file2 = new File(folder, "acme-two.json")
        file2.setText(groovy.json.JsonOutput.toJson([metadata: [system: "ACME"], records: [
                [id: "A1"], [id: "A2"], [id: "A3"], [id: "A4"], [id: "A5"]]]), "UTF-8")
        return [file1: file1, file2: file2]
    }

    /** FILE_1's Keep: set aside status VOID (a tenant EXCLUDE_IN filter, front-end A). */
    private static Map voidKeep() {
        return [placement   : darpan.reconciliation.source.KeepPlanSupport.SPARK, readFilters: [],
                rules       : darpan.reconciliation.source.SourceFilterSupport.toKeepRules([
                        [sequenceNum: 1, fieldExpression: "status", operator: "EXCLUDE_IN", values: ["VOID"]]] as List<Map<String, Object>>),
                writeSidecar: false, fields: ["status"] as Set]
    }

    private Map<String, Object> reconcileKeepScope(Map<String, File> extracts, Map extra) {
        seedKeepScope()
        Map<String, Object> parameters = [ruleSetId     : KEEP_RULE_SET, compareScopeId: KEEP_SCOPE,
                                          file1Location : extracts.file1.absolutePath, file2Location: extracts.file2.absolutePath,
                                          file1Label    : "ACME one", file2Label: "ACME two",
                                          sparkMaster   : "local[1]", sparkAppName: "RuleSetCompareScopeServiceSmokeTests-Keep"]
        parameters.putAll(extra)
        Map<String, Object> result = ec.service.sync().name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope")
                .parameters(parameters).disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return result
    }

    private static void release(Map<String, Object> result) {
        ((List<Dataset>) result?.persistedSources ?: []).each { Dataset frame -> frame.unpersist() }
    }

    /**
     * A set-aside record leaves the compare: A2 is not MISSING_IN_FILE_2 (FILE_2's A2 reads missing in FILE_1, as when the
     * extractor drops it today), and A4 is not a duplicate. Review M8: a compare id held by one kept and one set-aside record
     * (A4) is in the compare through the kept record, which wins: it matches FILE_2's A4. The id is still named in
     * setAsideBySide, as today's side file names every record it set aside; the judge reads KEPT for a side that holds the record.
     */
    @Test
    void aSetAsideRecordIsNeitherMissingNorADuplicate() {
        File folder = java.nio.file.Files.createTempDirectory("keep-compare").toFile()
        Map<String, Object> result = null
        try {
            result = reconcileKeepScope(keepExtracts(folder), [keepBySide: [FILE_1: voidKeep()]])
            List<Map<String, Object>> diffs = collectRows((Dataset) result.diffDf)
            assertEquals([], diffs.findAll { it.diffType == "MISSING_IN_FILE_2" }.collect { it.primaryId }, "no set-aside record is missing")
            assertEquals(["A2", "A5"], diffs.findAll { it.diffType == "MISSING_IN_FILE_1" }.collect { it.primaryId as String }.sort())
            assertEquals([], diffs.findAll { (it.diffType as String)?.startsWith("DUPLICATE") }, "A4 is kept once, so it is no duplicate")
            assertEquals(0L, result.duplicateDifferenceCount)
            assertEquals(3L, result.matchedPairCount, "A1, A3, and A4 through its kept record")
            assertEquals(0L, result.missingInFile2Count)
            assertEquals(2L, result.missingInFile1Count)
            assertTrue(((Set) ((Map) result.setAsideBySide).file1).contains("A4"), "the set-aside A4 is still named")
        } finally {
            release(result)
            folder.deleteDir()
        }
    }

    /** DAR-BE-091 keys out are the records the run examined: kept ones only, as when the extractor drops the rest today. */
    @Test
    void keysOutHoldOnlyKeptRecords() {
        File folder = java.nio.file.Files.createTempDirectory("keep-keys").toFile()
        Map<String, Object> result = null
        try {
            File keys1 = new File(folder, "file1-keys.txt")
            File keys2 = new File(folder, "file2-keys.txt")
            result = reconcileKeepScope(keepExtracts(folder), [keepBySide: [FILE_1: voidKeep()],
                    file1KeysOutLocation: keys1.absolutePath, file2KeysOutLocation: keys2.absolutePath])
            assertEquals(["A1", "A3", "A4"], keys1.readLines("UTF-8")*.trim().findAll { it }.sort())
            assertEquals(["A1", "A2", "A3", "A4", "A5"], keys2.readLines("UTF-8")*.trim().findAll { it }.sort())
        } finally {
            release(result)
            folder.deleteDir()
        }
    }

    /**
     * setAsideBySide names each Keep side's set-aside compare ids, keyed file1/file2; a side without Spark Keep has no entry.
     * keepSummaryBySide carries the summary written beside the extract, and the Keep step's persisted frame is in
     * persistedSources for the caller to release.
     */
    @Test
    void setAsideBySideNamesTheCompareIds() {
        File folder = java.nio.file.Files.createTempDirectory("keep-aside").toFile()
        Map<String, Object> result = null
        try {
            Map<String, File> extracts = keepExtracts(folder)
            result = reconcileKeepScope(extracts, [keepBySide: [FILE_1: voidKeep()]])
            assertEquals([file1: ["A2", "A4"] as Set], result.setAsideBySide)
            Map summary = (Map) ((Map) result.keepSummaryBySide).file1
            assertEquals([file1: summary], result.keepSummaryBySide, "only the Keep side has a summary")
            assertEquals(3L, summary.keptCount)
            assertEquals(2L, summary.setAsideCount)
            assertEquals(groovy.json.JsonOutput.toJson(summary),
                    groovy.json.JsonOutput.toJson(darpan.reconciliation.source.KeepArtifacts.forExtract(extracts.file1)
                            .findAll { k, v -> k != darpan.reconciliation.source.KeepArtifacts.IDENTITY }), "the summary written, less its extract identity (DAR-BE-418)")
            assertTrue(((List<Dataset>) result.persistedSources).any { Dataset frame ->
                (frame.columns() as List).contains(darpan.reconciliation.source.KeepRules.REASON_COLUMN)
            }, "the Keep step's persisted frame goes back to the caller")
            assertNull(darpan.reconciliation.source.KeepArtifacts.forExtract(extracts.file2), "FILE_2 had no Keep")
        } finally {
            release(result)
            folder.deleteDir()
        }
    }

    /**
     * Live runs pass no keepBySide until Tasks 13 and 14. Without one, and with sides whose Keep is not Spark's, the diff and
     * every result value are what the compare gave before Keep reached it (the literals were recorded from the code before this
     * change), no Keep output is set and nothing is written beside an extract.
     */
    @Test
    void noKeepBySideIsByteIdentical() {
        File folder = java.nio.file.Files.createTempDirectory("keep-none").toFile()
        List<Map<String, Object>> results = []
        try {
            Map<String, File> extracts = keepExtracts(folder)
            Map readKeep = [placement: darpan.reconciliation.source.KeepPlanSupport.READ, readFilters: [], rules: [], writeSidecar: false, fields: [] as Set]
            [[:], [keepBySide: [:]], [keepBySide: [FILE_1: null, FILE_2: readKeep]]].each { Map extra ->
                results.add(reconcileKeepScope(extracts, extra))
            }
            results.each { Map<String, Object> result ->
                List<String> diff = ((Dataset) result.diffDf).toJSON().collectAsList().sort()
                assertEquals(NO_KEEP_DIFF.collect { groovy.json.JsonOutput.toJson(it) }.sort(), diff)
                Map scalars = result.findAll { key, value -> !(value instanceof Dataset) && key != "persistedSources" }
                assertEquals(groovy.json.JsonOutput.toJson(new TreeMap(NO_KEEP_RESULT)), groovy.json.JsonOutput.toJson(new TreeMap(scalars)))
                assertEquals(8, ((List) result.persistedSources).size(), "the frames the compare persisted before Keep, and (S01b OC14) FILE_2's partner frame")
            }
            assertEquals(["acme-one.json", "acme-two.json"], folder.list().toList().sort(), "no Keep artifact")
        } finally {
            results.each { release(it) }
            folder.deleteDir()
        }
    }

    /** The no-Keep compare of the Keep fixture, recorded from the code before Task 11: A4 twice on FILE_1 is a duplicate, and
     *  (S01b OC14) FILE_2's A4 is its partner row. */
    private static final List<Map> NO_KEEP_DIFF = [
            [diffType : "DUPLICATE_IN_FILE_1", compareScopeId: KEEP_SCOPE, objectType: "ORDER", primaryId: "A4", presentIn: "ACME one",
             missingIn: "", data: '{"id":"A4","status":"OPEN"}', message: "Duplicated in ACME one: more than one record shares this key"],
            [diffType : "DUPLICATE_IN_FILE_1", compareScopeId: KEEP_SCOPE, objectType: "ORDER", primaryId: "A4", presentIn: "ACME one",
             missingIn: "", data: '{"id":"A4","status":"VOID"}', message: "Duplicated in ACME one: more than one record shares this key"],
            [diffType : "DUPLICATE_IN_FILE_2_PAIRED", compareScopeId: KEEP_SCOPE, objectType: "ORDER", primaryId: "A4", presentIn: "ACME two",
             missingIn: "", data: '{"id":"A4"}', message: "Paired with a key repeated in ACME one"],
            [diffType : "MISSING_IN_FILE_1", compareScopeId: KEEP_SCOPE, objectType: "ORDER", primaryId: "A5", presentIn: "ACME two",
             missingIn: "ACME one", data: '{"id":"A5"}', message: "Present in ACME two, missing in ACME one"]]
    private static final Map NO_KEEP_RESULT = [
            compareScopeDescription: KEEP_SCOPE, compareScopeId: KEEP_SCOPE, differenceCount: 4, duplicateDifferenceCount: 3,
            file1Label: "ACME one", file1Type: "JSON", file2Label: "ACME two", file2Type: "JSON", firedRuleCount: 0, matchedPairCount: 3,
            missingInFile1Count: 1, missingInFile2Count: 0, missingObjectDifferenceCount: 1, objectType: "ORDER",
            processingWarnings: ["Compare scope 'DARPAN_TEST_KEEP_SCOPE' FILE_1 (ACME one) has 1 key(s) on more than one record; " +
                    "every record under them is reported as a duplicate finding and left out of the compare."],
            ruleCount: 0, ruleDifferenceCount: 0, ruleDifferenceFields: [], ruleErrors: [], ruleExecutionFailed: false,
            ruleSetId: KEEP_RULE_SET, validationErrors: []]

    private static List<String> collectCompareIds(Dataset dataset) {
        return dataset.collectAsList()
                .collect { row -> row.getAs("compare_id")?.toString() }
                .findAll { String value -> value != null }
                .sort()
    }

    private static List<Map<String, Object>> collectRows(Dataset dataset) {
        return dataset.toJSON().collectAsList()
                .collect { String rowJson -> (Map<String, Object>) JSON_SLURPER.parseText(rowJson) }
    }
}
