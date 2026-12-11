package darpan.audit

import darpan.reconciliation.core.ReconciliationServices

import darpan.reconciliation.automation.AutomationNoDataJudge
import darpan.reconciliation.support.SharedMoqui
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonOutput
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext
import reconciliation.rule.FieldComparisonRuleLogicGenerator

import java.nio.file.Path
import java.sql.Connection
import java.sql.Statement
import org.moqui.entity.EntityCondition

import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-092 — the scheduled side of an audit run, against the real ledger services: the audit's windows replace the
 * automation's own, and after each window the check's health, findings and closings are written, in that order.
 * A hand-written diff document and key files stand in for the Spark compare, which RuleSetCompareScopeServiceSmokeTests
 * covers (both sides' keys out).
 *
 * The check tests R4 (rows missing in NetSuite) and R8 (rows missing in the OMS); a row whose cause is expected breaks neither.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditAutomationSmokeTests {

    private static final String TENANT = "TAUTO"
    private static final String AUDIT = "TAUTO_AUDIT"
    private static final String CHECK = "TAUTO_CHECK"
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")

    private ExecutionContext ec
    private File dir
    private final Map automation = [automationId: "TAUTO_AUTO", companyUserGroupId: TENANT, windowTimeZone: "America/Los_Angeles"]
    private final Map omsSource = [systemEnumId: "OMS_RETURNS_GQL", fileSide: "FILE_1"]
    private final Map nsSource = [systemEnumId: "NETSUITE_SUITEQL", fileSide: "FILE_2"]

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-automation")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml")
        insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
        insert("moqui.basic.Enumeration", [enumId: "CONC_X", enumTypeId: "DarpanConclusion", enumCode: "CONC_X", description: "X"])
        insert("moqui.security.UserGroup", [userGroupId: TENANT, description: "Tauto"])
        insert("darpan.audit.Audit", [auditId: AUDIT, companyUserGroupId: TENANT, auditCode: "month-close", auditName: "Month close",
                periodEnumId: "AUDP_MONTH"])
        insert("darpan.audit.Audit", [auditId: "TAUTO_AUDIT2", companyUserGroupId: TENANT, auditCode: "other", auditName: "Other",
                periodEnumId: "AUDP_MONTH"])
        statement("TAUTO_R4", AUDIT, "R4")
        statement("TAUTO_R8", AUDIT, "R8")
        statement("TAUTO_O1", "TAUTO_AUDIT2", "O1")
        // The automation row itself is AutomationExecution*Tests' concern; here only its id links the check, so the
        // foreign key is held off for this one insert.
        Connection connection = ec.entity.getConnection(ec.entity.getEntityGroupName("darpan.audit.AuditCheck"))
        try {
            Statement statement = connection.createStatement()
            statement.execute("SET REFERENTIAL_INTEGRITY FALSE")
            try {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.audit.AuditCheck", [checkId: CHECK, companyUserGroupId: TENANT,
                        checkCode: "returns-vs-credit-memos", label: "returns vs memos", automationId: "TAUTO_AUTO",
                        file1RecordType: "return", file2RecordType: "creditMemo", headlineTemplate: "Return {recordKey}: {note}"])
            } finally {
                statement.execute("SET REFERENTIAL_INTEGRITY TRUE")
                statement.close()
            }
        } finally {
            connection.close()
        }
        insert("darpan.audit.AuditStatementCheck", [checkId: CHECK, statementId: "TAUTO_R4", companyUserGroupId: TENANT,
                sequenceNum: 1L, diffTypes: "MISSING_IN_FILE_2"])
        insert("darpan.audit.AuditStatementCheck", [checkId: CHECK, statementId: "TAUTO_R8", companyUserGroupId: TENANT,
                sequenceNum: 2L, diffTypes: "MISSING_IN_FILE_1"])
        dir = File.createTempDir("audit-automation-", "")
    }

    @AfterAll
    void cleanup() {
        AuditAutomationSupport.resetForTests()
        AuditHandOffSupport.resetForTests()
        dir?.deleteDir()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    @Test
    void theAutomationReadsTheAuditsWindowsInItsZone() {
        List<Map> checks = AuditAutomationSupport.checksFor(ec, automation)
        assertEquals([CHECK], checks*.checkId)
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, checks)
        assertEquals(AUDIT, audit.auditId)

        List<Map> windows = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-14", "06:00:00"))
        assertEquals(1, windows.size())
        assertEquals([at("2026-10-01", "00:00:00"), at("2026-10-14", "00:00:00"), "2026-10", Date.valueOf("2026-10-13")],
                [windows[0].childWindowStartDate, windows[0].childWindowEndDate, windows[0].auditPeriod, windows[0].auditReportDate],
                "DAR-BE-438: the 14th's run reads the 1st to the end of the 13th, in Los Angeles, and reports the 13th")
    }

    // DAR-BE-444 (c), gorjana R1 2026-12-02: a re-check fired on Dec 2 before PT midnight reported Nov 30 and its closes
    // landed backdated (a FIXED event, the finding still open). A verify of one period records under the day it is given,
    // in that period's window, whenever it fires; without one it reports as a morning would.
    @Test
    void aVerifyRecordsUnderTheDayItIsGivenNotTheDayBeforeItsFire() {
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, AuditAutomationSupport.checksFor(ec, automation))
        List<Map> pinned = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-11-03", "09:00:00"),
                [auditVerifyKeys: ["K1"], auditVerifyReportDate: Date.valueOf("2026-10-31"), auditVerifyPeriod: "2026-10"])
        assertEquals([["2026-10", Date.valueOf("2026-10-31"), at("2026-10-01", "00:00:00"), at("2026-11-01", "00:00:00"), ["K1"]]],
                pinned.collect { [it.auditPeriod, it.auditReportDate, it.childWindowStartDate, it.childWindowEndDate, it.auditVerifyKeys] })
        List<Map> morning = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-11-03", "09:00:00"), [auditVerifyKeys: ["K1"]])
        assertEquals([Date.valueOf("2026-11-02")], morning*.auditReportDate, "no day given: the day before the fire")
    }

    // DAR-BE-476 (Malbon, DAR-CLIENT-017): an audit that re-checks its ended periods adds to the morning, after the morning's
    // own window, a keyed re-check of each earlier period's open findings, recorded under the period's last report day so
    // the ledger takes it months later. A period no check of the automation recorded in has nothing to record under.
    @Test
    void aMorningReChecksEachEndedPeriodsOpenFindingsByKeyWhenTheAuditSaysSo() {
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, AuditAutomationSupport.checksFor(ec, automation))
        insert("darpan.audit.AuditCheckRun", [checkRunId: "TAUTO_EP_RUN", companyUserGroupId: TENANT, checkId: CHECK,
                reportDate: Date.valueOf("2026-05-30"), period: "2026-05", windowFromDate: Date.valueOf("2026-05-01"),
                windowThruDate: Date.valueOf("2026-05-30"), statusEnumId: "AUDCS_RAN", runStamp: at("2026-05-31", "01:45:00")])
        ["EP1": ["2026-05", "AUDFS_OPEN"], "EP2": ["2026-05", "AUDFS_FIXED"], "EP3": ["2026-04", "AUDFS_OPEN"]].each { String key, List v ->
            insert("darpan.audit.AuditFinding", [findingId: "TAUTO_${key}".toString(), companyUserGroupId: TENANT, statementId: "TAUTO_R4",
                    checkId: CHECK, recordKey: key, period: v[0], stateEnumId: v[1], headline: key,
                    firstFoundDate: Date.valueOf("2026-04-20"), lastSeenDate: Date.valueOf("2026-05-30")])
        }
        try {
            Timestamp fire = at("2026-06-14", "01:45:00")
            List<Map> off = AuditAutomationSupport.resolveWindows(ec, automation, audit, fire)
            assertEquals(["2026-06"], off*.auditPeriod, "off by default: the morning's own period only")

            List<Map> on = AuditAutomationSupport.resolveWindows(ec, automation, audit + [recheckEndedPeriods: "Y"], fire)
            assertEquals([["2026-06", null], ["2026-05", ["EP1"]]], on.findAll { it.auditPeriod in ["2026-06", "2026-05"] }
                    .collect { [it.auditPeriod, it.auditVerifyKeys] }, "the morning first, then May's open finding by key; fixed ones stay closed")
            Map may = on.find { it.auditPeriod == "2026-05" }
            assertEquals([Date.valueOf("2026-05-30"), at("2026-05-01", "00:00:00"), at("2026-05-31", "00:00:00"), 2],
                    [may.auditReportDate, may.childWindowStartDate, may.childWindowEndDate, may.sequenceNum],
                    "recorded under May's last report day, May read to that day (as Re-check all reads it)")
            assertFalse(on.any { it.auditPeriod == "2026-04" }, "April has no check run to record under")
            assertEquals("2026-06", AuditAutomationSupport.namingWindow(on).auditPeriod, "the morning names the run")
            assertEquals(["2026-06"], AuditAutomationSupport.resolveWindows(ec, automation, audit + [recheckEndedPeriods: "Y"], fire,
                    [replayFromExecutionId: "X1"])*.auditPeriod, "a retry from the last read re-reads nothing")
        } finally {
            ec.entity.find("darpan.audit.AuditFinding").condition("findingId", EntityCondition.IN, ["TAUTO_EP1", "TAUTO_EP2", "TAUTO_EP3"]).deleteAll()
            ec.entity.find("darpan.audit.AuditCheckRun").condition("checkRunId", "TAUTO_EP_RUN").deleteAll()
        }
    }

    // DAR-BE-438 (RAILS 2026-12-01): the 1st's run closes the month just ended. It used to read the new month's first hours
    // and leave the old month's last day after the previous run unread.
    @Test
    void theFirstsRunReadsTheWholeMonthJustEnded() {
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, AuditAutomationSupport.checksFor(ec, automation))
        List<Map> windows = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-11-01", "01:45:00"))
        assertEquals([["2026-10", at("2026-10-01", "00:00:00"), at("2026-11-01", "00:00:00"), Date.valueOf("2026-10-31")]],
                windows.collect { [it.auditPeriod, it.childWindowStartDate, it.childWindowEndDate, it.auditReportDate] })
        List<Map> second = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-11-02", "01:45:00"))
        assertEquals([["2026-11", at("2026-11-01", "00:00:00"), at("2026-11-02", "00:00:00"), Date.valueOf("2026-11-01")]],
                second.collect { [it.auditPeriod, it.childWindowStartDate, it.childWindowEndDate, it.auditReportDate] },
                "the 2nd's run opens the new month with its whole first day")
    }

    // DAR-UI-063: play runs the days a person picks, not the period to date. Each period's days are their own window,
    // dated as picked, reported on the run's own morning. DAR-BE-178: the period just ended can still be played (SM on
    // Nov 2 plays October); one before it is refused up front.
    @Test
    void picksDaysAreSplitByPeriodAndKeepTheirOwnDates() {
        List<Map> checks = AuditAutomationSupport.checksFor(ec, automation)
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, checks)
        Map explicit = [auditWindowFromDate: Date.valueOf("2026-10-10"), auditWindowThruDate: Date.valueOf("2026-10-14")]
        List<Map> windows = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "16:00:00"), explicit)
        assertEquals(1, windows.size())
        assertEquals([at("2026-10-10", "00:00:00"), at("2026-10-15", "00:00:00"), "2026-10", Date.valueOf("2026-10-22"),
                      Date.valueOf("2026-10-10"), Date.valueOf("2026-10-14")],
                [windows[0].childWindowStartDate, windows[0].childWindowEndDate, windows[0].auditPeriod, windows[0].auditReportDate,
                 windows[0].auditWindowFromDate, windows[0].auditWindowThruDate])

        List<Map> crossing = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "16:00:00"),
                [auditWindowFromDate: Date.valueOf("2026-09-28"), auditWindowThruDate: Date.valueOf("2026-10-02")])
        assertEquals([[1, "2026-09", at("2026-09-28", "00:00:00"), at("2026-10-01", "00:00:00"), Date.valueOf("2026-09-28"), Date.valueOf("2026-09-30")],
                      [2, "2026-10", at("2026-10-01", "00:00:00"), at("2026-10-03", "00:00:00"), Date.valueOf("2026-10-01"), Date.valueOf("2026-10-02")]],
                crossing.collect { [it.sequenceNum, it.auditPeriod, it.childWindowStartDate, it.childWindowEndDate, it.auditWindowFromDate, it.auditWindowThruDate] },
                "days across two periods are one window per period, each recorded under its own")

        List<Map> lastMonth = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-11-02", "01:00:00"),
                [auditWindowFromDate: Date.valueOf("2026-10-01"), auditWindowThruDate: Date.valueOf("2026-10-31")])
        assertEquals([["2026-10", at("2026-10-01", "00:00:00"), at("2026-11-01", "00:00:00"), Date.valueOf("2026-11-02")]],
                lastMonth.collect { [it.auditPeriod, it.childWindowStartDate, it.childWindowEndDate, it.auditReportDate] },
                "on Nov 2 the whole of October plays, reported on Nov 2")

        IllegalStateException ended = assertThrows(IllegalStateException) {
            AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "16:00:00"),
                    [auditWindowFromDate: Date.valueOf("2026-08-30"), auditWindowThruDate: Date.valueOf("2026-09-02")])
        }
        assertTrue(ended.message.contains("2026-08") && ended.message.contains("2026-09-01"), ended.message)
        assertThrows(IllegalArgumentException) {
            AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "16:00:00"),
                    [auditWindowFromDate: Date.valueOf("2026-10-14"), auditWindowThruDate: Date.valueOf("2026-10-23")])
        }
    }

    // DAR-BE-145: Dolls Kill went live 2026-10-20 21:05:23 Pacific; its October audit must not read October 1-20.
    @Test
    void nothingBeforeTheTenantsGoLiveIsRead() {
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, AuditAutomationSupport.checksFor(ec, automation))
        Timestamp goLive = at("2026-10-20", "21:05:23")
        insert("darpan.auth.TenantSetting", [companyUserGroupId: TENANT, timeZone: "America/Los_Angeles", goLiveDate: goLive])
        try {
            List<Map> morning = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "06:00:00"))
            assertEquals([goLive, goLive, at("2026-10-22", "00:00:00")],
                    [morning[0].windowStartDate, morning[0].childWindowStartDate, morning[0].childWindowEndDate],
                    "the morning's window starts at go-live, not on the 1st")
            assertEquals([], AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-14", "06:00:00")),
                    "a morning before go-live reads nothing")

            List<Map> played = AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "16:00:00"),
                    [auditWindowFromDate: Date.valueOf("2026-10-18"), auditWindowThruDate: Date.valueOf("2026-10-21")])
            assertEquals([goLive, goLive, at("2026-10-22", "00:00:00")],
                    [played[0].windowStartDate, played[0].childWindowStartDate, played[0].childWindowEndDate])
            IllegalStateException before = assertThrows(IllegalStateException) {
                AuditAutomationSupport.resolveWindows(ec, automation, audit, at("2026-10-22", "16:00:00"),
                        [auditWindowFromDate: Date.valueOf("2026-10-10"), auditWindowThruDate: Date.valueOf("2026-10-14")])
            }
            assertTrue(before.message.contains("2026-10-20"), before.message)

            assertEquals("2026-10-20", AuditPlay.playableFrom(ec, TENANT, audit, LocalDate.of(2026, 10, 22), LA))
            assertEquals("2026-10-20", AuditPlay.playableFrom(ec, TENANT, audit, LocalDate.of(2026, 11, 2), LA),
                    "DAR-BE-178: the month just ended is playable, but never before go-live")
        } finally {
            ec.entity.find("darpan.auth.TenantSetting").condition("companyUserGroupId", TENANT).deleteAll()
        }
        assertEquals("2026-10-01", AuditPlay.playableFrom(ec, TENANT, audit, LocalDate.of(2026, 11, 2), LA),
                "DAR-BE-178: on Nov 2 a monthly audit plays from October 1")
    }

    // DAR-BE-332: prod Gorjana's R9 bundle took R3's memo-amount check off its statement on purpose (2026-11-04) and left it
    // on its automation; every run after recorded nothing and logged "tests no statement". A check off every statement is retired.
    @Test
    void aCheckOnNoStatementIsNotRun() {
        Connection connection = ec.entity.getConnection(ec.entity.getEntityGroupName("darpan.audit.AuditCheck"))
        try {
            Statement statement = connection.createStatement()
            statement.execute("SET REFERENTIAL_INTEGRITY FALSE")
            try {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.audit.AuditCheck", [checkId: "TAUTO_RETIRED",
                        companyUserGroupId: TENANT, checkCode: "retired", label: "retired", automationId: "TAUTO_AUTO"])
            } finally {
                statement.execute("SET REFERENTIAL_INTEGRITY TRUE")
                statement.close()
            }
        } finally {
            connection.close()
        }
        try {
            assertEquals([CHECK], AuditAutomationSupport.checksFor(ec, automation)*.checkId)
        } finally {
            ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAUTO_RETIRED").disableAuthz().deleteAll()
        }
    }

    @Test
    void aCheckReportingToTwoAuditsIsAConfigError() {
        // A check whose statements belong to two audits (or none) cannot pick its windows.
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_SPLIT", companyUserGroupId: TENANT, checkCode: "split", label: "split"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_SPLIT", statementId: "TAUTO_R4", companyUserGroupId: TENANT])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_SPLIT", statementId: "TAUTO_O1", companyUserGroupId: TENANT])
        IllegalStateException split = assertThrows(IllegalStateException) {
            AuditAutomationSupport.auditFor(ec, TENANT, [[checkId: "TAUTO_SPLIT", checkCode: "split"]])
        }
        assertTrue(split.message.contains("report to 2 audits"), split.message)
    }

    @Test
    void aWindowWritesHealthThenFindingsThenClosings() {
        // Oct 7: A1 is missing in NetSuite (R4); B1 is missing in the OMS with CONC_X (R8); B2's cause is expected (DAR-BE-196).
        // DAR-BE-198 (b): B3 is Unexplained and claims expected without its run saying so, so it counts (DAR-BE-196); B4's run
        // marks its Unexplained expected (gorjana R6), so it breaks nothing.
        Map day1 = window("2026-10-07", ["A1", "B1", "B2", "B3", "B4"], ["B1", "B2", "B3", "B4", "C1"])
        Map b3 = row("MISSING_IN_FILE_1", "B3", "missing in HotWax", "UNEXPLAINED", true)
        Map b4 = row("MISSING_IN_FILE_1", "B4", "missing in HotWax", "UNEXPLAINED", true)
        ((Map) b4.conclusion).unexplainedExpected = true
        AuditAutomationSupport.recordWindow(ec, automation, checks(), day1, omsSource, nsSource,
                [recordCount: 5, fileLocation: "x"], [recordCount: 5, fileLocation: "y"],
                [diffLocation: diff("d1", [row("MISSING_IN_FILE_2", "A1", "missing in NetSuite"),
                                           withChecks(row("MISSING_IN_FILE_1", "B1", "missing in HotWax", "CONC_X")),
                                           row("MISSING_IN_FILE_1", "B2", "missing in HotWax", "CONC_OTHER", true), b3, b4])], null)
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Map run = checkRun("2026-10-07")
        assertEquals(["AUDCS_RAN", "2026-10", Date.valueOf("2026-10-01"), Date.valueOf("2026-10-07")],
                [run.statusEnumId, run.period, run.windowFromDate, run.windowThruDate])
        assertEquals([["OMS", "OMS_RETURNS_GQL", "AUDSR_COMPLETE", 5L], ["NETSUITE", "NETSUITE_SUITEQL", "AUDSR_COMPLETE", 5L]],
                reads(run.checkRunId as String).collect { [it.systemEnumId, it.endpointEnumId, it.statusEnumId, it.recordCount as Long] })
        Map a1 = finding("A1")
        assertEquals(["TAUTO_R4", "Return A1: missing in NetSuite", "2026-10"], [a1.statementId, a1.headline, a1.period])
        assertEquals([["OMS", "return", "A1"]], records(a1.findingId as String).collect { [it.systemEnumId, it.recordType, it.recordId] },
                "missing in NetSuite: the record is the OMS return")
        Map b1 = finding("B1")
        assertEquals(["TAUTO_R8", "CONC_X"], [b1.statementId, b1.conclusionEnumId])
        assertEquals([["NETSUITE", "creditMemo", "B1"]], records(b1.findingId as String).collect { [it.systemEnumId, it.recordType, it.recordId] })
        assertEquals(0L, count("B2"), "an expected cause breaks nothing")
        assertEquals(1L, count("B3"), "Unexplained counts unless its run says it is expected")
        assertEquals(0L, count("B4"), "a run whose Unexplained is expected breaks nothing with it")
        // The conclusion's checks are the finding's evidence, each with the value it read (R4: the memo's unapplied amount).
        assertEquals([["The credit memo is open", "Y", "Credit Memo : Open"], ["More than \$5 unapplied", "Y", "6.19"]],
                ec.entity.find("darpan.audit.AuditFindingCondition").condition("findingId", b1.findingId).orderBy("sequenceNum")
                        .disableAuthz().list().collect { [it.label, it.passed, it.checkValue] })

        // Oct 8: A1 is gone from the diff but both sides still held it (examined), so it closes; B1 is still reported.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-08", ["A1", "B1"], ["A1", "B1"]), omsSource, nsSource,
                [recordCount: 2], [recordCount: 2],
                [diffLocation: diff("d2", [row("MISSING_IN_FILE_1", "B1", "missing in HotWax", "CONC_X")])], null)
        assertEquals("AUDFS_FIXED", finding("A1").stateEnumId, "examined and no longer reported")
        assertEquals(["AUDFS_OPEN", 2L], [finding("B1").stateEnumId, finding("B1").timesSeen as Long])
    }

    // DAR-BE-444 (d). A row a "not mine" node hands to another check is no finding of this one, but it is kept as the finding
    // it would be (the statement that counts the row, Unexplained: no cause held), with the owner's key (the first field), so
    // the row stays with this check when the owner never examines it.
    @Test
    void aHandedOffRowIsKeptAsTheFindingItWouldBe() {
        String key = "H1\u001F2"
        Map handed = row("MISSING_IN_FILE_2", key, "missing in NetSuite", "CONC_X", true)
        ((Map) handed.conclusion).owner = "approved-orders"
        List<Map> handOffs = []
        List<Map> findings = AuditAutomationSupport.findingsFrom(ec, TENANT, checks()[0], new File(diff("handoff", [handed,
                row("MISSING_IN_FILE_2", "H2", "missing in NetSuite")])), omsSource, nsSource, [:], null, null, null, null, handOffs)
        assertEquals(["H2"], findings*.recordKey, "the handed row is not this check's finding")
        assertEquals([["approved-orders", "H1", "R4", key, AuditAutomationSupport.conclusionEnumId(ec, "UNEXPLAINED")]], handOffs.collect {
            [it.ownerCheckCode, it.ownerKey, it.finding.statementCode, it.finding.recordKey, it.finding.conclusionEnumId] })
    }

    // DAR-BE-444 (d). Only the check that finally reports a row speaks about it, and a hand-off never loses one. TAUTO_CHECK's
    // tree hands order lines to owner-check (gorjana R1 -> R7); the owner covers what it examines, reads the rest by key, and
    // what it cannot examine even then stays TAUTO_CHECK's finding.
    @Test
    void aHandedRowIsTheOwnersToReportAndStaysHereWhenTheOwnerCannotSeeIt() {
        Map ownerAutomation = [automationId: "TAUTO_OWNER_AUTO", companyUserGroupId: TENANT, windowTimeZone: "America/Los_Angeles"]
        Connection connection = ec.entity.getConnection(ec.entity.getEntityGroupName("darpan.audit.AuditCheck"))
        try {
            Statement statement = connection.createStatement()
            statement.execute("SET REFERENTIAL_INTEGRITY FALSE")
            try {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.audit.AuditCheck", [checkId: "TAUTO_OWNER", companyUserGroupId: TENANT,
                        checkCode: "owner-check", label: "orders vs NetSuite", automationId: "TAUTO_OWNER_AUTO", file1RecordType: "order",
                        file2RecordType: "salesOrder", headlineTemplate: "Order {recordKey}: {note}"])
            } finally {
                statement.execute("SET REFERENTIAL_INTEGRITY TRUE")
                statement.close()
            }
        } finally {
            connection.close()
        }
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_OWNER", statementId: "TAUTO_R4", companyUserGroupId: TENANT,
                sequenceNum: 3L, diffTypes: "MISSING_IN_FILE_2"])
        List<Map> asked = []
        AuditHandOffSupport.submit = { def c, Map params, String tenantId -> asked << params; [submitted: true] }
        try {
            String sep = "\u001F"
            Closure<Map> handedRow = { String key, String owner ->
                Map r = row("MISSING_IN_FILE_2", key, "missing in NetSuite", "CONC_X", true)
                ((Map) r.conclusion).owner = owner
                r
            }
            Closure<Map> state = { String key, String day ->
                ec.entity.find("darpan.audit.AuditHandOff").condition("recordKey", key).condition("reportDate", Date.valueOf(day))
                        .useCache(false).one()?.stateCode
            }
            Closure recordHere = { String day, List<Map> rows, List<String> keys ->
                AuditAutomationSupport.recordWindow(ec, automation, checks(), window(day, keys, []), omsSource, nsSource,
                        [recordCount: keys.size()], [recordCount: 0], [diffLocation: diff("ho-${day}-${keys.size()}", rows)], null)
            }
            Closure recordOwner = { String day, List<String> keys, List<String> verifyKeys ->
                Map w = window(day, keys, keys) + (verifyKeys ? [auditVerifyKeys: verifyKeys] : [:])
                AuditAutomationSupport.recordWindow(ec, ownerAutomation, AuditAutomationSupport.checksFor(ec, ownerAutomation), w,
                        omsSource, nsSource, [recordCount: keys.size()], [recordCount: keys.size()],
                        [diffLocation: diff("ho-owner-${day}-${verifyKeys ? 'v' : 'm'}", [])], null)
            }

            // Jul 10: this check records first. HO1 and HO2 wait for the owner; neither is a finding here.
            recordHere("2026-07-10", [handedRow("HO1${sep}1", "owner-check"), handedRow("HO2${sep}1", "owner-check")],
                    ["HO1${sep}1".toString(), "HO2${sep}1".toString()])
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertEquals([0L, 0L], [count("HO1${sep}1"), count("HO2${sep}1")])
            assertEquals(["PENDING", "PENDING"], [state("HO1${sep}1", "2026-07-10"), state("HO2${sep}1", "2026-07-10")])
            // The owner's morning held HO1 only: HO1 is its to report; HO2 it reads by key, reporting under Jul 10.
            recordOwner("2026-07-10", ["HO1"], null)
            assertEquals(["COVERED", "ASKED"], [state("HO1${sep}1", "2026-07-10"), state("HO2${sep}1", "2026-07-10")])
            // Fired on Jul 11 in the owner automation's zone (no automation row here, so UTC): a verify reports the day before.
            assertEquals([["TAUTO_OWNER_AUTO", ["HO2"], "2026-07-11"]], asked.collect {
                [it.automationId, it.auditVerifyKeys, (it.scheduledFireTime as Timestamp).toInstant().atZone(ZoneId.of("UTC")).toLocalDate().toString()] })
            // Even by key the owner cannot examine HO2 (its read sets such orders aside): HO2 stays this check's finding.
            recordOwner("2026-07-10", [], ["HO2"])
            assertEquals("KEPT", state("HO2${sep}1", "2026-07-10"))
            Map ho2 = finding("HO2${sep}1")
            assertEquals(["TAUTO_R4", "AUDFS_OPEN", AuditAutomationSupport.conclusionEnumId(ec, "UNEXPLAINED")],
                    [ho2.statementId, ho2.stateEnumId, ho2.conclusionEnumId])
            assertEquals(0L, count("HO1${sep}1"), "the owner reports HO1; this check never speaks about it")

            // Jul 11: the owner records first and now holds HO2; this check hands HO2 again (left out of its close, so its
            // kept finding does not flap) and HO3, which the owner is asked about by key, and HO4, whose owner does not exist.
            asked.clear()
            recordOwner("2026-07-11", ["HO2"], null)
            recordHere("2026-07-11", [handedRow("HO2${sep}1", "owner-check"), handedRow("HO3${sep}1", "owner-check"),
                                      handedRow("HO4${sep}1", "no-such-check")],
                    ["HO2${sep}1".toString(), "HO3${sep}1".toString(), "HO4${sep}1".toString()])
            assertEquals("AUDFS_OPEN", finding("HO2${sep}1").stateEnumId, "held while the owner judges it")
            assertEquals(["KEPT", "AUDFS_OPEN"], [state("HO4${sep}1", "2026-07-11"), finding("HO4${sep}1").stateEnumId],
                    "a hand-off to no check is kept at once")
            assertEquals([["HO2", "HO3"]], asked*.auditVerifyKeys, "the owner already recorded Jul 11, so it reads them by key")
            recordOwner("2026-07-11", ["HO2", "HO3"], ["HO2", "HO3"])
            assertEquals(["COVERED", "COVERED"], [state("HO2${sep}1", "2026-07-11"), state("HO3${sep}1", "2026-07-11")])
            assertEquals("AUDFS_FIXED", finding("HO2${sep}1").stateEnumId, "the owner reports it now: the kept finding closes")
            assertEquals(0L, count("HO3${sep}1"))
        } finally {
            AuditHandOffSupport.resetForTests()
        }
    }

    // DAR-UI-072. The run keeps the automation execution that read it, so the audit can hand out what each system's read wrote.
    @Test
    void aCheckRunKeepsTheAutomationExecutionThatReadIt() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-20", [], []), omsSource, nsSource,
                [recordCount: 0], [recordCount: 0], null, null, "TAUTO_EX1")
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals("TAUTO_EX1", checkRun("2026-10-20").automationExecutionId)
    }

    // DAR-BE-123. A verify reads one finding's record; it closes or keeps the finding but writes no check run.
    @Test
    void aVerifyClosesItsFindingAndWritesNoCheckRun() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-15", ["V1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("v1", [row("MISSING_IN_FILE_2", "V1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("V1").stateEnumId)

        // DAR-BE-124: a by-key read that failed closes nothing.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-16", ["V1"], ["V1"]) + [auditVerifyKeys: ["V1"]],
                omsSource, nsSource, [recordCount: 1], null, null, new IllegalStateException("NetSuite timed out"))
        assertEquals("AUDFS_OPEN", finding("V1").stateEnumId, "a failed read cannot say it is fixed")

        Map verify = window("2026-10-16", ["V1"], ["V1"]) + [auditVerifyKeys: ["V1"]]
        AuditAutomationSupport.recordWindow(ec, automation, checks(), verify, omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("v2", [])], null)
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals("AUDFS_FIXED", finding("V1").stateEnumId, "both sides hold it now")
        assertEquals(0L, ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", CHECK)
                .condition("reportDate", Date.valueOf("2026-10-16")).count(), "a verify moves neither health nor the incremental read")
    }

    // DAR-OPS-029 S11 (for S10). Lines of a finding's order left off past the cap reach the finding by root system (S13
    // 0694eab8); a later read with none left off clears them.
    @Test
    void linesLeftOffTheOrderRideOnTheFinding() {
        Map cut = row("MISSING_IN_FILE_2", "L1", "missing in NetSuite") + [firstKeyRecordsOmitted: [file1: 4]]
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-25", ["L1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("lines1", [cut])], null)
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals('{"OMS":4}', finding("L1").orderLinesOmittedJson, "the OMS endpoint counts toward OMS")
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-26", ["L1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("lines2", [row("MISSING_IN_FILE_2", "L1", "missing in NetSuite")])], null)
        assertNull(finding("L1").orderLinesOmittedJson, "none left off this time")
    }

    // DAR-OPS-029 S11 (OC103 on the verify path). record#CheckOutcome calls a check whose every read failed not run (S13
    // 2ec02a18); a verify writes no run, so verifyStatus must say the same, or the verify goes on to judge an empty read.
    @Test
    void aVerifyWhoseEveryReadFailedDidNotRun() {
        Map failed = [statusEnumId: "AUDSR_FAILED", recordCount: null, readStamp: null, reason: "timed out"]
        assertNull(AuditAutomationSupport.verifyStatus(ec, [failed + [systemEnumId: "OMS_RETURNS_GQL"],
                failed + [systemEnumId: "NETSUITE_SUITEQL"]], null), "nothing was read, so the verify did not run")
        assertEquals("AUDCS_PARTIAL", AuditAutomationSupport.verifyStatus(ec, [failed + [systemEnumId: "OMS_RETURNS_GQL"],
                [systemEnumId: "NETSUITE_SUITEQL", statusEnumId: "AUDSR_COMPLETE", recordCount: 1]], null)?.checkStatusEnumId,
                "one side read is partial, as before")
    }

    // DAR-BE-122. A run reads from its checks' last complete day on; a full read only when asked.
    @Test
    void aRunReadsFromTheLastCompleteDayUnlessAFullReadIsAsked() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-21", [], []), omsSource, nsSource,
                [recordCount: 0], [recordCount: 0], null, null)
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, checks())
        Timestamp fireTime = at("2026-10-23", "06:00:00")
        assertEquals(at("2026-10-21", "00:00:00"), AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime)[0].auditRecentReadStartDate,
                "the last day read is read again; earlier days are not")
        assertNull(AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditFullRead: true])[0].auditRecentReadStartDate)
        assertNull(AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditVerifyKeys: ["V1"]])[0].auditRecentReadStartDate,
                "a verify reads its keys, not recent days")
        // DAR-OPS-029 S11: a verify over picked days carries its keys on every window too, so it writes no check run either.
        assertEquals([["V1"]], AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditVerifyKeys: ["V1"],
                auditWindowFromDate: Date.valueOf("2026-10-20"), auditWindowThruDate: Date.valueOf("2026-10-21")])*.auditVerifyKeys)
        // DAR-BE-455: the window names the execution it builds on, whose change marks tell its read what changed. The Oct 21
        // run was recorded naming none, so there is no complete basis; a full read builds on nothing.
        assertEquals([], AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime)[0].auditBasisExecutionIds)
        assertFalse(AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditFullRead: true])[0].containsKey("auditBasisExecutionIds"))
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-22", [], []), omsSource, nsSource,
                [recordCount: 0], [recordCount: 0], null, null, "EXEC_BASIS_OCT22")
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Map built = AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime)[0]
        assertEquals([at("2026-10-22", "00:00:00"), ["EXEC_BASIS_OCT22"]], [built.auditRecentReadStartDate, built.auditBasisExecutionIds],
                "the last complete run's execution")
        // a play builds on the same runs
        Map played = AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditWindowFromDate: Date.valueOf("2026-10-01"),
                auditWindowThruDate: Date.valueOf("2026-10-22")])[0]
        assertEquals(["EXEC_BASIS_OCT22"], played.auditBasisExecutionIds)
        // DAR-BE-455 (review): a play of Oct 22 alone, recorded after that morning, ties on the last day covered but read none
        // of the days before it (its snapshot holds orders from Oct 22 only). The next morning builds on the morning's run.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-23", [], []) + [auditWindowFromDate: Date.valueOf("2026-10-22"),
                auditWindowThruDate: Date.valueOf("2026-10-22")], omsSource, nsSource, [recordCount: 0], [recordCount: 0], null, null, "EXEC_NARROW_PLAY_OCT22")
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(Date.valueOf("2026-10-22"), ec.entity.find("darpan.audit.AuditCheckRun").condition("automationExecutionId", "EXEC_NARROW_PLAY_OCT22")
                .disableAuthz().useCache(false).list().find()?.windowFromDate, "the play is recorded from its own first day")
        Map afterPlay = AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime)[0]
        assertEquals([at("2026-10-22", "00:00:00"), ["EXEC_BASIS_OCT22"]], [afterPlay.auditRecentReadStartDate, afterPlay.auditBasisExecutionIds],
                "the narrow play is never the basis")
    }

    // DAR-BE-443 regression (UAT 2026-12-02): "Re-check all" for month-close 2026-11 ran on Dec 2 and read and recorded the
    // Dec 2 morning's window (period 2026-12), so no November finding was refreshed. A verify reads its findings' period.
    @Test
    void aVerifyReadsAndRecordsItsFindingsPeriodNotTheFiresOne() {
        Map audit = AuditAutomationSupport.auditFor(ec, TENANT, checks())
        Timestamp fireTime = at("2026-11-02", "06:00:00")
        Map morning = AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime)[0]
        assertEquals("2026-11", morning.auditPeriod, "the Nov 2 morning reports November")
        List<Map> past = AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditVerifyKeys: ["V1"], auditVerifyPeriod: "2026-10"])
        assertEquals([["2026-10", at("2026-10-01", "00:00:00"), at("2026-11-01", "00:00:00"), ["V1"]]],
                past.collect { [it.auditPeriod, it.childWindowStartDate, it.childWindowEndDate, it.auditVerifyKeys] },
                "October's findings are read over October and recorded under it")
        Map current = AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditVerifyKeys: ["V1"], auditVerifyPeriod: "2026-11"])[0]
        assertEquals([morning.auditPeriod, morning.childWindowStartDate, morning.childWindowEndDate],
                [current.auditPeriod, current.childWindowStartDate, current.childWindowEndDate],
                "the morning's own period reads the morning's window")
        assertEquals([Date.valueOf("2026-11-01"), Date.valueOf("2026-11-02")], [morning.auditReportDate, current.auditReportDate],
                "a verify, asked for now like a play, reports on its own day; the morning on the day before")
        IllegalStateException ended = assertThrows(IllegalStateException) {
            AuditAutomationSupport.resolveWindows(ec, automation, audit, fireTime, [auditVerifyKeys: ["V1"], auditVerifyPeriod: "2026-09"])
        }
        assertTrue(ended.message.contains("2026-09"), ended.message)
    }

    // DAR-BE-015: Dolls Kill R1 hid for 19 days because a window with one side empty recorded as ran and closed every finding.
    @Test
    void aOneSideEmptyWindowRecordsTheCheckNotRunAndClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-25", ["N1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("n1", [row("MISSING_IN_FILE_2", "N1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("N1").stateEnumId)

        String reason = AutomationNoDataJudge.noDataFinding("OMS", 5, 5, "NetSuite", 0, 0)?.reason
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-26", ["N1"], []), omsSource, nsSource,
                [recordCount: 5, readCount: 5], [recordCount: 0, readCount: 0], null, null, null, null, reason)
        Map run = checkRun("2026-09-26")
        assertEquals("AUDFS_OPEN", finding("N1").stateEnumId, "a window that read nothing on one side closes nothing")
        assertEquals(["AUDCS_NOT_RUN", "The NetSuite side read no records."], [run.statusEnumId, run.reason])
    }

    @Test
    void aQuietDayStillRecordsRan() {
        String reason = AutomationNoDataJudge.noDataFinding("OMS", 0, 0, "NetSuite", 0, 0)?.reason
        assertNull(reason)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-27", [], []), omsSource, nsSource,
                [recordCount: 0, readCount: 0], [recordCount: 0, readCount: 0], null, null, null, null, reason)
        assertEquals("AUDCS_RAN", checkRun("2026-09-27").statusEnumId)
    }

    // DAR-OPS-029 S11: a compare that ran but left no readable result judged nothing. With no rows, every examined key
    // would read as fixed: the finding below is still true, so the check did not run and it stays open.
    @Test
    void aCompareWhoseResultCannotBeReadClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-20", ["U1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("u1", [row("MISSING_IN_FILE_2", "U1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("U1").stateEnumId)

        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-21", ["U1"], ["U1"]), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: new File(dir, "no-such-diff.json").absolutePath, differenceCount: 0], null)
        Map run = checkRun("2026-09-21")
        assertEquals(["AUDCS_NOT_RUN", AuditAutomationSupport.NO_RESULT_REASON], [run.statusEnumId, run.reason])
        assertEquals("AUDFS_OPEN", finding("U1").stateEnumId, "nothing was judged, so nothing is fixed")
    }

    // DAR-OPS-029 S11, DAR-BE-401: the health, findings and closes are one write. When the ledger refuses it (a deadlock, a
    // bad row), the morning must not read as ran with none: it is written as not run and nothing closes.
    @Test
    void aCheckWhoseFindingsAreRefusedReadsAsNotRunAndClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-22", ["R1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("r1", [row("MISSING_IN_FILE_2", "R1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("R1").stateEnumId)

        Closure<Map> real = AuditAutomationSupport.ledger
        List<String> asked = []
        AuditAutomationSupport.ledger = { def e, String name, Map params ->
            asked << name.tokenize(".").last()
            if (params.verdicts != null) { e.message.addError("Finding R1 has no statement"); return null }
            return real.call(e, name, params)
        }
        try {
            AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-23", ["R1"], ["R1"]), omsSource, nsSource,
                    [recordCount: 1], [recordCount: 1], [diffLocation: diff("r2", [])], null)
        } finally {
            AuditAutomationSupport.resetForTests()
        }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(["record#CheckOutcome", "record#CheckOutcome"], asked, "the refused outcome (never tried again), then the run alone as not run")
        Map run = checkRun("2026-09-23")
        assertEquals(["AUDCS_NOT_RUN", AuditAutomationSupport.FINDINGS_NOT_RECORDED_REASON], [run.statusEnumId, run.reason])
        assertEquals("AUDFS_OPEN", finding("R1").stateEnumId, "R1 was examined and not reported, but nothing was recorded: it stays open")
    }

    // DRP-235 (Malbon R11, 2026-12-10): two re-checks of one check recorded at once; MySQL broke the deadlock by refusing one
    // write, and its 25 findings never moved. A write refused as a deadlock victim rolled back whole, so it is tried again.
    @Test
    void aFindingsWriteRefusedAsADeadlockVictimIsTriedAgainAndRecords() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-11", ["DLD1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("dld1", [row("MISSING_IN_FILE_2", "DLD1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("DLD1").stateEnumId)

        Closure<Map> real = AuditAutomationSupport.ledger
        List<String> asked = []
        AuditAutomationSupport.ledger = { def e, String name, Map params ->
            asked << name.tokenize(".").last()
            if (params.verdicts != null && asked.size() == 1) {
                e.message.addError("Error finding list of AuditFinding: record lock conflict found [40001] Deadlock found when trying to get lock; try restarting transaction")
                return null
            }
            return real.call(e, name, params)
        }
        try {
            AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-12", ["DLD1"], ["DLD1"]), omsSource, nsSource,
                    [recordCount: 1], [recordCount: 1], [diffLocation: diff("dld2", [])], null)
        } finally {
            AuditAutomationSupport.resetForTests()
        }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(["record#CheckOutcome", "record#CheckOutcome"], asked, "the deadlocked write, then the same write again")
        assertEquals("AUDCS_RAN", checkRun("2026-09-12").statusEnumId)
        assertEquals("AUDFS_FIXED", finding("DLD1").stateEnumId, "D1 was examined clean on the retried write, so it closes")
    }

    // DRP-235: a write that keeps losing the lock race gives up after LEDGER_LOCK_TRIES and reads as not run, as any refusal.
    @Test
    void aFindingsWriteThatKeepsDeadlockingGivesUpAndReadsAsNotRun() {
        Closure<Map> real = AuditAutomationSupport.ledger
        List<String> asked = []
        AuditAutomationSupport.ledger = { def e, String name, Map params ->
            asked << name.tokenize(".").last()
            if (params.verdicts != null) { e.message.addError("Lock wait timeout exceeded; try restarting transaction"); return null }
            return real.call(e, name, params)
        }
        try {
            AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-13", ["DLK1"], []), omsSource, nsSource,
                    [recordCount: 1], [recordCount: 1], [diffLocation: diff("dlk1", [row("MISSING_IN_FILE_2", "DLK1", "missing in NetSuite")])], null)
        } finally {
            AuditAutomationSupport.resetForTests()
        }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(AuditAutomationSupport.LEDGER_LOCK_TRIES + 1, asked.size(), "every try, then the run alone as not run")
        Map run = checkRun("2026-09-13")
        assertEquals(["AUDCS_NOT_RUN", AuditAutomationSupport.FINDINGS_NOT_RECORDED_REASON], [run.statusEnumId, run.reason])
        assertNull(ec.entity.find("darpan.audit.AuditFinding").condition("checkId", CHECK).condition("recordKey", "DLK1").useCache(false).one(),
                "nothing was recorded")
    }

    // Review of DAR-BE-401: a ledger write that throws (a timeout, a lost connection) restates the morning as not run too.
    @Test
    void aCheckWhoseOutcomeWriteThrowsReadsAsNotRunAndClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-24", ["T1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("t1", [row("MISSING_IN_FILE_2", "T1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("T1").stateEnumId)

        Closure<Map> real = AuditAutomationSupport.ledger
        AuditAutomationSupport.ledger = { def e, String name, Map params ->
            if (params.verdicts != null) throw new RuntimeException("Transaction timed out")
            return real.call(e, name, params)
        }
        try {
            AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-25", ["T1"], ["T1"]), omsSource, nsSource,
                    [recordCount: 1], [recordCount: 1], [diffLocation: diff("t2", [])], null)
        } finally {
            AuditAutomationSupport.resetForTests()
        }
        Map run = checkRun("2026-09-25")
        assertEquals(["AUDCS_NOT_RUN", AuditAutomationSupport.FINDINGS_NOT_RECORDED_REASON], [run?.statusEnumId, run?.reason])
        assertEquals("AUDFS_OPEN", finding("T1").stateEnumId)
    }

    // DRP-228: a record keyed on more than one field (compare_id joined by U+001F) closes like any other: the finding and the
    // compare's examined keys hold the same joined key, so the next morning that judges it clean closes it.
    @Test
    void aFindingOnACompositeKeyClosesWhenTheRecordIsExaminedClean() {
        String key = "C1" + ReconciliationServices.COMPOSITE_KEY_DELIMITER + "LINE-A"
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-26", [key], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("c1", [row("MISSING_IN_FILE_2", key, "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding(key).stateEnumId)

        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-27", [key], [key]), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("c2", [])], null)
        assertEquals("AUDCS_RAN", checkRun("2026-09-27").statusEnumId)
        assertEquals("AUDFS_FIXED", finding(key).stateEnumId, "examined and not reported: clean, so it closes")
    }

    // DAR-OPS-029 S11 (H4): anything that fails after the health was written as ran (here the diff cannot be read at all)
    // restates the check as not run, so the morning never reads as ran with no findings.
    @Test
    void aCheckWhoseDiffCannotBeJudgedIsRestatedNotRun() {
        File unreadable = new File(diff("h4", [row("MISSING_IN_FILE_2", "H4", "missing in NetSuite")]))
        assertTrue(unreadable.setReadable(false), "the test needs a file it cannot read")
        try {
            AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-18", ["H4"], []), omsSource, nsSource,
                    [recordCount: 1], [recordCount: 1], [diffLocation: unreadable.absolutePath], null)
        } finally {
            unreadable.setReadable(true)
        }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(["AUDCS_NOT_RUN", AuditAutomationSupport.FINDINGS_NOT_RECORDED_REASON],
                [checkRun("2026-09-18").statusEnumId, checkRun("2026-09-18").reason])
        assertEquals(0L, count("H4"))
    }

    // DAR-BE-427 (Aditi 2026-12-09): expected rows stop counting in the run's numbers, and audit findings must not change. An
    // expected row now says counted false; the audit reads the same findings and the same explained rows from it as before.
    @Test
    void anExpectedRowMarkedNotCountedLeavesTheFindingsAsTheyWere() {
        Map check = checks()[0]
        Closure<List<Map>> rows = { boolean marked ->
            Map expected = row("MISSING_IN_FILE_2", "X1", "missing in NetSuite", "CONC_X", true)
            if (marked) ((Map) expected.conclusion).counted = false
            [expected, row("MISSING_IN_FILE_2", "X2", "missing in NetSuite")]
        }
        Map<String, Map> explainedBefore = [:], explainedNow = [:]
        List<Map> before = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("x427a", rows(false))), omsSource, nsSource, explainedBefore)
        List<Map> now = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("x427b", rows(true))), omsSource, nsSource, explainedNow)
        assertEquals(["X2"], before*.recordKey, "the case is not hollow: the expected row is no finding, the other is")
        assertEquals(before.collect { [it.statementCode, it.recordKey, it.ruleText, it.headline, it.conclusionEnumId] },
                now.collect { [it.statementCode, it.recordKey, it.ruleText, it.headline, it.conclusionEnumId] })
        // DAR-BE-401: explained rows are kept per statement.
        assertEquals(["X1"], explainedBefore.values().collectMany { ((Map) it).keySet() } as List)
        assertEquals(explainedBefore, explainedNow)
    }

    // DAR-OPS-029 S11 (H5): two rows for one statement and record keep the same one whatever order the compare wrote them
    // in, and the findings come back in key order.
    @Test
    void theRowKeptForAFindingDoesNotDependOnTheCompareOrder() {
        Map b = row("MISSING_IN_FILE_2", "H5", "b: missing in NetSuite")
        Map a = row("MISSING_IN_FILE_2", "H5", "a: missing in NetSuite")
        Map first = row("MISSING_IN_FILE_2", "H0", "missing in NetSuite")
        Map check = checks()[0]
        List<Map> one = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("h5a", [b, a, first])), omsSource, nsSource, [:])
        List<Map> two = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("h5b", [first, a, b])), omsSource, nsSource, [:])
        assertEquals([["R4", "H0", "missing in NetSuite"], ["R4", "H5", "a: missing in NetSuite"]],
                one.collect { [it.statementCode, it.recordKey, it.ruleText] })
        assertEquals(one.collect { [it.statementCode, it.recordKey, it.ruleText, it.headline] },
                two.collect { [it.statementCode, it.recordKey, it.ruleText, it.headline] })
    }

    // F-E5 (Aditi 2026-11-28): a retry from a failed execution's extracts records them at the time they were read; the failed
    // execution's own run is replaced, never counted as later.
    @Test
    void aReplayRecordsItsOwnReadTimeAndReplacesTheFailedRun() {
        // Now: every run other tests of this class recorded is stamped before it, so none counts as later.
        Timestamp readAt = new Timestamp(System.currentTimeMillis())
        execution("TAUTO_EXF", readAt)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-14", [], []), omsSource, nsSource,
                [recordCount: 1], null, null, new IllegalStateException("NetSuite timed out"), "TAUTO_EXF")
        assertEquals("AUDCS_PARTIAL", checkRun("2026-09-14").statusEnumId)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-14", ["P1"], []), omsSource, nsSource,
                [recordCount: 1, replayedFromExecutionId: "TAUTO_EXF"], [recordCount: 0, replayedFromExecutionId: "TAUTO_EXF"],
                [diffLocation: diff("p1", [row("MISSING_IN_FILE_2", "P1", "missing in NetSuite")])], null, "TAUTO_EXR1")
        Map replayed = checkRun("2026-09-14")
        assertEquals(["AUDCS_RAN", "TAUTO_EXR1"], [replayed.statusEnumId, replayed.automationExecutionId], "the replay replaces the failed run")
        assertEquals([readAt, readAt], reads(replayed.checkRunId as String)*.readStamp, "read when the failed execution read, not now")
        assertTrue(AuditAutomationSupport.laterRunRecorded(ec, TENANT, [CHECK], null, "TAUTO_EXF"), "an unknown read time is refused")
    }

    // F-E5: a replay of an old read never overwrites a LATER run of the check, recorded on another day, and never reopens a
    // finding a later verify closed (a verify writes no run). Each case has its own failed execution, so nothing else refuses it.
    @Test
    void aReplayNeverOverwritesALaterRunOrALaterClose() {
        Timestamp readAt = new Timestamp(System.currentTimeMillis())
        execution("TAUTO_EXG", readAt)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-16", [], []), omsSource, nsSource,
                [recordCount: 0], [recordCount: 0], null, null, "TAUTO_EXLATER")
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-17", ["P2"], []), omsSource, nsSource,
                [recordCount: 1, replayedFromExecutionId: "TAUTO_EXG"], [recordCount: 0, replayedFromExecutionId: "TAUTO_EXG"],
                [diffLocation: diff("p2", [row("MISSING_IN_FILE_2", "P2", "missing in NetSuite")])], null, "TAUTO_EXR2")
        assertEquals(0L, ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", CHECK).condition("reportDate", Date.valueOf("2026-09-17")).count(),
                "refused: a run on 2026-09-16 recorded after the replayed read")
        assertEquals(0L, count("P2"))

        // A verify closes V9 after the next replayed read; it records no run, so only the close can refuse the replay.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-24", ["V9"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("v9a", [row("MISSING_IN_FILE_2", "V9", "missing in NetSuite")])], null)
        Timestamp readAtH = new Timestamp(System.currentTimeMillis())
        execution("TAUTO_EXH", readAtH)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-24", ["V9"], ["V9"]) + [auditVerifyKeys: ["V9"]],
                omsSource, nsSource, [recordCount: 1], [recordCount: 1], [diffLocation: diff("v9b", [])], null)
        assertEquals("AUDFS_FIXED", finding("V9").stateEnumId)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-24", ["V9"], []), omsSource, nsSource,
                [recordCount: 1, replayedFromExecutionId: "TAUTO_EXH"], [recordCount: 0, replayedFromExecutionId: "TAUTO_EXH"],
                [diffLocation: diff("v9c", [row("MISSING_IN_FILE_2", "V9", "missing in NetSuite")])], null, "TAUTO_EXR3")
        assertEquals("AUDFS_FIXED", finding("V9").stateEnumId, "an older read never reopens what a later verify closed")
    }

    // OC33 (F-E3): closing is by finding, not by record. K1 was missing in NetSuite (R4); now it is missing in HotWax (R8).
    // Still reported under R8, its R4 finding is no longer true and closes; under the per-record close it stayed open forever.
    // DAR-BE-444 (a): a complete morning reads every open finding of its period again (by key when it reads recent days), so
    // one whose record is not in the read can never close. The run says how many (gorjana R12: 21,987). One miss is not
    // enough: a read dated on a column that moves (gorjana R8, lastmodifieddate) loses a record changed after its window's
    // end and has it back the next morning (F-218287, 2026-12-05). Counted when the morning before missed it too.
    @Test
    void aCompleteMorningCountsTheOpenFindingsItsLastTwoReadsDidNotHold() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-06-10", ["UC1", "UC2", "UC3"], []), omsSource, nsSource,
                [recordCount: 3], [recordCount: 0], [diffLocation: diff("uc-1", [row("MISSING_IN_FILE_2", "UC1", "missing in NetSuite"),
                                                                                row("MISSING_IN_FILE_2", "UC2", "missing in NetSuite"),
                                                                                row("MISSING_IN_FILE_2", "UC3", "missing in NetSuite")])], null)
        assertEquals(0L, checkRun("2026-06-10").unclosableCount, "all were read")
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-06-11", ["UC1"], ["UC1"]), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("uc-2", [])], null)
        assertEquals(["AUDFS_FIXED", "AUDFS_OPEN", "AUDFS_OPEN"], ["UC1", "UC2", "UC3"].collect { finding(it).stateEnumId })
        assertEquals(0L, checkRun("2026-06-11").unclosableCount, "missed once: the next morning may read them again")
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-06-12", ["UC3"], ["UC3"]), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("uc-3", [])], null)
        assertEquals(["AUDFS_OPEN", "AUDFS_FIXED"], [finding("UC2").stateEnumId, finding("UC3").stateEnumId], "UC3 came back and closed")
        assertEquals(1L, checkRun("2026-06-12").unclosableCount, "UC2 left two reads in a row: its finding can never close")
    }

    @Test
    void aRecordThatStopsBreakingOneStatementClosesThatFindingOnly() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-07", ["K1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("k1", [row("MISSING_IN_FILE_2", "K1", "missing in NetSuite")])], null)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-08", ["K1"], ["K1"]), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("k2", [row("MISSING_IN_FILE_1", "K1", "missing in HotWax")])], null)
        Map<String, String> stateByStatement = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", CHECK)
                .condition("recordKey", "K1").useCache(false).list().collectEntries { [(it.statementId as String): it.stateEnumId as String] }
        assertEquals([TAUTO_R4: "AUDFS_FIXED", TAUTO_R8: "AUDFS_OPEN"], stateByStatement)
    }

    /**
     * DAR-OPS-029 S99-205b. The ruleLogic FieldComparisonRuleLogicGenerator writes for the nth field comparison of a rule
     * saved without an id: its header is `rule "FIELD_COMPARISON_n"`, the DRL name its rows carry.
     */
    private static String idLessGeneratedRule(int n) {
        return FieldComparisonRuleLogicGenerator.generate(
                '{"type":"FIELD_COMPARISON","file1FieldPath":"status","file2FieldPath":"status","operator":"="}', "", "", null, "WARN", n - 1)
    }

    // OC33: a link whose rules are none of its run's (here deleted) can never report a row, so its statement is not judged
    // and the ledger closes none of its findings; a link naming a live rule, by id or by its DRL name, is judged.
    @Test
    void aLinkToRulesTheRunNoLongerHasIsNotJudged() {
        insert("darpan.rule.RuleSet", [ruleSetId: "TAUTO_RS_GONE", ruleSetName: "Gone", companyUserGroupId: TENANT])
        insert("darpan.rule.Rule", [ruleId: "TAUTO_RULE_LIVE", ruleSetId: "TAUTO_RS_GONE", sequenceNum: 10L, enabled: "Y",
                ruleLogic: idLessGeneratedRule(7)])
        statement("TAUTO_RGONE", AUDIT, "RGONE")
        statement("TAUTO_RLIVE", AUDIT, "RLIVE")
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_GONE", companyUserGroupId: TENANT, checkCode: "gone", label: "gone",
                savedRunId: "TAUTO_RS_GONE"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_GONE", statementId: "TAUTO_RGONE", companyUserGroupId: TENANT,
                sequenceNum: 1L, diffTypes: "FIELD_MISMATCH", ruleIds: "TAUTO_RULE_DELETED"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_GONE", statementId: "TAUTO_RLIVE", companyUserGroupId: TENANT,
                sequenceNum: 2L, diffTypes: "FIELD_MISMATCH", ruleIds: "FIELD_COMPARISON_7"])
        Set<String> unjudged = new LinkedHashSet<String>()
        List<Map> found = AuditAutomationSupport.findingsFrom(ec, TENANT, [checkId: "TAUTO_GONE", savedRunId: "TAUTO_RS_GONE"],
                new File(diff("gone", [row("FIELD_MISMATCH", "G1", "differs") + [ruleId: "FIELD_COMPARISON_7"]])), nsSource, nsSource, [:],
                null, unjudged)
        assertEquals(["TAUTO_RGONE"] as Set, unjudged)
        assertEquals([["RLIVE", "G1"]], found.collect { [it.statementCode, it.recordKey] }, "a raw DRL name is still a rule of the run")
        assertFalse(AuditAutomationSupport.namesNoRuleOfTheRun(null, [:]), "a blank ruleIds takes any rule")

        // QA: through the close. RGONE's open finding on G2 stays open on a run that examined G2 and reported nothing for it.
        AuditLedgerTestCalls.findings(ec, [companyUserGroupId: TENANT, checkId: "TAUTO_GONE",
                reportDate: Date.valueOf("2026-09-09"), period: "2026-09", findings: [[statementCode: "RGONE", recordKey: "G2", headline: "G2"]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Map gone = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAUTO_GONE").useCache(false).one().getMap()
        AuditAutomationSupport.recordWindow(ec, automation, [gone], window("2026-09-10", ["G2"], ["G2"]), nsSource, nsSource,
                [recordCount: 1], [recordCount: 1], [diffLocation: diff("gone2", [])], null)
        assertEquals("AUDFS_OPEN", ec.entity.find("darpan.audit.AuditFinding").condition("checkId", "TAUTO_GONE")
                .condition("recordKey", "G2").useCache(false).one().stateEnumId, "a statement the run cannot judge closes nothing")
    }

    // OC47 (S21a) wired: a result file cut off mid-rows, or with no differences section, reads as fewer rows (or none). Judged
    // as it reads, the missing rows' findings would close; the check is restated as not run, with the file's own problem.
    @Test
    void aResultFileCutOffOrWithoutItsRowsClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-04", ["C1", "C2"], []), omsSource, nsSource,
                [recordCount: 2], [recordCount: 0], [diffLocation: diff("c1", [row("MISSING_IN_FILE_2", "C1", "missing in NetSuite"),
                                                                             row("MISSING_IN_FILE_2", "C2", "missing in NetSuite")])], null)
        assertEquals(["AUDFS_OPEN", "AUDFS_OPEN"], [finding("C1").stateEnumId, finding("C2").stateEnumId])

        File cut = new File(diff("c2", [row("MISSING_IN_FILE_2", "C1", "missing in NetSuite"), row("MISSING_IN_FILE_2", "C2", "missing in NetSuite")]))
        List<String> lines = cut.readLines("UTF-8")
        cut.text = lines.findAll { !it.contains('"C2"') && it != "}" }.join("\n").replaceAll(/,\s*$/, "")   // the writer stopped after C1
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-05", ["C1", "C2"], ["C1", "C2"]), omsSource, nsSource,
                [recordCount: 2], [recordCount: 2], [diffLocation: cut.absolutePath], null)
        Map run = checkRun("2026-09-05")
        assertEquals("AUDCS_NOT_RUN", run.statusEnumId)
        assertTrue((run.reason as String).contains("ends before its differences section does"), run.reason as String)
        assertEquals(["AUDFS_OPEN", "AUDFS_OPEN"], [finding("C1").stateEnumId, finding("C2").stateEnumId], "C2 was never read: nothing closes")

        File headless = new File(dir, "c3-diff.json")
        headless.text = '{"summary":{}}'
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-09-06", ["C1", "C2"], ["C1", "C2"]), omsSource, nsSource,
                [recordCount: 2], [recordCount: 2], [diffLocation: headless.absolutePath], null)
        assertEquals("AUDCS_NOT_RUN", checkRun("2026-09-06").statusEnumId)
        assertTrue((checkRun("2026-09-06").reason as String).contains("no differences section"), checkRun("2026-09-06").reason as String)
        assertEquals(["AUDFS_OPEN", "AUDFS_OPEN"], [finding("C1").stateEnumId, finding("C2").stateEnumId])
    }

    // DAR-BE-448 (Aditi 2026-12-09, Dolls Kill F-217088 / DK5204068, CONC_100828): a finding's headline is its cause's when the
    // cause has one that fills; otherwise the check's, as before. The closed finding an expected cause explains reads the same.
    @Test
    void aFindingsHeadlineIsItsCausesWhenTheCauseHasOne() {
        insert("darpan.rule.RuleSet", [ruleSetId: "TAUTO_RS_448", ruleSetName: "448 run", companyUserGroupId: TENANT])
        insert("darpan.rule.RuleSetCompareScope", [compareScopeId: "TAUTO_SCOPE_448", ruleSetId: "TAUTO_RS_448", companyUserGroupId: TENANT])
        insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TAUTO_SCOPE_448", sequenceNum: 10L, conclusionEnumId: "CONC_X",
                companyUserGroupId: TENANT, headlineTemplate: "Shopify order {recordKey} was cancelled; HotWax shows it completed"])
        insert("moqui.basic.Enumeration", [enumId: "CONC_Y", enumTypeId: "DarpanConclusion", enumCode: "CONC_Y", description: "Y"])
        insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TAUTO_SCOPE_448", sequenceNum: 20L, conclusionEnumId: "CONC_Y",
                companyUserGroupId: TENANT, headlineTemplate: "Order {noSuchField} is off"])
        statement("TAUTO_448", AUDIT, "R448")
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_448C", companyUserGroupId: TENANT, checkCode: "c-448", label: "448",
                savedRunId: "TAUTO_RS_448", headlineTemplate: "Order {recordKey} differs"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_448C", statementId: "TAUTO_448", companyUserGroupId: TENANT, sequenceNum: 1L])
        List<Map> rows = [row("FIELD_MISMATCH", "M1", "status differs", "CONC_X"),
                          row("FIELD_MISMATCH", "M2", "status differs", "UNEXPLAINED"),
                          row("FIELD_MISMATCH", "M3", "status differs", "CONC_Y"),
                          row("FIELD_MISMATCH", "M4", "status differs", "CONC_X", true)]
        Map check = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAUTO_448C").useCache(false).one().getMap()
        Map<String, Map<String, Map>> explained = [:]
        List<Map> found = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("h448", rows)), omsSource, nsSource, explained)
        assertEquals([M1: "Shopify order M1 was cancelled; HotWax shows it completed", M2: "Order M2 differs", M3: "Order M3 differs"],
                found.collectEntries { [(it.recordKey): it.headline] }, "a cause with no headline, or one that cannot fill, keeps the check's")
        // DAR-BE-401: a reason is its statement's own.
        assertEquals("Shopify order M4 was cancelled; HotWax shows it completed", explained.values().find { it.M4 }?.M4?.headline)
    }

    // D11 (Aditi 2026-11-28, "U1, but show the rest"), in R8's shape (2026-11-06: 25k Unexplained). A statement whose link takes
    // any type owns an Unexplained row only in a bucket its run's conclusion tree targets; a link naming the type keeps every one.
    // The rows no statement owns are not lost: they are the check's outside-rules group, stored on its run.
    @Test
    void anUnexplainedRowNoRuleTargetsIsOutsideTheRulesNotLost() {
        insert("darpan.rule.RuleSet", [ruleSetId: "TAUTO_RS_R8", ruleSetName: "R8 run", companyUserGroupId: TENANT])
        insert("darpan.rule.RuleSetCompareScope", [compareScopeId: "TAUTO_SCOPE_R8", ruleSetId: "TAUTO_RS_R8", companyUserGroupId: TENANT])
        // The tree covers only the problems: rule rows (bucket RULE).
        insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TAUTO_SCOPE_R8", sequenceNum: 10L, conclusionEnumId: "CONC_X",
                companyUserGroupId: TENANT, appliesToBucket: "RULE"])
        statement("TAUTO_R8ANY", AUDIT, "R8ANY")
        statement("TAUTO_R8NAMED", AUDIT, "R8NAMED")
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_R8C", companyUserGroupId: TENANT, checkCode: "r8-any", label: "r8 any",
                savedRunId: "TAUTO_RS_R8"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_R8C", statementId: "TAUTO_R8ANY", companyUserGroupId: TENANT, sequenceNum: 1L])
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_R8D", companyUserGroupId: TENANT, checkCode: "r8-named", label: "r8 named",
                savedRunId: "TAUTO_RS_R8"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_R8D", statementId: "TAUTO_R8NAMED", companyUserGroupId: TENANT,
                sequenceNum: 1L, diffTypes: "MISSING_IN_FILE_2"])
        List<Map> rows = [row("FIELD_MISMATCH", "P1", "status differs", "UNEXPLAINED"),
                          row("MISSING_IN_FILE_2", "M1", "missing in NetSuite", "UNEXPLAINED"),
                          row("MISSING_IN_FILE_2", "M2", "missing in NetSuite", "CONC_X")]

        Map outside = [:]
        List<Map> any = AuditAutomationSupport.findingsFrom(ec, TENANT, [checkId: "TAUTO_R8C", savedRunId: "TAUTO_RS_R8"],
                new File(diff("r8any", rows)), omsSource, nsSource, [:], null, null, outside)
        assertEquals([["R8ANY", "M2"], ["R8ANY", "P1"]], any.collect { [it.statementCode, it.recordKey] },
                "a cause counts as before; Unexplained in the targeted bucket (RULE) counts")
        assertEquals(1, outside.count)
        assertEquals([["M1", "MISSING_IN_FILE_2", "MISSING_FROM_FILE_2", "missing in NetSuite"]],
                (outside.rows as List<Map>).collect { [it.recordKey, it.diffType, it.bucket, it.note] }, "M1 is outside the rules, not dropped")
        assertTrue(((outside.rows as List<Map>)[0].records as List).size() > 0, "it carries its records as a finding would")

        Map none = [:]
        List<Map> named = AuditAutomationSupport.findingsFrom(ec, TENANT, [checkId: "TAUTO_R8D", savedRunId: "TAUTO_RS_R8"],
                new File(diff("r8named", rows)), omsSource, nsSource, [:], null, null, none)
        assertEquals([["R8NAMED", "M1"], ["R8NAMED", "M2"]], named.collect { [it.statementCode, it.recordKey] },
                "a link naming the type keeps every Unexplained row (Aditi 2026-11-24)")
        assertEquals([count: 0, rows: []], none)

        // Stored on the check's run for the morning (S13), so the report (S10) can show the group.
        Map r8c = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAUTO_R8C").useCache(false).one().getMap()
        AuditAutomationSupport.recordWindow(ec, automation, [r8c], window("2026-09-02", ["P1", "M1", "M2"], ["P1"]), omsSource, nsSource,
                [recordCount: 3], [recordCount: 1], [diffLocation: diff("r8run", rows)], null)
        Map run = ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", "TAUTO_R8C")
                .condition("reportDate", Date.valueOf("2026-09-02")).useCache(false).one().getMap()
        assertEquals(["AUDCS_RAN", 1], [run.statusEnumId, run.outsideRulesCount as Integer])
        assertTrue((run.outsideRulesJson as String).contains('"M1"'), run.outsideRulesJson as String)

        // QA (I3): a verify the same morning writes no run, so it leaves the morning's outside-rules group as it was.
        AuditAutomationSupport.recordWindow(ec, automation, [r8c], window("2026-09-02", ["P1"], ["P1"]) + [auditVerifyKeys: ["P1"]],
                omsSource, nsSource, [recordCount: 1], [recordCount: 1], [diffLocation: diff("r8verify", [])], null)
        assertEquals(1, ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", "TAUTO_R8C")
                .condition("reportDate", Date.valueOf("2026-09-02")).useCache(false).one().outsideRulesCount as Integer)
    }

    // OC98 (QA refute, HIGH): a single-sided (evaluate) check has no second read. When its rule fails after a complete read,
    // the check did not run: its keys were listed at load, before the rules, and must not close a still-true finding.
    @Test
    void aSingleSidedCheckWhoseRuleFailedClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-20", ["E1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("e1", [row("MISSING_IN_FILE_2", "E1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("E1").stateEnumId)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-21", ["E1"], []), omsSource, null,
                [recordCount: 1], null, null, new IllegalStateException("A rule failed to build or evaluate."))
        Map run = checkRun("2026-08-21")
        assertEquals(["AUDCS_NOT_RUN", "The compare failed: A rule failed to build or evaluate."], [run.statusEnumId, run.reason])
        assertEquals("AUDFS_OPEN", finding("E1").stateEnumId, "listed at load, never judged: still open")
    }

    // DAR-BE-116 (QA: no test). A row only the other system holds, dated before the recent OMS read (or with no date to judge
    // by), may simply be older than the read: it raises no finding, and an open finding on it neither closes nor refreshes.
    @Test
    void aRowOlderThanTheRecentReadIsNotJudged() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-10", [], ["U8"]), omsSource, nsSource,
                [recordCount: 0], [recordCount: 1], [diffLocation: diff("u8a", [row("MISSING_IN_FILE_1", "U8", "missing in HotWax")])], null)
        assertEquals("AUDFS_OPEN", finding("U8").stateEnumId)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-11", [], ["U8", "U9"]) +
                [auditRecentReadStartDate: at("2026-08-10", "00:00:00")], omsSource, nsSource, [recordCount: 0], [recordCount: 2],
                [diffLocation: diff("u8b", [row("MISSING_IN_FILE_1", "U8", "missing in HotWax"), row("MISSING_IN_FILE_1", "U9", "missing in HotWax")])], null)
        assertEquals("AUDFS_OPEN", finding("U8").stateEnumId, "U8 was not judged: it must not close")
        assertEquals(1L, finding("U8").timesSeen as Long, "nor is it seen again")
        assertEquals(0L, count("U9"), "an other-side-only row older than the read raises no finding")
    }

    // DAR-BE-393 (QA: the quiet-day test passed empty keys). forgetExaminedKeys is what keeps a quiet day from closing: without
    // it, a day that compared nothing would examine Q1 and close it.
    @Test
    void aQuietDayForgetsTheKeysItListedSoNothingCloses() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-08-14", ["Q1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("q1", [row("MISSING_IN_FILE_2", "Q1", "missing in NetSuite")])], null)
        Map quiet = window("2026-08-15", ["Q1"], ["Q1"])
        AuditAutomationSupport.forgetExaminedKeys(quiet)
        AuditAutomationSupport.recordWindow(ec, automation, checks(), quiet, omsSource, nsSource,
                [recordCount: 0, readCount: 0], [recordCount: 0, readCount: 0], null, null)
        assertEquals("AUDCS_RAN", checkRun("2026-08-15").statusEnumId)
        assertEquals("AUDFS_OPEN", finding("Q1").stateEnumId)
    }

    // QA (I5): two rows for one record that differ only in what they carry beside the message (here their ids) keep the same
    // row whatever order the compare wrote them in.
    @Test
    void aTieOnTheMessageStillKeepsOneRowWhateverTheOrder() {
        Map one = row("MISSING_IN_FILE_2", "T1", "missing in NetSuite") + [ids: [file2: [tranId: "SO-A"]]]
        Map two = row("MISSING_IN_FILE_2", "T1", "missing in NetSuite") + [ids: [file2: [tranId: "SO-B"]]]
        Map check = checks()[0]
        List<Map> ab = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("tab", [one, two])), omsSource, nsSource, [:])
        List<Map> ba = AuditAutomationSupport.findingsFrom(ec, TENANT, check, new File(diff("tba", [two, one])), omsSource, nsSource, [:])
        assertEquals(ab*.records, ba*.records)
    }

    @Test
    void aFailedReadIsRecordedAndClosesNothing() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-10", ["F1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("d3", [row("MISSING_IN_FILE_2", "F1", "missing in NetSuite")])], null)
        assertEquals("AUDFS_OPEN", finding("F1").stateEnumId)

        // Oct 11: the NetSuite read times out. F1 was looked at by nobody, so it stays open.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-11", ["F1"], []), omsSource, nsSource,
                [recordCount: 1], null, null, new IllegalStateException("NetSuite SuiteQL page at offset 0 failed after 3 attempts"))
        Map run = checkRun("2026-10-11")
        assertEquals("AUDCS_PARTIAL", run.statusEnumId)
        assertTrue((run.reason as String).contains("The NetSuite read failed: NetSuite SuiteQL page at offset 0"), run.reason as String)
        assertEquals("AUDFS_OPEN", finding("F1").stateEnumId)

        // Oct 12: the OMS read fails first, so NetSuite is never read.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-12", [], []), omsSource, nsSource,
                null, null, null, new IllegalStateException("OMS 504"))
        List rs = reads(checkRun("2026-10-12").checkRunId as String)
        assertEquals(["AUDSR_FAILED", "AUDSR_FAILED"], rs*.statusEnumId)
        assertEquals("Not read: the OMS_RETURNS_GQL read failed first.", rs[1].reason)

        // Oct 13: both reads finished but the compare failed: the check did not run, nothing closes.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-13", ["F1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], null, new IllegalStateException("Spark ran out of memory"))
        Map notRun = checkRun("2026-10-13")
        assertEquals(["AUDCS_NOT_RUN", "The compare failed: Spark ran out of memory"], [notRun.statusEnumId, notRun.reason])
        assertEquals("AUDFS_OPEN", finding("F1").stateEnumId)
    }

    @Test
    void aReCheckThatCouldNotFinishMakesTheCheckPartialAndSaysWhy() {
        // DAR-BE-156: gorjana prod 2026-10-29. R1's re-check of 1,294 older orders timed out on NetSuite and only a log line
        // said so; the check read "ran" and 2,193 findings sat unexamined. Now the read is partial and the board says why.
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-14", [], []), omsSource, nsSource,
                [recordCount: 4], [recordCount: 9, recheckFailure: "Older findings were not re-checked: NetSuite SuiteQL page at offset 0 failed"],
                [diffLocation: diff("d14", [])], null)
        Map run = checkRun("2026-10-14")
        assertEquals("AUDCS_PARTIAL", run.statusEnumId)
        assertEquals("The NetSuite read was partial: Older findings were not re-checked: NetSuite SuiteQL page at offset 0 failed.", run.reason)
        assertEquals(["AUDSR_COMPLETE", "AUDSR_PARTIAL"], reads(run.checkRunId as String)*.statusEnumId)
    }

    @Test
    void aCompositeKeyReadsAsOrderSlashItemButStaysRawForClosing() {
        Map check = [checkId: "X", headlineTemplate: "Item {recordKey} is not billed", file1RecordType: "orderItem"]
        Map row = [type: "MISSING_IN_FILE_2", id: "M1137118\u001F01", note: "missing"]
        assertEquals("Item M1137118/01 is not billed", AuditAutomationSupport.headline(check, row))
        assertEquals(["M1137118/01"], AuditAutomationSupport.recordsOf(check, row, omsSource, nsSource)*.recordId)
    }

    @Test
    void theLedgerStoresTheConnectionThatReadEachRecord() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-16", ["FC1"], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 0], [diffLocation: diff("d16", [row("MISSING_IN_FILE_2", "FC1", "missing in NetSuite")])], null,
                null, [FILE_1: "OMS_CFG_LEDGER"])
        List recs = records(finding("FC1").findingId as String)
        assertTrue(recs.size() > 0)
        assertEquals("OMS_CFG_LEDGER", recs[0].sourceConfigId)
    }

    @Test
    void aRecordSaysWhichConnectionReadItAndANamedRelatedRecordDoesNot() {
        // DAR-BE-284: a Shopify shop/redact erases exactly the records read through that store's connection. The OMS
        // order here was read through FILE_1's connection; the Shopify order it names was not read at all.
        Map check = [checkId: "X", file1RecordType: "order"]
        Map row = [type: "MISSING_IN_FILE_2", id: "M5551", data: [orderId: "M5551", orderName: "M5551", etailOrderId: "5551"]]
        List<Map> recs = AuditAutomationSupport.recordsOf(check, row, omsSource, nsSource, [FILE_1: "OMS_CFG_1", FILE_2: "NS_CFG_2"])
        Map own = recs.find { it.recordType == "order" && it.recordId == "M5551" }
        Map related = recs.find { it.systemEnumId == "SHOPIFY" }
        assertEquals("OMS_CFG_1", own?.sourceConfigId)
        assertNotNull(related, "${recs}")
        assertNull(related.sourceConfigId)
        assertNull(AuditAutomationSupport.recordsOf(check, row, omsSource, nsSource).find { it.recordId == "M5551" }.sourceConfigId,
                "no connections given (older callers): none recorded")
    }

    /**
     * Aditi 2026-10-23 on R1 F-100781: "showing as none sales order in NS... but it is backordered... the data is not
     * aligned". A completed item NetSuite has not billed is on a NetSuite line the run found (screened out, not billed):
     * the finding lists that order with its state, and never a sales order called NONE (the OMS read's "no id" sentinel).
     */
    @Test
    void aMissingRowListsTheOtherSidesRecordItFoundAndNoSentinel() {
        Map check = [checkId: "X", file1RecordType: "orderItem", file2RecordType: "salesOrderLine"]
        Map row = [type: "MISSING_IN_FILE_2", id: "M1167646\u001F01", data: [omsOrderId: "M1167646", netsuiteOrderId: "NONE"],
                   ids: [file2: [tranId: "SO7330652", internalId: "81049165"]],
                   systems: [[side: "FILE_2", presence: "EXCLUDED", state: "Pending Fulfillment"]]]
        List<Map> recs = AuditAutomationSupport.recordsOf(check, row, omsSource, nsSource)
        assertEquals([["orderItem", "M1167646/01", null], ["salesOrderLine", "SO7330652", "Pending Fulfillment"]],
                recs.collect { [it.recordType, it.recordId, it.recordStatus] })
    }

    // OC14 / S12 release gate: a duplicate's paired partner (DUPLICATE_IN_FILE_n_PAIRED) is recorded only by a link that names
    // it; a link that takes any type ignores it, so no existing audit grows findings when the compare starts writing them.
    @Test
    void aPairedPartnerRowIsRecordedOnlyByALinkThatNamesIt() {
        statement("TAUTO_RANY", AUDIT, "RANY")
        statement("TAUTO_RPAIR", AUDIT, "RPAIR")
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_DUPS", companyUserGroupId: TENANT, checkCode: "dups", label: "dups"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_DUPS", statementId: "TAUTO_RANY", companyUserGroupId: TENANT, sequenceNum: 1L])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_DUPS", statementId: "TAUTO_RPAIR", companyUserGroupId: TENANT,
                sequenceNum: 2L, diffTypes: "DUPLICATE_IN_FILE_1_PAIRED"])
        List<Map> found = AuditAutomationSupport.findingsFrom(ec, TENANT, [checkId: "TAUTO_DUPS"], new File(diff("paired", [
                row("DUPLICATE_IN_FILE_1_PAIRED", "D1", "paired with a key repeated in HotWax"),
                row("MISSING_IN_FILE_2", "M1", "missing in NetSuite")])), omsSource, nsSource, [:])
        assertEquals([["RANY", "M1"], ["RPAIR", "D1"]], found.collect { [it.statementCode, it.recordKey] },
                "the blank link takes the missing row, not the paired one; the named link takes the paired one")
        assertFalse(AuditAutomationSupport.matchesDiffType(null, "DUPLICATE_IN_FILE_2_PAIRED"))
        assertTrue(AuditAutomationSupport.matchesDiffType("", "DUPLICATE_IN_FILE_1"), "a plain duplicate is still any type's")
    }

    @Test
    void aLinkCanNameTheRulesWhoseMismatchesBreakItsStatement() {
        // DAR-BE-095: one compare, two field rules, two statements. A link's ruleIds picks its rule's FIELD_MISMATCH rows.
        statement("TAUTO_R14", AUDIT, "R14")
        statement("TAUTO_R13", AUDIT, "R13")
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_PAIR", companyUserGroupId: TENANT, checkCode: "memo-vs-replacement",
                label: "memo against replacement", file1RecordType: "creditMemo", file2RecordType: "salesOrder"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_PAIR", statementId: "TAUTO_R14", companyUserGroupId: TENANT,
                sequenceNum: 1L, diffTypes: "FIELD_MISMATCH", ruleIds: "RULE_SAME_CUSTOMER"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_PAIR", statementId: "TAUTO_R13", companyUserGroupId: TENANT,
                sequenceNum: 2L, diffTypes: "FIELD_MISMATCH", ruleIds: "RULE_NOT_OWN_ORIGINAL, RULE_OTHER"])
        Map customer = row("FIELD_MISMATCH", "80443722", "customer differs") + [ruleId: "RULE_SAME_CUSTOMER"]
        Map original = row("FIELD_MISMATCH", "80443999", "replacement is the original order") + [ruleId: "RULE_NOT_OWN_ORIGINAL"]
        Map amount = row("FIELD_MISMATCH", "80443000", "amount differs") + [ruleId: "RULE_AMOUNT"]
        List<Map> found = AuditAutomationSupport.findingsFrom(ec, TENANT, [checkId: "TAUTO_PAIR", file1RecordType: "creditMemo",
                file2RecordType: "salesOrder"], new File(diff("pair", [customer, original, amount])), nsSource, nsSource, [:])
        assertEquals([["R13", "80443999"], ["R14", "80443722"]], found.collect { [it.statementCode, it.recordKey] },
                "each rule's rows break only its statement; a rule no link names breaks nothing")
        assertEquals(true, AuditAutomationSupport.matches(null, "ANY_RULE"), "a blank ruleIds takes every rule")
    }

    @Test
    void aLinkToARuleByItsIdTakesTheRowsTheRuleRaisesUnderItsDrlName() {
        // DAR-BE-208 (Dolls Kill RS_100008, 2026-11-10: 20 rows, 0 findings). The links name the rules by entity id; a
        // rule saved before it had an id keeps the generator's `rule "FIELD_COMPARISON_n"` header, and its rows carry
        // that name. Each link takes only its own rule's rows.
        insert("darpan.rule.RuleSet", [ruleSetId: "TAUTO_RS_SHOP", ruleSetName: "Shopify vs HotWax", companyUserGroupId: TENANT])
        insert("darpan.rule.Rule", [ruleId: "TAUTO_RULE_PAID", ruleSetId: "TAUTO_RS_SHOP", sequenceNum: 10L, enabled: "Y",
                ruleLogic: idLessGeneratedRule(1)])
        insert("darpan.rule.Rule", [ruleId: "TAUTO_RULE_FULFILLED", ruleSetId: "TAUTO_RS_SHOP", sequenceNum: 20L, enabled: "Y",
                ruleLogic: idLessGeneratedRule(2)])
        // Another tenant's run of the same id-less names must lend none of them.
        insert("moqui.security.UserGroup", [userGroupId: "TAUTO_OTHER_TENANT", description: "Another tenant"])
        insert("darpan.rule.RuleSet", [ruleSetId: "TAUTO_RS_OTHER", ruleSetName: "Other", companyUserGroupId: "TAUTO_OTHER_TENANT"])
        insert("darpan.rule.Rule", [ruleId: "TAUTO_RULE_OTHER", ruleSetId: "TAUTO_RS_OTHER", sequenceNum: 10L, enabled: "Y",
                ruleLogic: idLessGeneratedRule(2)])
        statement("TAUTO_R3", AUDIT, "R3")
        statement("TAUTO_R4F", AUDIT, "R4F")
        insert("darpan.audit.AuditCheck", [checkId: "TAUTO_SHOP", companyUserGroupId: TENANT, checkCode: "shopify-vs-hotwax",
                label: "shopify vs hotwax", savedRunId: "TAUTO_RS_SHOP", file1RecordType: "order"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_SHOP", statementId: "TAUTO_R3", companyUserGroupId: TENANT,
                sequenceNum: 1L, diffTypes: "FIELD_MISMATCH", ruleIds: "TAUTO_RULE_PAID"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TAUTO_SHOP", statementId: "TAUTO_R4F", companyUserGroupId: TENANT,
                sequenceNum: 2L, diffTypes: "FIELD_MISMATCH", ruleIds: "TAUTO_RULE_FULFILLED"])
        Map unfulfilled = row("FIELD_MISMATCH", "7458485076225", "isFulfilled required by isCompleted") + [ruleId: "FIELD_COMPARISON_2"]
        Map byId = row("FIELD_MISMATCH", "7458299445505", "a parsed rule names itself by its id") + [ruleId: "TAUTO_RULE_FULFILLED"]
        Map stranger = row("FIELD_MISMATCH", "7460141957377", "no rule of this run") + [ruleId: "FIELD_COMPARISON_9"]
        Map check = [checkId: "TAUTO_SHOP", savedRunId: "TAUTO_RS_SHOP", file1RecordType: "order"]
        List<Map> found = AuditAutomationSupport.findingsFrom(ec, TENANT, check,
                new File(diff("shop", [unfulfilled, byId, stranger])), omsSource, omsSource, [:])
        assertEquals([["R4F", "7458299445505"], ["R4F", "7458485076225"]], found.collect { [it.statementCode, it.recordKey] },
                "in key order (H5)")

        // The run is read only as this tenant's: pointed at another tenant's run, the DRL name reaches nothing.
        assertEquals([:], AuditAutomationSupport.ruleNamesById(ec, TENANT, "TAUTO_RS_OTHER"))
        assertEquals(["TAUTO_RULE_OTHER"], AuditAutomationSupport.ruleNamesById(ec, "TAUTO_OTHER_TENANT", "TAUTO_RS_OTHER").keySet() as List)
        assertEquals(['FIELD_COMPARISON_1', 'say "hi"'],
                AuditAutomationSupport.drlRuleNames('rule "FIELD_COMPARISON_1"\nend\n  rule "say \\"hi\\""\nend'))
        assertEquals("any", AuditAutomationSupport.ruleIdsWithNames(null, [:]) ?: "any", "a blank ruleIds still takes every rule")
    }

    @Test
    void aRecordIsNamedByTheIdAPersonSearchesByAndOnlyOnTheSidesTheCheckNames() {
        // DAR-BE-095: the compare's key is the memo's internal id; the memo is CM7650999 to a person. The replacement
        // order's own id is not on the row, so a check that names no FILE_2 record type lists the memo alone.
        Map check = [checkId: "X", file1RecordType: "creditMemo", headlineTemplate: "Credit memo {creditMemo} and its replacement differ"]
        Map row = [type: "FIELD_MISMATCH", id: "80443722", data: [tranId: "CM7650999", internalId: "80443722"],
                   systems: [[side: "FILE_1", state: "Credit Memo : Fully Applied"]]]
        List<Map> recs = AuditAutomationSupport.recordsOf(check, row, nsSource, nsSource)
        assertEquals([["creditMemo", "CM7650999", "80443722", "Credit Memo : Fully Applied"]],
                recs.collect { [it.recordType, it.recordId, it.internalId, it.recordStatus] })
        assertEquals("Credit memo CM7650999 and its replacement differ", AuditAutomationSupport.headline(check, row, recs))
        // A check with no record types at all still lists both sides, as before.
        assertEquals(["record", "record"], AuditAutomationSupport.recordsOf([checkId: "Y"], [type: "RULE", id: "K1"], omsSource, nsSource)*.recordType)
    }

    @Test
    void aFindingNamesEveryRecordItsRowsIdsReach() {
        // DAR-BE-117: R13's mismatch row carries both records' ids. The memo and its replacement order are named by
        // their document numbers; the HotWax order each names follows once, the replacement's sentinel names none.
        Map check = [checkId: "X", file1RecordType: "creditMemo", file2RecordType: "replacementOrder"]
        Map row = [type: "FIELD_MISMATCH", id: "80852690", ids: AuditAutomationSupport.rowData(
                '{"file1":{"tranId":"CM7647980","internalId":"80852690","orderId":"M1085548"},' +
                '"file2":{"tranId":"SO761841","orderId":"NO_ORDER_ON_REPLACEMENT"}}')]
        assertEquals([["NETSUITE_SUITEQL", "creditMemo", "CM7647980", "80852690"],
                      ["NETSUITE_SUITEQL", "replacementOrder", "SO761841", null],
                      ["OMS", "order", "M1085548", null]],
                AuditAutomationSupport.recordsOf(check, row, nsSource, nsSource).collect { [it.systemEnumId, it.recordType, it.recordId, it.internalId] })

        // A NetSuite order names its HotWax order by name and id, its HotWax return, and its eTail (Shopify) order.
        List<Map> fromNs = AuditAutomationSupport.recordsOf([checkId: "Y", file2RecordType: "salesOrder"], [type: "MISSING_IN_FILE_1",
                id: "SO1", data: [tranId: "SO1", otherRef: "#GOR1", orderId: "M1", returnId: "M9", etailOrderId: "7156795932803"]],
                omsSource, nsSource)
        assertEquals([["NETSUITE_SUITEQL", "salesOrder", "SO1"], ["OMS", "order", "#GOR1"], ["OMS", "return", "M9"], ["SHOPIFY", "order", "7156795932803"]],
                fromNs.collect { [it.systemEnumId, it.recordType, it.recordId] })
        assertEquals("M1", fromNs[1].internalId)

        // A HotWax return names no HotWax record again, and its externalId is its Shopify RETURN, not an order.
        List<Map> fromOms = AuditAutomationSupport.recordsOf([checkId: "Z", file1RecordType: "return"], [type: "MISSING_IN_FILE_2",
                id: "M7", data: [returnId: "M7", externalId: "SR1", orderExternalId: "7156"]], omsSource, nsSource)
        assertEquals([["OMS_RETURNS_GQL", "return", "M7"], ["SHOPIFY", "order", "7156"]], fromOms.collect { [it.systemEnumId, it.recordType, it.recordId] })
        assertEquals([], AuditAutomationSupport.relatedRecords([returnId: "M7", externalId: "SR1"], "OMS_RETURNS_GQL"))
    }

    /**
     * DAR-UI-080 (Aditi: "the JSON should be comprehensive"; "bringing the needed info in the initial lookup"): a finding's
     * record keeps everything the check's read gave for it, the other side's record too when the run held one (R1: the
     * NetSuite line not billed, with its order's deposits); a record it only names (the Shopify order) has no data.
     */
    @Test
    void aRecordKeepsEverythingItsReadGave() {
        Map item = [omsOrderId: "M1167975", orderItemSeqId: "01", omsOrderName: "#GOR195470263", omsOrderStatusId: "ORDER_COMPLETED",
                    shopifyOrderId: "18954083434627"]
        Map line = [tranId: "SO7330484", internalId: "81049165", status: "F", deposits: [[tranId: "CD1", amount: "118", status: "Deposited"]]]
        List<Map> recs = AuditAutomationSupport.recordsOf([checkId: "X", file1RecordType: "orderItem", file2RecordType: "salesOrderLine"],
                [type: "MISSING_IN_FILE_2", id: "M1167975\u001F01", data: item,
                 ids: [file2: [tranId: "SO7330484", internalId: "81049165"]], sideRecords: [file2: line]], omsSource, nsSource)
        assertEquals([["orderItem", item], ["salesOrderLine", line], ["order", null]], recs.collect { [it.recordType, it.recordData] })
        assertEquals(["M1167975/01", "SO7330484", "18954083434627"], recs*.recordId)

        // DAR-UI-081 (R20 F-120759): a matched pair's mismatch keeps both orders whole, Shopify's statuses and HotWax's.
        Map shopify = [id: "18957767082115", displayFinancialStatus: "PAID", displayFulfillmentStatus: "UNFULFILLED", isFulfilled: "N"]
        Map oms = [orderId: "M1174087", orderName: "#GOR197395673", statusId: "ORDER_COMPLETED", isCompleted: "Y"]
        List<Map> pair = AuditAutomationSupport.recordsOf([checkId: "Y", file1RecordType: "order", file2RecordType: "order"],
                [type: "FIELD_MISMATCH", id: "18957767082115", ids: [file2: [orderName: "#GOR197395673", orderId: "M1174087"]],
                 sideRecords: [file1: shopify, file2: oms]], [systemEnumId: "SHOPIFY", fileSide: "FILE_1"], [systemEnumId: "OMS_GQL", fileSide: "FILE_2"])
        assertEquals([shopify, oms], pair*.recordData)
    }

    @Test
    void aShopifyAgainstHotWaxOrderFindingNamesTheShopifyIdTheOrderNameAndTheHcId() {
        // DAR-BE-125 (R20 F-120757, Aditi: "there should be a Order ID, Order Name, and HC ID"): the HotWax order is named
        // by its own name and id, not by the Shopify key the compare joined on, and the Shopify order is listed once.
        Map check = [checkId: "X", file1RecordType: "order", file2RecordType: "order"]
        Map row = [type: "FIELD_MISMATCH", id: "18957262782595", ids: AuditAutomationSupport.rowData(
                '{"file2":{"orderName":"#GOR197395235","orderId":"M1173432","externalId":"18957262782595"}}')]
        assertEquals([["SHOPIFY", "order", "18957262782595", null], ["OMS_GQL", "order", "#GOR197395235", "M1173432"]],
                AuditAutomationSupport.recordsOf(check, row, [systemEnumId: "SHOPIFY"], [systemEnumId: "OMS_GQL"])
                        .collect { [it.systemEnumId, it.recordType, it.recordId, it.internalId] })
    }

    @Test
    void aHeadlineCanNameTheRowsConclusion() {
        Map check = [checkId: "X", headlineTemplate: "RMA {recordKey}: {conclusion}"]
        assertEquals("RMA RMA348610: No address it came from", AuditAutomationSupport.headline(check,
                [type: "FINDING", id: "RMA348610", note: "n", conclusionLabel: "No address it came from"]))
    }

    @Test
    void aRecordCarriesItsInternalIdAndItsStatusInItsSystemsWords() {
        Map check = [checkId: "X", file1RecordType: "return", file2RecordType: "creditMemo"]
        List systems = [[side: "FILE_1", state: "Completed"], [side: "FILE_2", state: "Credit Memo : Open"]]
        // A value difference: both sides, the row's record is FILE_1's; FILE_2's internal key is not on the row.
        List<Map> both = AuditAutomationSupport.recordsOf(check, [type: "RULE", id: "M258615", systems: systems,
                data: AuditAutomationSupport.rowData('{"returnId":"M258615","internalId":"51000002"}')], omsSource, nsSource)
        assertEquals([["return", "51000002", "Completed"], ["creditMemo", null, "Credit Memo : Open"]],
                both.collect { [it.recordType, it.internalId, it.recordStatus] })
        // Missing in FILE_1: the row's record is FILE_2's.
        List<Map> second = AuditAutomationSupport.recordsOf(check, [type: "MISSING_IN_FILE_1", id: "CM-88213", systems: systems,
                data: [tranId: "CM-88213", internalId: "51000002"]], omsSource, nsSource)
        assertEquals([["creditMemo", "51000002", "Credit Memo : Open"]], second.collect { [it.recordType, it.internalId, it.recordStatus] })
        // No conclusions, no evidence: no status. An internal id equal to the id says nothing new.
        List<Map> bare = AuditAutomationSupport.recordsOf(check, [type: "MISSING_IN_FILE_2", id: "M1", data: [internalId: "M1"]],
                omsSource, nsSource)
        assertEquals([[null, null]], bare.collect { [it.internalId, it.recordStatus] })
        assertEquals(null, AuditAutomationSupport.rowData("not json"))
    }

    @Test
    void aFailureMessageIsSanitizedBeforeTheLedgerStoresIt() {
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-14", [], []), omsSource, nsSource,
                [recordCount: 1], null, null, new IllegalStateException("NetSuite 401 for apiToken=sk_live_secret, retry"))
        String readReason = reads(checkRun("2026-10-14").checkRunId as String)[1].reason as String
        assertFalse(readReason.contains("sk_live_secret"), readReason)
        assertTrue(readReason.contains("apiToken=***"), readReason)

        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-15", [], []), omsSource, nsSource,
                [recordCount: 1], [recordCount: 1], null, new IllegalStateException("password: hunter2 " + ("x" * 2000)))
        String notRun = checkRun("2026-10-15").reason as String
        assertFalse(notRun.contains("hunter2"), notRun.take(80))
        assertTrue(notRun.length() <= 1000, "length ${notRun.length()}")
    }

    @Test
    void theRunsOwnErrorsSurviveTheLedgerWrite() {
        ec.message.addError("the run's own error")
        AuditAutomationSupport.recordWindow(ec, automation, checks(), window("2026-10-20", [], []), omsSource, nsSource,
                [recordCount: 0], [recordCount: 0], null, null)
        assertEquals(["the run's own error"], ec.message.errors as List)
        ec.message.clearErrors()
        assertEquals("AUDCS_RAN", checkRun("2026-10-20").statusEnumId)
    }

    @Test
    void anAutomationWithNoAuditChecksIsUntouched() {
        assertEquals([], AuditAutomationSupport.checksFor(ec, [automationId: "SOME_OTHER", companyUserGroupId: TENANT]))
        assertEquals([], AuditAutomationSupport.checksFor(ec, [automationId: "TAUTO_AUTO", companyUserGroupId: "ANOTHER_TENANT"]),
                "another tenant's automation id finds nothing")
    }

    // -----------------------------------------------------------------------------------------------------------------

    private List<Map> checks() {
        return AuditAutomationSupport.checksFor(ec, automation)
    }

    private Map<String, Object> window(String day, List<String> file1Keys, List<String> file2Keys) {
        Map<String, Object> w = [auditId: AUDIT, auditPeriod: day.substring(0, 7), auditReportDate: Date.valueOf(day)] as Map<String, Object>
        File keys1 = new File(dir, "${day}-1.txt")
        File keys2 = new File(dir, "${day}-2.txt")
        keys1.text = file1Keys.join("\n")
        keys2.text = file2Keys.join("\n")
        w.auditFile1KeysOut = keys1.absolutePath
        w.auditFile2KeysOut = keys2.absolutePath
        return w
    }

    /** A row as the diff document on disk carries it (diffType / primaryId / message), not the compare's in-memory shape. */
    private static Map row(String type, String id, String note, String conclusion = null, boolean expected = false) {
        Map r = [diffType: type, compareScopeId: "S", objectType: "ORDER", primaryId: id, presentIn: "x", missingIn: "y",
                 data: "{}", message: note]
        if (conclusion) r.conclusion = [code: conclusion, label: conclusion, expected: expected]
        return r
    }

    private static Map withChecks(Map r) {
        ((Map) r.conclusion).checks = [[label: "The credit memo is open", value: "Credit Memo : Open", passed: true],
                                       [label: "More than \$5 unapplied", value: "6.19", passed: true]]
        return r
    }

    /** A diff document in the shape the compare writes: one row per line between the differences header and "]". */
    private String diff(String name, List<Map> rows) {
        File f = new File(dir, "${name}-diff.json")
        List<String> lines = ['{"summary":{},']
        lines << '"differences":['
        rows.eachWithIndex { Map r, int i -> lines << JsonOutput.toJson(r) + (i == rows.size() - 1 ? "]" : ",") }
        if (!rows) lines[-1] = '"differences":[]'
        lines << "}"
        f.text = lines.join("\n")
        return f.absolutePath
    }

    /** An execution row for a replay to name; its automation row is AutomationExecution*Tests' concern, so the FK is held off. */
    private void execution(String id, Timestamp startedDate) {
        Connection connection = ec.entity.getConnection(ec.entity.getEntityGroupName("darpan.reconciliation.ReconciliationAutomationExecution"))
        try {
            Statement statement = connection.createStatement()
            statement.execute("SET REFERENTIAL_INTEGRITY FALSE")
            try {
                ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.ReconciliationAutomationExecution",
                        [automationExecutionId: id, automationId: "TAUTO_AUTO", companyUserGroupId: TENANT, statusEnumId: "AUT_STAT_FAILED",
                         scheduledDate: startedDate, startedDate: startedDate])
            } finally {
                statement.execute("SET REFERENTIAL_INTEGRITY TRUE")
                statement.close()
            }
        } finally {
            connection.close()
        }
    }

    private Map checkRun(String day) {
        return ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", CHECK).condition("reportDate", Date.valueOf(day))
                .useCache(false).one().getMap()
    }

    private List reads(String checkRunId) {
        return ec.entity.find("darpan.audit.AuditSourceRead").condition("checkRunId", checkRunId).orderBy("readSeqId").useCache(false).list()
    }

    private Map finding(String key) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("checkId", CHECK).condition("recordKey", key).useCache(false).one().getMap()
    }

    private List records(String findingId) {
        return ec.entity.find("darpan.audit.AuditFindingRecord").condition("findingId", findingId).orderBy("recordSeqId").useCache(false).list()
    }

    private long count(String key) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("checkId", CHECK).condition("recordKey", key).count()
    }

    private static Timestamp at(String day, String time) {
        return Timestamp.from(LocalDateTime.parse("${day}T${time}").atZone(LA).toInstant())
    }

    private void statement(String id, String auditId, String code) {
        insert("darpan.audit.AuditStatement", [statementId: id, companyUserGroupId: TENANT, auditId: auditId, statementCode: code,
                categoryEnumId: "AUDC_REFUNDS_CREDITS", weightEnumId: "AUDSW_FIRM", statementText: "${code} text".toString()])
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
    }

    @Test
    void aMismatchValueIsOnlyAnAmountWhenItIsAPlausibleOne() {
        Map money = [amountCurrencyUomId: "USD"]
        assertEquals("64.80", AuditAutomationSupport.valueText(money, "64.8"))
        assertEquals("1e999999999", AuditAutomationSupport.valueText(money, "1e999999999"), "a huge exponent stays text, never expanded")
        assertEquals("abc", AuditAutomationSupport.valueText(money, "abc"))
        assertEquals("64.8", AuditAutomationSupport.valueText([:], "64.8"), "not a money check: as it came")
        assertEquals([:], AuditAutomationSupport.amountsOf(money, [type: "FIELD_MISMATCH", file1Value: "65", file2Value: "1E+500"]),
                "no evidence from an implausible value")
        assertEquals(new BigDecimal("65"), AuditAutomationSupport.amountsOf(money + [expectedSource: "a"],
                [type: "FIELD_MISMATCH", file1Value: "65", file2Value: "70.77"]).expectedAmount)
    }
}
