package darpan.facade.common

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-417 wiring that needs Moqui: AccessScope.eecas.xml drops the scope on every write that can change an answer (R4).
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
