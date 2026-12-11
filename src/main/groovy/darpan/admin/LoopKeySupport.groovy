package darpan.admin

import darpan.facade.auth.CliAccess
import darpan.facade.auth.CliAuthSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder

import java.sql.Timestamp

/**
 * DAR-OPS-034: a self-starting loop's key. A super admin issues it (admin.LoopAdminServices.issue#LoopKey) to a user who is
 * an editor and nothing more in every tenant; the key has scope LOOP, lives CliAccess.LOOP_SIGN_IN_DAYS, skips interactive
 * two-factor, and RpcMethodFence holds it to LoopMethodAllowlist. Revoke it with revoke#CliSession like any CLI session.
 */
class LoopKeySupport {
    private static final String WHY = "admin: a loop key's user and its memberships, named explicitly by a super admin"

    /** [loginKey, thruDate], or null with an error message. The raw key exists nowhere else. */
    static Map issue(def ec, String userId) {
        String problem = refusal(ec, userId)
        if (problem) { ec.message.addError(problem); return null }
        Map issued = CliAuthSupport.issueLoginKey(ec, userId, "darpan loop", CliAccess.LOOP_SCOPE)
        ec.entity.makeValue("darpan.auth.CliSession").setAll([loginKeyHash: issued.hash, userId: userId, hostLabel: "darpan loop",
                createdDate: ec.user.nowTimestamp, scopeId: CliAccess.LOOP_SCOPE]).create()
        return [loginKey: issued.rawKey, thruDate: issued.thruDate]
    }

    /** Why this user may not hold a loop key, or null. */
    static String refusal(def ec, String userId) {
        def account = TenantScopedFinder.findGlobalUnscoped(ec, "moqui.security.UserAccount", WHY).condition("userId", userId).useCache(false).one()
        if (account == null || account.disabled == "Y") return "No active user ${userId}.".toString()
        // The key signs in through the same realm as a password, which refuses an account whose password must change
        // ([PWDCHG]): such a key could never work. Refuse it and name the fix; the forced change itself stays.
        if (account.requirePasswordChange == "Y") {
            return "${account.username ?: userId} must change their temporary password first: sign in once as them and set a password, then issue the loop key.".toString()
        }
        if (TenantAccessSupport.adminFlagsFor(ec, userId).darpanAdmin == true) return "A Darpan admin cannot hold a loop key."
        long now = System.currentTimeMillis()
        List roles = TenantScopedFinder.findGlobalUnscoped(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, WHY)
                .condition("userId", userId).useCache(false).list()
                .findAll { (it.fromDate == null || ((Timestamp) it.fromDate).time <= now) && (it.thruDate == null || ((Timestamp) it.thruDate).time > now) }
                .collect { it.permissionUserGroupId as String }
        if (roles.isEmpty()) return "${userId} is a member of no tenant.".toString()
        if (roles.any { it != TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID }) {
            return "A loop key needs a user who is an editor and nothing more in every tenant.".toString()
        }
        return null
    }
}
