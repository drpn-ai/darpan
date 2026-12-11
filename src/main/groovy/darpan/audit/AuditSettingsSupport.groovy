package darpan.audit

import darpan.facade.common.TenantAccessSupport
import groovy.transform.PackageScope
import darpan.facade.reconciliation.RunHealth
import darpan.facade.reconciliation.RunObservability
import darpan.peak.PeakReadPolicy
import darpan.peak.ReadLimits
import darpan.reconciliation.core.ReconciliationServices
import darpan.reconciliation.automation.AutomationPeakGate
import darpan.reconciliation.automation.AutomationRuntimeSupport
import darpan.reconciliation.automation.SourceExtractOptionsSupport
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import darpan.reconciliation.conclusion.RunConclusionSupport
import org.moqui.entity.EntityCondition

import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

import static darpan.common.ValueSupport.normalize

/**
 * DAR-UI-063. An audit run's settings and its play button, from the audit's page.
 *
 * Settings: the audit's name, one daily schedule for every check it runs, and each statement's text and on/off. The
 * schedule is the audit's own (DAR-BE-199, Audit.scheduleTime/scheduleTimeZone/scheduleActive; Aditi 2026-11-04 "audits
 * should run everything on the audit schedule"). A check runs through an automation (DAR-BE-092,
 * AuditAutomationSupport.checksFor), which carries a copy of that schedule for the scheduler and is never set, paused or
 * resumed on its own (ownScheduleRefusal). Play runs every check over the days a person picks, through the same
 * automations, submitted to the background (run#AutomationNow is synchronous and a dozen checks would outlast the
 * gateway), where RunAdmission starts them as the instance and the tenant's share allow (DAR-BE-143); a check past that
 * waits, queued.
 *
 * A check whose run has no automation gets one the first time either is asked for: one per run (a run several checks
 * share serves them all), its sources copied from the run's compare scope (each naming the config it reads), on the
 * audit's schedule. It is written directly rather than through save#Automation, which requires two sources and so cannot
 * make one for a check that reads one system (an EVALUATE scope, e.g. RAILS R1).
 *
 * Every read and write is pinned to the tenant with an explicit companyUserGroupId condition.
 */
class AuditSettingsSupport {

    private static final String WHY = "audit settings, active tenant: explicit companyUserGroupId condition applied"

    /** The tenant's audit by its code, or by its id when no audit has that code (an agent holds the id it was given). */
    static Map auditOf(def ec, String tenantId, String auditCode) {
        String key = normalize(auditCode)
        if (!tenantId || !key) return null
        return (rows(ec, "darpan.audit.Audit", tenantId).condition("auditCode", key).list().find() ?:
                rows(ec, "darpan.audit.Audit", tenantId).condition("auditId", key).list().find())?.getMap()
    }

    /**
     * DAR-BE-314: the AuditCategory rows in order, as a statement carries its category: [id (enumCode), label]. Read fresh:
     * a category added as data shows on the next load, not when a cached list expires (four rows, once per settings read).
     */
    static List<Map> categoriesOf(def ec) {
        return ec.entity.find("moqui.basic.Enumeration").condition("enumTypeId", "AuditCategory").orderBy("sequenceNum")
                .useCache(false).list().collect { [id: it.enumCode, label: it.description] }
    }

    static Map settings(def ec, String tenantId, Map audit) {
        Map<String, String> periods = AuditReportAssembler.enumCodes(ec)
        List<Map> statements = statementsOf(ec, tenantId, audit)
        Map<String, List<Map>> checksByStatement = checksByStatement(ec, tenantId, statements)
        List<Map> checks = checksByStatement.values().flatten().unique { it.checkId } as List<Map>
        List<Map> automations = automationsOf(ec, tenantId, checks)
        Map<String, String> runNames = runNames(ec, tenantId, checks*.savedRunId.findAll { it }.unique() as List<String>)
        Map schedule = AuditSchedule.scheduleOf(ec, audit)
        Map<String, Map> expected = AuditSchedule.schedulesFrom(schedule, statements, checksByStatement)
        ZoneId zone = ZoneId.of(tenantZone(ec))
        Map levels = AuditReportAssembler.priorityLevels(ec, tenantId, statements)
        Map<String, List<Map>> reasons = reasonsOf(ec, tenantId, checksByStatement, (Map<String, Map<String, String>>) levels.overrides)
        // DAR-BE-444 (e): causes another run over the same records expects and this check's run does not.
        Map<String, List<Map>> gaps = causeGapsOf(ec, tenantId)
        Map<String, List<String>> checkCodesByRun = [:]
        rows(ec, "darpan.audit.AuditCheck", tenantId).list().each { def c ->
            if (c.savedRunId) checkCodesByRun.computeIfAbsent(c.savedRunId as String) { [] } << (c.checkCode as String)
        }
        return [audit     : [id: audit.auditCode, name: audit.auditName, period: periods[audit.periodEnumId as String]],
                // DAR-BE-314: a new statement's category choices are data (AuditCategory rows), editable without a deploy.
                categories: categoriesOf(ec),
                playableFrom: AuditPlay.playableFrom(ec, tenantId, audit, LocalDate.now(zone), zone),
                // DAR-BE-328: the instant today's peak hours end, only while now is inside them; play notes it.
                peakHoursUntil: AutomationPeakGate.peakHoursEndNow(ec, tenantId, ec.user.nowTimestamp)?.toString(),
                schedule  : [active          : schedule.active,
                             time            : schedule.time,
                             timeZone        : schedule.timeZone,
                             // An automation off the audit's schedule (made before DAR-BE-199): saving puts it back on.
                             // DAR-BE-478: one only statements that are off use is on the schedule when paused.
                             mixed           : automations.any { AuditSchedule.offSchedule(it, expected.get(it.automationId as String) ?: schedule) },
                             automations     : automations.size(),
                             checksWithoutRun: checks.count { !it.automationId } as int],
                // DAR-BE-476: the morning also re-checks, by key, the ended periods' open findings (periodsBack null: all).
                recheckEndedPeriods: [active: audit.recheckEndedPeriods == "Y", periodsBack: audit.recheckPeriodsBack as Integer],
                statements: statements.collect { Map st ->
                    [id    : st.statementId, code: st.statementCode, text: st.statementText, active: (st.isActive ?: "Y") != "N",
                     // DAR-BE-348: a statement with no level reads P2.
                     priority: ((Map) levels.statementLevels)[st.statementId as String] ?: AuditPriority.DEFAULT_LEVEL,
                     // DAR-BE-349: the statement's hints as stored; [] when it has none.
                     hints: hintsOf(st.hintsJson),
                     checks: checksByStatement[st.statementId as String].collect { Map c ->
                         [id: c.checkCode, label: c.label, savedRunId: c.savedRunId, runName: c.savedRunId ? runNames[c.savedRunId as String] : null] +
                                 causesOthersExpect(ec, gaps.get(c.savedRunId as String), checkCodesByRun)
                     },
                     reasons: reasons[st.statementId as String]]
                },
                // DAR-BE-207: the update emailed after each run.
                runEmail  : AuditRunUpdateSupport.runEmailSettings(ec, tenantId, audit.auditId as String)]
    }

    /**
     * Applies what changed. name: blank is ignored. statements: [{id, text, active, priority, hints}], each of this audit;
     * hints (DAR-BE-349) is a list or its JSON text, checked by AuditHints.validate, and an empty one clears them. schedule:
     * {active, time HH:mm, timeZone}, written to every automation the audit's checks run through (made first if missing).
     * recheckEndedPeriods (DAR-BE-476): {active, periodsBack}; null keeps both, a field left out keeps its value; periodsBack
     * null or blank: every ended period since go-live, else a whole number 1 to 120.
     * runEmail (DAR-BE-207): {active, alsoSendTo, chatSpaceId}, any left out unchanged; null changes nothing.
     * reasons (DAR-BE-348): [{statement (its id), conclusion, priority}]. A priority is a level's code (P0, P1, P2, KNOWN); null
     * clears a statement's (it reads P2) or deletes a reason's (it takes the statement's). A reason that closes on every check
     * of its statement takes no level. Errors go to ec.message; nothing is written when any input is wrong.
     */
    static void save(def ec, String tenantId, Map audit, String name, List<Map> statementChanges, Map schedule, Map runEmail = null,
                     List<Map> reasonChanges = null, Map recheckEndedPeriods = null) {
        List<Map> statements = statementsOf(ec, tenantId, audit)
        Set<String> ours = statements*.statementId as Set<String>
        Map<String, String> levelIds = priorityEnumIds(ec)
        (statementChanges ?: []).each { Map change ->
            if (!ours.contains(change.id as String)) ec.message.addError("Statement ${change.id} is not part of audit ${audit.auditCode}.")
            else if (change.containsKey("text") && !normalize(change.text)) ec.message.addError("Statement ${change.id} needs its text.")
            else if (normalize(change.priority) && !levelIds[normalize(change.priority)]) ec.message.addError(notALevel(change.priority))
            else if (change.containsKey("hints")) {
                // DAR-BE-349: checked whole before anything is written; each fault names its hint.
                String code = statements.find { it.statementId == change.id }?.statementCode
                ((List<String>) AuditHints.validate(change.hints).errors).each { String e ->
                    ec.message.addError("Statement ${code}, ${e.substring(0, 1).toLowerCase(Locale.ROOT)}${e.substring(1)}".toString())
                }
            }
        }
        (reasonChanges ?: []).each { Map change ->
            String statementId = normalize(change.statement), conclusion = normalize(change.conclusion), level = normalize(change.priority)
            def reason = conclusion ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", conclusion).useCache(true).one() : null
            if (!ours.contains(statementId)) ec.message.addError("Statement ${change.statement} is not part of audit ${audit.auditCode}.")
            else if (!conclusion) ec.message.addError("A reason's level needs its conclusion.")
            else if (level && !levelIds[level]) ec.message.addError(notALevel(level))
            else if (level && conclusion == "UNEXPLAINED") ec.message.addError("An Unexplained finding takes its statement's level.")
            else if (level && reason?.enumTypeId != "DarpanConclusion") ec.message.addError("${conclusion} is not a reason.".toString())
            else if (level && reasonClosesEverywhere(ec, tenantId, statementId, conclusion)) {
                String code = statements.find { it.statementId == statementId }?.statementCode
                ec.message.addError("${reason.description ?: conclusion} closes every finding on ${code}'s checks, so it takes no level.".toString())
            }
        }
        Map current = AuditSchedule.scheduleOf(ec, audit)
        String time = schedule ? normalize(schedule.time) ?: current.time : null
        String zone = schedule ? normalize(schedule.timeZone) ?: current.timeZone : null
        if (time && !(time ==~ /([01]\d|2[0-3]):[0-5]\d/)) ec.message.addError("The time must be HH:mm, got ${time}.")
        if (zone) {
            try { ZoneId.of(zone) } catch (Exception ignored) { ec.message.addError("${zone} is not a time zone.") }
        }
        Integer periodsBack = null
        if (recheckEndedPeriods?.containsKey("periodsBack") && normalize(recheckEndedPeriods.periodsBack as String)) {
            String given = normalize(recheckEndedPeriods.periodsBack as String)
            periodsBack = given ==~ /\d{1,3}/ ? given as Integer : null
            if (periodsBack == null || periodsBack < 1 || periodsBack > 120) {
                ec.message.addError("How far back to re-check must be a whole number of periods from 1 to 120, or blank for all; got ${given}.".toString())
            }
        }
        if (runEmail != null) {
            // Who gets every run's findings and CSVs is a tenant admin's call (security review, 2026-11-10); the rest of the
            // settings keep the edit access the service checks.
            if (!TenantAccessSupport.isTenantAdminLive(ec, tenantId)) {
                ec.message.addError("Only a tenant admin can change who gets audit ${audit.auditCode}'s run email.".toString())
            } else {
                AuditRunUpdateSupport.runEmailErrors(ec, tenantId, runEmail).each { ec.message.addError(it) }
            }
        }
        if (ec.message.hasError()) return

        Timestamp now = ec.user.nowTimestamp
        if (normalize(name) && normalize(name) != audit.auditName) {
            def row = rows(ec, "darpan.audit.Audit", tenantId).condition("auditId", audit.auditId).list().find()
            row.set("auditName", normalize(name)); row.update()
        }
        // DAR-BE-476: null keeps both; a field left out keeps its value.
        if (recheckEndedPeriods != null) {
            def row = rows(ec, "darpan.audit.Audit", tenantId).condition("auditId", audit.auditId).list().find()
            if (recheckEndedPeriods.containsKey("active")) row.set("recheckEndedPeriods", recheckEndedPeriods.active in [true, "true", "Y"] ? "Y" : "N")
            if (recheckEndedPeriods.containsKey("periodsBack")) row.set("recheckPeriodsBack", periodsBack)
            row.update()
        }
        (statementChanges ?: []).each { Map change ->
            def row = rows(ec, "darpan.audit.AuditStatement", tenantId).condition("statementId", change.id).list().find()
            if (change.containsKey("text")) row.set("statementText", normalize(change.text))
            if (change.containsKey("active")) row.set("isActive", change.active in [true, "true", "Y"] ? "Y" : "N")
            if (change.containsKey("hints")) row.set("hintsJson", AuditHints.validate(change.hints).hintsJson)
            row.update()
        }
        (statementChanges ?: []).findAll { it.containsKey("priority") }.each { Map change ->
            ec.service.sync().name("facade.AuditFacadeServices.set#AuditStatementPriority").parameters([companyUserGroupId: tenantId,
                    statementId: change.id, priorityEnumId: levelIds[normalize(change.priority)]]).call()
        }
        (reasonChanges ?: []).each { Map change ->
            ec.service.sync().name("facade.AuditFacadeServices.set#AuditReasonPriority").parameters([companyUserGroupId: tenantId,
                    statementId: normalize(change.statement), conclusionEnumId: normalize(change.conclusion),
                    priorityEnumId: levelIds[normalize(change.priority)]]).call()
        }
        if (schedule) {
            Map stamp = [scheduleTime: time, scheduleTimeZone: zone, scheduleActive: schedule.active in [true, "true", "Y"] ? "Y" : "N"]
            def row = rows(ec, "darpan.audit.Audit", tenantId).condition("auditId", audit.auditId).list().find()
            row.setAll(stamp); row.update()
            Map stamped = audit + stamp
            AuditCheckAutomation.ensureAutomations(ec, tenantId, stamped)   // a new check's automation is made on the schedule just saved
            AuditSchedule.applySchedule(ec, tenantId, stamped, now)
        } else if ((statementChanges ?: []).any { it.containsKey("active") }) {
            // DAR-BE-478: a statement turned off pauses the automations only it used; turned on, they run (or are made) again.
            AuditCheckAutomation.ensureAutomations(ec, tenantId, audit)
            AuditSchedule.applySchedule(ec, tenantId, audit, now)
        }
        if (runEmail != null) AuditRunUpdateSupport.saveRunEmail(ec, tenantId, audit.auditId as String, runEmail)
    }

    /**
     * DAR-BE-349. A statement's stored hints as a list, as stored (a save checks them; one loaded by hand shows as it is, so it
     * can be fixed); [] when it has none or the text is not a JSON list.
     */
    static List hintsOf(Object hintsJson) {
        String text = hintsJson?.toString()?.trim()
        if (!text) return []
        try {
            Object parsed = new groovy.json.JsonSlurper().parseText(text)
            return parsed instanceof List ? (List) parsed : []
        } catch (groovy.json.JsonException ignored) {
            return []
        }
    }

    static final String CLOSES_ALL = "all", CLOSES_SOME = "some", CLOSES_NONE = "none"

    /**
     * DAR-BE-348, builder call 5. True when the reason (a conclusion) is expected on every check of the statement that can
     * reach it, so every finding it reaches closes and a level would never apply: settings refuses one, and so does the agent.
     * False for another tenant's statement.
     */
    static boolean reasonClosesEverywhere(def ec, String tenantId, String statementId, String conclusionEnumId) {
        if (!tenantId || !normalize(statementId) || !normalize(conclusionEnumId)) return false
        List<Map> statements = rows(ec, "darpan.audit.AuditStatement", tenantId).condition("statementId", normalize(statementId)).list()*.getMap()
        if (!statements) return false
        Map reason = reasonsOf(ec, tenantId, checksByStatement(ec, tenantId, statements), [:])[normalize(statementId)]
                .find { it.conclusion == normalize(conclusionEnumId) }
        return reason?.closes == CLOSES_ALL
    }

    /**
     * DAR-BE-348. Each statement's reasons, in its checks' order: the conclusions its checks' runs can reach (the
     * RuleSetConclusionRule rows of each run's compare scopes), DAR-BE-353 only those the rows its link reports can reach, so
     * statements sharing one run do not each list the whole tree (reasonsFrom). A cause hidden on a run (HIDE) never becomes a finding
     * there; Unexplained is no reason (its findings carry none and take the statement's level). checks: how many of the
     * statement's checks reach it; closesOn: on how many it is expected (EXPECTED, which closes the finding); closes: all,
     * some or none. An override no check reaches any more is listed as well (checks 0), so its level shows and can be cleared.
     * (A link's own code list, AuditStatementCheck.conclusionCodes, was retired by DAR-BE-196 and removed in S99-323.)
     */
    private static Map<String, List<Map>> reasonsOf(def ec, String tenantId, Map<String, List<Map>> checksByStatement,
                                                    Map<String, Map<String, String>> overrides) {
        List<String> runIds = checksByStatement.values().flatten()*.savedRunId.findAll { it }.collect { it as String }.unique()
        Map<String, String> runOfScope = runIds ? rows(ec, "darpan.rule.RuleSetCompareScope", tenantId)
                .condition("ruleSetId", EntityCondition.IN, runIds).list().collectEntries { [(it.compareScopeId as String): it.ruleSetId as String] } : [:]
        Map<String, List<Map>> rulesByRun = [:]
        (runOfScope ? rows(ec, "darpan.rule.RuleSetConclusionRule", tenantId)
                .condition("compareScopeId", EntityCondition.IN, runOfScope.keySet() as List).orderBy("sequenceNum").list() : []).each { rule ->
            rulesByRun.computeIfAbsent(runOfScope[rule.compareScopeId as String]) { [] } << rule.getMap()
        }
        Map<String, String> labels = [:]
        Closure<String> labelOf = { String id ->
            labels.computeIfAbsent(id) {
                def e = ec.entity.find("moqui.basic.Enumeration").condition("enumId", id).useCache(true).one()
                return (e?.description ?: e?.enumCode ?: id) as String
            }
        }
        return reasonsFrom(checksByStatement, rulesByRun, overrides, labelOf)
    }

    /**
     * DAR-BE-353. reasonsOf without the reads: checksByStatement's checks carry savedRunId and their link's linkDiffTypes;
     * rulesByRun holds each run's RuleSetConclusionRule rows (all its compare scopes) in sequence order. A check reaches the
     * nodes its link's rows can conclude in (reaches); hidden and expected are read on those nodes alone, as the run concludes
     * that check's rows: any HIDE node hides the cause, any EXPECTED one expects it. A link's ruleIds do not narrow: a cause
     * tree node names a bucket, not the rule that raised the row, so every rule check of a run reaches all its RULE causes.
     */
    static Map<String, List<Map>> reasonsFrom(Map<String, List<Map>> checksByStatement, Map<String, List<Map>> rulesByRun,
                                              Map<String, Map<String, String>> overrides, Closure<String> labelOf) {
        Map<String, List<Map>> nodesByRun = rulesByRun.collectEntries { String run, List<Map> rules -> [(run): AuditSettingsSupport.nodesOf(rules)] }
        return checksByStatement.collectEntries { String statementId, List<Map> checks ->
            Map<String, int[]> counts = new LinkedHashMap<>()   // conclusion -> [checks, closesOn]
            checks.each { Map check ->
                Map<String, Boolean> causes = new LinkedHashMap<>()   // conclusion -> expected, in rule order
                Set<String> hidden = [] as Set
                // DAR-BE-398: get, not [x as String]: Groovy 5 reads a subscript on a null String as a property named null and throws.
                (nodesByRun.get(check.savedRunId) ?: []).each { Map node ->
                    // Qualified: a bare static call from a closure nested in a closure fails with "argument type mismatch".
                    if (!AuditSettingsSupport.reaches(check.linkDiffTypes as String, node.bucket as String)) return
                    if (node.outcome == "HIDE") hidden.add(node.conclusion as String)
                    causes.put(node.conclusion as String, (causes[node.conclusion as String] ?: false) || node.outcome == "EXPECTED")
                }
                causes.each { String conclusion, Boolean expected ->
                    if (hidden.contains(conclusion)) return
                    int[] c = counts.computeIfAbsent(conclusion) { new int[2] }
                    c[0]++
                    if (expected) c[1]++
                }
            }
            Map<String, String> levels = overrides?.get(statementId) ?: [:]
            List<Map> out = counts.collect { String conclusion, int[] c ->
                [conclusion: conclusion, label: labelOf(conclusion), priority: levels[conclusion],
                 closes: c[1] == c[0] ? CLOSES_ALL : c[1] > 0 ? CLOSES_SOME : CLOSES_NONE, closesOn: c[1], checks: c[0]] as Map
            }
            levels.keySet().findAll { !counts.containsKey(it) }.each { String conclusion ->
                out << [conclusion: conclusion, label: labelOf(conclusion), priority: levels[conclusion], closes: CLOSES_NONE,
                        closesOn: 0, checks: 0]
            }
            [(statementId): out]
        } as Map<String, List<Map>>
    }

    /**
     * DAR-BE-444 (e). Pure. One order cause, two copies (gorjana: R7 expected "Store sale returned in full right away", R1 over the
     * same orders did not, and opened 150 findings R7 expected). Until the brain owns order causes (DAR-BE-151), sibling runs
     * should expect the same causes: each run answers the causes a sibling expects and it does not (it lacks them, or counts
     * them), with the siblings that expect them. keyByRun: run -> sidesKey, null when not known. Runs with no gap are left out.
     */
    static Map<String, List<Map>> causeGaps(Map<String, List<Map>> keyByRun, Map<String, List<Map>> rulesByRun) {
        Map<String, List<Map>> nodes = keyByRun.keySet().collectEntries { String run -> [(run): AuditSettingsSupport.nodesOf(rulesByRun.get(run) ?: [])] }
        Map<String, List<Map>> out = new TreeMap<>()
        keyByRun.each { String run, List<Map> key ->
            if (!key) return
            Set<String> expects = nodes.get(run).findAll { it.outcome == "EXPECTED" }*.conclusion as Set<String>
            // A run judges the buckets its tree has nodes for (a node with no bucket, or an empty tree, judges every one): a
            // one-direction statement such as R7 has none for the other direction, so a cause there is not its to expect.
            Set<String> judged = nodes.get(run) ? nodes.get(run)*.bucket as Set<String> : [null] as Set<String>
            Map<String, List<String>> lacking = new TreeMap<>()
            keyByRun.each { String other, List<Map> otherKey ->
                if (other == run || !siblings(key, otherKey)) return
                // A hand-off (an EXPECTED node naming the check that reports its rows) is not a cause the siblings share.
                nodes.get(other).findAll { it.outcome == "EXPECTED" && !it.owner && it.bucket != NO_BUCKET }.each { Map n ->
                    if (expects.contains(n.conclusion as String)) return
                    if (n.bucket != null && !judged.contains(null) && !judged.contains(n.bucket as String)) return
                    List<String> on = lacking.computeIfAbsent(n.conclusion as String) { [] }
                    if (!on.contains(other)) on << other
                }
            }
            if (lacking) out.put(run, lacking.collect { String c, List<String> runs -> [conclusion: c, expectedOn: runs.sort()] as Map })
        }
        return out
    }

    /**
     * A two-sided run's sides ([systemEnumId, recordType] each: its endpoint and its check's record type for that side) as
     * [system: root system, subject: subjectOf(recordType)], ordered; null for a one-sided run. The endpoint alone does not
     * say which records are read: R7 reads HotWax orders (OMS_GQL) and R1 HotWax order lines (OMS_ORDER_ITEMS_GQL).
     */
    static List<Map> sidesKey(List<Map> sides) {
        if (sides == null || sides.size() != 2 || sides.any { !it?.systemEnumId }) return null
        return sides.collect { Map side ->
            [system: AuditAutomationSupport.rootSystem(side.systemEnumId as String), subject: subjectOf(side.recordType as String)]
        }.sort { Map a, Map b -> a.system <=> b.system ?: (a.subject == null ? 1 : 0) <=> (b.subject == null ? 1 : 0) ?: a.subject <=> b.subject }
    }

    /** Same systems, and the same subject on each side both name, at least one of them: one subject read from the same systems. */
    private static boolean siblings(List<Map> a, List<Map> b) {
        if (!a || !b || a*.system != b*.system) return false
        boolean shared = false
        for (int i = 0; i < a.size(); i++) {
            if (a[i].subject == null || b[i].subject == null) continue
            if (a[i].subject != b[i].subject) return false
            shared = true
        }
        return shared
    }

    /** A check's record type as the subject a cause is about: an order line or a sales order is about its order, an RMA its return. */
    static String subjectOf(String recordType) {
        String type = normalize(recordType)
        if (!type) return null
        String lower = type.toLowerCase()
        return lower.contains("order") ? "order" : lower.contains("return") || lower == "rma" ? "return" : type
    }

    /** DAR-BE-444 (e). causeGaps over the tenant's audit checks' runs: each run's endpoints, and its check's record types. */
    static Map<String, List<Map>> causeGapsOf(def ec, String tenantId) {
        // EntityList.findAll unboxes the closure's answer: a Boolean, never a null id.
        List checks = rows(ec, "darpan.audit.AuditCheck", tenantId).list().findAll { it.savedRunId != null }
        List<String> runIds = checks*.savedRunId.collect { it as String }.unique()
        if (runIds.size() < 2) return [:]
        Map<String, Map<String, String>> typesByRun = [:]
        checks.each { def c ->
            Map<String, String> t = typesByRun.computeIfAbsent(c.savedRunId as String) { [:] }
            if (!t.FILE_1 && c.file1RecordType) t.FILE_1 = c.file1RecordType as String
            if (!t.FILE_2 && c.file2RecordType) t.FILE_2 = c.file2RecordType as String
        }
        Map<String, String> runOfScope = rows(ec, "darpan.rule.RuleSetCompareScope", tenantId).condition("ruleSetId", EntityCondition.IN, runIds)
                .list().collectEntries { [(it.compareScopeId as String): it.ruleSetId as String] }
        if (!runOfScope) return [:]
        Map<String, List<Map>> sides = [:]
        rows(ec, "darpan.rule.RuleSetCompareSource", tenantId).condition("compareScopeId", EntityCondition.IN, runOfScope.keySet() as List)
                .list().each { def s ->
                    String run = runOfScope[s.compareScopeId as String]
                    sides.computeIfAbsent(run) { [] } << [systemEnumId: s.systemEnumId, recordType: typesByRun.get(run)?.get(s.fileSide as String)]
                }
        Map<String, List<Map>> rulesByRun = [:]
        rows(ec, "darpan.rule.RuleSetConclusionRule", tenantId).condition("compareScopeId", EntityCondition.IN, runOfScope.keySet() as List)
                .orderBy("sequenceNum").list().each { rulesByRun.computeIfAbsent(runOfScope[it.compareScopeId as String]) { [] } << it.getMap() }
        return causeGaps(runIds.collectEntries { [(it): sidesKey(sides.get(it))] } as Map<String, List<Map>>, rulesByRun)
    }

    /** The settings' view of one run's gaps: [causesOthersExpect: [conclusion, label, expectedOn: check codes]], or nothing. */
    private static Map causesOthersExpect(def ec, List<Map> gaps, Map<String, List<String>> checkCodesByRun) {
        if (!gaps) return [:]
        return [causesOthersExpect: gaps.collect { Map g ->
            def e = ec.entity.find("moqui.basic.Enumeration").condition("enumId", g.conclusion).useCache(true).one()
            [conclusion: g.conclusion, label: (e?.description ?: g.conclusion) as String,
             expectedOn: ((List<String>) g.expectedOn).collectMany { checkCodesByRun.get(it) ?: [it] }.unique()]
        }]
    }

    /** NO_BUCKET: a node whose path names two buckets, which no row can match (ConclusionTreeSupport.matches reads each). */
    private static final String NO_BUCKET = "-"
    /** A repeated key's partner rows, DUPLICATE_IN_FILE_y_PAIRED. */
    private static final String PAIRED_SUFFIX = "_PAIRED"

    /**
     * DAR-BE-353. A run's cause nodes: [conclusion, outcome, bucket], the bucket the one its path names (its own, else its
     * nearest ancestor's; blank: any row; NO_BUCKET when the path names two). Unexplained and blank conclusions are dropped.
     */
    private static List<Map> nodesOf(List<Map> rules) {
        return chainsOf(rules).collect { Map chain ->
            Set<String> buckets = chain.buckets as Set<String>
            [conclusion: chain.conclusion, outcome: chain.outcome, owner: chain.owner,
             bucket: buckets.size() > 1 ? NO_BUCKET : buckets ? buckets.first() : null]
        } as List<Map>
    }

    /**
     * Each concluding node of one tree (Unexplained and blank conclusions dropped) with the appliesToBucket values on its
     * chain to the root: [conclusion, outcome, buckets]. A cycle ends the walk.
     */
    private static List<Map> chainsOf(List<Map> rules) {
        Map<Integer, Map> bySeq = rules.findAll { it.sequenceNum != null }.collectEntries { [((it.sequenceNum as int)): it] }
        return rules.findResults { Map rule ->
            String conclusion = normalize(rule.conclusionEnumId)
            if (!conclusion || conclusion == "UNEXPLAINED") return null
            Set<String> buckets = new LinkedHashSet<>()
            Set<Integer> seen = [] as Set
            for (Map n = rule; n != null && seen.add(n.sequenceNum as Integer);
                 n = normalize(n.parentSequenceNum) ? bySeq[n.parentSequenceNum as int] : null) {
                if (normalize(n.appliesToBucket)) buckets.add(normalize(n.appliesToBucket))
            }
            return [conclusion: conclusion, outcome: normalize(rule.outcome), owner: normalize(rule.ownerCheckCode), buckets: buckets]
        } as List<Map>
    }

    /** A cause chain that names no bucket: it applies to every row. */
    static final String ANY_BUCKET = "*"

    /**
     * DAR-OPS-029 D11 (OC53). The buckets a run's cause tree targets: for each concluding node (Unexplained skipped), every
     * appliesToBucket on its chain to the root, or ANY_BUCKET when the chain names none. A chain naming two buckets
     * (reaches' NO_BUCKET) adds each. Empty for a run with no tree. One reading of the tree for findingsFrom and the settings
     * page; read per compare scope, since a node's parent is in its own tree.
     */
    static Set<String> targetedBuckets(def ec, String tenantId, String savedRunId) {
        if (!tenantId || !normalize(savedRunId)) return [] as Set<String>
        List<String> scopeIds = rows(ec, "darpan.rule.RuleSetCompareScope", tenantId).condition("ruleSetId", normalize(savedRunId))
                .list()*.compareScopeId.collect { it as String }
        if (!scopeIds) return [] as Set<String>
        Map<String, List<Map>> byScope = rows(ec, "darpan.rule.RuleSetConclusionRule", tenantId)
                .condition("compareScopeId", EntityCondition.IN, scopeIds).orderBy("sequenceNum").list()*.getMap()
                .groupBy { it.compareScopeId as String }
        Set<String> out = new LinkedHashSet<>()
        byScope.values().each { List<Map> tree -> out.addAll(targetedBucketsFrom(tree)) }
        return out
    }

    /** targetedBuckets over one tree's RuleSetConclusionRule rows, without the reads. */
    static Set<String> targetedBucketsFrom(List<Map> rules) {
        Set<String> out = new LinkedHashSet<>()
        chainsOf(rules ?: []).each { Map chain ->
            Set<String> buckets = chain.buckets as Set<String>
            if (buckets) out.addAll(buckets) else out.add(ANY_BUCKET)
        }
        return out
    }

    /**
     * DAR-BE-353. Whether a statement link's rows can conclude in a node's bucket. A link that names no row type reports every
     * row but a repeated key's partner rows (DAR-OPS-029 S12, OC14: only a link naming DUPLICATE_IN_FILE_y_PAIRED reports
     * them, as findingsFrom records); a single-sided run's rows all conclude in FINDING (RunConclusionSupport), whatever their
     * type; a two-sided run's row type maps to its bucket exactly as the run concludes it (RunConclusionSupport.bucketOf).
     */
    static boolean reaches(String linkDiffTypes, String bucket) {
        if (bucket == NO_BUCKET) return false
        List<String> types = (linkDiffTypes ?: "").split(",")*.trim().findAll { it }
        if (!types && bucket?.endsWith(PAIRED_SUFFIX)) return false
        if (!bucket || !types || bucket == "FINDING") return true
        return types.any { String type -> RunConclusionSupport.bucketOf([diffType: type], null, null) == bucket }
    }

    /** DAR-BE-348. code -> enumId of each level (P0, P1, P2, KNOWN). */
    private static Map<String, String> priorityEnumIds(def ec) {
        return ec.entity.find("moqui.basic.Enumeration").condition("enumTypeId", "AuditPriority").useCache(true).list()
                .findAll { it.enumCode in AuditPriority.LEVELS }.collectEntries { [(it.enumCode as String): it.enumId as String] }
    }

    private static String notALevel(Object code) {
        return "${code} is not a priority: P0, P1, P2 or KNOWN.".toString()
    }

    @PackageScope static String tenantZone(def ec) {
        return TenantAccessSupport.resolveActiveTenantTimeZone(ec) ?: "UTC"
    }

    /** The audit's statements in report order; activeOnly drops those turned off (they run nothing). */
    @PackageScope static List<Map> statementsOf(def ec, String tenantId, Map audit, boolean activeOnly = false) {
        List<Map> all = rows(ec, "darpan.audit.AuditStatement", tenantId).condition("auditId", audit.auditId)
                .orderBy(["sequenceNum", "statementCode"]).list()*.getMap()
        return activeOnly ? all.findAll { (it.isActive ?: "Y") != "N" } : all
    }

    @PackageScope static Map<String, List<Map>> checksByStatement(def ec, String tenantId, List<Map> statements) {
        Map<String, List<Map>> out = statements.collectEntries { [(it.statementId as String): []] }
        if (!statements) return out
        List<Map> links = rows(ec, "darpan.audit.AuditStatementCheck", tenantId)
                .condition("statementId", EntityCondition.IN, statements*.statementId).orderBy(["sequenceNum", "checkId"]).list()*.getMap()
        Map<String, Map> checks = links ? rows(ec, "darpan.audit.AuditCheck", tenantId)
                .condition("checkId", EntityCondition.IN, links*.checkId.unique()).list().collectEntries { [(it.checkId): it.getMap()] } : [:]
        // DAR-BE-353: each check as linked to that statement, with the link's row types and rules (findingsFrom's narrowing).
        links.each { Map l ->
            Map check = checks[l.checkId as String]
            if (check) out[l.statementId as String] << (check + [linkDiffTypes: l.diffTypes, linkRuleIds: l.ruleIds])
        }
        return out
    }

    /** Every automation the audit's checks run through, on any of its statements (the settings page's count). */
    static List<Map> automationsOfAudit(def ec, String tenantId, Map audit) {
        List<Map> checks = checksByStatement(ec, tenantId, statementsOf(ec, tenantId, audit)).values().flatten()
                .unique { it.checkId } as List<Map>
        return automationsOf(ec, tenantId, checks)
    }

    @PackageScope static List<Map> automationsOf(def ec, String tenantId, List<Map> checks) {
        return automationRows(ec, tenantId, checks*.automationId.findAll { it }.unique() as List<String>)*.getMap()
    }

    @PackageScope static List automationRows(def ec, String tenantId, List<String> ids) {
        return ids ? rows(ec, "darpan.reconciliation.ReconciliationAutomation", tenantId)
                .condition("automationId", EntityCondition.IN, ids).orderBy("automationId").list() : []
    }

    @PackageScope static Map<String, String> runNames(def ec, String tenantId, List<String> ids) {
        return ids ? rows(ec, "darpan.rule.RuleSet", tenantId).condition("ruleSetId", EntityCondition.IN, ids).list()
                .collectEntries { [(it.ruleSetId): it.ruleSetName] } : [:]
    }

    @PackageScope static def rows(def ec, String entityName, String tenantId) {
        return darpan.facade.common.TenantScopedFinder.findGlobalUnscoped(ec, entityName, WHY)
                .condition("companyUserGroupId", tenantId).useCache(false)
    }
}
