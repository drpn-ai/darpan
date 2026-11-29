package darpan.reconciliation.automation

import darpan.facade.reconciliation.ReconciliationSavedRunSupport
import groovy.xml.XmlParser
import reconciliation.rule.FieldComparisonRuleLogicGenerator
import org.junit.jupiter.api.Test

import java.nio.file.Files
import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue
import static darpan.reconciliation.support.TestHelpers.componentRoot

class AutomationEntityContractTests {
    private static final int MAX_ENUM_ID_LENGTH = 20
    // Archived pre-reset pack that introduced the automation contract (packs moved under
    // pre-reset/ at the v1.0.0 cut; retired numbering, see data/releases/pre-reset/README.md).
    private static final String PREVIOUS_RELEASE_UPGRADE_DATA_PATH = "data/releases/pre-reset/2.0.3/upgrade-data.xml"

    private static final List<String> AUTOMATION_ENTITIES = [
            "darpan.reconciliation.ReconciliationAutomation",
            "darpan.reconciliation.ReconciliationAutomationSource",
            "darpan.reconciliation.ReconciliationAutomationExecution",
    ]

    private static final Map<String, List<String>> REQUIRED_ENUMS_BY_TYPE = [
            AutomationInputMode  : [
                    "AUT_IN_API_RANGE",
                    "AUT_IN_SFTP_FILES",
            ],
            AutomationSourceType : [
                    "AUT_SRC_API",
                    "AUT_SRC_SFTP",
            ],
            AutomationExecStatus : [
                    "AUT_STAT_PENDING",
                    "AUT_STAT_RUNNING",
                    "AUT_STAT_SUCCESS",
                    "AUT_STAT_FAILED",
                    "AUT_STAT_SKIP_DUP",
                    "AUT_STAT_NO_DATA",
            ],
            AutomationRelWindow  : [
                    "AUT_WIN_PREV_DAY",
                    "AUT_WIN_PREV_WEEK",
                    "AUT_WIN_PREV_MONTH",
                    "AUT_WIN_LAST_DAYS",
                    "AUT_WIN_LAST_WEEKS",
                    "AUT_WIN_LAST_MONTHS",
                    "AUT_WIN_CUSTOM",
            ],
    ]
    private static final Map<String, List<String>> RETIRED_ENUMS_BY_TYPE = [
            AutomationExecStatus: [
                    "AUT_STAT_SCHED",
                    "AUT_STAT_RUN",
                    "AUT_STAT_DONE",
                    "AUT_STAT_FAIL",
                    "AUT_STAT_CANCEL",
            ],
    ]

    @Test
    void automationEntitiesDefineTenantOwnedConfigurationSourcesAndExecutions() {
        def entities = parse("entity/ReconciliationEntities.xml").entity
        def runResult = entity(entities, "ReconciliationRunResult")
        def automation = entity(entities, "ReconciliationAutomation")
        def source = entity(entities, "ReconciliationAutomationSource")
        def execution = entity(entities, "ReconciliationAutomationExecution")

        assertFields(runResult, [
                "reconciliationRunResultId", "savedRunId", "savedRunType", "reconciliationRunId",
                "reconciliationMappingId", "ruleSetId", "compareScopeId", "companyUserGroupId",
                "createdByUserId", "file1Name", "file1DataManagerPath", "file2Name",
                "file2DataManagerPath", "resultDataManagerPath", "statusEnumId",
                "reconciliationType", "differenceCount", "onlyInFile1Count", "onlyInFile2Count",
                "createdDate", "startedDate", "completedDate", "lastUpdatedDate",
        ])
        assertEquals("true", attr(field(runResult, "reconciliationRunResultId"), "is-pk"))
        assertRelationship(runResult, "Status", "moqui.basic.Enumeration", "statusEnumId", "enumId")

        assertFields(automation, [
                "automationId", "automationName", "companyUserGroupId", "createdByUserId",
                "inputModeEnumId", "savedRunId", "savedRunType", "reconciliationRunId",
                "reconciliationMappingId", "ruleSetId", "compareScopeId", "scheduleExpr",
                "nextScheduledFireTime", "lastScheduledFireTime",
                "relativeWindowTypeEnumId", "relativeWindowCount",
                "customWindowStartDate", "customWindowEndDate", "maxWindowDays",
                "splitWindowDays", "windowTimeZone", "safeConfigJson", "isActive",
                "createdDate", "lastUpdatedDate",
        ])
        assertEquals("true", attr(field(automation, "automationId"), "is-pk"))
        assertEquals("true", attr(field(automation, "companyUserGroupId"), "not-null"))
        assertEquals("'ruleset'", attr(field(automation, "savedRunType"), "default"))
        assertEquals("28", attr(field(automation, "maxWindowDays"), "default"))
        assertEquals("28", attr(field(automation, "splitWindowDays"), "default"))
        // S99-020: no 'UTC' default; a blank zone reads as the tenant's (AutomationWindows.automationZone).
        assertNull(attr(field(automation, "windowTimeZone"), "default"))
        assertEquals("'Y'", attr(field(automation, "isActive"), "default"))
        assertRelationship(automation, "InputMode", "moqui.basic.Enumeration", "inputModeEnumId", "enumId")
        assertRelationship(automation, "RelativeWindow", "moqui.basic.Enumeration", "relativeWindowTypeEnumId", "enumId")
        assertRelationship(automation, null, "darpan.rule.RuleSet", "ruleSetId", null)
        assertRelationship(automation, null, "darpan.rule.RuleSetCompareScope", "compareScopeId", null)

        assertFields(source, [
                "automationId", "fileSide", "companyUserGroupId", "createdByUserId",
                "sourceTypeEnumId", "systemEnumId", "fileTypeEnumId", "schemaFileName",
                "recordRootExpression", "primaryIdExpression", "idValueNormalizer",
                "systemMessageRemoteId", "sftpServerId", "databaseSourceQueryId",
                "remotePathTemplate", "fileNamePattern", "apiRequestTemplateJson",
                "apiResponsePathExpression", "dateFromParameterName", "dateToParameterName",
                "safeMetadataJson", "createdDate", "lastUpdatedDate",
        ])
        assertEquals("true", attr(field(source, "automationId"), "is-pk"))
        assertEquals("true", attr(field(source, "fileSide"), "is-pk"))
        assertTrue(field(source, "fileSide").description.text().contains("FILE_1 or FILE_2"))
        assertRelationship(source, "SourceType", "moqui.basic.Enumeration", "sourceTypeEnumId", "enumId")
        assertRelationship(source, null, "darpan.reconciliation.SftpServer", "sftpServerId", null)

        assertFields(execution, [
                "automationExecutionId", "automationId", "companyUserGroupId", "createdByUserId",
                "statusEnumId", "scheduledDate", "startedDate", "completedDate",
                "parentAutomationExecutionId", "childWindowSequenceNum", "windowStartDate",
                "windowEndDate", "childWindowStartDate", "childWindowEndDate",
                "file1Name", "file1DataManagerPath", "file2Name", "file2DataManagerPath",
                "resultFileName", "resultDataManagerPath", "reconciliationRunResultId",
                "file1RecordCount", "file2RecordCount", "differenceCount",
                "onlyInFile1Count", "onlyInFile2Count", "safeMetadataJson",
                "errorMessage", "errorDetail", "createdDate", "lastUpdatedDate",
        ])
        assertEquals("true", attr(field(execution, "automationExecutionId"), "is-pk"))
        assertEquals("'AUT_STAT_PENDING'", attr(field(execution, "statusEnumId"), "default"))
        assertRelationship(execution, "Status", "moqui.basic.Enumeration", "statusEnumId", "enumId")
        assertRelationship(execution, null, "darpan.reconciliation.ReconciliationRunResult", "reconciliationRunResultId", null)
    }

    @Test
    void automationSeedAndUpgradeDataDefineRequiredEnums() {
        assertAutomationEnums(parse("data/AutomationSeedData.xml"))
        assertAutomationEnums(parse(PREVIOUS_RELEASE_UPGRADE_DATA_PATH))
    }

    @Test
    void automationEntitiesAreCoveredByTenantSecuritySeedAndUpgradeData() {
        assertSecurityCoverage(parse("data/SecuritySeedData.xml"))
        assertSecurityCoverage(parse(PREVIOUS_RELEASE_UPGRADE_DATA_PATH))
    }

    @Test
    void automationScannerJobIsSeeded() {
        assertScannerJob(parse("data/ReconciliationJobSeedData.xml"))
        assertScannerJob(parse(PREVIOUS_RELEASE_UPGRADE_DATA_PATH))
    }

    @Test
    void apiSourceEndpointsAreSeededForCreateRunSetup() {
        assertHotWaxOrdersRemote(parse("data/SystemMessageRemoteSeedData.xml"))
        // A shipped release's upgrade data is history: it still names the REST endpoint deleted by DAR-BE-052. It must
        // carry the row; the current seed above carries its GraphQL values.
        assertNotNull(nodes(parse(PREVIOUS_RELEASE_UPGRADE_DATA_PATH), "moqui.service.message.SystemMessageRemote")
                .find { attr(it, "systemMessageRemoteId") == "HOTWAX_ORDERS_API" }, "Missing HotWax orders SystemMessageRemote")
        assertShopifyGraphqlOrdersRemote(parse("data/SystemMessageRemoteSeedData.xml"), "Orders")
        // A released pack is history: it keeps the label it shipped (relabelled 2026-11-10, darpan-seed reloads it).
        assertShopifyGraphqlOrdersRemote(parse(PREVIOUS_RELEASE_UPGRADE_DATA_PATH), "Admin GraphQL Orders")
    }

    /**
     * DAR-OPS-029 S99-205b. The test/UAT fixture's rules are what a tenant can author: generated field comparisons, each
     * exactly FieldComparisonRuleLogicGenerator's output for its own expression, so a local stack that loads the fixture
     * runs them through OC6's compile gate without darpan.rules.allowRawDrl.
     */
    @Test
    void theFixtureRulesAreGeneratedFieldComparisons() {
        List rules = parse("data/ReconciliationCompareScopeFixtureData.xml").'darpan.rule.Rule' as List
        assertFalse(rules.isEmpty(), "the fixture carries rules")
        rules.each { def rule ->
            String id = rule.@ruleId as String
            String logic = (rule.@ruleLogic ?: rule.ruleLogic.text()) as String
            assertEquals(FieldComparisonRuleLogicGenerator.FIELD_COMPARISON_TYPE, rule.@ruleType as String, id)
            assertEquals(FieldComparisonRuleLogicGenerator.generate(rule.@expression as String, "", "", id, rule.@severity as String, 0),
                    logic, "${id} is the generator's output for its expression")
            assertTrue(FieldComparisonRuleLogicGenerator.isGeneratedRuleLogic(logic), id)
        }
    }

    @Test
    void omsSystemSourceIsLabeledHotWaxForSetupPickers() {
        assertOmsSystemSourceLabel(parse("data/DarpanSystemSourceSeedData.xml"))
        assertOmsSystemSourceLabel(parse("data/MappingSeedData.xml"))
        assertOmsSystemSourceLabel(parse("data/ReconciliationCompareScopeFixtureData.xml"))
        def upgradeData = parse(PREVIOUS_RELEASE_UPGRADE_DATA_PATH)
        assertCanonicalSystemSourceRows(upgradeData)
        assertOmsSystemSourceLabel(upgradeData)
    }

    @Test
    void automationSourceOptionHelpersBypassEntityAuthzForInternalMetadataReads() {
        // moqui.basic.Enumeration access was centralized in FacadeSupport.findEnum;
        // that helper is the canonical disableAuthz read for enumerations (test-stub guard kept bare).
        String facadeSource = readSource("src/main/groovy/darpan/facade/common/FacadeSupport.groovy")
        assertAllFindsDisableAuthz(facadeSource, "\"moqui.basic.Enumeration\"")

        // [P0#4 step 5] SystemMessageRemote and RECONCILIATION_MAPPING_MEMBER reads in
        // AutomationFacadeSupport and ReconciliationSavedRunSupport are now routed through
        // TenantScopedFinder.findGlobalUnscoped — there are no bare ec.entity.find(...)
        // calls for these entities any more. Verify findGlobalUnscoped is present for both.
        // DAR-OPS-029 S19 split AutomationFacadeSupport into Save/Sync/Row/SourceOptions; the read lives in
        // AutomationSaveSupport.validateApiSource now, so the check covers the whole family.
        String automationSource = ["AutomationFacadeSupport", "AutomationSaveSupport", "AutomationSyncSupport",
                                   "AutomationRowSupport", "AutomationSourceOptionsSupport"]
                .collect { readSource("src/main/groovy/darpan/facade/reconciliation/${it}.groovy".toString()) }.join("\n")
        assertTrue(automationSource.contains("findGlobalUnscoped") && automationSource.contains("\"moqui.service.message.SystemMessageRemote\""),
                "the automation facade should route SystemMessageRemote reads through TenantScopedFinder.findGlobalUnscoped")
        // Confirm no bare ec.entity.find("moqui.service.message.SystemMessageRemote") remains.
        assertFalse(automationSource.contains("ec.entity.find(\"moqui.service.message.SystemMessageRemote\")"),
                "the automation facade should not have bare ec.entity.find(SystemMessageRemote) after P0#4 step 5 migration")

        String savedRunSource = readSource("src/main/groovy/darpan/facade/reconciliation/ReconciliationSavedRunSupport.groovy")
        // [P0#4 step 5] RECONCILIATION_MAPPING_MEMBER migrated to findGlobalUnscoped; no bare calls remain.
        assertTrue(savedRunSource.contains("findGlobalUnscoped") && savedRunSource.contains("DarpanEntityConstants.RECONCILIATION_MAPPING_MEMBER"),
                "ReconciliationSavedRunSupport should route RECONCILIATION_MAPPING_MEMBER reads through TenantScopedFinder.findGlobalUnscoped")
        assertFalse(savedRunSource.contains("ec.entity.find(DarpanEntityConstants.RECONCILIATION_MAPPING_MEMBER)"),
                "ReconciliationSavedRunSupport should not have bare ec.entity.find(RECONCILIATION_MAPPING_MEMBER) after P0#4 step 5 migration")
    }

    /**
     * DAR-OPS-029 S99-022 (S35 I3): a run result states its status when it is made. A default of AUT_STAT_SUCCESS meant any
     * creator that forgot the status wrote a green run (a latent hollow green); every creator sets it.
     */
    @Test
    void aRunResultHasNoDefaultStatus() {
        def runResult = entity(parse("entity/ReconciliationEntities.xml").entity, "ReconciliationRunResult")
        def status = runResult.field.find { attr(it, "name") == "statusEnumId" }
        assertNotNull(status)
        assertEquals(null, attr(status, "default"), "ReconciliationRunResult.statusEnumId must not default (it was 'AUT_STAT_SUCCESS')")
    }

    @Test
    void databaseSourceQueryIdIsTheOnlyConnectorConfigParamThatIsASourceRowColumn() {
        // Locks the isolation invariant that AutomationSourceConfig.readSourceRowConfigId relies on:
        // that helper reads a connector's configParameterName DIRECTLY off the automation source row when
        // (and only when) it names a real ReconciliationAutomationSource column. That is safe ONLY while
        // databaseSourceQueryId is the SOLE connector configParameterName that is a source-row column. If a
        // future connector row set configParameterName to an existing source column (sftpServerId,
        // systemMessageRemoteId, omsRestSourceConfigId, shopifyAuthConfigId, ...), the DB
        // guard would silently start rewriting that path's dispatch with no other test catching it. Fail
        // loudly here instead.
        def source = entity(parse("entity/ReconciliationEntities.xml").entity, "ReconciliationAutomationSource")
        Set<String> sourceFields = source.field.collect { attr(it, "name") } as Set<String>
        // Sanity: the column the guard reads for AUT_SRC_DB must exist on the source row.
        assertTrue(sourceFields.contains("databaseSourceQueryId"),
                "ReconciliationAutomationSource must define the databaseSourceQueryId column the DB guard reads")

        List connectorRows = collectSourceSystemConnectorRows().findAll { attr(it, "enabled") != "N" }
        assertFalse(connectorRows.isEmpty(), "Expected SourceSystemConnector seed rows to inspect")

        // The set of connector configParameterNames that ARE ReconciliationAutomationSource columns must be
        // a subset of {databaseSourceQueryId}. Fails loudly if any (future) connector's config param
        // collides with a real source column, regardless of which systemEnumId owns it or whether the
        // database-darpan component is checked out.
        Set<String> allowed = ["databaseSourceQueryId"] as Set<String>
        Set<String> configParamsThatAreSourceColumns = connectorRows
                .collect { attr(it, "configParameterName") }
                .findAll { it && sourceFields.contains(it) }
                .toSet()
        assertTrue(allowed.containsAll(configParamsThatAreSourceColumns),
                "Only databaseSourceQueryId may be a connector configParameterName that is also a " +
                        "ReconciliationAutomationSource column; found: ${configParamsThatAreSourceColumns}")

        // Any connector that DOES name a source-row column must be the DATABASE connector (the sanctioned
        // exception the guard is built for), naming exactly databaseSourceQueryId.
        connectorRows.each { row ->
            String param = attr(row, "configParameterName")
            if (param && sourceFields.contains(param)) {
                assertEquals("DATABASE", attr(row, "systemEnumId"),
                        "Connector ${attr(row, "systemEnumId")} uses source-row column ${param} as its config " +
                                "param; only the DATABASE connector may do so")
                assertEquals("databaseSourceQueryId", param,
                        "The DATABASE connector's source-row config column must be databaseSourceQueryId")
            }
        }

        // When the DATABASE connector is present (database-darpan checked out), the set is exactly
        // {databaseSourceQueryId} - a positive lock that the sanctioned exception is wired as expected.
        if (connectorRows.any { attr(it, "systemEnumId") == "DATABASE" }) {
            assertEquals(allowed, configParamsThatAreSourceColumns,
                    "With the DATABASE connector present, databaseSourceQueryId must be exactly the set of " +
                            "connector config params that are ReconciliationAutomationSource columns")
        }

        // Teeth: the API connectors' config params are NOT source-row columns, so the guard leaves their
        // dispatch byte-identical (present in the core seed regardless of database-darpan).
        assertFalse(sourceFields.contains("omsRestSourceConfigId"),
                "omsRestSourceConfigId must not be a ReconciliationAutomationSource column")
        assertFalse(sourceFields.contains("shopifyAuthConfigId"),
                "shopifyAuthConfigId must not be a ReconciliationAutomationSource column")
    }

    private static List collectSourceSystemConnectorRows() {
        List rows = []
        // Core registry seed (OMS / SHOPIFY / NETSUITE).
        rows.addAll(nodes(parse("data/SourceSystemConnectorSeedData.xml"),
                "darpan.reconciliation.SourceSystemConnector"))
        // The DATABASE connector ships in the sibling database-darpan component; fold it in when that
        // component is checked out so the invariant covers the row that legitimately uses a source-row
        // column. Best-effort: the subset assertion still holds (and fails loudly) when it is absent.
        Path dbSeed = componentRoot().getParent().resolve("database-darpan/data/DatabaseConnectorSeedData.xml")
        if (Files.exists(dbSeed)) {
            def root = new XmlParser(false, false).parse(dbSeed.toFile())
            rows.addAll(nodes(root, "darpan.reconciliation.SourceSystemConnector"))
        }
        return rows
    }

    private static void assertAutomationEnums(def root) {
        List<String> typeIds = nodes(root, "moqui.basic.EnumerationType").collect { attr(it, "enumTypeId") }
        REQUIRED_ENUMS_BY_TYPE.keySet().each { String enumTypeId ->
            assertTrue(typeIds.contains(enumTypeId), "Missing enum type ${enumTypeId}")
            assertTrue(enumTypeId.size() <= MAX_ENUM_ID_LENGTH, "${enumTypeId} should stay at or below ${MAX_ENUM_ID_LENGTH} characters")
        }

        List enumNodes = nodes(root, "moqui.basic.Enumeration")
        REQUIRED_ENUMS_BY_TYPE.each { String enumTypeId, List<String> enumIds ->
            enumIds.each { String enumId ->
                def enumNode = enumNodes.find {
                    attr(it, "enumTypeId") == enumTypeId && attr(it, "enumId") == enumId
                }
                assertNotNull(enumNode, "Missing enum ${enumId} for ${enumTypeId}")
                assertFalse((attr(enumNode, "description") ?: "").trim().isEmpty(), "Missing description for ${enumId}")
                assertTrue(enumId.size() <= MAX_ENUM_ID_LENGTH, "${enumId} should stay at or below ${MAX_ENUM_ID_LENGTH} characters")
            }
        }

        RETIRED_ENUMS_BY_TYPE.each { String enumTypeId, List<String> enumIds ->
            enumIds.each { String enumId ->
                def enumNode = enumNodes.find {
                    attr(it, "enumTypeId") == enumTypeId && attr(it, "enumId") == enumId
                }
                assertNull(enumNode, "Retired enum ${enumId} should not be seeded for ${enumTypeId}")
            }
        }
    }

    private static void assertSecurityCoverage(def root) {
        List<String> artifactEntityNames = nodes(root, "moqui.security.ArtifactGroupMember")
                .findAll { attr(it, "artifactGroupId") == "DARPAN_APP" && attr(it, "artifactTypeEnumId") == "AT_ENTITY" }
                .collect { attr(it, "artifactName") }
        List filterEntityNames = nodes(root, "moqui.security.EntityFilter")
                .findAll { attr(it, "entityFilterSetId") == "DARPAN_ACTIVE_COMPANY_SCOPE" }
                .collect { attr(it, "entityName") }

        AUTOMATION_ENTITIES.each { String entityName ->
            assertTrue(artifactEntityNames.contains(entityName), "Missing DARPAN_APP artifact member for ${entityName}")
            assertTrue(filterEntityNames.contains(entityName), "Missing active-tenant entity filter for ${entityName}")
        }
    }

    private static void assertScannerJob(def root) {
        def job = nodes(root, "moqui.service.job.ServiceJob").find {
            attr(it, "jobName") == "scan_ReconciliationAutomations_5m"
        }
        assertNotNull(job, "Missing reconciliation automation scanner job")
        assertEquals("reconciliation.ReconciliationAutomationServices.scan#DueAutomations", attr(job, "serviceName"))
        // DAR-BE-305: the current seed states the default; the released 2.0.3 payload still states the live column
        assertEquals("0 0/5 * * * ?", attr(job, "defaultCronExpression") ?: attr(job, "cronExpression"))
    }

    private static void assertShopifyGraphqlOrdersRemote(def root, String label) {
        def remote = nodes(root, "moqui.service.message.SystemMessageRemote").find {
            attr(it, "systemMessageRemoteId") == "SHOPIFY_REMOTE"
        }
        assertNotNull(remote, "Missing Shopify GraphQL orders SystemMessageRemote")
        assertEquals(label, attr(remote, "description"))
        assertEquals("https://{shop}.myshopify.com/admin/api/{apiVersion}/graphql.json", attr(remote, "sendUrl"))
        assertEquals("facade.ShopifyFacadeServices.execute#ShopifyGraphql", attr(remote, "sendServiceName"))
    }

    private static void assertHotWaxOrdersRemote(def root) {
        def remote = nodes(root, "moqui.service.message.SystemMessageRemote").find {
            attr(it, "systemMessageRemoteId") == "HOTWAX_ORDERS_API"
        }
        assertNotNull(remote, "Missing HotWax orders SystemMessageRemote")
        assertEquals("Orders", attr(remote, "description"))
        assertEquals("{baseUrl}/rest/s1/graphql", attr(remote, "sendUrl"))
        assertEquals("reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders", attr(remote, "sendServiceName"))
    }

    private static void assertOmsSystemSourceLabel(def root) {
        def oms = nodes(root, "moqui.basic.Enumeration").find {
            attr(it, "enumTypeId") == "DarpanSystemSource" && attr(it, "enumId") == "OMS"
        }
        assertNotNull(oms, "Missing OMS DarpanSystemSource enum")
        assertEquals("HOTWAX", attr(oms, "enumCode"))
        assertEquals("HotWax", attr(oms, "description"))
    }

    private static void assertCanonicalSystemSourceRows(def root) {
        Map<String, String> expectedDescriptions = [
                OMS     : "HotWax",
                SHOPIFY : "Shopify",
                NETSUITE: "NetSuite",
                SAPI    : "SAPI",
        ]
        expectedDescriptions.each { String enumId, String description ->
            def row = nodes(root, "moqui.basic.Enumeration").find {
                attr(it, "enumTypeId") == "DarpanSystemSource" && attr(it, "enumId") == enumId
            }
            assertNotNull(row, "Missing ${enumId} DarpanSystemSource enum")
            assertEquals(description, attr(row, "description"))
        }
    }

    private static void assertFields(def entityNode, Collection<String> expectedFields) {
        List<String> actualFields = entityNode.field.collect { attr(it, "name") }
        expectedFields.each { String fieldName ->
            assertTrue(actualFields.contains(fieldName), "Missing ${attr(entityNode, "entity-name")}.${fieldName}")
        }
    }

    private static void assertRelationship(def entityNode, String title, String related, String fieldName, String relatedFieldName) {
        def relationship = entityNode.relationship.find {
            (title == null || attr(it, "title") == title) && attr(it, "related") == related &&
                    it."key-map".find { keyMap ->
                        attr(keyMap, "field-name") == fieldName &&
                                (relatedFieldName == null || attr(keyMap, "related-field-name") == relatedFieldName)
                    }
        }
        assertNotNull(relationship, "Missing relationship for ${attr(entityNode, "entity-name")}.${fieldName} -> ${related}")
    }

    private static def entity(def entities, String entityName) {
        def entityNode = entities.find { attr(it, "entity-name") == entityName }
        assertNotNull(entityNode, "Missing entity ${entityName}")
        return entityNode
    }

    private static def field(def entityNode, String fieldName) {
        def fieldNode = entityNode.field.find { attr(it, "name") == fieldName }
        assertNotNull(fieldNode, "Missing field ${attr(entityNode, "entity-name")}.${fieldName}")
        return fieldNode
    }

    private static List nodes(def root, String nodeName) {
        return root.children().findAll { it.name() == nodeName }
    }

    private static String attr(def node, String name) {
        return node.attributes().get(name) as String
    }

    private static def parse(String relativePath) {
        new XmlParser(false, false).parse(componentRoot().resolve(relativePath).toFile())
    }

    private static String readSource(String relativePath) {
        return Files.readString(componentRoot().resolve(relativePath))
    }

    private static void assertAllFindsDisableAuthz(String source, String findArgExpression) {
        String needle = "ec.entity.find(${findArgExpression})"
        int index = source.indexOf(needle)
        assertTrue(index >= 0, "Expected ${needle} in source")

        while (index >= 0) {
            int oneIndex = source.indexOf(".one()", index)
            int listIndex = source.indexOf(".list()", index)
            List<Integer> terminals = [oneIndex, listIndex].findAll { it >= 0 }
            assertFalse(terminals.isEmpty(), "Expected ${needle} to terminate with one() or list()")
            int terminal = terminals.min()
            String chain = source.substring(index, terminal)
            assertTrue(chain.contains(".disableAuthz()"), "Expected ${needle} read chain to call disableAuthz()")
            index = source.indexOf(needle, index + needle.length())
        }
    }
}
