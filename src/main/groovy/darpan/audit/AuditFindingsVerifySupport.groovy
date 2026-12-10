package darpan.audit

import darpan.reconciliation.automation.AutomationScheduler
import darpan.reconciliation.conclusion.ConclusionKeySupport
import org.moqui.entity.EntityCondition

import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-369. "Re-check all": every open finding of one statement, or of the whole audit, read again now by key, as
 * Resolve (DAR-BE-123, verify#AuditFinding) does for one. Aditi 2026-11-25 on RAILS R10: store fulfillments reached
 * NetSuite hours after the 02:06 check, and closing 26 findings meant 26 Resolves, each its own run and its own reads.
 * Here one verify run per automation carries all its keys: a run re-judges every check of its automation for those keys,
 * so checks sharing a saved run share the run. Each side reads the keys by their first field, at most
 * MAX_ORDERS_A_RUN of them a run (DRP-236). Like Resolve it writes no check run: health and the next read are unchanged.
 * Every read is pinned to the tenant with an explicit companyUserGroupId condition.
 */
class AuditFindingsVerifySupport {

    private static final String WHY = "audit re-check all, active tenant: explicit companyUserGroupId condition applied"

    /**
     * DRP-236. At most this many orders (first keys) a run. A verify reads its records by key with no date window, so NetSuite
     * matches every id against its whole history: gorjana R1's ~490 orders timed out at 180s three times, 43 answered in
     * 4.6s. The morning re-check keeps its window and still reads AuditRecheckSupport.MAX_KEYS at a time.
     */
    static final int MAX_ORDERS_A_RUN = 100

    /**
     * findings: [findingId, checkId, recordKey]; automationByCheck: checkId -> automationId. Answers
     * [runs: [[automationId, recordKeys]], skipped: [findingId whose check has no automation]]. Runs follow the
     * automations' first appearance; within one, a record key appears once and the batches split on the first key field
     * (an order's lines ride together), at most maxKeys first keys a run.
     */
    static Map plan(List<Map> findings, Map<String, String> automationByCheck, int maxKeys) {
        Map<String, Map<String, LinkedHashSet<String>>> byAutomation = [:]   // automation -> first key -> record keys
        List<String> skipped = []
        (findings ?: []).each { Map f ->
            String automationId = normalize(automationByCheck?.get(f.checkId as String))
            String key = normalize(f.recordKey as String)
            if (!key) return
            if (!automationId) { skipped << (f.findingId as String); return }
            byAutomation.computeIfAbsent(automationId) { new LinkedHashMap() }
                    .computeIfAbsent(ConclusionKeySupport.firstField(key)) { new LinkedHashSet<String>() } << key
        }
        List<Map> runs = []
        byAutomation.each { String automationId, Map<String, LinkedHashSet<String>> byFirst ->
            byFirst.keySet().toList().collate(Math.max(1, maxKeys)).each { List<String> firsts ->
                runs << [automationId: automationId, recordKeys: firsts.collectMany { byFirst[it] as List<String> }]
            }
        }
        return [runs: runs, skipped: skipped]
    }

    /**
     * Submits the re-check of the audit's open findings in one period, of one statement (by code) or all. Refused in words
     * (answer.error) when the statement is not the audit's. submit(params) defaults to the automation runner; a test
     * passes its own. Answers [findings, runs, skipped, checkedSince] (checkedSince: before the first submit, for
     * progress()).
     */
    static Map verify(def ec, String tenantId, Map audit, String statementCode, String period,
                      Closure<Map> submit = null) {
        List<String> statementIds = statementIds(ec, tenantId, audit, statementCode)
        if (statementIds == null) return [error: "Statement ${statementCode} is not part of audit ${audit.auditCode}.".toString()]
        List<Map> open = statementIds ? find(ec, tenantId, "darpan.audit.AuditFinding")
                .condition("statementId", EntityCondition.IN, statementIds).condition("period", normalize(period))
                .condition("stateEnumId", "AUDFS_OPEN").selectField("findingId,checkId,recordKey").orderBy("findingId")
                .list()*.getMap() : []
        List<String> checkIds = open*.checkId.unique() as List<String>
        Map<String, String> automationByCheck = checkIds ? find(ec, tenantId, "darpan.audit.AuditCheck")
                .condition("checkId", EntityCondition.IN, checkIds).list()
                .collectEntries { [(it.checkId as String): normalize(it.automationId as String)] } : [:]
        Map plan = plan(open, automationByCheck, MAX_ORDERS_A_RUN)
        Timestamp since = ec.user.nowTimestamp
        Closure<Map> send = submit ?: { Map params -> AutomationScheduler.submitExecuteAutomationService(ec, params, tenantId) }
        int submitted = 0
        Map<String, java.sql.Date> dayByAutomation = [:]
        (plan.runs as List<Map>).eachWithIndex { Map run, int i ->
            String automationId = run.automationId as String
            if (!dayByAutomation.containsKey(automationId)) dayByAutomation.put(automationId, latestReportDate(ec, tenantId,
                    automationByCheck.findAll { k, v -> v == automationId }.keySet(), normalize(period)))
            java.sql.Date day = dayByAutomation.get(automationId)
            Map out = send([automationId: automationId, scheduledFireTime: batchFireTime(since, i), auditVerifyKeys: run.recordKeys,
                            auditVerifyPeriod: normalize(period)] + (day ? [auditVerifyReportDate: day] : [:])) ?: [:]
            if (out.submitted == true) submitted++
            else ec.message.addError("Re-check of ${run.automationId} could not start: ${out.error ?: 'not submitted'}")
        }
        return [findings: open.size() - (plan.skipped as List).size(), runs: submitted, skipped: (plan.skipped as List).size(),
                checkedSince: since]
    }

    /**
     * DAR-BE-444 (c). The latest report date these checks' runs recorded in the period: a verify records under it, so what it
     * closes is not backdated. Null when none ran in the period (the verify then reports as a morning would).
     */
    static java.sql.Date latestReportDate(def ec, String tenantId, Collection<String> checkIds, String period) {
        if (!checkIds || !period) return null
        return find(ec, tenantId, "darpan.audit.AuditCheckRun").condition("checkId", EntityCondition.IN, checkIds)
                .condition("period", period).selectField("reportDate").orderBy("-reportDate").limit(1).list().find()?.reportDate as java.sql.Date
    }

    /**
     * DRP-182 (DAR-BE-444 f). Batch i's fire time: an execution is unique on its automation and fire time, so batches of one
     * automation sent at one time ran only the first. One second apart (a column that keeps no milliseconds still tells them
     * apart), the first at `since`.
     */
    static Timestamp batchFireTime(Timestamp since, int i) {
        return new Timestamp(since.time + 1000L * i)
    }

    /**
     * How far a re-check started at `since` has come: of the audit's findings in the period (one statement or all),
     * those checked since then, and of those how many are now closed. A finding whose read did not finish is not
     * checked, so a caller stops waiting after its own limit.
     */
    static Map progress(def ec, String tenantId, Map audit, String statementCode, String period, Object sinceGiven) {
        Timestamp since = sinceStamp(sinceGiven)
        List<String> statementIds = statementIds(ec, tenantId, audit, statementCode)
        if (statementIds == null) return [error: "Statement ${statementCode} is not part of audit ${audit.auditCode}.".toString()]
        List<Map> checked = statementIds && since ? find(ec, tenantId, "darpan.audit.AuditFinding")
                .condition("statementId", EntityCondition.IN, statementIds).condition("period", normalize(period))
                .condition("lastCheckedStamp", EntityCondition.GREATER_THAN_EQUAL_TO, since)
                .selectField("findingId,stateEnumId").list()*.getMap() : []
        // DAR-BE-444 (c): open findings it has not reached: a read that has not come back, or one that never read the key.
        long notChecked = statementIds && since ? find(ec, tenantId, "darpan.audit.AuditFinding")
                .condition("statementId", EntityCondition.IN, statementIds).condition("period", normalize(period))
                .condition("stateEnumId", "AUDFS_OPEN")
                .condition(ec.entity.conditionFactory.makeCondition([
                        ec.entity.conditionFactory.makeCondition("lastCheckedStamp", EntityCondition.EQUALS, null),
                        ec.entity.conditionFactory.makeCondition("lastCheckedStamp", EntityCondition.LESS_THAN, since)], EntityCondition.OR))
                .count() : 0L
        return [checked: checked.size(), closed: checked.count { it.stateEnumId == "AUDFS_FIXED" } as int, notChecked: notChecked as int]
    }

    /**
     * DAR-BE-375. `since` as the page sends it back: verify#AuditFindings' checkedSince reaches JSON as epoch millis, and
     * the page returns that number, which the service's Timestamp parameter does not convert (prod 3.4.10-3.4.12: "No
     * signature of method ... progress ... Long"). A Timestamp, epoch millis (number or digits) or an ISO instant; else null.
     */
    static Timestamp sinceStamp(Object since) {
        if (since instanceof Timestamp) return (Timestamp) since
        if (since instanceof Date) return new Timestamp(((Date) since).time)
        if (since instanceof Number) return new Timestamp(((Number) since).longValue())
        String text = since?.toString()?.trim()
        if (!text) return null
        if (text ==~ /\d{10,}/) return new Timestamp(text as long)
        try { return Timestamp.from(java.time.Instant.parse(text)) } catch (Exception ignored) { }
        try { return Timestamp.valueOf(text) } catch (Exception ignored) { }
        return null
    }

    /** The audit's statement ids: all of them for a blank code, the one with that code, or null when it has none. */
    private static List<String> statementIds(def ec, String tenantId, Map audit, String statementCode) {
        def q = find(ec, tenantId, "darpan.audit.AuditStatement").condition("auditId", audit.auditId)
        String code = normalize(statementCode)
        if (code) q = q.condition("statementCode", code)
        List<String> ids = q.list()*.statementId.collect { it as String }
        return code && !ids ? null : ids
    }

    private static def find(def ec, String tenantId, String entityName) {
        return darpan.facade.common.TenantScopedFinder.findGlobalUnscoped(ec, entityName, WHY)
                .condition("companyUserGroupId", tenantId).useCache(false)
    }
}
