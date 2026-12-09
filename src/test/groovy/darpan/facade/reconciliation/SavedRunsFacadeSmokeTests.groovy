package darpan.facade.reconciliation

import darpan.reconciliation.core.JsonIdPathSupport
import darpan.config.DarpanSettings

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.source.SourceFilterSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SavedRunsFacadeSmokeTests {
    private static final String TEST_USER_ID = "TEST_CUSTOMER_USER"
    private static final String SAME_TENANT_USER_ID = "TEST_KREWE_VIEWER"
    private static final String OUTSIDE_TENANT_USER_ID = "TEST_GORJANA_EDITOR"
    private static final String KREWE = "KREWE"
    private static final String GORJANA = "GORJANA"
    private static final Timestamp TEST_FROM_DATE = Timestamp.valueOf("2026-04-23 00:00:00")

    private ExecutionContext ec

    // Task 7: (ruleSetId, compareScopeId) pairs from createRuleSetRun(), cleaned up after each test so
    // these throwaway fixtures don't linger in the shared PER_CLASS DB and shift the unfiltered,
    // paginated list#SavedRuns ordering other tests in this file (e.g.
    // csvRunCanBeCreatedListedAndExecutedThroughTheSavedRunFacade's "OrderIdSchemaMap" page-1 check)
    // depend on.
    private final List<Map<String, String>> ruleSetRunFixturesToCleanUp = []

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "saved-runs-facade-smoke")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        // Registers the SHOPIFY_RETURN_REFS / OMS_RETURNS (and other endpoint-specific) system enum
        // rows that create#RuleSetRun validates file{n}SystemEnumId against — AutomationSeedData.xml
        // only carries the canonical OMS/SHOPIFY/NETSUITE/SAPI rows.
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SourceSystemConnectorSeedData.xml")
        // The API sources' SystemMessageRemote rows (HOTWAX_ORDERS_API, SHOPIFY_REMOTE): a deploy loads them with every
        // darpan-seed file (loadDarpanUpgradeData); this harness loads seed files one by one.
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SystemMessageRemoteSeedData.xml")
        ReconciliationSmokeTestSupport.seedSchemaBackedCsvMappingFixtures(ec)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearErrors() {
        ec.message.clearErrors()
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
        ec.message.clearErrors()
    }

    @AfterEach
    void cleanUpRuleSetRunFixtures() {
        // finally-clear so one bad entry can never poison every later test's cleanup pass — leaving a
        // stale entry in this PER_CLASS-shared list would otherwise re-throw on every subsequent test.
        try {
            ruleSetRunFixturesToCleanUp.each { Map<String, String> ids ->
                deleteRuleSetRunEntities(ids.ruleSetId, ids.compareScopeId)
            }
        } finally {
            ruleSetRunFixturesToCleanUp.clear()
        }
    }

    @Test
    void savedRunConfigTypeResolvesArbitrarySystemFromRegistry() {
        // Phase 3 (DAR-295): the saved-run expectedSourceConfigType now comes from a SourceSystemConnector
        // row, not a hardcoded switch — a brand-new system with no code branch resolves from data alone.
        ec.entity.makeValue(darpan.reconciliation.automation.SourceSystemConnectorSupport.ENTITY_NAME)
                .setAll([
                        systemEnumId            : "ACME3",
                        expectedSourceConfigType: "ACME_AUTH",
                        systemAliases           : "ACME3",
                        enabled                 : "Y",
                ])
                .create()
        assertEquals("ACME_AUTH", ReconciliationSavedRunSupport.expectedSourceConfigType(ec, "ACME3"))
        // canonical SHOPIFY/NETSUITE stay byte-identical (now sourced from the registry). HotWax is read through its
        // GraphQL endpoints only (DAR-BE-052): OMS is the family, with no connector of its own.
        assertNull(ReconciliationSavedRunSupport.expectedSourceConfigType(ec, "OMS"))
        assertEquals("HOTWAX_OMS_GQL", ReconciliationSavedRunSupport.expectedSourceConfigType(ec, "OMS_GQL"))
        assertEquals(ReconciliationSavedRunSupport.SOURCE_CONFIG_TYPE_SHOPIFY_AUTH,
                ReconciliationSavedRunSupport.expectedSourceConfigType(ec, "SHOPIFY"))
        assertEquals(ReconciliationSavedRunSupport.SOURCE_CONFIG_TYPE_NETSUITE_AUTH,
                ReconciliationSavedRunSupport.expectedSourceConfigType(ec, "NETSUITE"))
        assertNull(ReconciliationSavedRunSupport.expectedSourceConfigType(ec, "SAPI"))
    }

    @Test
    void savedRunCarriesScopeModeSoASingleSidedRunIsDistinguishableFromABrokenTwoSidedOne() {
        // darpan-ui cannot tell "single-sided by design" from "two-sided, FILE_2 row missing" by
        // counting system options - both are one. Without scopeMode on the wire buildRuleSetDraft
        // returned null for a valid EVALUATE run, and that null is what sent the settings gear into
        // the mapping editor, where it asked for a ReconciliationMapping that never existed.
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([
                        runName           : "Scope Mode Probe",
                        file1SystemEnumId : "OMS",
                        file2SystemEnumId : "SHOPIFY",
                        file1CompareColumn: "order_id",
                        file2CompareColumn: "order_id",
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())

        String ruleSetId = createResult.savedRun.ruleSetId
        String compareScopeId = createResult.savedRun.compareScopeId
        ruleSetRunFixturesToCleanUp.add([ruleSetId: ruleSetId, compareScopeId: compareScopeId])

        // A scope created without an explicit mode reads as COMPARE rather than as null, so the UI
        // never has to treat "absent" as a third state.
        assertEquals("COMPARE", createResult.savedRun.scopeMode)
        assertEquals("COMPARE", findSavedRunRow(ruleSetId)?.scopeMode)

        // Turn it into a genuine single-sided run: EVALUATE *and* one source. Flipping only the mode
        // is not a shortcut - RuleSetCompareScopeAdapter.resolveActiveSides rejects an EVALUATE scope
        // that still carries a FILE_2, resolveRuleSetRun then returns no savedRun at all, and the run
        // vanishes from the list rather than appearing with the wrong mode. That refusal is correct,
        // and it is why this test has to build the real shape.
        ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId).condition("fileSide", "FILE_2")
                .useCache(false).one()?.delete()
        def scope = ec.entity.find("darpan.rule.RuleSetCompareScope")
                .condition("compareScopeId", compareScopeId).useCache(false).one()
        scope.scopeMode = "EVALUATE"
        scope.update()

        Map<String, Object> singleSided = findSavedRunRow(ruleSetId)
        assertNotNull(singleSided, "a valid EVALUATE run must still be listed")
        assertEquals("EVALUATE", singleSided.scopeMode)
        // One source on the wire is exactly the shape darpan-ui cannot read without scopeMode.
        assertEquals(1, ((List) singleSided.systemOptions).size())
    }

    private Map<String, Object> findSavedRunRow(String ruleSetId) {
        Map<String, Object> listResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#SavedRuns")
                .parameters([pageIndex: 0, pageSize: 200, query: ""])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        return ((List<Map<String, Object>>) (listResult.savedRuns ?: []))
                .find { Map<String, Object> row -> row.ruleSetId == ruleSetId }
    }

    /**
     * DAR-BE-135: one() on the full PK drops findTenantScoped's tenant pin, so resolveRuleSetRun's owner
     * check on the row is the only gate. Another tenant must get exactly what a missing id gets.
     */
    @Test
    void anotherTenantsRunResolvesExactlyLikeAMissingOne() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([runName: "Cross Tenant Resolve", file1SystemEnumId: "OMS", file2SystemEnumId: "SHOPIFY",
                             file1CompareColumn: "order_id", file2CompareColumn: "order_id"])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String
        assertNotNull(ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId).savedRun, "the owner sees its run")

        loginAsTenantUser(OUTSIDE_TENANT_USER_ID, "test.gorjana.editor", GORJANA, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)

        assertEquals([savedRun: null, error: null], ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId))
        assertEquals([savedRun: null, error: null], ReconciliationSavedRunSupport.resolveRuleSetRun(ec, "RS_NO_SUCH_RUN"))
    }

    @Test
    void csvRunCanBeCreatedListedAndExecutedThroughTheSavedRunFacade() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([
                        runName           : "CSV Order Compare",
                        file1SystemEnumId : "OMS",
                        file2SystemEnumId : "SHOPIFY",
                        file1CompareColumn: "order_id",
                        file2CompareColumn: "order_id",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("CSV Order Compare", createResult.savedRun.runName)
        assertEquals("ruleset", createResult.savedRun.runType)
        assertNotNull(createResult.savedRun.savedRunId)
        assertNotNull(createResult.savedRun.ruleSetId)
        assertNotNull(createResult.savedRun.compareScopeId)
        assertTrue((createResult.savedRun.compareScopeId as String) ==~ /CS_\d+/, createResult.savedRun.compareScopeId as String)
        assertEquals("CSV compare scope for CSV Order Compare", createResult.savedRun.compareScopeDescription)
        assertEquals("OMS", createResult.savedRun.defaultFile1SystemEnumId)
        assertEquals("SHOPIFY", createResult.savedRun.defaultFile2SystemEnumId)
        assertEquals(null, ec.entity.find("darpan.rule.RuleSetCompareScope")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .useCache(false)
                .one()
                ?.objectType)

        Map<String, Object> listResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#SavedRuns")
                .parameters([
                        pageIndex: 0,
                        pageSize : 20,
                        query    : "",
                ])
                .disableAuthz()
                .call()

        List<Map<String, Object>> savedRuns = (List<Map<String, Object>>) (listResult.savedRuns ?: [])
        assertTrue(savedRuns.any { Map<String, Object> row -> row.savedRunId == createResult.savedRun.savedRunId })
        // DAR-OPS-029 OC21: a legacy mapping is not a saved run any more (the seeded OrderIdSchemaMap stays a mapping).
        assertFalse(savedRuns.any { Map<String, Object> row -> row.savedRunId == "OrderIdSchemaMap" })

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\nA200\nA300\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\nA300\nA400\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(createResult.savedRun.savedRunId, runResult.runResult.savedRunId)
        assertEquals("ruleset", runResult.runResult.runType)
        assertEquals("OMS", runResult.runResult.file1SystemEnumId)
        assertEquals("SHOPIFY", runResult.runResult.file2SystemEnumId)
        assertTrue(((List) runResult.runResult.validationErrors).isEmpty())
        assertTrue(((List) runResult.runResult.processingWarnings).isEmpty())
        assertEquals(createResult.savedRun.savedRunId, runResult.runResult.generatedOutput.savedRunId)
        assertEquals(createResult.savedRun.savedRunId, runResult.runResult.generatedOutput.ruleSetId)
        assertEquals("CSV compare scope for CSV Order Compare", runResult.runResult.generatedOutput.compareScopeDescription)
        assertEquals(2L, runResult.runResult.generatedOutput.totalDifferences)
        assertEquals(1L, runResult.runResult.generatedOutput.onlyInFile1Count)
        assertEquals(1L, runResult.runResult.generatedOutput.onlyInFile2Count)
        // DAR-OPS-029 S99-014: the upload rule-set branch answers like the API branch, so the run notification can name the
        // mismatching fields and a rule failure reads FAILED (it dropped ruleDifferenceFields and the status).
        assertTrue(runResult.runResult.containsKey("ruleDifferenceFields"), "upload runResult carries ruleDifferenceFields")
        assertEquals([], runResult.runResult.ruleDifferenceFields)
        assertEquals("AUT_STAT_SUCCESS", runResult.runResult.statusEnumId)

        def manifest = ec.entity.find("darpan.reconciliation.ReconciliationRunResult")
                .condition("reconciliationRunResultId", runResult.runResult.reconciliationRunResultId as String)
                .disableAuthz()
                .useCache(false)
                .one()
        assertNotNull(manifest)
        assertEquals("AUT_STAT_SUCCESS", manifest.statusEnumId)
        assertNotNull(manifest.startedDate)
        assertNotNull(manifest.completedDate)
        assertEquals(runResult.runResult.generatedOutput.fileName, manifest.resultDataManagerPath)

        Map<String, Object> outputListResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#GeneratedOutputs")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        pageIndex : 0,
                        pageSize  : 10,
                        query     : "",
                ])
                .disableAuthz()
                .call()

        List<Map<String, Object>> generatedOutputs = (List<Map<String, Object>>) (outputListResult.generatedOutputs ?: [])
        assertTrue(generatedOutputs.size() >= 1)
        Map<String, Object> matchingOutput = generatedOutputs.find { Map<String, Object> row ->
            row.fileName == runResult.runResult.generatedOutput.fileName
        }
        assertNotNull(matchingOutput)
        assertEquals(createResult.savedRun.savedRunId, matchingOutput.savedRunId)
        assertEquals("ruleset", matchingOutput.savedRunType)
    }

    @Test
    void ruleSetRunCreationCanonicalizesLegacySystemAliasesBeforePersistingCompareSources() {
        deleteLegacySystemSourceAliases()

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Recon",
                        file1SystemEnumId       : "DarSysOms",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "DarSysShopify",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        // DAR-BE-135: minted ids, never derived from the run name.
        assertTrue((createResult.savedRun.savedRunId as String) ==~ /RS_\d+/, createResult.savedRun.savedRunId as String)
        assertTrue((createResult.savedRun.compareScopeId as String) ==~ /CS_\d+/, createResult.savedRun.compareScopeId as String)
        assertEquals("OMS", createResult.savedRun.defaultFile1SystemEnumId)
        assertEquals("SHOPIFY", createResult.savedRun.defaultFile2SystemEnumId)

        List sources = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .useCache(false)
                .list() ?: []
        assertEquals("OMS", sources.find { it.fileSide == "FILE_1" }?.systemEnumId)
        assertEquals("SHOPIFY", sources.find { it.fileSide == "FILE_2" }?.systemEnumId)
    }

    @Test
    void ruleSetRunChildrenCarryDenormalizedTenantStampAndSweepBackfills() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Tenant Stamp",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [[ruleText: "status is 'Pending'", severity: "HIGH"]],
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String compareScopeId = createResult.savedRun.compareScopeId as String
        String ruleSetId = createResult.savedRun.ruleSetId as String

        // MACH P1: children carry the denormalized owning-tenant stamp from the parent RuleSet.
        def ruleSet = ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", ruleSetId).useCache(false).one()
        assertEquals(KREWE, ruleSet.companyUserGroupId)
        def scope = ec.entity.find("darpan.rule.RuleSetCompareScope").condition("compareScopeId", compareScopeId).useCache(false).one()
        assertEquals(KREWE, scope.companyUserGroupId)
        List sources = ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", compareScopeId).useCache(false).list()
        assertEquals(2, sources.size())
        sources.each { assertEquals(KREWE, it.companyUserGroupId) }
        List rules = ec.entity.find("darpan.rule.Rule").condition("ruleSetId", ruleSetId).useCache(false).list()
        assertFalse(rules.isEmpty())
        rules.each { assertEquals(KREWE, it.companyUserGroupId) }

        // Backfill sweep heals rows created before the stamp existed.
        scope.set("companyUserGroupId", null).update()
        sources.each { it.set("companyUserGroupId", null).update() }
        rules.each { it.set("companyUserGroupId", null).update() }
        Map<String, Object> sweepResult = ec.service.sync()
                .name("reconciliation.ReconciliationRuleEngineServices.sweep#RuleChildTenantStamps")
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertTrue(((sweepResult.stampedCount ?: 0) as Integer) >= 3 + rules.size(),
                "sweep should stamp the nulled scope + sources + rules; got ${sweepResult.stampedCount}")
        assertEquals(KREWE, ec.entity.find("darpan.rule.RuleSetCompareScope")
                .condition("compareScopeId", compareScopeId).useCache(false).one().companyUserGroupId)
        ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", compareScopeId)
                .useCache(false).list().each { assertEquals(KREWE, it.companyUserGroupId) }
        ec.entity.find("darpan.rule.Rule").condition("ruleSetId", ruleSetId)
                .useCache(false).list().each { assertEquals(KREWE, it.companyUserGroupId) }
    }

    @Test
    void jsonRuleSetRunAcceptsLegacySchemaSystemAliasesAndPersistsCanonicalSources() {
        upsertLegacySystemSourceAliases()
        String previousShopifySystemEnumId = updateJsonSchemaSystemEnumId("test-shopify-orders.schema.json", "DarSysShopify")
        String previousOmsSystemEnumId = updateJsonSchemaSystemEnumId("test-oms-orders.schema.json", "DarSysOms")

        try {
            Map<String, Object> createResult = ec.service.sync()
                    .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                    .parameters([
                            runName                 : "JSON Legacy Schema Alias Compare",
                            file1SystemEnumId       : "SHOPIFY",
                            file1FileTypeEnumId     : "DftJson",
                            file1SchemaFileName     : "test-shopify-orders.schema.json",
                            file1PrimaryIdExpression: '$.data.orders.edges[0].node.id|SHOPIFY_GID_TAIL',
                            file2SystemEnumId       : "OMS",
                            file2FileTypeEnumId     : "DftJson",
                            file2SchemaFileName     : "test-oms-orders.schema.json",
                            file2PrimaryIdExpression: '$.orders[0].order_id',
                            rules                   : [],
                    ])
                    .disableAuthz()
                    .call()

            assertFalse(ec.message.hasError(), ec.message.errors?.toString())
            assertEquals("SHOPIFY", createResult.savedRun.defaultFile1SystemEnumId)
            assertEquals("OMS", createResult.savedRun.defaultFile2SystemEnumId)

            List sources = ec.entity.find("darpan.rule.RuleSetCompareSource")
                    .condition("compareScopeId", createResult.savedRun.compareScopeId)
                    .useCache(false)
                    .list() ?: []
            assertEquals("SHOPIFY", sources.find { it.fileSide == "FILE_1" }?.systemEnumId)
            assertEquals("OMS", sources.find { it.fileSide == "FILE_2" }?.systemEnumId)
        } finally {
            updateJsonSchemaSystemEnumId("test-shopify-orders.schema.json", previousShopifySystemEnumId)
            updateJsonSchemaSystemEnumId("test-oms-orders.schema.json", previousOmsSystemEnumId)
            deleteLegacySystemSourceAliases()
        }
    }

    @Test
    void ruleSetRunResolverCanonicalizesLegacyStoredSystemAliasesForDefaultsAndApiMetadata() {
        upsertAutomationSourceTypeApi()
        upsertLegacySystemSourceAliases()
        seedOmsRestSourceConfig(KREWE, "KREWE_OMS_LEGACY")

        String savedRunId = null
        String compareScopeId = null
        try {
            Map<String, Object> createResult = ec.service.sync()
                    .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                    .parameters([
                            runName                   : "Legacy Source Alias",
                            file1SystemEnumId         : "OMS_GQL",
                            file1SourceTypeEnumId     : "AUT_SRC_API",
                            file1SystemMessageRemoteId: "HOTWAX_ORDERS_API",
                            file1SourceConfigId       : "KREWE_OMS_LEGACY",
                            file1PrimaryIdExpression  : "\$.records[*].orderId",
                            file2SystemEnumId         : "SHOPIFY",
                            file2FileTypeEnumId       : "DftCsv",
                            file2PrimaryIdExpression  : "order_id",
                            rules                     : [],
                    ])
                    .disableAuthz()
                    .call()

            assertFalse(ec.message.hasError(), ec.message.errors?.toString())
            savedRunId = createResult.savedRun.savedRunId as String
            compareScopeId = createResult.savedRun.compareScopeId as String
            updateCompareSourceSystemEnumId(compareScopeId, "FILE_1", "DarSysOms")
            updateCompareSourceSystemEnumId(compareScopeId, "FILE_2", "DarSysShopify")

            Map<String, Object> resolved = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId)
            assertNull(resolved.error)
            assertEquals("OMS", resolved.savedRun.defaultFile1SystemEnumId)
            assertEquals("SHOPIFY", resolved.savedRun.defaultFile2SystemEnumId)
            Map<String, Object> file1Option = ((List<Map<String, Object>>) resolved.savedRun.systemOptions).find { it.fileSide == "FILE_1" }
            Map<String, Object> file2Option = ((List<Map<String, Object>>) resolved.savedRun.systemOptions).find { it.fileSide == "FILE_2" }
            assertEquals("OMS", file1Option.enumId)
            assertEquals("SHOPIFY", file2Option.enumId)
            assertEquals("HOTWAX_OMS_GQL", file1Option.sourceConfigType)
        } finally {
            if (savedRunId && compareScopeId) {
                deleteRuleSetRunEntities(savedRunId, compareScopeId)
            }
            deleteLegacySystemSourceAliases()
        }
    }

    @Test
    void apiSourceConfigResolutionCanonicalizesLegacySystemAliases() {
        // HotWax has no legacy alias left to resolve (its REST row is gone, DAR-BE-052), so Shopify carries the case.
        seedShopifyAuthConfig(KREWE, "KREWE_SHOPIFY_ALIAS")

        Map<String, Object> resolution = ReconciliationSavedRunSupport.resolveApiSourceConfig(
                ec,
                "file1",
                "DarSysShopify",
                "KREWE_SHOPIFY_ALIAS",
                null
        )

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("KREWE_SHOPIFY_ALIAS", resolution.sourceConfigId)
        assertEquals("SHOPIFY_AUTH", resolution.sourceConfigType)
    }

    @Test
    void generatedOutputsAreSharedWithinTenantAndDeniedAcrossTenants() {
        Map<String, Object> runResult = createAndRunCsvSavedRun("CSV Tenant Shared Result")
        String savedRunId = runResult.runResult.savedRunId as String
        String outputFileName = runResult.runResult.generatedOutput.fileName as String
        assertTrue(outputFileName.startsWith("reconciliation-runs/${savedRunId}/"))

        loginAsTenantUser(
                SAME_TENANT_USER_ID,
                "test.krewe.viewer",
                KREWE,
                TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID
        )

        Map<String, Object> sameTenantListResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#GeneratedOutputs")
                .parameters([
                        savedRunId: savedRunId,
                        pageIndex : 0,
                        pageSize  : 10,
                        query     : "",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        List<Map<String, Object>> sameTenantOutputs = (List<Map<String, Object>>) (sameTenantListResult.generatedOutputs ?: [])
        assertTrue(sameTenantOutputs.any { Map<String, Object> row -> row.fileName == outputFileName })

        Map<String, Object> sameTenantGetResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.get#GeneratedOutput")
                .parameters([fileName: outputFileName, format: "json"])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(true, sameTenantGetResult.ok)
        assertEquals(outputFileName, sameTenantGetResult.outputFile.fileName)
        assertEquals("FILES", sameTenantGetResult.outputFile.sourceDetails.mode)
        List<Map<String, Object>> sourceFiles = (List<Map<String, Object>>) sameTenantGetResult.outputFile.sourceDetails.files
        assertEquals(2, sourceFiles.size())
        assertEquals("orders-1.csv", sourceFiles[0].fileName)
        assertEquals("orders-2.csv", sourceFiles[1].fileName)
        assertTrue((sourceFiles[0].filePath as String).startsWith("reconciliation-runs/${savedRunId}/"))

        String sourceFilePath = sourceFiles[0].filePath as String
        Map<String, Object> sameTenantSourceDownloadResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.get#GeneratedOutput")
                .parameters([fileName: sourceFilePath, format: "csv"])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(true, sameTenantSourceDownloadResult.ok)
        assertEquals(sourceFilePath, sameTenantSourceDownloadResult.outputFile.fileName)
        assertEquals("orders-1.csv", sameTenantSourceDownloadResult.outputFile.downloadFileName)
        assertTrue((sameTenantSourceDownloadResult.outputFile.contentText as String).contains("A100"))

        loginAsTenantUser(
                OUTSIDE_TENANT_USER_ID,
                "test.gorjana.editor",
                GORJANA,
                TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID
        )

        Map<String, Object> outsideTenantListResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#GeneratedOutputs")
                .parameters([
                        savedRunId: savedRunId,
                        pageIndex : 0,
                        pageSize  : 10,
                        query     : "",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertFalse(((List<Map<String, Object>>) (outsideTenantListResult.generatedOutputs ?: []))
                .any { Map<String, Object> row -> row.fileName == outputFileName })

        Map<String, Object> outsideTenantGetResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.get#GeneratedOutput")
                .parameters([fileName: outputFileName, format: "json"])
                .disableAuthz()
                .call()

        assertEquals(false, outsideTenantGetResult.ok)
        // DAR-BE-135: another tenant's output answers exactly as a missing one does.
        assertTrue((outsideTenantGetResult.errors ?: []).join(" ").contains("was not found"), outsideTenantGetResult.errors?.toString())

        ec.message.clearErrors()
        Map<String, Object> outsideTenantSourceDownloadResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.get#GeneratedOutput")
                .parameters([fileName: sourceFilePath, format: "csv"])
                .disableAuthz()
                .call()

        assertEquals(false, outsideTenantSourceDownloadResult.ok)
        assertTrue((outsideTenantSourceDownloadResult.errors ?: []).join(" ").contains("was not found"),
                outsideTenantSourceDownloadResult.errors?.toString())

        ec.message.clearErrors()
        Map<String, Object> outsideTenantDeleteResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.delete#GeneratedOutput")
                .parameters([fileName: outputFileName])
                .disableAuthz()
                .call()

        assertEquals(false, outsideTenantDeleteResult.ok)
        assertEquals(["Generated output '${outputFileName}' was not found.".toString()], outsideTenantDeleteResult.errors)

        ec.message.clearErrors()
        loginAsTenantUser(
                SAME_TENANT_USER_ID,
                "test.krewe.viewer",
                KREWE,
                TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID
        )

        Map<String, Object> stillVisibleResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.get#GeneratedOutput")
                .parameters([fileName: outputFileName, format: "json"])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(true, stillVisibleResult.ok)

        // DAR-BE-265: each served download is attributed to its user and tenant, with the file and format and no contents;
        // the refused cross-tenant reads leave no row.
        List<Map> exports = ec.entity.find("darpan.admin.DataExportLog").condition("resourceRef", EntityCondition.IN, [outputFileName, sourceFilePath])
                .orderBy("dataExportLogId").disableAuthz().useCache(false).list()*.getMap()
        assertEquals([[SAME_TENANT_USER_ID, KREWE, outputFileName, "json"], [SAME_TENANT_USER_ID, KREWE, sourceFilePath, "csv"],
                      [SAME_TENANT_USER_ID, KREWE, outputFileName, "json"]],
                exports.collect { [it.userId, it.companyUserGroupId, it.resourceRef, it.format] })
        assertTrue(exports.every { it.resourceType == "GENERATED_OUTPUT" && (it.byteCount as Long) > 0 && it.eventTimestamp != null })
        assertFalse(exports.any { it.userId == OUTSIDE_TENANT_USER_ID })
    }

    /**
     * Characterization: the paginated differences read shares getGeneratedOutput's file-name checks and
     * its found/tenant-access checks, message for message.
     */
    @Test
    void generatedOutputDifferencesValidatesTheFileAndScopesItToTheTenant() {
        Map<String, Object> runResult = createAndRunCsvSavedRun("CSV Differences Paging Result")
        String savedRunId = runResult.runResult.savedRunId as String
        String outputFileName = runResult.runResult.generatedOutput.fileName as String

        Closure<Map<String, Object>> differences = { Object fileName ->
            ec.message.clearErrors()
            return ReconciliationOutputSupport.getGeneratedOutputDifferences(ec, fileName, 0, 10, null, null, null, true)
        }

        Map<String, Object> missingName = differences("")
        assertEquals(false, missingName.ok)
        assertEquals(["fileName is required"], missingName.errors)

        Map<String, Object> invalidName = differences("../outside.json")
        assertEquals(false, invalidName.ok)
        assertEquals(["fileName is invalid"], invalidName.errors)

        String absentResult = "reconciliation-runs/${savedRunId}/absent-result.json".toString()
        Map<String, Object> notFound = differences(absentResult)
        assertEquals(false, notFound.ok)
        assertEquals(["Generated output '${absentResult}' was not found.".toString()], notFound.errors)

        Map<String, Object> found = differences(outputFileName)
        assertEquals(true, found.ok, found.errors?.toString())
        assertEquals(outputFileName, found.outputFile.fileName)
        // DAR-BE-384: the result names its run, so an old long link becomes the run's short one with no list read.
        assertEquals(runResult.runResult.reconciliationRunResultId as String, found.metadata.reconciliationRunResultId)
        assertEquals("json", found.outputFile.sourceFormat)
        assertTrue(found.differences instanceof List)
        assertNotNull(found.summary)
        // DAR-BE-404: the run's counts record beside the summary (the result page's tiles read it as-is): the run row's
        // total, split into buckets that add up to it, and the same through the facade's declared out-parameter
        Map counts = (Map) found.counts
        def row = ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("reconciliationRunResultId",
                runResult.runResult.reconciliationRunResultId).disableAuthz().useCache(false).one()
        assertEquals(row.differenceCount as Long, counts.total as Long, counts.toString())
        // the run stored its whole record: rule and duplicate counts, buckets that add up to the stored total
        assertNotNull(row.ruleDifferenceCount)
        assertNotNull(row.duplicateDifferenceCount)
        assertEquals(row.differenceCount as Long, ["onlyInFile1Count", "onlyInFile2Count", "ruleDifferenceCount", "duplicateDifferenceCount"]
                .sum { (row.get(it) ?: 0) as long })
        assertEquals(counts.total as Long, [counts.missingInFile1, counts.missingInFile2, counts.rule, counts.duplicate].sum { (it ?: 0) as long })
        assertEquals(true, counts.twoSided)
        assertEquals(row.onlyInFile2Count as Long, counts.missingInFile1 as Long)
        ec.message.clearErrors()
        Map viaFacade = ec.service.sync().name("facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences")
                .parameters([fileName: outputFileName]).disableAuthz().call()
        assertEquals(counts, viaFacade.counts)
        // DAR-BE-427: the expected facet and filter reach the page through the facade (this run concludes nothing expected)
        assertEquals(0, viaFacade.expectedCount)
        assertEquals([false], ((List<Map>) viaFacade.differences)*.expected.unique())
        Map onlyExpected = ec.service.sync().name("facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences")
                .parameters([fileName: outputFileName, expected: "only"]).disableAuthz().call()
        assertEquals([], onlyExpected.differences)
        Map counting = ec.service.sync().name("facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences")
                .parameters([fileName: outputFileName, expected: "exclude"]).disableAuthz().call()
        assertEquals(((List<Map>) viaFacade.differences)*.recordId, ((List<Map>) counting.differences)*.recordId)

        // DAR-BE-450: a record acknowledged on the saved run reads acknowledged, with its note, on this run's records; the
        // state pills count it and the acknowledged pill lists it alone. The remind days come with the facets.
        List<Map> rows = (List<Map>) found.differences
        assertFalse(rows.isEmpty(), "the run has records to acknowledge")
        assertEquals([open: found.totalDifferences, acknowledged: 0, all: found.totalDifferences], found.stateCounts)
        assertEquals(DarpanSettings.intValue('audit.acknowledge.remindDays'), found.remindDays)
        String heldKey = rows[0].recordId as String
        ec.service.sync().name("facade.ReconciliationFacadeServices.acknowledge#RunRecord")
                .parameters([savedRunId: savedRunId, recordKey: heldKey, note: "known"]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        try {
            Map held = ec.service.sync().name("facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences")
                    .parameters([fileName: outputFileName, state: "acknowledged"]).call()
            assertEquals([heldKey], ((List<Map>) held.differences)*.recordId)
            Map heldRow = ((List<Map>) held.differences)[0]
            assertEquals(true, heldRow.acknowledged)
            assertEquals("known", (heldRow.acknowledgement as Map).note)
            assertEquals(1, (held.stateCounts as Map).acknowledged)
            Map open = ec.service.sync().name("facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences")
                    .parameters([fileName: outputFileName, state: "open", pageSize: 500]).call()
            assertFalse(((List<Map>) open.differences)*.recordId.contains(heldKey))
        } finally {
            ec.service.sync().name("facade.ReconciliationFacadeServices.delete#RunRecordAcknowledgement")
                    .parameters([savedRunId: savedRunId, recordKey: heldKey]).call()
            ec.message.clearErrors()
        }

        // DAR-BE-413: a cut-off result is refused by the page and by both downloads, never served as a smaller result.
        File resultFile = OutputPathSupport.resolveGeneratedOutputArtifactFile(ec, outputFileName)
        String wholeText = resultFile.getText("UTF-8")
        try {
            resultFile.setText(wholeText.substring(0, wholeText.indexOf("\"differences\":[") + 15), "UTF-8")
            Map<String, Object> cutPage = differences(outputFileName)
            assertEquals(false, cutPage.ok)
            assertTrue((cutPage.errors ?: []).join(" ").contains("cannot be shown"), cutPage.errors?.toString())
            assertNull(cutPage.differences)
            ["csv", "json"].each { String format ->
                ec.message.clearErrors()
                Map<String, Object> cutDownload = ReconciliationOutputSupport.getGeneratedOutput(ec, outputFileName, format)
                assertEquals(false, cutDownload.ok, format)
                assertNull(cutDownload.outputFile, format)
            }
        } finally {
            resultFile.setText(wholeText, "UTF-8")
            ec.message.clearErrors()
        }

        loginAsTenantUser(
                OUTSIDE_TENANT_USER_ID,
                "test.gorjana.editor",
                GORJANA,
                TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID
        )
        Map<String, Object> outsideTenant = differences(outputFileName)
        assertEquals(false, outsideTenant.ok)
        assertEquals(["Generated output '${outputFileName}' was not found.".toString()], outsideTenant.errors)
        assertNull(outsideTenant.outputFile)
        ec.message.clearErrors()
    }

    @Test
    void csvSavedRunRejectsJsonSchemaDocumentsBeforeSparkProjection() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([
                        runName           : "CSV Schema Guard",
                        file1SystemEnumId : "OMS",
                        file2SystemEnumId : "SHOPIFY",
                        file1CompareColumn: "orderId",
                        file2CompareColumn: "orderId",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())

        String schemaDocument = '''{
  "$schema": "http://json-schema.org/draft-07/schema#",
  "type": "array",
  "items": {
    "type": "object",
    "properties": {
      "orderId": { "type": "string" }
    }
  }
}'''

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file1Name : "Gorjana-OMS-Order.json",
                        file1Text : schemaDocument,
                        file2Name : "Gorjana-Shopify-Orders.json",
                        file2Text : schemaDocument,
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertEquals(false, runResult.ok)
        assertTrue(((List) (runResult.errors ?: [])).size() > 0)
        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errors.any { String message -> message.contains("expects CSV data") })
        assertTrue(ec.message.errors.any { String message -> message.contains("JSON Schema document") })
        assertTrue(ec.message.errors.any { String message -> message.contains("source data file") })
    }

    /**
     * DAR-OPS-029 S99-043 pin. save#Mapping rewrites the mapping's name and both members (system, JSON, key, schema);
     * save#SavedRunName renames a mapping-backed run. Written before their writes moved from Groovy rec.set()/update()
     * inside a set to XML actions; it must not move.
     */
    @Test
    void savingAMappingRewritesItsNameAndBothMembersAndARenameRenamesIt() {
        String id = "PIN_S99_043_MAP"
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.mapping.ReconciliationMapping",
                [reconciliationMappingId: id, mappingName: "Before", companyUserGroupId: KREWE, createdByUserId: TEST_USER_ID])
        ["A", "B"].each { String side ->
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.mapping.ReconciliationMappingMember",
                    [mappingMemberId: "${id}_${side}".toString(), reconciliationMappingId: id, systemEnumId: side == "A" ? "OMS" : "SHOPIFY",
                     fileTypeEnumId: "DftCsv", schemaFileName: "before.json", idFieldExpression: "before_id"])
        }
        Closure<Map> call = { String service, Map params ->
            ec.message.clearAll()
            Map out = ec.service.sync().name("facade.ReconciliationFacadeServices.${service}".toString()).parameters(params).disableAuthz().call()
            assertFalse(ec.message.hasError(), ec.message.errors?.toString())
            ec.message.clearAll()
            return out
        }
        Closure<List> members = {
            ec.entity.find("darpan.mapping.ReconciliationMappingMember").condition("reconciliationMappingId", id).orderBy("mappingMemberId")
                    .disableAuthz().useCache(false).list().collect { [it.systemEnumId, it.fileTypeEnumId, it.idFieldExpression, it.systemFieldName, it.schemaFileName] }
        }
        Closure mapping = { ec.entity.find("darpan.mapping.ReconciliationMapping").condition("reconciliationMappingId", id).disableAuthz().useCache(false).one() }
        String path = JsonIdPathSupport.normalizeEditableFieldPath("order_id")
        try {
            Map saved = call("save#Mapping", [reconciliationMappingId: id, mappingName: " Pinned map ", schema1Id: "TestShopifyOrderSchema",
                                              schema2Id: "TestOmsOrderSchema", schema1FieldPath: "order_id", schema2FieldPath: "order_id"])
            assertEquals([true, ["Saved run Pinned map."]], [saved.ok, saved.messages])
            assertEquals("Pinned map", mapping().mappingName)
            assertNotNull(mapping().lastUpdatedDate, "the save stamps the mapping")
            assertEquals([[ReconciliationSavedRunSupport.canonicalSystemEnumId("SHOPIFY"), "DftJson", path, path, "test-shopify-order-id.schema.json"],
                          [ReconciliationSavedRunSupport.canonicalSystemEnumId("OMS"), "DftJson", path, path, "test-oms-order-id.schema.json"]],
                    members(), "member A takes schema 1, member B schema 2")

            assertEquals(true, call("save#SavedRunName", [savedRunId: id, runName: " Renamed map "]).ok)
            assertEquals("Renamed map", mapping().mappingName)
        } finally {
            ec.entity.find("darpan.mapping.ReconciliationMappingMember").condition("reconciliationMappingId", id).disableAuthz().deleteAll()
            ec.entity.find("darpan.mapping.ReconciliationMapping").condition("reconciliationMappingId", id).disableAuthz().deleteAll()
        }
    }

    @Test
    void mappingsListOnlyReturnsActiveTenantRows() {
        seedCrossTenantMappingUsingReadableSchemas()

        Map<String, Object> listResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#Mappings")
                .parameters([
                        pageIndex: 0,
                        pageSize : 50,
                        query    : "",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        List<Map<String, Object>> mappings = (List<Map<String, Object>>) (listResult.mappings ?: [])
        assertTrue(mappings.any { Map<String, Object> row -> row.reconciliationMappingId == "OrderIdSchemaMap" })
        assertFalse(mappings.any { Map<String, Object> row -> row.reconciliationMappingId == "GORJANA_MAPPING_WITH_KREWE_SCHEMAS" })
        assertTrue(mappings.every { Map<String, Object> row -> row.companyUserGroupId == KREWE })
    }

    @Test
    void viewOnlyActiveTenantCanListButCannotRunSavedRuns() {
        String savedRunId = createCsvSavedRun("View Only Compare")
        seedPermissionGroup(TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID, "Can view tenant-scoped Darpan data but cannot mutate it")
        replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID)
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)

        Map<String, Object> listResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#SavedRuns")
                .parameters([
                        pageIndex: 0,
                        pageSize : 20,
                        query    : "",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        List<Map<String, Object>> savedRuns = (List<Map<String, Object>>) (listResult.savedRuns ?: [])
        assertTrue(savedRuns.any { Map<String, Object> row -> row.savedRunId == savedRunId })

        ec.message.clearErrors()
        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertEquals(false, runResult.ok)
        assertTrue((runResult.errors ?: []).join(" ").contains("view access"))
    }

    // DAR-BE-292 (Aditi's permissions sheet): running a saved run is the run tier's, so a tenant user runs one too.
    @Test
    void tenantUserCanRunSavedRuns() {
        String savedRunId = createCsvSavedRun("Tenant User Compare")
        seedPermissionGroup(TenantAccessSupport.DARPAN_TENANT_USER_GROUP_ID, "Can view tenant pages, upload files, run audits, saved runs and reconciliations, resolve findings, and add, edit or delete connections for associated tenants")
        replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_TENANT_USER_GROUP_ID)
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertEquals(true, runResult.ok, (runResult.errors ?: []).toString())
    }

    /**
     * DAR-OPS-029 OC21 (Aditi 2026-11-28): legacy mapping saved runs are retired. A mapping id given to run#SavedRunDiff
     * answers exactly as a missing run does (the mapping path used to write two run rows per run). OC58: an id that is not a
     * runnable saved run mints no run row (Darpan's alerts room still gets its FAILED card; no client is told).
     */
    @Test
    void aLegacyMappingIdIsNotARunnableSavedRun() {
        long rowsBefore = runResultRowCount()
        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: "OrderIdSchemaMap",
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertEquals(false, runResult.ok)
        assertEquals(["Saved run 'OrderIdSchemaMap' was not found."], runResult.errors)
        assertEquals(rowsBefore, runResultRowCount(), "a mapping id mints no run row")

        ec.message.clearErrors()
        Map<String, Object> unknown = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([savedRunId: "RS_NO_SUCH_RUN", file1Name: "a.csv", file1Text: "order_id\nA1\n",
                             file2Name: "b.csv", file2Text: "order_id\nA1\n", hasHeader: true])
                .disableAuthz()
                .call()
        assertEquals(false, unknown.ok)
        assertEquals(["Saved run 'RS_NO_SUCH_RUN' was not found."], unknown.errors)
        assertEquals(rowsBefore, runResultRowCount(), "an unknown id mints no run row")
    }

    private long runResultRowCount() {
        return ec.entity.find("darpan.reconciliation.ReconciliationRunResult").disableAuthz().useCache(false).count()
    }

    /** A two-sided CSV saved run on order_id, removed after the test. */
    private String createCsvSavedRun(String runName) {
        Map<String, Object> created = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([
                        runName           : runName,
                        file1SystemEnumId : "OMS",
                        file2SystemEnumId : "SHOPIFY",
                        file1CompareColumn: "order_id",
                        file2CompareColumn: "order_id",
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        ruleSetRunFixturesToCleanUp << [ruleSetId: created.savedRun.ruleSetId as String, compareScopeId: created.savedRun.compareScopeId as String]
        return created.savedRun.savedRunId as String
    }

    @Test
    void ruleSetRunCanBeCreatedWithInlineRulesAndExecutedThroughTheSavedRunFacade() {
        // DAR-OPS-029 S99-205b: the rule a tenant authors (a field comparison the server generates), not hand-written DRL.
        String statusRule = '{"type":"FIELD_COMPARISON","file1FieldPath":"status","file2FieldPath":"status","operator":"="}'

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Order Status Compare",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [
                                [
                                        sequenceNum: 10,
                                        ruleText   : "status = status",
                                        ruleType   : "FIELD_COMPARISON",
                                        expression : statusRule,
                                        enabled    : "Y",
                                ],
                        ],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("Order Status Compare", createResult.savedRun.runName)
        assertEquals("ruleset", createResult.savedRun.runType)
        assertEquals("OMS", createResult.savedRun.defaultFile1SystemEnumId)
        assertEquals("SHOPIFY", createResult.savedRun.defaultFile2SystemEnumId)
        assertEquals(2, ((List) createResult.savedRun.systemOptions).size())
        assertEquals(null, ec.entity.find("darpan.rule.RuleSetCompareScope")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .useCache(false)
                .one()
                ?.objectType)

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id,status\nA100,open\nA200,closed\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id,status\nA100,pending\nA200,closed\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(createResult.savedRun.savedRunId, runResult.runResult.savedRunId)
        assertEquals("ruleset", runResult.runResult.runType)
        assertTrue(((List) runResult.runResult.validationErrors).isEmpty())
        assertTrue(((List) runResult.runResult.processingWarnings).isEmpty())
        assertEquals(1L, runResult.runResult.generatedOutput.totalDifferences)
        assertEquals(0L, (runResult.runResult.generatedOutput.onlyInFile1Count ?: 0) as Long)
        assertEquals(0L, (runResult.runResult.generatedOutput.onlyInFile2Count ?: 0) as Long)
    }

    @Test
    void ruleSetRunCanBeCreatedWithoutInitialRulesAndStillRunsBasicDiff() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Basic Diff Only",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("Basic Diff Only", createResult.savedRun.runName)
        assertEquals("ruleset", createResult.savedRun.runType)

        List rules = ec.entity.find("darpan.rule.Rule")
                .condition("ruleSetId", createResult.savedRun.ruleSetId)
                .useCache(false)
                .list() ?: []
        assertEquals(0, rules.size())

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\nA200\nA300\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\nA300\nA400\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(createResult.savedRun.savedRunId, runResult.runResult.savedRunId)
        assertEquals("ruleset", runResult.runResult.runType)
        assertTrue(((List) runResult.runResult.validationErrors).isEmpty())
        assertTrue(((List) runResult.runResult.processingWarnings).isEmpty())
        assertEquals(2L, runResult.runResult.generatedOutput.totalDifferences)
        assertEquals(1L, runResult.runResult.generatedOutput.onlyInFile1Count)
        assertEquals(1L, runResult.runResult.generatedOutput.onlyInFile2Count)
    }

    @Test
    void ruleSetRunCanPersistApiAndFileSourcesForMixedCreateRunSetup() {
        upsertEntity("moqui.basic.EnumerationType", [enumTypeId: "AutomationSourceType"], [
                enumTypeId : "AutomationSourceType",
                description: "Automation source type",
        ])
        upsertEntity("moqui.basic.Enumeration", [enumId: "AUT_SRC_API"], [
                enumId    : "AUT_SRC_API",
                enumTypeId: "AutomationSourceType",
                enumCode  : "API",
                description: "API source",
                sequenceNum: 1,
        ])
        seedOmsRestSourceConfig(KREWE, "KREWE_OMS")

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                   : "Mixed API File Source",
                        description               : "OMS API against Shopify upload",
                        file1SystemEnumId         : "OMS_GQL",
                        file1SourceTypeEnumId     : "AUT_SRC_API",
                        file1SystemMessageRemoteId: "HOTWAX_ORDERS_API",
                        file1SourceConfigId       : "KREWE_OMS",
                        file1SourceConfigType     : "HOTWAX_OMS_GQL",
                        file1PrimaryIdExpression  : "\$.records[*].orderId",
                        file2SystemEnumId         : "SHOPIFY",
                        file2FileTypeEnumId       : "DftCsv",
                        file2PrimaryIdExpression  : "order_id",
                        rules                     : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertNotNull(ec.entity.find("moqui.service.message.SystemMessageRemote")
                .condition("systemMessageRemoteId", "HOTWAX_ORDERS_API")
                .disableAuthz()
                .useCache(false)
                .one())
        assertEquals("Mixed API File Source", createResult.savedRun.runName)

        List<Map<String, Object>> systemOptions = (List<Map<String, Object>>) (createResult.savedRun.systemOptions ?: [])
        Map<String, Object> file1Option = systemOptions.find { it.fileSide == "FILE_1" }
        Map<String, Object> file2Option = systemOptions.find { it.fileSide == "FILE_2" }
        assertEquals("AUT_SRC_API", file1Option.sourceTypeEnumId)
        assertEquals("HOTWAX_ORDERS_API", file1Option.systemMessageRemoteId)
        assertEquals("Orders", file1Option.systemMessageRemoteLabel)
        assertEquals("KREWE_OMS", file1Option.sourceConfigId)
        assertEquals("HOTWAX_OMS_GQL", file1Option.sourceConfigType)
        assertEquals("\$.records[*].orderId", file1Option.idFieldExpression)
        assertEquals("DftCsv", file2Option.fileTypeEnumId)
        assertEquals("order_id", file2Option.idFieldExpression)

        List sources = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .useCache(false)
                .list() ?: []
        def file1Source = sources.find { it.fileSide == "FILE_1" }
        def file2Source = sources.find { it.fileSide == "FILE_2" }
        assertEquals("AUT_SRC_API", file1Source.sourceTypeEnumId)
        assertEquals("HOTWAX_ORDERS_API", file1Source.systemMessageRemoteId)
        assertEquals("KREWE_OMS", file1Source.sourceConfigId)
        assertEquals("HOTWAX_OMS_GQL", file1Source.sourceConfigType)
        assertEquals("\$.records[*].orderId", file1Source.primaryIdExpression)
        assertEquals("DftCsv", file2Source.fileTypeEnumId)
        assertEquals("order_id", file2Source.primaryIdExpression)

        ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file2Name : "shopify-orders.csv",
                        file2Text : "order_id\nA100\nA200\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errors.any { String message -> message.contains("windowStartDate and windowEndDate are required") })
        assertFalse(ec.message.errors.any { String message -> message.contains("file1Name is required") })
        assertFalse(ec.message.errors.any { String message -> message.contains("file1Text is required") })
        ec.message.clearErrors()
    }

    @Test
    void ruleSetRunCreationTreatsDatabaseSourceLikeApiSource() {
        // MACH database-source epic Task 2 follow-up: AUT_SRC_DB must flow the same extract-vs-upload
        // path as AUT_SRC_API through create#RuleSetRun and run#SavedRunDiff — no fileTypeEnumId/schema
        // required at create time, and execution dispatches through the connector registry (not the
        // plain-upload "fileText is required" path).
        //
        // 2026-08-19: a DATABASE connector IS now registered, so create#RuleSetRun resolves
        // file1SourceConfigId against darpan.database.DatabaseSourceQuery via the row's
        // configEntityName. Seed the referenced query (and its parent config) so this exercises the
        // real registry path rather than the no-connector fallback it was originally written against.
        seedDatabaseQuery("TEST_DB_CONFIG", "TEST_DB_QUERY", KREWE)
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Database Source Compare",
                        file1SystemEnumId       : "DATABASE",
                        file1SourceTypeEnumId   : "AUT_SRC_DB",
                        file1SourceConfigId     : "TEST_DB_QUERY",
                        file1SourceConfigType   : "DATABASE_QUERY",
                        file1PrimaryIdExpression: "\$.records[*].orderId",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("Database Source Compare", createResult.savedRun.runName)

        List<Map<String, Object>> systemOptions = (List<Map<String, Object>>) (createResult.savedRun.systemOptions ?: [])
        Map<String, Object> file1Option = systemOptions.find { it.fileSide == "FILE_1" }
        assertEquals("AUT_SRC_DB", file1Option.sourceTypeEnumId)
        assertEquals("TEST_DB_QUERY", file1Option.sourceConfigId)
        assertEquals("DATABASE_QUERY", file1Option.sourceConfigType)

        List sources = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .useCache(false)
                .list() ?: []
        def file1Source = sources.find { it.fileSide == "FILE_1" }
        assertEquals("AUT_SRC_DB", file1Source.sourceTypeEnumId)
        assertEquals("TEST_DB_QUERY", file1Source.sourceConfigId)
        assertEquals("DATABASE_QUERY", file1Source.sourceConfigType)
        assertNull(file1Source.fileTypeEnumId, "DB source is extracted, not uploaded — no fileTypeEnumId expected")
        assertNull(file1Source.schemaFileName)
        assertNull(file1Source.recordRootExpression)

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId     : createResult.savedRun.savedRunId,
                        file2Name      : "shopify-orders.csv",
                        file2Text      : "order_id\nA100\nA200\n",
                        hasHeader      : true,
                        windowStartDate: "2026-06-01T00:00:00Z",
                        windowEndDate  : "2026-06-02T00:00:00Z",
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        // 2026-08-19: the DATABASE connector row now exists, so this dispatches into the real database
        // extractor instead of bailing at connector resolution. The fixture host is a reserved .invalid
        // name, so it fails fast and offline at the host guard — which still proves the point this test
        // exists to make: the DB source took the registry-driven EXTRACT path, not the plain-upload path
        // (which would have asked for file1Name/file1Text).
        assertFalse(ec.message.errors.any { String message -> message.contains("is not supported for manual saved-run execution") },
                "DATABASE is now a registered connector and must no longer be rejected as unsupported: ${ec.message.errors}")
        assertTrue(ec.message.errors.any { String message -> message.toLowerCase().contains("database") },
                "expected a database-extraction error proving dispatch reached the extractor: ${ec.message.errors}")
        assertFalse(ec.message.errors.any { String message -> message.contains("file1Name is required") })
        assertFalse(ec.message.errors.any { String message -> message.contains("file1Text is required") })
        ec.message.clearErrors()
    }

    /**
     * A DatabaseSourceQuery (and its config) owned by {@code tenant}. The host is a reserved .invalid name, so an extract
     * fails fast and offline. Upserted: the tests that share TEST_DB_QUERY run in any order (OC241: the save now reads it).
     */
    private void seedDatabaseQuery(String configId, String queryId, String tenant) {
        ec.entity.makeValue("darpan.database.DatabaseSourceConfig")
                .setAll([databaseSourceConfigId: configId, companyUserGroupId: tenant,
                         description: "Smoke config", dialect: "MYSQL", host: "unresolvable-db.invalid",
                         port: 3306, databaseName: "ofbiz", username: "reader", isActive: "Y"])
                .createOrUpdate()
        ec.entity.makeValue("darpan.database.DatabaseSourceQuery")
                .setAll([databaseSourceQueryId: queryId, databaseSourceConfigId: configId,
                         companyUserGroupId: tenant, description: "Smoke query",
                         sqlSelect: "SELECT order_id FROM order_header WHERE entry_date >= :windowStart AND entry_date < :windowEnd",
                         isActive: "Y"])
                .createOrUpdate()
    }

    /**
     * OC241: a database side's sourceConfigId was only checked for presence (the ownership gate ran for API sides alone),
     * so the active tenant could store a side on another tenant's DatabaseSourceQuery. create# and save# now refuse it
     * as missing (no existence oracle), whatever system the side is labelled with, and store nothing.
     */
    @Test
    void aDatabaseSideOnAnotherTenantsQueryIsRefused() {
        seedDatabaseQuery("OC241_GORJANA_CFG", "OC241_GORJANA_Q", GORJANA)
        Map<String, Object> foreignSide = [
                file1SystemEnumId       : "DATABASE", file1SourceTypeEnumId: "AUT_SRC_DB",
                file1SourceConfigId     : "OC241_GORJANA_Q", file1PrimaryIdExpression: "\$.records[*].orderId",
                file2SystemEnumId       : "SHOPIFY", file2FileTypeEnumId: "DftCsv", file2PrimaryIdExpression: "order_id",
        ]
        Map<String, Object> created = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([runName: "OC241 foreign query", rules: []] + foreignSide).disableAuthz().call()
        assertEquals(["file1 source config 'OC241_GORJANA_Q' was not found."], ec.message.errors)
        assertFalse((Boolean) created.ok)
        ec.message.clearErrors()

        // labelled with another system, it is still a DatabaseSourceQuery id
        ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([runName: "OC241 foreign query as OMS", rules: []] + foreignSide + [file1SystemEnumId: "OMS"])
                .disableAuthz().call()
        assertEquals(["file1 source config 'OC241_GORJANA_Q' was not found."], ec.message.errors)
        ec.message.clearErrors()

        Map<String, Object> upload = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([runName: "OC241 upload run", file1SystemEnumId: "OMS", file1FileTypeEnumId: "DftCsv",
                             file1PrimaryIdExpression: "order_id", file2SystemEnumId: "SHOPIFY", file2FileTypeEnumId: "DftCsv",
                             file2PrimaryIdExpression: "order_id", rules: []])
                .disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        ruleSetRunFixturesToCleanUp << [ruleSetId: upload.savedRun.ruleSetId, compareScopeId: upload.savedRun.compareScopeId]
        Map<String, Object> saved = ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters([savedRunId: upload.savedRun.savedRunId, runName: "OC241 upload run"] + foreignSide)
                .disableAuthz().call()
        assertEquals(["file1 source config 'OC241_GORJANA_Q' was not found."], ec.message.errors)
        assertFalse((Boolean) saved.ok)
        ec.message.clearErrors()

        assertEquals(0L, ec.entity.find("darpan.rule.RuleSetCompareSource").condition("sourceConfigId", "OC241_GORJANA_Q")
                .disableAuthz().useCache(false).count(), "no side was stored on the other tenant's query")
    }

    @Test
    void twoInstancesOfTheSameSystemAreAllowedWhenTheSourcesDiffer() {
        // Comparing two OFBiz instances means both sides are systemEnumId=DATABASE. The old rule
        // ("systems must be different") conflated system with instance: for DATABASE the instance
        // identity is the source config, not the enum. Same system + DIFFERENT sources is now valid;
        // same system + SAME source is still rejected, because that really is a self-comparison.
        ec.entity.makeValue("darpan.database.DatabaseSourceConfig")
                .setAll([databaseSourceConfigId: "PAIR_CFG_A", companyUserGroupId: KREWE, dialect: "POSTGRES",
                         host: "a.example.com", port: 5432, databaseName: "ofbiz_a", username: "ro", isActive: "Y"])
                .create()
        ec.entity.makeValue("darpan.database.DatabaseSourceConfig")
                .setAll([databaseSourceConfigId: "PAIR_CFG_B", companyUserGroupId: KREWE, dialect: "POSTGRES",
                         host: "b.example.com", port: 5432, databaseName: "ofbiz_b", username: "ro", isActive: "Y"])
                .create()
        ec.entity.makeValue("darpan.database.DatabaseSourceQuery")
                .setAll([databaseSourceQueryId: "PAIR_Q_A", databaseSourceConfigId: "PAIR_CFG_A",
                         companyUserGroupId: KREWE, sqlSelect: "SELECT order_id FROM order_header", isActive: "Y"])
                .create()
        ec.entity.makeValue("darpan.database.DatabaseSourceQuery")
                .setAll([databaseSourceQueryId: "PAIR_Q_B", databaseSourceConfigId: "PAIR_CFG_B",
                         companyUserGroupId: KREWE, sqlSelect: "SELECT order_id FROM order_header", isActive: "Y"])
                .create()

        Map<String, Object> params = [
                runName                 : "OFBiz A vs OFBiz B",
                file1SystemEnumId       : "DATABASE", file1SourceTypeEnumId: "AUT_SRC_DB",
                file1SourceConfigId     : "PAIR_Q_A", file1SourceConfigType: "DATABASE_QUERY",
                file1PrimaryIdExpression: "\$[*].order_id",
                file2SystemEnumId       : "DATABASE", file2SourceTypeEnumId: "AUT_SRC_DB",
                file2SourceConfigId     : "PAIR_Q_B", file2SourceConfigType: "DATABASE_QUERY",
                file2PrimaryIdExpression: "\$[*].order_id",
                rules                   : [],
        ]
        Map<String, Object> created = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters(params).disableAuthz().call()
        assertFalse(ec.message.hasError(), "same system with different sources must be allowed: ${ec.message.errors}")
        assertNotNull(created?.savedRun?.savedRunId)
        ruleSetRunFixturesToCleanUp << [ruleSetId: created.savedRun.ruleSetId, compareScopeId: created.savedRun.compareScopeId]
        ec.message.clearErrors()

        // same system AND same source is still a self-comparison and must stay rejected
        Map<String, Object> selfParams = new LinkedHashMap<>(params)
        selfParams.runName = "OFBiz A vs itself"
        selfParams.file2SourceConfigId = "PAIR_Q_A"
        ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters(selfParams).disableAuthz().call()
        assertTrue(ec.message.hasError(), "same system AND same source must still be rejected")
        ec.message.clearErrors()
    }

    private List<String> ruleSetRunErrors(String verb, Map<String, Object> params) {
        ec.message.clearAll()
        ec.service.sync().name("facade.ReconciliationFacadeServices.${verb}#RuleSetRun")
                .parameters(params).disableAuthz().call()
        List<String> errors = new ArrayList<>(ec.message.errors)
        ec.message.clearAll()
        return errors
    }

    @Test
    void createAndSaveRefuseARunInTheSameWordsAndOrder() {
        // DAR-OPS-029 S99-041 (OC235): create#RuleSetRun and save#RuleSetRun share one source validator. Each check runs
        // over file1 then file2 before the next, so combined errors keep one order; "  " gets past Moqui's required check.
        String secondSystem = "A comparison run needs a second system. Choose single-sided if this run has one source."
        Map<String, Object> shape = [runName: "  ", file1SystemEnumId: "  ", file1SourceTypeEnumId: "AUT_SRC_BOGUS",
                                     file2PrimaryIdExpressions: ["a", "b", "c", "d", "e", "f"], file2SourceTypeEnumId: "AUT_SRC_API", rules: []]
        List<String> shapeErrors = ["runName is required", "file1SystemEnumId is required", secondSystem,
                                    "file1PrimaryIdExpression is required", "file2PrimaryIdExpressions defines 6 fields; the maximum is 5",
                                    "file1SourceTypeEnumId 'AUT_SRC_BOGUS' is not supported", "file2 API source requires an endpoint"]
        assertEquals(shapeErrors, ruleSetRunErrors("create", shape), "create")
        assertEquals(["savedRunId is required"] + shapeErrors, ruleSetRunErrors("save", shape + [savedRunId: "  "]),
                "save says what create says, after its own savedRunId")

        Map<String, Object> sameSource = [runName: "S99-041 same source", file1SystemEnumId: "OMS", file1SourceTypeEnumId: "AUT_SRC_DB",
                                          file1PrimaryIdExpressions: ["a", "b", "c", "d", "e", "f"], file2SystemEnumId: "OMS",
                                          file2SourceTypeEnumId: "AUT_SRC_BOGUS", rules: []]
        List<String> sameSourceErrors = ["file2PrimaryIdExpression is required", "file1PrimaryIdExpressions defines 6 fields; the maximum is 5",
                                         "file1 and file2 are the same source — use a different system or a different source config",
                                         "file2SourceTypeEnumId 'AUT_SRC_BOGUS' is not supported",
                                         "file1 database source requires sourceConfigId (the DatabaseSourceQuery id)"]
        assertEquals(sameSourceErrors, ruleSetRunErrors("create", sameSource), "create")
        assertEquals(sameSourceErrors, ruleSetRunErrors("save", sameSource + [savedRunId: "S99_041_NO_RUN"]), "save")

        // A compared side needs a key even when a connector reads it (as create always did): a keyless side cannot join.
        Map<String, Object> keyless = [runName: "S99-041 keyless", file1SystemEnumId: "OMS", file1SourceTypeEnumId: "AUT_SRC_API",
                                       file1SystemMessageRemoteId: "OMS_REMOTE", file2SystemEnumId: "DATABASE", file2SourceTypeEnumId: "AUT_SRC_DB",
                                       file2SourceConfigId: "S99_041_Q", rules: []]
        List<String> keylessErrors = ["file1PrimaryIdExpression is required", "file2PrimaryIdExpression is required"]
        assertEquals(keylessErrors, ruleSetRunErrors("create", keyless), "create")
        assertEquals(keylessErrors, ruleSetRunErrors("save", keyless + [savedRunId: "S99_041_NO_RUN"]), "save")

        // A one-system run has no second side, so neither its endpoint nor its file type is checked (as save always did).
        assertEquals(["runName is required"], ruleSetRunErrors("create", [runName: "  ", scopeMode: "EVALUATE", file1SystemEnumId: "OMS",
                file1FileTypeEnumId: "DftCsv", file1PrimaryIdExpression: "order_id", file2SourceTypeEnumId: "AUT_SRC_API", rules: []]),
                "a single-sided create does not ask the second side for an endpoint")
        assertEquals(["file1FileTypeEnumId 'S99_041_FT' is not valid"], ruleSetRunErrors("create", [runName: "S99-041 one system",
                scopeMode: "EVALUATE", file1SystemEnumId: "OMS", file1FileTypeEnumId: "S99_041_FT", file1PrimaryIdExpression: "order_id",
                file2FileTypeEnumId: "S99_041_FT2", rules: []]), "nor for a file type")
    }

    @Test
    void ruleSetRunSaveTreatsDatabaseSourceLikeApiSourceAndRequiresSourceConfigId() {
        // Covers save#RuleSetRun's widened file{1,2}UsesConnectorSource gates (the create# twin is
        // covered above): switching an upload source to AUT_SRC_DB via save# must persist the DB
        // locator (sourceConfigId/Type) and null the upload-only columns, and a DB source missing
        // sourceConfigId must be rejected by save#'s new DB check.
        seedDatabaseQuery("TEST_DB_CONFIG", "TEST_DB_QUERY", KREWE)
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Database Source Save",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String
        String compareScopeId = createResult.savedRun.compareScopeId as String

        Map<String, Object> saveResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters([
                        savedRunId              : savedRunId,
                        runName                 : "Database Source Save",
                        file1SystemEnumId       : "DATABASE",
                        file1SourceTypeEnumId   : "AUT_SRC_DB",
                        file1SourceConfigId     : "TEST_DB_QUERY",
                        file1SourceConfigType   : "DATABASE_QUERY",
                        file1PrimaryIdExpression: "\$.records[*].orderId",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(savedRunId, saveResult.savedRun.savedRunId)

        def file1Source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId)
                .condition("fileSide", "FILE_1")
                .useCache(false)
                .one()
        assertEquals("DATABASE", file1Source.systemEnumId)
        assertEquals("AUT_SRC_DB", file1Source.sourceTypeEnumId)
        assertEquals("TEST_DB_QUERY", file1Source.sourceConfigId)
        assertEquals("DATABASE_QUERY", file1Source.sourceConfigType)
        assertNull(file1Source.fileTypeEnumId, "DB source is extracted, not uploaded — no fileTypeEnumId expected")
        assertNull(file1Source.schemaFileName)
        assertNull(file1Source.recordRootExpression)

        // Upload side is untouched by the DB widening.
        def file2Source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId)
                .condition("fileSide", "FILE_2")
                .useCache(false)
                .one()
        assertEquals("DftCsv", file2Source.fileTypeEnumId)
        assertEquals("order_id", file2Source.primaryIdExpression)

        Map<String, Object> rejectedSaveResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters([
                        savedRunId              : savedRunId,
                        runName                 : "Database Source Save",
                        file1SystemEnumId       : "DATABASE",
                        file1SourceTypeEnumId   : "AUT_SRC_DB",
                        file1PrimaryIdExpression: "\$.records[*].orderId",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertFalse((Boolean) rejectedSaveResult.ok)
        assertTrue(ec.message.errors.any { String message -> message.contains("file1 database source requires sourceConfigId") },
                "Unexpected errors: ${ec.message.errors}")
        ec.message.clearErrors()

        // The rejected save must not have clobbered the persisted DB locator.
        def file1SourceAfterReject = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId)
                .condition("fileSide", "FILE_1")
                .useCache(false)
                .one()
        assertEquals("TEST_DB_QUERY", file1SourceAfterReject.sourceConfigId)
    }

    @Test
    void ruleSetRunCreationRejectsDatabaseSourceMissingSourceConfigId() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Database Source Missing Config",
                        file1SystemEnumId       : "DATABASE",
                        file1SourceTypeEnumId   : "AUT_SRC_DB",
                        file1PrimaryIdExpression: "\$.records[*].orderId",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertFalse((Boolean) createResult.ok)
        assertTrue(ec.message.errors.any { String message -> message.contains("file1 database source requires sourceConfigId") },
                "Unexpected errors: ${ec.message.errors}")
        ec.message.clearErrors()
    }

    @Test
    void apiRuleSetRunFailsBeforeCompareSourceInsertWhenSourceTypeEnumIsMissing() {
        deleteAutomationSourceTypeReferences("AUT_SRC_API")
        ec.entity.find("moqui.basic.Enumeration")
                .condition("enumId", "AUT_SRC_API")
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "OMS_REMOTE"], [
                systemMessageRemoteId: "OMS_REMOTE",
                description          : "OMS orders API",
                sendUrl              : "https://oms.example.test/orders",
        ])

        long sourcesBefore = ec.entity.find("darpan.rule.RuleSetCompareSource").disableAuthz().useCache(false).count()
        try {
            Map<String, Object> createResult = ec.service.sync()
                    .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                    .parameters([
                            runName                   : "API Order Sync",
                            file1SystemEnumId         : "OMS",
                            file1SourceTypeEnumId     : "AUT_SRC_API",
                            file1SystemMessageRemoteId: "OMS_REMOTE",
                            file1PrimaryIdExpression  : "\$.records[*].orderId",
                            file2SystemEnumId         : "SHOPIFY",
                            file2FileTypeEnumId       : "DftCsv",
                            file2PrimaryIdExpression  : "order_id",
                            rules                     : [],
                    ])
                    .disableAuthz()
                    .call()

            assertTrue(ec.message.hasError())
            assertFalse((Boolean) createResult.ok)
            assertTrue(ec.message.errors.any { String message ->
                message.contains("file1SourceTypeEnumId 'AUT_SRC_API' is not valid")
            })
            assertEquals(sourcesBefore, ec.entity.find("darpan.rule.RuleSetCompareSource")
                    .disableAuthz()
                    .useCache(false)
                    .count())
        } finally {
            ec.message.clearErrors()
            upsertAutomationSourceTypeApi()
        }
    }

    @Test
    void ruleSetRunSelfHealsMissingShopifyOrdersRemote() {
        upsertEntity("moqui.basic.EnumerationType", [enumTypeId: "AutomationSourceType"], [
                enumTypeId : "AutomationSourceType",
                description: "Automation source type",
        ])
        upsertEntity("moqui.basic.Enumeration", [enumId: "AUT_SRC_API"], [
                enumId    : "AUT_SRC_API",
                enumTypeId: "AutomationSourceType",
                enumCode  : "API",
                description: "API source",
                sequenceNum: 1,
        ])
        ec.entity.find("moqui.service.message.SystemMessageRemote")
                .condition("systemMessageRemoteId", "SHOPIFY_REMOTE")
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        seedShopifyAuthConfig(KREWE, "KREWE_SHOPIFY")

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                   : "Shopify API File Source",
                        description               : "Shopify API against HotWax upload",
                        file1SystemEnumId         : "SHOPIFY",
                        file1SourceTypeEnumId     : "AUT_SRC_API",
                        file1SystemMessageRemoteId: "SHOPIFY_REMOTE",
                        file1SourceConfigId       : "KREWE_SHOPIFY",
                        file1SourceConfigType     : "SHOPIFY_AUTH",
                        file1PrimaryIdExpression  : "\$.records[*].id",
                        file2SystemEnumId         : "OMS",
                        file2FileTypeEnumId       : "DftCsv",
                        file2PrimaryIdExpression  : "order_id",
                        rules                     : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertNotNull(ec.entity.find("moqui.service.message.SystemMessageRemote")
                .condition("systemMessageRemoteId", "SHOPIFY_REMOTE")
                .disableAuthz()
                .useCache(false)
                .one())
        List<Map<String, Object>> systemOptions = (List<Map<String, Object>>) (createResult.savedRun.systemOptions ?: [])
        Map<String, Object> file1Option = systemOptions.find { it.fileSide == "FILE_1" }
        assertEquals("AUT_SRC_API", file1Option.sourceTypeEnumId)
        assertEquals("SHOPIFY_REMOTE", file1Option.systemMessageRemoteId)
        assertEquals("Orders", file1Option.systemMessageRemoteLabel)
        assertEquals("KREWE_SHOPIFY", file1Option.sourceConfigId)
        assertEquals("SHOPIFY_AUTH", file1Option.sourceConfigType)

        def file1Source = (ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .condition("fileSide", "FILE_1")
                .useCache(false)
                .one())
        assertEquals("SHOPIFY_REMOTE", file1Source.systemMessageRemoteId)
        assertEquals("KREWE_SHOPIFY", file1Source.sourceConfigId)
    }

    /**
     * Live bug (2026-08 "Returns Prod" run): SHOPIFY_RETURN_REFS and OMS_RETURNS deliberately share
     * their parent's remoteId (SHOPIFY_REMOTE / HOTWAX_ORDERS_API — see SourceSystemConnectorSeedData.xml
     * comments) because they hit the same credentials/connection as the canonical Shopify/OMS orders
     * extract. In every real deployment that shared SystemMessageRemote row already carries the
     * PARENT's description — seeded by upgrade-data (see releases/pre-reset/2.0.0/upgrade-data.xml) or
     * created once by ensureVirtualApiOrdersRemote the first time a canonical orders run touched it —
     * so this test seeds those two rows exactly as production has them (parent labels) before creating
     * a run on the RETURNS-family endpoints, reproducing the exact bytes the operator saw: "Admin
     * GraphQL Orders" / "Orders API" instead of each side's own endpoint label.
     */
    @Test
    void savedRunSystemOptionsLabelEndpointWithItsOwnConnectorLabelNotTheSharedParentRemote() {
        upsertAutomationSourceTypeApi()
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "SHOPIFY_REMOTE"], [
                systemMessageRemoteId: "SHOPIFY_REMOTE",
                description          : "Admin GraphQL Orders",
                sendUrl              : "https://{shop}.myshopify.com/admin/api/{apiVersion}/graphql.json",
                sendServiceName      : "facade.ShopifyFacadeServices.execute#ShopifyGraphql",
        ])
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "HOTWAX_ORDERS_API"], [
                systemMessageRemoteId: "HOTWAX_ORDERS_API",
                description          : "Orders and payments",
                sendUrl              : "{baseUrl}/rest/s1/graphql",
                sendServiceName      : "reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders",
        ])
        seedShopifyAuthConfig(KREWE, "KREWE_SHOPIFY_RETURNS")
        seedOmsRestSourceConfig(KREWE, "KREWE_OMS_RETURNS")

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                    : "Returns Prod",
                        description                : "Shopify return refs against OMS returns",
                        file1SystemEnumId          : "SHOPIFY_RETURN_REFS",
                        file1SourceTypeEnumId      : "AUT_SRC_API",
                        file1SystemMessageRemoteId : "SHOPIFY_REMOTE",
                        file1SourceConfigId        : "KREWE_SHOPIFY_RETURNS",
                        file1SourceConfigType      : "SHOPIFY_RETURN_REFS_API",
                        file1PrimaryIdExpression   : "\$.refundOrReturnId",
                        file2SystemEnumId          : "OMS_RETURNS_GQL",
                        file2SourceTypeEnumId      : "AUT_SRC_API",
                        file2SystemMessageRemoteId : "HOTWAX_ORDERS_API",
                        file2SourceConfigId        : "KREWE_OMS_RETURNS",
                        file2SourceConfigType      : "HOTWAX_OMS_GQL_RETURNS",
                        file2PrimaryIdExpression   : "externalId",
                        rules                      : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        ruleSetRunFixturesToCleanUp.add([ruleSetId: createResult.savedRun.savedRunId as String,
                                          compareScopeId: createResult.savedRun.compareScopeId as String])

        List<Map<String, Object>> systemOptions = (List<Map<String, Object>>) (createResult.savedRun.systemOptions ?: [])
        Map<String, Object> file1Option = systemOptions.find { it.fileSide == "FILE_1" }
        Map<String, Object> file2Option = systemOptions.find { it.fileSide == "FILE_2" }

        // Each side's OWN connector label (SourceSystemConnectorSeedData.xml), not the shared remote's
        // inherited parent description ("Admin GraphQL Orders" / "Orders and payments").
        assertEquals("Returns", file1Option.systemMessageRemoteLabel)
        assertEquals("Returns", file2Option.systemMessageRemoteLabel)

        // The SYSTEM the endpoint belongs to, read off the enum's parentEnumId. `label` names the
        // ENDPOINT for these two, so without this the manager page's System card has nothing to show
        // but the endpoint name — which is what the operator reported seeing under "SYSTEM".
        assertEquals("SHOPIFY", file1Option.systemParentEnumId)
        assertEquals("Shopify", file1Option.systemParentLabel)
        assertEquals("OMS", file2Option.systemParentEnumId)
        assertEquals("HotWax", file2Option.systemParentLabel)
    }

    /**
     * The family enums themselves have no parent, so the parent keys must come back null rather than
     * echoing the system's own label — a caller that preferred a self-referential parentLabel would
     * work by accident here and break the moment an endpoint enum was selected.
     */
    @Test
    void savedRunSystemOptionsOmitParentLabelForTheFamilyEnumsThemselves() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Parentless Systems",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "shopify_order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        ruleSetRunFixturesToCleanUp.add([ruleSetId: createResult.savedRun.savedRunId as String,
                                          compareScopeId: createResult.savedRun.compareScopeId as String])

        List<Map<String, Object>> systemOptions = (List<Map<String, Object>>) (createResult.savedRun.systemOptions ?: [])
        systemOptions.each { Map<String, Object> option ->
            assertNull(option.systemParentEnumId, "family enum ${option.enumId} must carry no parent enum id")
            assertNull(option.systemParentLabel, "family enum ${option.enumId} must carry no parent label")
        }
    }

    @Test
    void apiRuleSetRunRequiresPrimaryIdExpressionBeforeCreatingCompareSources() {
        upsertEntity("moqui.basic.Enumeration", [enumId: "AUT_SRC_API"], [
                enumId    : "AUT_SRC_API",
                enumTypeId: "AutomationSourceType",
                enumCode  : "API",
                description: "API source",
                sequenceNum: 1,
        ])
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "OMS_REMOTE"], [
                systemMessageRemoteId: "OMS_REMOTE",
                description          : "OMS orders API",
                sendUrl              : "https://oms.example.test/orders",
        ])

        ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                   : "Missing API Primary ID",
                        file1SystemEnumId         : "OMS",
                        file1SourceTypeEnumId     : "AUT_SRC_API",
                        file1SystemMessageRemoteId: "OMS_REMOTE",
                        file2SystemEnumId         : "SHOPIFY",
                        file2FileTypeEnumId       : "DftCsv",
                        file2PrimaryIdExpression  : "order_id",
                        rules                     : [],
                ])
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errors.any { String message -> message.contains("file1PrimaryIdExpression is required") })
        assertEquals(0, ec.entity.find("darpan.rule.RuleSet")
                .condition("ruleSetName", "Missing API Primary ID")
                .disableAuthz()
                .useCache(false)
                .list()
                .size())
    }

    @Test
    void jsonRuleSetRunUsesSavedSchemasForSourceSelectionAndExecutesThroughTheSavedRunFacade() {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "JSON Order Compare",
                        file1SystemEnumId       : "SHOPIFY",
                        file1FileTypeEnumId     : "DftJson",
                        file1SchemaFileName     : "test-shopify-orders.schema.json",
                        file1PrimaryIdExpression: '$.data.orders.edges[0].node.id|SHOPIFY_GID_TAIL',
                        file2SystemEnumId       : "OMS",
                        file2FileTypeEnumId     : "DftJson",
                        file2SchemaFileName     : "test-oms-orders.schema.json",
                        file2PrimaryIdExpression: '$.orders[0].order_id',
                        // DAR-OPS-029 S99-205b: no rule (it held a hand-written no-op; nothing here reads a rule).
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("JSON Order Compare", createResult.savedRun.runName)
        assertEquals("ruleset", createResult.savedRun.runType)
        assertTrue((createResult.savedRun.compareScopeId as String) ==~ /CS_\d+/, createResult.savedRun.compareScopeId as String)
        assertEquals("Compare scope for JSON Order Compare", createResult.savedRun.compareScopeDescription)
        assertEquals(null, ec.entity.find("darpan.rule.RuleSetCompareScope")
                .condition("compareScopeId", createResult.savedRun.compareScopeId)
                .useCache(false)
                .one()
                ?.objectType)

        List<Map<String, Object>> systemOptions = (List<Map<String, Object>>) (createResult.savedRun.systemOptions ?: [])
        assertEquals("test-shopify-orders.schema.json", systemOptions.find { it.fileSide == "FILE_1" }?.schemaFileName)
        assertEquals("test-oms-orders.schema.json", systemOptions.find { it.fileSide == "FILE_2" }?.schemaFileName)

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file1Name : "orders-1.json",
                        file1Text : '{"data":{"orders":{"edges":[{"node":{"id":"gid://shopify/Order/1001","status":"open"}}]}}}',
                        file2Name : "orders-2.json",
                        file2Text : '{"orders":[{"order_id":"1001","status":"open"}]}',
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(createResult.savedRun.savedRunId, runResult.runResult.savedRunId)
        assertEquals("ruleset", runResult.runResult.runType)
        assertTrue(((List) runResult.runResult.validationErrors).isEmpty())
        assertTrue(((List) runResult.runResult.processingWarnings).isEmpty())
        assertEquals("Compare scope for JSON Order Compare", runResult.runResult.generatedOutput.compareScopeDescription)
        assertEquals(0L, (runResult.runResult.generatedOutput.totalDifferences ?: 0) as Long)
        assertEquals(0L, (runResult.runResult.generatedOutput.onlyInFile1Count ?: 0) as Long)
        assertEquals(0L, (runResult.runResult.generatedOutput.onlyInFile2Count ?: 0) as Long)
    }

    @Test
    void ruleSetRunSaveUpdatesRunSetupWithoutTouchingRules() {
        // DAR-OPS-029 S99-205b: one stored rule, a generated field comparison (it was a hand-written no-op).
        String noopRule = '{"type":"FIELD_COMPARISON","file1FieldPath":"status","file2FieldPath":"status","operator":"="}'

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "RuleSet Save Source",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [
                                [
                                        sequenceNum: 10,
                                        ruleText   : "status = status",
                                        ruleType   : "FIELD_COMPARISON",
                                        expression : noopRule,
                                        enabled    : "Y",
                                ],
                        ],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String
        String compareScopeId = createResult.savedRun.compareScopeId as String
        assertNotNull(savedRunId)
        assertEquals(1, ec.entity.find("darpan.rule.Rule").condition("ruleSetId", savedRunId).useCache(false).list().size())

        Map<String, Object> saveResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters([
                        savedRunId              : savedRunId,
                        runName                 : "RuleSet Save Revised",
                        description             : "Updated non-rule setup.",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_number",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "shopify_order_number",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(savedRunId, saveResult.savedRun.savedRunId)
        assertEquals("RuleSet Save Revised", saveResult.savedRun.runName)
        assertEquals("Updated non-rule setup.", saveResult.savedRun.description)
        assertEquals(1, ec.entity.find("darpan.rule.Rule").condition("ruleSetId", savedRunId).useCache(false).list().size())
        assertEquals(1, ((List) saveResult.savedRun.rules).size())

        List sources = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId)
                .useCache(false)
                .list() ?: []
        assertEquals("order_number", sources.find { it.fileSide == "FILE_1" }?.primaryIdExpression)
        assertEquals("shopify_order_number", sources.find { it.fileSide == "FILE_2" }?.primaryIdExpression)
    }

    @Test
    void ruleSetRunSavePersistsProvidedRulesAndReturnsEditableRuleMetadata() {
        String expression = '''{"type":"FIELD_COMPARISON","file1FieldPath":"total","file2FieldPath":"order_total","operator":"=","preActions":[{"fieldSide":"file1","action":"STRING_TO_INT"},{"fieldSide":"file2","action":"STRING_TO_NUMBER"}]}'''

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "RuleSet Rule Save Source",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String

        Map<String, Object> saveResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters([
                        savedRunId              : savedRunId,
                        runName                 : "RuleSet Rule Save Source",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [
                                [
                                        sequenceNum: 1,
                                        ruleText   : "total = order_total",
                                        ruleType   : "FIELD_COMPARISON",
                                        expression : expression,
                                        enabled    : "Y",
                                        severity   : "WARN",
                                ],
                        ],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        List savedRules = (List) saveResult.savedRun.rules
        assertEquals(1, savedRules.size())
        assertEquals("total", savedRules[0].file1FieldPath)
        assertEquals("order_total", savedRules[0].file2FieldPath)
        assertEquals("=", savedRules[0].operator)
        assertEquals([
                [fieldSide: "file1", action: "STRING_TO_INT"],
                [fieldSide: "file2", action: "STRING_TO_NUMBER"],
        ], savedRules[0].preActions)
        assertEquals("FIELD_COMPARISON", savedRules[0].ruleType)
        assertNotNull(savedRules[0].ruleId)

        List ruleRows = ec.entity.find("darpan.rule.Rule").condition("ruleSetId", savedRunId).useCache(false).list() ?: []
        assertEquals(1, ruleRows.size())
        assertEquals(expression, ruleRows[0].expression)
    }

    /** DAR-BE-210: a rule's display name (the run notification calls its mismatches by it) saves, reads back and renames. */
    @Test
    void ruleNameRoundTripsThroughCreateSaveAndListAndRefusesChatMarkup() {
        String expression = '{"type":"FIELD_COMPARISON","file1FieldPath":"isFulfilled","file2FieldPath":"isCompleted","operator":"="}'
        Map runParams = [runName: "Rule Name Round Trip", file1SystemEnumId: "OMS", file1FileTypeEnumId: "DftCsv",
                         file1PrimaryIdExpression: "order_id", file2SystemEnumId: "SHOPIFY", file2FileTypeEnumId: "DftCsv",
                         file2PrimaryIdExpression: "order_id"]
        Closure<Map> rule = { Map extra -> [sequenceNum: 10, ruleText: "isFulfilled = isCompleted", ruleType: "FIELD_COMPARISON",
                                            expression: expression, enabled: "Y", severity: "WARN"] + extra }

        Map<String, Object> created = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters(runParams + [rules: [rule([ruleName: "  Fulfillment   Sync "])]]).disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = created.savedRun.savedRunId as String
        ruleSetRunFixturesToCleanUp.add([ruleSetId: savedRunId, compareScopeId: created.savedRun.compareScopeId as String])
        List createdRules = (List) created.savedRun.rules
        assertEquals("Fulfillment Sync", createdRules[0].ruleName, "trimmed, inner runs of space folded")
        assertEquals("isFulfilled = isCompleted", createdRules[0].ruleText, "the formula is untouched")
        String ruleId = createdRules[0].ruleId as String

        Map<String, Object> renamed = ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters(runParams + [savedRunId: savedRunId, rules: [rule([ruleId: ruleId, ruleName: "Order Fulfillment"])]])
                .disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("Order Fulfillment", ((List) renamed.savedRun.rules)[0].ruleName)
        assertEquals(ruleId, ((List) renamed.savedRun.rules)[0].ruleId)
        assertEquals("Order Fulfillment", findSavedRunRow(savedRunId).rules[0].ruleName, "list#SavedRuns carries it")

        ["<b>Sync</b>", "Fulfillment | Sync", "*Sync*", "~Sync~", "`Sync`", "N" * 61].each { String bad ->
            ec.message.clearErrors()
            ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                    .parameters(runParams + [savedRunId: savedRunId, rules: [rule([ruleId: ruleId, ruleName: bad])]]).disableAuthz().call()
            assertTrue(ec.message.hasError(), "accepted rule name ${bad}")
        }
        ec.message.clearErrors()
        assertEquals("Order Fulfillment", ec.entity.find("darpan.rule.Rule").condition("ruleId", ruleId).disableAuthz()
                .useCache(false).one().ruleName, "a refused name leaves the saved one")

        Map<String, Object> cleared = ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters(runParams + [savedRunId: savedRunId, rules: [rule([ruleId: ruleId, ruleName: "  "])]]).disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertNull(((List) cleared.savedRun.rules)[0].ruleName, "a blank name clears it")
    }

    @Test
    void createRuleSetRunRegeneratesFieldComparisonRuleLogicAndIgnoresMaliciousClientRuleLogic() {
        // Audit 2026-06-11 #1 durable fix (end-to-end): a client sends a benign FIELD_COMPARISON
        // expression but a MALICIOUS ruleLogic carrying an RCE consequence. The facade must regenerate
        // ruleLogic server-side from the expression, so the malicious string never reaches the compiler.
        String maliciousRuleLogic = 'rule "evil" when $m : Map() then java.lang.Runtime.getRuntime().exec("touch /tmp/pwn"); end'
        String expression = '{"type":"FIELD_COMPARISON","file1FieldPath":"status","file2FieldPath":"status","operator":"="}'

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Injection Attempt",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [
                                [
                                        sequenceNum: 10,
                                        ruleType   : "FIELD_COMPARISON",
                                        expression : expression,
                                        ruleLogic  : maliciousRuleLogic,
                                        enabled    : "Y",
                                        severity   : "WARN",
                                ],
                        ],
                ])
                .disableAuthz()
                .call()

        // The save SUCCEEDS — the malicious ruleLogic is regenerated away, not rejected.
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String

        List ruleRows = ec.entity.find("darpan.rule.Rule").condition("ruleSetId", savedRunId).useCache(false).list() ?: []
        assertEquals(1, ruleRows.size())
        String storedRuleLogic = ruleRows[0].ruleLogic as String
        // The stored/compiled ruleLogic is the server-regenerated FIELD_COMPARISON shape — NOT the client's.
        assertFalse(storedRuleLogic.contains("Runtime"), "malicious ruleLogic survived regeneration: ${storedRuleLogic}")
        assertFalse(storedRuleLogic.contains("getRuntime"), storedRuleLogic)
        assertTrue(storedRuleLogic.contains("RuleDiffSupport.addFieldMismatch"), storedRuleLogic)
        assertTrue(storedRuleLogic.contains('((Map) $m.get("file1")).get("status")'), storedRuleLogic)
        // The structured expression is preserved.
        assertEquals(expression, ruleRows[0].expression)
    }

    @Test
    void createRuleSetRunSavesAnOrderedComparisonRule() {
        // DAR-BE-065: the board offers < <= > >= on every rule, and save#Rule's default allow-html
        // rejected the `<` in ruleText, the regenerated ruleLogic and the expression JSON alike.
        String expression = '{"type":"FIELD_COMPARISON","file1FieldPath":"hasPaymentTransaction","file2FieldPath":"hasPaymentPreference","operator":"<="}'

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Ordered Comparison",
                        file1SystemEnumId       : "SHOPIFY",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "OMS",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [
                                [
                                        sequenceNum: 1,
                                        ruleText   : "hasPaymentTransaction <= hasPaymentPreference",
                                        ruleType   : "FIELD_COMPARISON",
                                        expression : expression,
                                        enabled    : "Y",
                                        severity   : "WARN",
                                ],
                        ],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String
        List ruleRows = ec.entity.find("darpan.rule.Rule").condition("ruleSetId", savedRunId).useCache(false).list() ?: []
        assertEquals(1, ruleRows.size())
        assertEquals(expression, ruleRows[0].expression)
        assertEquals("hasPaymentTransaction <= hasPaymentPreference", ruleRows[0].ruleText)
        assertEquals("<=", ((List) createResult.savedRun.rules)[0].operator)
    }

    /**
     * DAR-BE-081. delete#SavedRun deleted every ReconciliationRunResult (and its steps) carrying the savedRunId,
     * in every tenant: a saved-run id another tenant also used (a numeric import id, an old mapping id) wiped that
     * tenant's run history. Only the deleting tenant's rows go.
     */
    @Test
    void savedRunDeleteKeepsAnotherTenantsRunHistoryUnderTheSameId() {
        Map<String, Object> created = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([runName: "BE-081 tenant scope", file1SystemEnumId: "OMS", file1FileTypeEnumId: "DftCsv", file1PrimaryIdExpression: "order_id",
                             file2SystemEnumId: "SHOPIFY", file2FileTypeEnumId: "DftCsv", file2PrimaryIdExpression: "order_id",
                             rules: [[sequenceNum: 10, ruleText: "status = status", ruleType: "FIELD_COMPARISON", expression: '{"type":"FIELD_COMPARISON","file1FieldPath":"status","file2FieldPath":"status","operator":"="}', enabled: "Y"]]])
                .disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = created.savedRun.savedRunId as String
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: GORJANA, description: "Gorjana",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]).createOrUpdate()
            ec.entity.makeValue("darpan.reconciliation.ReconciliationRunResult").setAll([reconciliationRunResultId: "BE081_MINE", savedRunId: savedRunId,
                    savedRunType: "ruleset", companyUserGroupId: KREWE]).create()
            ec.entity.makeValue("darpan.reconciliation.ReconciliationRunResult").setAll([reconciliationRunResultId: "BE081_THEIRS", savedRunId: savedRunId,
                    savedRunType: "ruleset", companyUserGroupId: GORJANA]).create()
            ec.entity.makeValue("darpan.reconciliation.ReconciliationRunStep").setAll([reconciliationRunStepId: "BE081_THEIRS_STEP",
                    reconciliationRunResultId: "BE081_THEIRS"]).create()
        } finally { if (!was) ec.artifactExecution.enableAuthz() }

        ec.service.sync().name("facade.ReconciliationFacadeServices.delete#SavedRun").parameters([savedRunId: savedRunId]).disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())

        was = ec.artifactExecution.disableAuthz()
        try {
            def find = { String entity, String field, String id -> ec.entity.find(entity).condition(field, id).useCache(false).one() }
            assertNull(find("darpan.reconciliation.ReconciliationRunResult", "reconciliationRunResultId", "BE081_MINE"), "the deleting tenant's run row goes")
            assertNotNull(find("darpan.reconciliation.ReconciliationRunResult", "reconciliationRunResultId", "BE081_THEIRS"), "GORJANA's run row stays")
            assertNotNull(find("darpan.reconciliation.ReconciliationRunStep", "reconciliationRunStepId", "BE081_THEIRS_STEP"), "and its steps")
            ec.entity.find("darpan.reconciliation.ReconciliationRunStep").condition("reconciliationRunResultId", "BE081_THEIRS").deleteAll()
            ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("reconciliationRunResultId", "BE081_THEIRS").deleteAll()
        } finally { if (!was) ec.artifactExecution.enableAuthz() }
    }

    @Test
    void savedRunDeleteRemovesRuleSetChildrenAndGeneratedOutputs() {
        // DAR-OPS-029 S99-205b: one stored rule, a generated field comparison (it was a hand-written no-op).
        String noopRule = '{"type":"FIELD_COMPARISON","file1FieldPath":"status","file2FieldPath":"status","operator":"="}'

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Codex Cleanup Smoke",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [
                                [
                                        sequenceNum: 10,
                                        ruleText   : "status = status",
                                        ruleType   : "FIELD_COMPARISON",
                                        expression : noopRule,
                                        enabled    : "Y",
                                ],
                        ],
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String
        String compareScopeId = createResult.savedRun.compareScopeId as String
        assertNotNull(savedRunId)
        assertNotNull(compareScopeId)

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\nA200\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\nA300\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(savedRunId, runResult.runResult.generatedOutput.savedRunId)

        Map<String, Object> outputListResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#GeneratedOutputs")
                .parameters([
                        savedRunId: savedRunId,
                        pageIndex : 0,
                        pageSize  : 10,
                        query     : "",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertTrue(((List) (outputListResult.generatedOutputs ?: [])).any { Map<String, Object> row ->
            row.fileName == runResult.runResult.generatedOutput.fileName
        })

        Map<String, Object> deleteResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.delete#SavedRun")
                .parameters([savedRunId: savedRunId])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError())
        assertEquals(true, deleteResult.deleted)
        assertEquals(savedRunId, deleteResult.deletedSavedRunId)
        assertEquals("ruleset", deleteResult.deletedRunType)
        assertEquals(1, deleteResult.deletedRuleCount)
        assertEquals(1, deleteResult.deletedCompareScopeCount)
        assertEquals(2, deleteResult.deletedCompareSourceCount)
        assertTrue((deleteResult.deletedGeneratedOutputCount as Integer) >= 1)

        assertNull(ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", savedRunId).useCache(false).one())
        assertNull(ec.entity.find("darpan.rule.RuleSetCompareScope").condition("compareScopeId", compareScopeId).useCache(false).one())
        assertEquals(0, ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", compareScopeId).useCache(false).list().size())

        Map<String, Object> listResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#SavedRuns")
                .parameters([
                        pageIndex: 0,
                        pageSize : 50,
                        query    : "",
                ])
                .disableAuthz()
                .call()

        List<Map<String, Object>> savedRuns = (List<Map<String, Object>>) (listResult.savedRuns ?: [])
        assertFalse(savedRuns.any { Map<String, Object> row -> row.savedRunId == savedRunId })

        Map<String, Object> postDeleteOutputListResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#GeneratedOutputs")
                .parameters([
                        savedRunId: savedRunId,
                        pageIndex : 0,
                        pageSize  : 10,
                        query     : "",
                ])
                .disableAuthz()
                .call()

        assertTrue(((List) (postDeleteOutputListResult.generatedOutputs ?: [])).isEmpty())
    }

    @Test
    void excludeFiltersAreLoadedInSequenceOrderForTheSource() {
        // Fixture: a compare source with two exclusion rows created out of order.
        String compareScopeId = createCompareScopeWithSource("FILE_2")
        createExcludeFilterRow(compareScopeId, "FILE_2", 2, "statusId", "ORDER_CANCELLED")
        createExcludeFilterRow(compareScopeId, "FILE_2", 1, "salesChannelEnumId", "POS_SALES_CHANNEL,DRAFT_SALES_CHANNEL")

        def source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId).condition("fileSide", "FILE_2")
                .disableAuthz().useCache(false).one()

        List<Map<String, Object>> filters = ReconciliationSavedRunSupport.resolveExtractExcludeFilters(ec, source)

        assertEquals(2, filters.size())
        assertEquals(1, filters[0].sequenceNum)
        assertEquals("salesChannelEnumId", filters[0].fieldExpression)
        assertEquals("EXCLUDE_IN", filters[0].operator)
        assertEquals("POS_SALES_CHANNEL,DRAFT_SALES_CHANNEL", filters[0].filterValues)
        assertEquals(2, filters[1].sequenceNum)
    }

    @Test
    void aBoardConfiguredJsonPathExclusionActuallyExcludesARawRecord() {
        // FINAL-REVIEW CRITICAL 1a. The rules board writes fieldExpression as the field pill's own
        // JSONPath ('$.records[*].salesChannelEnumId'); SourceFilterSupport.evaluate scans
        // TOP-LEVEL RECORD KEYS. Before the fix these never met: the rule loaded fine, reported
        // excludedCount 0, raised no error, and excluded nothing. Every assertion below is on the real
        // save -> store -> dispatch -> match path, so it fails the moment that translation is dropped.
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [
                [fieldExpression: '$.records[*].salesChannelEnumId', operator: "EXCLUDE_IN",
                 values         : ["POS_SALES_CHANNEL"]],
        ])

        // Storage keeps the operator-facing path, so the mark round-trips back onto the same pill.
        List rows = findFilterRows(savedRunId, "FILE_2")
        assertEquals(1, rows.size())
        assertEquals('$.records[*].salesChannelEnumId', rows[0].fieldExpression)

        String compareScopeId = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId).compareScope?.compareScopeId as String
        def source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId).condition("fileSide", "FILE_2")
                .disableAuthz().useCache(false).one()

        // The LOAD direction (what the UI hydrates its draft from) keeps the path.
        List<Map<String, Object>> loaded = ReconciliationSavedRunSupport.buildExcludeFilterResponse(ec, source)
        assertEquals(1, loaded.size())
        assertEquals('$.records[*].salesChannelEnumId', loaded[0].fieldExpression)

        // The DISPATCH direction (what the getter receives) is reduced to the record key.
        List<Map<String, Object>> dispatched = ReconciliationSavedRunSupport.resolveExtractExcludeFilters(ec, source)
        assertEquals(1, dispatched.size())
        assertEquals("salesChannelEnumId", dispatched[0].fieldExpression)

        // End to end: those dispatched rules, run through the getter's own parse + match, drop a raw
        // OMS-shaped record and keep one carrying a different channel.
        List<Map<String, Object>> parsed = SourceFilterSupport.parseRules(dispatched)
        assertNotNull(SourceFilterSupport.evaluate(
                [orderId: "O-1", salesChannelEnumId: "POS_SALES_CHANNEL"], parsed))
        assertNull(SourceFilterSupport.evaluate(
                [orderId: "O-2", salesChannelEnumId: "WEB_SALES_CHANNEL"], parsed))
    }

    @Test
    void savingAnExclusionOnAnUnresolvableFieldExpressionIsRejected() {
        // Fail closed at SAVE, not silently at extraction: an expression that reduces to no record
        // field could only ever match nothing.
        String savedRunId = createRuleSetRun()
        Map<String, Object> result = trySaveRuleSetWithFilters(savedRunId, [
                [fieldExpression: '$[*]', operator: "EXCLUDE_IN", values: ["POS_SALES_CHANNEL"]],
        ])

        assertTrue((result.errorMessage as String).contains("does not resolve to a record field"),
                "expected an unresolvable-field rejection, got: ${result.errorMessage}")
        assertEquals(0, findFilterRows(savedRunId, "FILE_2").size())
    }

    @Test
    void anIncludeFilterRoundTripsSaveLoadDispatchAndMatch() {
        // DAR-BE-054. Same real save -> store -> load -> dispatch -> match path the EXCLUDE_IN
        // round-trip above walks, so the include direction is proven end to end rather than at the
        // static. The operator is the only thing that differs, which is the point: nothing else in
        // the path needed to change to carry it.
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [
                [fieldExpression: '$.records[*].statusId', operator: "INCLUDE_IN",
                 values         : ["ORDER_APPROVED", "ORDER_COMPLETED"]],
        ])

        List rows = findFilterRows(savedRunId, "FILE_2")
        assertEquals(1, rows.size())
        assertEquals("INCLUDE_IN", rows[0].operator)
        assertEquals("ORDER_APPROVED,ORDER_COMPLETED", rows[0].filterValues)

        String compareScopeId = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId).compareScope?.compareScopeId as String
        def source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId).condition("fileSide", "FILE_2")
                .disableAuthz().useCache(false).one()

        List<Map<String, Object>> loaded = ReconciliationSavedRunSupport.buildExcludeFilterResponse(ec, source)
        assertEquals(1, loaded.size())
        assertEquals("INCLUDE_IN", loaded[0].operator)
        assertEquals(["ORDER_APPROVED", "ORDER_COMPLETED"], loaded[0].values)

        List<Map<String, Object>> dispatched = ReconciliationSavedRunSupport.resolveExtractExcludeFilters(ec, source)
        assertEquals(1, dispatched.size())
        assertEquals("statusId", dispatched[0].fieldExpression)
        assertEquals("INCLUDE_IN", dispatched[0].operator)

        // End to end through the getter's own parse + evaluate: a listed value survives, an
        // unlisted one is rejected on its value, and a record with no statusId at all is rejected
        // for want of the field — the asymmetry that only exists in the include direction.
        List<Map<String, Object>> parsed = SourceFilterSupport.parseRules(dispatched)
        assertNull(SourceFilterSupport.evaluate([orderId: "O-1", statusId: "ORDER_APPROVED"], parsed))
        assertEquals("VALUE",
                SourceFilterSupport.evaluate([orderId: "O-2", statusId: "ORDER_CANCELLED"], parsed).get("reason"))
        assertEquals("FIELD_ABSENT",
                SourceFilterSupport.evaluate([orderId: "O-3"], parsed).get("reason"))
    }

    @Test
    void savingTwoOperatorsOnOneFieldIsRejected() {
        // The board cannot produce this state — it stores one filter per field — so this guards the
        // service contract against a direct API caller, and it is rejected at SAVE rather than
        // becoming an intersection nobody typed on purpose.
        String savedRunId = createRuleSetRun()
        Map<String, Object> result = trySaveRuleSetWithFilters(savedRunId, [
                [fieldExpression: '$.records[*].statusId', operator: "INCLUDE_IN", values: ["ORDER_APPROVED"]],
                [fieldExpression: '$.records[*].statusId', operator: "EXCLUDE_IN", values: ["ORDER_CANCELLED"]],
        ])

        assertTrue((result.errorMessage as String).contains("already tests it with"),
                "expected a mixed-operator rejection, got: ${result.errorMessage}")
        assertEquals(0, findFilterRows(savedRunId, "FILE_2").size())
    }

    @Test
    void aFilterSavedWithNoOperatorStillStoresAsExclude() {
        // Every rule set saved before DAR-BE-054 submitted no operator at all. The column default
        // and the parse default must keep agreeing, or those rule sets change direction on upgrade.
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: '$.records[*].statusId', values: ["ORDER_CANCELLED"]]])

        assertEquals("EXCLUDE_IN", findFilterRows(savedRunId, "FILE_2")[0].operator)
    }

    @Test
    void sourceWithNoExcludeFilterRowsReturnsAnEmptyList() {
        String compareScopeId = createCompareScopeWithSource("FILE_1")

        def source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId).condition("fileSide", "FILE_1")
                .disableAuthz().useCache(false).one()

        assertEquals([], ReconciliationSavedRunSupport.resolveExtractExcludeFilters(ec, source))
    }

    @Test
    void savingExcludeFiltersPersistsThemInSubmittedOrder() {
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [
                [fieldExpression: "salesChannelEnumId", operator: "EXCLUDE_IN",
                 values: ["POS_SALES_CHANNEL", "DRAFT_SALES_CHANNEL"]],
                [fieldExpression: "statusId", operator: "EXCLUDE_IN", values: ["ORDER_CANCELLED"]],
        ])

        List rows = findFilterRows(savedRunId, "FILE_2")

        assertEquals(2, rows.size())
        assertEquals(1, rows[0].sequenceNum)
        assertEquals("salesChannelEnumId", rows[0].fieldExpression)
        assertEquals("POS_SALES_CHANNEL,DRAFT_SALES_CHANNEL", rows[0].filterValues)
        assertEquals(2, rows[1].sequenceNum)
        assertNotNull(rows[0].companyUserGroupId)
    }

    @Test
    void resavingReplacesRowsWithoutAccumulatingOrOrphaning() {
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "salesChannelEnumId", values: ["POS_SALES_CHANNEL"]]])
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "statusId", values: ["ORDER_CANCELLED"]]])

        List rows = findFilterRows(savedRunId, "FILE_2")

        assertEquals(1, rows.size())
        assertEquals("statusId", rows[0].fieldExpression)
    }

    @Test
    void explicitEmptyArrayClearsTheSidesRules() {
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "salesChannelEnumId", values: ["POS_SALES_CHANNEL"]]])
        saveRuleSetWithFilters(savedRunId, [])

        assertEquals(0, findFilterRows(savedRunId, "FILE_2").size())
    }

    @Test
    void omittingTheKeyLeavesExistingRulesAlone() {
        // An older or partial client must never silently wipe a configured exclusion.
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "salesChannelEnumId", values: ["POS_SALES_CHANNEL"]]])
        saveRuleSetWithoutFilterKeys(savedRunId)

        List rows = findFilterRows(savedRunId, "FILE_2")

        assertEquals(1, rows.size())
        assertEquals("salesChannelEnumId", rows[0].fieldExpression)
    }

    @Test
    void loadedRuleSetReturnsItsExcludeFilters() {
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "salesChannelEnumId",
                                             values         : ["POS_SALES_CHANNEL", "DRAFT_SALES_CHANNEL"]]])

        Map loaded = loadRuleSetRun(savedRunId)

        List filters = loaded.file2ExcludeFilters as List
        assertEquals(1, filters.size())
        assertEquals("salesChannelEnumId", filters[0].fieldExpression)
        assertEquals(["POS_SALES_CHANNEL", "DRAFT_SALES_CHANNEL"], filters[0].values)
    }

    // FILE_1's save/persist/load block is a structural mirror of FILE_2's throughout
    // ReconciliationFacadeServices.xml and buildExcludeFilterResponse, but every other test in this
    // file exercises FILE_2 only — prove FILE_1 independently so a copy-paste error there cannot hide.
    @Test
    void savingFile1ExcludeFiltersPersistsAndLoadsThemTheSameWayAsFile2() {
        String savedRunId = createRuleSetRun()
        Map<String, Object> result = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters(baseRuleSetSaveParams(savedRunId) +
                        ([file1ExcludeFilters: [[fieldExpression: "warehouseId", values: ["WH_DROPSHIP"]]]] as Map<String, Object>))
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())

        List rows = findFilterRows(savedRunId, "FILE_1")
        assertEquals(1, rows.size())
        assertEquals("warehouseId", rows[0].fieldExpression)
        assertEquals("WH_DROPSHIP", rows[0].filterValues)
        assertEquals(0, findFilterRows(savedRunId, "FILE_2").size())

        Map loaded = loadRuleSetRun(savedRunId)
        List filters = loaded.file1ExcludeFilters as List
        assertEquals(1, filters.size())
        assertEquals("warehouseId", filters[0].fieldExpression)
        assertEquals(["WH_DROPSHIP"], filters[0].values)
    }

    // Pins validate-before-delete: both tests below first save a VALID exclusion, then attempt an
    // invalid save, then assert the original rule survived. A fresh-run-with-nothing-to-delete version
    // of this test would still pass even if a future refactor reordered the FILE_2 block to delete
    // existing rows before validating the new payload — which would destroy an operator's
    // already-configured exclusions on a rejected save.
    @Test
    void blankFieldExpressionIsRejectedAtSave() {
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "salesChannelEnumId", values: ["POS_SALES_CHANNEL"]]])

        Map result = trySaveRuleSetWithFilters(savedRunId, [[fieldExpression: "  ", values: ["POS_SALES_CHANNEL"]]])

        assertTrue(result.errorMessage.toString().toLowerCase().contains("field"))
        List rows = findFilterRows(savedRunId, "FILE_2")
        assertEquals(1, rows.size())
        assertEquals("salesChannelEnumId", rows[0].fieldExpression)
    }

    @Test
    void emptyValueListIsRejectedAtSave() {
        String savedRunId = createRuleSetRun()
        saveRuleSetWithFilters(savedRunId, [[fieldExpression: "salesChannelEnumId", values: ["POS_SALES_CHANNEL"]]])

        Map result = trySaveRuleSetWithFilters(savedRunId, [[fieldExpression: "statusId", values: []]])

        assertTrue(result.errorMessage.toString().toLowerCase().contains("value"))
        List rows = findFilterRows(savedRunId, "FILE_2")
        assertEquals(1, rows.size())
        assertEquals("salesChannelEnumId", rows[0].fieldExpression)
    }

    // ── Fix round 1: create#RuleSetRun must be symmetric with save#RuleSetRun, not silently drop
    // exclusion filters (Moqui strips undeclared in-parameters before the action script ever runs —
    // "undeclared" is fail-silent, not fail-closed). ──

    @Test
    void creatingRuleSetRunWithExcludeFiltersPersistsThem() {
        String savedRunId = createRuleSetRun(
                [file2ExcludeFilters: [[fieldExpression: "salesChannelEnumId", values: ["POS_SALES_CHANNEL"]]]] as Map<String, Object>)

        List rows = findFilterRows(savedRunId, "FILE_2")
        assertEquals(1, rows.size())
        assertEquals("salesChannelEnumId", rows[0].fieldExpression)
        assertEquals("POS_SALES_CHANNEL", rows[0].filterValues)
        assertNotNull(rows[0].companyUserGroupId)
    }

    @Test
    void creatingRuleSetRunWithoutExcludeFilterKeysPersistsNone() {
        String savedRunId = createRuleSetRun()

        assertEquals(0, findFilterRows(savedRunId, "FILE_1").size())
        assertEquals(0, findFilterRows(savedRunId, "FILE_2").size())
    }

    @Test
    void creatingRuleSetRunWithAnInvalidExcludeFilterRejectsTheCreate() {
        Map<String, Object> createParams = baseRuleSetCreateParams() +
                ([file2ExcludeFilters: [[fieldExpression: "  ", values: ["POS_SALES_CHANNEL"]]]] as Map<String, Object>)

        ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters(createParams)
                .disableAuthz()
                .call()

        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errors.any { String message -> message.toLowerCase().contains("field") })
        // The invalid FILE_2 payload is validated after RuleSet/CompareScope/FILE_1 source rows are
        // already created within the same transaction — this proves the whole create rolled back
        // rather than leaving a partial RuleSet row behind under that run name.
        assertEquals(0, ec.entity.find("darpan.rule.RuleSet")
                .condition("ruleSetName", createParams.runName)
                .disableAuthz().useCache(false).list().size())
    }

    // ── Task 7: resolveExtractKeepFields — union rule-referenced fields instead of disabling
    // projection wholesale. Uses the real create#RuleSetRun path (not hand-built entity rows) so the
    // rule expressions go through the same normalizeRuleEntries/regenerateFieldComparisonRuleLogic
    // pipeline a real save would, then reads the persisted RuleSetCompareSource rows via
    // resolveRuleSetRun (the pattern findFilterRows above already established) and calls
    // resolveExtractKeepFields directly.

    @Test
    void resolveExtractKeepFieldsUnionsBaseKeyAndRuleFieldsWhenEveryRulePathResolves() {
        String expression = '{"type":"FIELD_COMPARISON","file1FieldPath":"$.records[*].statusId","file2FieldPath":"status","operator":"="}'
        String savedRunId = createRuleSetRun([
                file1PrimaryIdExpression: '$.records[*].orderId',
                file2PrimaryIdExpression: 'order_id',
                rules                   : [
                        [sequenceNum: 10, ruleText: "field comparison", ruleType: "FIELD_COMPARISON", expression: expression, enabled: "Y", severity: "WARN"],
                ],
        ])

        Map<String, Object> resolved = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId)
        Map<String, Object> sourceBySide = (Map<String, Object>) resolved.sourceBySide
        def file1Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_1]
        def file2Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_2]
        assertNotNull(file1Source)
        assertNotNull(file2Source)

        // Base (connector) field + the primaryIdExpression fallback field (no key-field rows exist)
        // + the rule field, unioned — not the old "any rule -> full record" bail-out.
        assertEquals(["externalId", "orderId", "statusId"],
                ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file1Source, "externalId"))
        assertEquals(["externalId", "order_id", "status"],
                ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file2Source, "externalId"))
    }

    @Test
    void resolveExtractKeepFieldsKeepsTheFieldsConclusionConditionsRead() {
        // DAR-BE-097: a conclusion that reads a field projection drops sees a blank, so it never fires, and a BLANK
        // condition fires on every record. The top-level field each side's conditions read must survive.
        String savedRunId = createRuleSetRun([file1PrimaryIdExpression: '$.records[*].orderId', file2PrimaryIdExpression: 'order_id'])
        Map<String, Object> sourceBySide = (Map<String, Object>) ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId).sourceBySide
        def file1Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_1]
        def file2Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_2]
        String scope = file1Source.compareScopeId as String
        String tenant = file1Source.companyUserGroupId as String
        ec.entity.makeValue("moqui.basic.EnumerationType").setAll([enumTypeId: "DarpanConclusion", description: "Conclusion"]).createOrUpdate()
        ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: "CONC_KEEP_TEST", enumTypeId: "DarpanConclusion",
                enumCode: "CONC_KEEP_TEST", description: "Keep test"]).createOrUpdate()
        ec.entity.makeValue("darpan.rule.RuleSetConclusionRule").setAll([compareScopeId: scope, sequenceNum: 10L,
                conclusionEnumId: "CONC_KEEP_TEST", appliesToBucket: "MISSING_FROM_FILE_2", companyUserGroupId: tenant]).create()
        [[1L, "FILE_1", "items.receivedQuantity"], [2L, "FILE_1", "returnChannelEnumId"], [3L, "FILE_2", "lineState"]].each { List c ->
            ec.entity.makeValue("darpan.rule.RuleSetConclusionCondition").setAll([compareScopeId: scope, sequenceNum: 10L,
                    conditionSeq: c[0], subject: c[1], fieldExpression: c[2], operator: "NOT_BLANK", checkLabel: "keep", companyUserGroupId: tenant]).create()
        }
        try {
            assertEquals(["externalId", "orderId", "items", "returnChannelEnumId"],
                    ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file1Source, "externalId"))
            assertEquals(["externalId", "order_id", "lineState"],
                    ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file2Source, "externalId"))
        } finally {
            // The class's cleanup deletes the run's scope; these rows would hold it.
            ec.entity.find("darpan.rule.RuleSetConclusionCondition").condition("compareScopeId", scope).disableAuthz().deleteAll()
            ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", scope).disableAuthz().deleteAll()
        }
    }

    /**
     * DAR-BE-453 (3.6.6 on UAT, Malbon R11 RS_100562): a condition that reads a conclusion lookup (soByShopifyId.tranId) reads
     * the looked-up record, not this side's: the lookup's name is no field of the side's read. Asked of the HotWax order read,
     * the live page plan refused the whole run ("cannot supply field(s) [soByShopifyId]"); only a kept copy, whose serving
     * ignores names it does not know, had hidden it.
     */
    @Test
    void resolveExtractKeepFieldsLeavesOutTheNameOfAConclusionLookup() {
        String savedRunId = createRuleSetRun([file1PrimaryIdExpression: '$.records[*].orderId', file2PrimaryIdExpression: 'order_id'])
        Map<String, Object> sourceBySide = (Map<String, Object>) ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId).sourceBySide
        def file1Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_1]
        String scope = file1Source.compareScopeId as String
        String tenant = file1Source.companyUserGroupId as String
        ec.entity.makeValue("moqui.basic.EnumerationType").setAll([enumTypeId: "DarpanConclusion", description: "Conclusion"]).createOrUpdate()
        ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: "CONC_KEEP_TEST", enumTypeId: "DarpanConclusion",
                enumCode: "CONC_KEEP_TEST", description: "Keep test"]).createOrUpdate()
        ec.entity.find("darpan.rule.RuleSetCompareScope").condition("compareScopeId", scope).disableAuthz().one()
                .set("conclusionLookupsJson", '[{"name":"soByShopifyId","subject":"FILE_1","idField":"externalId",' +
                        '"systemEnumId":"NETSUITE_SUITEQL","sourceConfigId":"NETSUITE_SUITEQL:100464","keyField":"shopifyOrderId"}]')
                .update()
        ec.entity.makeValue("darpan.rule.RuleSetConclusionRule").setAll([compareScopeId: scope, sequenceNum: 10L,
                conclusionEnumId: "CONC_KEEP_TEST", appliesToBucket: "MISSING_FROM_FILE_2", companyUserGroupId: tenant]).create()
        [[1L, "soByShopifyId.tranId"], [2L, "statusId"]].each { List c ->
            ec.entity.makeValue("darpan.rule.RuleSetConclusionCondition").setAll([compareScopeId: scope, sequenceNum: 10L,
                    conditionSeq: c[0], subject: "FILE_1", fieldExpression: c[1], operator: "NOT_BLANK", checkLabel: "keep", companyUserGroupId: tenant]).create()
        }
        try {
            assertEquals(["externalId", "orderId", "statusId"],
                    ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file1Source, "externalId"))
        } finally {
            ec.entity.find("darpan.rule.RuleSetConclusionCondition").condition("compareScopeId", scope).disableAuthz().deleteAll()
            ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", scope).disableAuthz().deleteAll()
        }
    }

    @Test
    void resolveExtractKeepFieldsDisablesProjectionOnlyForTheSideWithAnUnresolvableRulePath() {
        // $.shipGroups[*].facilityId is a genuinely nested per-record wildcard relative to
        // file1PrimaryIdExpression's records[*] boundary below — see task-7-report.md Fix Report.
        String expression = '{"type":"FIELD_COMPARISON","file1FieldPath":"$.shipGroups[*].facilityId","file2FieldPath":"facility","operator":"="}'
        String savedRunId = createRuleSetRun([
                file1PrimaryIdExpression: '$.records[*].orderId',
                file2PrimaryIdExpression: 'order_id',
                rules                   : [
                        [sequenceNum: 10, ruleText: "field comparison", ruleType: "FIELD_COMPARISON", expression: expression, enabled: "Y", severity: "WARN"],
                ],
        ])

        Map<String, Object> resolved = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId)
        Map<String, Object> sourceBySide = (Map<String, Object>) resolved.sourceBySide
        def file1Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_1]
        def file2Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_2]

        assertNull(ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file1Source, "externalId"))
        assertEquals(["externalId", "order_id", "facility"],
                ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file2Source, "externalId"))
    }

    @Test
    void resolveExtractKeepFieldsForARuleFreeScopeReturnsBaseAndKeyFieldsUnchanged() {
        String savedRunId = createRuleSetRun([
                file1PrimaryIdExpression: '$.records[*].orderId',
                file2PrimaryIdExpression: 'order_id',
                rules                   : [],
        ])

        Map<String, Object> resolved = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId)
        Map<String, Object> sourceBySide = (Map<String, Object>) resolved.sourceBySide
        def file1Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_1]
        def file2Source = sourceBySide[ReconciliationSavedRunSupport.FILE_SIDE_2]

        assertEquals(["externalId", "orderId"],
                ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file1Source, "externalId"))
        assertEquals(["externalId", "order_id"],
                ReconciliationSavedRunSupport.resolveExtractKeepFields(ec, file2Source, "externalId"))
    }

    private void seedCrossTenantMappingUsingReadableSchemas() {
        upsertEntity("moqui.security.UserGroup", [userGroupId: GORJANA], [
                userGroupId    : GORJANA,
                description    : "Gorjana",
                groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID,
        ])
        upsertEntity("darpan.mapping.ReconciliationMapping", [reconciliationMappingId: "GORJANA_MAPPING_WITH_KREWE_SCHEMAS"], [
                reconciliationMappingId: "GORJANA_MAPPING_WITH_KREWE_SCHEMAS",
                mappingName            : "Gorjana Cross Tenant Mapping",
                description            : "Cross-tenant mapping that reuses active-tenant schemas",
                companyUserGroupId     : GORJANA,
                createdByUserId        : TEST_USER_ID,
        ])
        upsertEntity("darpan.mapping.ReconciliationMappingMember", [mappingMemberId: "GorjanaCrossTenantOms"], [
                mappingMemberId        : "GorjanaCrossTenantOms",
                reconciliationMappingId: "GORJANA_MAPPING_WITH_KREWE_SCHEMAS",
                systemEnumId           : "OMS",
                fileTypeEnumId         : "DftCsv",
                schemaFileName         : "test-oms-order-id.schema.json",
                idFieldExpression      : "order_id",
        ])
        upsertEntity("darpan.mapping.ReconciliationMappingMember", [mappingMemberId: "GorjanaCrossTenantShopify"], [
                mappingMemberId        : "GorjanaCrossTenantShopify",
                reconciliationMappingId: "GORJANA_MAPPING_WITH_KREWE_SCHEMAS",
                systemEnumId           : "SHOPIFY",
                fileTypeEnumId         : "DftCsv",
                schemaFileName         : "test-shopify-order-id.schema.json",
                idFieldExpression      : "order_id",
        ])
    }

    @Test
    void activeRunResultIsTheTenantsNewestRunStillGoingAndNeverAnotherTenants() {
        // DAR-BE-146. The run page opens the live view from this one indexed read instead of polling the
        // generated-outputs list. KREWE is active; authz is disabled, so only the explicit tenant condition
        // stands between KREWE and GORJANA's newer run of the same saved run.
        String savedRunId = "RS_ACTIVE_LOOKUP"
        Timestamp now = ec.user.nowTimestamp
        Closure<Timestamp> minutesAgo = { int minutes -> new Timestamp(now.time - minutes * 60_000L) }
        Closure<Map<String, Object>> lookup = {
            ec.service.sync().name("facade.ReconciliationFacadeServices.get#ActiveRunResult")
                    .parameters([savedRunId: savedRunId]).disableAuthz().call()
        }
        ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("savedRunId", savedRunId)
                .disableAuthz().useCache(false).deleteAll()
        upsertEntity("moqui.security.UserGroup", [userGroupId: GORJANA], [
                userGroupId    : GORJANA,
                description    : "Gorjana",
                groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID,
        ])

        createRunResultRow("RRR_ACTIVE_GORJANA", savedRunId, GORJANA, "AUT_STAT_RUNNING", minutesAgo(0))
        assertNull(lookup().reconciliationRunResultId, "another tenant's run reads as no run")

        createRunResultRow("RRR_ACTIVE_OLD", savedRunId, KREWE, "AUT_STAT_RUNNING", minutesAgo(10))
        createRunResultRow("RRR_ACTIVE_DONE", savedRunId, KREWE, "AUT_STAT_SUCCESS", minutesAgo(0))
        assertNull(lookup().reconciliationRunResultId, "a run begun before the window, or one already ended, is not the new run")

        createRunResultRow("RRR_ACTIVE_PENDING", savedRunId, KREWE, "AUT_STAT_PENDING", minutesAgo(1))
        createRunResultRow("RRR_ACTIVE_NEW", savedRunId, KREWE, "AUT_STAT_RUNNING", new Timestamp(now.time - 1_000L))
        Map<String, Object> result = lookup()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals("RRR_ACTIVE_NEW", result.reconciliationRunResultId)
    }

    @Test
    void generatedOutputsForOneSavedRunListOnlyThatRunsRows() {
        // DAR-BE-146. The saved-run filter now runs in the query; a legacy row named by its mapping id
        // alone still belongs to the run, and another saved run's row does not. Old rows of a retired mapping run
        // (OC21) stay in history, so this checks membership rather than an exact list.
        String mappingId = "OrderIdSchemaMap"
        Timestamp now = ec.user.nowTimestamp
        createRunResultRow("RRR_FILTER_MINE", mappingId, KREWE, "AUT_STAT_RUNNING", now)
        createRunResultRow("RRR_FILTER_LEGACY", null, KREWE, "AUT_STAT_FAILED", now, mappingId)
        createRunResultRow("RRR_FILTER_OTHER", "RS_FILTER_OTHER", KREWE, "AUT_STAT_FAILED", now)

        Map<String, Object> result = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#GeneratedOutputs")
                .parameters([savedRunId: mappingId, pageIndex: 0, pageSize: 200, query: ""])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.generatedOutputs
        List<String> ids = rows*.reconciliationRunResultId
        assertTrue(ids.containsAll(["RRR_FILTER_MINE", "RRR_FILTER_LEGACY"]), ids.toString())
        assertFalse(ids.contains("RRR_FILTER_OTHER"), ids.toString())
        assertTrue(rows.every { Map<String, Object> row -> (row.savedRunId ?: row.reconciliationMappingId) == mappingId }, rows.toString())
    }

    private void createRunResultRow(String runResultId, String savedRunId, String tenantId, String statusEnumId,
            Timestamp createdDate, String reconciliationMappingId = null) {
        ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("reconciliationRunResultId", runResultId)
                .disableAuthz().useCache(false).deleteAll()
        ec.entity.makeValue("darpan.reconciliation.ReconciliationRunResult").setAll([
                reconciliationRunResultId: runResultId,
                savedRunId               : savedRunId,
                reconciliationMappingId  : reconciliationMappingId,
                companyUserGroupId       : tenantId,
                statusEnumId             : statusEnumId,
                createdDate              : createdDate,
                startedDate              : createdDate,
                lastUpdatedDate          : createdDate,
        ]).create()
    }

    private void seedPermissionGroup(String permissionGroupId, String description) {
        upsertEntity("moqui.security.UserGroup", [userGroupId: permissionGroupId], [
                userGroupId    : permissionGroupId,
                description    : description,
                groupTypeEnumId: TenantAccessSupport.DARPAN_PERMISSION_GROUP_TYPE_ENUM_ID,
        ])
    }

    private void replaceTenantPermission(String tenantId, String permissionGroupId) {
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push(
                "replaceSavedRunTenantPermission",
                ArtifactExecutionInfo.AT_OTHER,
                ArtifactExecutionInfo.AUTHZA_ALL,
                false
        )
        ec.artifactExecution.setAnonymousAuthorizedAll()
        try {
            ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME)
                    .condition("tenantUserGroupId", tenantId)
                    .condition("userId", TEST_USER_ID)
                    .disableAuthz()
                    .useCache(false)
                    .deleteAll()
        } finally {
            ec.artifactExecution.pop(aei)
            if (!alreadyDisabled) ec.artifactExecution.enableAuthz()
        }
        upsertEntity(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [
                tenantUserGroupId    : tenantId,
                userId               : TEST_USER_ID,
                permissionUserGroupId: permissionGroupId,
                fromDate             : TEST_FROM_DATE,
        ], [
                tenantUserGroupId    : tenantId,
                userId               : TEST_USER_ID,
                permissionUserGroupId: permissionGroupId,
                fromDate             : TEST_FROM_DATE,
        ])
    }

    /**
     * DAR-BE-400b (Aditi 2026-11-29): an all-upload rule-set run takes the staged pipeline (each side staged and counted, then
     * compare and write) instead of reconcile#GenericFiles, and keeps what that service stored for it: its CSV reconciliation
     * type on the row and the document, and ruleDifferenceFields as a list.
     */
    @Test
    void anAllUploadRunTakesTheStagedPipelineAndKeepsItsUploadMetadata() {
        Map<String, Object> run = createAndRunCsvSavedRun("Upload Through The Staged Pipeline")
        String runResultId = run.runResult.reconciliationRunResultId as String
        List steps = ec.entity.find("darpan.reconciliation.ReconciliationRunStep").condition("reconciliationRunResultId", runResultId)
                .orderBy("stageSequence").disableAuthz().useCache(false).list()
        List<String> stages = steps*.stageCode as List<String>
        assertTrue(stages.containsAll([RunObservability.STAGE_EXTRACT_FILE1, RunObservability.STAGE_EXTRACT_FILE2,
                RunObservability.STAGE_COMPARE, RunObservability.STAGE_WRITE_OUTPUT]), stages.toString())
        assertEquals([3, 3], steps.findAll { it.stageCode in [RunObservability.STAGE_EXTRACT_FILE1, RunObservability.STAGE_EXTRACT_FILE2] }
                .collect { it.recordCount as Integer }, "each uploaded side is counted as it is staged")
        def row = ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("reconciliationRunResultId", runResultId)
                .disableAuthz().useCache(false).one()
        assertEquals("CSV", row.reconciliationType)
        ec.message.clearErrors()
        Map page = ReconciliationOutputSupport.getGeneratedOutputDifferences(ec, run.runResult.generatedOutput.fileName, 0, 10, null, null, null, true)
        assertEquals("CSV", page.metadata.reconciliation)
        assertEquals([], run.runResult.ruleDifferenceFields)
    }

    /** DAR-BE-400b (Aditi 2026-11-29, Q2): an uploaded side with no records closes the run NO_DATA before the compare. */
    @Test
    void anUploadWithNoRecordsClosesTheRunNoData() {
        loginAsTenantUser(TEST_USER_ID, "test.customer", KREWE, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
        Map<String, Object> created = ec.service.sync().name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([runName: "Upload With An Empty Side", file1SystemEnumId: "OMS", file2SystemEnumId: "SHOPIFY",
                             file1CompareColumn: "order_id", file2CompareColumn: "order_id"]).disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        Map<String, Object> run = ec.service.sync().name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([savedRunId: created.savedRun.savedRunId, file1Name: "orders-1.csv", file1Text: "order_id\nA100\n",
                             file2Name: "orders-2.csv", file2Text: "order_id\n", hasHeader: true]).disableAuthz().call()
        ec.message.clearErrors()
        def row = ec.entity.find("darpan.reconciliation.ReconciliationRunResult").condition("savedRunId", created.savedRun.savedRunId)
                .disableAuthz().useCache(false).list().find()
        assertNotNull(row, run?.toString())
        assertEquals(RunObservability.STATUS_NO_DATA, row.statusEnumId, run?.toString())
        List<String> stages = ec.entity.find("darpan.reconciliation.ReconciliationRunStep").condition("reconciliationRunResultId", row.reconciliationRunResultId)
                .disableAuthz().useCache(false).list()*.stageCode as List<String>
        assertFalse(stages.contains(RunObservability.STAGE_COMPARE), "an empty side closes before the compare: ${stages}")
    }

    private Map<String, Object> createAndRunCsvSavedRun(String runName) {
        loginAsTenantUser(
                TEST_USER_ID,
                "test.customer",
                KREWE,
                TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID
        )

        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#CsvRun")
                .parameters([
                        runName           : runName,
                        file1SystemEnumId : "OMS",
                        file2SystemEnumId : "SHOPIFY",
                        file1CompareColumn: "order_id",
                        file2CompareColumn: "order_id",
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())

        Map<String, Object> runResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.run#SavedRunDiff")
                .parameters([
                        savedRunId: createResult.savedRun.savedRunId,
                        file1Name : "orders-1.csv",
                        file1Text : "order_id\nA100\nA200\nA300\n",
                        file2Name : "orders-2.csv",
                        file2Text : "order_id\nA200\nA300\nA400\n",
                        hasHeader : true,
                ])
                .disableAuthz()
                .call()

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        return runResult
    }

    private void deleteLegacySystemSourceAliases() {
        ["HOTWAX", "DarSysOms", "DarSysShopify", "DarSysNetSuite", "DarSysNetsuite", "DarSysSapi"].each { String enumId ->
            ec.entity.find("moqui.basic.Enumeration")
                    .condition("enumId", enumId)
                    .disableAuthz()
                    .useCache(false)
                    .deleteAll()
        }
    }

    private void upsertLegacySystemSourceAliases() {
        upsertEntity("moqui.basic.Enumeration", [enumId: "DarSysOms"], [
                enumId    : "DarSysOms",
                enumTypeId: "DarpanSystemSource",
                enumCode  : "HOTWAX",
                description: "HotWax legacy alias",
                sequenceNum: 1,
        ])
        upsertEntity("moqui.basic.Enumeration", [enumId: "DarSysShopify"], [
                enumId    : "DarSysShopify",
                enumTypeId: "DarpanSystemSource",
                enumCode  : "SHOPIFY",
                description: "Shopify legacy alias",
                sequenceNum: 2,
        ])
    }

    private String updateJsonSchemaSystemEnumId(String schemaName, String systemEnumId) {
        def schema = ec.entity.find("darpan.reconciliation.JsonSchema")
                .condition("schemaName", schemaName)
                .disableAuthz()
                .useCache(false)
                .one()
        assertNotNull(schema)
        String previousSystemEnumId = schema.systemEnumId as String
        schema.set("systemEnumId", systemEnumId)
        schema.update()
        return previousSystemEnumId
    }

    private void updateCompareSourceSystemEnumId(String compareScopeId, String fileSide, String systemEnumId) {
        def source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId)
                .condition("fileSide", fileSide)
                .disableAuthz()
                .useCache(false)
                .one()
        assertNotNull(source)
        source.set("systemEnumId", systemEnumId)
        source.update()
    }

    private void deleteRuleSetRunEntities(String ruleSetId, String compareScopeId) {
        // A fixture that was RUN leaves ReconciliationRunResult rows on its scope (RECRES_SCOPE/RECRES_RULESET), and those
        // carry children of their own: remove them first, children before parents, or the scope delete below is refused.
        List<String> runResultIds = (ec.entity.find("darpan.reconciliation.ReconciliationRunResult")
                .condition("compareScopeId", compareScopeId)
                .disableAuthz().useCache(false).list() +
                ec.entity.find("darpan.reconciliation.ReconciliationRunResult")
                        .condition("ruleSetId", ruleSetId)
                        .disableAuthz().useCache(false).list())
                .collect { it.get("reconciliationRunResultId") as String }.unique()
        if (runResultIds) {
            ["darpan.reconciliation.ReconciliationRunStep",
             "darpan.reconciliation.ReconciliationRunNotifySubscription", "darpan.reconciliation.ReconciliationAutomationExecution"].each { String child ->
                ec.entity.find(child).condition("reconciliationRunResultId", "in", runResultIds).disableAuthz().useCache(false).deleteAll()
            }
            ec.entity.find("darpan.reconciliation.ReconciliationRunResult")
                    .condition("reconciliationRunResultId", "in", runResultIds).disableAuthz().useCache(false).deleteAll()
        }
        // RuleSetCompareSourceFilter/KeyField FK-reference RuleSetCompareSource (RSCFL_SOURCE/
        // RSCKF_SOURCE on compareScopeId+fileSide) — delete children first or the parent delete below
        // throws a constraint violation for any fixture that created exclusion filters or key fields.
        ec.entity.find("darpan.rule.RuleSetCompareSourceFilter")
                .condition("compareScopeId", compareScopeId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        ec.entity.find("darpan.rule.RuleSetCompareSourceKeyField")
                .condition("compareScopeId", compareScopeId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", compareScopeId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        ec.entity.find("darpan.rule.RuleSetCompareScope")
                .condition("compareScopeId", compareScopeId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        ec.entity.find("darpan.rule.Rule")
                .condition("ruleSetId", ruleSetId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        ec.entity.find("darpan.rule.RuleSet")
                .condition("ruleSetId", ruleSetId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
    }

    private void deleteAutomationSourceTypeReferences(String sourceTypeEnumId) {
        ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("sourceTypeEnumId", sourceTypeEnumId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource")
                .condition("sourceTypeEnumId", sourceTypeEnumId)
                .disableAuthz()
                .useCache(false)
                .deleteAll()
    }

    private void upsertAutomationSourceTypeApi() {
        upsertEntity("moqui.basic.EnumerationType", [enumTypeId: "AutomationSourceType"], [
                enumTypeId : "AutomationSourceType",
                description: "Automation source type",
        ])
        upsertEntity("moqui.basic.Enumeration", [enumId: "AUT_SRC_API"], [
                enumId    : "AUT_SRC_API",
                enumTypeId: "AutomationSourceType",
                enumCode  : "API",
                description: "API source",
                sequenceNum: 1,
        ])
    }

    private void seedOmsRestSourceConfig(String tenantId, String configId) {
        upsertEntity("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: configId], [
                omsRestSourceConfigId : configId,
                description           : "Krewe OMS Orders",
                companyUserGroupId    : tenantId,
                createdByUserId       : TEST_USER_ID,
                baseUrl               : "https://oms.example.invalid",
                authType              : "NONE",
                connectTimeoutSeconds : 30L,
                readTimeoutSeconds    : 60L,
                isActive              : "Y",
                canReadOrders         : "Y",
                createdDate           : TEST_FROM_DATE,
                lastUpdatedDate       : TEST_FROM_DATE,
        ])
    }

    private void seedShopifyAuthConfig(String tenantId, String configId) {
        upsertEntity("darpan.shopify.ShopifyAuthConfig", [shopifyAuthConfigId: configId], [
                shopifyAuthConfigId: configId,
                description        : "Krewe Shopify",
                companyUserGroupId : tenantId,
                createdByUserId    : TEST_USER_ID,
                shopApiUrl         : "https://krewe.myshopify.com",
                apiVersion         : "2026-01",
                accessToken        : "shpat_test",
                isActive           : "Y",
                canReadOrders      : "Y",
        ])
    }

    private void loginAsTenantUser(String userId, String username, String tenantId, String permissionGroupId) {
        seedPermissionGroup(permissionGroupId, permissionGroupId)
        upsertEntity("moqui.security.UserGroup", [userGroupId: tenantId], [
                userGroupId    : tenantId,
                description    : tenantId,
                groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID,
        ])
        upsertEntity("moqui.security.UserAccount", [userId: userId], [
                userId        : userId,
                username      : username,
                userFullName  : username,
                currentPassword: "",
                disabled      : "N",
        ])
        upsertEntity("moqui.security.UserGroupMember", [
                userGroupId: tenantId,
                userId     : userId,
                fromDate   : TEST_FROM_DATE,
        ], [
                userGroupId: tenantId,
                userId     : userId,
                fromDate   : TEST_FROM_DATE,
        ])
        upsertEntity(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [
                tenantUserGroupId    : tenantId,
                userId               : userId,
                permissionUserGroupId: permissionGroupId,
                fromDate             : TEST_FROM_DATE,
        ], [
                tenantUserGroupId    : tenantId,
                userId               : userId,
                permissionUserGroupId: permissionGroupId,
                fromDate             : TEST_FROM_DATE,
        ])

        if (!ec.user.internalLoginUser(userId)) {
            ec.user.internalLoginUser(username)
        }
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, tenantId)
        ec.message.clearErrors()
    }

    // Creates a full rule-set compare scope (both file sides) through the real create#RuleSetRun
    // facade path, so the resulting RuleSetCompareScope/RuleSetCompareSource rows carry the same
    // denormalized companyUserGroupId tenant stamp production runs produce. fileSide only varies the
    // run name so repeated calls within one test do not collide.
    private String createCompareScopeWithSource(String fileSide) {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters([
                        runName                 : "Exclude Filter Fixture ${fileSide}",
                        file1SystemEnumId       : "OMS",
                        file1FileTypeEnumId     : "DftCsv",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2FileTypeEnumId     : "DftCsv",
                        file2PrimaryIdExpression: "order_id",
                        rules                   : [],
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        ruleSetRunFixturesToCleanUp << [ruleSetId: createResult.savedRun.ruleSetId as String,
                                        compareScopeId: createResult.savedRun.compareScopeId as String]
        return createResult.savedRun.compareScopeId as String
    }

    // RuleSetCompareSourceFilter carries its own denormalized companyUserGroupId (mirroring
    // RuleSetCompareSourceKeyField), so the fixture stamps it explicitly to KREWE — the active tenant
    // this file logs in as by default (see clearErrors()) — the same way production create#RuleSetRun
    // stamps sibling child rows from the parent RuleSet.
    private void createExcludeFilterRow(String compareScopeId, String fileSide, int sequenceNum,
                                        String fieldExpression, String filterValues) {
        ec.service.sync().name("create#darpan.rule.RuleSetCompareSourceFilter").parameters([
                compareScopeId    : compareScopeId,
                fileSide          : fileSide,
                sequenceNum       : sequenceNum,
                fieldExpression   : fieldExpression,
                operator          : "EXCLUDE_IN",
                filterValues      : filterValues,
                companyUserGroupId: KREWE,
        ]).disableAuthz().call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
    }

    private void upsertEntity(String entityName, Map<String, Object> pkFields, Map<String, Object> fields) {
        def existing = ec.entity.find(entityName)
                .condition(pkFields)
                .disableAuthz()
                .useCache(false)
                .one()
        if (existing != null) return

        ReconciliationSmokeTestSupport.insertEntityDirect(ec, entityName, fields)
    }

    // ── Task 7 fixtures: save#RuleSetRun exclusion-filter persistence and list#SavedRuns load ──

    // RULE_SET has a unique (companyUserGroupId, ruleSetName) constraint (RULESET_TENANT_NAME) — every
    // call needs a unique runName; the server mints the ruleSetId separately.
    private Map<String, Object> baseRuleSetCreateParams() {
        return [
                runName                 : "Exclude Filter Save Fixture ${UUID.randomUUID()}".toString(),
                file1SystemEnumId       : "OMS",
                file1FileTypeEnumId     : "DftCsv",
                file1PrimaryIdExpression: "order_id",
                file2SystemEnumId       : "SHOPIFY",
                file2FileTypeEnumId     : "DftCsv",
                file2PrimaryIdExpression: "order_id",
                rules                   : [],
        ] as Map<String, Object>
    }

    // extraParams layers on top of baseRuleSetCreateParams — used by the create-time exclude-filter
    // tests to pass file1ExcludeFilters/file2ExcludeFilters without duplicating the six required
    // source fields. Asserts success; use the raw ec.service.sync() call directly (see
    // creatingRuleSetRunWithAnInvalidExcludeFilterRejectsTheCreate) to test a rejected create.
    private String createRuleSetRun(Map<String, Object> extraParams = [:]) {
        Map<String, Object> createResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.create#RuleSetRun")
                .parameters(baseRuleSetCreateParams() + extraParams)
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String savedRunId = createResult.savedRun.savedRunId as String
        String compareScopeId = createResult.savedRun.compareScopeId as String
        ruleSetRunFixturesToCleanUp.add([ruleSetId: savedRunId, compareScopeId: compareScopeId])
        return savedRunId
    }

    // Every field save#RuleSetRun requires besides savedRunId itself; filter-specific tests only vary
    // the file2ExcludeFilters key layered on top of this, matching ruleSetRunSaveUpdatesRunSetupWithoutTouchingRules above.
    // runName is derived from savedRunId (not a fixed literal) so repeated saves within one test
    // re-assert the same name (no-op, no collision) while different tests' distinct rule sets never
    // collide on the RULESET_TENANT_NAME (companyUserGroupId, ruleSetName) unique constraint.
    private Map<String, Object> baseRuleSetSaveParams(String savedRunId) {
        return [
                savedRunId              : savedRunId,
                runName                 : "Exclude Filter Save Fixture ${savedRunId}".toString(),
                file1SystemEnumId       : "OMS",
                file1FileTypeEnumId     : "DftCsv",
                file1PrimaryIdExpression: "order_id",
                file2SystemEnumId       : "SHOPIFY",
                file2FileTypeEnumId     : "DftCsv",
                file2PrimaryIdExpression: "order_id",
        ] as Map<String, Object>
    }

    private Map<String, Object> saveRuleSetWithFilters(String savedRunId, List filters) {
        Map<String, Object> result = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters(baseRuleSetSaveParams(savedRunId) + ([file2ExcludeFilters: filters] as Map<String, Object>))
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        return result
    }

    private void saveRuleSetWithoutFilterKeys(String savedRunId) {
        Map<String, Object> result = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters(baseRuleSetSaveParams(savedRunId))
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
    }

    // Unlike saveRuleSetWithFilters, this never asserts success — it hands back whatever ec.message
    // accumulated so the caller can assert on the rejection instead of an uncaught exception. Moqui's
    // ServiceCallSyncImpl catches Throwable from service actions and converts it into ec.message
    // errors rather than letting it propagate, so validateExcludeFilterPayload's thrown
    // IllegalArgumentException surfaces here, not as a Groovy exception at the call site.
    private Map<String, Object> trySaveRuleSetWithFilters(String savedRunId, List filters) {
        Map<String, Object> result = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.save#RuleSetRun")
                .parameters(baseRuleSetSaveParams(savedRunId) + ([file2ExcludeFilters: filters] as Map<String, Object>))
                .disableAuthz()
                .call()
        String errorMessage = ec.message.hasError() ? ec.message.errors.join("; ") : ""
        return ((result ?: [:]) as Map<String, Object>) + ([errorMessage: errorMessage] as Map<String, Object>)
    }

    private Map<String, Object> loadRuleSetRun(String savedRunId) {
        Map<String, Object> listResult = ec.service.sync()
                .name("facade.ReconciliationFacadeServices.list#SavedRuns")
                .parameters([pageIndex: 0, pageSize: 20, query: savedRunId])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        List<Map<String, Object>> savedRuns = (List<Map<String, Object>>) (listResult.savedRuns ?: [])
        return savedRuns.find { Map<String, Object> row -> row.savedRunId == savedRunId } as Map<String, Object>
    }

    // NOTE: adapted from the task brief, which named the first parameter "compareScopeId" and passed
    // savedRunId directly as if the two were interchangeable. They are not — the compareScopeId is
    // minted separately (CS_<n>) from the ruleSetId (RS_<n>), so querying on savedRunId
    // as compareScopeId would silently match zero rows. This resolves the real compareScopeId from
    // the savedRunId (ruleSetId) first.
    private List findFilterRows(String savedRunId, String fileSide) {
        String compareScopeId = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId).compareScope?.compareScopeId as String
        return ec.entity.find("darpan.rule.RuleSetCompareSourceFilter")
                .condition("compareScopeId", compareScopeId)
                .condition("fileSide", fileSide)
                .orderBy("sequenceNum").disableAuthz().useCache(false).list() ?: []
    }

    // ------------------------------------------------------------------------------------- DAR-BE-318 plan 3b-2b, Task 13

    /**
     * Review M6: Spark Keep runs inside the real run#SavedRunDiff, through Moqui, and the classes its UDFs live in are resolved
     * where a deployed image keeps them. A made-up coded connector (KL_SMOKE) places Keep in Spark; its read (an extracted source,
     * AUT_SRC_DB, so apiRuleSetRunFailsBeforeCompareSourceInsertWhenSourceTypeEnumIsMissing's AUT_SRC_API sweep leaves it alone) is sent no filters,
     * and the run sets aside, at ingest, the record the scope's filter rejects (front-end A's case-fold is a UDF).
     *
     * What loaded the classes is recorded, not assumed (printed as "KEEP-CLASSLOADERS ..." in this test's output):
     * <ul>
     * <li>the driver: the loader that defines KeepColumnSupport$Fold when asked through Moqui's runtime loader (ec.classLoader).
     *     Moqui's MClassLoader asks its parents first, so on the Gradle test classpath that is the application loader; in a
     *     deployed image the darpan jar is on no parent, so it is MClassLoader itself;</li>
     * <li>the Spark task threads, which deserialize the UDF: their context loader chain must reach Moqui's MClassLoader, the
     *     one loader that can define darpan classes in a deployed image. This test asserts it does.</li>
     * </ul>
     */
    @Test
    void aSparkKeptSideRunsThroughRunSavedRunDiffAndItsKeepClassesResolveThroughMoqui() {
        String service = "reconciliation.KeepLiveTestExtractionServices.extract#KeepLiveRecords"
        ec.entity.makeDataLoader().xmlText("""<entity-facade-xml type="seed">
            <darpan.reconciliation.SourceSystemConnector systemEnumId="KL_SMOKE" extractServiceName="${service}"
                expectedSourceConfigType="KL_SMOKE_TYPE" configParameterName="projConfigId" dateFromParameterName="windowStart"
                dateToParameterName="windowEnd" preserveWindowInstants="Y" filterParameterName="sourceFilters"
                excludedRecordsSidecar="Y" enabled="Y" keepLinesJson="[]"/>
            <moqui.basic.Enumeration enumId="KL_SMOKE" enumTypeId="DarpanSystemSource" description="Keep smoke (made up)"/>
            <darpan.rule.RuleSet ruleSetId="KL_SMOKE_RS" ruleSetName="Keep smoke" companyUserGroupId="${KREWE}"/>
            <darpan.rule.RuleSetCompareScope compareScopeId="KL_SMOKE_RS" ruleSetId="KL_SMOKE_RS" objectType="ORDER"
                companyUserGroupId="${KREWE}" description="Keep smoke"/>
            <darpan.rule.RuleSetCompareSource compareScopeId="KL_SMOKE_RS" fileSide="FILE_1" systemEnumId="KL_SMOKE"
                sourceTypeEnumId="AUT_SRC_DB" sourceConfigId="kl-smoke" sourceConfigType="KL_SMOKE_TYPE" fileTypeEnumId="DftJson"
                recordRootExpression="records" primaryIdExpression="orderId" companyUserGroupId="${KREWE}"/>
            <darpan.rule.RuleSetCompareSource compareScopeId="KL_SMOKE_RS" fileSide="FILE_2" systemEnumId="SHOPIFY" fileTypeEnumId="DftJson"
                recordRootExpression="records" primaryIdExpression="orderId" companyUserGroupId="${KREWE}"/>
            <darpan.rule.RuleSetCompareSourceFilter compareScopeId="KL_SMOKE_RS" fileSide="FILE_1" sequenceNum="1"
                fieldExpression="\$.records[*].channel" operator="EXCLUDE_IN" filterValues="TEST" companyUserGroupId="${KREWE}"/>
        </entity-facade-xml>""").dummyFks(true).load()
        KeepLiveTestExtracts.RECORDS.put("kl-smoke", [[orderId: "S1", channel: "WEB"], [orderId: "S2", channel: " test"]])
        KeepLiveTestExtracts.CALLS.clear()

        Map out = ec.service.sync().name("facade.ReconciliationFacadeServices.run#SavedRunDiff").parameters([
                savedRunId     : "KL_SMOKE_RS",
                windowStartDate: Timestamp.valueOf("2026-11-10 00:00:00"),
                windowEndDate  : Timestamp.valueOf("2026-11-11 00:00:00"),
                file2Name      : "ledger.json",
                file2Text      : groovy.json.JsonOutput.toJson([records: [[orderId: "S1"]]]),
        ]).call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(0L, out.runResult.differenceCount as long, "S2 is set aside by Spark Keep, so the ledger's lack of it is no difference")

        Map sent = KeepLiveTestExtracts.CALLS.find { it.projConfigId == "kl-smoke" }
        assertNull(sent.sourceFilters, "the read is sent no filters: Keep runs in Spark")
        File extract = new File(darpan.facade.common.DataManagerSupport.resolveDirectoryFile(ec, sent.outputLocation as String, false),
                sent.fileName as String)
        Map summary = darpan.reconciliation.source.KeepArtifacts.forExtract(extract)
        assertEquals([1L, 1L], [summary.keptCount as long, summary.setAsideCount as long], "the Keep step ran inside the run: ${summary}")
        assertEquals(["S2"], ((Map) new groovy.json.JsonSlurper().parse(new File(extract.parentFile,
                darpan.reconciliation.conclusion.ExcludedRecordsSidecar.fileNameFor(extract.name)))).records*.orderId)

        // the driver: which loader defines the UDF class when asked through Moqui's runtime loader
        ClassLoader moqui = ec.factory.classLoader
        Class fold = moqui.loadClass("darpan.reconciliation.source.KeepColumnSupport\$Fold")
        // the task threads: the UDF is deserialized there, through their context loader
        org.apache.spark.sql.SparkSession spark = org.apache.spark.sql.SparkSession.active()
        Map task = (Map) new groovy.json.JsonSlurper().parseText(spark.range(1).map(new KeepLoaderProbe(),
                org.apache.spark.sql.Encoders.STRING()).collectAsList()[0] as String)
        Map record = [moquiLoader         : "${moqui.class.name}@${System.identityHashCode(moqui)}".toString(),
                      driverFoldDefinedBy : fold.classLoader?.class?.name,
                      driverFoldIsTestClass: fold.is(darpan.reconciliation.source.KeepColumnSupport.Fold),
                      taskThread          : task.taskThread,
                      taskContextChain    : task.contextChain,
                      taskFoldDefinedBy   : task.foldDefinedBy,
                      sparkUiEnabled      : spark.conf().get("spark.ui.enabled")]
        assertTrue(((List<String>) task.contextChain).contains(record.moquiLoader as String),
                "the Spark task threads resolve classes through Moqui's MClassLoader, where a deployed image keeps darpan: ${record}")
        assertEquals(fold.classLoader?.class?.name, task.foldDefinedBy, "driver and task threads resolve the same class: ${record}")
        assertEquals("false", record.sparkUiEnabled)
    }

    /** Runs on a Spark task thread: its context loader chain (class@identity) and who defines the Keep UDF class through it. */
    static class KeepLoaderProbe implements org.apache.spark.api.java.function.MapFunction<Long, String> {
        String call(Long ignored) {
            ClassLoader context = Thread.currentThread().contextClassLoader
            List<String> chain = []
            for (ClassLoader l = context; l != null; l = parentOf(l)) chain << "${l.class.name}@${System.identityHashCode(l)}".toString()
            Class fold = Class.forName("darpan.reconciliation.source.KeepColumnSupport\$Fold", false, context)
            return groovy.json.JsonOutput.toJson([taskThread: Thread.currentThread().name, contextChain: chain,
                                                  foldDefinedBy: fold.classLoader?.class?.name])
        }

        /** The loader's parent; Spark's ExecutorClassLoader has none of its own and delegates to its parentLoader field. */
        private static ClassLoader parentOf(ClassLoader loader) {
            if (loader.parent != null) return loader.parent
            for (Class c = loader.class; c != null; c = c.superclass) {
                java.lang.reflect.Field field = c.declaredFields.find { it.name == "parentLoader" }
                if (field != null) {
                    field.accessible = true
                    return (ClassLoader) field.get(loader)
                }
            }
            return null
        }
    }
}
