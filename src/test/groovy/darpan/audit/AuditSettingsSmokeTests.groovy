package darpan.audit

import darpan.reconciliation.support.SharedMoqui
import darpan.peak.PeakReadPolicy
import darpan.peak.ReadLimits
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.automation.AutomationScheduler
import darpan.reconciliation.automation.ExtractReplaySupport
import darpan.reconciliation.automation.RunAdmission
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.TestMethodOrder
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp
import java.util.concurrent.Executor

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-UI-063 — an audit's settings gear and play button, through the facade, in the ACTIVE tenant. R1's check reads one
 * system (an EVALUATE run, which save#Automation cannot schedule); R2's two checks share one two-sided run, so they share
 * one automation. Another tenant's audit reads as not found.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation)
@SharedMoqui
class AuditSettingsSmokeTests {

    private static final String BACKFILL = "migration.MigrationServices.migrate#OffStatementAutomations"
    private static final String FACADE = "facade.AuditFacadeServices"
    private static final String MINE = "KREWE"
    private static final String OTHER = "TSET_OTHER"
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-settings")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/MappingSeedData.xml",
                "component://darpan/data/AutomationSeedData.xml", "component://darpan/data/SourceSystemConnectorSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)   // signs in a KREWE editor, KREWE active
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            insert("darpan.audit.Audit", [auditId: "${OTHER}_ONLY".toString(), companyUserGroupId: OTHER, auditCode: "other-only",
                    auditName: "Other only", periodEnumId: "AUDP_MONTH"])
            [MINE, OTHER].each { String t ->
                insert("darpan.auth.TenantSetting", [companyUserGroupId: t, timeZone: "America/Los_Angeles"])
                insert("darpan.audit.Audit", [auditId: "${t}_SH".toString(), companyUserGroupId: t, auditCode: "system-health",
                        auditName: "Month close", periodEnumId: "AUDP_MONTH"])
            }
            statement("R1", 1L, "An order HotWax completed or cancelled does not stay open in NetSuite.")
            statement("R2", 2L, "Every order paid in Shopify has its payment in HotWax.")
            run("TSET_RS1", "EVALUATE", [[side: "FILE_1", system: "NETSUITE_SUITEQL", key: "tranId"]])
            insert("moqui.service.message.SystemMessageRemote", [systemMessageRemoteId: "TSET_REMOTE", description: "TSET remote"])
            run("TSET_RS2", "COMPARE", [[side: "FILE_1", system: "SHOPIFY", key: "legacyResourceId"],
                                        [side: "FILE_2", system: "OMS_GQL", key: "externalId", remote: "TSET_REMOTE"]])
            // DAR-UI-064: a run's source filter must reach the automation made for it (it reads its own filter rows).
            insert("darpan.rule.RuleSetCompareSourceFilter", [compareScopeId: "TSET_RS2_SCOPE", fileSide: "FILE_2", sequenceNum: 1L,
                    fieldExpression: "statusId", operator: "INCLUDE_IN", filterValues: "ORDER_COMPLETED", companyUserGroupId: MINE])
            check("TSET_OPEN", "open-in-netsuite", "TSET_RS1", "R1")
            check("TSET_PAID", "paid-without-opp", "TSET_RS2", "R2")
            check("TSET_PAID2", "paid-without-opp-2", "TSET_RS2", "R2")
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    @AfterAll
    void cleanup() {
        PeakReadPolicy.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    /** DAR-BE-314: the new-statement category choices are the AuditCategory rows (data, editable without a deploy), in order. */
    @Test
    void settingsCarryTheAuditCategoriesFromData() {
        Map settings = (Map) facade("get#AuditSettings", [audit: "system-health"]).settings
        List<Map> rows = ec.entity.find("moqui.basic.Enumeration").condition("enumTypeId", "AuditCategory").orderBy("sequenceNum")
                .disableAuthz().useCache(false).list()*.getMap()
        assertFalse(rows.isEmpty(), "AuditSeedData names the categories")
        assertEquals(rows.collect { [id: it.enumCode, label: it.description] }, settings.categories)
        assertEquals("orders", (settings.categories as List<Map>).first().id)
    }

    @Test
    @Order(1)
    void settingsShowEachStatementsChecksAndTheRunEachReads() {
        Map out = facade("get#AuditSettings", [audit: "system-health"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        Map settings = (Map) out.settings
        assertEquals([id: "system-health", name: "Month close", period: "month"], settings.audit)
        assertEquals([active: false, time: "06:00", timeZone: "America/Los_Angeles", mixed: false, automations: 0, checksWithoutRun: 3],
                settings.schedule, "no automation yet: paused at 06:00 in the tenant's zone")
        assertEquals(["R1", "R2"], settings.statements*.code)
        assertEquals(java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).withDayOfMonth(1).minusMonths(1).toString(), settings.playableFrom,
                "DAR-BE-178: a monthly audit plays from the 1st of the month just ended")
        assertEquals([[id: "paid-without-opp", label: "paid-without-opp", savedRunId: "TSET_RS2", runName: "TSET_RS2 run"],
                      [id: "paid-without-opp-2", label: "paid-without-opp-2", savedRunId: "TSET_RS2", runName: "TSET_RS2 run"]],
                settings.statements[1].checks)
    }

    @Test
    @Order(2)
    void aWrongInputWritesNothing() {
        Map bad = facade("save#AuditSettings", [audit: "system-health", name: "System health",
                schedule: [active: true, time: "25:00", timeZone: "America/New_York"]])
        assertTrue(bad.hadError as boolean)
        assertTrue((bad.errorText as String).contains("HH:mm"), bad.errorText as String)
        Map stranger = facade("save#AuditSettings", [audit: "system-health", statements: [[id: "${OTHER}_R1", text: "x"]]])
        assertTrue(stranger.hadError as boolean)
        assertEquals("Month close", (facade("get#AuditSettings", [audit: "system-health"]).settings as Map).audit.name, "nothing written")
    }

    @Test
    @Order(3)
    void savingRenamesRewordsTurnsOffAndSchedulesEveryCheck() {
        Map out = facade("save#AuditSettings", [audit: "system-health", name: "System health",
                statements: [[id: "${MINE}_R2".toString(), text: "Every paid Shopify order has its payment in HotWax.", active: true]],
                schedule: [active: true, time: "07:30", timeZone: "America/New_York"]])
        assertFalse(out.hadError as boolean, out.errorText as String)
        Map settings = (Map) out.settings
        assertEquals("System health", settings.audit.name)
        assertEquals("Every paid Shopify order has its payment in HotWax.", settings.statements[1].text)
        assertEquals([active: true, time: "07:30", timeZone: "America/New_York", mixed: false, automations: 2, checksWithoutRun: 0],
                settings.schedule, "one automation per run: R2's two checks share one")

        Map paid = checkRow("TSET_PAID"), open = checkRow("TSET_OPEN")
        assertEquals(paid.automationId, checkRow("TSET_PAID2").automationId)
        def automation = row("darpan.reconciliation.ReconciliationAutomation", "automationId", paid.automationId)
        assertEquals(["0 30 7 * * ?", "America/New_York", "Y", "TSET_RS2", "TSET_RS2_SCOPE"],
                ["scheduleExpr", "windowTimeZone", "isActive", "savedRunId", "compareScopeId"].collect { automation.get(it) })
        assertNotNull(automation.nextScheduledFireTime)
        assertEquals(["FILE_1", "FILE_2"], sources(paid.automationId)*.fileSide)
        assertEquals(["FILE_1"], sources(open.automationId)*.fileSide, "the one-system run gets one source")
        // Each side names the config its run reads (the rule set's sourceConfigId), under the connector's own parameter: a
        // tenant with several NetSuite queries or OMS configs has no "single active" one to fall back on.
        Map<String, Map> params = sources(paid.automationId).collectEntries { [(it.fileSide): new groovy.json.JsonSlurper().parseText(it.safeMetadataJson as String).parameters] }
        assertEquals([FILE_1: [shopifyAuthConfigId: "cfg"], FILE_2: [omsRestSourceConfigId: "cfg"]], params)
        assertEquals([nsSuiteQlSourceQueryId: "cfg"], new groovy.json.JsonSlurper().parseText(sources(open.automationId)[0].safeMetadataJson as String).parameters)
        // DAR-OPS-029 S12 A3: the side's remote and RESTlet ids too (sync-drift fields and shared-read keys; S19), as save#Automation copies them.
        assertEquals([null, "TSET_REMOTE"], sources(paid.automationId)*.systemMessageRemoteId)
        List filters = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSourceFilter").condition("automationId", paid.automationId)
                .disableAuthz().useCache(false).list()
        assertEquals([["FILE_2", "statusId", "INCLUDE_IN", "ORDER_COMPLETED"]],
                filters.collect { [it.fileSide, it.fieldExpression, it.operator, it.filterValues] }, "the run's filter is the automation's filter")
    }

    @Test
    @Order(4)
    void aStatementTurnedOffLeavesTheReport() {
        Map out = facade("save#AuditSettings", [audit: "system-health", statements: [[id: "${MINE}_R1".toString(), active: false]]])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals([false, true], (out.settings as Map).statements*.active)
        Map report = facade("get#AuditReport", [audit: "system-health"])
        assertFalse(report.hadError as boolean, report.errorText as String)
        List codes = ((Map) report.report).statements.collect { it.id ?: it.code }
        assertFalse(codes.contains("R1"), "R1 is off: ${codes}")
        facade("save#AuditSettings", [audit: "system-health", statements: [[id: "${MINE}_R1".toString(), active: true]]])
    }

    // DAR-BE-476: off until saved on, every ended period unless told how far back, a field left out keeps its value, a bad
    // number refuses the save whole, and the schedule it sits beside is untouched.
    @Test
    @Order(4)
    void reCheckingEndedPeriodsIsSwitchedPerAuditAndHowFarBack() {
        Map before = facade("get#AuditSettings", [audit: "system-health"])
        assertEquals([active: false, periodsBack: null], ((Map) before.settings).recheckEndedPeriods, "off by default, all periods")
        Map on = facade("save#AuditSettings", [audit: "system-health", recheckEndedPeriods: [active: true]])
        assertFalse(on.hadError as boolean, on.errorText as String)
        assertEquals([active: true, periodsBack: null], ((Map) on.settings).recheckEndedPeriods)
        assertEquals(((Map) before.settings).schedule, ((Map) on.settings).schedule, "the schedule is unchanged")
        Map back = facade("save#AuditSettings", [audit: "system-health", recheckEndedPeriods: [periodsBack: 3]])
        assertEquals([active: true, periodsBack: 3], ((Map) back.settings).recheckEndedPeriods, "active kept")
        Map kept = facade("save#AuditSettings", [audit: "system-health", name: "System health"])
        assertEquals([active: true, periodsBack: 3], ((Map) kept.settings).recheckEndedPeriods, "a save without it keeps both")
        ["0", "121", "two", "-1", "1.5"].each { String bad ->
            Map refused = facade("save#AuditSettings", [audit: "system-health", name: "Renamed", recheckEndedPeriods: [periodsBack: bad]])
            assertTrue(refused.hadError as boolean, "${bad} is refused")
            assertTrue((refused.errorText as String).contains("1 to 120"), refused.errorText as String)
            ec.message.clearErrors()
        }
        Map after = facade("get#AuditSettings", [audit: "system-health"])
        assertEquals([active: true, periodsBack: 3], ((Map) after.settings).recheckEndedPeriods)
        assertEquals("System health", ((Map) after.settings).audit.name, "a refused save writes nothing")
        Map all = facade("save#AuditSettings", [audit: "system-health", recheckEndedPeriods: [active: false, periodsBack: ""]])
        assertEquals([active: false, periodsBack: null], ((Map) all.settings).recheckEndedPeriods, "blank: every period again")
    }

    @Test
    @Order(5)
    void playRefusesDaysItCannotRecord() {
        String today = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).toString()
        String tomorrow = java.time.LocalDate.parse(today).plusDays(1).toString()
        Map future = facade("run#Audit", [audit: "system-health", fromDate: today, thruDate: tomorrow])
        assertTrue(future.hadError as boolean)
        assertTrue((future.errorText as String).contains("has not ended"), future.errorText as String)
        String lastMonthDay = java.time.LocalDate.parse(today).withDayOfMonth(1).minusDays(1).toString()
        // DAR-BE-178: the month just ended still plays; the one before it has ended for good.
        String twoMonthsBack = java.time.LocalDate.parse(lastMonthDay).withDayOfMonth(1).minusDays(1).toString()
        Map ended = facade("run#Audit", [audit: "system-health", fromDate: twoMonthsBack, thruDate: twoMonthsBack])
        assertTrue(ended.hadError as boolean)
        assertTrue((ended.errorText as String).contains("has ended"), ended.errorText as String)
        Map backwards = facade("run#Audit", [audit: "system-health", fromDate: today, thruDate: lastMonthDay])
        assertTrue(backwards.hadError as boolean)
    }

    @Test
    @Order(6)
    void anotherTenantsAuditIsNotFound() {
        ["get#AuditSettings": [audit: "other-only"], "save#AuditSettings": [audit: "other-only", name: "x"],
         "run#Audit": [audit: "other-only", fromDate: "2026-10-01", thruDate: "2026-10-01"]].each { String svc, Map params ->
            Map out = facade(svc, params)
            assertTrue(out.hadError as boolean, svc)
            assertTrue((out.errorText as String).contains("was not found"), "${svc}: ${out.errorText}")
        }
        assertEquals("Other only", row("darpan.audit.Audit", "auditId", "${OTHER}_ONLY").auditName, "the other tenant's audit is untouched")
        // By id too (the agent holds the id it was given): the other tenant's id is not found, the tenant's own resolves.
        Map foreignId = facade("get#AuditSettings", [audit: "${OTHER}_ONLY".toString()])
        assertTrue(foreignId.hadError as boolean, "another tenant's audit id")
        Map ownId = facade("get#AuditSettings", [audit: "${MINE}_SH".toString()])
        assertFalse(ownId.hadError as boolean, ownId.errorText as String)
        assertEquals("system-health", ownId.settings.audit.id)
    }

    // DAR-UI-078 (Aditi: "is it possible to create these audits from UI.. if not we need to be able to").
    @Test
    @Order(7)
    void anAuditIsMadeInTheAppByNameAndPeriod() {
        Map out = facade("create#Audit", [name: "Month close 2", period: "month"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals([id: "month-close-2", name: "Month close 2", period: "month"], out.audit)
        def made = ec.entity.find("darpan.audit.Audit").condition("auditCode", "month-close-2").disableAuthz().useCache(false).list()
        assertEquals([[MINE, "AUDP_MONTH"]], made.collect { [it.companyUserGroupId, it.periodEnumId] }, "the active tenant's own")
        // DAR-BE-135: minted, not tenant + code, which collided across tenants (DOLLS + "kill x" vs DOLLS_KILL + "x").
        assertTrue((made[0].auditId as String) ==~ /\d+/, made[0].auditId as String)
        assertTrue(facade("get#Audits").audits*.id.contains("month-close-2"))

        Map again = facade("create#Audit", [name: "month close 2", period: "day"])
        assertTrue(again.hadError as boolean, "one code per tenant")
        assertTrue(facade("create#Audit", [name: "Weekly", period: "week"]).hadError as boolean, "day, month or quarter")
        assertTrue(facade("create#Audit", [name: " -- ", period: "day"]).hadError as boolean, "a name with no letters or digits")
        assertTrue(facade("create#Audit", [name: "New", period: "day"]).hadError as boolean, "/audits/new is the create page")
    }

    @Test
    @Order(8)
    void aStatementIsAddedWithTheNextCodeAndCanTakeACheck() {
        Map first = facade("add#AuditStatement", [audit: "month-close-2", text: "Every order that is fulfilled is in NetSuite.",
                category: "orders", weight: "firm"])
        assertFalse(first.hadError as boolean, first.errorText as String)
        assertEquals([code: "R1", text: "Every order that is fulfilled is in NetSuite.", active: true, checks: [], priority: "P2", reasons: []],
                first.statement.subMap(["code", "text", "active", "checks", "priority", "reasons"]))
        Map second = facade("add#AuditStatement", [audit: "month-close-2", text: "Every return reaches NetSuite.", category: "returns"])
        assertEquals("R2", second.statement.code, "the next code")
        def row = ec.entity.find("darpan.audit.AuditStatement").condition("statementId", second.statement.id).disableAuthz().useCache(false).one()
        assertEquals([MINE, "AUDC_RETURNS", "AUDSW_DERIVED", 2L], [row.companyUserGroupId, row.categoryEnumId, row.weightEnumId, row.sequenceNum],
                "weight derived unless said firm")
        assertEquals(["R1", "R2"], (facade("get#AuditSettings", [audit: "month-close-2"]).settings as Map).statements*.code)

        assertTrue(facade("add#AuditStatement", [audit: "month-close-2", text: " ", category: "orders"]).hadError as boolean, "needs text")
        assertTrue(facade("add#AuditStatement", [audit: "month-close-2", text: "x", category: "inventory"]).hadError as boolean, "a known category")
        assertTrue(facade("add#AuditStatement", [audit: "other-only", text: "x", category: "orders"]).hadError as boolean,
                "another tenant's audit is not found")
    }

    // DAR-UI-085 (Aditi: "when an audit is running... i cannot see any indication"). Order(3) made both automations.
    @Test
    @Order(9)
    void progressShowsEachRunInFlightWithItsChecksAndNothingOfAnotherTenant() {
        Map idle = facade("get#AuditProgress", [audit: "system-health"])
        assertFalse(idle.hadError as boolean, idle.errorText as String)
        assertEquals([checks: 3, activeChecks: 0, active: []], (idle.progress as Map).findAll { it.key != "asOf" }, "nothing in flight")
        assertNotNull((idle.progress as Map).asOf, "DAR-BE-350: the server time it was asked")

        String paid = checkRow("TSET_PAID").automationId
        String open = checkRow("TSET_OPEN").automationId
        long now = System.currentTimeMillis()
        insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: "TSET_PROG_RR", companyUserGroupId: MINE,
                savedRunId: "TSET_RS2", statusEnumId: "AUT_STAT_RUNNING", currentStage: "EXTRACT_FILE2", progressPercent: 40L,
                startedDate: new java.sql.Timestamp(now - 3 * 60_000L), lastHeartbeatDate: new java.sql.Timestamp(now - 60_000L),
                // DAR-BE-394: an automation's run always carries its window, as on prod.
                windowStartDate: new java.sql.Timestamp(now - 86_400_000L), windowEndDate: new java.sql.Timestamp(now)])
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TSET_PROG_X1", automationId: paid,
                companyUserGroupId: MINE, statusEnumId: "AUT_STAT_RUNNING", reconciliationRunResultId: "TSET_PROG_RR",
                startedDate: new java.sql.Timestamp(now - 3 * 60_000L), retryCount: 0L])
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TSET_PROG_X2", automationId: open,
                companyUserGroupId: MINE, statusEnumId: "AUT_STAT_PENDING", retryCount: 1L, createdDate: new java.sql.Timestamp(now)])
        // Another tenant's row naming one of these automations must not count: every read carries the tenant condition.
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TSET_PROG_X3", automationId: open,
                companyUserGroupId: OTHER, statusEnumId: "AUT_STAT_RUNNING", retryCount: 0L])
        // DAR-BE-173: the run's steps with their counts so far; both sides read at once.
        [[id: "TSET_PROG_S0", stage: "RESOLVE", seq: 1L, status: "AUT_STAT_SUCCESS", count: null, tenant: MINE],
         [id: "TSET_PROG_S1", stage: "EXTRACT_FILE1", seq: 2L, status: "AUT_STAT_RUNNING", count: 48210L, tenant: MINE, beat: now - 30_000L],
         [id: "TSET_PROG_S2", stage: "EXTRACT_FILE2", seq: 3L, status: "AUT_STAT_RUNNING", count: 61002L, tenant: MINE],
         [id: "TSET_PROG_S9", stage: "COMPARE", seq: 5L, status: "AUT_STAT_RUNNING", count: null, tenant: OTHER]].each { Map s ->
            insert("darpan.reconciliation.ReconciliationRunStep", [reconciliationRunStepId: s.id, reconciliationRunResultId: "TSET_PROG_RR",
                    companyUserGroupId: s.tenant, stageCode: s.stage, stageSequence: s.seq, statusEnumId: s.status, recordCount: s.count,
                    startedDate: new java.sql.Timestamp(now - 3 * 60_000L), heartbeatDate: s.beat ? new java.sql.Timestamp(s.beat as long) : null])
        }

        // DAR-BE-350: this automation's last successful execution is the baseline; its reads kept their page counts
        // (metricsJson.readCount) beside the connector's own (recordCount, here the kept lines).
        long day = 86_400_000L
        insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: "TSET_PROG_PREV", companyUserGroupId: MINE,
                savedRunId: "TSET_RS2", statusEnumId: "AUT_STAT_SUCCESS", startedDate: new java.sql.Timestamp(now - day - 20 * 60_000L),
                completedDate: new java.sql.Timestamp(now - day)])
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TSET_PROG_XPREV", automationId: paid,
                companyUserGroupId: MINE, statusEnumId: "AUT_STAT_SUCCESS", reconciliationRunResultId: "TSET_PROG_PREV",
                startedDate: new java.sql.Timestamp(now - day - 20 * 60_000L), completedDate: new java.sql.Timestamp(now - day), retryCount: 0L])
        // A newer manual run of the same saved run is not this automation's read, and another tenant's row is never read.
        insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: "TSET_PROG_MANUAL", companyUserGroupId: MINE,
                savedRunId: "TSET_RS2", statusEnumId: "AUT_STAT_SUCCESS", startedDate: new java.sql.Timestamp(now - 80 * 60_000L),
                completedDate: new java.sql.Timestamp(now - 60 * 60_000L)])
        [[id: "TSET_PROG_P1", run: "TSET_PROG_PREV", stage: "EXTRACT_FILE1", seq: 2L, kept: 50L, read: 50000L, tenant: MINE],
         // DAR-BE-394: a read that never heartbeats (Shopify bulk) keeps no metricsJson; prod failed here with "argument type mismatch".
         [id: "TSET_PROG_P2", run: "TSET_PROG_PREV", stage: "EXTRACT_FILE2", seq: 3L, kept: 59L, read: null, tenant: MINE],
         [id: "TSET_PROG_PX", run: "TSET_PROG_PREV", stage: "EXTRACT_FILE1", seq: 2L, kept: 1L, read: 99999L, tenant: OTHER],
         [id: "TSET_PROG_M1", run: "TSET_PROG_MANUAL", stage: "EXTRACT_FILE1", seq: 2L, kept: 7L, read: 77777L, tenant: MINE]].each { Map s ->
            insert("darpan.reconciliation.ReconciliationRunStep", [reconciliationRunStepId: s.id, reconciliationRunResultId: s.run,
                    companyUserGroupId: s.tenant, stageCode: s.stage, stageSequence: s.seq, statusEnumId: "AUT_STAT_SUCCESS",
                    recordCount: s.kept, metricsJson: s.read == null ? null : groovy.json.JsonOutput.toJson([readCount: s.read])])
        }
        PeakReadPolicy.resetForTests()
        PeakReadPolicy.limitsLoader = { def x, String t -> t == MINE ? new ReadLimits(50, true) : ReadLimits.NONE }

        Map progress
        try {
            progress = facade("get#AuditProgress", [audit: "system-health"]).progress as Map
        } finally {
            PeakReadPolicy.resetForTests()
        }
        assertEquals(3, progress.checks)
        assertEquals(3, progress.activeChecks, "R2's two checks ride one automation, R1's on the other")
        assertEquals(["running", "queued"], progress.active*.state, "running first")
        Map running = progress.active[0] as Map
        assertEquals(["paid-without-opp", "paid-without-opp-2"], running.checks)
        assertEquals("TSET_RS2 run", running.run)
        assertEquals(["EXTRACT_FILE2", 40L, "healthy", 1], [running.stage, running.progressPercent as Long, running.health, running.attempt])
        assertTrue((running.elapsedMs as Long) >= 3 * 60_000L, "elapsed from the run's start: ${running.elapsedMs}")
        List<Map> steps = running.steps as List<Map>
        assertEquals([["RESOLVE", "done", null], ["EXTRACT_FILE1", "running", 48210L], ["EXTRACT_FILE2", "running", 61002L]],
                steps.collect { [it.stage, it.status, it.records as Long] }, "in run order, another tenant's step left out")
        assertEquals(null, steps[0].system, "only an extract names its system")
        assertNotNull(steps[1].system, "side 1's system: ${steps}")
        assertNotEquals(steps[1].system, steps[2].system, "each side names its own system: ${steps}")
        Map queued = progress.active[1] as Map
        assertEquals([["open-in-netsuite"], 2, null], [queued.checks, queued.attempt, queued.health], "a retry waits; no health yet")
        // DAR-BE-350: when each step last moved (server time), yesterday's raw count for the reads, the peak limits.
        assertNotNull(progress.asOf)
        assertEquals([null, 50000L, null], steps.collect { it.expectedRecords as Long },
                "reads only, the page count of this automation's last success: not its kept count, a manual run's, another tenant's, or a read that kept none")
        assertEquals([null, now - 30_000L, null], steps.collect { (it.movedDate as Timestamp)?.time },
                "moved = the last page heartbeat; a read that never heartbeats has none")
        assertEquals([hotwaxSharePct: 50, netsuiteSerial: true], running.limits)
        assertNull(queued.limits, "a queued run carries no limits")

        assertTrue(facade("get#AuditProgress", [audit: "other-only"]).hadError as boolean, "another tenant's audit is not found")
    }

    // DAR-UI-086: "Retry from last read" reaches the check's own run of that morning, and says why when it cannot.
    // The replay itself is AutomationFacadeSmokeTests' (aWindowThatFailedAtCompareIsRetriedFromItsExtractsWithoutReadingAgain).
    @Test
    @Order(10)
    void retryingACheckUsesThatMorningsRunAndRefusesInWords() {
        String today = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).toString()
        String period = today.substring(0, 7)
        Map params = [audit: "system-health", check: "paid-without-opp", date: today, period: period]

        assertTrue((facade("retry#AuditCheck", params + [check: "not-a-check"]).errorText as String).contains("is not part of audit"))
        assertTrue((facade("retry#AuditCheck", params).errorText as String).contains("has no run on"), "no run that morning yet")

        String paid = checkRow("TSET_PAID").automationId
        // startedDate: when its reads were taken; without one OC34 counts the read time unknown and refuses every retry as
        // "a later run is already recorded" before the case this test means (reads that never finished) is reached
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TSET_RETRY_X", automationId: paid,
                companyUserGroupId: MINE, statusEnumId: "AUT_STAT_FAILED", retryCount: 0L,
                startedDate: new java.sql.Timestamp(System.currentTimeMillis())])
        insert("darpan.audit.AuditCheckRun", [checkRunId: "TSET_RETRY_CR", companyUserGroupId: MINE, checkId: "TSET_PAID",
                reportDate: java.sql.Date.valueOf(today), period: period, windowFromDate: java.sql.Date.valueOf(today.substring(0, 8) + "01"),
                windowThruDate: java.sql.Date.valueOf(today), statusEnumId: "AUDCS_NOT_RUN", runStamp: new java.sql.Timestamp(System.currentTimeMillis()),
                automationExecutionId: "TSET_RETRY_X"])
        Map unread = facade("retry#AuditCheck", params)
        assertTrue(unread.hadError as boolean)
        assertTrue((unread.errorText as String).contains("did not finish reading"), "the run's reads never finished: ${unread.errorText}")

        ec.entity.find("darpan.audit.AuditCheckRun").condition("checkRunId", "TSET_RETRY_CR").disableAuthz().one()
                .set("statusEnumId", "AUDCS_RAN").update()
        assertTrue((facade("retry#AuditCheck", params).errorText as String).contains("already ran"))
        assertTrue(facade("retry#AuditCheck", [audit: "other-only", check: "paid-without-opp", period: period]).hadError as boolean,
                "another tenant's audit is not found")
    }

    // DAR-BE-143 + DAR-BE-141: past its tenant's share a played check waits for a slot, and each starts as nobody in the
    // audit's own tenant, not as the player (whose active tenant may have moved on by then). The executor only collects
    // what was started, and the extractor hook records who and where each run is, then stops it.
    @Test
    @Order(11)
    void playWaitsForItsTenantsShareAndEachRunStartsAsNobodyInTheAuditsTenant() {
        List<Runnable> started = Collections.synchronizedList([] as List<Runnable>)
        RunAdmission admission = new RunAdmission(8, 1, 85, { -> null }, { Runnable r -> started << r } as Executor)
        List<Map> seen = Collections.synchronizedList([] as List<Map>)
        AutomationScheduler.setRunAdmission(admission)
        AutomationExecutionSupport.setSourceExtractor({ runEc, automation, source, window, params ->
            seen << [automationId: automation.automationId, user: runEc.user.username,
                     tenant: TenantAccessSupport.currentActiveTenantUserGroupId(runEc)]
            throw new IllegalStateException("probe: stop before reading")
        })
        String player = ec.user.username
        try {
            String today = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).toString()
            Map played = facade("run#Audit", [audit: "system-health", fromDate: today, thruDate: today])
            assertFalse(played.hadError as boolean, played.errorText as String)
            assertEquals([false, true], (played.runs*.queued as List).sort(), "one starts, the other waits for KREWE's one slot")
            assertEquals([(MINE): [running: 1, queued: 1]], admission.snapshot().byTenant)

            runOnItsOwnThread(started[0])
            assertEquals(2, started.size(), "the first finishing starts the one waiting")
            runOnItsOwnThread(started[1])
            assertEquals([running: 0, queued: 0], admission.snapshot().subMap(["running", "queued"]))

            assertEquals((played.runs*.automationId as Set), (seen*.automationId as Set), "both runs reached their read: ${seen}")
            seen.each { Map probe ->
                assertNotEquals(player, probe.user, "a played run does not run as the player")
                assertEquals(MINE, probe.tenant, "it runs in the audit's tenant")
            }
        } finally {
            AutomationScheduler.setRunAdmission(null)
            AutomationExecutionSupport.resetExecutionHooks()
        }
    }

    // DAR-BE-172 (sm-darpan 2026-10-31, audit order-sync-month): the first play of an audit makes its automations, and
    // RunAdmission's pool starts the run at once on another thread. Made inside run#Audit's own transaction, the
    // automation was not committed yet, so that thread read "Automation ... not found", the error went to the log only
    // and the play did nothing. This executor starts each run on its own thread while run#Audit is still going.
    @Test
    @Order(13)
    void anAuditsFirstPlayRunsTheAutomationItMakes() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.Audit", [auditId: "${MINE}_FP".toString(), companyUserGroupId: MINE, auditCode: "first-play",
                    auditName: "First play", periodEnumId: "AUDP_MONTH"])
            insert("darpan.audit.AuditStatement", [statementId: "${MINE}_FP_R1".toString(), companyUserGroupId: MINE,
                    auditId: "${MINE}_FP".toString(), statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM",
                    sequenceNum: 1L, statementText: "Every Shopify order is in HotWax."])
            insert("darpan.audit.AuditCheck", [checkId: "TSET_FIRST", companyUserGroupId: MINE, checkCode: "first-play-sync",
                    label: "first-play-sync", savedRunId: "TSET_RS2"])
            insert("darpan.audit.AuditStatementCheck", [checkId: "TSET_FIRST", statementId: "${MINE}_FP_R1".toString(),
                    companyUserGroupId: MINE, sequenceNum: 1L])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        assertEquals(null, checkRow("TSET_FIRST").automationId, "a first play: no automation yet")

        // The pool's thread starts at once and run#Audit waits (inside its transaction) until that run reaches its read,
        // or 30s. It must not wait for the run to END: RunAdmission holds its lock while it starts a run, and the run
        // takes that lock again to give its slot back.
        List<Map> seen = Collections.synchronizedList([] as List<Map>)
        java.util.concurrent.CountDownLatch reachedRead = new java.util.concurrent.CountDownLatch(1)
        List<Thread> pool = Collections.synchronizedList([] as List<Thread>)
        RunAdmission admission = new RunAdmission(8, 5, 85, { -> null }, { Runnable r ->
            Thread thread = new Thread(r, "audit-first-play-run")
            pool << thread
            thread.start()
            reachedRead.await(30L, java.util.concurrent.TimeUnit.SECONDS)
        } as Executor)
        AutomationScheduler.setRunAdmission(admission)
        AutomationExecutionSupport.setSourceExtractor({ runEc, automation, source, window, params ->
            seen << [automationId: automation.automationId]
            reachedRead.countDown()
            throw new IllegalStateException("probe: stop before reading")
        })
        try {
            String today = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).toString()
            Map played = facade("run#Audit", [audit: "first-play", fromDate: today, thruDate: today])
            pool.each { Thread t -> t.join(120_000L); assertFalse(t.alive, "the run finished") }
            assertFalse(played.hadError as boolean, played.errorText as String)
            String made = checkRow("TSET_FIRST").automationId as String
            assertNotNull(made, "the play made the check's automation")
            assertEquals([made], played.runs*.automationId, "the play submits the automation it made")
            assertTrue(seen*.automationId.contains(made), "the run reached its read instead of 'Automation ${made} not found': ${seen}")
        } finally {
            AutomationScheduler.setRunAdmission(null)
            AutomationExecutionSupport.resetExecutionHooks()
        }
    }

    private static void runOnItsOwnThread(Runnable work) {
        Thread thread = new Thread(work, "audit-settings-run")
        thread.start()
        thread.join(120_000L)
        assertFalse(thread.alive, "the run finished")
    }

    // DAR-BE-147: one() on the execution's full key dropped the tenant condition beside it, so another tenant's
    // execution read as found and its replay answered "did not finish reading" where a missing one says "not found".
    @Test
    @Order(12)
    void anotherTenantsExecutionIsNotFoundForAReplay() {
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TSET_REPLAY_OTHER",
                automationId: checkRow("TSET_PAID").automationId, companyUserGroupId: OTHER, statusEnumId: "AUT_STAT_FAILED", retryCount: 0L])

        IllegalStateException refused = assertThrows(IllegalStateException) {
            ExtractReplaySupport.replayResults(ec, MINE, "TSET_REPLAY_OTHER", true)
        }
        assertEquals("Automation execution TSET_REPLAY_OTHER was not found.", refused.message)
    }

    // DAR-BE-199 (Aditi 2026-11-04, "audits should run everything on the audit schedule"): the schedule is the audit's.
    // A check added later is made on it (gorjana R7-R9 were made at 06:00 and resumed alone, so the audit ran twice a
    // morning); its automation cannot be paused or resumed by itself; an automation off the schedule shows as mixed
    // until a save puts it back; a save that names no time keeps the audit's.
    @Test
    @Order(14)
    void aChecksAutomationRunsOnTheAuditsScheduleAndNeverOnItsOwn() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.Audit", [auditId: "${MINE}_OS".toString(), companyUserGroupId: MINE, auditCode: "own-schedule",
                    auditName: "Own schedule", periodEnumId: "AUDP_MONTH", scheduleTime: "05:15", scheduleTimeZone: "America/Chicago",
                    scheduleActive: "Y"])
            insert("darpan.audit.AuditStatement", [statementId: "${MINE}_OS_R1".toString(), companyUserGroupId: MINE,
                    auditId: "${MINE}_OS".toString(), statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM",
                    sequenceNum: 1L, statementText: "Every order is in NetSuite."])
            insert("darpan.audit.AuditCheck", [checkId: "TSET_OS", companyUserGroupId: MINE, checkCode: "added-later",
                    label: "added-later", savedRunId: "TSET_RS1"])
            insert("darpan.audit.AuditStatementCheck", [checkId: "TSET_OS", statementId: "${MINE}_OS_R1".toString(),
                    companyUserGroupId: MINE, sequenceNum: 1L])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        AuditCheckAutomation.ensureAutomations(ec, MINE, AuditSettingsSupport.auditOf(ec, MINE, "own-schedule"))
        String made = checkRow("TSET_OS").automationId as String
        def automation = row("darpan.reconciliation.ReconciliationAutomation", "automationId", made)
        assertEquals(["0 15 5 * * ?", "America/Chicago", "Y"], ["scheduleExpr", "windowTimeZone", "isActive"].collect { automation.get(it) },
                "a check added later runs when its audit runs, not at 06:00 paused")
        assertNotNull(automation.nextScheduledFireTime)
        assertEquals([active: true, time: "05:15", timeZone: "America/Chicago", mixed: false, automations: 1, checksWithoutRun: 0],
                (facade("get#AuditSettings", [audit: "own-schedule"]).settings as Map).schedule)

        Map paused = call("facade.ReconciliationFacadeServices.pause#Automation", [automationId: made])
        assertTrue(paused.hadError as boolean)
        assertTrue((paused.errorText as String).contains("runs audit Own schedule's checks"), paused.errorText as String)
        assertTrue(call("facade.ReconciliationFacadeServices.resume#Automation", [automationId: made]).hadError as boolean)
        assertEquals("Y", row("darpan.reconciliation.ReconciliationAutomation", "automationId", made).isActive, "still running")
        Map got = call("facade.ReconciliationFacadeServices.get#Automation", [automationId: made])
        assertEquals([code: "own-schedule", name: "Own schedule"], got.automation.audit)
        assertEquals([false, false], [got.automation.permissions.canPause, got.automation.permissions.canResume])

        boolean was = ec.artifactExecution.disableAuthz()
        try {
            automation = row("darpan.reconciliation.ReconciliationAutomation", "automationId", made)
            automation.set("scheduleExpr", "0 0 6 * * ?"); automation.update()
        } finally {
            if (!was) ec.artifactExecution.enableAuthz()
        }
        assertTrue((facade("get#AuditSettings", [audit: "own-schedule"]).settings as Map).schedule.mixed as boolean, "off the audit's time")

        Map saved = facade("save#AuditSettings", [audit: "own-schedule", schedule: [active: false]])
        assertFalse(saved.hadError as boolean, saved.errorText as String)
        assertEquals([active: false, time: "05:15", timeZone: "America/Chicago", mixed: false, automations: 1, checksWithoutRun: 0],
                (saved.settings as Map).schedule, "a save with no time keeps the audit's and puts every check back on it")
        assertEquals(["0 15 5 * * ?", "N"], ["scheduleExpr", "isActive"].collect { row("darpan.reconciliation.ReconciliationAutomation", "automationId", made).get(it) })
        assertEquals(["05:15", "America/Chicago", "N"], ["scheduleTime", "scheduleTimeZone", "scheduleActive"].collect { row("darpan.audit.Audit", "auditId", "${MINE}_OS".toString()).get(it) })
    }

    @Test
    @Order(60)
    void theRunEmailIsOnByDefaultAndOnlyATenantAdminChangesWhoGetsItWhichIsRecorded() {
        int members = AuditRunUpdateSupport.defaultRecipients(ec, MINE).size()
        int admins = AuditRunUpdateSupport.adminEmails(ec).size()
        assertEquals([active: true, alsoSendTo: [], members: members, admins: admins, chatSpaceId: null, canEdit: false],
                (facade("get#AuditSettings", [audit: "system-health"]).settings as Map).runEmail, "DAR-BE-207: on, read-only to an editor")

        String name = (facade("get#AuditSettings", [audit: "system-health"]).settings as Map).audit.name
        // Not zero: an earlier test's audit run made its audit's default run digest (ensureDefaultDigest). The refused save adds none.
        long digests = ec.entity.find("darpan.audit.AuditDigest").condition("companyUserGroupId", MINE).disableAuthz().count()
        Map editor = facade("save#AuditSettings", [audit: "system-health", name: "Not saved", runEmail: [alsoSendTo: ["me@elsewhere.example"]]])
        assertTrue(editor.hadError as boolean)
        assertTrue((editor.errorText as String).contains("Only a tenant admin can change who gets audit system-health's run email."),
                editor.errorText as String)
        assertEquals(name, (facade("get#AuditSettings", [audit: "system-health"]).settings as Map).audit.name, "the whole save refused")
        assertEquals(digests, ec.entity.find("darpan.audit.AuditDigest").condition("companyUserGroupId", MINE).disableAuthz().count(),
                "the refused save wrote no run digest")

        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        Timestamp granted = new Timestamp(System.currentTimeMillis() - 1000)
        try {
            insert("moqui.security.UserGroup", [userGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, description: "Tenant admin"])
            insert(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: MINE, userId: ec.user.userId,
                    permissionUserGroupId: TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, fromDate: granted])
            insert("darpan.reconciliation.TenantChatSpace", [chatSpaceId: "TSET_OTHER_SPACE", companyUserGroupId: OTHER,
                    spaceName: "Other", webhookUrl: "https://chat.googleapis.com/v1/spaces/X/messages?key=k&token=t", isActive: "Y"])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        try {
            Map bad = facade("save#AuditSettings", [audit: "system-health", runEmail: [alsoSendTo: ["ap@krewe.example", "not-an-address"]]])
            assertTrue((bad.errorText as String).contains("Not an email address: not-an-address."), bad.errorText as String)
            Map stranger = facade("save#AuditSettings", [audit: "system-health", runEmail: [chatSpaceId: "TSET_OTHER_SPACE"]])
            assertTrue((stranger.errorText as String).contains("Chat space TSET_OTHER_SPACE was not found."), stranger.errorText as String)
            assertEquals([], (facade("get#AuditSettings", [audit: "system-health"]).settings as Map).runEmail.alsoSendTo, "nothing written")

            Map saved = facade("save#AuditSettings", [audit: "system-health",
                    runEmail: [active: false, alsoSendTo: ["Close@Krewe.example", "ap@krewe.example", "close@krewe.example"]]])
            assertFalse(saved.hadError as boolean, saved.errorText as String)
            assertEquals([active: false, alsoSendTo: ["close@krewe.example", "ap@krewe.example"], members: members, admins: admins,
                          chatSpaceId: null, canEdit: true], (saved.settings as Map).runEmail)
            String digestId = "RUN_${MINE}_SH".toString()
            Map row = ec.entity.find("darpan.audit.AuditDigest").condition("auditDigestId", digestId).disableAuthz().one()?.getMap()
            assertEquals(["AUDDK_RUN", "N", "close@krewe.example, ap@krewe.example", MINE],
                    [row.kindEnumId, row.isActive, row.emailAddresses, row.companyUserGroupId])

            facade("save#AuditSettings", [audit: "system-health", runEmail: [active: true]])
            facade("save#AuditSettings", [audit: "system-health", name: "System health"])
            assertEquals([active: true, alsoSendTo: ["close@krewe.example", "ap@krewe.example"], members: members, admins: admins,
                          chatSpaceId: null, canEdit: true],
                    (facade("get#AuditSettings", [audit: "system-health"]).settings as Map).runEmail, "a field left out, or no runEmail, keeps it")

            // Recorded: who, when, and each field from what to what.
            List<Map> trail = ec.entity.find("moqui.entity.EntityAuditLog").condition("changedEntityName", "darpan.audit.AuditDigest")
                    .condition("pkPrimaryValue", digestId).orderBy("changedDate").disableAuthz().list()*.getMap()
            assertTrue(trail.every { it.changedByUserId == ec.user.userId && it.changedDate != null }, "${trail}")
            assertTrue(trail.any { it.changedFieldName == "emailAddresses" && it.newValueText == "close@krewe.example, ap@krewe.example" }, "${trail}")
            assertTrue(trail.any { it.changedFieldName == "isActive" && it.oldValueText == "N" && it.newValueText == "Y" }, "${trail}")
        } finally {
            wasDisabled = ec.artifactExecution.disableAuthz()
            try {
                ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME).condition("tenantUserGroupId", MINE)
                        .condition("permissionUserGroupId", TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID).deleteAll()
            } finally {
                if (!wasDisabled) ec.artifactExecution.enableAuthz()
            }
        }
    }

    @Test
    @Order(70)
    void priorityEnumsAndReasonOverrideLoad() {
        List<Map> levels = ec.entity.find("moqui.basic.Enumeration").condition("enumTypeId", "AuditPriority").orderBy("sequenceNum")
                .disableAuthz().useCache(false).list()*.getMap()
        assertEquals(["AUDP_P0", "AUDP_P1", "AUDP_P2", "AUDP_KNOWN"], levels*.enumId)
        assertEquals(["P0", "P1", "P2", "KNOWN"], levels*.enumCode)
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("moqui.basic.Enumeration", [enumId: "TSET_PRIO_CONC", enumTypeId: "AuditCategory", enumCode: "TSET_PRIO_CONC",
                    description: "Priority test cause"])
            ec.entity.find("darpan.audit.AuditStatement").condition("statementId", "${MINE}_R1".toString()).disableAuthz().one()
                    .set("priorityEnumId", "AUDP_P1").update()
            assertEquals("AUDP_P1", row("darpan.audit.AuditStatement", "statementId", "${MINE}_R1".toString()).get("priorityEnumId"))
            insert("darpan.audit.AuditReasonPriority", [reasonPriorityId: "TSET_RP1", companyUserGroupId: MINE,
                    statementId: "${MINE}_R1".toString(), conclusionEnumId: "TSET_PRIO_CONC", priorityEnumId: "AUDP_KNOWN"])
            assertThrows(Exception.class, {
                insert("darpan.audit.AuditReasonPriority", [reasonPriorityId: "TSET_RP2", companyUserGroupId: MINE,
                        statementId: "${MINE}_R1".toString(), conclusionEnumId: "TSET_PRIO_CONC", priorityEnumId: "AUDP_P0"])
            }, "one override per (tenant, statement, conclusion)")
            ec.message.clearErrors()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    /**
     * DAR-BE-348. R1's checks: open-in-netsuite (TSET_RS1) and open-in-netsuite-3 (TSET_RS3). Recorded late is expected on
     * both, Credited later on the first only, Wrong amount is configured on the first only and expected nowhere; Retired item
     * is hidden (never a finding, so never a reason). Another tenant holds an override on its own R1.
     */
    private void reasonFixtures() {
        if (row("darpan.audit.AuditCheck", "checkId", "TSET_OPEN3") != null) return
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            if (row("moqui.basic.EnumerationType", "enumTypeId", "DarpanConclusion") == null) {
                insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            }
            [TSET_C_ALL: "Recorded late", TSET_C_SOME: "Credited later", TSET_C_NONE: "Wrong amount", TSET_C_HIDDEN: "Retired item"]
                    .each { String id, String label ->
                insert("moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
            run("TSET_RS3", "EVALUATE", [[side: "FILE_1", system: "NETSUITE_SUITEQL", key: "tranId"]])
            check("TSET_OPEN3", "open-in-netsuite-3", "TSET_RS3", "R1")
            [[1L, "TSET_C_ALL", "EXPECTED"], [2L, "TSET_C_SOME", "EXPECTED"], [3L, "TSET_C_NONE", null]].each { List r ->
                insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TSET_RS1_SCOPE", sequenceNum: r[0], conclusionEnumId: r[1],
                        outcome: r[2], companyUserGroupId: MINE])
            }
            [[1L, "TSET_C_ALL", "EXPECTED"], [2L, "TSET_C_SOME", null], [3L, "TSET_C_HIDDEN", "HIDE"]].each { List r ->
                insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TSET_RS3_SCOPE", sequenceNum: r[0], conclusionEnumId: r[1],
                        outcome: r[2], companyUserGroupId: MINE])
            }
            insert("darpan.audit.AuditReasonPriority", [reasonPriorityId: "TSET_RP_OTHER", companyUserGroupId: OTHER,
                    statementId: "${OTHER}_R1".toString(), conclusionEnumId: "TSET_C_SOME", priorityEnumId: "AUDP_KNOWN"])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private List<Map> testReasons(Map settings, String code) {
        return ((settings.statements as List<Map>).find { it.code == code }.reasons as List<Map>)
                .findAll { (it.conclusion as String).startsWith("TSET_C_") }
    }

    private List reasonRows(String tenantId, String statementId, String conclusionEnumId) {
        return ec.entity.find("darpan.audit.AuditReasonPriority").condition("companyUserGroupId", tenantId)
                .condition("statementId", statementId).condition("conclusionEnumId", conclusionEnumId).disableAuthz().useCache(false).list()
    }

    @Test
    @Order(71)
    void settingsListStatementPriorityAndReasons() {
        reasonFixtures()
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            row("darpan.audit.AuditStatement", "statementId", "${MINE}_R1".toString()).set("priorityEnumId", "AUDP_P1").update()
            row("darpan.audit.AuditStatement", "statementId", "${MINE}_R2".toString()).set("priorityEnumId", null).update()
            reasonRows(MINE, "${MINE}_R1".toString(), "TSET_C_NONE").each { it.delete() }
            insert("darpan.audit.AuditReasonPriority", [reasonPriorityId: "TSET_RP_NONE", companyUserGroupId: MINE,
                    statementId: "${MINE}_R1".toString(), conclusionEnumId: "TSET_C_NONE", priorityEnumId: "AUDP_P0"])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Map out = facade("get#AuditSettings", [audit: "system-health"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        Map settings = (Map) out.settings
        assertEquals(["P1", "P2"], settings.statements*.priority, "R2 has no level: it reads P2")
        assertEquals([[conclusion: "TSET_C_ALL", label: "Recorded late", priority: null, closes: "all", closesOn: 2, checks: 2],
                      [conclusion: "TSET_C_SOME", label: "Credited later", priority: null, closes: "some", closesOn: 1, checks: 2],
                      [conclusion: "TSET_C_NONE", label: "Wrong amount", priority: "P0", closes: "none", closesOn: 0, checks: 1]],
                testReasons(settings, "R1"), "hidden Retired item is no reason; the other tenant's KNOWN on Credited later is not ours")
        assertEquals([], testReasons(settings, "R2"))
    }

    @Test
    @Order(72)
    void saveSetsAndClearsReasonOverride() {
        reasonFixtures()
        String r1 = "${MINE}_R1".toString(), r2 = "${MINE}_R2".toString()
        Map bad = facade("save#AuditSettings", [audit: "system-health", statements: [[id: r2, priority: "P9"]],
                reasons: [[statement: r1, conclusion: "TSET_C_SOME", priority: "KNOWN"]]])
        assertTrue(bad.hadError as boolean)
        assertTrue((bad.errorText as String).contains("P9 is not a priority"), bad.errorText as String)
        assertEquals([], reasonRows(MINE, r1, "TSET_C_SOME"), "nothing written when any input is wrong")

        Map set = facade("save#AuditSettings", [audit: "system-health", statements: [[id: r2, priority: "P0"]],
                reasons: [[statement: r1, conclusion: "TSET_C_SOME", priority: "KNOWN"]]])
        assertFalse(set.hadError as boolean, set.errorText as String)
        assertEquals("P0", (set.settings as Map).statements.find { it.id == r2 }.priority)
        assertEquals("KNOWN", testReasons(set.settings as Map, "R1").find { it.conclusion == "TSET_C_SOME" }.priority)
        assertEquals("AUDP_P0", row("darpan.audit.AuditStatement", "statementId", r2).priorityEnumId)
        assertEquals(["AUDP_KNOWN"], reasonRows(MINE, r1, "TSET_C_SOME")*.priorityEnumId)

        Map moved = facade("save#AuditSettings", [audit: "system-health", reasons: [[statement: r1, conclusion: "TSET_C_SOME", priority: "P1"]]])
        assertFalse(moved.hadError as boolean, moved.errorText as String)
        assertEquals(["AUDP_P1"], reasonRows(MINE, r1, "TSET_C_SOME")*.priorityEnumId, "one row per reason, its level changed")

        Map cleared = facade("save#AuditSettings", [audit: "system-health", statements: [[id: r2, priority: null]],
                reasons: [[statement: r1, conclusion: "TSET_C_SOME", priority: null]]])
        assertFalse(cleared.hadError as boolean, cleared.errorText as String)
        assertEquals([], reasonRows(MINE, r1, "TSET_C_SOME"), "null deletes the override")
        assertNull(testReasons(cleared.settings as Map, "R1").find { it.conclusion == "TSET_C_SOME" }.priority)
        assertNull(row("darpan.audit.AuditStatement", "statementId", r2).priorityEnumId)
        assertEquals("P2", (cleared.settings as Map).statements.find { it.id == r2 }.priority, "a cleared statement reads P2")
    }

    @Test
    @Order(73)
    void reasonClosingOnEveryCheckCannotTakeALevel() {
        reasonFixtures()
        String r1 = "${MINE}_R1".toString()
        assertTrue(AuditSettingsSupport.reasonClosesEverywhere(ec, MINE, r1, "TSET_C_ALL"))
        assertFalse(AuditSettingsSupport.reasonClosesEverywhere(ec, MINE, r1, "TSET_C_SOME"), "closes on 1 of 2 checks")
        assertFalse(AuditSettingsSupport.reasonClosesEverywhere(ec, MINE, r1, "TSET_C_NONE"))
        assertFalse(AuditSettingsSupport.reasonClosesEverywhere(ec, OTHER, r1, "TSET_C_ALL"), "another tenant does not see our statement")

        Map refused = facade("save#AuditSettings", [audit: "system-health", reasons: [[statement: r1, conclusion: "TSET_C_ALL", priority: "P1"]]])
        assertTrue(refused.hadError as boolean)
        assertTrue((refused.errorText as String).contains("Recorded late closes"), refused.errorText as String)
        assertEquals([], reasonRows(MINE, r1, "TSET_C_ALL"), "no level written")

        Map none = facade("save#AuditSettings", [audit: "system-health", reasons: [[statement: r1, conclusion: "TSET_C_ALL", priority: null]]])
        assertFalse(none.hadError as boolean, "clearing a level that is not there is fine: ${none.errorText}")
    }

    @Test
    @Order(74)
    void saveIgnoresAnotherTenantsStatement() {
        reasonFixtures()
        String theirs = "${OTHER}_R1".toString()
        Map statement = facade("save#AuditSettings", [audit: "system-health", statements: [[id: theirs, priority: "P0"]]])
        assertTrue(statement.hadError as boolean)
        assertNull(row("darpan.audit.AuditStatement", "statementId", theirs).priorityEnumId, "their statement keeps its level")

        Map set = facade("save#AuditSettings", [audit: "system-health", reasons: [[statement: theirs, conclusion: "TSET_C_NONE", priority: "P0"]]])
        assertTrue(set.hadError as boolean)
        assertTrue((set.errorText as String).contains("is not part of audit system-health"), set.errorText as String)
        Map clear = facade("save#AuditSettings", [audit: "system-health", reasons: [[statement: theirs, conclusion: "TSET_C_SOME", priority: null]]])
        assertTrue(clear.hadError as boolean)
        assertEquals([], reasonRows(OTHER, theirs, "TSET_C_NONE"))
        assertEquals([], reasonRows(MINE, theirs, "TSET_C_NONE"))
        assertEquals(["AUDP_KNOWN"], reasonRows(OTHER, theirs, "TSET_C_SOME")*.priorityEnumId, "their override is not cleared")
    }

    // DAR-BE-349. A statement's hints: saved checked and trimmed, listed with the statement, cleared by an empty value; a bad
    // one is refused by name and nothing is written.
    @Test
    @Order(75)
    void saveSetsChecksAndClearsAStatementsHints() {
        String mine = "${MINE}_R1".toString()
        List<Map> hints = [[id: "opp", label: " Has a payment preference ", why: "No OPP, no sync", system: "oms",
                            path: "paymentPreferences.paymentMethodTypeId", op: "NOT_BLANK"],
                           [id: "done", label: "Fulfilled in HotWax", system: "OMS", path: "items.statusId", op: "IN", value: "ITEM_COMPLETED"]]
        List<Map> stored = [[id: "opp", label: "Has a payment preference", why: "No OPP, no sync", system: "OMS",
                             path: "paymentPreferences.paymentMethodTypeId", op: "NOT_BLANK"],
                            [id: "done", label: "Fulfilled in HotWax", system: "OMS", path: "items.statusId", op: "IN", value: ["ITEM_COMPLETED"]]]
        try {
            Map saved = facade("save#AuditSettings", [audit: "system-health", statements: [[id: mine, hints: hints]]])
            assertFalse(saved.hadError as boolean, saved.errorText as String)
            assertEquals(stored, new groovy.json.JsonSlurper().parseText(row("darpan.audit.AuditStatement", "statementId", mine).hintsJson as String))
            Map r1 = ((List<Map>) saved.settings.statements).find { it.id == mine }
            assertEquals(stored, r1.hints, "the settings list them as stored")
            assertEquals([], ((List<Map>) saved.settings.statements).find { it.code == "R2" }.hints, "a statement with none")

            String nameBefore = row("darpan.audit.Audit", "auditId", "${MINE}_SH").auditName
            Map bad = facade("save#AuditSettings", [audit: "system-health", name: "Renamed",
                    statements: [[id: mine, hints: [hints[0] + [op: "EXPLODE"], hints[1] + [id: "opp"]]]]])
            assertTrue(bad.hadError as boolean)
            assertTrue((bad.errorText as String).contains('Statement R1, hint "opp": op EXPLODE is not one of'), bad.errorText as String)
            assertTrue((bad.errorText as String).contains('Statement R1, hint 2: id "opp" is already used by hint 1.'), bad.errorText as String)
            assertEquals(stored, new groovy.json.JsonSlurper().parseText(row("darpan.audit.AuditStatement", "statementId", mine).hintsJson as String),
                    "a refused save writes nothing")
            assertEquals(nameBefore, row("darpan.audit.Audit", "auditId", "${MINE}_SH").auditName, "not even the name")

            Map asText = facade("save#AuditSettings", [audit: "system-health", statements: [[id: mine, hints: groovy.json.JsonOutput.toJson(hints.take(1))]]])
            assertFalse(asText.hadError as boolean, asText.errorText as String)
            assertEquals(stored.take(1), ((List<Map>) asText.settings.statements).find { it.id == mine }.hints, "JSON text saves the same")

            Map other = facade("save#AuditSettings", [audit: "system-health", statements: [[id: mine, text: "${row("darpan.audit.AuditStatement", "statementId", mine).statementText}"]]])
            assertFalse(other.hadError as boolean, other.errorText as String)
            assertEquals(stored.take(1), ((List<Map>) other.settings.statements).find { it.id == mine }.hints, "a save without hints keeps them")

            [null, []].each { Object empty ->
                facade("save#AuditSettings", [audit: "system-health", statements: [[id: mine, hints: hints]]])
                Map cleared = facade("save#AuditSettings", [audit: "system-health", statements: [[id: mine, hints: empty]]])
                assertFalse(cleared.hadError as boolean, cleared.errorText as String)
                assertNull(row("darpan.audit.AuditStatement", "statementId", mine).hintsJson, "${empty} clears")
                assertEquals([], ((List<Map>) cleared.settings.statements).find { it.id == mine }.hints)
            }
        } finally {
            asSystemSet("darpan.audit.AuditStatement", "statementId", mine, [hintsJson: null])
        }
    }

    @Test
    @Order(76)
    void anotherTenantsStatementHintsAreNeitherWrittenNorShown() {
        String theirs = "${OTHER}_R1".toString(), mine = "${MINE}_R1".toString()
        String theirHints = '[{"id":"secret","label":"Their own hint","system":"OMS","path":"statusId","op":"NOT_BLANK"}]'
        try {
            asSystemSet("darpan.audit.AuditStatement", "statementId", theirs, [hintsJson: theirHints])
            Map write = facade("save#AuditSettings", [audit: "system-health", statements: [[id: theirs, hints: []]]])
            assertTrue(write.hadError as boolean)
            assertTrue((write.errorText as String).contains("is not part of audit system-health"), write.errorText as String)
            assertEquals(theirHints, row("darpan.audit.AuditStatement", "statementId", theirs).hintsJson, "their hints stay")

            Map settings = (Map) facade("get#AuditSettings", [audit: "system-health"]).settings
            assertEquals([mine, "${MINE}_R2".toString()], ((List<Map>) settings.statements)*.id.findAll { it in [mine, "${MINE}_R2".toString()] })
            assertFalse(groovy.json.JsonOutput.toJson(settings).contains("secret"), "nothing of the other tenant's hints is read")
            assertTrue(facade("get#AuditSettings", [audit: "other-only"]).hadError as boolean, "their audit is not found")
        } finally {
            asSystemSet("darpan.audit.AuditStatement", "statementId", theirs, [hintsJson: null])
        }
    }

    /**
     * DAR-BE-478 (prod 2026-12-11: RAILS 100435, MALBON 100512, DOLLS_KILL 100116/100117 read every morning for statements
     * turned off). An automation only statements that are off use is paused, on the audit's time and zone; one a statement
     * that is on still uses runs. Turning a statement off or on is enough: no schedule save is needed.
     */
    @Test
    @Order(5)
    void anAutomationOnlyStatementsTurnedOffUseIsPausedAndResumesWithThem() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.Audit", [auditId: "${MINE}_OFF".toString(), companyUserGroupId: MINE, auditCode: "turned-off",
                    auditName: "Turned off", periodEnumId: "AUDP_MONTH", scheduleTime: "05:45", scheduleTimeZone: "America/Chicago",
                    scheduleActive: "Y"])
            ["R1", "R2"].eachWithIndex { String code, int i ->
                insert("darpan.audit.AuditStatement", [statementId: "${MINE}_OFF_${code}".toString(), companyUserGroupId: MINE,
                        auditId: "${MINE}_OFF".toString(), statementCode: code, categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM",
                        sequenceNum: (i + 1) as Long, statementText: "Statement ${code}.".toString()])
            }
            run("TSET_RS3", "EVALUATE", [[side: "FILE_1", system: "NETSUITE_SUITEQL", key: "tranId"]])
            run("TSET_RS4", "EVALUATE", [[side: "FILE_1", system: "NETSUITE_SUITEQL", key: "tranId"]])
            // R1 reads RS3; R2 reads RS4 alone and shares RS3 with R1.
            [["TSET_OFF_A", "TSET_RS3", "R1"], ["TSET_OFF_B", "TSET_RS4", "R2"], ["TSET_OFF_C", "TSET_RS3", "R2"]].each { List<String> c ->
                insert("darpan.audit.AuditCheck", [checkId: c[0], companyUserGroupId: MINE, checkCode: c[0].toLowerCase(),
                        label: c[0], savedRunId: c[1]])
                insert("darpan.audit.AuditStatementCheck", [checkId: c[0], statementId: "${MINE}_OFF_${c[2]}".toString(),
                        companyUserGroupId: MINE, sequenceNum: 1L])
            }
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Map first = facade("save#AuditSettings", [audit: "turned-off", schedule: [active: true]])
        assertFalse(first.hadError as boolean, first.errorText as String)
        String shared = checkRow("TSET_OFF_A").automationId as String, alone = checkRow("TSET_OFF_B").automationId as String
        assertEquals(shared, checkRow("TSET_OFF_C").automationId)
        Closure<List> state = { String id ->
            ["scheduleExpr", "windowTimeZone", "isActive"].collect { row("darpan.reconciliation.ReconciliationAutomation", "automationId", id).get(it) }
        }
        assertEquals(["0 45 5 * * ?", "America/Chicago", "Y"], state(alone), "both statements on: both run")

        Map off = facade("save#AuditSettings", [audit: "turned-off", statements: [[id: "${MINE}_OFF_R2".toString(), active: false]]])
        assertFalse(off.hadError as boolean, off.errorText as String)
        assertEquals(["0 45 5 * * ?", "America/Chicago", "N"], state(alone), "only R2 (off) uses it: paused, on the audit's time")
        assertEquals(["0 45 5 * * ?", "America/Chicago", "Y"], state(shared), "R1 (on) still uses it")
        assertEquals([active: true, time: "05:45", timeZone: "America/Chicago", mixed: false, automations: 2, checksWithoutRun: 0],
                (off.settings as Map).schedule, "a paused automation of a statement that is off is on the audit's schedule")

        Map resaved = facade("save#AuditSettings", [audit: "turned-off", schedule: [active: true, time: "05:45"]])
        assertFalse(resaved.hadError as boolean, resaved.errorText as String)
        assertEquals("N", state(alone)[2], "a schedule save does not wake it")

        Map on = facade("save#AuditSettings", [audit: "turned-off", statements: [[id: "${MINE}_OFF_R2".toString(), active: true]]])
        assertFalse(on.hadError as boolean, on.errorText as String)
        assertEquals(["0 45 5 * * ?", "America/Chicago", "Y"], state(alone), "R2 back on: it runs again")
    }

    // DAR-BE-478 backfill (Aditi 2026-12-11: a migration). A statement switched off before 478 left its automation running
    // until the audit's next save (prod: GORJANA month-close R3's 100110 and 100111 ran every night). OFF_STATEMENT_PAUSE
    // pauses each automation only switched-off statements use, in an audit whose schedule is on, and nothing else.
    @Test
    @Order(6)
    void theBackfillPausesAnAutomationOnlyAStatementSwitchedOffBefore478Uses() {
        String alone = checkRow("TSET_OFF_B").automationId as String, shared = checkRow("TSET_OFF_A").automationId as String
        Closure<List> state = { String id ->
            ["scheduleExpr", "windowTimeZone", "isActive"].collect { row("darpan.reconciliation.ReconciliationAutomation", "automationId", id).get(it) }
        }
        // switched off the old way: the statement row alone, so its automation still runs
        asSystemSet("darpan.audit.AuditStatement", "statementId", "${MINE}_OFF_R2".toString(), [isActive: "N"])
        asSystemSet("darpan.reconciliation.ReconciliationAutomation", "automationId", alone, [scheduleExpr: "0 0 9 * * ?"])
        assertEquals(["0 0 9 * * ?", "America/Chicago", "Y"], state(alone))

        Map dry = call(BACKFILL, [dryRun: true])
        assertFalse(dry.hadError as boolean, dry.errorText as String)
        String words = (dry.messages as List).join(" ")
        assertTrue(words.contains("Would pause") && words.contains("${MINE} turned-off 1".toString()), words)
        assertEquals("Y", state(alone)[2], "a dry run writes nothing")

        Map real = call(BACKFILL, [:])
        assertFalse(real.hadError as boolean, real.errorText as String)
        assertTrue((real.messages as List).join(" ").contains("${MINE} turned-off 1".toString()), real.messages as String)
        assertEquals(["0 45 5 * * ?", "America/Chicago", "N"], state(alone), "paused, on the audit's time and zone")
        assertEquals(["0 45 5 * * ?", "America/Chicago", "Y"], state(shared), "R1 (on) still uses it: untouched")
        assertEquals(false, (facade("get#AuditSettings", [audit: "turned-off"]).settings as Map).schedule.mixed)

        Map again = call(BACKFILL, [:])
        assertFalse(again.hadError as boolean, again.errorText as String)
        assertEquals(0, again.rowsUpdated as Integer, "a second run changes nothing")
        assertFalse((again.messages as List).join(" ").contains("${MINE} turned-off".toString()), again.messages as String)

        String seed = new File(ReconciliationSmokeTestSupport.resolveBackendRoot().toFile(),
                "runtime/component/darpan/data/MigrationRegistrySeedData.xml").text
        int at = seed.indexOf('migrationId="OFF_STATEMENT_PAUSE"')
        assertTrue(at >= 0, "registered as OFF_STATEMENT_PAUSE")
        String registered = seed.substring(at, seed.indexOf('/>', at))
        assertTrue(registered.contains('serviceName="' + BACKFILL + '"') && registered.contains('enabled="N"')
                && registered.contains('supportsDryRun="Y"'), registered)
    }

    private void asSystemSet(String entityName, String pkField, String pk, Map fields) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find(entityName).condition(pkField, pk).one().setAll(fields).update()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private Map call(String service, Map params) {
        Map out = ec.service.sync().name(service).parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }

    private Map facade(String verbNoun, Map params = [:]) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }

    private void statement(String code, Long seq, String text) {
        [MINE, OTHER].each { String t ->
            insert("darpan.audit.AuditStatement", [statementId: "${t}_${code}".toString(), companyUserGroupId: t, auditId: "${t}_SH".toString(),
                    statementCode: code, categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: seq, statementText: text])
        }
    }

    private void run(String ruleSetId, String mode, List<Map> sides) {
        insert("darpan.rule.RuleSet", [ruleSetId: ruleSetId, ruleSetName: "${ruleSetId} run".toString(), version: "1.0", companyUserGroupId: MINE])
        insert("darpan.rule.RuleSetCompareScope", [compareScopeId: "${ruleSetId}_SCOPE".toString(), ruleSetId: ruleSetId,
                scopeMode: mode, objectType: "ORDER", companyUserGroupId: MINE])
        sides.each { Map s ->
            insert("darpan.rule.RuleSetCompareSource", [compareScopeId: "${ruleSetId}_SCOPE".toString(), fileSide: s.side,
                    systemEnumId: s.system, sourceTypeEnumId: "AUT_SRC_API", fileTypeEnumId: "DftJson",
                    recordRootExpression: "records", primaryIdExpression: s.key, sourceConfigId: "cfg", companyUserGroupId: MINE,
                    systemMessageRemoteId: s.remote])
        }
    }

    // DAR-BE-373 part (c) (gorjana 2026-11-26: R7 alone had to read November once): a play of named checks runs only
    // their automations, and a check the audit does not have refuses the play before anything is made or read.
    @Test
    @Order(75)
    void aPlayOfNamedChecksRunsOnlyTheirAutomations() {
        List<Runnable> started = Collections.synchronizedList([] as List<Runnable>)
        RunAdmission admission = new RunAdmission(8, 8, 85, { -> null }, { Runnable r -> started << r } as Executor)
        AutomationScheduler.setRunAdmission(admission)
        AutomationExecutionSupport.setSourceExtractor({ runEc, automation, source, window, params ->
            throw new IllegalStateException("probe: stop before reading")
        })
        try {
            String today = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles")).toString()
            Map unknown = facade("run#Audit", [audit: "system-health", fromDate: today, thruDate: today,
                                               checks: ["open-in-netsuite", "no-such-check"]])
            assertTrue(unknown.hadError as boolean, "a check the audit does not have refuses the play")
            assertTrue((unknown.errorText as String).contains("no check no-such-check"), unknown.errorText as String)
            assertEquals(0, started.size(), "nothing runs for a refused play")

            Map one = facade("run#Audit", [audit: "system-health", fromDate: today, thruDate: today, checks: ["open-in-netsuite"]])
            assertFalse(one.hadError as boolean, one.errorText as String)
            assertEquals(["TSET_RS1"], one.runs*.savedRunId, "only the named check's automation runs")
            assertEquals(1, started.size())

            // Two checks on one run: their automation runs once.
            Map shared = facade("run#Audit", [audit: "system-health", fromDate: today, thruDate: today,
                                              checks: ["paid-without-opp", "paid-without-opp-2"]])
            assertFalse(shared.hadError as boolean, shared.errorText as String)
            assertEquals(["TSET_RS2"], shared.runs*.savedRunId)
            new ArrayList<Runnable>(started).each { runOnItsOwnThread(it) }
        } finally {
            AutomationScheduler.setRunAdmission(null)
            AutomationExecutionSupport.resetExecutionHooks()
        }
    }

    private void check(String checkId, String code, String ruleSetId, String statementCode) {
        insert("darpan.audit.AuditCheck", [checkId: checkId, companyUserGroupId: MINE, checkCode: code, label: code,
                savedRunId: ruleSetId])
        insert("darpan.audit.AuditStatementCheck", [checkId: checkId, statementId: "${MINE}_${statementCode}".toString(),
                companyUserGroupId: MINE, sequenceNum: 1L])
    }

    private Map checkRow(String checkId) { row("darpan.audit.AuditCheck", "checkId", checkId).getMap() }

    private def row(String entity, String field, Object value) {
        return ec.entity.find(entity).condition(field, value).disableAuthz().useCache(false).one()
    }

    private List sources(Object automationId) {
        return ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource").condition("automationId", automationId)
                .orderBy("fileSide").disableAuthz().useCache(false).list()
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, entityName, fields)
    }
}
