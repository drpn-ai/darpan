package darpan.audit

import darpan.reconciliation.automation.AutomationScheduler
import darpan.reconciliation.automation.AutomationWindows
import darpan.reconciliation.conclusion.ConclusionKeySupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Date
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-444 (d). Only the check that finally reports a row speaks about it (Aditi 2026-12-02: "hand-offs are not something
 * the user cares about, they just want to know what's wrong; whoever is the final one to report a finding should be the only
 * one talking about it"). A conclusion node that says "not mine" names the owner's checkCode (RuleSetConclusionRule
 * .ownerCheckCode); its rows are no finding of the handing check, and wait here (AuditHandOff) for the owner:
 * <ul>
 *   <li>the owner examined the row's key (its first field) for the same report date: it reported the row or judged it fine,
 *       so the handing check says nothing (COVERED; a finding this guard kept earlier closes, with the hand-off as reason);</li>
 *   <li>the owner's morning read did not hold it (it reads recent days only, or sets some records aside): the owner reads
 *       those keys by key (a verify run reporting under the same day, ASKED); a key it cannot examine even then is recorded as
 *       the handing check's own finding for that day (KEPT), the finding findingsFrom built for it;</li>
 *   <li>no such check, the handing check itself, an owner with no automation, or a row unsettled for
 *       {@link #MAX_UNSETTLED_DAYS} report dates (an owner whose read keeps failing): KEPT at once.</li>
 * </ul>
 * So a hand-off can never lose a row (gorjana R1 handed missing orders to R7, whose HotWax read set exchange orders aside: 19
 * store exchanges missing from NetSuite were reported by no statement). Every read carries an explicit companyUserGroupId.
 */
class AuditHandOffSupport {

    private static final Logger logger = LoggerFactory.getLogger(AuditHandOffSupport.class)

    static final String PENDING = "PENDING"
    static final String ASKED = "ASKED"
    static final String COVERED = "COVERED"
    static final String KEPT = "KEPT"
    /** A row handed and unsettled on this many report dates is kept on the next. */
    static final int MAX_UNSETTLED_DAYS = 2
    /** Settled rows are dropped once this many days older than the handing check's latest record. */
    static final int KEEP_DAYS = 7
    private static final String ENTITY = "darpan.audit.AuditHandOff"
    private static final String LEDGER = "audit.AuditLedgerServices"
    private static final String WHY = "DAR-BE-444 audit hand-offs, written by a scheduled run: explicit companyUserGroupId condition applied"

    /** A by-key read of the owner's automation; a test passes its own. Answers [submitted, error]. */
    private static final Closure<Map> DEFAULT_SUBMIT = { def ec, Map params, String tenantId ->
        AutomationScheduler.submitExecuteAutomationService(ec, params, tenantId)
    }
    static Closure<Map> submit = DEFAULT_SUBMIT

    /** Test-only: restores the submit seam. Idempotent; never called from src/main. */
    static void resetForTests() {
        submit = DEFAULT_SUBMIT
    }

    /**
     * The handing check's side, before it records its findings. handOffs: findingsFrom's [ownerCheckCode, ownerKey, finding,
     * handedAs]. Answers [kept: findings to record with this run's, held: record keys its close must leave alone while the owner
     * judges them]. Rows it no longer hands among the keys it examined are dropped.
     */
    static Map handOff(def ec, String tenantId, Map check, Map window, List<Map> handOffs, Collection<String> examined) {
        Date day = window?.auditReportDate as Date
        String fromCheckId = normalize(check?.checkId)
        if (day == null || !fromCheckId || !tenantId) return [kept: [], held: [] as Set]
        Set<String> examinedKeys = new HashSet<String>((examined ?: []) as Collection<String>)
        List<Map> kept = []
        Set<String> held = new LinkedHashSet<>()
        Map<String, List<String>> toAsk = [:]
        write(ec) {
            rows(ec, tenantId).condition("fromCheckId", fromCheckId)
                    .condition("reportDate", EntityCondition.LESS_THAN, shift(day, -KEEP_DAYS)).deleteAll()
            List mine = rows(ec, tenantId).condition("fromCheckId", fromCheckId).list()
            Map<String, Object> today = mine.findAll { it.reportDate == day }.collectEntries { [(it.recordKey as String): it] }
            Map<String, Date> firstHanded = [:]
            mine.findAll { it.reportDate < day && it.stateCode in [PENDING, ASKED] }.each {
                Date first = it.firstHandedDate as Date
                String key = it.recordKey as String
                if (firstHanded[key] == null || first < firstHanded[key]) firstHanded[key] = first
            }
            Map<String, Map> owners = ownersByCode(ec, tenantId, (handOffs ?: [])*.ownerCheckCode as Collection<String>)
            // An owner that already recorded this morning settled what it saw then; what it is handed now it reads by key.
            Set<String> ran = owners ? find(ec, tenantId, "darpan.audit.AuditCheckRun").condition("reportDate", day)
                    .condition("checkId", EntityCondition.IN, owners.values()*.checkId).list()*.checkId.collect { it as String } as Set<String> : [] as Set<String>
            Set<String> handedKeys = new HashSet<>()
            (handOffs ?: []).each { Map h ->
                Map finding = (Map) h.finding
                String key = finding?.recordKey as String
                if (!key || !handedKeys.add(key)) return
                def existing = today[key]
                if (existing?.stateCode == COVERED) return
                Map owner = owners[h.ownerCheckCode as String]
                Date first = [existing?.firstHandedDate as Date, firstHanded[key], day].findAll { it != null }.min()
                boolean keepNow = existing?.stateCode == KEPT || owner == null || owner.checkId == fromCheckId ||
                        !normalize(owner.automationId) || ChronoUnit.DAYS.between(first.toLocalDate(), day.toLocalDate()) >= MAX_UNSETTLED_DAYS
                String state = keepNow ? KEPT : ((existing?.stateCode as String) ?: PENDING)
                Map fields = [companyUserGroupId: tenantId, fromCheckId: fromCheckId, ownerCheckCode: h.ownerCheckCode,
                              reportDate: day, period: window.auditPeriod, recordKey: key, ownerKey: h.ownerKey ?: key,
                              firstHandedDate: first, stateCode: state, findingJson: JsonOutput.toJson([finding: finding, handedAs: h.handedAs]),
                              settledDate: keepNow ? now() : null]
                if (existing != null) existing.setAll(fields).update()
                else ec.entity.makeValue(ENTITY).setAll(fields + [createdDate: now()]).setSequencedIdPrimary().create()
                if (keepNow) {
                    kept << finding
                    if (existing?.stateCode != KEPT) logger.info("Audit check ${check.checkCode}: ${key} kept, " +
                            (owner == null ? "no check ${h.ownerCheckCode}" : "unsettled since ${first}"))
                } else {
                    held << key
                    if (state == PENDING && ran.contains(owner.checkId as String)) toAsk.computeIfAbsent(owner.checkCode as String) { [] } << (fields.ownerKey as String)
                }
            }
            // A row it no longer hands (its record changed) is no longer anyone's to settle.
            mine.findAll { it.stateCode in [PENDING, ASKED] && examinedKeys.contains(it.recordKey as String) &&
                    !handedKeys.contains(it.recordKey as String) && !(it.reportDate > day) }*.delete()
            mine.findAll { it.stateCode in [PENDING, ASKED] && it.reportDate < day && handedKeys.contains(it.recordKey as String) }*.delete()
        }
        // The owner already recorded this day: its morning keys are gone, so it reads these by key.
        toAsk.each { String code, List<String> keys -> ask(ec, tenantId, code, day, window.auditPeriod as String, keys) }
        return [kept: kept, held: held]
    }

    /**
     * The owner's side, after it recorded: settles the rows handed to it for this report date against the keys it examined. A
     * morning asks a by-key read for the rest; a by-key read (window.auditVerifyKeys) keeps what it asked about and still did
     * not examine, when every read was complete.
     */
    static Map settle(def ec, String tenantId, Map check, Map window, Collection<String> examined, String checkStatusEnumId) {
        Date day = window?.auditReportDate as Date
        String code = normalize(check?.checkCode)
        if (day == null || !code || !(checkStatusEnumId in ["AUDCS_RAN", "AUDCS_PARTIAL"])) return [covered: 0, kept: 0, asked: 0]
        List waiting = rows(ec, tenantId).condition("ownerCheckCode", code).condition("reportDate", day)
                .condition("stateCode", EntityCondition.IN, [PENDING, ASKED]).list()
        if (!waiting) return [covered: 0, kept: 0, asked: 0]
        Set<String> firsts = ((examined ?: []) as Collection<String>).collect { ConclusionKeySupport.firstField(it) } as Set<String>
        List<String> verifyKeys = (window.auditVerifyKeys ?: null) as List<String>
        Set<String> asked = verifyKeys == null ? null : verifyKeys.collect { ConclusionKeySupport.firstField(it as String) } as Set<String>
        // A partial owner did not judge all it examined, so it covers nothing (it closes nothing of its own either); a complete
        // read settles these later.
        List covered = checkStatusEnumId == "AUDCS_RAN" ? waiting.findAll { firsts.contains(it.ownerKey as String) } : []
        List open = waiting - covered
        List kept = asked != null && checkStatusEnumId == "AUDCS_RAN" ? open.findAll { asked.contains(it.ownerKey as String) } : []
        List<String> toAsk = asked == null ? open.findAll { it.stateCode == PENDING }.collect { it.ownerKey as String } : []
        write(ec) {
            (covered + kept).each { def row ->
                row.set("stateCode", covered.contains(row) ? COVERED : KEPT)
                row.set("settledDate", now())
                row.update()
            }
        }
        covered.groupBy { it.fromCheckId as String }.each { String fromCheckId, List rows -> closeKept(ec, tenantId, fromCheckId, day, rows) }
        kept.groupBy { it.fromCheckId as String }.each { String fromCheckId, List rows ->
            List<Map> findings = rows.collect { (Map) ((Map) new JsonSlurper().parseText(it.findingJson as String)).finding }
            // DAR-BE-401: run-less, under the owner's status; no scope, so nothing closes.
            ledger(ec, "${LEDGER}.record#CheckOutcome", [companyUserGroupId: tenantId, checkId: fromCheckId, reportDate: day,
                    period: rows[0].period, checkStamp: now(), checkStatusEnumId: checkStatusEnumId,
                    verdicts: [statements: findings.groupBy { it.statementCode as String }.collect { String statementCode, List<Map> broken ->
                        [statementCode: statementCode, broken: broken] }]])
            logger.info("Audit check ${code} could not examine ${rows.size()} record(s) handed to it on ${day}: kept by check ${fromCheckId}")
        }
        if (toAsk) ask(ec, tenantId, code, day, window.auditPeriod as String, toAsk)
        return [covered: covered.size(), kept: kept.size(), asked: toAsk.size()]
    }

    /**
     * A finding this guard kept for a row the owner now covers closes, with the hand-off as its reason. DAR-BE-401: only the
     * handing statement's finding: the handing check's other statements said nothing about the row, so theirs stay open.
     */
    private static void closeKept(def ec, String tenantId, String fromCheckId, Date day, List rows) {
        List<String> keys = rows*.recordKey.collect { it as String }
        long open = find(ec, tenantId, "darpan.audit.AuditFinding").condition("checkId", fromCheckId)
                .condition("recordKey", EntityCondition.IN, keys).condition("stateEnumId", "AUDFS_OPEN").count()
        if (open == 0) return
        Map<String, Map<String, Map>> reasonsByCode = [:]
        rows.each { def row ->
            Map json = (Map) new JsonSlurper().parseText(row.findingJson as String)
            String code = ((Map) json.finding)?.statementCode as String
            if (code) reasonsByCode.computeIfAbsent(code) { [:] }.put(row.recordKey as String, (Map) json.handedAs ?: [:])
        }
        if (!reasonsByCode) return
        ledger(ec, "${LEDGER}.record#CheckOutcome", [companyUserGroupId: tenantId, checkId: fromCheckId, reportDate: day,
                period: rows[0].period, checkStamp: now(), checkStatusEnumId: "AUDCS_RAN",
                verdicts: [scope: keys, statements: reasonsByCode.collect { String code, Map<String, Map> reasons ->
                    [statementCode: code, cleanReasons: reasons] }]])
    }

    /**
     * The owner's automation reads these keys by key, reporting under day in period (auditVerifyReportDate, DAR-BE-444 c). It
     * fires on the next calendar day in the automation's zone, seconds past midnight, so it is never the morning's own fire (an
     * execution is unique on its automation and fire time). Batches of AuditRecheckSupport.MAX_KEYS, each its own second.
     */
    private static void ask(def ec, String tenantId, String ownerCode, Date day, String period, List<String> ownerKeys) {
        Map owner = ownersByCode(ec, tenantId, [ownerCode])[ownerCode]
        String automationId = normalize(owner?.automationId)
        if (!automationId) return
        def automation = find(ec, tenantId, "darpan.reconciliation.ReconciliationAutomation").condition("automationId", automationId).one()
        ZoneId zone = AutomationWindows.automationZone(ec, automation)
        Instant midnight = day.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
        long offset = 1 + (System.currentTimeMillis() % 600_000L) / 1000L
        ownerKeys.unique().collate(AuditRecheckSupport.MAX_KEYS).eachWithIndex { List<String> batch, int i ->
            Map out = submit.call(ec, [automationId: automationId, scheduledFireTime: Timestamp.from(midnight.plusSeconds(offset + i)),
                                       auditVerifyKeys: batch, auditVerifyReportDate: day, auditVerifyPeriod: period], tenantId) ?: [:]
            if (out.submitted != true) {
                logger.warn("Audit check ${ownerCode}: by-key read of ${batch.size()} handed record(s) for ${day} not started: ${out.error ?: 'not submitted'}")
                return
            }
            write(ec) {
                rows(ec, tenantId).condition("ownerCheckCode", ownerCode).condition("reportDate", day).condition("stateCode", PENDING)
                        .condition("ownerKey", EntityCondition.IN, batch).list().each { it.set("stateCode", ASKED); it.update() }
            }
        }
    }

    /** The tenant's checks by code: [checkId, checkCode, automationId]. */
    private static Map<String, Map> ownersByCode(def ec, String tenantId, Collection<String> codes) {
        Set<String> wanted = (codes ?: []).collect { normalize(it) }.findAll { it } as Set<String>
        if (!wanted) return [:]
        return find(ec, tenantId, "darpan.audit.AuditCheck").condition("checkCode", EntityCondition.IN, wanted).list()
                .collectEntries { [(it.checkCode as String): [checkId: it.checkId, checkCode: it.checkCode, automationId: it.automationId]] }
    }

    private static def rows(def ec, String tenantId) {
        return find(ec, tenantId, ENTITY)
    }

    private static def find(def ec, String tenantId, String entityName) {
        return darpan.facade.common.TenantScopedFinder.findGlobalUnscoped(ec, entityName, WHY)
                .condition("companyUserGroupId", tenantId).useCache(false)
    }

    /** The hand-off rows are the audit run's own bookkeeping, written whoever the run runs as (a scheduled run has no user). */
    private static void write(def ec, Closure body) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            body.call()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private static Map ledger(def ec, String serviceName, Map params) {
        Map out = AuditAutomationSupport.ledger.call(ec, serviceName, params)
        if (ec.message.hasError()) {
            logger.error("Audit hand-off ${serviceName} for check ${params.checkId} refused: ${ec.message.errorsString}")
            ec.message.clearErrors()
            return null
        }
        return out ?: [:]
    }

    private static Date shift(Date day, int days) {
        return Date.valueOf(day.toLocalDate().plusDays(days))
    }

    private static Timestamp now() {
        return new Timestamp(System.currentTimeMillis())
    }
}
