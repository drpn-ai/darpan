package darpan.query

import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.automation.AutomationRuntimeSupport

import java.sql.Timestamp

/**
 * DAR-BE-449. A query schedule that runs after its audit (UserScriptDeployment.afterAuditId) instead of at a time: when
 * the audit's run is done (AuditRunUpdateSupport.send finds the whole audit idle), each such active schedule is claimed
 * for that run and made due now, and moqui-jexl's own scheduler runs it with its usual owner, lane and busy checks. Its
 * cron never comes due by itself; moqui-jexl needs one.
 */
class QueryAfterAudit {
    /** A Quartz cron that comes due once, on 1 January 2099: an after-audit schedule's stored cron. */
    static final String NEVER_CRON = "0 0 0 1 1 ? 2099"
    private static final String WHY = "DAR-BE-449 after-audit schedules: conditioned on the audit's tenant"

    private static def schedules(def ec, String tenantId, String auditId) {
        return TenantScopedFinder.findGlobalUnscoped(ec, "jexl.script.UserScriptDeployment", WHY)
                .condition("companyUserGroupId", tenantId).condition("afterAuditId", auditId).condition("isActive", "Y").useCache(false)
    }

    /** Whether the tenant has an active schedule that runs after this audit. */
    static boolean hasSchedules(def ec, String tenantId, String auditId) {
        if (!tenantId || !auditId) return false
        return schedules(ec, tenantId, auditId).count() > 0
    }

    /**
     * Makes each active after-audit schedule of the tenant's audit due at now, once per run (runStamp: morning|period):
     * each row is locked and stamped in its own transaction, so two executions finishing together fire it once. Answers
     * the schedule ids made due.
     */
    static List<String> fire(def ec, String tenantId, String auditId, String runStamp, Timestamp now) {
        if (!tenantId || !auditId || !runStamp) return []
        List<String> fired = []
        schedules(ec, tenantId, auditId).list()*.scriptDeploymentId.each { Object id ->
            boolean made = AutomationRuntimeSupport.runInNewTransaction(ec, "Could not make query schedule ${id} due after audit ${auditId}".toString()) { ->
                // list(), not one(): one() drops the tenant condition beside the full primary key.
                def row = schedules(ec, tenantId, auditId).condition("scriptDeploymentId", id).forUpdate(true).list().find()
                if (row == null || row.lastAuditRunStamp == runStamp) return false
                row.set("lastAuditRunStamp", runStamp)
                row.set("nextRunDate", now)
                row.update()
                return true
            } == true
            if (made) fired << (id as String)
        }
        return fired
    }
}
