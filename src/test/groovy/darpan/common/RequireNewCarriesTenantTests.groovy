package darpan.common

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.automation.AutomationRuntimeSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-470: Moqui's runRequireNew runs its closure on a NEW thread (TransactionFacadeImpl requireNewThread = true), where
 * the tenant a scheduled job publishes (withSystemTenant) or a worker is handed (withRequestedTenant) — both ThreadLocals —
 * is gone, so every DARPAN_SCOPE_* read inside it finds nothing. TenantAccessSupport.runRequireNew carries both across.
 * No Moqui: the fake transaction runs the closure on a new thread and joins it, as Moqui does.
 */
class RequireNewCarriesTenantTests {

    /** An ec whose transaction.runRequireNew behaves like Moqui's: the work runs on a fresh thread, the caller waits. */
    private static Map fakeEc() {
        return [transaction: [runRequireNew: { Integer timeout, Object message, Closure work ->
            Object[] out = new Object[1]
            Throwable[] failed = new Throwable[1]
            Thread t = Thread.start('RequireNewTx') {
                try { out[0] = work.call() } catch (Throwable e) { failed[0] = e }
            }
            t.join()
            if (failed[0] != null) throw failed[0]
            return out[0]
        }]]
    }

    @AfterEach
    void reset() {
        TenantAccessSupport.resetForTests()
    }

    @Test
    void aScheduledJobsTenantReachesTheNewTransaction() {
        Object seen = TenantAccessSupport.withSystemTenant('GORJANA') {
            TenantAccessSupport.runRequireNew(fakeEc(), 30, 'test') { -> TenantAccessSupport.activeSystemTenantUserGroupId() }
        }
        assertEquals('GORJANA', seen)
    }

    @Test
    void aRequestedTenantReachesTheNewTransaction() {
        Object seen = TenantAccessSupport.withRequestedTenant('MALBON') {
            TenantAccessSupport.runRequireNew(fakeEc(), null, 'test') { -> TenantAccessSupport.activeRequestedTenantUserGroupId() }
        }
        assertEquals('MALBON', seen)
    }

    @Test
    void runInNewTransactionCarriesTheTenant() {
        Object seen = TenantAccessSupport.withSystemTenant('RAILS') {
            AutomationRuntimeSupport.runInNewTransaction(fakeEc(), 'test') { -> TenantAccessSupport.activeSystemTenantUserGroupId() }
        }
        assertEquals('RAILS', seen)
    }

    /** No tenant published: none appears inside, and the new thread leaves nothing behind for the caller. */
    @Test
    void noTenantStaysNoTenant() {
        Object seen = TenantAccessSupport.runRequireNew(fakeEc(), null, 'test') { -> TenantAccessSupport.activeSystemTenantUserGroupId() }
        assertNull(seen)
        assertNull(TenantAccessSupport.activeSystemTenantUserGroupId())
        assertNull(TenantAccessSupport.activeRequestedTenantUserGroupId())
    }
}
