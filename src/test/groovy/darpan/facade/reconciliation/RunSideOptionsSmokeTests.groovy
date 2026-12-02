package darpan.facade.reconciliation


import darpan.reconciliation.automation.AutomationExtractStep
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import darpan.reconciliation.support.TestHelpers
import groovy.json.JsonOutput
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-UI-064 — a run side's own choices, set when the run is created: repeated-key handling, and the extract options its
 * connector declares (gorjana R16 reads only cancelled OMS returns). The manual run hands those options to the extract
 * without letting them displace the config id or the window.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class RunSideOptionsSmokeTests {

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "run-side-options")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/MappingSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SourceSystemConnectorSeedData.xml")
        // DAR-BE-318 (3b-2b Ruling 3b2b-29): a Spark-kept side needs its connector's Keep lines loaded. They come from the
        // system repo's connector seed (darpan-hotwax: none of its own, "[]"), which a core test does not load.
        ["OMS_GQL", "OMS_RETURNS_GQL"].each { String system ->
            ec.entity.find("darpan.reconciliation.SourceSystemConnector").condition("systemEnumId", system).disableAuthz().one()
                    ?.set("keepLinesJson", "[]")?.update()
        }
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    private Map create(Map overrides) {
        Map out = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Side options ${UUID.randomUUID()}".toString(),
                file1SystemEnumId: "OMS_RETURNS_GQL", file1FileTypeEnumId: "DftCsv", file1PrimaryIdExpression: "returnId",
                file2SystemEnumId: "SHOPIFY", file2FileTypeEnumId: "DftCsv", file2PrimaryIdExpression: "returnId",
                rules: []] + overrides).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }

    private def source(Map created, String side) {
        String ruleSetId = created.savedRun.savedRunId as String
        def scope = ec.entity.find("darpan.rule.RuleSetCompareScope").condition("ruleSetId", ruleSetId).disableAuthz().useCache(false).list().find()
        return ec.entity.find("darpan.rule.RuleSetCompareSource").condition([compareScopeId: scope.compareScopeId, fileSide: side])
                .disableAuthz().useCache(false).one()
    }

    @Test
    void storesEachSidesChoices() {
        Map created = create([file1ExtractOptions: [onlyCancelledReturns: true, includeReturnsWithoutShopifyRef: false],
                              file2DuplicateKeyHandling: "finding"])
        assertFalse(created.hadError as boolean, created.errorText as String)
        def file1 = source(created, "FILE_1"), file2 = source(created, "FILE_2")
        assertEquals('{"onlyCancelledReturns":true}', file1.extractParametersJson, "only what is on is stored")
        assertNull(file1.duplicateKeyHandling)
        assertEquals("FINDING", file2.duplicateKeyHandling)
        assertNull(file2.extractParametersJson)

        // A run's settings read them back from list#SavedRuns.
        Map listed = ec.service.sync().name("facade.ReconciliationFacadeServices.list#SavedRuns").parameters([pageIndex: 0, pageSize: 200]).call()
        Map run = ((List<Map>) listed.savedRuns).find { it.savedRunId == created.savedRun.savedRunId }
        Map side1 = ((List<Map>) run.systemOptions).find { it.fileSide == "FILE_1" }, side2 = ((List<Map>) run.systemOptions).find { it.fileSide == "FILE_2" }
        assertEquals('{"onlyCancelledReturns":true}', side1.extractParametersJson)
        assertEquals("FINDING", side2.duplicateKeyHandling)
    }

    /**
     * DAR-UI-148: an existing run's options change through save#RuleSetRun. Omitted, the stored ones stay (every rules and
     * conclusions save sends none); sent, they replace them; an empty map clears them; a name the connector does not
     * declare is refused before anything is written.
     */
    @Test
    void saveKeepsTheOptionsWhenOmittedAndReplacesThemWhenSent() {
        Map created = create([file1ExtractOptions: [onlyCancelledReturns: true]])
        assertFalse(created.hadError as boolean, created.errorText as String)
        String runId = created.savedRun.savedRunId as String
        Closure<Map> save = { Map extra ->
            ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun").parameters([savedRunId: runId,
                    runName: "Side options saved", file1SystemEnumId: "OMS_RETURNS_GQL", file1FileTypeEnumId: "DftCsv",
                    file1PrimaryIdExpression: "returnId", file2SystemEnumId: "SHOPIFY", file2FileTypeEnumId: "DftCsv",
                    file2PrimaryIdExpression: "returnId"] + extra).call()
            Map out = [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
            ec.message.clearErrors()
            return out
        }

        assertFalse(save([:]).hadError as boolean)
        assertEquals('{"onlyCancelledReturns":true}', source(created, "FILE_1").extractParametersJson, "omitted: kept")

        assertFalse(save([file1ExtractOptions: [includeReturnsWithoutShopifyRef: true]]).hadError as boolean)
        assertEquals('{"includeReturnsWithoutShopifyRef":true}', source(created, "FILE_1").extractParametersJson, "sent: replaced")
        assertNull(source(created, "FILE_2").extractParametersJson, "the other side untouched")

        Map refused = save([file1ExtractOptions: [withLineItems: true]])
        assertTrue(refused.hadError as boolean, "an option the returns connector does not declare")
        assertEquals('{"includeReturnsWithoutShopifyRef":true}', source(created, "FILE_1").extractParametersJson, "nothing written")

        assertFalse(save([file1ExtractOptions: [:]]).hadError as boolean)
        assertNull(source(created, "FILE_1").extractParametersJson, "an empty map clears them")
    }

    @Test
    void refusesAnOptionTheSidesConnectorDoesNotTake() {
        Map wrongSide = create([file2ExtractOptions: [onlyCancelledReturns: true]])
        assertTrue(wrongSide.hadError as boolean)
        assertTrue((wrongSide.errorText as String).contains("File 2 has no option 'onlyCancelledReturns'"), wrongSide.errorText as String)
        Map wrongValue = create([file1DuplicateKeyHandling: "COLLAPSE"])
        assertTrue(wrongValue.hadError as boolean)
        assertTrue((wrongValue.errorText as String).contains("repeated-key handling"), wrongValue.errorText as String)
    }

    /** The run builder learns a side's options from list#AutomationSourceOptions, whose rows project the connector. */
    @Test
    void theSourceOptionRowsCarryWhatTheConnectorDeclares() {
        List<Map<String, Object>> connectors = AutomationSourceOptionsSupport.connectorRowsForConfigEntity(ec, "darpan.hotwax.HotWaxOmsRestSourceConfig")
        Map<String, Object> returns = connectors.find { it.systemEnumId == "OMS_RETURNS_GQL" }
        // DAR-BE-192: withReturnCredit, the credit HotWax gave each return.
        assertEquals(["includeReturnsWithoutShopifyRef", "onlyCancelledReturns", "withReturnCredit"],
                darpan.reconciliation.automation.SourceExtractOptionsSupport.declaredOptions(returns)*.name)
    }

    /** A sync re-derives an automation from its run; the run side's options are part of what it derives. */
    @Test
    void aSyncKeepsTheRunSidesOptions() {
        Map created = create([file1ExtractOptions: [onlyCancelledReturns: true]])
        assertFalse(created.hadError as boolean, created.errorText as String)
        Map derived = AutomationSyncSupport.deriveRunAuthoritativeConfig(ec, [savedRunId: created.savedRun.savedRunId, savedRunType: "ruleset"])
        Map file1 = (Map) ((Map) derived.sourcesByFileSide).FILE_1
        assertEquals([onlyCancelledReturns: true], new groovy.json.JsonSlurper().parseText(file1.safeMetadataJson as String).parameters)
        assertNull(((Map) ((Map) derived.sourcesByFileSide).FILE_2).safeMetadataJson, "a side with no options derives none")
        // DAR-BE-444 (g): the drift check compares these names, so an option-only run change is not "in sync".
        assertTrue((((Map) derived.extractOptionNamesByFileSide).FILE_1 as List).contains("onlyCancelledReturns"))
    }

    /**
     * A SuiteQL query and a database query of {@code tenant}, ids OC241_SUITEQL_&lt;tenant&gt; and OC241_DB_&lt;tenant&gt;: the
     * tenant-owned source configs an automation side can name. KREWE is the active tenant here.
     */
    private void seedTenantOwnedSourceConfigs(String tenant) {
        TestHelpers.asSystem(ec) {
            if (ec.entity.find("moqui.security.UserGroup").condition("userGroupId", tenant).useCache(false).one() == null) {
                TestHelpers.upsert(ec, "moqui.security.UserGroup", [userGroupId: tenant, description: tenant,
                        groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
            }
            TestHelpers.upsert(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "OC241_NS_${tenant}".toString(),
                    companyUserGroupId: tenant, authType: "NONE", isActive: "Y"])
            TestHelpers.upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: "OC241_SUITEQL_${tenant}".toString(),
                    nsAuthConfigId: "OC241_NS_${tenant}".toString(), recordType: "salesOrder", companyUserGroupId: tenant, isActive: "Y"])
            TestHelpers.upsert(ec, "darpan.database.DatabaseSourceConfig", [databaseSourceConfigId: "OC241_DBCFG_${tenant}".toString(),
                    companyUserGroupId: tenant, dialect: "MYSQL", host: "unresolvable-db.invalid", port: 3306,
                    databaseName: "ofbiz", username: "reader", isActive: "Y"])
            TestHelpers.upsert(ec, "darpan.database.DatabaseSourceQuery", [databaseSourceQueryId: "OC241_DB_${tenant}".toString(),
                    databaseSourceConfigId: "OC241_DBCFG_${tenant}".toString(), companyUserGroupId: tenant,
                    sqlSelect: "SELECT order_id FROM order_header", isActive: "Y"])
        }
    }

    /** validateApiSource's or validateSources' errors for one call, cleared after. */
    private List<String> errorsOf(Closure call) {
        call()
        List<String> errors = new ArrayList<>(ec.message.errors)
        ec.message.clearErrors()
        return errors
    }

    /**
     * OC241: an automation's API config id and database query id were only checked for presence, so the active tenant
     * could keep an automation reading another tenant's SuiteQL or database query (only the extractor refused, at run
     * time). Both pass the saved-run ownership gate at save now: the tenant's own row, anyone else's refused as missing.
     */
    @Test
    void anAutomationSourceOnAnotherTenantsConfigIsRefused() {
        seedTenantOwnedSourceConfigs("KREWE")
        seedTenantOwnedSourceConfigs("GORJANA")
        String suiteQl = "reconciliation.NetSuiteOrderExtractionServices.extract#NetSuiteOrders"
        Closure<List<String>> apiSide = { String queryId ->
            errorsOf { AutomationSaveSupport.validateApiSource(ec, [fileSide: "FILE_2", systemEnumId: "NETSUITE_SUITEQL",
                    sourceTypeEnumId: "AUT_SRC_API", safeMetadataJson: JsonOutput.toJson([extractServiceName: suiteQl,
                    parameters: [nsSuiteQlSourceQueryId: queryId]])]) }
        }
        assertEquals(["FILE_2 source config 'OC241_SUITEQL_GORJANA' was not found."], apiSide("OC241_SUITEQL_GORJANA"))
        assertEquals([], apiSide("OC241_SUITEQL_KREWE"), "the owner may")

        // A database side names a DatabaseSourceQuery whatever system it is labelled with.
        Closure<List<String>> dbSides = { String file1QueryId ->
            errorsOf { AutomationSaveSupport.validateSources(ec, "AUT_IN_API_RANGE", [
                    [fileSide: "FILE_1", sourceTypeEnumId: "AUT_SRC_DB", systemEnumId: "OMS", databaseSourceQueryId: file1QueryId],
                    [fileSide: "FILE_2", sourceTypeEnumId: "AUT_SRC_DB", systemEnumId: "DATABASE", databaseSourceQueryId: "OC241_DB_KREWE"],
            ], null) }
        }
        assertEquals(["FILE_1 source config 'OC241_DB_GORJANA' was not found."], dbSides("OC241_DB_GORJANA"))
        assertEquals([], dbSides("OC241_DB_KREWE"), "the owner's queries, on both sides of an API-range automation")
    }

    /** A registry-driven API side (SuiteQL, OMS GraphQL) has no remote and no RESTlet; its config id identifies it. */
    @Test
    void aRegistryDrivenSideSavesOnItsConfigIdAlone() {
        seedTenantOwnedSourceConfigs("KREWE")
        String suiteQl = "reconciliation.NetSuiteOrderExtractionServices.extract#NetSuiteOrders"
        AutomationSaveSupport.validateApiSource(ec, [fileSide: "FILE_2", systemEnumId: "NETSUITE_SUITEQL", sourceTypeEnumId: "AUT_SRC_API",
                safeMetadataJson: groovy.json.JsonOutput.toJson([extractServiceName: suiteQl, parameters: [nsSuiteQlSourceQueryId: "OC241_SUITEQL_KREWE"]])])
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        AutomationSaveSupport.validateApiSource(ec, [fileSide: "FILE_2", systemEnumId: "NETSUITE_SUITEQL", sourceTypeEnumId: "AUT_SRC_API",
                safeMetadataJson: groovy.json.JsonOutput.toJson([extractServiceName: suiteQl, parameters: [:]])])
        assertTrue(ec.message.errorsString.contains("requires its nsSuiteQlSourceQueryId"), ec.message.errorsString)
        ec.message.clearErrors()
        AutomationSaveSupport.validateApiSource(ec, [fileSide: "FILE_1", systemEnumId: "NO_SUCH_SYSTEM", sourceTypeEnumId: "AUT_SRC_API"])
        assertTrue(ec.message.errorsString.contains("requires systemMessageRemoteId"), "an unknown system keeps the old rule")
        ec.message.clearErrors()
    }

    /** An automation over a one-system run has one source; Sync (save#Automation) must accept it. */
    @Test
    void aOneSystemAutomationSyncs() {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "TSIDE_AUTH1", authType: "NONE", isActive: "Y"])
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: "TSIDE_EVAL_Q",
                    nsAuthConfigId: "TSIDE_AUTH1", recordType: "CustCred", companyUserGroupId: "KREWE", isActive: "Y", description: "eval query"])
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField",
                    [nsSuiteQlSourceQueryId: "TSIDE_EVAL_Q", recordFieldName: "tranId", sourceColumn: "tranid", sequenceNum: 1L])
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "One system ${UUID.randomUUID()}".toString(), scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TSIDE_EVAL_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        String runId = run.savedRun.savedRunId
        def scope = ec.entity.find("darpan.rule.RuleSetCompareScope").condition("ruleSetId", runId).disableAuthz().useCache(false).list().find()
        was = ec.artifactExecution.disableAuthz()
        try {
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: "TSIDE_AUTO",
                    automationName: "one system", companyUserGroupId: "KREWE", inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: runId,
                    savedRunType: "ruleset", ruleSetId: runId, compareScopeId: scope.compareScopeId, isActive: "N",
                    relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY", windowTimeZone: "UTC", scheduleExpr: "0 0 6 * * ?"])
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: "TSIDE_AUTO",
                    fileSide: "FILE_1", companyUserGroupId: "KREWE", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                    safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"TSIDE_EVAL_Q"}}'])
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        // Its rules board saves through save#RuleSetRun with no second side (Aditi: "if the invoice does not have HC Order
        // ID ... it is not ours" -> an only-HotWax filter on a one-system run).
        ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun").parameters([savedRunId: runId,
                runName: "One system", file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API",
                file1SourceConfigId: "TSIDE_EVAL_Q", file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId',
                file1ExcludeFilters: [[fieldExpression: '$.records[*].memoOrigin', operator: "INCLUDE_IN", values: ["HOTWAX"]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(["INCLUDE_IN"], ec.entity.find("darpan.rule.RuleSetCompareSourceFilter").condition("compareScopeId", scope.compareScopeId)
                .disableAuthz().useCache(false).list()*.operator)
        ec.service.sync().name("facade.ReconciliationFacadeServices.sync#Automation").parameters([automationId: "TSIDE_AUTO"]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        List sources = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource").condition("automationId", "TSIDE_AUTO")
                .disableAuthz().useCache(false).list()
        assertEquals(["FILE_1"], sources*.fileSide)
        assertTrue((sources[0].safeMetadataJson as String).contains("TSIDE_EVAL_Q"))
    }

    /** A SuiteQL query's own projection is its field list: the key card and the rules board read it. */
    @Test
    void aSuiteQlQueryOffersItsProjectionAsFields() {
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "TSIDE_AUTH", authType: "NONE", isActive: "Y"])
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: "TSIDE_Q",
                    nsAuthConfigId: "TSIDE_AUTH", recordType: "CustCred", companyUserGroupId: "KREWE", isActive: "Y", description: "side query",
                    originFieldName: "memoOrigin"])
            [["tranId", "tranid"], ["status", "BUILTIN.DF(status) AS status_words"]].eachWithIndex { List f, int i ->
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField",
                        [nsSuiteQlSourceQueryId: "TSIDE_Q", recordFieldName: f[0], sourceColumn: f[1], sequenceNum: (i + 1) as Long])
            }
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        Map option = AutomationSourceOptionsSupport.listNsSuiteQlQueryOptions(ec).find { it.sourceConfigId == "TSIDE_Q" }
        assertEquals(['$.records[*].tranId', '$.records[*].status', '$.records[*].memoOrigin'], option.fieldOptions*.fieldPath,
                "the origin field is filterable: an only-HotWax filter reads it")
        assertEquals(['$.records[*].tranId', '$.records[*].status'], option.primaryIdOptions*.fieldPath, "but it is no key")
        assertEquals(true, option.supportsExcludeFilters, "the SuiteQL connector takes source filters")
    }

    /**
     * DAR-BE-239: the fields a side's rules read reach the OMS order read on both run paths. The scheduled path sent none,
     * so HotWax was never asked for paymentRefNums and the transaction rule passed every order (DOLLS_KILL 2026-11-10:
     * 1,608 of 1,608). An extract that does not declare readFields is never sent it.
     */
    @Test
    void theRulesFieldsReachTheOmsOrderReadOnBothRunPaths() {
        Map created = create([file1SystemEnumId: "SHOPIFY", file1PrimaryIdExpression: '$.records[*].id',
                              file2SystemEnumId: "OMS_GQL", file2PrimaryIdExpression: '$.records[*].externalId',
                              // The rule as the run editor saves it (buildRuleSetRulePayloads); the server writes its DRL.
                              rules: [[sequenceNum: 1, ruleType: "FIELD_COMPARISON", enabled: "Y", severity: "WARN",
                                       ruleText: "paymentTransactionIds all in paymentRefNums", ruleLogic: "",
                                       expression: '{"type":"FIELD_COMPARISON","file1FieldPath":"$.records[*].paymentTransactionIds",' +
                                               '"file2FieldPath":"$.records[*].paymentRefNums","operator":"all in"}']]])
        assertFalse(created.hadError as boolean, created.errorText as String)
        Map row = source(created, "FILE_2").getMap()

        // The scheduled path's call (AutomationExtractStep.callConfiguredSourceExtractor).
        String gqlOrders = "reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders"
        assertEquals(["paymentRefNums"], ReconciliationSavedRunSupport.extractReadFields(ec, gqlOrders, row.compareScopeId, "FILE_2"),
                "params=${ec.service.getServiceDefinition(gqlOrders)?.inParameterNameList} rules=${ReconciliationSavedRunSupport.collectRuleRows(ec, created.savedRun.savedRunId)}")
        assertNull(ReconciliationSavedRunSupport.extractReadFields(ec,
                "reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlProducts", row.compareScopeId, "FILE_2"))

        Map api = new LinkedHashMap(row + [sourceConfigId: "gorjana_prod", sourceConfigType: "HOTWAX_OMS_GQL"])
        Map captured = null
        RunExtractSupport.extractApiSource(ec, api, "FILE_2", "File 2", [location: "dbresource://tmp/run-side-options", runToken: "t"],
                [windowStartDate: Timestamp.valueOf("2026-11-10 08:00:00"), windowEndDate: Timestamp.valueOf("2026-11-11 08:00:00")],
                null, { String service, Map params -> captured = params; [:] }, null,
                RunExtractSupport.sideKeep(ec, api, "FILE_2", RunExtractSupport.resolveExtractConnector(ec, api)))
        ec.message.clearErrors()
        assertEquals(["paymentRefNums"], captured?.readFields, captured?.toString())
    }

    /**
     * DAR-CLIENT-006: a field only the conclusion tree reads reaches the read too. Steve Madden's 1.5-hour sync grace reads
     * when HotWax last changed the order; its run excludes stores and channels, so its read selects only the key, the
     * filter fields and what the run reads, and before this the tree's field was never asked for (a blank, never within).
     * A condition on the other side, or naming no field, adds nothing.
     */
    @Test
    void theConclusionTreesFieldsReachTheOmsOrderReadToo() {
        Map created = create([file1SystemEnumId: "SHOPIFY", file1PrimaryIdExpression: '$.records[*].id',
                              file2SystemEnumId: "OMS_GQL", file2PrimaryIdExpression: '$.records[*].externalId',
                              rules: [[sequenceNum: 1, ruleType: "FIELD_COMPARISON", enabled: "Y", severity: "WARN",
                                       ruleText: "isFulfilled = isCompleted", ruleLogic: "",
                                       expression: '{"type":"FIELD_COMPARISON","file1FieldPath":"$.records[*].isFulfilled",' +
                                               '"file2FieldPath":"$.records[*].isCompleted","operator":"="}']]])
        assertFalse(created.hadError as boolean, created.errorText as String)
        Map row = source(created, "FILE_2").getMap()
        String code = "CONC_TSIDE_GRACE"
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            if (!ec.entity.find("moqui.basic.EnumerationType").condition("enumTypeId", "DarpanConclusion").useCache(false).one()) {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Conclusion"])
            }
            if (!ec.entity.find("moqui.basic.Enumeration").condition("enumId", code).useCache(false).one()) {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "moqui.basic.Enumeration",
                        [enumId: code, enumTypeId: "DarpanConclusion", enumCode: code, description: "HotWax completed under 1.5 h ago"])
            }
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        Map saved = darpan.reconciliation.conclusion.RunConclusionAuthoringSupport.save(ec, created.savedRun.savedRunId as String, [
                [key: "10", conclusion: code, bucket: "RULE", conditions: [
                        [subject: "FILE_2", field: "isCompleted", operator: "IN", values: ["Y"], checkLabel: "HotWax completed it"],
                        [subject: "FILE_2", field: "lastUpdatedTxStamp", operator: "WITHIN_HOURS", values: ["1.5"], checkLabel: "HotWax changed it in 1.5 hours"],
                        [subject: "FILE_1", field: "updatedAt", operator: "WITHIN_HOURS", values: ["1.5"], checkLabel: "Shopify changed it in 1.5 hours"]]]])
        assertFalse(ec.message.hasError(), "${ec.message.errorsString} ${saved}")

        String gqlOrders = "reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders"
        assertEquals(["isCompleted", "lastUpdatedTxStamp"], ReconciliationSavedRunSupport.extractReadFields(ec, gqlOrders, row.compareScopeId, "FILE_2"))
    }

    @Test
    void theManualRunHandsTheOptionsToTheExtractUnderItsOwnParams() {
        Map created = create([file1ExtractOptions: [onlyCancelledReturns: true]])
        assertFalse(created.hadError as boolean, created.errorText as String)
        Map row = source(created, "FILE_1").getMap()
        Map api = new LinkedHashMap(row + [sourceConfigId: "gorjana_prod", sourceConfigType: "HOTWAX_OMS_GQL_RETURNS",
                                            extractParametersJson: '{"onlyCancelledReturns":true,"omsRestSourceConfigId":"other"}'])
        Map captured = null
        RunExtractSupport.extractApiSource(ec, api, "FILE_1", "File 1", [location: "dbresource://tmp/run-side-options", runToken: "t"],
                [windowStartDate: Timestamp.valueOf("2026-10-21 07:00:00"), windowEndDate: Timestamp.valueOf("2026-10-22 07:00:00")],
                null, { String service, Map params -> captured = params; [:] }, null,
                RunExtractSupport.sideKeep(ec, api, "FILE_1", RunExtractSupport.resolveExtractConnector(ec, api)))
        ec.message.clearErrors()
        assertEquals(true, captured.onlyCancelledReturns)
        assertEquals("gorjana_prod", captured.omsRestSourceConfigId, "an option never displaces the config id")
    }
    /**
     * OC158 (S14, security): the manual run tells the ID index when its read BEGAN. Without it the index fell back to the
     * extract file's modified time, when the write ended, so a fetch straddling a connection drop could re-index erased data.
     */
    @Test
    void theManualRunTellsTheIdIndexWhenItsReadBegan() {
        Map created = create([file2SystemEnumId: "OMS_GQL", file2PrimaryIdExpression: '$.records[*].externalId'])
        assertFalse(created.hadError as boolean, created.errorText as String)
        Map api = new LinkedHashMap(source(created, "FILE_2").getMap() + [sourceConfigId: "gorjana_prod", sourceConfigType: "HOTWAX_OMS_GQL"])
        File extract = File.createTempFile("run-side-options-oc158", ".json")
        extract.text = '{"records":[]}'
        List handed = []
        Timestamp fetchBegan = null
        darpan.idindex.IdIndexRunHook.metaClass.static.afterLiveRead = { def hookEc, String tenantId, String systemEnumId,
                                                                        String connectionId, String fileLocation,
                                                                        Timestamp readStartedAt = null ->
            handed << [fileLocation, readStartedAt]
        }
        try {
            RunExtractSupport.extractApiSource(ec, api, "FILE_2", "File 2", [location: "dbresource://tmp/run-side-options", runToken: "t"],
                    [windowStartDate: Timestamp.valueOf("2026-11-10 08:00:00"), windowEndDate: Timestamp.valueOf("2026-11-11 08:00:00")],
                    null, { String service, Map params ->
                        fetchBegan = new Timestamp(System.currentTimeMillis())
                        Thread.sleep(5)
                        [fileLocation: extract.absolutePath, fileName: extract.name, recordCount: 0]
                    }, null,
                    RunExtractSupport.sideKeep(ec, api, "FILE_2", RunExtractSupport.resolveExtractConnector(ec, api)))
            ec.message.clearErrors()
            assertEquals(1, handed.size(), "the live read is handed to the ID index once: ${handed}")
            Timestamp readStartedAt = (Timestamp) handed[0][1]
            assertNotNull(readStartedAt, "the hook must be told when the read began")
            assertTrue(!readStartedAt.after(fetchBegan), "readStartedAt (${readStartedAt}) is before the fetch began (${fetchBegan})")
        } finally {
            GroovySystem.metaClassRegistry.removeMetaClass(darpan.idindex.IdIndexRunHook)
            extract.delete()
        }
    }
}
