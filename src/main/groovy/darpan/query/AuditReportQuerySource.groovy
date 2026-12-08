package darpan.query

import darpan.audit.AuditFindingDocument
import darpan.audit.AuditRecordFacts
import darpan.audit.AuditReportAssembler
import darpan.audit.AuditReportGraph
import darpan.facade.common.TenantScopedFinder
import org.moqui.entity.EntityCondition

import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

/**
 * DAR-BE-458. The "auditReport" read source: one audit's latest morning as a query reads it, in three parts (input.part),
 * so a scheduled query can build a report another system takes in (HotWax's NetSuite report, hotwax/mantle-netsuite-connector#855).
 *  - run: one row; the audit, the morning (DAR-BE-438: the day a run reports), its period and window (thru exclusive).
 *  - statements: one row per statement on, as the audit's report shows it that morning (AuditReportAssembler), with its
 *    category, its check's fix, and each check's settledThru: the check's window end (exclusive) less the allowance days
 *    the input names for that check code (allowanceDays {checkCode: days}); null when the input names none. A day before
 *    settledThru is past the check's allowance, so a miss on it is an open finding.
 *  - findings: every finding of the audit still open, whatever period found it, plus the ones fixed on the morning; each
 *    with its records (no record data), its history (every event but stillOpen; an acknowledgement's note on the latest
 *    acknowledgement event), its cause, its priority and its fix filled as its own page fills it.
 * Reads name the tenant explicitly (QuerySourceScope); a finding's record data is read only to fill its fix, a chunk at a time.
 */
class AuditReportQuerySource {
    static final List<String> PARTS = ["run", "statements", "findings"].asImmutable()
    static final List<String> RUN_FIELDS = ["auditId", "auditName", "period", "date", "timeZone", "windowFromDate", "windowThruDate",
                                            "generatedAt"].asImmutable()
    static final List<String> STATEMENT_FIELDS = ["statementId", "text", "step", "category", "categoryLabel", "priority", "status", "reason",
                                                  "fixOwner", "fixWhere", "fixAction", "checks"].asImmutable()
    static final List<String> FINDING_FIELDS = ["findingId", "statementId", "checkId", "checkLabel", "savedRunId", "period", "state", "headline",
                                                "recordKey", "firstFoundDate", "lastSeenDate", "closedAt", "conclusionCode", "conclusionLabel",
                                                "conclusionFixAction", "fixAction", "priorityLevel", "priorityReason", "expectedAmount",
                                                "actualAmount", "differenceAmount", "currency", "records", "history", "acknowledgement"].asImmutable()
    static final Map<String, List<String>> FIELDS = [run: RUN_FIELDS, statements: STATEMENT_FIELDS, findings: FINDING_FIELDS].asImmutable()
    static final int MAX_ALLOWANCE_DAYS = 31
    private static final int CHUNK = 200
    private static final List<String> HISTORY_EVENTS = ["AUDFE_FOUND", "AUDFE_FIXED", "AUDFE_REOPENED", "AUDFE_ACKNOWLEDGED",
                                                        "AUDFE_ACK_CHANGED", "AUDFE_ACK_REOPENED"].asImmutable()
    private static final List<String> ACK_EVENTS = ["AUDFE_ACKNOWLEDGED", "AUDFE_ACK_CHANGED"].asImmutable()

    /** Why the input cannot be read, or null: a known part, its own fields, allowanceDays {checkCode: 0..31}. Pure. */
    static String inputProblem(Map input) {
        String part = input?.part as String
        if (!(part in PARTS)) return "An auditReport input names its part: ${PARTS.join(', ')}, not '${part}'.".toString()
        String unknown = QueryRows.namedFields(input).find { !FIELDS[part].contains(it) }
        if (unknown) return "${unknown} is not a ${part} field; ${part} has ${FIELDS[part].join(', ')}.".toString()
        Object allowance = input.allowanceDays
        if (allowance != null && !((allowance instanceof Map) && ((Map) allowance).every { k, v ->
            k?.toString()?.trim() && v instanceof Number && ((Number) v).intValue() == v && (v as int) >= 0 && (v as int) <= MAX_ALLOWANCE_DAYS
        })) {
            return "allowanceDays maps a check code to whole days, 0 to ${MAX_ALLOWANCE_DAYS}.".toString()
        }
        if (input.window) return "An auditReport input reads the audit's latest morning; it takes no window."
        return null
    }

    /** The first day still inside a check's allowance (exclusive end of the settled days), or null with no allowance. Pure. */
    static String settledThru(String windowThruExclusive, Integer allowanceDays) {
        if (windowThruExclusive == null || allowanceDays == null) return null
        return LocalDate.parse(windowThruExclusive).minusDays(allowanceDays).toString()
    }

    /** A finding's events as history (stillOpen and unknown kinds left out), with the acknowledgement's note on its latest event. Pure. */
    static List<Map> history(List<Map> events, Map<String, String> codes, Map<String, String> checkCodes, Map<String, String> userLabels,
                             String ackNote, ZoneId zone) {
        List<Map> kept = events.findAll { it.eventTypeEnumId in HISTORY_EVENTS }
        Map lastAck = kept.findAll { it.eventTypeEnumId in ACK_EVENTS }.with { it ? it.last() : null }
        return kept.collect { Map e ->
            boolean user = e.byTypeEnumId == AuditReportAssembler.USER_ACTOR
            Map out = [at    : AuditReportAssembler.isoDateTime(e.eventStamp as Timestamp, zone),
                       event : codes.get(e.eventTypeEnumId as String),
                       byType: codes.get(e.byTypeEnumId as String) ?: e.byTypeEnumId,
                       byId  : user ? e.byId : (checkCodes.get(e.byId as String) ?: e.byId),
                       byLabel: user ? (userLabels.get(e.byId as String) ?: "Darpan user") : null] as Map
            if (e.is(lastAck)) out.note = ackNote
            return out
        }
    }

    static Map<String, Object> read(def ec, Map params) {
        Map input = (Map) params.input
        int maxRows = (params.maxRows ?: 20_000) as int
        return QuerySourceScope.withTenant(ec, params) { String tenantId ->
            String auditId = input.auditId as String
            def audit = auditId ? ec.entity.find("darpan.audit.Audit").condition("auditId", auditId).useCache(false).one() : null
            if (audit == null || audit.companyUserGroupId != tenantId) {
                return QuerySourceScope.error("READ_NOT_ALLOWED", "Audit ${auditId} is not one of this tenant's.")
            }
            String problem = inputProblem(input)
            if (problem) return QuerySourceScope.error("READ_ERROR", problem)
            // the run's own date (moqui-jexl's runDate), as the other sources take it: a run reads as of when it ran
            Timestamp generated = (params.runDate ?: ec.user.nowTimestamp) as Timestamp
            Date morning = AuditReportGraph.latestMorning(ec, tenantId, auditId, null, generated.toInstant())
            Map report
            try {
                report = AuditReportAssembler.assembleReport(ec, tenantId, auditId, morning, null, generated)
            } catch (IllegalArgumentException e) {
                return QuerySourceScope.error("READ_ERROR", e.message)
            }
            if (report == null) return QuerySourceScope.error("READ_NOT_ALLOWED", "Audit ${auditId} is not one of this tenant's.")
            Map about = (Map) report.report
            ZoneId zone = ZoneId.of(((Map) about.tenant).timeZone as String)
            Iterator<Map> rows
            switch (input.part) {
                case "run": rows = [runRow(about)].iterator(); break
                case "statements": rows = statementRows(ec, tenantId, report, (Map) input.allowanceDays ?: [:]).iterator(); break
                default: rows = findingRows(ec, tenantId, auditId, LocalDate.parse(about.date as String), zone, generated)
            }
            return QueryRows.collect(rows, input, null, maxRows)
        }
    }

    private static Map runRow(Map about) {
        Map audit = (Map) about.audit, window = (Map) about.window
        return [auditId: audit.id, auditName: audit.name, period: about.period, date: about.date, timeZone: ((Map) about.tenant).timeZone,
                windowFromDate: window.from, windowThruDate: LocalDate.parse(window.thru as String).plusDays(1).toString(), generatedAt: about.generatedAt]
    }

    private static List<Map> statementRows(def ec, String tenantId, Map report, Map allowanceDays) {
        Map<String, Map> checksByCode = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditCheck", tenantId).list()
                .collectEntries { [(it.checkCode as String): it.getMap()] }
        Map about = (Map) report.report
        String reportThru = LocalDate.parse(((Map) about.window).thru as String).plusDays(1).toString()
        List<Map> out = []
        ((Map<String, Map>) report.categories).each { String categoryCode, Map category ->
            ((Map<String, Map>) category.statements).each { String code, Map st ->
                List<Map> checks = ((List<Map>) st.checks).collect { Map c ->
                    Map row = checksByCode.get(c.id as String) ?: [:]
                    Map window = (Map) c.window
                    String thru = window?.thru ? LocalDate.parse(window.thru as String).plusDays(1).toString() : reportThru
                    Object days = allowanceDays.get(c.id)
                    [checkId: c.id, savedRunId: row.savedRunId, label: c.label, status: c.status, reason: c.reason, systems: c.systems,
                     compared: c.compared, windowFromDate: window?.from ?: ((Map) about.window).from, windowThruDate: thru,
                     allowanceDays: days, settledThru: settledThru(thru, days as Integer)]
                }
                Map first = checksByCode.get(((List<Map>) st.checks).find()?.id as String)
                out << [statementId: code, text: st.text, step: st.step, category: categoryCode, categoryLabel: category.label,
                        priority: st.priority, status: st.status, reason: st.reason, fixOwner: first?.fixOwner,
                        fixWhere: first?.fixWhereEnumId ? AuditRecordFacts.systemKey(first.fixWhereEnumId as String) : null,
                        fixAction: first?.fixActionTemplate, checks: checks]
            }
        }
        return out
    }

    /** The findings part, a chunk of findings at a time: each chunk's records, events, conditions and acknowledgements in one read each. */
    private static Iterator<Map> findingRows(def ec, String tenantId, String auditId, LocalDate day, ZoneId zone, Timestamp now) {
        List<Map> statements = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditStatement", tenantId).condition("auditId", auditId)
                .list()*.getMap().findAll { (it.isActive ?: "Y") != "N" }
        if (!statements) return Collections.<Map>emptyIterator()
        Map<String, String> statementCode = statements.collectEntries { [(it.statementId as String): it.statementCode as String] }
        Map<String, Map> checks = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditCheck", tenantId).list()
                .collectEntries { [(it.checkId as String): it.getMap()] }
        Map<String, String> checkCodes = checks.collectEntries { k, v -> [(k): v.checkCode as String] }
        Map<String, String> codes = AuditReportAssembler.enumCodes(ec)
        Map levels = AuditReportAssembler.priorityLevels(ec, tenantId, statements)
        Timestamp dayStart = new Timestamp(day.atStartOfDay(zone).toInstant().toEpochMilli())
        def cf = ec.entity.conditionFactory
        List<Map> findings = AuditReportAssembler.tenantRows(ec, "darpan.audit.AuditFinding", tenantId)
                .condition("statementId", EntityCondition.IN, statementCode.keySet() as List)
                .condition(cf.makeCondition([cf.makeCondition("stateEnumId", EntityCondition.EQUALS, AuditReportAssembler.OPEN),
                        cf.makeCondition("closedStamp", EntityCondition.GREATER_THAN_EQUAL_TO, dayStart)], EntityCondition.OR))
                .orderBy(["statementId", "recordKey", "findingId"]).list()*.getMap()
        Map<String, Map> causes = AuditReportAssembler.conclusionsOf(ec, findings*.conclusionEnumId as List<String>)
        Map<String, String> causeCodes = causes ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", EntityCondition.IN, causes.keySet() as List)
                .useCache(true).list().collectEntries { [(it.enumId as String): (it.enumCode ?: it.enumId) as String] } : [:]
        CauseFixes fixes = new CauseFixes(ec, tenantId)
        Iterator<List<Map>> chunks = findings.collate(CHUNK).iterator()
        Iterator<Map> current = Collections.<Map>emptyIterator()
        return [hasNext: { -> current.hasNext() || chunks.hasNext() }, next: { ->
            if (!current.hasNext()) current = chunkRows(ec, tenantId, chunks.next(), statementCode, checks, checkCodes, codes, levels, causes,
                    causeCodes, fixes, zone, now).iterator()
            return current.next()
        }] as Iterator<Map>
    }

    private static List<Map> chunkRows(def ec, String tenantId, List<Map> chunk, Map<String, String> statementCode, Map<String, Map> checks,
                                       Map<String, String> checkCodes, Map<String, String> codes, Map levels, Map<String, Map> causes,
                                       Map<String, String> causeCodes, CauseFixes fixes, ZoneId zone, Timestamp now) {
        List<String> ids = chunk*.findingId as List<String>
        Map<String, List<Map>> records = byFinding(ec, tenantId, "darpan.audit.AuditFindingRecord", ids, ["findingId", "recordSeqId"])
        Map<String, List<Map>> events = byFinding(ec, tenantId, "darpan.audit.AuditFindingEvent", ids, ["findingId", "eventStamp", "eventSeqId"])
        Map<String, List<Map>> conditions = byFinding(ec, tenantId, "darpan.audit.AuditFindingCondition", ids, ["findingId", "sequenceNum"])
        Map acks = AuditReportAssembler.acknowledgementsOf(ec, tenantId, ids)
        Map<String, String> userLabels = new HashMap<>((Map<String, String>) acks.labels)
        List<String> eventUsers = events.values().flatten().findAll { ((Map) it).byTypeEnumId == AuditReportAssembler.USER_ACTOR }*.byId
                .findAll { it && !userLabels.containsKey(it) }.unique() as List<String>
        if (eventUsers) {
            TenantScopedFinder.findGlobalUnscoped(ec, "moqui.security.UserAccount", "DAR-BE-458 audit report: who acted on a finding, by name")
                    .condition("userId", EntityCondition.IN, eventUsers).useCache(false).list()
                    .each { userLabels.put(it.userId as String, (it.userFullName ?: it.username) as String) }
        }
        LocalDate today = now.toInstant().atZone(zone).toLocalDate()
        return chunk.collect { Map f ->
            String findingId = f.findingId as String
            Map check = checks.get(f.checkId as String) ?: [:]
            List<Map> recordRows = records.get(findingId) ?: []
            String state = f.stateEnumId as String
            Map level = AuditReportAssembler.unitPriority([row: f, state: state], levels.statementLevels as Map, levels.overrides as Map)
            String conclusionId = f.conclusionEnumId as String
            Map ackRow = ((Map<String, Map>) acks.rows).get(findingId)
            Map ack = state == AuditReportAssembler.OPEN && ackRow ?
                    AuditReportAssembler.acknowledgementOf([findingId], acks, today, zone).summary as Map : null
            [findingId          : findingId,
             statementId        : statementCode.get(f.statementId as String),
             checkId            : check.checkCode,
             checkLabel         : check.label,
             savedRunId         : check.savedRunId,
             period             : f.period,
             state              : codes.get(state),
             headline           : f.headline,
             recordKey          : f.recordKey,
             firstFoundDate     : AuditReportAssembler.isoDate(f.firstFoundDate as Date),
             lastSeenDate       : AuditReportAssembler.isoDate(f.lastSeenDate as Date),
             closedAt           : state == AuditReportAssembler.FIXED ? AuditReportAssembler.isoDateTime(f.closedStamp as Timestamp, zone) : null,
             conclusionCode     : conclusionId ? causeCodes.get(conclusionId) : null,
             conclusionLabel    : conclusionId ? causes.get(conclusionId)?.label : null,
             conclusionFixAction: fixes.template(check, conclusionId),
             fixAction          : fixes.filled(check, f, conclusionId, conditions.get(findingId) ?: [], recordRows),
             priorityLevel      : level.level,
             priorityReason     : level.source == "reason" && conclusionId ? causes.get(conclusionId)?.label : null,
             expectedAmount     : f.expectedAmount,
             actualAmount       : f.actualAmount,
             differenceAmount   : f.differenceAmount,
             currency           : f.currencyUomId,
             records            : recordRows.collect { Map r ->
                 [system: AuditRecordFacts.systemKey(r.systemEnumId as String), recordType: r.recordType, id: r.recordId,
                  internalId: r.internalId, status: r.recordStatus]
             },
             history            : history(events.get(findingId) ?: [], codes, checkCodes, userLabels, ackRow?.note as String, zone),
             acknowledgement    : ack]
        }
    }

    private static Map<String, List<Map>> byFinding(def ec, String tenantId, String entityName, List<String> ids, List<String> orderBy) {
        Map<String, List<Map>> out = [:]
        AuditReportAssembler.tenantRows(ec, entityName, tenantId).condition("findingId", EntityCondition.IN, ids).orderBy(orderBy).list()
                .each { out.computeIfAbsent(it.findingId as String) { [] } << it.getMap() }
        return out
    }

    /**
     * A cause's fix, read once per saved run and cause (AuditFindingDocument.causeFixOf's rule: the first conclusion rule of
     * the check's run for the cause that has a fix): as written for the cause, and filled whole for one finding, else the
     * check's own fix filled whole, as the finding's page shows it.
     */
    private static class CauseFixes {
        private final def ec
        private final String tenantId
        private final Map<String, Map> rules = [:]

        CauseFixes(def ec, String tenantId) { this.ec = ec; this.tenantId = tenantId }

        private Map rule(Map check, String conclusionId) {
            if (!conclusionId || !check.savedRunId) return null
            String key = "${check.savedRunId}|${conclusionId}".toString()
            if (rules.containsKey(key)) return rules.get(key)
            List scopeIds = AuditReportAssembler.tenantRows(ec, "darpan.rule.RuleSetCompareScope", tenantId).condition("ruleSetId", check.savedRunId)
                    .list()*.compareScopeId
            Map found = scopeIds ? AuditReportAssembler.tenantRows(ec, "darpan.rule.RuleSetConclusionRule", tenantId)
                    .condition("compareScopeId", EntityCondition.IN, scopeIds).condition("conclusionEnumId", conclusionId)
                    .orderBy("sequenceNum").list()*.getMap().find { it.fixActionTemplate } : null
            if (found != null) {
                found.conditions = AuditReportAssembler.tenantRows(ec, "darpan.rule.RuleSetConclusionCondition", tenantId)
                        .condition("compareScopeId", found.compareScopeId).list()*.getMap()
            }
            rules.put(key, found)
            return found
        }

        String template(Map check, String conclusionId) { return rule(check, conclusionId)?.fixActionTemplate as String }

        String filled(Map check, Map f, String conclusionId, List<Map> evidence, List<Map> recordRows) {
            Map<String, String> values = AuditFindingDocument.templateValues(f, recordRows)
            Map<String, String> recordFields = AuditFindingDocument.recordFieldValues(recordRows)
            Map r = rule(check, conclusionId)
            String cause = r ? AuditFindingDocument.causeFix(r.fixActionTemplate as String, (List<Map>) r.conditions, evidence, values, recordFields, true) : null
            return cause ?: AuditFindingDocument.fillTemplateFully(check.fixActionTemplate as String, recordFields + values)
        }
    }
}
