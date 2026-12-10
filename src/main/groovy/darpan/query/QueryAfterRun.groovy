package darpan.query

import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.automation.AutomationRuntimeSupport
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp
import java.time.DayOfWeek
import java.time.ZoneId

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.readField

/**
 * A query schedule that runs after a run instead of at a time: after its audit's run is done (DAR-BE-449,
 * UserScriptDeployment.afterAuditId; AuditRunUpdateSupport.send finds the whole audit idle) or after its automation's run
 * ends complete (DAR-BE-452, afterAutomationId; AutomationExecutionSupport.executeAutomation). Each such active schedule is
 * claimed for that run and made due now, and moqui-jexl's own scheduler runs it with its usual owner, lane and busy checks.
 * Its cron never comes due by itself; moqui-jexl needs one.
 */
class QueryAfterRun {
    private static final Logger logger = LoggerFactory.getLogger(QueryAfterRun.class)
    /** A Quartz cron that comes due once, on 1 January 2099: an after-run schedule's stored cron. */
    static final String NEVER_CRON = "0 0 0 1 1 ? 2099"
    /** The trigger columns: a schedule names at most one of them, and then no time. */
    static final String AUDIT = "afterAuditId"
    static final String AUTOMATION = "afterAutomationId"
    private static final Set<String> TRIGGERS = [AUDIT, AUTOMATION] as Set<String>
    /** The terminal outcomes of an automation's window that end it complete; any other keeps the whole run from firing. */
    // DAR-BE-415: a PARTIAL window finished with its reads whole (only judgements were left open), so the query still fires
    private static final Set<String> COMPLETE = [AutomationExecutionSupport.STATUS_SUCCEEDED, AutomationExecutionSupport.STATUS_PARTIAL,
                                                 AutomationExecutionSupport.STATUS_NO_DATA] as Set<String>
    private static final String WHY = "DAR-BE-449/452 after-run schedules: conditioned on the audit's or automation's tenant"

    private static def schedules(def ec, String tenantId, String trigger, String id) {
        if (!(trigger in TRIGGERS)) throw new IllegalArgumentException("Not a query schedule trigger: ${trigger}")
        return TenantScopedFinder.findGlobalUnscoped(ec, "jexl.script.UserScriptDeployment", WHY)
                .condition("companyUserGroupId", tenantId).condition(trigger, id).condition("isActive", "Y").useCache(false)
    }

    /** Whether the tenant has an active schedule that runs after this audit or automation (trigger: AUDIT or AUTOMATION). */
    static boolean hasSchedules(def ec, String tenantId, String trigger, String id) {
        if (!tenantId || !id) return false
        return schedules(ec, tenantId, trigger, id).count() > 0
    }

    /**
     * Makes each active schedule of the tenant that runs after this audit or automation due at now, once per run
     * (runStamp: morning|period for an audit, AE:automationExecutionId for an automation, kept in lastAuditRunStamp): each
     * row is locked and stamped in its own transaction, so two executions finishing together fire it once. Answers the
     * schedule ids made due.
     */
    static List<String> fire(def ec, String tenantId, String trigger, String id, String runStamp, Timestamp now) {
        if (!tenantId || !id || !runStamp) return []
        List<String> fired = []
        schedules(ec, tenantId, trigger, id).list()*.scriptDeploymentId.each { Object scheduleId ->
            boolean made = AutomationRuntimeSupport.runInNewTransaction(ec, "Could not make query schedule ${scheduleId} due after ${trigger} ${id}".toString()) { ->
                // list(), not one(): one() drops the tenant condition beside the full primary key.
                def row = schedules(ec, tenantId, trigger, id).condition("scriptDeploymentId", scheduleId).forUpdate(true).list().find()
                if (row == null || row.lastAuditRunStamp == runStamp) return false
                // DAR-BE-463: another day's run leaves it unclaimed, so that day's own run still fires it
                if (!onRunDay(row.afterRunDay as String, row.timeZone as String, now)) return false
                row.set("lastAuditRunStamp", runStamp)
                row.set("nextRunDate", now)
                row.update()
                return true
            } == true
            if (made) fired << (scheduleId as String)
        }
        return fired
    }

    /** DAR-BE-463. The weekdays a schedule may name, as the routine schedule's Day writes them. */
    static final List<String> DAYS = ["MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN"]

    /**
     * DAR-BE-463. Days as stored: "MON,SAT", in week order, once each; null for none or all seven (every day); "" when a
     * word is not a day (the caller refuses it). Pure.
     */
    static String runDays(String days) {
        List<String> words = (days ?: "").toUpperCase().split(/[\s,]+/).findAll { it } as List<String>
        if (!words) return null
        if (words.any { !(it in DAYS) }) return ""
        List<String> week = DAYS.findAll { it in words }
        return week.size() == DAYS.size() ? null : week.join(",")
    }

    /** DAR-BE-463. Whether a run ending at now may fire a schedule held to days ("MON,SAT"; none: every run), in its zone (UTC if unreadable). Pure. */
    static boolean onRunDay(String days, String zone, Timestamp now) {
        if (!days) return true
        ZoneId zoneId
        try { zoneId = ZoneId.of(zone ?: "UTC") } catch (Exception ignored) { zoneId = ZoneId.of("UTC") }
        DayOfWeek today = now.toInstant().atZone(zoneId).dayOfWeek
        return DAYS[today.value - 1] in days.split(",")
    }

    /**
     * DAR-BE-452. The stamp of an automation run that ended complete (AE: and its last execution), or null when it did
     * not: it threw (no result), a window failed, was cancelled or is queued for a retry, or every window was another
     * execution's (skipped as a duplicate). A window that found no data ended complete. An SFTP run reports its one
     * execution flat.
     */
    static String completeRunStamp(Map result) {
        if (result == null) return null
        List<Map> windows = result.executionResults instanceof List ? (List<Map>) result.executionResults : [result]
        List<Map> own = windows.findAll { it?.statusEnumId != AutomationExecutionSupport.STATUS_SKIPPED_DUPLICATE }
        if (!own || !own.every { (it?.statusEnumId as String) in COMPLETE }) return null
        String executionId = normalize(own.last().automationExecutionId)
        return executionId ? "AE:${executionId}".toString() : null
    }

    /**
     * DAR-BE-452. After one execution of an automation, however it ended: when its run ended complete, the tenant's
     * schedules that run after that automation come due, once per run. A verify (one finding re-checked) is not a run.
     * Never throws: the execution's own outcome stands whatever happens here. Answers the schedule ids made due.
     */
    static List<String> afterAutomationRun(def ec, def automation, Map input, Map result) {
        try {
            if (input?.auditVerifyKeys) return []
            String stamp = completeRunStamp(result)
            String tenantId = normalize(readField(automation, "companyUserGroupId"))
            String automationId = normalize(readField(automation, "automationId"))
            if (!stamp || !tenantId || !automationId) return []
            return fire(ec, tenantId, AUTOMATION, automationId, stamp, ec.user.nowTimestamp as Timestamp)
        } catch (Throwable t) {
            logger.warn("After-automation query schedules of automation {} not made due: {}", readField(automation, "automationId"), t.message)
            return []
        }
    }
}
