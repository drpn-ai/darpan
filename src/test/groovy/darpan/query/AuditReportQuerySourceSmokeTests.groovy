package darpan.query

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.ZoneId

import static darpan.query.QueryTestSupport.EDITOR_ID
import static darpan.query.QueryTestSupport.GORJANA
import static darpan.query.QueryTestSupport.KREWE
import static darpan.query.QueryTestSupport.insert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-458: the auditReport source reads one audit's latest morning — its run, its statements as the report shows them
 * with settledThru, and every finding still open (any period) plus the ones fixed that morning, with records, history,
 * cause and fix — for the query's tenant only.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditReportQuerySourceSmokeTests {
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")
    private static final String AUD = "QR_AUD"
    private ExecutionContext ec

    private static Timestamp at(String day, String time) { Timestamp.from(LocalDateTime.parse("${day}T${time}").atZone(LA).toInstant()) }

    @BeforeAll
    void setup() {
        ec = QueryTestSupport.boot("query-audit-report")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml", "component://darpan/data/DarpanSystemSourceSeedData.xml")
        insert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
        insert(ec, "moqui.basic.Enumeration", [enumId: "QR_CONC_UNSYNCED", enumTypeId: "DarpanConclusion", enumCode: "ORDER_NOT_SYNCED", description: "Order not synced"])
        insert(ec, "darpan.auth.TenantSetting", [companyUserGroupId: KREWE, timeZone: "America/Los_Angeles"])
        insert(ec, "darpan.audit.Audit", [auditId: AUD, companyUserGroupId: KREWE, auditCode: "month-close", auditName: "Month close", periodEnumId: "AUDP_MONTH",
                scheduleActive: "Y", scheduleTime: "06:00", scheduleTimeZone: "America/Los_Angeles"])
        statement("QR_S7", "R7", 1, "Every order HotWax approves reaches NetSuite within a day.", "Y")
        statement("QR_S1", "R1", 2, "Every item HotWax completes is invoiced in NetSuite.", "Y")
        statement("QR_S9", "R9", 3, "A statement switched off.", "N")
        insert(ec, "darpan.rule.RuleSet", [ruleSetId: "QR_RS7", companyUserGroupId: KREWE, ruleSetName: "Orders HotWax vs NetSuite"])
        check("QR_C7", "orders-in-netsuite", "Orders in NetSuite", "QR_RS7", "Send order {recordKey} to NetSuite.")
        check("QR_C1", "items-invoiced", "Items invoiced in NetSuite", null, null)
        check("QR_C9", "off-check", "Off", null, null)
        [["QR_C7", "QR_S7"], ["QR_C1", "QR_S1"], ["QR_C9", "QR_S9"]].each { List l ->
            insert(ec, "darpan.audit.AuditStatementCheck", [checkId: l[0], statementId: l[1], companyUserGroupId: KREWE, sequenceNum: 1L])
        }
        insert(ec, "darpan.audit.AuditCheckRun", [checkRunId: "QR_RUN7", companyUserGroupId: KREWE, checkId: "QR_C7", reportDate: Date.valueOf("2026-12-08"),
                period: "2026-12", windowFromDate: Date.valueOf("2026-12-01"), windowThruDate: Date.valueOf("2026-12-08"), statusEnumId: "AUDCS_RAN",
                runStamp: at("2026-12-09", "07:00:00")])
        insert(ec, "darpan.audit.AuditSourceRead", [checkRunId: "QR_RUN7", readSeqId: "01", companyUserGroupId: KREWE, systemEnumId: "OMS",
                statusEnumId: "AUDSR_COMPLETE", recordCount: 6120L])
        insert(ec, "darpan.audit.AuditSourceRead", [checkRunId: "QR_RUN7", readSeqId: "02", companyUserGroupId: KREWE, systemEnumId: "NETSUITE",
                statusEnumId: "AUDSR_COMPLETE", recordCount: 6118L])
        insert(ec, "darpan.rule.RuleSetCompareScope", [compareScopeId: "QR_SCOPE", ruleSetId: "QR_RS7", companyUserGroupId: KREWE])
        insert(ec, "darpan.rule.RuleSetConclusionRule", [compareScopeId: "QR_SCOPE", sequenceNum: 1, conclusionEnumId: "QR_CONC_UNSYNCED",
                companyUserGroupId: KREWE, fixActionTemplate: "Re-run the order sync for {recordKey} ({orderName})."])

        // found in November, still open: in December's report
        finding("QR_F1", KREWE, "QR_S7", "QR_C7", "SO-1", "2026-11", "AUDFS_OPEN", "2026-11-28", null, "QR_CONC_UNSYNCED")
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: "QR_F1", recordSeqId: "01", companyUserGroupId: KREWE, systemEnumId: "OMS",
                recordType: "orderItem", recordId: "M100/01", internalId: "M100", recordStatus: "ITEM_APPROVED", recordData: '{"orderName":"#GOR1001","big":"x"}'])
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: "QR_F1", recordSeqId: "02", companyUserGroupId: KREWE, systemEnumId: "NETSUITE",
                recordType: "salesOrder", recordId: "SO-88", internalId: "5100", recordStatus: "Pending Billing"])
        event("QR_F1", "01", "AUDFE_FOUND", "AUDAT_CHECK", "QR_C7", "2026-11-28", "07:00:00")
        event("QR_F1", "02", "AUDFE_STILL_OPEN", "AUDAT_CHECK", "QR_C7", "2026-11-29", "07:00:00")
        event("QR_F1", "03", "AUDFE_ACKNOWLEDGED", "AUDAT_USER", EDITOR_ID, "2026-12-02", "10:00:00")
        insert(ec, "darpan.audit.AuditFindingAcknowledgement", [findingId: "QR_F1", companyUserGroupId: KREWE, note: "Sync is re-running",
                acknowledgedByUserId: EDITOR_ID, acknowledgedStamp: at("2026-12-02", "10:00:00"), remindDate: Date.valueOf("2026-12-20")])
        // fixed on the morning reported: in; fixed days before: out
        finding("QR_F2", KREWE, "QR_S1", "QR_C1", "SO-2", "2026-12", "AUDFS_FIXED", "2026-12-03", at("2026-12-09", "07:00:00"), null)
        finding("QR_F3", KREWE, "QR_S1", "QR_C1", "SO-3", "2026-12", "AUDFS_FIXED", "2026-12-01", at("2026-12-04", "07:00:00"), null)
        // a statement switched off, and another tenant's finding: out
        finding("QR_F4", KREWE, "QR_S9", "QR_C9", "SO-4", "2026-12", "AUDFS_OPEN", "2026-12-02", null, null)
        finding("QR_F5", GORJANA, "QR_S7", "QR_C7", "SO-5", "2026-12", "AUDFS_OPEN", "2026-12-02", null, null)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @AfterEach
    void reset() {
        ec.message.clearAll()
        QueryTestSupport.actAsKreweEditor(ec)
    }

    private void statement(String id, String code, int seq, String text, String active) {
        insert(ec, "darpan.audit.AuditStatement", [statementId: id, companyUserGroupId: KREWE, auditId: AUD, statementCode: code,
                categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: seq as Long, statementText: text, isActive: active])
    }

    private void check(String id, String code, String label, String savedRunId, String fix) {
        insert(ec, "darpan.audit.AuditCheck", [checkId: id, companyUserGroupId: KREWE, checkCode: code, label: label, savedRunId: savedRunId,
                fixOwner: "HotWax Support", fixWhereEnumId: "NETSUITE", fixActionTemplate: fix])
    }

    private void finding(String id, String tenant, String statementId, String checkId, String key, String period, String state, String first,
                         Timestamp closed, String conclusion) {
        insert(ec, "darpan.audit.AuditFinding", [findingId: id, companyUserGroupId: tenant, statementId: statementId, checkId: checkId,
                recordKey: key, period: period, stateEnumId: state, headline: "${key} broke".toString(), firstFoundDate: Date.valueOf(first),
                lastSeenDate: Date.valueOf("2026-12-08"), timesSeen: 3, closedStamp: closed, conclusionEnumId: conclusion])
    }

    private void event(String findingId, String seq, String type, String byType, String byId, String day, String time) {
        insert(ec, "darpan.audit.AuditFindingEvent", [findingId: findingId, eventSeqId: seq, companyUserGroupId: KREWE, eventStamp: at(day, time),
                eventDate: Date.valueOf(day), eventTypeEnumId: type, byTypeEnumId: byType, byId: byId])
    }

    /**
     * The source as a query run at 10:00 on 9 Dec reads it (the run that fired 9 Dec reports 8 Dec). The run's date is
     * moqui-jexl's runDate, not this context's clock: a query's read runs in a fresh context of its own.
     */
    private Map read(Map input, Map extra = [:]) {
        Map out = ec.service.sync().name("query.QueryHostServices.read#AuditReportSource").parameters([input: [name: "x", source: "auditReport",
                auditId: AUD] + input, ownerUserId: EDITOR_ID, ownerKey: KREWE, runDate: at("2026-12-09", "10:00:00"), timeZone: "America/Los_Angeles",
                maxRows: 100] + extra).call()
        assertEquals("", ec.message.errorsString)
        return out
    }

    @Test
    void theRunIsTheLatestMorningWithAnExclusiveWindow() {
        Map out = read([part: "run", fields: AuditReportQuerySource.RUN_FIELDS])
        assertNull(out.error, "${out.error}")
        Map run = (Map) out.rows[0]
        // the run that fired on 9 Dec reports 8 Dec (DAR-BE-438): the period to date, thru exclusive
        assertEquals([auditId: "month-close", auditName: "Month close", period: "2026-12", date: "2026-12-08", timeZone: "America/Los_Angeles",
                      windowFromDate: "2026-12-01", windowThruDate: "2026-12-09"], run.findAll { k, v -> k != "generatedAt" })
        assertEquals("2026-12-09T10:00:00-08:00", run.generatedAt)
    }

    @Test
    void statementsCarryTheirChecksAndSettledThru() {
        Map out = read([part: "statements", fields: AuditReportQuerySource.STATEMENT_FIELDS, allowanceDays: ["orders-in-netsuite": 1]])
        assertNull(out.error, "${out.error}")
        assertEquals(["R7", "R1"], out.rows*.statementId, "the switched-off statement is not part of the report")
        Map r7 = (Map) out.rows[0]
        assertEquals(["orders", "Orders", "HotWax Support", "NetSuite", "Send order {recordKey} to NetSuite."],
                [r7.category, r7.categoryLabel, r7.fixOwner, r7.fixWhere, r7.fixAction])
        Map c7 = (Map) ((List) r7.checks)[0]
        assertEquals([checkId: "orders-in-netsuite", savedRunId: "QR_RS7", label: "Orders in NetSuite", status: "ran", reason: null,
                      systems: c7.systems, compared: [OMS: 6120L, NetSuite: 6118L], windowFromDate: "2026-12-01", windowThruDate: "2026-12-09",
                      allowanceDays: 1, settledThru: "2026-12-08"], c7)
        assertEquals("ran", r7.status)
        Map c1 = (Map) ((List) ((Map) out.rows[1]).checks)[0]
        assertNull(c1.allowanceDays)
        assertNull(c1.settledThru, "no allowance named: unknown")
        assertEquals("notRun", c1.status)
        assertEquals("2026-12-09", c1.windowThruDate, "a check with no run reads the report's window")
    }

    @Test
    void findingsAreOpenOnesAnyPeriodPlusThoseFixedThatMorning() {
        Map out = read([part: "findings", fields: AuditReportQuerySource.FINDING_FIELDS, orderBy: ["findingId"]])
        assertNull(out.error, "${out.error}")
        assertEquals(["QR_F1", "QR_F2"], out.rows*.findingId)
        Map f1 = (Map) out.rows[0]
        assertEquals(["R7", "orders-in-netsuite", "QR_RS7", "2026-11", "open", "ORDER_NOT_SYNCED", "Order not synced"],
                [f1.statementId, f1.checkId, f1.savedRunId, f1.period, f1.state, f1.conclusionCode, f1.conclusionLabel])
        assertEquals("Re-run the order sync for {recordKey} ({orderName}).", f1.conclusionFixAction)
        assertEquals("Re-run the order sync for SO-1 (#GOR1001).", f1.fixAction, "filled as the finding's own page fills it")
        assertEquals([[system: "OMS", recordType: "orderItem", id: "M100/01", internalId: "M100", status: "ITEM_APPROVED"],
                      [system: "NetSuite", recordType: "salesOrder", id: "SO-88", internalId: "5100", status: "Pending Billing"]], f1.records)
        assertEquals(["found", "acknowledged"], f1.history*.event)
        assertEquals("Sync is re-running", ((List<Map>) f1.history)[1].note)
        assertEquals("orders-in-netsuite", ((List<Map>) f1.history)[0].byId)
        assertTrue(f1.acknowledgement instanceof Map, "${f1.acknowledgement}")
        Map f2 = (Map) out.rows[1]
        assertEquals("fixed", f2.state)
        assertEquals("2026-12-09T07:00:00-08:00", f2.closedAt, "closed by the run that reported 8 Dec")
        assertNull(f2.fixAction, "the check has no fix of its own and the finding no cause")
    }

    @Test
    void onlyTheQuerysTenantsAuditIsRead() {
        Map out = read([part: "run", fields: ["date"]], [ownerKey: GORJANA])
        assertEquals("READ_NOT_ALLOWED", out.error?.kind, "${out.error}")
        Map unknown = read([part: "run", fields: ["date"], auditId: "NOPE"])
        assertEquals("READ_NOT_ALLOWED", unknown.error?.kind)
        Map bad = read([part: "findings", fields: ["recordData"]])
        assertEquals("READ_ERROR", bad.error?.kind)
    }
}
