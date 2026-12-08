package darpan.audit

import org.moqui.entity.EntityCondition
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.automation.AutomationPeakGate
import darpan.reconciliation.automation.AutomationWindows

import java.sql.Date
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/**
 * DAR-BE-098. The audit-run JSON in its GraphQL shape (contract: "GraphQL mapping"). GraphQL has no maps with dynamic
 * keys, so each keyed object becomes a list whose elements carry the key as a field; every other key, type, null and
 * enum code is the JSON's own. Pure functions over the assembler's documents: the JSON stays primary, and this is the
 * only place the two shapes differ.
 *
 *   health.sources.NetSuite             -> sources: [{ system: "NetSuite", ... }]
 *   summary.byCategory.orders           -> byCategory: [{ category: "orders", ... }]
 *   categories.returns                  -> categories: [{ id: "returns", ... }]
 *   statements.R8                       -> statements: [{ id: "R8", ... }]
 *   compared.OMS                        -> compared: [{ system: "OMS", count }]
 *   records.NetSuite.creditMemo[]       -> records: [{ system, recordType, id, internalId, status }]
 */
class AuditReportGraph {

    private static final String WHY = "audit graph: explicit companyUserGroupId condition applied"

    /** The audit's id from its code (report.audit.id in the JSON), within the tenant only; null when it has none. */
    static String auditIdFor(def ec, String tenantId, String auditCode) {
        if (!tenantId || !auditCode) return null
        return AuditReportAssembler.tenantRows(ec, "darpan.audit.Audit", tenantId, WHY)
                .condition("auditCode", auditCode).list().find()?.get("auditId") as String
    }

    /** True when the finding is the tenant's own; another tenant's reads exactly like one that does not exist. */
    static boolean ownsFinding(def ec, String tenantId, String findingId) {
        if (!tenantId || !findingId) return false
        return TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", findingId, tenantId, WHY) != null
    }

    /**
     * DAR-UI-072. What each system's read wrote for one check's morning: a row per side of the automation execution the
     * run recorded that kept a file, file 1 first. Empty when the check did not run that morning, or ran before the
     * execution was kept. Every read is the tenant's own.
     */
    static List<Map> checkExtracts(def ec, String tenantId, String checkCode, Date reportDate, String period) {
        if (!tenantId || !checkCode || !reportDate || !period) return []
        String checkId = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditCheck", tenantId, WHY).condition("checkCode", checkCode).list().find()?.get("checkId")
        String executionId = checkId ? AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditCheckRun", tenantId, WHY).condition("checkId", checkId)
                .condition("reportDate", reportDate).condition("period", period).list().find()?.get("automationExecutionId") : null
        def execution = executionId ? AuditReportAssembler.tenantRows(ec, "darpan.reconciliation.ReconciliationAutomationExecution", tenantId, WHY)
                .condition("automationExecutionId", executionId).list().find() : null
        if (execution == null) return []
        Map<String, String> systemBySide = AuditReportAssembler.tenantRows(ec, "darpan.reconciliation.ReconciliationAutomationSource", tenantId, WHY)
                .condition("automationId", execution.get("automationId")).list().collectEntries { [(it.fileSide): it.systemEnumId] }
        return [["FILE_1", "file1"], ["FILE_2", "file2"]].collect { String side, String field ->
            String path = execution.get("${field}DataManagerPath".toString()) as String
            String system = systemBySide[side]
            path ? [system  : system ? AuditRecordFacts.systemKey(AuditAutomationSupport.rootSystem(system)) : null,
                    records : execution.get("${field}RecordCount".toString()),
                    filePath: path] : null
        }.findAll() as List<Map>
    }

    /** The morning to report: date as YYYY-MM-DD, or blank for today in the tenant's zone. Throws on a malformed date. */
    static Date reportDateFor(def ec, String tenantId, String date) {
        if (date?.trim()) {
            try { return Date.valueOf(LocalDate.parse(date.trim())) }
            catch (DateTimeParseException ignored) { throw new IllegalArgumentException("date must be YYYY-MM-DD, got ${date}") }
        }
        return Date.valueOf(LocalDate.now(tenantZone(ec, tenantId)))
    }

    /**
     * DAR-BE-347. The morning a report shows: the date asked for, else the last morning that was due. Today has no runs
     * from the tenant's midnight until the audit's scheduled time, so a blank date shows yesterday until then (or until
     * a check of this audit already ran today). A retry runs now, so it keeps reportDateFor's today.
     */
    static Date morningOnShow(def ec, String tenantId, String auditId, String date, String period) {
        if (date?.trim()) return reportDateFor(ec, tenantId, date)
        return latestMorning(ec, tenantId, auditId, period, Instant.now())
    }

    /** DAR-BE-361. The morning a blank date shows as of {@code at}: the latest morning's report (morningOnShow's rule). */
    static Date latestMorning(def ec, String tenantId, String auditId, String period, Instant at) {
        ZoneId zone = tenantZone(ec, tenantId)
        ZonedDateTime now = at.atZone(zone)
        LocalDate today = now.toLocalDate()
        Map audit = auditId ? TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.Audit", "auditId", auditId, tenantId, WHY)?.getMap() : null
        if (audit == null) return Date.valueOf(today)
        ZoneId scheduleZone = zoneOr(audit.scheduleTimeZone as String, zone)
        // DAR-BE-438: today's run files its report under yesterday.
        boolean ranToday = auditRanOn(ec, tenantId, auditId, AuditPeriods.reportDayOfFire(today))
        Closure<Boolean> started = { LocalDate day -> !period?.trim() || AuditPeriods.periodWindow(ec, audit, period.trim(), day) != null }
        LocalDate shown = defaultMorning(now, zone, (audit.scheduleTime as String)?.trim() ?: AuditSchedule.DEFAULT_TIME,
                scheduleZone, audit.scheduleActive == "Y", ranToday, started)
        // DAR-BE-460: a peak period can hold a due fire past its time (a sync pair's lag allowance), and the held run still
        // files under its own fire's day, so the scheduled morning stays empty while the hold lasts. gorjana, "Sale Dec 1-23":
        // the 7 Dec fire started on 8 Dec and filed under 6 Dec, while the page and the auditReport source showed 7 Dec,
        // where no check had run. Only an empty morning moves, and only to the morning a held run files under.
        if (audit.scheduleActive == "Y" && !auditRanOn(ec, tenantId, auditId, shown)) {
            Map<String, Object> tick = AutomationPeakGate.newPeakTick(Timestamp.from(at))
            LocalDate held = heldMorning(AuditSettingsSupport.automationsOfAudit(ec, tenantId, audit), at,
                    { Map automation -> AutomationPeakGate.peakNextRun(ec, tick, automation).effectiveNextStart as Timestamp })
            if (held != null && held.isBefore(shown)) shown = held
        }
        // DAR-BE-442: a play reports the day it is played, so a month re-run played today files under today while the
        // scheduled default is yesterday. The period opens on its latest report (never one after today) instead.
        LocalDate latest = period?.trim() ? latestReportOf(ec, tenantId, auditId, period.trim(), today) : null
        return Date.valueOf(latest != null && latest.isAfter(shown) ? latest : shown)
    }

    /** DAR-BE-442. The latest day any check of the audit filed a report for the period, on or before today; null if none. */
    private static LocalDate latestReportOf(def ec, String tenantId, String auditId, String period, LocalDate today) {
        List checkIds = checkIdsOf(ec, tenantId, auditId)
        if (!checkIds) return null
        Map row = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditCheckRun", tenantId, WHY).condition("checkId", "in", checkIds)
                .condition("period", period).condition("reportDate", EntityCondition.LESS_THAN_EQUAL_TO, Date.valueOf(today))
                .selectField("reportDate").orderBy("-reportDate").limit(1).list().find()?.getMap()
        return (row?.reportDate as Date)?.toLocalDate()
    }

    /**
     * DAR-BE-460 (pure). The morning a peak-held audit's runs file under: of the active automations whose due fire is held
     * (due by now, starting after now), the latest report day of the last fire each one started; null when none is held.
     * startOf: when the scheduler starts an automation's next fire (AutomationPeakGate.peakNextRun, as the automation page).
     */
    static LocalDate heldMorning(List<Map> automations, Instant now, Closure<Timestamp> startOf) {
        LocalDate latest = null
        for (Map automation : automations ?: []) {
            if (automation.isActive != "Y") continue
            Timestamp fire = automation.nextScheduledFireTime as Timestamp
            Timestamp last = automation.lastScheduledFireTime as Timestamp
            if (fire == null || last == null || fire.toInstant().isAfter(now)) continue
            Timestamp start = startOf.call(automation)
            if (start == null || !start.toInstant().isAfter(now)) continue
            LocalDate day = AuditPeriods.reportDayOfFire(last.toInstant().atZone(AutomationWindows.automationZone(null, automation)).toLocalDate())
            if (latest == null || day.isAfter(latest)) latest = day
        }
        return latest
    }

    /**
     * DAR-BE-347 / DAR-BE-438. The last reported morning (pure): a run reports the day before its fire, so yesterday once
     * today's run has fired (or already filed), else the day before. An audit off schedule only has plays, which report
     * on the day played: today. A morning before the asked period started gives way to the period's first morning
     * (yesterday, else today): it has no report yet, and is the one coming. periodStarted: whether the asked period
     * had started by a day (always true with no period).
     */
    static LocalDate defaultMorning(ZonedDateTime now, ZoneId tenantZone, String scheduleTime, ZoneId scheduleZone,
                                    boolean scheduled, boolean ranToday, Closure<Boolean> periodStarted) {
        LocalDate today = now.withZoneSameInstant(tenantZone).toLocalDate()
        if (!scheduled) return today
        ZonedDateTime due = ZonedDateTime.of(today, LocalTime.parse(scheduleTime), scheduleZone)
        LocalDate shown = AuditPeriods.reportDayOfFire(ranToday || !now.isBefore(due) ? today : today.minusDays(1))
        if (periodStarted.call(shown)) return shown
        return periodStarted.call(today.minusDays(1)) ? today.minusDays(1) : today
    }

    private static boolean auditRanOn(def ec, String tenantId, String auditId, LocalDate day) {
        List checkIds = checkIdsOf(ec, tenantId, auditId)
        return checkIds && AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditCheckRun", tenantId, WHY).condition("reportDate", Date.valueOf(day))
                .condition("checkId", "in", checkIds).count() > 0
    }

    private static List checkIdsOf(def ec, String tenantId, String auditId) {
        List statementIds = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditStatement", tenantId, WHY).condition("auditId", auditId).list()*.statementId
        if (!statementIds) return []
        return AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditStatementCheck", tenantId, WHY).condition("statementId", "in", statementIds)
                .list()*.checkId.unique()
    }

    /** The tenant's time zone setting; UTC when it has none or it is not a zone. */
    static ZoneId tenantZone(def ec, String tenantId) {
        def setting = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.auth.TenantSetting", WHY)
                .condition("companyUserGroupId", tenantId).useCache(false).one()
        return zoneOr(setting?.timeZone as String, ZoneId.of("UTC"))
    }

    private static ZoneId zoneOr(String id, ZoneId fallback) {
        try { return id?.trim() ? ZoneId.of(id.trim()) : fallback }
        catch (java.time.DateTimeException ignored) { return fallback }
    }

    static Map report(Map document) {
        if (document == null) return null
        Map out = new LinkedHashMap(document)
        Map health = new LinkedHashMap((Map) document.health ?: [:])
        health.sources = keyed((Map) health.sources, "system")
        out.health = health
        Map summary = new LinkedHashMap((Map) document.summary ?: [:])
        summary.byCategory = keyed((Map) summary.byCategory, "category")
        out.summary = summary
        out.categories = keyed((Map) document.categories, "id").collect { Map category ->
            category.statements = keyed((Map) category.statements, "id").collect { Map st -> statement(st) }
            category
        }
        return out
    }

    static Map finding(Map document) {
        if (document == null) return null
        Map out = new LinkedHashMap(document)
        Map f = new LinkedHashMap((Map) document.finding ?: [:])
        f.records = records((Map) f.records)
        out.finding = f
        return out
    }

    /** findings(query:): each node's records as a list, as in the report. */
    static Map findingsPage(Map page) {
        if (page == null) return null
        Map out = new LinkedHashMap(page)
        out.edges = ((List<Map>) page.edges ?: []).collect { Map edge ->
            Map node = new LinkedHashMap((Map) edge.node)
            node.records = records((Map) node.records)
            [cursor: edge.cursor, node: node]
        }
        return out
    }

    private static Map statement(Map st) {
        st.checks = ((List<Map>) st.checks ?: []).collect { Map check ->
            Map c = new LinkedHashMap(check)
            c.compared = ((Map) check.compared ?: [:]).collect { k, v -> [system: k, count: v] }
            // D11: each outside-the-rules row's records as a list, like a finding's.
            if (check.outsideRules instanceof Map) {
                Map o = new LinkedHashMap((Map) check.outsideRules)
                o.rows = ((List<Map>) o.rows ?: []).collect { Map r -> new LinkedHashMap(r) + [records: records((Map) r.records)] }
                c.outsideRules = o
            }
            c
        }
        st.findings = ((List<Map>) st.findings ?: []).collect { Map finding ->
            Map f = new LinkedHashMap(finding)
            f.records = records((Map) finding.records)
            f
        }
        return st
    }

    /** {key: {...}} -> [{keyName: key, ...}], in the document's order (categories and statements are ordered). */
    private static List<Map> keyed(Map members, String keyName) {
        return (members ?: [:]).collect { k, v -> ([(keyName): k] + ((Map) v ?: [:])) as Map }
    }

    /** {System: {recordType: [{id, internalId, status}]}} -> [{system, recordType, id, internalId, status}]. */
    private static List<Map> records(Map bySystem) {
        List<Map> out = []
        (bySystem ?: [:]).each { system, byType ->
            ((Map) byType ?: [:]).each { recordType, list ->
                ((List<Map>) list ?: []).each { Map r -> out << ([system: system, recordType: recordType] + r) }
            }
        }
        return out
    }
}
