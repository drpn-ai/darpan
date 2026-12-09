package darpan.reconciliation.automation

import darpan.facade.common.TenantScopedFinder
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * DAR-BE-410. The AdmissionStore over darpan.reconciliation.AdmissionTicket. Every call runs on this store's own worker
 * thread, in a fresh ExecutionContext with no user that it destroys afterwards (the ScheduledJobRunner pattern; architect
 * review 2026-12-09), and the caller waits for it. So a write commits in its own transaction whoever calls (a person's
 * request thread or a run thread whose context Moqui already destroyed), and the tenant filter, which applies to Darpan's
 * user groups, never hides a ticket from the system. Writes go through anonymous-all, non-remote services
 * (ReconciliationAutomationServices.xml); reads through TenantScopedFinder.findGlobalUnscoped.
 */
class EntityAdmissionStore implements AdmissionStore {
    private static final Logger logger = LoggerFactory.getLogger(EntityAdmissionStore)
    static final String ENTITY = "darpan.reconciliation.AdmissionTicket"
    private static final String SERVICES = "reconciliation.ReconciliationAutomationServices."
    private static final String WHY = "DAR-BE-410 run admission: the system reads run tickets of every tenant"
    private static final long WAIT_SECONDS = 30

    private final def ecfi
    private final ExecutorService worker = Executors.newSingleThreadExecutor({ Runnable r ->
        Thread t = new Thread(r, "darpan-admission-store"); t.daemon = true; t
    } as ThreadFactory)

    EntityAdmissionStore(def ecfi) { this.ecfi = ecfi }

    /** Stops the worker (ToolFactory destroy). */
    void close() { worker.shutdownNow() }

    private <T> T onWorker(String what, Closure<T> body) {
        def future = worker.submit({ ->
            def ec = ecfi.getEci()
            try {
                return body.call(ec)
            } finally {
                ec.destroy()
            }
        } as Callable<T>)
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (ExecutionException e) {
            throw (e.cause ?: e)
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true)
            throw new IllegalStateException("admission ticket ${what} took longer than ${WAIT_SECONDS} s".toString())
        }
    }

    private static Map callService(def ec, String service, Map params) {
        Map out = ec.service.sync().name(SERVICES + service).parameters(params).call() as Map
        if (ec.message.hasError()) {
            String errors = ec.message.errorsString
            ec.message.clearErrors()
            throw new IllegalStateException(errors)
        }
        return out ?: [:]
    }

    @Override
    String recordWaiting(Map ticket) {
        return onWorker("write") { def ec ->
            callService(ec, "record#AdmissionTicket", [companyUserGroupId: ticket.tenantId, label: ticket.label, serviceName: ticket.serviceName,
                    parameters: AdmissionTicketCodec.encode(ticket.parameters as Map), runTrigger: ticket.runTrigger,
                    submittedByUserId: ticket.submittedByUserId, instanceId: ticket.instanceId]).ticketId as String
        }
    }

    private void status(String ticketId, String statusId, Map extra = [:]) {
        onWorker("update") { def ec -> callService(ec, "update#AdmissionTicketStatus", [ticketId: ticketId, statusId: statusId] + extra) }
    }

    @Override void markStarted(String ticketId, String instanceId) { status(ticketId, STARTED, [instanceId: instanceId]) }
    @Override void markWaiting(String ticketId) { status(ticketId, WAITING) }
    @Override void markDone(String ticketId) { status(ticketId, DONE) }
    @Override void markEnded(String ticketId, String statusId, String reason) { status(ticketId, statusId, [endReason: reason]) }

    @Override
    void delete(String ticketId) {
        onWorker("delete") { def ec -> callService(ec, "delete#AdmissionTicket", [ticketId: ticketId]) }
    }

    @Override
    List<Map> otherInstanceTickets(String instanceId) {
        return onWorker("read") { def ec ->
            TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, WHY)
                    .condition("statusId", "in", [WAITING, STARTED])
                    .orderBy(["createdDate", "ticketId"]).useCache(false).list()
                    .findAll { it.instanceId != instanceId }
                    .collect { def row -> asTicket(row) }
        } as List<Map>
    }

    @Override
    List<String> tenantsByLastStart(Timestamp since) {
        return onWorker("read") { def ec ->
            Map<String, Timestamp> latest = [:]
            TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, WHY)
                    .condition("startedDate", ">=", since).useCache(false).list().each { def row ->
                String tenant = row.companyUserGroupId as String
                Timestamp started = row.startedDate as Timestamp
                if (latest[tenant] == null || started.after(latest[tenant])) latest[tenant] = started
            }
            latest.entrySet().sort { it.value }.collect { it.key }
        } as List<String>
    }

    @Override
    boolean executionSince(String automationId, Timestamp since) {
        return onWorker("read") { def ec ->
            def find = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.reconciliation.ReconciliationAutomationExecution",
                    "DAR-BE-410 run admission: did an interrupted run write its execution row (any tenant)")
            find.condition("automationId", automationId)
            find.condition(ec.entity.conditionFactory.makeCondition([
                    ec.entity.conditionFactory.makeCondition("createdDate", org.moqui.entity.EntityCondition.GREATER_THAN_EQUAL_TO, since),
                    ec.entity.conditionFactory.makeCondition("lastUpdatedDate", org.moqui.entity.EntityCondition.GREATER_THAN_EQUAL_TO, since)],
                    org.moqui.entity.EntityCondition.OR))
            find.useCache(false).count() > 0
        } as boolean
    }

    /** Whether the automation still exists, is active and is not archived: a rebuilt ticket of a gone one expires. */
    boolean automationLive(String automationId) {
        if (!automationId) return false
        return onWorker("read") { def ec ->
            def row = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.reconciliation.ReconciliationAutomation",
                    "DAR-BE-410 run admission: is a rebuilt ticket's automation still there (any tenant)")
                    .condition("automationId", automationId).useCache(false).one()
            row != null && row.isActive != "N" && row.isArchived != "Y"
        } as boolean
    }

    /** Deletes finished tickets that ended before the time; answers how many. */
    long purgeFinished(Timestamp endedBefore) {
        return onWorker("purge") { def ec -> (callService(ec, "purge#AdmissionTickets", [endedBefore: endedBefore]).purgedCount ?: 0L) as long } as long
    }

    /** One line to Darpan's alerts room (never a client room). */
    boolean postAlert(String text) {
        return onWorker("alert") { def ec -> darpan.ops.ErrorChatSupport.postAlertText(ec, text) } as boolean
    }

    /** maxTicketAgeHours, strictly: throws while the settings table has not loaded (an expiry never runs on a default). */
    int maxAgeHours() {
        return onWorker("setting") { def ec -> darpan.config.DarpanSettings.intValueStrict(AdmissionBoot.MAX_AGE_KEY) } as int
    }

    private static Map asTicket(def row) {
        return [ticketId         : row.ticketId, tenantId: row.companyUserGroupId, label: row.label, serviceName: row.serviceName,
                parameters       : AdmissionTicketCodec.decode(row.parameters as String), runTrigger: row.runTrigger,
                submittedByUserId: row.submittedByUserId, instanceId: row.instanceId, statusId: row.statusId,
                createdDate      : row.createdDate, startedDate: row.startedDate]
    }
}
