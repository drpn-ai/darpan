package darpan.audit

import darpan.query.QueryAfterRun
import darpan.reconciliation.automation.AutomationPeakGate
import darpan.reconciliation.support.SharedMoqui
import darpan.config.DarpanSettings
import darpan.peak.AllowanceSpec
import darpan.peak.PeakWindow
import darpan.reconciliation.automation.AutomationScheduler
import darpan.reconciliation.automation.RunAdmission
import darpan.reconciliation.notification.TenantNotificationSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-207 — send#AuditRunUpdate against real entities; the email caught by AuditRunUpdateSupport.sendEmail and the
 * chat post by the delivery hook.
 *
 * GORJANA has a "Month close" audit: R2 (orders) with three open unexplained findings, R8 (returns) with two returns
 * whose cause has a fix of its own, and R9 with none. One check feeds all three through automation TRU_AUTO. A run
 * digest sends to a chat space and two addresses.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditRunUpdateSmokeTests {

    private static final String LEDGER = "audit.AuditLedgerServices"
    private static final String SEND = "audit.AuditDigestServices.send#AuditRunUpdate"
    private static final String GORJANA = "GORJANA"
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")
    private static final String AUDIT = "TRU_AUDIT"
    private static final String CHECK = "TRU_CHK"
    private static final String AUTO = "TRU_AUTO"
    private static final String SPACE = "TRU_SPACE"
    private static final String HOOK = "https://chat.googleapis.com/v1/spaces/TRU/messages?key=k&token=t"

    private ExecutionContext ec
    private final List<Map> posts = Collections.synchronizedList([])
    private final List<Map> mails = Collections.synchronizedList([])
    private Closure realSendEmail
    private Closure realDispatch
    private LocalDate today
    private String period
    private int seq = 0

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-run-update")
        realSendEmail = AuditRunUpdateSupport.sendEmail
        realDispatch = AuditRunUpdateSupport.dispatch
        AuditRunUpdateSupport.sendEmail = { def ignoredEc, String to, Map body, List<Map> attachments ->
            mails << [to: to, body: body, attachments: attachments]
        }
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml")
        today = LocalDate.now(LA)
        period = today.toString().substring(0, 7)
        insert("moqui.security.UserGroup", [userGroupId: GORJANA, description: "Gorjana"])
        insert("darpan.auth.TenantSetting", [companyUserGroupId: GORJANA, timeZone: "America/Los_Angeles"])
        insert("darpan.reconciliation.TenantChatSpace", [chatSpaceId: SPACE, companyUserGroupId: GORJANA, spaceName: "Close",
                webhookUrl: HOOK, isActive: "Y"])
        insert("darpan.audit.Audit", [auditId: AUDIT, companyUserGroupId: GORJANA, auditCode: "month-close", auditName: "Month close",
                periodEnumId: "AUDP_MONTH"])
        insert("darpan.rule.RuleSet", [ruleSetId: "TRU_RS", companyUserGroupId: GORJANA])
        insert("darpan.reconciliation.ReconciliationAutomation", [automationId: AUTO, automationName: "Month close checks",
                companyUserGroupId: GORJANA, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "TRU_RS", windowTimeZone: "America/Los_Angeles"])
        insert("darpan.audit.AuditCheck", [checkId: CHECK, companyUserGroupId: GORJANA, checkCode: "close-checks", label: "Close checks",
                savedRunId: "TRU_RS", automationId: AUTO])
        [["R2", "AUDC_ORDERS", "Every order is billed."], ["R8", "AUDC_RETURNS", "Every return is credited."],
         ["R9", "AUDC_RETURNS", "Every exchange ships."]].eachWithIndex { List s, int i ->
            insert("darpan.audit.AuditStatement", [statementId: "TRU_${s[0]}".toString(), companyUserGroupId: GORJANA, auditId: AUDIT,
                    statementCode: s[0], categoryEnumId: s[1], weightEnumId: "AUDSW_FIRM", sequenceNum: (i + 1) as Long, statementText: s[2]])
            insert("darpan.audit.AuditStatementCheck", [checkId: CHECK, statementId: "TRU_${s[0]}".toString(), companyUserGroupId: GORJANA, sequenceNum: 1L])
        }
        // R8's cause has a fix of its own; {return} is a record's value, which a group's line cannot carry.
        insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Darpan conclusion"])
        insert("moqui.basic.Enumeration", [enumId: "TRU_RMA", enumTypeId: "DarpanConclusion", enumCode: "TRU_RMA",
                description: "Return has an RMA, no credit memo"])
        insert("darpan.rule.RuleSetCompareScope", [compareScopeId: "TRU_SCOPE", ruleSetId: "TRU_RS", companyUserGroupId: GORJANA])
        insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "TRU_SCOPE", sequenceNum: 1L, conclusionEnumId: "TRU_RMA",
                companyUserGroupId: GORJANA, fixActionTemplate: "Issue the credit memo in NetSuite {return}"])

        Date day = Date.valueOf(today)
        Timestamp stamp = new Timestamp(System.currentTimeMillis())
        Map run = call("${LEDGER}.record#CheckRun", [companyUserGroupId: GORJANA, checkId: CHECK, reportDate: day, runStamp: stamp,
                sourceReads: [[systemEnumId: "NETSUITE_SUITEQL", statusEnumId: "AUDSR_COMPLETE", recordCount: 50, readStamp: stamp]]])
        List findings = (1..3).collect { int i ->
            [statementCode: "R2", recordKey: "ORD-${i}".toString(), headline: "Order ${i} is not billed".toString(),
             records: [[systemEnumId: "OMS", recordType: "order", recordId: "#GOR${i}".toString(), internalId: "M${i}".toString()]]]
        } + (1..2).collect { int i ->
            [statementCode: "R8", recordKey: "RX-${i}".toString(), headline: "Return RX-${i} has no credit memo".toString(),
             conclusionEnumId: "TRU_RMA", records: [[systemEnumId: "OMS", recordType: "return", recordId: "RX-${i}".toString()]]]
        }
        call("${LEDGER}.record#CheckFindings", [companyUserGroupId: GORJANA, checkId: CHECK, reportDate: day, checkStamp: stamp,
                findings: findings])
        call("${LEDGER}.close#ResolvedFindings", [companyUserGroupId: GORJANA, checkId: CHECK, reportDate: day, checkStamp: stamp,
                checkStatusEnumId: run.checkStatusEnumId, examinedRecordKeys: findings*.recordKey])

        // GORJANA's people: two current members with email (one written in capitals, one membership ending next week),
        // a disabled account, a membership that ended, a member with no address, and a member of another tenant.
        member("TRU_ANA", "Ana@Gorjana.example", GORJANA, [:])
        member("TRU_BEN", "ben@gorjana.example", GORJANA, [thruDate: new Timestamp(System.currentTimeMillis() + 7L * 86400000)])
        member("TRU_OFF", "off@gorjana.example", GORJANA, [:], "Y")
        member("TRU_GONE", "gone@gorjana.example", GORJANA, [thruDate: new Timestamp(System.currentTimeMillis() - 86400000)])
        member("TRU_NOMAIL", null, GORJANA, [:])
        insert("moqui.security.UserGroup", [userGroupId: "KREWE", description: "Krewe"])
        member("TRU_KREWE", "kim@krewe.example", "KREWE", [:])
        // Darpan admins: one who is no member of GORJANA, and Ana, a member who is an admin as well.
        ["ADMIN", "DARPAN_SUPER_ADMIN"].each { insert("moqui.security.UserGroup", [userGroupId: it, description: it]) }
        member("TRU_ADM", "adm@drpn.example", "DARPAN_SUPER_ADMIN", [:])
        insert("moqui.security.UserGroupMember", [userGroupId: "ADMIN", userId: "TRU_ANA",
                fromDate: new Timestamp(System.currentTimeMillis() - 86400000)])
    }

    private void member(String userId, String email, String tenant, Map membership, String disabled = "N") {
        insert("moqui.security.UserAccount", [userId: userId, username: userId.toLowerCase(), emailAddress: email, disabled: disabled])
        insert("moqui.security.UserGroupMember", [userGroupId: tenant, userId: userId,
                fromDate: new Timestamp(System.currentTimeMillis() - 30L * 86400000)] + membership)
    }

    @AfterAll
    void cleanup() {
        TenantNotificationSupport.resetDeliveryHook()
        AuditRunUpdateSupport.sendEmail = realSendEmail
        AuditRunUpdateSupport.dispatch = realDispatch
        AutomationScheduler.setRunAdmission(null)
        DarpanSettings.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void reset() {
        ec.message.clearErrors()
        posts.clear()
        mails.clear()
        TenantNotificationSupport.setDeliveryHook { String ref, Map payload -> posts << [ref: ref, payload: payload]; return [ok: true, statusCode: 200] }
        ec.entity.find("darpan.audit.AuditDigest").deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", AUTO).deleteAll()
        insert("darpan.audit.AuditDigest", [auditDigestId: "TRU_RUN", companyUserGroupId: GORJANA, auditId: AUDIT, chatSpaceId: SPACE,
                emailAddresses: "close@gorjana.example, ops@gorjana.example", kindEnumId: "AUDDK_RUN", sendTime: "00:00", isActive: "Y"])
        execution("AUT_STAT_SUCCESS")
    }

    @AfterEach
    void restore() {
        TenantNotificationSupport.resetDeliveryHook()
        AutomationScheduler.setRunAdmission(null)
        AutomationPeakGate.setPeakWindowsLoader(null)
        AutomationPeakGate.setTenantZoneLoader(null)
        AutomationPeakGate.setPeakAllowancesLoader(null)
        removePeakAudit()
    }

    /** peakAudit()'s rows go after each test, so no active TRU_PEAK_* automation is left for a later scheduler scan. */
    private void removePeakAudit() {
        List<String> ids = ["TRU_PEAK_0755", "TRU_PEAK_0800"]
        ec.entity.find("darpan.audit.AuditStatementCheck").condition("statementId", "TRU_PEAK_R1").deleteAll()
        ec.entity.find("darpan.audit.AuditCheck").condition("checkId", EntityCondition.IN, ids.collect { it + "_CHK" }).deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", EntityCondition.IN, ids).deleteAll()
        ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", EntityCondition.IN, ids).deleteAll()
        ec.entity.find("darpan.audit.AuditStatement").condition("statementId", "TRU_PEAK_R1").deleteAll()
        ec.entity.find("darpan.audit.Audit").condition("auditId", "TRU_PEAK_AUDIT").deleteAll()
    }

    @Test
    void aCheckHeldForPeakHoursKeepsTheRunUpdateWaiting() {
        Map audit = peakAudit()
        AutomationPeakGate.setPeakWindowsLoader { def e, String t, LocalDate d ->
            [new PeakWindow("TRU_PEAK", "Black Friday", LocalDate.of(2026, 11, 24), LocalDate.of(2026, 12, 1),
                    LocalTime.of(8, 0), LocalTime.of(23, 0), [])]
        }
        AutomationPeakGate.setTenantZoneLoader { def e, String t -> LA }

        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 9, 30)),
                "the 08:00 check is held to 23:00: it will still run, so the run's update waits for it")
        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 23, 30)),
                "released at 23:00 and not yet submitted: still owed for twelve hours after its start")
    }

    // DAR-BE-378 (RAILS 2026-11-26): checks due 15:15 queued over an hour behind dead runs; at one hour the audit read as
    // finished and its update went out with them missing. A due check now holds the update for twelve hours.
    @Test
    void withNoPeakPeriodADueFireHoldsTheRunUpdateForTwelveHours() {
        Map audit = peakAudit()
        AutomationPeakGate.setPeakWindowsLoader { def e, String t, LocalDate d -> [] }
        AutomationPeakGate.setTenantZoneLoader { def e, String t -> LA }

        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 9, 30)),
                "due 08:00, 90 minutes ago and not yet submitted (the queue was full): still owed")
        assertTrue(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 20, 30)),
                "due twelve and a half hours ago and never submitted: no scheduler here (STILL_DUE_MS)")
    }

    // DAR-BE-433 (GORJANA 2026-11-25..30): a peak period's 1440-minute sync lag allowance holds each month-close fire a day,
    // so the run of the 11-29 fire finishes on 11-30 while the 11-30 fire is due and held to 12-01. That fire is the next run:
    // it must not keep this run's update back, or none goes out while the period lasts. DAR-BE-438: a fire reports the day
    // before it, so the run of the 11-29 fire is the 11-28 run, and the held 11-30 fire reports 11-29: the next run.
    @Test
    void aFireHeldPastTheRunsReportDayIsTheNextRunAndDoesNotHoldItsUpdate() {
        Map audit = peakAudit()
        gorjanaPeakHold(1440)

        assertTrue(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 10, 0), Date.valueOf("2026-11-28")),
                "the 11-30 08:00 fire reports 11-29, after the 11-28 run's day: the next run")
        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 10, 0), Date.valueOf("2026-11-29")),
                "the 11-29 run is the held 11-30 fire's own: its update waits for it")
        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 10, 0)),
                "with no report date, the run is the one today's fire reports (11-29): the held fire is its own")
    }

    // DAR-BE-433 review: the run's day may come as any java.util.Date (a Timestamp, a plain Date), not only java.sql.Date;
    // each is read as its instant's date in the tenant's zone (java.sql.Date has no instant: its own calendar date).
    @Test
    void theRunsDayIsReadFromAnyKindOfDate() {
        Map audit = peakAudit()
        gorjanaPeakHold(1440)
        Timestamp noonOf1128 = la(11, 28, 12, 0)

        assertTrue(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 10, 0), noonOf1128),
                "a Timestamp: 11-28 in Los Angeles")
        assertTrue(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 10, 0), new java.util.Date(noonOf1128.time)),
                "a plain java.util.Date: 11-28 in Los Angeles")
        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 10, 0), la(11, 29, 23, 0)),
                "a Timestamp late on 11-29 (07:00 on 11-30 UTC): 11-29 in Los Angeles, the held fire's own day, so it waits")
    }

    @Test
    void aFireHeldWithinTheSameMorningStillKeepsTheRunUpdateWaiting() {
        Map audit = peakAudit()
        gorjanaPeakHold(600)

        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 30, 9, 0), Date.valueOf("2026-11-29")),
                "the 11-30 08:00 fire waits for a 10-hour allowance to 10:00; it reports 11-29, this run's day, so the update waits")
    }

    @Test
    void anUpdateHeldBackOnlyByTheNextRunGoesOutOnce() {
        Timestamp now = new Timestamp(System.currentTimeMillis())
        insert("darpan.reconciliation.ReconciliationAutomation", [automationId: "TRU_AUTO2", automationName: "Held a day",
                companyUserGroupId: GORJANA, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "TRU_RS", isActive: "Y",
                windowTimeZone: "America/Los_Angeles", nextScheduledFireTime: new Timestamp(now.time - 60000)])
        insert("darpan.audit.AuditCheck", [checkId: "TRU_CHK2", companyUserGroupId: GORJANA, checkCode: "held-a-day", label: "Held",
                savedRunId: "TRU_RS", automationId: "TRU_AUTO2"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TRU_CHK2", statementId: "TRU_R9", companyUserGroupId: GORJANA, sequenceNum: 2L])
        LocalDate laToday = now.toInstant().atZone(LA).toLocalDate()
        AutomationPeakGate.setTenantZoneLoader { def e, String t -> LA }
        AutomationPeakGate.setPeakWindowsLoader { def e, String t, LocalDate d ->
            [new PeakWindow("TRU_PEAK", "Sale", laToday.minusDays(3), laToday.plusDays(3), null, null, [])]
        }
        // 2880, not 1440: the fire is a minute old, and two days keep its start past today whatever the clock reads.
        AutomationPeakGate.setPeakAllowancesLoader { def e, String t -> [TRU_AUTO2: new AllowanceSpec(15, [TRU_PEAK: 2880])] }
        try {
            assertEquals([[auditDigestId: "TRU_RUN", sent: true, reason: null]], send(AUTO),
                    "the only automation left is held past today: the next run, not this one")
            assertEquals(1, mails.size())
            assertEquals([[auditDigestId: "TRU_RUN", sent: false, reason: "ALREADY_SENT"]], send(AUTO), "the claim holds")
            assertEquals(1, mails.size())
        } finally {
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", "TRU_CHK2").deleteAll()
            ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TRU_CHK2").deleteAll()
            ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", "TRU_AUTO2").deleteAll()
        }
    }

    // DRP-169 (RAILS 2026-11-30): an execution that finished at 01:32 before the 01:45 morning read the audit as idle, because a
    // fire still to come was never owed, and its update claimed the day the morning reports. A fire due later today that
    // reports the run's day is that run's; tomorrow's fire, or one that reports another day, is not.
    @Test
    void aFireStillToComeTodayThatReportsTheRunsDayHoldsItsUpdate() {
        Map audit = peakAudit()
        AutomationPeakGate.setPeakWindowsLoader { def e, String t, LocalDate d -> [] }
        AutomationPeakGate.setTenantZoneLoader { def e, String t -> LA }

        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 7, 30), Date.valueOf("2026-11-27")),
                "08:00 today reports 11-27, the run's day: its update waits for it")
        assertFalse(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 7, 30)),
                "no report date: the run is the one today's fires report (11-27)")
        assertTrue(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 7, 30), Date.valueOf("2026-11-28")),
                "a play reports its own day (11-28): the 08:00 fire reports 11-27, another run")
        ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", "TRU_PEAK_0800")
                .updateAll([nextScheduledFireTime: la(11, 29, 8, 0), lastScheduledFireTime: la(11, 28, 8, 0)])
        assertTrue(AuditRunUpdateSupport.idle(ec, GORJANA, audit, "TRU_PEAK_0755", la(11, 28, 9, 30), Date.valueOf("2026-11-28")),
                "a play after the morning: tomorrow's fire reports the play's day but is tomorrow's run")
    }

    /** GORJANA's peak periods: peak hours 00:00-01:30 on 11-28..12-01, and both peak-close automations' sync pair allows
     *  15 minutes normally, periodMinutes in the period. The run that just finished is the 11-29 fire's; 11-30's is due. */
    private void gorjanaPeakHold(int periodMinutes) {
        AutomationPeakGate.setTenantZoneLoader { def e, String t -> LA }
        AutomationPeakGate.setPeakWindowsLoader { def e, String t, LocalDate d ->
            [new PeakWindow("TRU_PEAK", "Sale", LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 1),
                    LocalTime.of(0, 0), LocalTime.of(1, 30), [])]
        }
        AutomationPeakGate.setPeakAllowancesLoader { def e, String t ->
            [TRU_PEAK_0755: new AllowanceSpec(15, [TRU_PEAK: periodMinutes]), TRU_PEAK_0800: new AllowanceSpec(15, [TRU_PEAK: periodMinutes])]
        }
        [["TRU_PEAK_0755", 7, 55], ["TRU_PEAK_0800", 8, 0]].each { List a ->
            insert("darpan.reconciliation.ReconciliationAutomation", [automationId: a[0],
                    lastScheduledFireTime: la(11, 29, a[1] as int, a[2] as int), nextScheduledFireTime: la(11, 30, a[1] as int, a[2] as int)])
        }
    }

    /** A second audit of GORJANA: two checks through two automations due 07:55 and 08:00 Los Angeles on Nov 28. */
    private Map peakAudit() {
        insert("darpan.audit.Audit", [auditId: "TRU_PEAK_AUDIT", companyUserGroupId: GORJANA, auditCode: "peak-close",
                auditName: "Peak close", periodEnumId: "AUDP_MONTH"])
        insert("darpan.audit.AuditStatement", [statementId: "TRU_PEAK_R1", companyUserGroupId: GORJANA, auditId: "TRU_PEAK_AUDIT",
                statementCode: "R1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "Every order is billed."])
        [["TRU_PEAK_0755", 7, 55], ["TRU_PEAK_0800", 8, 0]].each { List a ->
            insert("darpan.reconciliation.ReconciliationAutomation", [automationId: a[0], automationName: a[0],
                    companyUserGroupId: GORJANA, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "TRU_RS",
                    windowTimeZone: "America/Los_Angeles", isActive: "Y", scheduleExpr: "0 ${a[2]} ${a[1]} * * ?".toString(),
                    nextScheduledFireTime: la(11, 28, a[1] as int, a[2] as int),
                    lastScheduledFireTime: la(11, 27, a[1] as int, a[2] as int)])
            insert("darpan.audit.AuditCheck", [checkId: "${a[0]}_CHK".toString(), companyUserGroupId: GORJANA,
                    checkCode: "${a[0]}".toLowerCase().replace('_', '-'), label: a[0], savedRunId: "TRU_RS", automationId: a[0]])
            insert("darpan.audit.AuditStatementCheck", [checkId: "${a[0]}_CHK".toString(), statementId: "TRU_PEAK_R1",
                    companyUserGroupId: GORJANA, sequenceNum: 1L])
        }
        return [auditId: "TRU_PEAK_AUDIT", companyUserGroupId: GORJANA]
    }

    private static Timestamp la(int month, int day, int hour, int minute) {
        Timestamp.from(ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, LA).toInstant())
    }

    @Test
    void theWholeRunGoesOutOnceByEmailWithACsvPerRuleAndASummaryCard() {
        assertEquals([[auditDigestId: "TRU_RUN", sent: true, reason: null]], send(AUTO))

        assertEquals(1, mails.size())
        Map mail = mails[0]
        assertEquals("adm@drpn.example,ana@gorjana.example,ben@gorjana.example,close@gorjana.example,ops@gorjana.example", mail.to,
                "the members and admins, and the digest's addresses as well")
        assertTrue((mail.body.runSubject as String).startsWith("Gorjana Month close, "), mail.body.runSubject as String)
        assertTrue((mail.body.runSubject as String).endsWith(": 5 open findings"), mail.body.runSubject as String)
        List<Map> attachments = mail.attachments as List<Map>
        assertEquals(["gorjana-month-close-${period}-R2.csv".toString(), "gorjana-month-close-${period}-R8.csv".toString()],
                attachments*.fileName, "one per rule with open findings; R9 has none")
        List<String> r8 = (attachments[1].contentText as String).split("\r\n") as List<String>
        assertEquals(3, r8.size(), "header and the two returns")
        assertTrue(r8[1].startsWith("R8,\"Return has an RMA, no credit memo\",F-"), r8[1])
        assertTrue(r8[1].contains(",RX-1,"), r8[1])
        assertTrue(r8[1].endsWith(",Issue the credit memo in NetSuite"), "the cause's fix, its record placeholder cut: ${r8[1]}")
        String html = mail.body.runHtml as String
        assertTrue(html.contains(">Issue the credit memo in NetSuite</div>"), "no writer installed: each cause's own fix")
        assertTrue(html.contains("M1 #GOR1, M2 #GOR2, M3 #GOR3"), "R2's orders by HotWax id and name")
        assertTrue((mail.body.runText as String).contains("Open 5 · New 5 · Fixed 0"), mail.body.runText as String)

        assertEquals(1, posts.size())
        assertEquals(HOOK, posts[0].ref)
        Map card = ((posts[0].payload.cardsV2 as List<Map>)[0].card) as Map
        assertEquals("Gorjana · Month close", card.header.title)
        assertEquals(1, (card.sections as List).size(), "a summary, no rule sections")

        assertEquals([[auditDigestId: "TRU_RUN", sent: false, reason: "ALREADY_SENT"]], send(AUTO), "the same run is not sent twice")
        assertEquals(1, mails.size())
    }

    // DRP-183: the checks a run played are read off the executions behind its check runs. Only when every one is a play of
    // some checks (auditPlayChecks) is the run scoped; a morning or a whole-audit play (blank) is every check.
    @Test
    void aRunIsScopedToItsPlayedChecksOnlyWhenEveryExecutionBehindItWasAScopedPlay() {
        Map audit = ec.entity.find("darpan.audit.Audit").condition("auditId", AUDIT).one().getMap()
        Date day = Date.valueOf(today)
        def checkRun = ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", CHECK).condition("reportDate", day).one()
        try {
            assertNull(AuditPlay.playedChecks(ec, GORJANA, audit, day, period), "a run row with no execution: every check")

            execution("AUT_STAT_SUCCESS", [automationExecutionId: "TRU_EX_PLAY", auditPlayChecks: "close-checks,late-checks"])
            checkRun.set("automationExecutionId", "TRU_EX_PLAY").update()
            assertEquals(["close-checks", "late-checks"] as Set, AuditPlay.playedChecks(ec, GORJANA, audit, day, period))
            assertNull(AuditPlay.playedChecks(ec, GORJANA, audit, Date.valueOf(today.minusDays(1)), period), "another day: no run rows")

            execution("AUT_STAT_SUCCESS", [automationExecutionId: "TRU_EX_MORNING"])
            checkRun.set("automationExecutionId", "TRU_EX_MORNING").update()
            assertNull(AuditPlay.playedChecks(ec, GORJANA, audit, day, period), "a morning (or a whole-audit play) is every check")
        } finally {
            checkRun.set("automationExecutionId", null).update()
        }
    }

    @Test
    void anAuditStillRunningSendsNothing() {
        execution("AUT_STAT_RUNNING")
        assertEquals("RUN_NOT_DONE", send(AUTO)[0].reason)
        execution("AUT_STAT_PENDING", [nextRetryDate: new Timestamp(System.currentTimeMillis() + 60000)])
        assertEquals("RUN_NOT_DONE", send(AUTO)[0].reason, "a retry still to come")
        assertEquals([], mails)
        assertEquals([], posts)
    }

    @Test
    void anAutomationStillWaitingForASlotKeepsTheRunOpenButTheFinishingOneDoesNot() {
        // An executor that never runs: the run holds its slot, as one does between admission and its execution row.
        RunAdmission admission = new RunAdmission(4, 4, 100, { -> 0 }, { Runnable ignored -> } as Executor)
        AutomationScheduler.setRunAdmission(admission)
        admission.submit(GORJANA, AutomationScheduler.admissionLabel(AUTO), { -> } as Runnable)
        assertEquals("RUN_NOT_DONE", send("TRU_OTHER")[0].reason)
        assertEquals(true, send(AUTO)[0].sent, "the execution that just finished does not wait for itself")
    }

    @Test
    void anAutomationDueAndNotYetSubmittedKeepsTheRunOpenUnlessNoSchedulerRuns() {
        insert("darpan.reconciliation.ReconciliationAutomation", [automationId: "TRU_AUTO2", automationName: "More checks",
                companyUserGroupId: GORJANA, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "TRU_RS", isActive: "Y",
                nextScheduledFireTime: new Timestamp(System.currentTimeMillis() - 4 * 60000)])
        insert("darpan.audit.AuditCheck", [checkId: "TRU_CHK2", companyUserGroupId: GORJANA, checkCode: "more-checks", label: "More",
                savedRunId: "TRU_RS", automationId: "TRU_AUTO2"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TRU_CHK2", statementId: "TRU_R9", companyUserGroupId: GORJANA, sequenceNum: 2L])
        try {
            assertEquals("RUN_NOT_DONE", send(AUTO)[0].reason, "the scan defers it to its next tick")
            insert("darpan.reconciliation.ReconciliationAutomation", [automationId: "TRU_AUTO2",
                    nextScheduledFireTime: new Timestamp(System.currentTimeMillis() - 3 * 3600000)])
            assertEquals("RUN_NOT_DONE", send(AUTO)[0].reason, "due three hours ago and not submitted: still owed (DAR-BE-378)")
            insert("darpan.reconciliation.ReconciliationAutomation", [automationId: "TRU_AUTO2",
                    nextScheduledFireTime: new Timestamp(System.currentTimeMillis() - 13 * 3600000)])
            assertEquals(true, send(AUTO)[0].sent, "due thirteen hours ago: no scheduler runs here")
        } finally {
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", "TRU_CHK2").deleteAll()
            ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TRU_CHK2").deleteAll()
        }
    }

    @Test
    void twoExecutionsFinishingTogetherSendOnceEvenWithNoDigestRowYet() {
        ec.entity.find("darpan.audit.AuditDigest").deleteAll()
        CountDownLatch start = new CountDownLatch(1)
        List<Map> outcomes = Collections.synchronizedList([])
        List<Thread> threads = (1..2).collect {
            Thread.start {
                def threadEc = ec.factory.getExecutionContext()
                threadEc.user.loginAnonymousIfNoUser()
                try {
                    start.await()
                    // As the background call runs: the service, on a thread with no user.
                    outcomes.addAll(threadEc.service.sync().name(SEND).parameters([companyUserGroupId: GORJANA, auditId: AUDIT,
                            reportDate: Date.valueOf(today), period: period, finishedAutomationId: AUTO]).call().outcomes as List<Map>)
                } finally {
                    threadEc.destroy()
                }
            }
        }
        start.countDown()
        threads*.join(60000)
        assertEquals(1, mails.size(), "${outcomes}")
        assertEquals("adm@drpn.example,ana@gorjana.example,ben@gorjana.example", mails[0].to)
        assertEquals([false, true], outcomes*.sent.sort())
        assertEquals("ALREADY_SENT", outcomes.find { !it.sent }.reason)

        // DAR-BE-378: a later execution the same morning (a late check) sends no second update: one a morning.
        execution("AUT_STAT_SUCCESS", [completedDate: new Timestamp(System.currentTimeMillis() + 5000)])
        assertEquals("ALREADY_SENT", send(AUTO)[0].reason)
        assertEquals(1, mails.size())
    }

    @Test
    void withoutTheOptionalWriterThereAreNoWordsAndTheHookAsksOnlyForAnAuditRun() {
        // darpan-agent may be installed beside core here; the agent is off in tests, so either way there are no words.
        assertEquals([:], AuditRunUpdateSupport.words(ec, GORJANA, [:]))

        List<Map> asked = []
        AuditRunUpdateSupport.dispatch = { def ignoredEc, Map params -> asked << params }
        try {
            def automation = ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", AUTO).one()
            AuditRunUpdateSupport.afterExecution(ec, automation, [auditVerifyKeys: ["RX-1"]], null)
            assertEquals([], asked, "a verify is not a run")
            AuditRunUpdateSupport.afterExecution(ec, automation, [:], [auditId: AUDIT, auditReportDate: Date.valueOf(today), auditPeriod: period])
            assertEquals([[companyUserGroupId: GORJANA, auditId: AUDIT, reportDate: Date.valueOf(today), period: period,
                           finishedAutomationId: AUTO]], asked)
            AuditRunUpdateSupport.afterExecution(ec, automation, [:], null)
            assertEquals(AUDIT, asked[1].auditId, "a failed execution still asks, its audit found from its checks")
            ec.entity.find("darpan.audit.AuditDigest").deleteAll()
            AuditRunUpdateSupport.afterExecution(ec, automation, [:], [auditId: AUDIT])
            assertEquals(3, asked.size(), "no run digest: on by default")
            insert("darpan.audit.AuditDigest", [auditDigestId: "TRU_RUN", companyUserGroupId: GORJANA, auditId: AUDIT,
                    kindEnumId: "AUDDK_RUN", sendTime: "00:00", isActive: "N"])
            AuditRunUpdateSupport.afterExecution(ec, automation, [:], [auditId: AUDIT])
            assertEquals(3, asked.size(), "turned off for this audit: nothing asked")
        } finally {
            AuditRunUpdateSupport.dispatch = realDispatch
        }
    }

    @Test
    void withNoDigestTheUpdateGoesToEveryCurrentMemberOnceAndAnInactiveDigestTurnsItOff() {
        assertEquals(["ana@gorjana.example", "ben@gorjana.example"], AuditRunUpdateSupport.tenantMemberEmails(ec, GORJANA),
                "lowercased; disabled, ended, address-less and other tenants' people left out")
        assertEquals(["adm@drpn.example", "ana@gorjana.example", "ben@gorjana.example"], AuditRunUpdateSupport.defaultRecipients(ec, GORJANA),
                "a Darpan admin who is no member is added; Ana, member and admin, once")
        ec.entity.find("darpan.audit.AuditDigest").deleteAll()
        assertEquals([[auditDigestId: "RUN_${AUDIT}".toString(), sent: true, reason: null]], send(AUTO))
        assertEquals(1, mails.size())
        assertEquals("adm@drpn.example,ana@gorjana.example,ben@gorjana.example", mails[0].to)
        assertEquals([], posts, "no digest, no chat space")
        assertEquals("Y", ec.entity.find("darpan.audit.AuditDigest").condition("auditDigestId", "RUN_${AUDIT}".toString()).one().isActive,
                "a default digest now holds the run's claim")
        assertEquals("ALREADY_SENT", send(AUTO)[0].reason)

        ec.entity.find("darpan.audit.AuditDigest").deleteAll()
        insert("darpan.audit.AuditDigest", [auditDigestId: "TRU_RUN", companyUserGroupId: GORJANA, auditId: AUDIT, chatSpaceId: SPACE,
                emailAddresses: "close@gorjana.example", kindEnumId: "AUDDK_RUN", sendTime: "00:00", isActive: "N"])
        execution("AUT_STAT_SUCCESS", [completedDate: new Timestamp(System.currentTimeMillis() + 5000)])
        assertEquals([], send(AUTO), "off for this audit")
        assertEquals(1, mails.size())
        assertEquals(1L, ec.entity.find("darpan.audit.AuditDigest").count(), "no default digest made beside it")
    }

    // DAR-BE-397 (Aditi 2026-11-27): a digest's typed address that belongs to a disabled account is never mailed; an
    // address with no account stays, and case does not hide it.
    @Test
    void aDigestAddressOfADisabledAccountIsNeverMailed() {
        assertEquals(["ops@gorjana.example", "stranger@elsewhere.example"],
                AuditDigestSupport.withoutDisabled(ec, ["Off@Gorjana.example", "ops@gorjana.example", "stranger@elsewhere.example"]),
                "off@ is TRU_OFF's (disabled); a person with no account stays")
        assertEquals([], AuditDigestSupport.withoutDisabled(ec, []))
        ec.entity.find("darpan.audit.AuditDigest").deleteAll()
        insert("darpan.audit.AuditDigest", [auditDigestId: "TRU_RUN", companyUserGroupId: GORJANA, auditId: AUDIT, chatSpaceId: SPACE,
                emailAddresses: "OFF@gorjana.example, ops@gorjana.example", kindEnumId: "AUDDK_RUN", sendTime: "00:00", isActive: "Y"])
        assertEquals(true, send(AUTO)[0].sent)
        assertEquals(1, mails.size())
        assertFalse((mails[0].to as String).toLowerCase().contains("off@gorjana.example"), mails[0].to as String)
        assertTrue((mails[0].to as String).contains("ops@gorjana.example"), mails[0].to as String)
    }

    // DAR-BE-358: with Darpan's address set, the run also sends it one CSV of every Unexplained finding (R2's three; R8's
    // two have a cause), apart from the tenant's email; an audit whose update is off still sends it; never twice a run.
    @Test
    void darpanGetsOneUnexplainedCsvPerRunEvenWhenTheRunUpdateIsOff() {
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(AuditRunUpdateSupport.UNEXPLAINED_TO): [settingValue: "Review@drpn.example, nope"]] as Map<String, Map> }
        try {
            assertEquals([[auditDigestId: "TRU_RUN", sent: true, reason: null]], send(AUTO))
            assertEquals(2, mails.size(), "the tenant's run email and Darpan's own")
            Map own = mails.find { it.to == "review@drpn.example" }
            assertTrue(own != null, "to the setting's valid address only: ${mails*.to}")
            assertFalse((mails.find { it != own }.to as String).contains("review@"), "never added to the tenant's email")
            assertEquals("Gorjana Month close: 3 Unexplained findings", own.body.runSubject)
            List<Map> files = own.attachments as List<Map>
            assertEquals(["gorjana-month-close-${today}-unexplained.csv".toString()], files*.fileName)
            List<String> rows = (files[0].contentText as String).split("\r\n") as List<String>
            assertEquals(4, rows.size(), "header and R2's three findings")
            assertTrue(rows[1].startsWith("${GORJANA},${AUDIT},R2,".toString()), rows[1])
            assertEquals("ALREADY_SENT", send(AUTO)[0].reason)
            assertEquals(2, mails.size(), "not again for the same run")

            ec.entity.find("darpan.audit.AuditDigest").condition("auditDigestId", "TRU_RUN").updateAll([isActive: "N"])
            execution("AUT_STAT_SUCCESS", [completedDate: new Timestamp(System.currentTimeMillis() + 5000)])
            assertEquals([], send(AUTO), "the tenant's update is off")
            assertEquals(2, mails.size(), "DAR-BE-378: a later execution the same morning is the same run: no second CSV")
        } finally {
            DarpanSettings.resetForTests()
        }
    }

    // DRP-227 (DAR-BE-397): the Unexplained CSV's setting may name a disabled account; that address is never mailed, and a
    // setting with nobody else left sends no CSV at all.
    @Test
    void unexplainedCsvNeverGoesToADisabledAccount() {
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(AuditRunUpdateSupport.UNEXPLAINED_TO): [settingValue: "review@drpn.example, OFF@gorjana.example"]] as Map<String, Map> }
        try {
            send(AUTO)
            assertEquals(["review@drpn.example"], mails.findAll { it.body.runSubject?.toString()?.contains("Unexplained") }*.to,
                    "off@ is TRU_OFF's (disabled)")
        } finally {
            DarpanSettings.resetForTests()
        }
    }

    @Test
    void unexplainedCsvWithOnlyADisabledAddressIsNotSent() {
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(AuditRunUpdateSupport.UNEXPLAINED_TO): [settingValue: "off@gorjana.example"]] as Map<String, Map> }
        try {
            assertEquals(true, send(AUTO)[0].sent, "the tenant's own update still goes")
            assertEquals(1, mails.size(), "no CSV to a disabled account: ${mails*.to}")
            assertFalse((mails[0].to as String).contains("off@"), mails[0].to as String)
        } finally {
            DarpanSettings.resetForTests()
        }
    }

    // DAR-BE-361: the Unexplained CSV keeps an acknowledged finding, marked "yes" with its note; the tenant's own per-rule
    // CSVs and groups leave it out, and the run email says "1 acknowledged" once.
    @Test
    void unexplainedCsvCarriesAcknowledgement() {
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(AuditRunUpdateSupport.UNEXPLAINED_TO): [settingValue: "review@drpn.example"]] as Map<String, Map> }
        def finding = ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", GORJANA)
                .condition("headline", "Order 1 is not billed").one()
        insert("darpan.audit.AuditFindingAcknowledgement", [findingId: finding.findingId, companyUserGroupId: GORJANA,
                note: "Known: the 3PL is late", acknowledgedStamp: new Timestamp(System.currentTimeMillis()),
                remindDate: Date.valueOf(today.plusDays(5))])
        try {
            send(AUTO)
            Map own = mails.find { it.to == "review@drpn.example" }
            List<String> rows = ((own.attachments as List<Map>)[0].contentText as String).split("\r\n") as List<String>
            assertEquals(4, rows.size(), "the acknowledged finding stays in the Unexplained CSV")
            assertTrue(rows[0].endsWith(",acknowledged,acknowledgement note"), rows[0])
            assertEquals(1, rows.count { it.endsWith(",yes,Known: the 3PL is late") }, rows.toString())
            assertEquals(2, rows.count { it.endsWith(",,") }, "the others have neither")
            Map tenantMail = mails.find { it.to != "review@drpn.example" }
            Map r2 = (tenantMail.attachments as List<Map>).find { it.fileName.contains("-R2.csv") }
            assertEquals(3, (r2.contentText as String).split("\r\n").length, "R2's own CSV: header and the two not acknowledged")
            assertTrue((tenantMail.body.runText as String).contains("1 acknowledged"), tenantMail.body.runText as String)
        } finally {
            ec.entity.find("darpan.audit.AuditFindingAcknowledgement").condition("findingId", finding.findingId).deleteAll()
            DarpanSettings.resetForTests()
        }
    }

    @Test
    void aDigestAddressThatIsNotOneIsLeftOut() {
        assertEquals(["close@gorjana.example", "ap@gorjana.example"],
                AuditRunUpdateSupport.extraEmails([auditDigestId: "X", emailAddresses: "Close@Gorjana.example; not-an-address, ap@gorjana.example, close@gorjana.example"]))
    }

    @Test
    void aRunDigestIsNeverSentOnTheClock() {
        Map out = call("audit.AuditDigestServices.send#DueAuditDigests", [nowStamp: new Timestamp(System.currentTimeMillis())])
        assertFalse((out.outcomes as List<Map>)*.auditDigestId.contains("TRU_RUN"))
        assertEquals([], mails)
    }

    @Test
    void theEmailScreenPassesTheBuiltHtmlAndTextThroughUnescaped() {
        ec.context.push()
        try {
            ec.context.put("runHtml", "<p style=\"color:#202124;\">5 &amp; more</p>")
            ec.context.put("runText", "Open 5 & more")
            String html = ec.screen.makeRender().rootScreen("component://darpan/screen/email/AuditRun.xml").webappName("webroot")
                    .renderMode("html").render()
            String text = ec.screen.makeRender().rootScreen("component://darpan/screen/email/AuditRun.xml").webappName("webroot")
                    .renderMode("text").render()
            assertEquals("<p style=\"color:#202124;\">5 &amp; more</p>", html.trim())
            assertEquals("Open 5 & more", text.trim())
        } finally {
            ec.context.pop()
        }
    }

    // DAR-BE-449: a done run makes the audit's after-audit query schedules due, once a run, even with the update off;
    // a run still going, a paused schedule and another audit's schedule are left alone.
    @Test
    void aDoneRunMakesItsAfterAuditQuerySchedulesDueOnceEvenWithTheUpdateOff() {
        insert("jexl.script.UserScript", [userScriptId: "TRU_Q", companyUserGroupId: GORJANA, scriptName: "Backordered SKUs",
                scriptProfile: "QUERY", scriptBody: "'x'", isActive: "Y", ownerUserId: "TRU_ANA"])
        Map base = [userScriptId: "TRU_Q", companyUserGroupId: GORJANA, cronExpression: QueryAfterRun.NEVER_CRON,
                    timeZone: "America/Los_Angeles", ownerUserId: "TRU_ANA", nextRunDate: null]
        insert("jexl.script.UserScriptDeployment", base + [scriptDeploymentId: "TRU_QS", afterAuditId: AUDIT, isActive: "Y"])
        insert("jexl.script.UserScriptDeployment", base + [scriptDeploymentId: "TRU_QS_OFF", afterAuditId: AUDIT, isActive: "N"])
        insert("jexl.script.UserScriptDeployment", base + [scriptDeploymentId: "TRU_QS_OTHER", afterAuditId: "TRU_PEAK_AUDIT", isActive: "Y"])
        Closure<Timestamp> due = { String id ->
            ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", id).useCache(false).one().nextRunDate as Timestamp
        }
        try {
            ec.entity.find("darpan.audit.AuditDigest").condition("auditDigestId", "TRU_RUN").updateAll([isActive: "N"])
            execution("AUT_STAT_RUNNING")
            assertEquals([], send(AUTO), "the update is off")
            assertNull(due("TRU_QS"), "a run still going fires nothing")

            ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", AUTO)
                    .condition("statusEnumId", "AUT_STAT_RUNNING").deleteAll()
            assertEquals([], send(AUTO))
            Timestamp first = due("TRU_QS")
            assertNotNull(first, "the done run made it due")
            assertNull(due("TRU_QS_OFF"))
            assertNull(due("TRU_QS_OTHER"))
            assertEquals("${today}|${period}".toString(), ec.entity.find("jexl.script.UserScriptDeployment")
                    .condition("scriptDeploymentId", "TRU_QS").useCache(false).one().lastAuditRunStamp)

            ec.entity.find("jexl.script.UserScriptDeployment").condition("scriptDeploymentId", "TRU_QS").updateAll([nextRunDate: null])
            send(AUTO)
            assertNull(due("TRU_QS"), "the same run fires it once")
            assertEquals([], mails)
        } finally {
            ec.entity.find("jexl.script.UserScriptDeployment").condition("userScriptId", "TRU_Q").deleteAll()
            ec.entity.find("jexl.script.UserScript").condition("userScriptId", "TRU_Q").deleteAll()
        }
    }

    private List<Map> send(String finishedAutomationId) {
        Map out = call(SEND, [companyUserGroupId: GORJANA, auditId: AUDIT, reportDate: Date.valueOf(today), period: period,
                              finishedAutomationId: finishedAutomationId])
        return out.outcomes as List<Map>
    }

    private void execution(String status, Map extra = [:]) {
        Timestamp now = new Timestamp(System.currentTimeMillis())
        insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "TRU_EX_${seq++}".toString(),
                automationId: AUTO, companyUserGroupId: GORJANA, statusEnumId: status, scheduledDate: now,
                completedDate: status == "AUT_STAT_SUCCESS" ? now : null] + extra)
    }

    private Map call(String name, Map params) {
        def ledger = AuditLedgerTestCalls.legacy(ec, name, params)
        Map out = ledger != null ? ledger.call() : ec.service.sync().name(name).parameters(params).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return out
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
    }
}
