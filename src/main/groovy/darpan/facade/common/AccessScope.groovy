package darpan.facade.common

import java.util.concurrent.ConcurrentHashMap

/**
 * DAR-BE-417: what THIS caller may reach, built once and kept for the rest of the request. It never answers "who else
 * uses X" (the delete guards' grant reads stay live, S1). {@link TenantAccessSupport} builds it and owns every read;
 * this file holds only the values and the memo.
 *
 * <p><strong>Where it lives.</strong> In {@code ec.user.context} under {@link #MEMO_KEY}: Moqui keeps one context per
 * pushed user ({@code UserFacadeImpl.UserInfo.userContext}), and it dies with the execution context, which the servlet,
 * {@code ServiceCallAsyncImpl}, the job runner and Darpan's workers destroy after each request or task. So no scope
 * crosses requests or pooled threads, and there is no static state to reset. Logout pops the {@code UserInfo}, and the
 * memo goes with it.</p>
 *
 * <p><strong>Reads only (Aditi, 2026-11-29 17:21, D41).</strong> Write gates ({@code require*} and the {@code *Live}
 * predicates) re-read the database and may only narrow what the scope says.</p>
 *
 * <p><strong>Stale within a request, by design.</strong> A membership, role, tenant-disable or preference written in
 * this same execution context drops the memo through {@code AccessScope.eecas.xml}. One written by another request
 * reaches this caller's reads at their next request. The effective time ({@code setEffectiveTime}) is not part of the
 * key, because Moqui gives no getter for it: a scope built before a change of effective time is reused after it (only
 * the sync pulse sets one, with no user, before any gate).</p>
 */
final class AccessScope {
    /** The private key in ec.user.context: dotted, so no screen or filter expression can name it. */
    static final String MEMO_KEY = "darpan.accessScope.memo"
    /** Tenant scopes kept per user context: an outer and an inner key (with*Tenant nesting) and some slack. */
    static final int MAX_TENANT_SCOPES = 4

    private AccessScope() {}

    /** The caller's own access, which no requested or system tenant changes. Immutable, deeply. */
    static final class UserAccess {
        final String userId
        final boolean superAdmin
        final boolean darpanAdmin
        /** [userGroupId, label] maps, disabled tenants removed, sorted as listAvailableTenants always sorted them. */
        final List<Map<String, Object>> availableTenants
        /** isTenantAdmin answers for named tenants, filled on first use; a read that throws stores nothing (S2). */
        private final Map<String, Boolean> tenantAdmin = new ConcurrentHashMap<String, Boolean>()

        UserAccess(String userId, boolean superAdmin, boolean darpanAdmin, List<Map<String, Object>> availableTenants) {
            this.userId = userId
            this.superAdmin = superAdmin
            this.darpanAdmin = darpanAdmin
            this.availableTenants = frozenMaps(availableTenants)
        }

        static UserAccess anonymous() { return new UserAccess(null, false, false, []) }

        Map<String, Object> tenant(String userGroupId) {
            return userGroupId ? availableTenants.find { it.userGroupId == userGroupId } : null
        }

        boolean tenantAdmin(String tenantId, Closure<Boolean> read) {
            Boolean known = tenantAdmin.get(tenantId)
            if (known != null) return known
            boolean answer = read.call() == true
            tenantAdmin.put(tenantId, answer)
            return answer
        }
    }

    /** The tenant answer for one key: the user's access plus the requested, header and system tenants of that moment. */
    static final class TenantScope {
        final UserAccess user
        /** Requested (ThreadLocal, else header) or else preference-then-first; null with no user or no tenant (F3, F4). */
        final String userTenantId
        /** userTenantId, else the system tenant (F4): the tenant every gate answers for. */
        final String activeTenantId
        final List<String> permissionGroupIds
        final boolean canView
        final boolean canRun
        final boolean canEdit

        TenantScope(UserAccess user, String userTenantId, String activeTenantId, Map<String, Object> permissionScope) {
            this.user = user
            this.userTenantId = userTenantId
            this.activeTenantId = activeTenantId
            this.permissionGroupIds = Collections.unmodifiableList(
                    new ArrayList<String>(((permissionScope?.permissionGroupIds ?: []) as List).collect { it as String }))
            this.canView = permissionScope?.canView == true
            this.canRun = permissionScope?.canRun == true
            this.canEdit = permissionScope?.canEdit == true
        }
    }

    /**
     * One user context's memo: user access by userId (an anonymous UserInfo is reused at login, so the userId tells
     * them apart) and the last {@link #MAX_TENANT_SCOPES} tenant scopes by key. Synchronized throughout: code that must
     * not touch the ec (AgentQuerySupport's workers) should never reach it, but a slip must not corrupt it.
     */
    static final class Memo {
        private static final String NO_USER = "\u0000anonymous"
        private final Map<String, UserAccess> users = new HashMap<String, UserAccess>()
        /** Access order: the first key is the least recently used. Evicted in putScope, not by a LinkedHashMap subclass:
         *  inside a Map subclass Groovy resolves a bare name as a map key, so a constant there reads as null. */
        private final LinkedHashMap<List<String>, TenantScope> scopes = new LinkedHashMap<List<String>, TenantScope>(8, 0.75f, true)

        synchronized UserAccess user(String userId) { return users.get(userId ?: NO_USER) }

        synchronized void putUser(String userId, UserAccess access) { users.put(userId ?: NO_USER, access) }

        synchronized TenantScope scope(List<String> key) { return scopes.get(key) }

        synchronized void putScope(List<String> key, TenantScope scope) {
            scopes.put(key, scope)
            while (scopes.size() > MAX_TENANT_SCOPES) scopes.remove(scopes.keySet().iterator().next())
        }
    }

    /**
     * The key of a tenant scope: who asks, and every input that can change the answer within a request. A plain list of
     * Strings (never a GString, whose hashCode differs from a String's), compared element by element, nulls included.
     */
    static List<String> key(String userId, String requestedTenantId, String headerTenantId, String systemTenantId) {
        return Collections.unmodifiableList(Arrays.asList(
                userId as String, requestedTenantId as String, headerTenantId as String, systemTenantId as String))
    }

    /** An unmodifiable list of unmodifiable copies: a caller that changes what it was given changes nothing here (R3). */
    static List<Map<String, Object>> frozenMaps(List<Map<String, Object>> maps) {
        return Collections.unmodifiableList(new ArrayList<Map<String, Object>>(
                (maps ?: []).collect { Map<String, Object> m -> Collections.unmodifiableMap(new LinkedHashMap<String, Object>(m)) }))
    }
}
