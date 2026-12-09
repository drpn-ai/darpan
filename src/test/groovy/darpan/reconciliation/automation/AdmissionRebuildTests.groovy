package darpan.reconciliation.automation

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.util.concurrent.Executor

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-410. At boot the waiting runs the instance before this one left are queued again; a run that had started is
 * never run again (its rows are the watchdog's), and a run that waited longer than maxTicketAgeHours is dropped in words.
 * Only other instances' tickets are rebuilt, so a run this JVM already queued can never be queued twice.
 */
class AdmissionRebuildTests {

    private static class HandExecutor implements Executor {
        List<Runnable> started = []
        void execute(Runnable work) { started << work }
    }

    private static final long HOUR = 3_600_000L
    private final Timestamp now = new Timestamp(1_765_260_000_000L)
    private HandExecutor executor = new HandExecutor()
    private FakeAdmissionStore store = new FakeAdmissionStore(clock: { -> now })
    private List<String> ran = []
    private List<String> alerts = []

    private RunAdmission admission(int cap = 8, int perTenant = 5) {
        RunAdmission admission = new RunAdmission(cap, perTenant, 85, { -> null }, executor, 50)
        admission.useStore(store)
        store.lockOf = admission
        return admission
    }

    private Map rebuild(RunAdmission admission, Map overrides = [:]) {
        return AdmissionRebuild.run([
                store          : store,
                admission      : admission,
                now            : now,
                maxAgeHours    : { -> 6 },
                alert          : { String text -> alerts << text; true },
                workOf         : { Map ticket -> { -> ran << (ticket.label as String) } as Runnable },
                allowedServices: [AdmissionStore.EXECUTE_AUTOMATION] as Set,
        ] + overrides)
    }

    private Map waiting(String id, String tenant, long hoursAgo, Map extra = [:]) {
        return store.seed([ticketId: id, tenantId: tenant, label: "automation:${id}".toString(), instanceId: "OLD",
                           createdDate: new Timestamp(now.time - hoursAgo * HOUR), parameters: [automationId: "AUT_${id}".toString()],
                           submittedByUserId: "aditi"] + extra)
    }

    private void runAll() { while (ran.size() < executor.started.size()) executor.started[ran.size()].run() }

    @Test
    void anotherInstancesWaitingTicketsComeBackInTheOrderTheyWereAsked() {
        RunAdmission admission = admission(1, 1)
        waiting("T2", "A", 2)
        waiting("T1", "A", 3)
        waiting("T3", "A", 1)
        Map summary = rebuild(admission)
        assertEquals(3, summary.rebuilt)
        runAll(); runAll(); runAll()
        assertEquals(["automation:T1", "automation:T2", "automation:T3"], ran)
        assertTrue(store.tickets.values().every { it.statusId == AdmissionStore.DONE })
    }

    @Test
    void aTicketThisJvmQueuedBeforeTheRebuildIsNeverQueuedTwice() {
        RunAdmission admission = admission(1, 1)
        admission.submit("A", "first", { -> ran << "first" } as Runnable,
                [serviceName: AdmissionStore.EXECUTE_AUTOMATION, parameters: [automationId: "AUT_F"]])
        admission.submit("A", "mine", { -> ran << "mine" } as Runnable,
                [serviceName: AdmissionStore.EXECUTE_AUTOMATION, parameters: [automationId: "AUT_M"]])
        Map summary = rebuild(admission)
        assertEquals(0, summary.rebuilt, "this JVM's own WAITING and STARTED tickets are not the rebuild's")
        assertEquals(0, summary.interrupted)
        runAll(); runAll()
        assertEquals(["first", "mine"], ran)
        assertEquals(2, executor.started.size(), "each ran once")
        assertEquals(0, admission.snapshot().queued)
    }

    @Test
    void anotherInstancesTicketIsRebuiltWhileThisJvmsOwnIsNot() {
        RunAdmission admission = admission(1, 1)
        admission.submit("A", "busy", { -> ran << "busy" } as Runnable, [serviceName: AdmissionStore.EXECUTE_AUTOMATION, parameters: [:]])
        admission.submit("A", "mine", { -> ran << "mine" } as Runnable, [serviceName: AdmissionStore.EXECUTE_AUTOMATION, parameters: [:]])
        waiting("OTHER", "A", 1)
        Map summary = rebuild(admission)
        assertEquals(1, summary.rebuilt)
        runAll(); runAll(); runAll()
        assertEquals(["busy", "mine", "automation:OTHER"], ran)
    }

    @Test
    void aStartedTicketBecomesInterruptedAndIsNeverRunAgain() {
        RunAdmission admission = admission()
        Map started = waiting("S1", "A", 1, [statusId: AdmissionStore.STARTED, startedDate: new Timestamp(now.time - HOUR)])
        store.executions["AUT_S1"] = [new Timestamp(now.time - HOUR + 1000)]
        Map summary = rebuild(admission)
        assertEquals(1, summary.interrupted)
        assertEquals(AdmissionStore.INTERRUPTED, store.tickets[started.ticketId].statusId)
        assertTrue(executor.started.isEmpty(), "a run that had started is the watchdog's, not run again")
        assertTrue(alerts.isEmpty(), "its execution row exists, so the reaper's card covers it (Aditi 2026-12-09)")
    }

    @Test
    void aStartedTicketWithNoExecutionRowPostsOneAlertsLine() {
        RunAdmission admission = admission()
        waiting("S2", "ACME", 1, [statusId: AdmissionStore.STARTED, startedDate: new Timestamp(now.time - HOUR), label: "automation:AUT_S2"])
        store.executions["AUT_S2"] = [new Timestamp(now.time - 5 * HOUR)]
        rebuild(admission)
        assertEquals(1, alerts.size(), "Aditi 2026-12-09 11:44: one line when the JVM died between STARTED and the first row")
        assertTrue(alerts[0].contains("ACME") && alerts[0].contains("automation:AUT_S2"), alerts[0])
        assertTrue(alerts[0].contains("not run again"), alerts[0])
        assertTrue(executor.started.isEmpty())
    }

    @Test
    void aTicketOlderThanTheMaxAgeExpiresAndPostsTheAlertsLine() {
        RunAdmission admission = admission()
        Map old = waiting("OLD1", "ACME", 7)
        waiting("NEW1", "ACME", 5)
        Map summary = rebuild(admission)
        assertEquals(1, summary.expired)
        assertEquals(AdmissionStore.EXPIRED, store.tickets[old.ticketId].statusId)
        assertEquals(1, alerts.size())
        assertTrue(alerts[0].contains("ACME") && alerts[0].contains("automation:OLD1") && alerts[0].contains("aditi"), alerts[0])
        runAll()
        assertEquals(["automation:NEW1"], ran)
    }

    @Test
    void anUnreadableMaxAgeNeverExpiresOnAFallbackDefaultAndRebuildsNothing() {
        RunAdmission admission = admission()
        Map old = waiting("OLD2", "A", 30)
        Map summary = rebuild(admission, [maxAgeHours: { -> throw new IllegalStateException("settings table not loaded") }])
        assertEquals(true, summary.skipped)
        assertEquals(AdmissionStore.WAITING, store.tickets[old.ticketId].statusId, "kept for the next boot, not expired")
        assertTrue(executor.started.isEmpty(), "nothing old runs without its age checked")
        assertTrue(alerts.isEmpty())
    }

    @Test
    void aServiceOffTheAllowlistOrAGoneAutomationExpiresInsteadOfRunning() {
        RunAdmission admission = admission()
        Map foreign = waiting("F1", "A", 1, [serviceName: "admin.UserAdminServices.delete#User"])
        Map gone = waiting("G1", "A", 1)
        rebuild(admission, [workOf: { Map ticket -> ticket.ticketId == "G1" ? null : ({ -> ran << "x" } as Runnable) }])
        assertEquals(AdmissionStore.EXPIRED, store.tickets[foreign.ticketId].statusId)
        assertEquals(AdmissionStore.EXPIRED, store.tickets[gone.ticketId].statusId)
        assertTrue(executor.started.isEmpty())
    }

    @Test
    void theTurnOrderCarriesAcrossTheRebuild() {
        // Before the restart A started most recently, then B; C never started. One slot: C goes first, then B, then A.
        RunAdmission admission = admission(1, 1)
        store.seed([ticketId: "HA", tenantId: "A", statusId: AdmissionStore.DONE, instanceId: "OLD", startedDate: new Timestamp(now.time - 600_000)])
        store.seed([ticketId: "HB", tenantId: "B", statusId: AdmissionStore.DONE, instanceId: "OLD", startedDate: new Timestamp(now.time - 1_200_000)])
        waiting("A1", "A", 3)
        waiting("B1", "B", 2)
        waiting("C1", "C", 1)
        rebuild(admission)
        runAll(); runAll(); runAll()
        assertEquals(["automation:C1", "automation:B1", "automation:A1"], ran)
    }

    @Test
    void theRebuildWritesNothingInsideTheLock() {
        RunAdmission admission = admission(1, 1)
        waiting("L1", "A", 1)
        waiting("L2", "A", 7)
        waiting("L3", "A", 1, [statusId: AdmissionStore.STARTED, startedDate: new Timestamp(now.time - HOUR)])
        rebuild(admission)
        assertFalse(store.calls.isEmpty())
    }
}
