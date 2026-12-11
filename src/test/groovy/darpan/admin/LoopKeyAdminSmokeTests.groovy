package darpan.admin

import darpan.facade.auth.CliAccess
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.context.ArtifactAuthorizationException
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034. Only a super admin issues a self-starting loop's key (scope LOOP, 90 days), and only to a user who is an
 * editor and nothing more in every tenant. Synthetic tenants and users.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class LoopKeyAdminSmokeTests {
    private static final String SVC = "admin.LoopAdminServices.issue#LoopKey"
    private static final String ALPHA = "LKA_ALPHA"
    private static final String BETA = "LKA_BETA"
    private static final String LOOPER = "LKA_LOOPER"
    private static final String MIXED = "LKA_MIXED"
    private static final String FRESH = "LKA_FRESH"
    private static final String SUPER_ID = "LKA_SUPER"
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "loop-key-admin")
        ReconciliationSmokeTestSupport.loadSecuritySeed(ec)
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            [ALPHA, BETA].each { upsert(ec, "moqui.security.UserGroup", [userGroupId: it, description: it, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]) }
            [LOOPER, MIXED, SUPER_ID, FRESH].each { String u ->
                upsert(ec, "moqui.security.UserAccount", [userId: u, username: u.toLowerCase(), userFullName: u,
                        emailAddress: "${u.toLowerCase()}@example.com".toString(), disabled: "N",
                        requirePasswordChange: u == FRESH ? "Y" : "N"])
            }
            upsert(ec, "moqui.security.UserGroupMember", [userGroupId: "DARPAN_SUPER_ADMIN", userId: SUPER_ID, fromDate: FROM])
            // LOOPER: editor in ALPHA only. MIXED: editor in ALPHA, tenant admin in BETA. FRESH: editor in ALPHA, still on its
            // temporary password (user create forces a change at first sign-in).
            [[LOOPER, ALPHA, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID], [MIXED, ALPHA, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID],
             [FRESH, ALPHA, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID],
             [MIXED, BETA, TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID]].each { List m ->
                upsert(ec, "moqui.security.UserGroupMember", [userGroupId: "DARPAN_USER", userId: m[0], fromDate: FROM])
                upsert(ec, "moqui.security.UserGroupMember", [userGroupId: m[1], userId: m[0], fromDate: FROM])
                upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: m[1], userId: m[0],
                        permissionUserGroupId: m[2], fromDate: FROM])
            }
        }
    }

    @AfterAll
    void cleanup() { ReconciliationSmokeTestSupport.cleanupMoqui(ec) }

    @BeforeEach
    void reset() {
        asSystem(ec) {
            ec.entity.find("darpan.auth.CliSession").condition("userId", "in", [LOOPER, MIXED, SUPER_ID, FRESH]).deleteAll()
            ec.entity.find("moqui.security.UserLoginKey").condition("userId", "in", [LOOPER, MIXED, SUPER_ID, FRESH]).deleteAll()
        }
    }

    @Test
    void "only a super admin issues a loop key"() {
        Map gated = onThread(LOOPER.toLowerCase(), [userId: LOOPER], true)
        assertTrue((gated.errors as List).contains(AdminAccessSupport.SUPER_ADMIN_REQUIRED_MESSAGE), "${gated.errors}")
        assertEquals(0L, sessionCount(LOOPER))
    }

    @Test
    void "a loop key goes to an editor-only user, lives 90 days and opens a LOOP session"() {
        long before = System.currentTimeMillis()
        Map h = onThread(SUPER_ID.toLowerCase(), [userId: LOOPER], false)
        assertNull(h.authzDenied, "the admin passes the fence: ${h.authzDenied}")
        assertFalse(h.hasError as boolean, "${h.errors}")
        Map out = (Map) h.result
        assertTrue((out.loginKey as String)?.length() >= 40, "the raw key is returned once")
        long days = (((Timestamp) out.thruDate).time - before) / 86_400_000L as long
        assertTrue(days in [89L, 90L], "about 90 days, was ${days}")
        Map session = asSystem(ec) { ec.entity.find("darpan.auth.CliSession").condition("userId", LOOPER).useCache(false).one()?.getMap() }
        assertEquals(CliAccess.LOOP_SCOPE, session.scopeId)
        assertEquals(1L, asSystem(ec) { ec.entity.find("darpan.admin.AdminAuditLog").condition("targetId", LOOPER)
                .condition("serviceName", SVC).useCache(false).count() })
    }

    @Test
    void "a user with any role but editor is refused"() {
        Map mixed = onThread(SUPER_ID.toLowerCase(), [userId: MIXED], false)
        assertTrue(mixed.hasError as boolean, "a tenant admin elsewhere")
        Map admin = onThread(SUPER_ID.toLowerCase(), [userId: SUPER_ID], false)
        assertTrue(admin.hasError as boolean, "a Darpan admin")
        assertEquals(0L, sessionCount(MIXED) + sessionCount(SUPER_ID))
    }

    // Part D, 2026-12-11: prod refused every call from a key issued to an account still on its temporary password
    // ([PWDCHG] at key sign-in), so the loop saw only "CLI not turned on". The key is refused up front, with the fix named;
    // the forced change itself is a security control and stays: nothing here clears it.
    @Test
    void "a user who must still change their password is refused, with the fix named"() {
        Map fresh = onThread(SUPER_ID.toLowerCase(), [userId: FRESH], false)
        assertTrue(fresh.hasError as boolean, "a key that could never sign in")
        String why = (fresh.errors as List).join(" ")
        assertTrue(why.contains("sign in once") && why.contains("set a password"), why)
        assertEquals(0L, sessionCount(FRESH))
        assertEquals("Y", asSystem(ec) { ec.entity.find("moqui.security.UserAccount").condition("userId", FRESH).useCache(false).one().requirePasswordChange },
                "the forced change is left alone")
    }

    private long sessionCount(String userId) {
        asSystem(ec) { ec.entity.find("darpan.auth.CliSession").condition("userId", userId).useCache(false).count() }
    }

    private Map onThread(String username, Map params, boolean bypassFence) {
        Map holder = [:]
        Thread worker = new Thread({
            ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
            try {
                if (!tec.user.internalLoginUser(username)) throw new IllegalStateException("could not log in ${username}")
                def c = tec.service.sync().name(SVC).parameters(new LinkedHashMap(params))
                if (bypassFence) c.disableAuthz()
                try { holder.result = c.call() } catch (ArtifactAuthorizationException e) { holder.authzDenied = e }
                holder.errors = new ArrayList<String>(tec.message.errors)
                holder.hasError = tec.message.hasError()
            } catch (Throwable t) {
                holder.failure = t
            } finally {
                tec.destroy()
            }
        } as Runnable, "lka-${username}")
        worker.start()
        worker.join()
        if (holder.failure) throw (Throwable) holder.failure
        return holder
    }
}
