package darpan.facade.common

import darpan.reconciliation.automation.AutomationWindows
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext
import org.moqui.impl.context.ExecutionContextFactoryImpl

import java.sql.Timestamp
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-417 wiring that needs Moqui: AccessScope.eecas.xml drops the scope on every write that can change an answer
 * (R4), and AutomationWindows leaves no execution context on a thread it made one on (R5).
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccessScopeSmokeTests {
    private static final String TENANT = "KREWE"
    private static final String OTHER = "ACCESS_SCOPE_OTHER"
    private static final String USER_ID = "TEST_CUSTOMER_USER"
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-23 00:00:00")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        ec = ReconciliationSmokeTestSupport.initMoqui(ReconciliationSmokeTestSupport.resolveBackendRoot(), "access-scope-smoke")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        write("moqui.security.UserGroup", [userGroupId: OTHER, description: "Access scope other",
                                           groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
    }

    @AfterAll
    void cleanup() { ReconciliationSmokeTestSupport.cleanupMoqui(ec) }

    @BeforeEach
    void reset() {
        ec.message.clearErrors()
        assertEquals(TENANT, TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        assertNotNull(memo(), "a gate keeps the scope on the user context")
    }

    @Test
    void aMembershipWrittenInThisRequestDropsTheScope() {
        write("moqui.security.UserGroupMember", [userGroupId: OTHER, userId: USER_ID, fromDate: FROM])
        assertNull(memo())
        assertEquals([OTHER, TENANT] as Set, TenantAccessSupport.listAvailableTenants(ec)*.userGroupId as Set, "the next gate reads it")
    }

    @Test
    void aRoleWrittenInThisRequestDropsTheScope() {
        write(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: OTHER, userId: USER_ID,
                permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: FROM])
        assertNull(memo())
    }

    @Test
    void aTenantDisableOrRenameDropsTheScope() {
        write(TenantAccessSupport.TENANT_SETTING_ENTITY_NAME, [companyUserGroupId: OTHER, disabled: "N"])
        assertNull(memo(), "TenantSetting (deactivate#Tenant, reactivate#Tenant)")

        TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        write("moqui.security.UserGroup", [userGroupId: OTHER, description: "Access scope other, renamed",
                                           groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
        assertNull(memo(), "UserGroup")
    }

    @Test
    void onlyTheActiveTenantPreferenceDropsTheScope() {
        ec.user.setPreference(TenantAccessSupport.DISPLAY_NAME_PREFERENCE_KEY, "Someone")
        assertNotNull(memo(), "another preference changes nothing the scope holds")

        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, TENANT)
        assertNull(memo())
    }

    @Test
    void aWriteAfterAnErrorInTheSameRequestStillDropsTheScope() {
        ec.message.addError("an earlier step failed")
        try {
            ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, OTHER)
            assertNull(memo(), "Moqui skips an EECA while ec.message holds an error unless it runs on error")
        } finally {
            ec.message.clearErrors()
            ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, TENANT)
        }
    }

    @Test
    void aThreadThatHadNoExecutionContextKeepsNone() {
        ExecutionContextFactoryImpl ecfi = (ExecutionContextFactoryImpl) ec.factory
        AtomicReference<Object> zone = new AtomicReference<>()
        AtomicReference<Object> left = new AtomicReference<>("unset")
        AtomicReference<Throwable> failed = new AtomicReference<>()
        Thread worker = new Thread({
            try {
                zone.set(AutomationWindows.automationZone(null, [companyUserGroupId: TENANT]))
                left.set(ecfi.activeContext.get())
            } catch (Throwable t) {
                failed.set(t)
            }
        } as Runnable, "access-scope-smoke-bare")
        worker.start()
        worker.join(60_000L)

        assertNull(failed.get())
        assertTrue(zone.get() instanceof ZoneId)
        assertNull(left.get(), "the ec made for the read was destroyed, so a pooled thread carries no user or scope")
    }

    @Test
    void aThreadThatHadAnExecutionContextKeepsItsOwn() {
        ExecutionContextFactoryImpl ecfi = (ExecutionContextFactoryImpl) ec.factory
        AtomicReference<Boolean> same = new AtomicReference<>(false)
        AtomicReference<Throwable> failed = new AtomicReference<>()
        Thread worker = new Thread({
            def own = ecfi.getExecutionContext()
            try {
                AutomationWindows.automationZone(null, [companyUserGroupId: TENANT])
                same.set(ecfi.activeContext.get().is(own))
            } catch (Throwable t) {
                failed.set(t)
            } finally {
                ecfi.destroyActiveExecutionContext()
            }
        } as Runnable, "access-scope-smoke-owned")
        worker.start()
        worker.join(60_000L)

        assertNull(failed.get())
        assertTrue(same.get(), "an ec the thread already had is used and left in place")
    }

    private Object memo() { return ec.user.context.get(AccessScope.MEMO_KEY) }

    private void write(String entityName, Map<String, Object> fields) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
