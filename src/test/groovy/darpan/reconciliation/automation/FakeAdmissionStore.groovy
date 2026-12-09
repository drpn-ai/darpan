package darpan.reconciliation.automation

import java.sql.Timestamp

/**
 * DAR-BE-410. An AdmissionStore in memory, for the unit tests. Every call records itself and, when {@link #lockOf} is set,
 * fails the test if it runs while that RunAdmission's lock is held (no ticket write inside the lock, the e84f0854 lesson).
 */
class FakeAdmissionStore implements AdmissionStore {
    final Map<String, Map> tickets = new LinkedHashMap<>()
    final List<String> calls = []
    /** Executions by automationId: the times their rows were created or last touched. */
    final Map<String, List<Timestamp>> executions = [:]
    Object lockOf
    boolean failRecord = false
    boolean failStart = false
    boolean failDone = false
    private int next = 0
    Closure<Timestamp> clock = { -> new Timestamp(System.currentTimeMillis()) }

    private void call(String name) {
        if (lockOf != null && Thread.holdsLock(lockOf)) throw new AssertionError("AdmissionStore.${name} ran inside RunAdmission's lock".toString())
        calls << name
    }

    /** A ticket another instance left, as a rebuild finds it. */
    Map seed(Map ticket) {
        String id = ticket.ticketId ?: "T${++next}"
        Map row = [ticketId: id, statusId: AdmissionStore.WAITING, serviceName: AdmissionStore.EXECUTE_AUTOMATION, parameters: [:],
                   createdDate: clock.call()] + ticket + [ticketId: id]
        tickets[id] = row
        return row
    }

    @Override
    String recordWaiting(Map ticket) {
        call("recordWaiting")
        if (failRecord) throw new IllegalStateException("database unavailable")
        return seed(ticket + [statusId: AdmissionStore.WAITING]).ticketId as String
    }

    @Override
    void markStarted(String ticketId, String instanceId) {
        call("markStarted")
        if (failStart) throw new IllegalStateException("database unavailable")
        tickets[ticketId].putAll([statusId: AdmissionStore.STARTED, instanceId: instanceId, startedDate: clock.call()])
    }

    @Override
    void markWaiting(String ticketId) {
        call("markWaiting")
        tickets[ticketId].putAll([statusId: AdmissionStore.WAITING, startedDate: null])
    }

    @Override
    void markDone(String ticketId) {
        call("markDone")
        if (failDone) throw new IllegalStateException("database unavailable")
        tickets[ticketId].putAll([statusId: AdmissionStore.DONE, endedDate: clock.call()])
    }

    @Override
    void delete(String ticketId) {
        call("delete")
        tickets.remove(ticketId)
    }

    @Override
    void markEnded(String ticketId, String statusId, String reason) {
        call("markEnded")
        tickets[ticketId].putAll([statusId: statusId, endReason: reason, endedDate: clock.call()])
    }

    @Override
    List<Map> otherInstanceTickets(String instanceId) {
        call("otherInstanceTickets")
        return tickets.values().findAll { Map t ->
            t.instanceId != instanceId && t.statusId in [AdmissionStore.WAITING, AdmissionStore.STARTED]
        }.sort { Map a, Map b -> (a.createdDate as Timestamp) <=> (b.createdDate as Timestamp) ?: (a.ticketId as String) <=> (b.ticketId as String) }
                .collect { new LinkedHashMap(it) } as List<Map>
    }

    @Override
    List<String> tenantsByLastStart(Timestamp since) {
        call("tenantsByLastStart")
        Map<String, Timestamp> latest = [:]
        tickets.values().each { Map t ->
            Timestamp started = t.startedDate as Timestamp
            if (started == null || started.before(since)) return
            String tenant = t.tenantId as String
            if (latest[tenant] == null || started.after(latest[tenant])) latest[tenant] = started
        }
        return latest.entrySet().sort { it.value }.collect { it.key } as List<String>
    }

    @Override
    boolean executionSince(String automationId, Timestamp since) {
        call("executionSince")
        return (executions[automationId] ?: []).any { !it.before(since) }
    }
}
