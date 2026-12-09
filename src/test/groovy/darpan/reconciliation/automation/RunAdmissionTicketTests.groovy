package darpan.reconciliation.automation

import org.junit.jupiter.api.Test

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-410. A run waiting for a slot is written down as a ticket, so a restart can bring it back. Refused only for a
 * reason the person can act on now (the tenant's waiting limit, a ticket that could not be written); anything the
 * instance caused (the pool refusing at shutdown) leaves it queued. No ticket is written while RunAdmission's lock is held.
 */
class RunAdmissionTicketTests {

    private static class HandExecutor implements Executor {
        List<Runnable> started = []
        boolean reject = false
        void execute(Runnable work) {
            if (reject) throw new RejectedExecutionException("pool closed")
            started << work
        }
    }

    private static final Map TICKET = [serviceName: AdmissionStore.EXECUTE_AUTOMATION, parameters: [automationId: "AUT1"], runTrigger: "play"]

    private HandExecutor executor = new HandExecutor()
    private FakeAdmissionStore store = new FakeAdmissionStore()

    private RunAdmission admission(int cap, int perTenant, int maxWaiting = 50) {
        RunAdmission admission = new RunAdmission(cap, perTenant, 85, { -> null }, executor, maxWaiting)
        admission.useStore(store)
        store.lockOf = admission
        return admission
    }

    private static Runnable noop() { return { -> } as Runnable }

    @Test
    void aRunThatStartsAtOnceIsTicketedStartedThenDone() {
        RunAdmission admission = admission(2, 2)
        Map answer = admission.submit("A", "a1", noop(), TICKET)
        assertEquals(true, answer.submitted)
        assertEquals(false, answer.queued)
        Map ticket = store.tickets.values().first()
        assertEquals(AdmissionStore.STARTED, ticket.statusId, "STARTED is written before the work reaches a thread")
        assertEquals(admission.instanceId, ticket.instanceId)
        assertEquals("A", ticket.tenantId)

        executor.started[0].run()
        assertEquals(AdmissionStore.DONE, ticket.statusId)
        assertEquals(["recordWaiting", "markStarted", "markDone"], store.calls)
    }

    @Test
    void aQueuedRunKeepsItsTicketWaitingUntilItsTurn() {
        RunAdmission admission = admission(1, 1)
        admission.submit("A", "a1", noop(), TICKET)
        Map second = admission.submit("A", "a2", noop(), TICKET)
        assertEquals(true, second.queued)
        assertEquals([AdmissionStore.STARTED, AdmissionStore.WAITING], store.tickets.values()*.statusId)

        executor.started[0].run()
        assertEquals([AdmissionStore.DONE, AdmissionStore.STARTED], store.tickets.values()*.statusId)
    }

    @Test
    void overTheTenantsWaitingLimitTheRunIsRefusedAndNoTicketIsLeft() {
        RunAdmission admission = admission(1, 1, 1)
        admission.submit("A", "a1", noop(), TICKET)
        admission.submit("A", "a2", noop(), TICKET)
        int before = store.tickets.size()
        Map refused = admission.submit("A", "a3", noop(), TICKET)
        assertEquals(false, refused.submitted)
        assertTrue((refused.error as String).contains("runs waiting"), refused.error as String)
        assertEquals(before, store.tickets.size(), "a refused run leaves no ticket")
    }

    @Test
    void aTicketThatCannotBeWrittenRefusesTheRunAndNothingWaits() {
        RunAdmission admission = admission(1, 1)
        store.failRecord = true
        Map refused = admission.submit("A", "a1", noop(), TICKET)
        assertEquals(false, refused.submitted)
        assertTrue((refused.error as String).startsWith("Could not queue the run"), refused.error as String)
        assertTrue(executor.started.isEmpty())
        assertEquals(0, admission.snapshot().queued)
        assertFalse(admission.busy("a1"))
    }

    @Test
    void aPoolThatRefusesTheStartAtShutdownPutsTheTicketBackToWaiting() {
        RunAdmission admission = admission(2, 2)
        executor.reject = true
        Map answer = admission.submit("A", "a1", noop(), TICKET)
        assertEquals(true, answer.submitted, "the person was told queued, and it stays true")
        assertEquals(true, answer.queued)
        assertEquals(AdmissionStore.WAITING, store.tickets.values().first().statusId, "the next boot rebuilds it")
        assertEquals(0, admission.snapshot().running, "no slot is kept")
        assertEquals(1, admission.snapshot().queued)

        executor.reject = false
        admission.drain()
        assertEquals(1, executor.started.size(), "once the pool takes work again the run starts")
        assertEquals(AdmissionStore.STARTED, store.tickets.values().first().statusId)
    }

    @Test
    void aStartedWriteThatFailsKeepsTheRunWaitingAndItsSlotFree() {
        RunAdmission admission = admission(2, 2)
        store.failStart = true
        Map answer = admission.submit("A", "a1", noop(), TICKET)
        assertEquals(true, answer.queued)
        assertTrue(executor.started.isEmpty(), "a run whose STARTED was not written never begins")
        assertEquals(0, admission.snapshot().running)

        store.failStart = false
        admission.drain()
        assertEquals(1, executor.started.size())
    }

    @Test
    void aDoneWriteThatFailsStillFreesTheSlotAndStartsTheNext() {
        RunAdmission admission = admission(1, 1)
        admission.submit("A", "a1", noop(), TICKET)
        admission.submit("A", "a2", noop(), TICKET)
        store.failDone = true
        executor.started[0].run()
        assertEquals(2, executor.started.size())
        assertEquals(1, admission.snapshot().running)
    }

    @Test
    void noTicketIsWrittenWhileTheLockIsHeld() {
        // store.lockOf fails any store call made inside the lock; drive every path that writes.
        RunAdmission admission = admission(1, 1)
        admission.submit("A", "a1", noop(), TICKET)
        admission.submit("A", "a2", noop(), TICKET)
        executor.started[0].run()
        executor.reject = true
        executor.started[1].run()
        admission.submit("B", "b1", noop(), TICKET)
        assertTrue(store.calls.containsAll(["recordWaiting", "markStarted", "markDone", "markWaiting"]), store.calls.toString())
    }

    @Test
    void aRunSubmittedWithNoTicketWritesNothing() {
        RunAdmission admission = admission(2, 2)
        Map answer = admission.submit("A", "a1", noop())
        assertEquals(true, answer.submitted)
        assertTrue(store.calls.isEmpty(), "the scan and the retry pass are already durable: no ticket")
    }

    @Test
    void withNoStoreAPoolRefusalIsStillAnErrorAsBefore() {
        RunAdmission admission = new RunAdmission(2, 2, 85, { -> null }, executor, 50)
        executor.reject = true
        Map answer = admission.submit("A", "a1", noop(), TICKET)
        assertEquals(false, answer.submitted)
        assertNotNull(answer.error)
        assertNull(admission.store)
    }
}
