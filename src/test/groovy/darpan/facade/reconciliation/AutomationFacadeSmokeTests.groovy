package darpan.facade.reconciliation

import darpan.reconciliation.automation.AutomationScheduler
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.automation.AutomationWindows
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AutomationFacadeSmokeTests {
    private static final String TEST_USER_ID = "TEST_CUSTOMER_USER"
    private static final String KREWE = "KREWE"
    private static final String GORJANA = "GORJANA"
    private static final Timestamp TEST_FROM_DATE = Timestamp.valueOf("2026-04-23 00:00:00")
    private static final Timestamp RUN_NOW_TIME = Timestamp.valueOf("2026-05-01 10:00:00")
    private static final String CHAT_SPACE_WEBHOOK = "https://chat.googleapis.com/v1/spaces/AAAA1234ZZZZ/messages?key=k&token=t"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "automation-facade-smoke")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        // DarpanSystemSource is the authoritative source of the system/endpoint rows that
        // list#AutomationSourceOptions returns as `systems` (it reads the Enumeration table
        // directly). Without this, only the rows other components happen to seed show up — OMS and
        // SHOPIFY do, NETSUITE does not — and the parentEnumId endpoint grouping is absent entirely.
        // Loads BEFORE the connector file: SourceSystemConnector.systemEnumId references these rows.
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SourceSystemConnectorSeedData.xml")
        // Task 5 (Plan 2): primaryIdOptionsForSystem/fieldOptionsForSystem now read this table instead
        // of hand-written AutomationFacadeSupport constants — without it, every source option's
        // primaryIdOptions/fieldOptions comes back empty. Loads AFTER the connector file, per the
        // seed file's own load-order note (rows reference SourceSystemConnector by systemEnumId).
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/SourceSystemConnectorSeedDataFields.xml")
        seedLegacyPollInputMode()
        ReconciliationSmokeTestSupport.seedSchemaBackedCsvMappingFixtures(ec)
        ReconciliationSmokeTestSupport.seedSftpServerFixtures(ec)
        seedTenant(GORJANA, "Gorjana")
        seedSystemRemotes()
    }

    @AfterAll
    void cleanup() {
        AutomationExecutionSupport.resetExecutionHooks()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearErrors() {
        AutomationExecutionSupport.resetExecutionHooks()
        ec.message.clearErrors()
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        seedOmsRestSourceConfig(KREWE, "KREWE_OMS")
        seedShopifyAuthConfig(KREWE, "KREWE_SHOPIFY")
        replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
        ec.message.clearErrors()
    }

    @Test
    void automationFacadeSupportsDashboardWorkflowAndExecutionHistory() {
        configureApiExecutionHooks()

        Map<String, Object> saveResult = callFacade("facade.ReconciliationFacadeServices.save#Automation", [
                automationName          : "Daily API Orders",
                description             : "Pull OMS and Shopify order windows",
                inputModeEnumId         : "AUT_IN_API_RANGE",
                savedRun                : [
                        createMode        : "csv",
                        runName           : "Daily API Saved Run",
                        file1SystemEnumId : "OMS_GQL",
                        file2SystemEnumId : "SHOPIFY",
                        file1CompareColumn: "order_id",
                        file2CompareColumn: "order_id",
                ],
                scheduleExpr            : "PT1H",
                relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                relativeWindowCount     : 1,
                windowTimeZone          : "UTC",
                sources                 : [
                        [
                                fileSide             : "FILE_1",
                                sourceTypeEnumId     : "AUT_SRC_API",
                                systemEnumId         : "OMS_GQL",
                                fileTypeEnumId       : "DftCsv",
                                systemMessageRemoteId: "OMS_REMOTE",
                                dateFromParameterName: "fromDate",
                                dateToParameterName  : "toDate",
                        ],
                        [
                                fileSide             : "FILE_2",
                                sourceTypeEnumId     : "AUT_SRC_API",
                                systemEnumId         : "SHOPIFY",
                                fileTypeEnumId       : "DftCsv",
                                systemMessageRemoteId: "SHOPIFY_REMOTE",
                                dateFromParameterName: "fromDate",
                                dateToParameterName  : "toDate",
                        ],
                ],
        ])

        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        Map<String, Object> automation = (Map<String, Object>) saveResult.automation
        assertNotNull(automation.automationId)
        assertNotNull(automation.savedRunId)
        assertEquals("Daily API Saved Run", automation.savedRunName)
        // "Shopify", not "SHOPIFY": enumLabel used to return enumCode for every system except OMS,
        // which had a hard-coded special case. That made one system read as its proper name and every
        // other as its machine code — visible side by side in this very assertion. DarpanSystemSource
        // now prefers the description for all of them.
        assertEquals("API: HotWax orders via OMS_REMOTE -> Shopify via SHOPIFY_REMOTE", automation.sourceSummary)
        assertEquals("PT1H", automation.scheduleSummary)
        assertEquals(true, ((Map) automation.permissions).canRunNow)
        assertEquals(2, ((List) automation.sources).size())
        Map<String, Object> file1Source = ((List<Map<String, Object>>) automation.sources).find { it.fileSide == "FILE_1" }
        Map<String, Object> file1Metadata = (Map<String, Object>) new JsonSlurper().parseText(file1Source.safeMetadataJson as String)
        assertEquals("reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders", file1Metadata.extractServiceName)
        assertEquals("KREWE_OMS", ((Map) file1Metadata.parameters).omsRestSourceConfigId)
        assertEquals("windowStart", file1Source.dateFromParameterName)
        assertEquals("windowEnd", file1Source.dateToParameterName)
        Map<String, Object> file2Source = ((List<Map<String, Object>>) automation.sources).find { it.fileSide == "FILE_2" }
        Map<String, Object> file2Metadata = (Map<String, Object>) new JsonSlurper().parseText(file2Source.safeMetadataJson as String)
        assertEquals(AutomationFacadeSupport.SHOPIFY_ORDERS_EXTRACT_SERVICE, file2Metadata.extractServiceName)
        assertEquals("KREWE_SHOPIFY", ((Map) file2Metadata.parameters).shopifyAuthConfigId)
        assertEquals("windowStart", file2Source.dateFromParameterName)
        assertEquals("windowEnd", file2Source.dateToParameterName)

        String automationId = automation.automationId as String
        Map<String, Object> listResult = callFacade("facade.ReconciliationFacadeServices.list#Automations", [
                query    : "Daily API",
                pageIndex: 0,
                pageSize : 10,
        ])
        assertTrue((Boolean) listResult.ok, listResult.errors?.toString())
        Map<String, Object> listRow = ((List<Map<String, Object>>) listResult.automations).find {
            it.automationId == automationId
        }
        assertNotNull(listRow)
        assertEquals("Daily API Saved Run", listRow.savedRunName)
        assertEquals(null, listRow.lastExecution)

        Map<String, Object> pauseResult = callFacade("facade.ReconciliationFacadeServices.pause#Automation", [
                automationId: automationId,
        ])
        assertTrue((Boolean) pauseResult.ok, pauseResult.errors?.toString())
        assertEquals(false, ((Map) pauseResult.automation).active)
        assertEquals(true, ((Map) ((Map) pauseResult.automation).permissions).canResume)

        ec.message.clearErrors()
        Map<String, Object> resumeResult = callFacade("facade.ReconciliationFacadeServices.resume#Automation", [
                automationId: automationId,
        ])
        assertTrue((Boolean) resumeResult.ok, resumeResult.errors?.toString())
        assertEquals(true, ((Map) resumeResult.automation).active)

        ec.message.clearErrors()
        Map<String, Object> runResult = callFacade("facade.ReconciliationFacadeServices.run#AutomationNow", [
                automationId      : automationId,
                scheduledFireTime : RUN_NOW_TIME,
                sparkAppName      : "AutomationFacadeSmoke",
        ])
        assertTrue((Boolean) runResult.ok, runResult.errors?.toString())
        assertEquals(1, ((Map) runResult.runResult).executedCount)
        assertEquals(0, ((Map) runResult.runResult).failedCount)

        ec.message.clearErrors()
        Map<String, Object> historyResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationExecutions", [
                automationId: automationId,
                pageIndex   : 0,
                pageSize    : 10,
        ])
        assertTrue((Boolean) historyResult.ok, historyResult.errors?.toString())
        List<Map<String, Object>> executions = (List<Map<String, Object>>) historyResult.executions
        assertEquals(1, executions.size())
        assertEquals("AUT_STAT_SUCCESS", executions[0].statusEnumId)
        assertEquals(2, executions[0].differenceCount)
        assertEquals("result.json", executions[0].resultFileName)
        assertEquals("reconciliation-runs/${automationId}/result.json".toString(), executions[0].resultDataManagerPath)
        assertNotNull(executions[0].reconciliationRunResultId)

        Timestamp rerunTime = Timestamp.valueOf("2026-05-01 10:15:00")
        ec.message.clearErrors()
        Map<String, Object> rerunResult = callFacade("facade.ReconciliationFacadeServices.run#AutomationNow", [
                automationId      : automationId,
                scheduledFireTime : rerunTime,
                sparkAppName      : "AutomationFacadeSmoke",
        ])
        assertTrue((Boolean) rerunResult.ok, rerunResult.errors?.toString())
        assertEquals(1, ((Map) rerunResult.runResult).executedCount)

        ec.message.clearErrors()
        Map<String, Object> collapsedHistoryResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationExecutions", [
                automationId: automationId,
                pageIndex   : 0,
                pageSize    : 10,
        ])
        assertTrue((Boolean) collapsedHistoryResult.ok, collapsedHistoryResult.errors?.toString())
        executions = (List<Map<String, Object>>) collapsedHistoryResult.executions
        assertEquals(1, executions.size())
        assertEquals(rerunTime, executions[0].scheduledDate)

        def executionValue = findOne("darpan.reconciliation.ReconciliationAutomationExecution", [
                automationExecutionId: executions[0].automationExecutionId,
        ])
        executionValue.set("resultFileName", null)
        executionValue.set("resultDataManagerPath", null)
        executionValue.update()

        ec.message.clearErrors()
        Map<String, Object> fallbackHistoryResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationExecutions", [
                automationId: automationId,
                pageIndex   : 0,
                pageSize    : 10,
        ])
        assertTrue((Boolean) fallbackHistoryResult.ok, fallbackHistoryResult.errors?.toString())
        List<Map<String, Object>> fallbackExecutions = (List<Map<String, Object>>) fallbackHistoryResult.executions
        assertEquals("result.json", fallbackExecutions[0].resultFileName)
        assertEquals("reconciliation-runs/${automationId}/result.json".toString(), fallbackExecutions[0].resultDataManagerPath)

        ec.message.clearErrors()
        Map<String, Object> refreshedList = callFacade("facade.ReconciliationFacadeServices.list#Automations", [
                query    : "Daily API",
                pageIndex: 0,
                pageSize : 10,
        ])
        Map<String, Object> refreshedRow = ((List<Map<String, Object>>) refreshedList.automations).find {
            it.automationId == automationId
        }
        assertEquals("AUT_STAT_SUCCESS", ((Map) refreshedRow.lastExecution).statusEnumId)
        assertEquals(1, refreshedRow.executionCount)

        // DAR-BE-328: a peak period's run time names the automation (FK PEAKRT_AUTOMATION); deleting it still works.
        ec.message.clearErrors()
        Map<String, Object> periodSave = callFacade("facade.PeakPeriodFacadeServices.save#PeakPeriod", [
                periodName: "Delete-guard sale", fromDate: "2027-03-01", thruDate: "2027-03-02"])
        assertTrue((Boolean) periodSave.ok, periodSave.errors?.toString())
        String peakPeriodId = periodSave.peakPeriodId as String
        Map<String, Object> runTimeSave = callFacade("facade.PeakPeriodFacadeServices.save#PeakPeriodRunTime", [
                peakPeriodId: peakPeriodId, automationId: automationId, runTime: "06:00"])
        assertTrue((Boolean) runTimeSave.ok, runTimeSave.errors?.toString())
        String runTimeId = runTimeSave.runTimeId as String
        assertNotNull(findOne("darpan.peak.PeakPeriodRunTime", [runTimeId: runTimeId]))

        // DAR-BE-328: sync pairs (FK SYNCPAIR_AUTOMATION) and their children go too; another tenant's pair stays.
        String otherTenant = "SYNC_CASCADE_OTHER"
        seedTenant(otherTenant, "Sync cascade other")
        String otherAutomationId = "SYNC_CASCADE_AUT"
        Map<String, Object> otherAutomation = new LinkedHashMap<String, Object>(
                findOne("darpan.reconciliation.ReconciliationAutomation", [automationId: automationId]).getMap())
        otherAutomation.putAll([automationId: otherAutomationId, companyUserGroupId: otherTenant, automationName: "Cascade other"])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomation", otherAutomation)
        String ownTenant = findOne("darpan.reconciliation.ReconciliationAutomation", [automationId: automationId]).companyUserGroupId
        def pairFields = { String id, String tenant, String aut -> [syncPairId: id, companyUserGroupId: tenant, automationId: aut,
                upstreamSide: "FILE_1", allowanceMinutes: 30] }
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.pulse.SyncPair", pairFields("CASC_PAIR_OWN", ownTenant, automationId))
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.pulse.SyncPair", pairFields("CASC_PAIR_OTHER", otherTenant, otherAutomationId))
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.pulse.PeakPeriodSync", [peakPeriodId: peakPeriodId,
                syncPairId: "CASC_PAIR_OWN", companyUserGroupId: ownTenant, allowanceMinutes: 10])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.pulse.SyncPulseSample", [sampleId: "CASC_SAMPLE",
                syncPairId: "CASC_PAIR_OWN", companyUserGroupId: ownTenant, sampleStamp: new java.sql.Timestamp(System.currentTimeMillis())])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.pulse.SyncPulseOrder", [pulseOrderId: "CASC_ORDER",
                syncPairId: "CASC_PAIR_OWN", companyUserGroupId: ownTenant, recordKey: "K1"])

        ec.message.clearErrors()
        Map<String, Object> deleteResult = callFacade("facade.ReconciliationFacadeServices.delete#Automation", [
                automationId: automationId,
        ])
        assertTrue((Boolean) deleteResult.ok, deleteResult.errors?.toString())
        assertEquals(true, deleteResult.deleted)
        assertEquals(2, deleteResult.deletedSourceCount)
        assertEquals(2, deleteResult.deletedExecutionCount)
        assertNull(findOne("darpan.reconciliation.ReconciliationAutomation", [automationId: automationId]))
        assertNull(findOne("darpan.peak.PeakPeriodRunTime", [runTimeId: runTimeId]), "the run time went with its automation")
        assertNotNull(findOne("darpan.peak.PeakPeriod", [peakPeriodId: peakPeriodId]), "the period itself stays")
        assertNull(findOne("darpan.pulse.SyncPair", [syncPairId: "CASC_PAIR_OWN"]), "the sync pair went with its automation")
        assertNull(findOne("darpan.pulse.PeakPeriodSync", [peakPeriodId: peakPeriodId, syncPairId: "CASC_PAIR_OWN"]))
        assertNull(findOne("darpan.pulse.SyncPulseSample", [sampleId: "CASC_SAMPLE"]))
        assertNull(findOne("darpan.pulse.SyncPulseOrder", [pulseOrderId: "CASC_ORDER"]))
        assertNotNull(findOne("darpan.pulse.SyncPair", [syncPairId: "CASC_PAIR_OTHER"]), "another tenant's pair stays")
        ec.entity.find("darpan.pulse.SyncPair").condition("syncPairId", "CASC_PAIR_OTHER").disableAuthz().deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", otherAutomationId).disableAuthz().deleteAll()

        ec.message.clearErrors()
        assertTrue((Boolean) callFacade("facade.PeakPeriodFacadeServices.delete#PeakPeriod", [peakPeriodId: peakPeriodId]).ok)
    }

    @Test
    void saveAutomationPersistsChatSpace() {
        Map<String, Object> chatSpaceSave = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [
                spaceName           : "Automation Notify Space",
                webhookUrl: CHAT_SPACE_WEBHOOK,
                isActive            : true,
        ])
        assertTrue((Boolean) chatSpaceSave.ok, chatSpaceSave.errors?.toString())
        String chatSpaceId = ((Map) chatSpaceSave.chatSpace).chatSpaceId as String

        ec.message.clearErrors()
        Map<String, Object> saveResult = saveSftpAutomation("Chat Space Automation", [chatSpaceId: chatSpaceId])
        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        Map<String, Object> savedAutomation = (Map<String, Object>) saveResult.automation
        String automationId = savedAutomation.automationId as String
        assertEquals(chatSpaceId, savedAutomation.chatSpaceId)
        assertEquals("Automation Notify Space", savedAutomation.chatSpaceName)
        assertEquals(true, savedAutomation.chatSpaceActive)

        ec.message.clearErrors()
        Map<String, Object> getResult = callFacade("facade.ReconciliationFacadeServices.get#Automation", [
                automationId: automationId,
        ])
        assertTrue((Boolean) getResult.ok, getResult.errors?.toString())
        Map<String, Object> fetchedAutomation = (Map<String, Object>) getResult.automation
        assertEquals(chatSpaceId, fetchedAutomation.chatSpaceId)
        assertEquals("Automation Notify Space", fetchedAutomation.chatSpaceName)
        assertEquals(true, fetchedAutomation.chatSpaceActive)
    }

    @Test
    void saveAutomationRejectsForeignOrInactiveSpace() {
        Map<String, Object> fabricatedResult = saveSftpAutomation("Fabricated Chat Space Automation", [
                chatSpaceId: "NOT_A_REAL_CHAT_SPACE",
        ])
        assertFalse((Boolean) fabricatedResult.ok)
        assertTrue((fabricatedResult.errors ?: []).join(" ").contains("not found or is inactive"))

        ec.message.clearErrors()
        Map<String, Object> chatSpaceSave = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [
                spaceName           : "Soon Inactive Space",
                webhookUrl: CHAT_SPACE_WEBHOOK,
                isActive            : true,
        ])
        assertTrue((Boolean) chatSpaceSave.ok, chatSpaceSave.errors?.toString())
        String chatSpaceId = ((Map) chatSpaceSave.chatSpace).chatSpaceId as String

        ec.message.clearErrors()
        Map<String, Object> deactivateResult = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [
                chatSpaceId: chatSpaceId,
                spaceName  : "Soon Inactive Space",
                isActive   : false,
        ])
        assertTrue((Boolean) deactivateResult.ok, deactivateResult.errors?.toString())

        ec.message.clearErrors()
        Map<String, Object> inactiveResult = saveSftpAutomation("Inactive Chat Space Automation", [
                chatSpaceId: chatSpaceId,
        ])
        assertFalse((Boolean) inactiveResult.ok)
        assertTrue((inactiveResult.errors ?: []).join(" ").contains("not found or is inactive"))
        ec.message.clearErrors()
    }

    @Test
    void saveAutomationKeepsDatabaseSourceQueryId() {
        ec.entity.makeValue("darpan.database.DatabaseSourceConfig")
                .setAll([databaseSourceConfigId: "AUTO_DB_CFG", companyUserGroupId: KREWE, description: "Smoke config",
                         dialect: "MYSQL", host: "unresolvable-db.invalid", port: 3306, databaseName: "ofbiz",
                         username: "reader", isActive: "Y"])
                .createOrUpdate()
        ec.entity.makeValue("darpan.database.DatabaseSourceQuery")
                .setAll([databaseSourceQueryId: "AUTO_DB_QUERY", databaseSourceConfigId: "AUTO_DB_CFG",
                         companyUserGroupId: KREWE, description: "Smoke query",
                         sqlSelect: "SELECT order_id FROM order_header", isActive: "Y"])
                .createOrUpdate()

        Map<String, Object> saveResult = saveSftpAutomation("Database Source Automation", [
                inputModeEnumId: "AUT_IN_API_RANGE",
                sources        : [
                        [fileSide: "FILE_1", sourceTypeEnumId: "AUT_SRC_DB", systemEnumId: "OMS",
                         fileTypeEnumId: "DftCsv", databaseSourceQueryId: "AUTO_DB_QUERY"],
                        [fileSide: "FILE_2", sourceTypeEnumId: "AUT_SRC_DB", systemEnumId: "SHOPIFY",
                         fileTypeEnumId: "DftCsv", databaseSourceQueryId: "AUTO_DB_QUERY"],
                ],
        ])
        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        String automationId = ((Map) saveResult.automation).automationId as String
        def rows = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource")
                .condition("automationId", automationId).disableAuthz().useCache(false).list()
        assertEquals(2, rows.size())
        assertEquals(["AUTO_DB_QUERY", "AUTO_DB_QUERY"], rows*.databaseSourceQueryId)
    }

    @Test
    void saveAutomationWithoutChatSpaceClearsIt() {
        Map<String, Object> chatSpaceSave = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [
                spaceName           : "Clearable Space",
                webhookUrl: CHAT_SPACE_WEBHOOK,
                isActive            : true,
        ])
        assertTrue((Boolean) chatSpaceSave.ok, chatSpaceSave.errors?.toString())
        String chatSpaceId = ((Map) chatSpaceSave.chatSpace).chatSpaceId as String

        ec.message.clearErrors()
        Map<String, Object> saveResult = saveSftpAutomation("Clear Chat Space Automation", [chatSpaceId: chatSpaceId])
        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        String automationId = ((Map) saveResult.automation).automationId as String
        assertEquals(chatSpaceId, ((Map) saveResult.automation).chatSpaceId)

        ec.message.clearErrors()
        Map<String, Object> resaveResult = saveSftpAutomation("Clear Chat Space Automation", [
                automationId: automationId,
                chatSpaceId : "",
        ])
        assertTrue((Boolean) resaveResult.ok, resaveResult.errors?.toString())
        assertNull(((Map) resaveResult.automation).chatSpaceId)

        ec.message.clearErrors()
        Map<String, Object> getResult = callFacade("facade.ReconciliationFacadeServices.get#Automation", [
                automationId: automationId,
        ])
        assertTrue((Boolean) getResult.ok, getResult.errors?.toString())
        assertNull(((Map) getResult.automation).chatSpaceId)
    }

    @Test
    void hotWaxEndpointOptionsDoNotDependOnSystemRemoteSeed() {
        try {
            def remote = findOne("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "HOTWAX_ORDERS_API"])
            if (remote) remote.delete()

            Map<String, Object> optionsResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [:])
            assertTrue((Boolean) optionsResult.ok, optionsResult.errors?.toString())
            assertTrue(((List<Map<String, Object>>) optionsResult.sourceConfigs).any {
                it.sourceConfigId == "KREWE_OMS" && it.sourceConfigType == "HOTWAX_OMS_GQL" && it.systemEnumId == "OMS_GQL"
            })

            // Task 6 (Plan 2): one systemRemotes row per (config x enabled endpoint) now — KREWE_OMS
            // carries one row per enabled HotWax GraphQL endpoint, so optionKey
            // alone is no longer unique; systemEnumId picks the canonical orders row specifically.
            Map<String, Object> omsSourceOption = ((List<Map<String, Object>>) optionsResult.systemRemotes).find {
                it.optionKey == "KREWE_OMS" && it.systemEnumId == "OMS_GQL"
            }
            assertNotNull(omsSourceOption)
            assertEquals("HOTWAX_ORDERS_API", omsSourceOption.systemMessageRemoteId)
            assertEquals("Orders", omsSourceOption.label)
            assertEquals("KREWE_OMS", omsSourceOption.sourceConfigId)
            assertEquals("HOTWAX_OMS_GQL", omsSourceOption.sourceConfigType)
            assertEquals("reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders",
                    ((Map) new JsonSlurper().parseText(omsSourceOption.safeMetadataJson as String)).extractServiceName)
        } finally {
            seedSystemRemotes()
            ec.message.clearErrors()
        }
    }

    @Test
    void shopifyEndpointOptionsDoNotDependOnSystemRemoteSeed() {
        try {
            def remote = findOne("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "SHOPIFY_REMOTE"])
            if (remote) remote.delete()

            Map<String, Object> optionsResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [:])
            assertTrue((Boolean) optionsResult.ok, optionsResult.errors?.toString())
            assertTrue(((List<Map<String, Object>>) optionsResult.sourceConfigs).any {
                it.sourceConfigId == "KREWE_SHOPIFY" && it.sourceConfigType == "SHOPIFY_AUTH" && it.systemEnumId == "SHOPIFY"
            })

            // Task 6 (Plan 2): KREWE_SHOPIFY now also carries a SHOPIFY_RETURN_REFS row sharing the
            // same optionKey (and the same remoteId — SHOPIFY_RETURN_REFS shares SHOPIFY_REMOTE), so
            // systemEnumId disambiguates the canonical orders row.
            Map<String, Object> shopifySourceOption = ((List<Map<String, Object>>) optionsResult.systemRemotes).find {
                it.optionKey == "KREWE_SHOPIFY" && it.systemEnumId == "SHOPIFY"
            }
            assertNotNull(shopifySourceOption)
            assertEquals("SHOPIFY_REMOTE", shopifySourceOption.systemMessageRemoteId)
            assertEquals("Orders", shopifySourceOption.label)
            assertEquals("KREWE_SHOPIFY", shopifySourceOption.sourceConfigId)
            assertEquals("SHOPIFY_AUTH", shopifySourceOption.sourceConfigType)
            assertEquals(AutomationFacadeSupport.SHOPIFY_ORDERS_EXTRACT_SERVICE,
                    ((Map) new JsonSlurper().parseText(shopifySourceOption.safeMetadataJson as String)).extractServiceName)
        } finally {
            seedSystemRemotes()
            ec.message.clearErrors()
        }
    }

    /**
     * Product-model fix: the source picker must ask for the system (HotWax, Shopify, ...) before
     * the endpoint (Transfer Orders, Returns, ...), not present endpoints as top-level systems.
     * list#AutomationSourceOptions stays enum-driven (DarpanSystemSource), so the UI groups
     * endpoints under their system via moqui.basic.Enumeration.parentEnumId — this locks in that
     * every endpoint row carries its parent and every top-level system row carries none.
     */
    @Test
    void systemSourceOptionsExposeParentEnumIdForEndpointGrouping() {
        Map<String, Object> optionsResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [:])
        assertTrue((Boolean) optionsResult.ok, optionsResult.errors?.toString())
        List<Map<String, Object>> systems = (List<Map<String, Object>>) optionsResult.systems
        Map<String, Map<String, Object>> systemsById = systems.collectEntries { [(it.enumId as String): it] }

        // Top-level systems: no parentEnumId key at all (not even a null one) — the picker's
        // step 1 options and the pre-fix contract shape for these rows are unchanged.
        ["OMS", "SHOPIFY", "NETSUITE", "SAPI", "DATABASE"].each { String systemEnumId ->
            assertTrue(systemsById.containsKey(systemEnumId), "expected ${systemEnumId} in systems")
            assertFalse(systemsById[systemEnumId].containsKey("parentEnumId"),
                    "${systemEnumId} is a top-level system and must not carry parentEnumId")
        }

        // Endpoint-level rows: parentEnumId points at their owning system.
        [
                OMS_GQL            : "OMS",
                OMS_ORDER_ITEMS_GQL: "OMS",
                OMS_RETURNS_GQL    : "OMS",
                SHOPIFY_RETURN_REFS: "SHOPIFY",
        ].each { String endpointEnumId, String expectedParent ->
            assertTrue(systemsById.containsKey(endpointEnumId), "expected ${endpointEnumId} in systems")
            assertEquals(expectedParent, systemsById[endpointEnumId].parentEnumId,
                    "${endpointEnumId} must be grouped under ${expectedParent}")
        }
    }

    @Test
    void automationFacadeEnforcesTenantAndViewOnlyBoundaries() {
        Map<String, Object> saveResult = saveSftpAutomation("Tenant Guard SFTP")
        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        String automationId = ((Map) saveResult.automation).automationId as String

        seedLegacySystemSourceAliases()

        ec.message.clearErrors()
        Map<String, Object> optionsResult = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [:])
        assertTrue((Boolean) optionsResult.ok, optionsResult.errors?.toString())
        List<String> systemIds = ((List<Map<String, Object>>) optionsResult.systems).collect { it.enumId as String }
        assertTrue(systemIds.contains("OMS"))
        assertTrue(systemIds.contains("SHOPIFY"))
        assertFalse(systemIds.contains("DarSysShopify"))
        assertFalse(systemIds.contains("DarSysOms"))
        List<String> inputModeIds = ((List<Map<String, Object>>) optionsResult.inputModes).collect { it.enumId as String }
        assertEquals(["AUT_IN_API_RANGE", "AUT_IN_SFTP_FILES"] as Set, inputModeIds as Set)
        assertFalse(inputModeIds.contains("AUT_IN_SFTP_POLL"))
        // Interim guard rail: state mode (AUT_WIN_STATE) has no write path yet for the per-source
        // status list it requires, so it must not be offered while every other window stays selectable.
        List<String> relativeWindowIds = ((List<Map<String, Object>>) optionsResult.relativeWindows).collect { it.enumId as String }
        assertFalse(relativeWindowIds.contains(AutomationExecutionSupport.WINDOW_STATE))
        assertEquals(["AUT_WIN_PREV_DAY", "AUT_WIN_PREV_WEEK", "AUT_WIN_PREV_MONTH", "AUT_WIN_LAST_DAYS",
                       "AUT_WIN_LAST_WEEKS", "AUT_WIN_LAST_MONTHS", "AUT_WIN_CUSTOM"] as Set, relativeWindowIds as Set)
        List<Map<String, Object>> sftpServers = (List<Map<String, Object>>) optionsResult.sftpServers
        assertTrue(sftpServers.any { it.sftpServerId == "SHOPIFY_TEST_SFTP" })
        assertTrue(sftpServers.any { it.sftpServerId == "SHARED_TEST_SFTP" })
        assertFalse(sftpServers.any { it.sftpServerId == "ADMIN_TEST_SFTP" })
        List<Map<String, Object>> sourceConfigs = (List<Map<String, Object>>) optionsResult.sourceConfigs
        assertTrue(sourceConfigs.any { it.sourceConfigId == "KREWE_OMS" && it.sourceConfigType == "HOTWAX_OMS_GQL" && it.systemEnumId == "OMS_GQL" })
        assertTrue(sourceConfigs.any { it.sourceConfigId == "KREWE_SHOPIFY" && it.sourceConfigType == "SHOPIFY_AUTH" && it.systemEnumId == "SHOPIFY" })
        // Task 6 (Plan 2): one systemRemotes row per (config x enabled endpoint) now — optionKey
        // alone is no longer unique for KREWE_OMS (one row per enabled HotWax GraphQL endpoint),
        // so systemEnumId picks the orders row specifically.
        Map<String, Object> omsSourceOption = ((List<Map<String, Object>>) optionsResult.systemRemotes).find {
            it.optionKey == "KREWE_OMS" && it.systemEnumId == "OMS_GQL"
        }
        assertNotNull(omsSourceOption)
        assertEquals("HOTWAX_ORDERS_API", omsSourceOption.systemMessageRemoteId)
        assertEquals("Orders", omsSourceOption.label)
        assertEquals("KREWE_OMS", omsSourceOption.sourceConfigId)
        assertEquals("HOTWAX_OMS_GQL", omsSourceOption.sourceConfigType)
        assertEquals("reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders",
                ((Map) new JsonSlurper().parseText(omsSourceOption.safeMetadataJson as String)).extractServiceName)
        assertEquals("windowStart", omsSourceOption.dateFromParameterName)
        assertEquals("windowEnd", omsSourceOption.dateToParameterName)
        List<Map<String, Object>> primaryIdOptions = (List<Map<String, Object>>) omsSourceOption.primaryIdOptions
        assertTrue(primaryIdOptions.any { it.fieldPath == "\$.records[*].orderId" && it.label == "HotWax order ID" })
        // FINAL-REVIEW CRITICAL 1b + IMPORTANT 3: the board's pill list is wider than primary-ID
        // selection, and the exclusion capability is registry-driven, not assumed.
        List<Map<String, Object>> omsFieldOptions = (List<Map<String, Object>>) omsSourceOption.fieldOptions
        assertNotNull(omsFieldOptions, "OMS source option should carry the wider board field list")
        assertTrue(omsFieldOptions.any { it.fieldPath == "\$.records[*].salesChannelEnumId" && it.label == "Sales channel" })
        assertTrue(omsFieldOptions.size() > primaryIdOptions.size())
        assertFalse(primaryIdOptions.any { it.fieldPath == "\$.records[*].salesChannelEnumId" },
                "primary-ID selection must stay narrow")
        assertEquals(true, omsSourceOption.supportsExcludeFilters)
        // Task 6 (Plan 2): SHOPIFY_RETURN_REFS shares the same remoteId (SHOPIFY_REMOTE), so
        // systemMessageRemoteId alone is no longer unique — pin the canonical orders row by
        // systemEnumId too.
        Map<String, Object> shopifySourceOption = ((List<Map<String, Object>>) optionsResult.systemRemotes).find {
            it.systemMessageRemoteId == "SHOPIFY_REMOTE" && it.systemEnumId == "SHOPIFY"
        }
        assertNotNull(shopifySourceOption)
        assertEquals("SHOPIFY", shopifySourceOption.systemEnumId)
        assertEquals("Orders", shopifySourceOption.label)
        assertEquals("KREWE_SHOPIFY", shopifySourceOption.sourceConfigId)
        assertEquals("SHOPIFY_AUTH", shopifySourceOption.sourceConfigType)
        Map<String, Object> shopifyMetadata = (Map<String, Object>) new JsonSlurper().parseText(shopifySourceOption.safeMetadataJson as String)
        assertEquals(AutomationFacadeSupport.SHOPIFY_ORDERS_EXTRACT_SERVICE, shopifyMetadata.extractServiceName)
        assertEquals("KREWE_SHOPIFY", ((Map) shopifyMetadata.parameters).shopifyAuthConfigId)
        assertEquals("windowStart", shopifySourceOption.dateFromParameterName)
        assertEquals("windowEnd", shopifySourceOption.dateToParameterName)
        List<Map<String, Object>> shopifySourceOptions = ((List<Map<String, Object>>) optionsResult.systemRemotes).findAll {
            it.systemEnumId == "SHOPIFY"
        }
        assertEquals(["SHOPIFY_REMOTE"], shopifySourceOptions.collect { it.systemMessageRemoteId })
        List<Map<String, Object>> shopifyPrimaryIdOptions = (List<Map<String, Object>>) shopifySourceOption.primaryIdOptions
        assertTrue(shopifyPrimaryIdOptions.any { it.fieldPath == "\$.records[*].id" && it.label == "Order ID" })
        assertTrue(shopifyPrimaryIdOptions.any { it.fieldPath == "\$.records[*].name" && it.label == "Order name" })
        // Shopify orders opted into source filters on 2026-09-30 (DAR-BE-063: the billed run keeps only
        // FULFILLED orders and the conclusion "stop flagging" prefill needs the exclusion mark), so the UI
        // now offers it, and its wider field list is the order fields the bulk extract always selects.
        assertEquals(true, shopifySourceOption.supportsExcludeFilters)
        List<Map<String, Object>> shopifyFieldOptions = (List<Map<String, Object>>) shopifySourceOption.fieldOptions
        assertEquals(shopifyPrimaryIdOptions, shopifyFieldOptions.take(shopifyPrimaryIdOptions.size()), "keys first, unchanged")
        assertTrue(["displayFulfillmentStatus", "displayFinancialStatus", "sourceName", "requiresShipping", "cancelledAt"].every { String f ->
            shopifyFieldOptions.any { it.fieldPath == "\$.records[*].${f}".toString() }
        }, "the order fields a filter or a conclusion suggestion can name")
        // DAR-BE-421: a new automation is built on a rule-set run only; mapping runs are never offered for one.
        assertFalse(((List<Map<String, Object>>) optionsResult.savedRuns).any { it.savedRunId == "OrderIdSchemaMap" })

        ec.message.clearErrors()
        Map<String, Object> blockedSftpResult = callFacade("facade.ReconciliationFacadeServices.save#Automation", [
                automationName : "Blocked cross-tenant SFTP",
                inputModeEnumId: "AUT_IN_SFTP_FILES",
                savedRunId     : csvRunId("Blocked cross-tenant SFTP"),
                savedRunType   : "ruleset",
                scheduleExpr   : "0 0 * * * ?",
                sources        : [
                        [
                                fileSide          : "FILE_1",
                                sourceTypeEnumId  : "AUT_SRC_SFTP",
                                systemEnumId      : "OMS",
                                fileTypeEnumId    : "DftCsv",
                                sftpServerId      : "GORJANA_TEST_SFTP",
                                remotePathTemplate: "/incoming/oms",
                        ],
                        [
                                fileSide          : "FILE_2",
                                sourceTypeEnumId  : "AUT_SRC_SFTP",
                                systemEnumId      : "SHOPIFY",
                                fileTypeEnumId    : "DftCsv",
                                sftpServerId      : "SHOPIFY_TEST_SFTP",
                                remotePathTemplate: "/incoming/shopify",
                        ],
                ],
        ])
        assertFalse((Boolean) blockedSftpResult.ok)
        assertTrue((blockedSftpResult.errors ?: []).join(" ").contains("not available to tenant"))

        ec.message.clearErrors()
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)
        Map<String, Object> gorjanaList = callFacade("facade.ReconciliationFacadeServices.list#Automations", [
                pageIndex: 0,
                pageSize : 20,
        ])
        assertTrue((Boolean) gorjanaList.ok, gorjanaList.errors?.toString())
        assertFalse(((List<Map<String, Object>>) gorjanaList.automations).any { it.automationId == automationId })

        ec.message.clearErrors()
        Map<String, Object> gorjanaGet = callFacade("facade.ReconciliationFacadeServices.get#Automation", [
                automationId: automationId,
        ])
        assertFalse((Boolean) gorjanaGet.ok)
        assertTrue((gorjanaGet.errors ?: []).join(" ").contains("was not found"))

        ec.message.clearErrors()
        replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID)
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)

        Map<String, Object> viewOnlyList = callFacade("facade.ReconciliationFacadeServices.list#Automations", [
                pageIndex: 0,
                pageSize : 20,
        ])
        assertTrue((Boolean) viewOnlyList.ok, viewOnlyList.errors?.toString())
        assertTrue(((List<Map<String, Object>>) viewOnlyList.automations).any { it.automationId == automationId })

        ec.message.clearErrors()
        Map<String, Object> viewOnlyPause = callFacade("facade.ReconciliationFacadeServices.pause#Automation", [
                automationId: automationId,
        ])
        assertFalse((Boolean) viewOnlyPause.ok)
        assertTrue((viewOnlyPause.errors ?: []).join(" ").contains("view access"))

        ec.message.clearErrors()
        Map<String, Object> viewOnlyRun = callFacade("facade.ReconciliationFacadeServices.run#AutomationNow", [
                automationId: automationId,
        ])
        assertFalse((Boolean) viewOnlyRun.ok)
        assertTrue((viewOnlyRun.errors ?: []).join(" ").contains("view access"))

        ec.message.clearErrors()
        Map<String, Object> viewOnlyHistory = callFacade("facade.ReconciliationFacadeServices.list#AutomationExecutions", [
                automationId: automationId,
                pageIndex   : 0,
                pageSize    : 10,
        ])
        assertTrue((Boolean) viewOnlyHistory.ok, viewOnlyHistory.errors?.toString())
    }

    @Test
    void apiRuleSetRunRequiresAndPersistsSelectedPrimaryIdExpression() {
        Map<String, Object> createResult = callFacade("facade.ReconciliationFacadeServices.create#RuleSetRun", [
                runName                   : "Automation API Primary ID",
                file1SystemEnumId         : "OMS_GQL",
                file1SourceTypeEnumId     : "AUT_SRC_API",
                file1SystemMessageRemoteId: "OMS_REMOTE",
                file1SourceConfigId       : "KREWE_OMS",
                file1SourceConfigType     : "HOTWAX_OMS_GQL",
                file1PrimaryIdExpression  : "\$.records[*].orderId",
                file2SystemEnumId         : "SHOPIFY",
                file2FileTypeEnumId       : "DftCsv",
                file2PrimaryIdExpression  : "order_id",
                rules                     : [],
        ])

        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        Map<String, Object> savedRun = (Map<String, Object>) createResult.savedRun
        Map<String, Object> file1Option = ((List<Map<String, Object>>) savedRun.systemOptions)
                .find { it.fileSide == "FILE_1" }
        assertEquals("AUT_SRC_API", file1Option.sourceTypeEnumId)
        assertEquals("OMS_REMOTE", file1Option.systemMessageRemoteId)
        assertEquals("KREWE_OMS", file1Option.sourceConfigId)
        assertEquals("HOTWAX_OMS_GQL", file1Option.sourceConfigType)
        assertEquals("\$.records[*].orderId", file1Option.idFieldExpression)

        def file1Source = ec.entity.find("darpan.rule.RuleSetCompareSource")
                .condition("compareScopeId", savedRun.compareScopeId)
                .condition("fileSide", "FILE_1")
                .disableAuthz()
                .useCache(false)
                .one()
        assertEquals("AUT_SRC_API", file1Source.sourceTypeEnumId)
        assertEquals("OMS_REMOTE", file1Source.systemMessageRemoteId)
        assertEquals("KREWE_OMS", file1Source.sourceConfigId)
        assertEquals("HOTWAX_OMS_GQL", file1Source.sourceConfigType)
        assertEquals("\$.records[*].orderId", file1Source.primaryIdExpression)

        ec.message.clearErrors()
        Map<String, Object> missingPrimaryIdResult = callFacade("facade.ReconciliationFacadeServices.create#RuleSetRun", [
                runName                   : "Automation Missing API Primary ID",
                file1SystemEnumId         : "OMS_GQL",
                file1SourceTypeEnumId     : "AUT_SRC_API",
                file1SystemMessageRemoteId: "OMS_REMOTE",
                file2SystemEnumId         : "SHOPIFY",
                file2FileTypeEnumId       : "DftCsv",
                file2PrimaryIdExpression  : "order_id",
                rules                     : [],
        ])

        assertEquals(false, missingPrimaryIdResult.ok)
        assertTrue(ec.message.hasError())
        assertTrue(ec.message.errors.any { String message -> message.contains("file1PrimaryIdExpression is required") })
    }

    // DAR-BE-142 (Aditi, 2026-10-27, after gorjana's month close read HotWax for 38 min and failed at compare: "build
    // the retry.. i do not want to do another extract today"). The failed window's files are replayed, nothing is read.
    @Test
    void aWindowThatFailedAtCompareIsRetriedFromItsExtractsWithoutReadingAgain() {
        int reads = 0
        boolean failCompare = true
        List<String> compared = []
        AutomationExecutionSupport.setSourceExtractor { Object ecArg, Object automation, Object source,
                Map<String, Object> window, Map<String, Object> params ->
            reads++
            String side = source.get("fileSide") as String
            String location = DataManagerSupport.childLocation(DataManagerSupport.resolveReconciliationRunLocation(ecArg,
                    params.automationExecutionId, side == "FILE_2" ? "20261027-102252000-FILE_2" : "20261027-102252000"), "${side}.json")
            File file = DataManagerSupport.resolveDirectoryFile(ecArg, location, false)
            file.parentFile.mkdirs()
            file.text = '{"metadata":{},"records":[{"order_id":"1"}]}'
            return [dataAvailable: true, fileLocation: location, fileName: "${side}.json".toString(), recordCount: side == "FILE_1" ? 5 : 4]
        }
        AutomationExecutionSupport.setReconcileRunner { Object ecArg, Object automation, Object file1Source, Object file2Source,
                Map<String, Object> file1Result, Map<String, Object> file2Result, Map<String, Object> window, Map<String, Object> params ->
            compared << (file1Result.fileLocation as String) << (file2Result.fileLocation as String)
            if (failCompare) throw new IllegalArgumentException("[UNRESOLVED_COLUMN] `omsOrderId` cannot be resolved")
            return [reconciliationType: "ORDER", diffLocation: "reconciliation-runs/replay/result.json", diffFileName: "result.json",
                    differenceCount: 0, onlyInFile1Count: 0, onlyInFile2Count: 0, validationErrors: [], processingWarnings: []]
        }
        String automationId = saveReplayAutomation()
        callFacade("facade.ReconciliationFacadeServices.run#AutomationNow", [automationId: automationId])
        ec.message.clearErrors()
        def failed = executionsOf(automationId).find { it.statusEnumId == "AUT_STAT_FAILED" }
        assertNotNull(failed, "the compare failed the window: ${executionsOf(automationId)*.statusEnumId}")
        assertEquals(2, reads)
        // Stamped as each side was read, so the failure still names its files.
        assertTrue((failed.file1DataManagerPath as String).endsWith("/FILE_1.json"), failed.file1DataManagerPath as String)
        assertEquals([5L, 4L], [failed.file1RecordCount as Long, failed.file2RecordCount as Long])

        failCompare = false
        reads = 0
        Map retried = callFacade("facade.ReconciliationFacadeServices.retry#AutomationExecutionFromExtracts",
                [automationExecutionId: failed.automationExecutionId])
        assertTrue(retried.ok as boolean, retried.errors?.toString())
        assertEquals(true, retried.submitted)
        assertEquals([["FILE_1", "FILE_1.json", 5], ["FILE_2", "FILE_2.json", 4]],
                retried.extracts.collect { [it.side, it.fileName, it.recordCount as Integer] })
        def succeeded = waitFor { executionsOf(automationId).find { it.statusEnumId == "AUT_STAT_SUCCESS" } }
        assertNotNull(succeeded, "the retry ran: ${executionsOf(automationId)*.statusEnumId}")
        assertEquals(0, reads, "nothing was read again")
        // DAR-BE-409: the stamps are data-manager relative; the compare opens each one's location under the data manager
        assertEquals([failed.file1DataManagerPath, failed.file2DataManagerPath].collect { DataManagerSupport.landedFile(ec, it)?.fileLocation },
                compared.takeRight(2), "the failed attempt's files were compared")

        // Refused in words: a window that did not fail, and one whose file is gone.
        ec.message.clearErrors()
        Map notFailed = callFacade("facade.ReconciliationFacadeServices.retry#AutomationExecutionFromExtracts",
                [automationExecutionId: succeeded.automationExecutionId])
        assertEquals(false, notFailed.ok)
        assertTrue(notFailed.errors.toString().contains("only a failed window"), notFailed.errors?.toString())
        ec.message.clearErrors()
        assertTrue((DataManagerSupport.landedFile(ec, failed.file1DataManagerPath)?.file as File)?.delete(), "the failed attempt's file 1 was deleted")
        Map gone = callFacade("facade.ReconciliationFacadeServices.retry#AutomationExecutionFromExtracts",
                [automationExecutionId: failed.automationExecutionId])
        assertEquals(false, gone.ok)
        assertTrue(gone.errors.toString().contains("no longer on disk"), gone.errors?.toString())
        ec.message.clearErrors()
    }

    // DAR-BE-142: create#RuleSetRun folds a sent root into a connector source's keys (as save does since DAR-BE-115), and
    // repair#ConnectorRecordKeys fixes a run already stored with bare keys, touching nothing else.
    @Test
    void connectorKeysAreFoldedOnCreateAndBareStoredKeysAreRepaired() {
        Map<String, Object> created = callFacade("facade.ReconciliationFacadeServices.create#RuleSetRun", [
                runName                   : "Seed-shaped connector run",
                file1SystemEnumId         : "OMS_GQL",
                file1SourceTypeEnumId     : "AUT_SRC_API",
                file1SystemMessageRemoteId: "OMS_REMOTE",
                file1SourceConfigId       : "KREWE_OMS",
                file1SourceConfigType     : "HOTWAX_OMS_GQL",
                file1RecordRootExpression : "records",
                file1PrimaryIdExpressions : ["omsOrderId", "orderItemSeqId"],
                file2SystemEnumId         : "SHOPIFY",
                file2FileTypeEnumId       : "DftCsv",
                file2PrimaryIdExpressions : ["order_id", "line_id"],
                rules                     : [],
        ])
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        String scopeId = (created.savedRun as Map).compareScopeId as String
        String savedRunId = (created.savedRun as Map).savedRunId as String
        assertEquals(["\$.records[*].omsOrderId", "\$.records[*].orderItemSeqId"], keyFields(scopeId, "FILE_1"), "folded on create")
        assertEquals(["order_id", "line_id"], keyFields(scopeId, "FILE_2"), "a file source keeps its keys")

        // The shape prod gorjana's runs were stored in before this fix: no root, bare keys.
        ec.entity.find("darpan.rule.RuleSetCompareSourceKeyField").condition("compareScopeId", scopeId).condition("fileSide", "FILE_1")
                .disableAuthz().useCache(false).list().each { it.set("fieldExpression", (it.fieldExpression as String).replace("\$.records[*].", "")); it.update() }
        Map dry = callFacade("facade.ReconciliationFacadeServices.repair#ConnectorRecordKeys", [savedRunId: savedRunId, dryRun: true])
        assertTrue(dry.ok as boolean, dry.errors?.toString())
        assertEquals([["FILE_1", "omsOrderId", "\$.records[*].omsOrderId"], ["FILE_1", "orderItemSeqId", "\$.records[*].orderItemSeqId"]],
                dry.changes.collect { [it.side, it.from, it.to] })
        assertEquals(["omsOrderId", "orderItemSeqId"], keyFields(scopeId, "FILE_1"), "a dry run writes nothing")

        Map repaired = callFacade("facade.ReconciliationFacadeServices.repair#ConnectorRecordKeys", [savedRunId: savedRunId])
        assertEquals(2, (repaired.changes as List).size())
        assertEquals(["\$.records[*].omsOrderId", "\$.records[*].orderItemSeqId"], keyFields(scopeId, "FILE_1"))
        assertEquals(["order_id", "line_id"], keyFields(scopeId, "FILE_2"))
        assertEquals([], callFacade("facade.ReconciliationFacadeServices.repair#ConnectorRecordKeys", [savedRunId: savedRunId]).changes,
                "nothing left to repair")
        ec.message.clearErrors()
    }

    private String saveReplayAutomation() {
        Map<String, Object> saved = callFacade("facade.ReconciliationFacadeServices.save#Automation", [
                automationName          : "Replay API Orders",
                inputModeEnumId         : "AUT_IN_API_RANGE",
                savedRun                : [createMode: "csv", runName: "Replay API Saved Run", file1SystemEnumId: "OMS_GQL",
                                           file2SystemEnumId: "SHOPIFY", file1CompareColumn: "order_id", file2CompareColumn: "order_id"],
                scheduleExpr            : "PT1H",
                relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                relativeWindowCount     : 1,
                windowTimeZone          : "UTC",
                sources                 : ["FILE_1": ["OMS_GQL", "OMS_REMOTE"], "FILE_2": ["SHOPIFY", "SHOPIFY_REMOTE"]].collect { String side, List system ->
                    [fileSide: side, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: system[0], fileTypeEnumId: "DftCsv",
                     systemMessageRemoteId: system[1], dateFromParameterName: "fromDate", dateToParameterName: "toDate"]
                },
        ])
        assertTrue((Boolean) saved.ok, saved.errors?.toString())
        return (saved.automation as Map).automationId as String
    }

    private List executionsOf(String automationId) {
        return ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", automationId)
                .orderBy("automationExecutionId").disableAuthz().useCache(false).list()
    }

    private List<String> keyFields(String scopeId, String side) {
        return ec.entity.find("darpan.rule.RuleSetCompareSourceKeyField").condition("compareScopeId", scopeId).condition("fileSide", side)
                .orderBy("sequenceNum").disableAuthz().useCache(false).list()*.fieldExpression as List<String>
    }

    /** The retry is submitted to the worker pool; poll for its result. */
    private static Object waitFor(Closure probe) {
        long deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline) {
            Object found = probe.call()
            if (found) return found
            Thread.sleep(250)
        }
        return probe.call()
    }

    // ─── retired state-based window (DAR-BE-052, S06 F-A4) ──────────────────────────
    // No connector reads a population by status any more and the runner refuses such a row, so a save
    // is refused up front, in words, rather than left to fail on every scheduled run.

    @Test
    void saveAutomationRefusesTheRetiredStateWindow() {
        Map<String, Object> saveResult = saveSftpAutomation("State Window SFTP", [
                relativeWindowTypeEnumId: AutomationExecutionSupport.WINDOW_STATE,
        ])

        assertFalse((Boolean) saveResult.ok)
        assertEquals([AutomationSaveSupport.STATE_WINDOW_RETIRED], saveResult.errors,
                "one refusal, naming the window, not one per source")
        ec.message.clearErrors()
    }

    // ─── mapping runs retired for new automations (DAR-BE-421, Aditi 2026-12-09) ──────────
    // A new SFTP automation is built on a rule-set run only. An automation already on a mapping keeps saving, and its own
    // edit page still lists its mapping, until the MAPPING_TO_RULESET migration moves it.

    @Test
    void aNewAutomationOnAMappingRunIsRefusedInPlainWords() {
        Map<String, Object> saveResult = saveSftpAutomation("New Mapping SFTP", [savedRunId: "OrderIdSchemaMap", savedRunType: "mapping"])

        assertFalse((Boolean) saveResult.ok)
        assertEquals([AutomationSaveSupport.MAPPING_RUN_RETIRED], saveResult.errors)
        assertNull(ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationName", "New Mapping SFTP")
                .disableAuthz().useCache(false).one(), "nothing saved")
        ec.message.clearErrors()
    }

    @Test
    void anAutomationAlreadyOnAMappingStillSavesAndItsEditStillListsTheMapping() {
        String automationId = "MAPPING_AUT_EXISTING"
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomation", [
                automationId     : automationId, automationName: "Existing Mapping SFTP", companyUserGroupId: KREWE,
                inputModeEnumId  : "AUT_IN_SFTP_FILES", savedRunId: "OrderIdSchemaMap", savedRunType: "mapping",
                reconciliationMappingId: "OrderIdSchemaMap", scheduleExpr: "0 0 * * * ?", windowTimeZone: "UTC", isActive: "Y"])

        Map<String, Object> saveResult = saveSftpAutomation("Existing Mapping SFTP renamed", [
                automationId: automationId, savedRunId: "OrderIdSchemaMap", savedRunType: "mapping"])
        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        assertEquals("mapping", ((Map) saveResult.automation).savedRunType)
        assertEquals("Existing Mapping SFTP renamed", ((Map) saveResult.automation).automationName)

        ec.message.clearErrors()
        Map<String, Object> newOptions = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [:])
        assertTrue((Boolean) newOptions.ok, newOptions.errors?.toString())
        assertFalse(((List<Map>) newOptions.savedRuns).any { it.savedRunId == "OrderIdSchemaMap" }, "not offered to a new automation")

        Map<String, Object> editOptions = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [automationId: automationId])
        assertTrue((Boolean) editOptions.ok, editOptions.errors?.toString())
        List<Map> mappingRows = ((List<Map>) editOptions.savedRuns).findAll { it.runType == "mapping" }
        assertEquals(["OrderIdSchemaMap"], mappingRows*.savedRunId, "its own mapping only, so its edit page still shows its run")
        ec.message.clearErrors()
    }

    @Test
    void anAutomationOnARuleSetRunCannotBeMovedOntoAMapping() {
        Map<String, Object> created = saveSftpAutomation("Rule-set SFTP")
        assertTrue((Boolean) created.ok, created.errors?.toString())
        String automationId = ((Map) created.automation).automationId as String

        ec.message.clearErrors()
        Map<String, Object> editOptions = callFacade("facade.ReconciliationFacadeServices.list#AutomationSourceOptions", [automationId: automationId])
        assertFalse(((List<Map>) editOptions.savedRuns).any { it.runType == "mapping" }, "a rule-set automation's edit offers no mapping")
        ec.message.clearErrors()
    }

    /** DAR-BE-421: MAPPING_TO_RULESET keeps a moved automation's mapping id for its rollback; editing the automation keeps it too. */
    @Test
    void anAutomationMovedOffAMappingKeepsItsMappingIdWhenEdited() {
        Map<String, Object> created = saveSftpAutomation("Moved SFTP")
        assertTrue((Boolean) created.ok, created.errors?.toString())
        String automationId = ((Map) created.automation).automationId as String
        def stored = ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", automationId)
                .disableAuthz().useCache(false).one()
        assertNull(stored.reconciliationMappingId, "a rule-set automation saved here has no mapping id")
        // As the migration leaves it: on its rule set, its old mapping id kept.
        ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", automationId).disableAuthz()
                .updateAll([reconciliationMappingId: "OrderIdSchemaMap"])

        ec.message.clearErrors()
        Map<String, Object> edited = saveSftpAutomation("Moved SFTP renamed", [automationId: automationId])
        assertTrue((Boolean) edited.ok, edited.errors?.toString())
        def after = ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", automationId)
                .disableAuthz().useCache(false).one()
        assertEquals(["Moved SFTP renamed", "ruleset", "OrderIdSchemaMap"], [after.automationName, after.savedRunType, after.reconciliationMappingId])
        ec.message.clearErrors()
    }

    /** A CSV rule-set run over OMS and Shopify files, as a new SFTP automation is now built on. */
    private String csvRunId(String automationName) {
        ec.message.clearErrors()
        Map<String, Object> created = callFacade("facade.ReconciliationFacadeServices.create#CsvRun", [
                runName           : "${automationName} run".toString(),
                file1SystemEnumId : "OMS",
                file2SystemEnumId : "SHOPIFY",
                file1CompareColumn: "order_id",
                file2CompareColumn: "order_id",
        ])
        assertTrue((Boolean) created.ok, created.errors?.toString())
        ec.message.clearErrors()
        return ((Map) created.savedRun).savedRunId as String
    }

    private Map<String, Object> saveSftpAutomation(String automationName, Map<String, Object> extraParams = [:]) {
        String existingRunId = extraParams.automationId ? (ec.entity.find("darpan.reconciliation.ReconciliationAutomation")
                .condition("automationId", extraParams.automationId).disableAuthz().useCache(false).one()?.savedRunId as String) : null
        Map<String, Object> params = [
                automationName : automationName,
                inputModeEnumId: "AUT_IN_SFTP_FILES",
                savedRunId     : extraParams.containsKey("savedRunId") ? null : (existingRunId ?: csvRunId(automationName)),
                savedRunType   : "ruleset",
                scheduleExpr   : "0 0 * * * ?",
                sources        : [
                        [
                                fileSide          : "FILE_1",
                                sourceTypeEnumId  : "AUT_SRC_SFTP",
                                systemEnumId      : "OMS",
                                fileTypeEnumId    : "DftCsv",
                                sftpServerId      : "OMS_TEST_SFTP",
                                remotePathTemplate: "/incoming/oms",
                        ],
                        [
                                fileSide          : "FILE_2",
                                sourceTypeEnumId  : "AUT_SRC_SFTP",
                                systemEnumId      : "SHOPIFY",
                                fileTypeEnumId    : "DftCsv",
                                sftpServerId      : "SHOPIFY_TEST_SFTP",
                                remotePathTemplate: "/incoming/shopify",
                        ],
                ],
        ]
        params.putAll(extraParams)
        return callFacade("facade.ReconciliationFacadeServices.save#Automation", params)
    }

    private void configureApiExecutionHooks() {
        AutomationExecutionSupport.setSourceExtractor { Object ecArg, Object automation, Object source,
                Map<String, Object> window, Map<String, Object> params ->
            String fileSide = source.get("fileSide") as String
            return [
                    dataAvailable: true,
                    fileLocation : "runtime://tmp/automation/${fileSide}.csv".toString(),
                    fileName     : "${fileSide}.csv".toString(),
                    recordCount  : fileSide == "FILE_1" ? 5 : 4,
            ]
        }
        AutomationExecutionSupport.setReconcileRunner { Object ecArg, Object automation, Object file1Source,
                Object file2Source, Map<String, Object> file1Result, Map<String, Object> file2Result,
                Map<String, Object> window, Map<String, Object> params ->
            return [
                    reconciliationType: "ORDER",
                    diffLocation      : "reconciliation-runs/${automation.get("automationId")}/result.json".toString(),
                    diffFileName      : "result.json",
                    differenceCount   : 2,
                    onlyInFile1Count  : 1,
                    onlyInFile2Count  : 1,
                    validationErrors  : [],
                    processingWarnings: [],
            ]
        }
    }

    private Map<String, Object> callFacade(String serviceName, Map<String, Object> parameters) {
        return (Map<String, Object>) ec.service.sync()
                .name(serviceName)
                .parameters(parameters)
                .disableAuthz()
                .call()
    }

    private def findOne(String entityName, Map<String, Object> pkFields) {
        return ec.entity.find(entityName)
                .condition(pkFields)
                .disableAuthz()
                .useCache(false)
                .one()
    }

    private void seedSystemRemotes() {
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "OMS_REMOTE"], [
                systemMessageRemoteId: "OMS_REMOTE",
                description          : "OMS API source",
                sendUrl              : "https://oms.example.invalid/api/orders?password=secret",
        ])
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "HOTWAX_ORDERS_API"], [
                systemMessageRemoteId: "HOTWAX_ORDERS_API",
                description          : "Orders",
                sendUrl              : "{baseUrl}/rest/s1/graphql",
                sendServiceName      : "reconciliation.HotWaxOmsExtractionServices.extract#HotWaxOmsGqlOrders",
        ])
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "SHOPIFY_REMOTE"], [
                systemMessageRemoteId: "SHOPIFY_REMOTE",
                description          : "Admin GraphQL Orders",
                sendUrl              : "https://shopify.example.invalid/admin/api/graphql.json",
                sendServiceName      : AutomationFacadeSupport.SHOPIFY_GRAPHQL_EXECUTE_SERVICE,
        ])
        upsertEntity("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "SHOPIFY"], [
                systemMessageRemoteId: "SHOPIFY",
                description          : "Shopify",
                sendUrl              : "https://shopify.uat.example.invalid",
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

    private void seedLegacySystemSourceAliases() {
        upsertEntity("moqui.basic.Enumeration", [enumId: "DarSysOms"], [
                enumId     : "DarSysOms",
                enumTypeId : "DarpanSystemSource",
                enumCode   : "OMS",
                description: "OMS",
                sequenceNum: 1L,
        ])
        upsertEntity("moqui.basic.Enumeration", [enumId: "DarSysShopify"], [
                enumId     : "DarSysShopify",
                enumTypeId : "DarpanSystemSource",
                enumCode   : "SHOPIFY",
                description: "Shopify",
                sequenceNum: 2L,
        ])
    }

    private void seedLegacyPollInputMode() {
        upsertEntity("moqui.basic.Enumeration", [enumId: "AUT_IN_SFTP_POLL"], [
                enumId     : "AUT_IN_SFTP_POLL",
                enumTypeId : "AutomationInputMode",
                enumCode   : "SFTP_POLL",
                description: "SFTP_POLL",
                sequenceNum: 99L,
        ])
    }

    private void seedTenant(String tenantId, String label) {
        upsertEntity("moqui.security.UserGroup", [userGroupId: tenantId], [
                userGroupId    : tenantId,
                description    : label,
                groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID,
        ])
        upsertEntity("moqui.security.UserGroupMember", [
                userGroupId: tenantId,
                userId     : TEST_USER_ID,
                fromDate   : TEST_FROM_DATE,
        ], [
                userGroupId: tenantId,
                userId     : TEST_USER_ID,
                fromDate   : TEST_FROM_DATE,
        ])
        replaceTenantPermission(tenantId, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
    }

    private void replaceTenantPermission(String tenantId, String permissionGroupId) {
        seedPermissionGroup(permissionGroupId, permissionGroupId)
        boolean alreadyDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push(
                "replaceAutomationTenantPermission",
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

    private void seedPermissionGroup(String permissionGroupId, String description) {
        upsertEntity("moqui.security.UserGroup", [userGroupId: permissionGroupId], [
                userGroupId    : permissionGroupId,
                description    : description,
                groupTypeEnumId: TenantAccessSupport.DARPAN_PERMISSION_GROUP_TYPE_ENUM_ID,
        ])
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

    // ─── sync#Automation: re-derive an automation's snapshot from its saved run ──────────────

    /** An automation on a ruleset-backed run whose FILE_1 schema is a known value sync must restore. */
    private Map<String, Object> createSyncFixtureAutomation(String automationName) {
        Map<String, Object> saveResult = callFacade("facade.ReconciliationFacadeServices.save#Automation", [
                automationName          : automationName,
                inputModeEnumId         : "AUT_IN_API_RANGE",
                savedRun                : [
                        runName            : "${automationName} Run".toString(),
                        file1SystemEnumId       : "OMS_GQL",
                        file1SchemaFileName     : "run-schema-oms.json",
                        file1PrimaryIdExpression: "order_id",
                        file2SystemEnumId       : "SHOPIFY",
                        file2SchemaFileName     : "run-schema-shopify.json",
                        file2PrimaryIdExpression: "order_id",
                ],
                scheduleExpr            : "PT1H",
                relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                relativeWindowCount     : 1,
                windowTimeZone          : "UTC",
                sources                 : [
                        [fileSide: "FILE_1", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "OMS_GQL",
                         fileTypeEnumId: "DftCsv", systemMessageRemoteId: "OMS_REMOTE"],
                        [fileSide: "FILE_2", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "SHOPIFY",
                         fileTypeEnumId: "DftCsv", systemMessageRemoteId: "SHOPIFY_REMOTE"],
                ],
        ])
        assertTrue((Boolean) saveResult.ok, saveResult.errors?.toString())
        return (Map<String, Object>) saveResult.automation
    }


    /**
     * Drop a sync fixture's rows. These automations hold an FK to SHOPIFY_REMOTE, which
     * shopifyEndpointOptionsDoNotDependOnSystemRemoteSeed deletes — leaving one behind makes that
     * test's delete fail and turns this suite into a test-ordering coin flip. Every sync test below
     * calls this from a finally block, matching the try/finally idiom this file already uses.
     */
    private void deleteSyncFixtureAutomation(String automationId) {
        if (!automationId) return
        ec.entity.find("darpan.reconciliation.ReconciliationAutomationSourceFilter")
                .condition("automationId", automationId).disableAuthz().deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource")
                .condition("automationId", automationId).disableAuthz().deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution")
                .condition("automationId", automationId).disableAuthz().deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomation")
                .condition("automationId", automationId).disableAuthz().deleteAll()
    }

    private void makeSourceStale(String automationId, String fileSide) {
        def source = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource")
                .condition("automationId", automationId).condition("fileSide", fileSide)
                .disableAuthz().useCache(false).one()
        source.set("schemaFileName", "stale-schema.json")
        source.set("remotePathTemplate", "/drop/orders")
        source.update()
    }

    @Test
    void syncAutomationRestoresRunFieldsAndKeepsOperatorSettings() {
        Map<String, Object> automation = createSyncFixtureAutomation("Sync Restore")
        String automationId = automation.automationId as String
        try {
            makeSourceStale(automationId, "FILE_1")
            callFacade("facade.ReconciliationFacadeServices.pause#Automation", [automationId: automationId])

            Map<String, Object> result = callFacade("facade.ReconciliationFacadeServices.sync#Automation",
                    [automationId: automationId])

            assertTrue((Boolean) result.ok, result.errors?.toString())
            def source = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource")
                    .condition("automationId", automationId).condition("fileSide", "FILE_1")
                    .disableAuthz().useCache(false).one()
            assertEquals("run-schema-oms.json", source.schemaFileName, "sync did not restore the run's schema")
            assertEquals("/drop/orders", source.remotePathTemplate, "the SFTP carve-out was not preserved")
            def row = ec.entity.find("darpan.reconciliation.ReconciliationAutomation")
                    .condition("automationId", automationId).disableAuthz().useCache(false).one()
            assertEquals("N", row.isActive, "sync reactivated a paused automation")
        } finally {
            deleteSyncFixtureAutomation(automationId)
        }
    }

    /**
     * DAR-BE-072. The trash can archives (DAR-BE-061), and an archived automation must leave BOTH the list and the
     * scheduler's sweep — archive#Automation leaves isActive alone, so a sweep that reads only isActive kept firing
     * the "deleted" automation on schedule. Restore brings it back to the list.
     */
    /**
     * DAR-OPS-029 S99-040/S99-019 pin. A row's executionCount counts logical runs (a window's retries once, every
     * windowless run) and its lastExecution is the newest run, the same on list, get, pause and resume. Another
     * automation's runs never count. Written before the row loader stopped reading every execution row; it must not move.
     */
    @Test
    void anAutomationRowCountsLogicalRunsAndShowsTheNewest() {
        String automationId = createSyncFixtureAutomation("Row Pin").automationId as String
        String otherId = createSyncFixtureAutomation("Row Pin Other").automationId as String
        Closure insert = { String id, String automation, String completed, String windowStart, String windowEnd ->
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomationExecution",
                    [automationExecutionId: id, automationId: automation, companyUserGroupId: KREWE, statusEnumId: "AUT_STAT_SUCCESS",
                     completedDate: Timestamp.valueOf(completed),
                     childWindowStartDate: windowStart ? Timestamp.valueOf(windowStart) : null,
                     childWindowEndDate: windowEnd ? Timestamp.valueOf(windowEnd) : null])
        }
        try {
            insert("PIN_E1", automationId, "2026-05-01 10:00:00", null, null)
            insert("PIN_E2", automationId, "2026-05-02 10:00:00", "2026-04-01 00:00:00", "2026-04-02 00:00:00")
            insert("PIN_E3", automationId, "2026-05-03 10:00:00", "2026-04-01 00:00:00", "2026-04-02 00:00:00")
            insert("PIN_E4", automationId, "2026-04-30 10:00:00", "2026-04-02 00:00:00", "2026-04-03 00:00:00")
            insert("PIN_E5", automationId, "2026-04-29 10:00:00", null, null)
            insert("PIN_O1", otherId, "2026-05-09 10:00:00", null, null)
            Closure<List> shape = { Map row -> [row.executionCount, (row.lastExecution as Map)?.automationExecutionId] }
            List expected = [4, "PIN_E3"]

            Map listed = ((List<Map>) callFacade("facade.ReconciliationFacadeServices.list#Automations",
                    [query: "Row Pin", pageIndex: 0, pageSize: 10]).automations).find { it.automationId == automationId }
            assertEquals(expected, shape(listed), "list#Automations")
            assertEquals(expected, shape(callFacade("facade.ReconciliationFacadeServices.get#Automation",
                    [automationId: automationId]).automation as Map), "get#Automation")
            assertEquals(expected, shape(callFacade("facade.ReconciliationFacadeServices.pause#Automation",
                    [automationId: automationId]).automation as Map), "pause#Automation")
            assertEquals(expected, shape(callFacade("facade.ReconciliationFacadeServices.resume#Automation",
                    [automationId: automationId]).automation as Map), "resume#Automation")
            Map other = ((List<Map>) callFacade("facade.ReconciliationFacadeServices.list#Automations",
                    [query: "Row Pin Other", pageIndex: 0, pageSize: 10]).automations).find { it.automationId == otherId }
            assertEquals([1, "PIN_O1"], shape(other), "another automation's runs stay its own")
        } finally {
            deleteSyncFixtureAutomation(automationId)
            deleteSyncFixtureAutomation(otherId)
        }
    }

    /**
     * DAR-OPS-029 S99-042 pin. The eight lifecycle switches (archive/restore/disable/enable#SavedRun,
     * archive/restore/pause/resume#Automation) refuse and answer in their own words, in this order: no id, a view-only
     * tenant, no such row (or another tenant's); then the switch, its message and its flag. Written before their shared
     * body moved into one helper; it must not move.
     */
    @Test
    void theEightLifecycleSwitchesRefuseAndAnswerInTheirOwnWords() {
        Map<String, Object> automation = createSyncFixtureAutomation("Switch Pin")
        String automationId = automation.automationId as String
        String runId = automation.savedRunId as String
        Closure<Map> call = { String service, Map params ->
            ec.message.clearAll()
            Map out = callFacade("facade.ReconciliationFacadeServices.${service}".toString(), params)
            ec.message.clearAll()
            return out
        }
        Closure<List> said = { Map out -> [out.ok, out.errors, out.messages] }
        List<List> runSwitches = [["archive#SavedRun", "Archived run", "isArchived", true], ["restore#SavedRun", "Restored run", "isArchived", false],
                                  ["disable#SavedRun", "Disabled run", "isActive", false], ["enable#SavedRun", "Enabled run", "isActive", true]]
        List<List> automationSwitches = [["archive#Automation", "Archived routine", "isArchived", true],
                                         ["restore#Automation", "Restored routine", "isArchived", false],
                                         ["pause#Automation", "Paused routine", null, null], ["resume#Automation", "Resumed routine", null, null]]
        try {
            runSwitches.each { List s ->
                assertEquals([false, ["savedRunId is required"], []], said(call(s[0] as String, [savedRunId: "  "])), "${s[0]} no id")
                assertEquals([false, ["Saved run 'NO_SUCH_RUN' was not found."], []], said(call(s[0] as String, [savedRunId: "NO_SUCH_RUN"])),
                        "${s[0]} not found")
            }
            automationSwitches.each { List s ->
                assertEquals([false, ["automationId is required"], []], said(call(s[0] as String, [automationId: "  "])), "${s[0]} no id")
                assertEquals([false, ["Routine 'NO_SUCH_AUTOMATION' was not found."], []],
                        said(call(s[0] as String, [automationId: "NO_SUCH_AUTOMATION"])), "${s[0]} not found")
            }
            replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID)
            runSwitches.each { List s ->
                assertEquals([false, ["Your active tenant only has view access for run changes."], []],
                        said(call(s[0] as String, [savedRunId: " ${runId} "])), "${s[0]} view only")
            }
            automationSwitches.each { List s ->
                assertEquals([false, ["Your active tenant only has view access for routine changes."], []],
                        said(call(s[0] as String, [automationId: automationId])), "${s[0]} view only")
            }
            replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
            runSwitches.each { List s ->
                Map out = call(s[0] as String, [savedRunId: " ${runId} "])
                assertEquals([true, [], ["${s[1]} ${runId}.".toString()]], said(out), "${s[0]} switched")
                assertEquals(s[3], out[s[2]], "${s[0]} answers its flag")
            }
            automationSwitches.each { List s ->
                Map out = call(s[0] as String, [automationId: " ${automationId} "])
                assertEquals([true, [], ["${s[1]} ${automationId}.".toString()]], said(out), "${s[0]} switched")
                if (s[2]) assertEquals(s[3], out[s[2]], "${s[0]} answers its flag")
                else assertEquals(automationId, (out.automation as Map)?.automationId, "${s[0]} answers the row")
            }
            assertEquals(["Y", "N"], [findOne("darpan.rule.RuleSet", [ruleSetId: runId]).isActive,
                                      findOne("darpan.rule.RuleSet", [ruleSetId: runId]).isArchived])
            assertEquals(["Y", "N"], [findOne("darpan.reconciliation.ReconciliationAutomation", [automationId: automationId]).isActive,
                                      findOne("darpan.reconciliation.ReconciliationAutomation", [automationId: automationId]).isArchived])
        } finally {
            replaceTenantPermission(KREWE, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
            deleteSyncFixtureAutomation(automationId)
        }
    }

    @Test
    void archivedAutomationLeavesTheListAndStopsBeingScheduled() {
        Map<String, Object> automation = createSyncFixtureAutomation("Archive Me")
        String automationId = automation.automationId as String
        Closure<Boolean> listed = {
            ec.message.clearErrors()
            Map<String, Object> list = callFacade("facade.ReconciliationFacadeServices.list#Automations",
                    [query: "Archive Me", pageIndex: 0, pageSize: 10])
            return ((List<Map<String, Object>>) list.automations).any { it.automationId == automationId }
        }
        Closure<Boolean> swept = {
            AutomationScheduler.loadActiveAutomations(ec).any { it.automationId == automationId }
        }
        try {
            assertTrue(listed(), "a new automation is listed")
            assertTrue(swept(), "a new active automation is in the scheduler sweep")

            Map<String, Object> archived = callFacade("facade.ReconciliationFacadeServices.archive#Automation",
                    [automationId: automationId])
            assertTrue((Boolean) archived.ok, archived.errors?.toString())

            assertFalse(listed(), "an archived automation is still on the list")
            assertFalse(swept(), "an archived automation is still scheduled")

            ec.message.clearErrors()
            Map<String, Object> restored = callFacade("facade.ReconciliationFacadeServices.restore#Automation",
                    [automationId: automationId])
            assertTrue((Boolean) restored.ok, restored.errors?.toString())
            assertTrue(listed(), "a restored automation is back on the list")
            assertTrue(swept(), "a restored active automation is scheduled again")
        } finally {
            deleteSyncFixtureAutomation(automationId)
        }
    }

    @Test
    void syncAutomationReplacesExclusionFiltersRatherThanMergingThem() {
        Map<String, Object> automation = createSyncFixtureAutomation("Sync Filters")
        String automationId = automation.automationId as String
        try {
            ec.service.sync().name("create#darpan.reconciliation.ReconciliationAutomationSourceFilter")
                    .parameters([automationId      : automationId, fileSide: "FILE_1", sequenceNum: 99,
                                 fieldExpression   : "status", operator: "EXCLUDE_IN",
                                 filterValues      : "HAND_TUNED",
                                 companyUserGroupId: KREWE]).disableAuthz().call()

            Map<String, Object> result = callFacade("facade.ReconciliationFacadeServices.sync#Automation",
                    [automationId: automationId])

            assertTrue((Boolean) result.ok, result.errors?.toString())
            List filters = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSourceFilter")
                    .condition("automationId", automationId).condition("fileSide", "FILE_1")
                    .disableAuthz().useCache(false).list() ?: []
            assertTrue(filters.every { it.filterValues != "HAND_TUNED" },
                    "hand-tuned filter survived: sync merged instead of replacing")
        } finally {
            deleteSyncFixtureAutomation(automationId)
        }
    }

    @Test
    void syncAutomationRefusesWhenTheSavedRunIsGone() {
        Map<String, Object> automation = createSyncFixtureAutomation("Sync Orphan")
        String automationId = automation.automationId as String
        try {
            def row = ec.entity.find("darpan.reconciliation.ReconciliationAutomation")
                    .condition("automationId", automationId).disableAuthz().useCache(false).one()
            row.set("savedRunId", "RS_DOES_NOT_EXIST")
            row.update()

            Map<String, Object> result = callFacade("facade.ReconciliationFacadeServices.sync#Automation",
                    [automationId: automationId])

            assertFalse((Boolean) result.ok, "sync should refuse an automation whose run is gone")
        } finally {
            deleteSyncFixtureAutomation(automationId)
        }
    }

    @Test
    void getAutomationReportsDriftAndThenInSyncAfterSyncing() {
        Map<String, Object> automation = createSyncFixtureAutomation("Sync Status")
        String automationId = automation.automationId as String
        try {
            makeSourceStale(automationId, "FILE_1")

            Map<String, Object> before = callFacade("facade.ReconciliationFacadeServices.get#Automation",
                    [automationId: automationId])
            assertFalse(((Map) before.syncStatus).inSync as Boolean, "drift was not reported")

            callFacade("facade.ReconciliationFacadeServices.sync#Automation", [automationId: automationId])

            Map<String, Object> after = callFacade("facade.ReconciliationFacadeServices.get#Automation",
                    [automationId: automationId])
            assertTrue(((Map) after.syncStatus).inSync as Boolean,
                    "still drifted after sync: ${((Map) after.syncStatus).changedFields}")
        } finally {
            deleteSyncFixtureAutomation(automationId)
        }
    }

    /**
     * S12 A1: an audit check's automation is built under the agent pipeline's tenant, not always the check's. The run's
     * filters are read for the tenant named, never the session's, or the automation runs unfiltered with no error.
     */
    @Test
    void seedFromRuleSetReadsTheNamedTenantsFiltersWhateverTheSessionTenant() {
        Map<String, Object> automation = createSyncFixtureAutomation("Seed Tenant")
        String automationId = automation.automationId as String
        String scopeId = automation.compareScopeId as String
        try {
            assertNotNull(scopeId)
            ec.service.sync().name("create#darpan.rule.RuleSetCompareSourceFilter")
                    .parameters([compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 1, fieldExpression: "status",
                                 operator: "EXCLUDE_IN", filterValues: "CANCELLED", companyUserGroupId: KREWE]).disableAuthz().call()
            ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, GORJANA)

            assertEquals(["CANCELLED"], AutomationSaveSupport.seedFromRuleSet(ec, KREWE, scopeId, "FILE_1")*.filterValues,
                    "the named tenant's filters, though the session is on another tenant")
            assertEquals([], AutomationSaveSupport.seedFromRuleSet(ec, GORJANA, scopeId, "FILE_1"),
                    "another tenant's filters never leak")
            assertEquals([], AutomationSaveSupport.seedFromRuleSet(ec, null, scopeId, "FILE_1"), "no tenant, no rows")
        } finally {
            ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, KREWE)
            ec.entity.find("darpan.rule.RuleSetCompareSourceFilter").condition("compareScopeId", scopeId).disableAuthz().deleteAll()
            deleteSyncFixtureAutomation(automationId)
        }
    }

    /**
     * OC44 (S22 2b8fceb4 + S19): an automation saved without a zone takes the TENANT's zone (the standing rule: an
     * automation's zone is the tenant's), and its first fire is computed in that same zone, as the scanner will read it.
     * Called below save#Automation, which now resolves the zone itself, so this pins the Groovy half on its own.
     */
    @Test
    void anAutomationSavedWithoutAZoneTakesTheTenantsZoneAndFiresInIt() {
        Map<String, Object> fixture = createSyncFixtureAutomation("Zone Default")
        String automationId = fixture.automationId as String
        def setting = ec.entity.find("darpan.auth.TenantSetting").condition("companyUserGroupId", KREWE).disableAuthz().useCache(false).one()
        String originalZone = setting?.timeZone as String
        try {
            if (setting == null) {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.auth.TenantSetting", [companyUserGroupId: KREWE, timeZone: "Asia/Kolkata"])
            } else {
                setting.set("timeZone", "Asia/Kolkata"); setting.update()
            }
            Map<String, Object> prepared = AutomationSaveSupport.prepareAutomationSave(ec, [
                    automationName          : "Zone Default Copy",
                    inputModeEnumId         : "AUT_IN_API_RANGE",
                    savedRunId              : fixture.savedRunId,
                    savedRunType            : "ruleset",
                    scheduleExpr            : "0 0 2 * * ?",
                    relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    relativeWindowCount     : 1,
                    sourceEntries           : [
                            [fileSide: "FILE_1", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "OMS_GQL",
                             fileTypeEnumId: "DftCsv", systemMessageRemoteId: "OMS_REMOTE"],
                            [fileSide: "FILE_2", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "SHOPIFY",
                             fileTypeEnumId: "DftCsv", systemMessageRemoteId: "SHOPIFY_REMOTE"],
                    ],
            ])
            assertTrue((Boolean) prepared.ok, prepared.errors?.toString())
            Map fields = (Map) prepared.automationFields
            assertEquals("Asia/Kolkata", fields.windowTimeZone, "the tenant's zone, not UTC")
            Timestamp nextFire = fields.nextScheduledFireTime as Timestamp
            assertEquals(AutomationWindows.resolveNextScheduledFireTime(
                    [scheduleExpr: "0 0 2 * * ?", windowTimeZone: "Asia/Kolkata"], null, ec.user.nowTimestamp), nextFire,
                    "the first fire is 02:00 in the tenant's zone, as the scanner computes it")
        } finally {
            ec.message.clearErrors()
            def restore = ec.entity.find("darpan.auth.TenantSetting").condition("companyUserGroupId", KREWE).disableAuthz().useCache(false).one()
            if (setting == null) restore?.delete() else { restore.set("timeZone", originalZone); restore.update() }
            deleteSyncFixtureAutomation(automationId)
        }
    }

    @Test
    void saveAutomationRefusesToRepointAnExistingAutomationAtADifferentRun() {
        Map<String, Object> first = createSyncFixtureAutomation("Sync Repoint Target")
        Map<String, Object> second = createSyncFixtureAutomation("Sync Repoint Source")
        String automationId = first.automationId as String
        String originalSavedRunId = first.savedRunId as String
        String otherSavedRunId = second.savedRunId as String
        try {
            assertNotEquals(originalSavedRunId, otherSavedRunId)

            // Everything except savedRunId is a valid save. Without that, an empty `sources` list is
            // rejected on its own and the assertion below passes with no guard in place at all.
            Map<String, Object> result = callFacade("facade.ReconciliationFacadeServices.save#Automation", [
                    automationId            : automationId,
                    automationName          : "Sync Repoint Target",
                    inputModeEnumId         : "AUT_IN_API_RANGE",
                    savedRunId              : otherSavedRunId,
                    savedRunType            : "ruleset",
                    scheduleExpr            : "PT1H",
                    relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    relativeWindowCount     : 1,
                    windowTimeZone          : "UTC",
                    sources                 : [
                            [fileSide: "FILE_1", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "OMS_GQL",
                             fileTypeEnumId: "DftCsv", systemMessageRemoteId: "OMS_REMOTE"],
                            [fileSide: "FILE_2", sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "SHOPIFY",
                             fileTypeEnumId: "DftCsv", systemMessageRemoteId: "SHOPIFY_REMOTE"],
                    ],
            ])

            assertFalse((Boolean) result.ok, "save should refuse to re-point an existing automation")
            def row = ec.entity.find("darpan.reconciliation.ReconciliationAutomation")
                    .condition("automationId", automationId).disableAuthz().useCache(false).one()
            assertEquals(originalSavedRunId, row.savedRunId, "the stored run must be untouched")
        } finally {
            deleteSyncFixtureAutomation(automationId)
            deleteSyncFixtureAutomation(second.automationId as String)
        }
    }
}
