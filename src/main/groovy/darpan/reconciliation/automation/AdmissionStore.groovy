package darpan.reconciliation.automation

import java.sql.Timestamp

/**
 * DAR-BE-410. Where RunAdmission writes down the runs it admits, so a restart can queue the waiting ones again
 * (docs/superpowers/specs/2026-12-09-admission-tickets-design.md). Every method runs in its own transaction and is
 * called only OUTSIDE RunAdmission's lock: a slow database must never stall a submit, a drain or a finishing run.
 *
 * A ticket is a Map: ticketId, tenantId, label, serviceName, parameters (Map), runTrigger, submittedByUserId,
 * instanceId (the JVM that queued or started it), statusId, createdDate, startedDate.
 */
interface AdmissionStore {
    String WAITING = "ADM_TKT_WAITING"
    String STARTED = "ADM_TKT_STARTED"
    String DONE = "ADM_TKT_DONE"
    String INTERRUPTED = "ADM_TKT_INTERRUPTED"
    String EXPIRED = "ADM_TKT_EXPIRED"
    /** The one service a ticket may start (a ticket row edited in the database can never start another). */
    String EXECUTE_AUTOMATION = "reconciliation.ReconciliationAutomationServices.execute#Automation"

    /** Writes a WAITING ticket and answers its id; throws when it cannot (the run is then refused, never promised). */
    String recordWaiting(Map ticket)
    /** STARTED by this instance; committed before the work is handed to a thread, so a WAITING ticket never began. */
    void markStarted(String ticketId, String instanceId)
    /** Back to WAITING: the start was refused (shutdown) or its STARTED write failed. */
    void markWaiting(String ticketId)
    void markDone(String ticketId)
    /** A ticket written for a run refused in the same submit (the tenant's waiting limit was reached meanwhile). */
    void delete(String ticketId)
    /** INTERRUPTED or EXPIRED, with the reason. */
    void markEnded(String ticketId, String statusId, String reason)
    /** WAITING and STARTED tickets of every instance but this one, oldest first: what a rebuild may touch. */
    List<Map> otherInstanceTickets(String instanceId)
    /** Tenants by their latest ticket start at or after the time, least recent first: the turn order a rebuild seeds. */
    List<String> tenantsByLastStart(Timestamp since)
    /** Whether the automation has an execution row created or touched at or after the time. */
    boolean executionSince(String automationId, Timestamp since)
}
