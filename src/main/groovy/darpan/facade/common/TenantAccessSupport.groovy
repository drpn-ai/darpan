package darpan.facade.common

import darpan.common.DarpanEntityConstants

import java.time.ZoneId
import java.time.DateTimeException
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

import darpan.facade.auth.PasswordResetSupport
import darpan.facade.auth.TwoFactorSupport

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.sanitizeFileToken

class TenantAccessSupport {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(TenantAccessSupport)
    /** tenantId|zone pairs already warned about, so a bad TenantSetting.timeZone is logged once, not every scan tick. */
    private static final Set<String> WARNED_BAD_ZONES = ConcurrentHashMap.newKeySet()
    /**
     * Fallback active tenant for server-side entry points that have no interactive user (the
     * reconciliation scheduler). Set only through {@link #withSystemTenant}, never from a service
     * parameter, and only consulted when the user resolves no tenant of their own.
     */
    private static final ThreadLocal<String> SYSTEM_TENANT_USER_GROUP_ID = new ThreadLocal<String>()

    /** Per-request tenant for non-web callers and tests; see {@link #withRequestedTenant}. */
    private static final ThreadLocal<String> REQUESTED_TENANT_USER_GROUP_ID = new ThreadLocal<String>()

    /** Test-harness reset: drops the calling thread's tenant overrides. Never called from src/main. */
    static void resetForTests() {
        SYSTEM_TENANT_USER_GROUP_ID.remove()
        REQUESTED_TENANT_USER_GROUP_ID.remove()
        try { WARNED_BAD_ZONES.clear() } catch (Throwable ignored) { }
    }

    /** Request header naming the tenant for this one request (value = tenant userGroupId). */
    static final String REQUESTED_TENANT_HEADER = "X-Darpan-Tenant"
    static final String ADMIN_USER_GROUP_ID = "ADMIN"
    static final String ALL_USERS_GROUP_ID = "ALL_USERS"
    static final String ACTIVE_TENANT_PREFERENCE_KEY = "darpan.auth.activeTenantUserGroupId"
    static final String DISPLAY_NAME_PREFERENCE_KEY = "darpan.user.displayName"
    static final String TENANT_SETTING_ENTITY_NAME = DarpanEntityConstants.TENANT_SETTING
    static final String CHAT_SPACE_ENTITY_NAME = DarpanEntityConstants.TENANT_CHAT_SPACE
    static final String DEFAULT_TIME_ZONE = "UTC"
    static final String DARPAN_COMPANY_GROUP_TYPE_ENUM_ID = "UgtDarpanCompany"
    static final String DARPAN_PERMISSION_GROUP_TYPE_ENUM_ID = "UgtDarpanPermission"
    static final String DARPAN_ADMIN_GROUP_ID = "DARPAN_ADMIN"
    static final String DARPAN_SUPER_ADMIN_GROUP_ID = "DARPAN_SUPER_ADMIN"
    static final String DARPAN_TENANT_ADMIN_GROUP_ID = "DARPAN_TENANT_ADMIN"
    static final String DARPAN_TENANT_USER_GROUP_ID = "DARPAN_TENANT_USER"
    static final String DARPAN_COMPANY_EDITOR_GROUP_ID = "DARPAN_COMPANY_EDITOR"
    static final String DARPAN_COMPANY_VIEW_ONLY_GROUP_ID = "DARPAN_COMPANY_VIEW_ONLY"
    static final List<String> SUPER_ADMIN_GROUP_IDS = [ADMIN_USER_GROUP_ID, DARPAN_SUPER_ADMIN_GROUP_ID].asImmutable()
    /** Every tenant as tenant admin, the CLI with no grant, AI, app settings; super admin adds the admin app. */
    static final List<String> DARPAN_ADMIN_GROUP_IDS = [ADMIN_USER_GROUP_ID, DARPAN_SUPER_ADMIN_GROUP_ID, DARPAN_ADMIN_GROUP_ID].asImmutable()
    /** The Darpan-wide roles (UserGroupMember), in the order the admin app shows them: Moqui's ADMIN, super admin, Darpan
     *  admin. DAR-ADMIN-011's user board and DAR-BE-264's two-factor policy both read these. */
    static final List<String> DARPAN_ROLE_GROUP_IDS = [ADMIN_USER_GROUP_ID, DARPAN_SUPER_ADMIN_GROUP_ID,
            DARPAN_ADMIN_GROUP_ID].asImmutable()
    static final List<String> TENANT_VIEW_PERMISSION_GROUP_IDS = [
            DARPAN_TENANT_ADMIN_GROUP_ID,
            DARPAN_TENANT_USER_GROUP_ID,
            DARPAN_COMPANY_EDITOR_GROUP_ID,
            DARPAN_COMPANY_VIEW_ONLY_GROUP_ID,
    ].asImmutable()
    static final List<String> TENANT_RUN_PERMISSION_GROUP_IDS = [
            DARPAN_TENANT_ADMIN_GROUP_ID,
            DARPAN_TENANT_USER_GROUP_ID,
            DARPAN_COMPANY_EDITOR_GROUP_ID,
    ].asImmutable()
    static final List<String> TENANT_EDIT_PERMISSION_GROUP_IDS = [
            DARPAN_TENANT_ADMIN_GROUP_ID,
            DARPAN_COMPANY_EDITOR_GROUP_ID,
    ].asImmutable()
    static final String TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME = DarpanEntityConstants.TENANT_USER_PERMISSION_GROUP_MEMBER
    static final String SCOPE_TYPE_ANONYMOUS = "ANONYMOUS"
    static final String SCOPE_TYPE_TENANT = "TENANT"
    static final String ACTIVE_TENANT_UNAVAILABLE_MESSAGE = "Requested tenant is not available for current user."
    static final String ACTIVE_TENANT_WRITE_REQUIRED_MESSAGE = "An active tenant is required for tenant-scoped writes."
    static final String ACTIVE_TENANT_READ_ONLY_MESSAGE = "Your active tenant is read-only for this action."
    static final String NO_ACTIVE_TENANT_FILTER_VALUE = "__NO_ACTIVE_TENANT__"
    static final String TENANT_ADMIN_REQUIRED_MESSAGE = "This action requires tenant-admin access for the named tenant."

    protected static final List<String> ACCESS_SCOPE_CONTEXT_KEYS = [
            "activeTenantUserGroupId",
            "activeTenantLabel",
            "availableTenantUserGroupIds",
            "activeTenantPermissionGroupIds",
            "canViewActiveTenantData",
            "canRunActiveTenantReconciliation",
            "canEditActiveTenantData",
            "canManageDarpanCore",
            "isSuperAdmin",
            "scopeType",
    ].asImmutable()

    static Map<String, Object> buildAccessScope(def ec) {
        Map<String, Object> scope = resolveAccessScope(ec)
        applyAccessScopeToUserContext(ec, scope)
        return scope
    }

    static void syncUserContext(def ec) {
        Map<String, Object> scope = resolveAccessScope(ec)
        applyAccessScopeToUserContext(ec, scope)
        // Stamp MDC correlation keys so every log line emitted during this request carries
        // tenant/userId/correlationId. DarpanMdcSupport.clear() is called from the
        // <after-request> block in MoquiConf.xml to ensure keys never leak across pooled threads.
        DarpanMdcSupport.stamp(ec, normalize(scope?.activeTenantUserGroupId))
    }

    /**
     * The scope as the user context and session info have always published it: the USER's tenant (requested, else
     * preference-then-first) and their rights there, never the system tenant. Fresh maps each call (a caller's own copy).
     */
    protected static Map<String, Object> resolveAccessScope(def ec) {
        AccessScope.TenantScope scope = tenantScope(ec)
        AccessScope.UserAccess user = scope.user
        String userId = user.userId
        boolean superAdmin = user.superAdmin
        boolean darpanAdmin = user.darpanAdmin
        if (!userId) {
            return [
                isSuperAdmin                : false,
                scopeType                   : SCOPE_TYPE_ANONYMOUS,
                customerScopeId             : null,
                activeTenantUserGroupId    : null,
                activeTenantLabel          : null,
                availableTenants          : [],
                activeTenantPermissionGroupIds: [],
                canViewActiveTenantData    : false,
                canRunActiveTenantReconciliation: false,
                canEditActiveTenantData    : false,
                canManageDarpanCore        : false,
            ]
        }

        // The user's own tenant; under a system tenant with no user tenant, nothing (as published before DAR-BE-417).
        boolean ownTenant = scope.userTenantId != null && scope.userTenantId == scope.activeTenantId
        Map<String, Object> activeTenant = ownTenant ? user.tenant(scope.userTenantId) : null
        return [
            isSuperAdmin                : superAdmin,
            scopeType                   : SCOPE_TYPE_TENANT,
            customerScopeId             : activeTenant?.userGroupId,
            activeTenantUserGroupId    : activeTenant?.userGroupId,
            activeTenantLabel          : activeTenant?.label,
            availableTenants          : user.availableTenants.collect { new LinkedHashMap<String, Object>(it) },
            activeTenantPermissionGroupIds: ownTenant ? new ArrayList<String>(scope.permissionGroupIds) : [],
            canViewActiveTenantData    : ownTenant && scope.canView,
            canRunActiveTenantReconciliation: ownTenant && scope.canRun,
            canEditActiveTenantData    : ownTenant && scope.canEdit,
            canManageDarpanCore        : darpanAdmin,
        ]
    }

    // ---- DAR-BE-417: one access scope per request ------------------------------------------------------------------
    //
    // Read gates (is*, has*, can*, current*, list*, canAccessTenantRecord) answer from AccessScope, built once per
    // request and key. Write gates (every require* gate, and the *Live predicates a write path branches on) re-read the
    // database and may only narrow the scope's answer (Aditi, 2026-11-29 17:21, D41). A write path never decides on a
    // read gate (AccessScopeTests.writePathsDecideOnLiveAnswers, which scans every component). canAccessTenantRecord is a
    // row gate on the scope's tenant: a write service opens with a require* gate, which re-checks that same tenant.

    /** Drops this user context's scope; the next gate reads again. AccessScope.eecas.xml calls it on every write that can
     *  change an answer (memberships, roles, tenant disable, the active-tenant preference); saveActiveTenant too. */
    static void forgetAccessScope(def ec) {
        userContext(ec)?.remove(AccessScope.MEMO_KEY)
    }

    /** ec.user.context, or null when the ec has none (stub ecs): then nothing is kept and every gate reads, as before. */
    private static Map<String, Object> userContext(def ec) {
        try {
            def context = ec?.user?.context
            return context instanceof Map ? (Map<String, Object>) context : null
        } catch (MissingPropertyException ignored) {
            return null
        }
    }

    private static AccessScope.Memo memo(def ec, boolean create) {
        Map<String, Object> context = userContext(ec)
        if (context == null) return null
        synchronized (context) {
            def held = context.get(AccessScope.MEMO_KEY)
            if (held instanceof AccessScope.Memo) return (AccessScope.Memo) held
            if (!create) return null
            AccessScope.Memo fresh = new AccessScope.Memo()
            context.put(AccessScope.MEMO_KEY, fresh)
            return fresh
        }
    }

    /** The caller's own access (admin flags, tenants), built once per user context and user. A build that throws stores
     *  nothing (S2), so the next gate reads, and throws, again. */
    private static AccessScope.UserAccess userAccess(def ec) {
        String userId = currentUserId(ec)
        AccessScope.Memo memo = memo(ec, true)
        AccessScope.UserAccess held = memo?.user(userId)
        if (held != null) return held
        AccessScope.UserAccess built = buildUserAccess(ec, userId)
        memo?.putUser(userId, built)
        return built
    }

    /** Read from the database every time: the build behind userAccess, and the live list withCallerTenant and
     *  saveActiveTenant check against. Every field that widens access comes from rows read (S3). */
    private static AccessScope.UserAccess buildUserAccess(def ec, String userId) {
        if (!userId) return AccessScope.UserAccess.anonymous()
        Map<String, Object> flags = adminFlagsFor(ec, userId)
        boolean darpanAdmin = flags.darpanAdmin == true
        List companyRecords = darpanAdmin ? readAllTenantRecords(ec) : listTenantMembershipRecords(ec)
        return new AccessScope.UserAccess(userId, flags.superAdmin == true, darpanAdmin, availableTenantsOf(ec, companyRecords))
    }

    /** The tenant scope for this moment's key: the user, the requested tenant (ThreadLocal), the X-Darpan-Tenant header
     *  and the system tenant. withRequestedTenant/withSystemTenant change the key, so nesting needs nothing from them. */
    private static AccessScope.TenantScope tenantScope(def ec) {
        AccessScope.UserAccess user = userAccess(ec)
        String requested = REQUESTED_TENANT_USER_GROUP_ID.get()
        String header = requestedTenantHeader(ec)
        String system = SYSTEM_TENANT_USER_GROUP_ID.get()
        List<String> key = AccessScope.key(user.userId, requested, header, system)
        AccessScope.Memo memo = memo(ec, true)
        AccessScope.TenantScope held = memo?.scope(key)
        if (held != null) return held

        // F3 throws here for a requested tenant that is not the user's, and nothing is stored (S2).
        String userTenant = user.userId ? resolveEffectiveActiveTenant(ec, user.availableTenants, requested ?: header)?.userGroupId : null
        String active = userTenant ?: system
        AccessScope.TenantScope built = new AccessScope.TenantScope(user, userTenant, active,
                resolveActiveTenantPermissionScope(ec, active, user.superAdmin, user.darpanAdmin))
        memo?.putScope(key, built)
        return built
    }

    /**
     * The one admin-flag source (the request scope, the write re-checks, CliAccess, AgentAccess and TenantQuerySupport):
     * which Darpan admin groups this user holds now. One UserGroupMember read, never cached; superAdmin covers ADMIN and
     * DARPAN_SUPER_ADMIN, darpanAdmin adds DARPAN_ADMIN (SUPER_ADMIN_GROUP_IDS, DARPAN_ADMIN_GROUP_IDS); adminGroupIds
     * names the ones held.
     */
    static Map<String, Object> adminFlagsFor(def ec, String userId) {
        Set<String> held = heldGroupIds(ec, userId, [])
        return [superAdmin   : held.any { it in SUPER_ADMIN_GROUP_IDS },
                darpanAdmin  : held.any { it in DARPAN_ADMIN_GROUP_IDS },
                adminGroupIds: Collections.unmodifiableSet(held)]
    }

    /** The admin groups, and any of {@code alsoGroupIds} (a tenant's company group), this user holds now: one read. */
    private static Set<String> heldGroupIds(def ec, String userId, List<String> alsoGroupIds) {
        String normalizedUserId = normalize(userId)
        if (!normalizedUserId) return [] as Set<String>
        def finder = ec?.entity?.find("moqui.security.UserGroupMember")
        if (finder == null) return [] as Set<String>
        List<String> groupIds = (DARPAN_ADMIN_GROUP_IDS + alsoGroupIds.findAll { it }).unique() as List<String>
        finder.condition("userId", normalizedUserId).condition("userGroupId", "in", groupIds)
        applyFinderDefaults(finder, ec)
        def rows = finder.list()
        return ((rows instanceof Collection ? rows : []) as Collection).collect { extractString(it, "userGroupId") }.findAll { it } as Set<String>
    }

    static boolean isSuperAdmin(def ec) {
        return userAccess(ec).superAdmin
    }

    static boolean isDarpanAdmin(def ec) {
        return userAccess(ec).darpanAdmin
    }

    /** isSuperAdmin AND the database now (design 3.4): a removal takes effect at once, a promotion at the next request. */
    static boolean isSuperAdminLive(def ec) {
        return userAccess(ec).superAdmin && adminFlagsFor(ec, currentUserId(ec)).superAdmin == true
    }

    /** isDarpanAdmin AND the database now: never wider than the scope, like every write gate. */
    static boolean isDarpanAdminLive(def ec) {
        return userAccess(ec).darpanAdmin && adminFlagsFor(ec, currentUserId(ec)).darpanAdmin == true
    }

    static boolean requireSuperAdmin(def ec, String message = "This operation requires super-admin access.") {
        if (isSuperAdminLive(ec)) return true
        ec?.message?.addError(message)
        return false
    }

    static boolean requireDarpanAdmin(def ec, String message = "This operation requires Darpan admin access.") {
        if (isDarpanAdminLive(ec)) return true
        ec?.message?.addError(message)
        return false
    }

    /**
     * True when the current user administers the NAMED tenant — not merely the active one.
     *
     * <p>DAR-BE-005. {@link #resolveActiveTenantPermissionScope} answers this question only for the
     * active tenant and collapses the role into {@code canEdit}; cross-tenant config sharing needs a
     * per-tenant answer for an arbitrary tenant, on BOTH ends of a grant. This is that predicate.</p>
     *
     * <p>Default-deny: a blank tenant, an anonymous caller, or a tenant with no
     * {@code DARPAN_TENANT_ADMIN} row all return false. A Darpan admin (Moqui ADMIN, super admin or DARPAN_ADMIN, see
     * {@link #DARPAN_ADMIN_GROUP_IDS}) returns true for every tenant, as {@code resolveActiveTenantPermissionScope}
     * already grants them the role.</p>
     *
     * <p><strong>Caller obligation:</strong> This method performs NO existence check on {@code tenantUserGroupId}.
     * A {@code true} result means "this user administers that tenant <em>if it exists</em>". Super-admins return
     * {@code true} for any non-blank string, real or not (Darpan admins too). Callers taking unvalidated {@code tenantUserGroupId}
     * input MUST validate tenant existence independently before trusting a {@code true} result — see
     * the {@code moqui.security.UserGroup} lookup at the top of {@code add#TenantMember} in
     * {@code service/admin/MembershipAdminServices.xml} for the standard existence check.</p>
     */
    static boolean isTenantAdmin(def ec, String tenantUserGroupId) {
        String normalizedTenantUserGroupId = normalize(tenantUserGroupId)
        if (!normalizedTenantUserGroupId) return false
        if (!currentUserId(ec)) return false
        AccessScope.UserAccess user = userAccess(ec)
        if (user.darpanAdmin) return true

        // A read gate (a display flag): the answer for a named tenant is kept for the request. Writers use isTenantAdminLive.
        return user.tenantAdmin(normalizedTenantUserGroupId) {
            DARPAN_TENANT_ADMIN_GROUP_ID in listTenantPermissionGroupIds(ec, normalizedTenantUserGroupId)
        }
    }

    /** {@link #isTenantAdmin} AND the database now: for a write path (grants, memberships, schedules, API keys). Never
     *  wider than the scope: a demotion takes effect at once, a promotion once the scope has it (the next request, or the
     *  first time this request asks about that tenant). Same caller obligation on tenant existence. */
    static boolean isTenantAdminLive(def ec, String tenantUserGroupId) {
        String normalizedTenantUserGroupId = normalize(tenantUserGroupId)
        if (!normalizedTenantUserGroupId) return false
        String userId = currentUserId(ec)
        if (!userId) return false
        if (!isTenantAdmin(ec, normalizedTenantUserGroupId)) return false
        if (adminFlagsFor(ec, userId).darpanAdmin == true) return true

        return DARPAN_TENANT_ADMIN_GROUP_ID in listTenantPermissionGroupIds(ec, normalizedTenantUserGroupId)
    }

    /** Gate form of {@link #isTenantAdminLive}: adds an error and returns false when denied.
     * Callers taking unvalidated input must validate tenant existence independently (see {@link #isTenantAdmin}). */
    static boolean requireTenantAdmin(def ec, String tenantUserGroupId,
            String message = TENANT_ADMIN_REQUIRED_MESSAGE) {
        if (isTenantAdminLive(ec, tenantUserGroupId)) return true
        ec?.message?.addError(message)
        return false
    }

    /** The caller's tenants (disabled ones removed), from the request scope: unmodifiable, maps included (R3). */
    static List<Map<String, Object>> listAvailableTenants(def ec) {
        return userAccess(ec).availableTenants
    }

    /** The caller's tenants read from the database now, for the checks that must not trust the scope. */
    private static List<Map<String, Object>> liveAvailableTenants(def ec) {
        return buildUserAccess(ec, currentUserId(ec)).availableTenants
    }

    /** Tenant records to [userGroupId, label] maps: ADMIN/ALL_USERS and disabled tenants dropped, sorted by label then id. */
    private static List<Map<String, Object>> availableTenantsOf(def ec, List companyRecords) {
        if (!companyRecords) return []
        Set<String> disabledTenantIds = listDisabledTenantIds(ec)
        return companyRecords
                .collect { record ->
                    String userGroupId = extractString(record, "userGroupId")
                    if (!userGroupId || userGroupId in [ADMIN_USER_GROUP_ID, ALL_USERS_GROUP_ID]) return null
                    if (userGroupId in disabledTenantIds) return null

                    [
                        userGroupId: userGroupId,
                        label      : resolveTenantLabel(record, userGroupId),
                    ]
                }
                .findAll { it != null }
                .unique { it.userGroupId }
                .sort { left, right ->
                    String leftLabel = normalize(left?.label) ?: left?.userGroupId ?: ""
                    String rightLabel = normalize(right?.label) ?: right?.userGroupId ?: ""
                    int labelCompare = leftLabel <=> rightLabel
                    return labelCompare != 0 ? labelCompare : ((left?.userGroupId ?: "") <=> (right?.userGroupId ?: ""))
                } as List<Map<String, Object>>
    }

    static boolean saveActiveTenant(def ec, Object requestedTenantUserGroupId) {
        if (!currentUserId(ec)) {
            ec?.message?.addError("Authentication required to change the active tenant.")
            return false
        }

        String normalizedTenantUserGroupId = normalize(requestedTenantUserGroupId)
        if (!normalizedTenantUserGroupId) {
            ec?.message?.addError("activeTenantUserGroupId is required.")
            return false
        }

        // A write: checked against the tenants read now, not the request's scope.
        List<Map<String, Object>> availableTenants = liveAvailableTenants(ec)
        if (!availableTenants) {
            ec?.message?.addError("No tenant is available for the current user.")
            return false
        }

        Map<String, Object> requestedTenant = availableTenants.find {
            it.userGroupId == normalizedTenantUserGroupId
        }
        if (requestedTenant == null) {
            ec?.message?.addError(ACTIVE_TENANT_UNAVAILABLE_MESSAGE)
            return false
        }

        ec?.user?.setPreference(ACTIVE_TENANT_PREFERENCE_KEY, normalizedTenantUserGroupId)
        forgetAccessScope(ec)
        applyAccessScopeToUserContext(ec, resolveAccessScope(ec))
        return true
    }

    /**
     * Resolves the active tenant for the current context.
     *
     * <p>Normally this is derived from the logged-in user's tenant memberships. System entry points
     * that have no interactive user — the reconciliation scheduler in particular — have no such
     * membership to derive from, so they publish an already-asserted tenant via
     * {@link #withSystemTenant} and it is used as the fallback here.</p>
     *
     * <p>Order matters and is a security property: a user-derived tenant ALWAYS wins. An
     * authenticated request can never have its scope changed by a system tenant context, and there
     * is no service parameter that can set one — {@link #withSystemTenant} is server-side only.</p>
     */
    static String currentActiveTenantUserGroupId(def ec) {
        return tenantScope(ec).activeTenantId
    }

    /**
     * The tenant for this request: an explicitly requested one (ThreadLocal, else the
     * X-Darpan-Tenant header) must be a current membership and never falls back to another tenant
     * or reads/writes the saved preference; with none requested, today's preference-then-first.
     */
    private static Map<String, Object> resolveEffectiveActiveTenant(def ec, List<Map<String, Object>> availableTenants) {
        return resolveEffectiveActiveTenant(ec, availableTenants, REQUESTED_TENANT_USER_GROUP_ID.get() ?: requestedTenantHeader(ec))
    }

    private static Map<String, Object> resolveEffectiveActiveTenant(def ec, List<Map<String, Object>> availableTenants, String requested) {
        if (requested) {
            String decided = decideRequestedTenant(requested, availableTenants)
            return availableTenants.find { it.userGroupId == decided }
        }
        return resolveActiveTenant(availableTenants, readPreferredActiveTenantUserGroupId(ec))
    }

    /** The X-Darpan-Tenant header of the current web request, or null when absent/blank/no request. */
    static String requestedTenantHeader(def ec) {
        if (ec == null) return null
        try {
            def web = ec.web
            if (web == null) return null
            return normalize(web.request?.getHeader(REQUESTED_TENANT_HEADER)) ?: null
        } catch (MissingPropertyException | NullPointerException ignored) {
            return null
        }
    }

    /** Pure: the requested tenant if it is one of the available tenants, else refused (never the first one). */
    static String decideRequestedTenant(String requested, List<Map> availableTenants) {
        if (availableTenants?.any { it.userGroupId == requested }) return requested
        throw new org.moqui.context.ArtifactAuthorizationException("Tenant ${requested} is not one of your tenants")
    }

    /** Runs {@code body} with {@code tenantUserGroupId} as this thread's requested tenant; previous value restored. */
    static <T> T withRequestedTenant(String tenantUserGroupId, Closure<T> body) {
        String previous = REQUESTED_TENANT_USER_GROUP_ID.get()
        REQUESTED_TENANT_USER_GROUP_ID.set(normalize(tenantUserGroupId))
        try {
            return body.call()
        } finally {
            if (previous == null) REQUESTED_TENANT_USER_GROUP_ID.remove()
            else REQUESTED_TENANT_USER_GROUP_ID.set(previous)
        }
    }

    /**
     * Final review B1: runs {@code body} in the tenant a request already resolved, on a thread with no web
     * request and no requested-tenant ThreadLocal (Moqui's async worker re-logs the caller and nothing else).
     * The tenant is checked again here: it must still be one of the caller's tenants. Blank runs
     * {@code body} as it is (today's preference-then-first resolution).
     *
     * <p>DAR-BE-417 R6: the check reads the database itself, never the request scope. It runs on a worker's fresh ec
     * today (an empty memo), but a call on a request's ec must not be answered by what that request read earlier.</p>
     */
    static <T> T withCallerTenant(def ec, String tenantUserGroupId, Closure<T> body) {
        String tenant = normalize(tenantUserGroupId)
        if (!tenant) return body.call()
        if (!liveAvailableTenants(ec).any { it.userGroupId == tenant }) {
            throw new org.moqui.context.ArtifactAuthorizationException("Tenant ${tenant} is not one of your tenants")
        }
        return withRequestedTenant(tenant, body)
    }

    /**
     * Runs {@code work} with {@code tenantUserGroupId} as the fallback active tenant for this thread.
     *
     * <p>UAT 2026-07-31: the {@code scan_ReconciliationAutomations_5m} job runs with the anonymous
     * {@code _NA_} user (via {@code authenticate="anonymous-all"}), which belongs to no tenant. Every
     * read the automation runner owns already carries an explicit {@code companyUserGroupId}, but the
     * reconcile pipeline it calls resolves the tenant from the user — so the RuleSet gate in
     * {@code prepare#RuleSetCompareScope} fail-closed on every scheduled run while interactive
     * "Run now" worked. This publishes the tenant the runner has already asserted so the whole
     * downstream pipeline scopes to it instead of to nothing.</p>
     *
     * <p>Strictly scoped: the previous value is restored in a {@code finally}, so a pooled worker
     * thread cannot carry one automation's tenant into the next job, and a throwing run cannot leave
     * the thread poisoned. Nesting is supported (inner value wins, outer is restored).</p>
     *
     * @param tenantUserGroupId an ALREADY-VALIDATED tenant id (see
     *        {@code AutomationRunRecords.assertSystemWriteTenant}); blank clears the fallback
     * @param work the work to run under that fallback
     */
    static <T> T withSystemTenant(String tenantUserGroupId, Closure<T> work) {
        String previous = SYSTEM_TENANT_USER_GROUP_ID.get()
        SYSTEM_TENANT_USER_GROUP_ID.set(normalize(tenantUserGroupId))
        try {
            return work.call()
        } finally {
            if (previous == null) SYSTEM_TENANT_USER_GROUP_ID.remove()
            else SYSTEM_TENANT_USER_GROUP_ID.set(previous)
        }
    }

    /** The system tenant published by an enclosing {@link #withSystemTenant}, or null. */
    static String activeSystemTenantUserGroupId() {
        return SYSTEM_TENANT_USER_GROUP_ID.get()
    }

    /** The requested tenant set by an enclosing {@link #withRequestedTenant}, or null. */
    static String activeRequestedTenantUserGroupId() {
        return REQUESTED_TENANT_USER_GROUP_ID.get()
    }

    /**
     * DAR-BE-470: Moqui's {@code runRequireNew} with this thread's tenant carried over. Moqui runs the work on a NEW thread
     * (TransactionFacadeImpl requireNewThread is a final true); it reuses the ec, so a signed-in user survives, but the
     * system and requested tenants here are plain ThreadLocals and would be gone: a scheduled job's reads inside would scope
     * to no tenant and find nothing. Both are captured here and set again inside, then dropped with the thread. Every new
     * transaction in darpan core goes through this (RequireNewCarriesTenantGuardTests).
     */
    static Object runRequireNew(def ec, Integer timeout, Object message, Closure work) {
        String system = SYSTEM_TENANT_USER_GROUP_ID.get()
        String requested = REQUESTED_TENANT_USER_GROUP_ID.get()
        Closure carried = { ->
            if (system == null && requested == null) return work.call()
            return withSystemTenant(system) { -> requested == null ? work.call() : withRequestedTenant(requested) { -> work.call() } }
        }
        return ec.transaction.runRequireNew(timeout, message?.toString(), carried)
    }

    /** Read gate: the scope's answer (a display flag, a list). A write path uses hasActiveTenantWriteAccessLive. */
    static boolean canEditActiveTenantData(def ec) {
        return tenantScope(ec).canEdit
    }

    /** Read gate: the scope's answer. A write path uses hasActiveTenantRunAccessLive. */
    static boolean canRunActiveTenantReconciliation(def ec) {
        return tenantScope(ec).canRun
    }

    static boolean hasActiveTenantWriteAccess(def ec) {
        return canEditActiveTenantData(ec)
    }

    static boolean hasActiveTenantRunAccess(def ec) {
        return canRunActiveTenantReconciliation(ec)
    }

    /** Edit access in the active tenant, re-read from the database now and never wider than the scope's: for a write
     *  path that branches on it instead of refusing (AuditChangePlanner). */
    static boolean hasActiveTenantWriteAccessLive(def ec) {
        AccessScope.TenantScope scope = tenantScope(ec)
        return scope.activeTenantId != null && scope.canEdit && liveTenantAccess(ec, scope, true).canEdit
    }

    /** Run access in the active tenant, re-read from the database now and never wider than the scope's. */
    static boolean hasActiveTenantRunAccessLive(def ec) {
        AccessScope.TenantScope scope = tenantScope(ec)
        return scope.activeTenantId != null && scope.canRun && liveTenantAccess(ec, scope, true).canRun
    }

    static boolean requireActiveTenantRunAccess(def ec,
            String readOnlyMessage = ACTIVE_TENANT_READ_ONLY_MESSAGE,
            String missingCompanyMessage = ACTIVE_TENANT_WRITE_REQUIRED_MESSAGE) {
        return requireActiveTenantAccess(ec, "canRun", readOnlyMessage, missingCompanyMessage)
    }

    static boolean requireActiveTenantWriteAccess(def ec,
            String readOnlyMessage = ACTIVE_TENANT_READ_ONLY_MESSAGE,
            String missingCompanyMessage = ACTIVE_TENANT_WRITE_REQUIRED_MESSAGE) {
        return requireActiveTenantAccess(ec, "canEdit", readOnlyMessage, missingCompanyMessage)
    }

    /**
     * The write gate (D41). No active tenant, or a tenant the caller no longer reaches: the missing-tenant error. A role
     * that does not allow it, now or in the scope: the read-only error. Either way false. The tenant is the scope's,
     * re-checked, never another one (F3).
     */
    private static boolean requireActiveTenantAccess(def ec, String right, String readOnlyMessage,
            String missingCompanyMessage) {
        AccessScope.TenantScope scope = tenantScope(ec)
        if (!scope.activeTenantId) {
            ec?.message?.addError(missingCompanyMessage)
            return false
        }
        Map<String, Boolean> live = liveTenantAccess(ec, scope, true)
        if (!live.reaches) {
            ec?.message?.addError(missingCompanyMessage)
            return false
        }
        boolean scopeAllows = right == "canEdit" ? scope.canEdit : scope.canRun
        if (live[right] == true && scopeAllows) return true
        ec?.message?.addError(readOnlyMessage)
        return false
    }

    /**
     * The write re-check: does the caller still reach the scope's active tenant, and (withRole) with which rights, read
     * from the database now. One UserGroupMember read for the admin groups and the tenant's company group, the permission
     * rows when the caller is not a Darpan admin, and the cached disabled-tenant list. A user tenant must still be a
     * membership (or the caller a Darpan admin) and not disabled, as listAvailableTenants decides; a system tenant is
     * taken as it is (F4), as every gate always took it. No user: the tenant stands and there are no rights.
     */
    private static Map<String, Boolean> liveTenantAccess(def ec, AccessScope.TenantScope scope, boolean withRole) {
        String userId = scope.user.userId
        String tenant = scope.activeTenantId
        if (!userId) return [reaches: true, canView: false, canRun: false, canEdit: false]
        boolean userTenant = tenant == scope.userTenantId
        Set<String> held = heldGroupIds(ec, userId, userTenant ? [tenant] : [])
        boolean superAdmin = held.any { it in SUPER_ADMIN_GROUP_IDS }
        boolean darpanAdmin = held.any { it in DARPAN_ADMIN_GROUP_IDS }
        if (userTenant && (!(darpanAdmin || tenant in held) || tenant in listDisabledTenantIds(ec))) {
            return [reaches: false, canView: false, canRun: false, canEdit: false]
        }
        if (!withRole) return [reaches: true, canView: false, canRun: false, canEdit: false]
        Map<String, Object> rights = resolveActiveTenantPermissionScope(ec, tenant, superAdmin, darpanAdmin)
        return [reaches: true, canView: rights.canView == true, canRun: rights.canRun == true, canEdit: rights.canEdit == true]
    }

    /**
     * The scope's active tenant if the caller still reaches it now (membership or Darpan admin, not disabled), else null:
     * the tenant a write may stamp when its gate is not a require*Access (create#ApiKey checks isTenantAdminLive on it).
     * After requireActiveTenantWriteAccess/RunAccess or has*Live, currentActiveTenantUserGroupId is that same re-checked
     * tenant, so those paths need nothing more.
     */
    static String currentActiveTenantUserGroupIdLive(def ec) {
        AccessScope.TenantScope scope = tenantScope(ec)
        if (!scope.activeTenantId) return null
        return liveTenantAccess(ec, scope, false).reaches ? scope.activeTenantId : null
    }

    static void applyScopeToSessionInfo(def ec, Map<String, Object> sessionInfo) {
        if (sessionInfo == null) return
        sessionInfo.putAll(buildAccessScope(ec))
    }

    static Map<String, Object> buildSessionInfo(def ec) {
        Map<String, Object> sessionInfo = [
            userId        : ec?.user?.userId,
            username      : ec?.user?.username,
            displayName   : resolveDisplayName(ec),
            locale        : ec?.l10n?.locale?.toLanguageTag(),
            timeZone      : resolveActiveTenantDisplayTimeZone(ec),
            userTimeZone  : normalizeTimeZoneId(ec?.user?.userAccount?.timeZone),
            tenantTimeZone: resolveRawTenantTimeZone(ec),
            lastLoginDate : resolveLastLoginDate(ec),
            lastRun       : resolveLastRun(ec),
        ]
        if (sessionInfo.userId) {
            // DAR-BE-028: whether password reset can reach this account. Masked: the UI never needs the whole address.
            String recoveryEmail = normalize(ec?.user?.userAccount?.emailAddress)
            sessionInfo.recoveryEmailMissing = !recoveryEmail
            sessionInfo.emailAddressMasked = PasswordResetSupport.maskEmail(recoveryEmail)
            // DAR-BE-264: whether two-factor is on, and by when it must be (the UI prompts in the grace period). Two
            // indexed reads; one that fails fails the request rather than answer a sign-in without them.
            sessionInfo.putAll(TwoFactorSupport.sessionFields(ec, sessionInfo.userId as String))
        }
        applyScopeToSessionInfo(ec, sessionInfo)
        return sessionInfo
    }

    static boolean saveUserSettings(def ec, Object rawDisplayName, Object rawTimeZone = null) {
        if (!currentUserId(ec)) {
            ec?.message?.addError("Authentication required to save user settings.")
            return false
        }

        // Validate BEFORE writing anything: an invalid timezone must leave both the display-name
        // preference and the UserAccount row untouched, not just skip the UserAccount write.
        boolean timeZoneProvided = rawTimeZone != null
        String timeZone = null
        if (timeZoneProvided) {
            timeZone = normalizeTimeZoneId(rawTimeZone)
            if (timeZone) {
                String validationError = validateTimeZone(timeZone)
                if (validationError) {
                    ec?.message?.addError(validationError)
                    return false
                }
            }
        }

        // rawDisplayName == null means the caller didn't send displayName at all (e.g. a
        // timezone-only save) — leave the existing preference alone rather than wiping it to null.
        if (rawDisplayName != null) {
            String displayName = normalize(rawDisplayName)
            ec?.user?.setPreference(DISPLAY_NAME_PREFERENCE_KEY, displayName)
        }

        if (timeZoneProvided) {
            // Facade services carry inheritAuthz=Y, so this own-user write is authorized
            // the same way saveActiveTenantSettings' store#TenantSetting call is.
            ec?.service?.sync()
                    ?.name("update#moqui.security.UserAccount")
                    ?.parameters([userId: currentUserId(ec), timeZone: timeZone ?: null])
                    ?.call()
            // ec.user.userAccount is populated once per request (UserFacadeImpl.setInfo), so
            // without an explicit refresh, buildSessionInfo's userTimeZone read (and timeZone's
            // userAccount fallback) would still see the pre-write value for the rest of this
            // request/response cycle.
            def userAccount = ec?.user?.userAccount
            if (!ec?.message?.hasError() && userAccount != null) userAccount.refresh()
        }
        return !(ec?.message?.hasError() ?: false)
    }

    static Map<String, Object> readActiveTenantSettings(def ec) {
        String tenantId = currentActiveTenantUserGroupId(ec)
        if (!tenantId) return buildTenantSettingsResponse(ec, null, null)
        return buildTenantSettingsResponse(ec, findTenantSettingsForTenant(ec, tenantId), tenantId)
    }

    /**
     * Each setting is optional and follows save#UserSettings: null means the caller did not send it,
     * so it is left alone; an empty streaksChatSpaceId clears the space. A timezone, once sent, must
     * still be a valid id — there is no "clear" for it, the tenant always has one.
     */
    static Map<String, Object> saveActiveTenantSettings(def ec, Object rawTimeZone, Object rawStreaksChatSpaceId = null) {
        String tenantId = currentActiveTenantUserGroupId(ec)
        if (!tenantId) {
            ec?.message?.addError("Active tenant is required for tenant settings.")
            return buildTenantSettingsResponse(ec, null, null)
        }

        requireActiveTenantWriteAccess(ec, "Your active tenant only has view access for tenant settings.")
        def existing = findTenantSettingsForTenant(ec, tenantId)
        if (ec?.message?.hasError()) return buildTenantSettingsResponse(ec, existing, tenantId)

        boolean timeZoneProvided = rawTimeZone != null
        boolean streaksSpaceProvided = rawStreaksChatSpaceId != null
        if (!timeZoneProvided && !streaksSpaceProvided) ec?.message?.addError("No tenant setting was sent to save.")

        String timeZone = timeZoneProvided ? normalizeTimeZoneId(rawTimeZone) : normalizeTimeZoneId(existing?.timeZone)
        if (timeZoneProvided) {
            String validationError = validateTimeZone(timeZone)
            if (validationError) ec?.message?.addError(validationError)
        }

        String streaksChatSpaceId = streaksSpaceProvided ? normalize(rawStreaksChatSpaceId) : null
        if (streaksChatSpaceId) {
            def spaceRow = TenantScopedFinder.findOneOwnedByTenant(ec, CHAT_SPACE_ENTITY_NAME, "chatSpaceId",
                    streaksChatSpaceId, tenantId, "streaks chat space verified against the active tenant after a primary-key read")
            if (spaceRow == null) {
                ec?.message?.addError("Chat space '${streaksChatSpaceId}' was not found.".toString())
            } else if (normalize(spaceRow.isActive) == "N") {
                ec?.message?.addError("Chat space '${normalize(spaceRow.spaceName) ?: streaksChatSpaceId}' is inactive.".toString())
            }
        }
        if (ec?.message?.hasError()) return buildTenantSettingsResponse(ec, existing, tenantId)

        def nowTs = ec?.user?.nowTimestamp
        Map<String, Object> tenantSettingsMap = [
                companyUserGroupId: tenantId,
                createdByUserId   : normalize(existing?.createdByUserId) ?: currentUserId(ec),
                createdDate       : existing?.createdDate ?: nowTs,
                lastUpdatedDate   : nowTs,
        ]
        // A first save that only names the streaks space has no timezone yet: leave the key out so
        // the entity default applies instead of writing a null.
        if (timeZone) tenantSettingsMap.timeZone = timeZone
        if (streaksSpaceProvided) tenantSettingsMap.streaksChatSpaceId = streaksChatSpaceId

        ec?.service?.sync()
                ?.name("store#${TENANT_SETTING_ENTITY_NAME}".toString())
                ?.parameters(tenantSettingsMap)
                ?.call()

        if (!ec?.message?.hasError()) ec?.message?.addMessage("Saved tenant settings.")
        return buildTenantSettingsResponse(ec, findTenantSettingsForTenant(ec, tenantId), tenantId, tenantSettingsMap)
    }

    /**
     * OC70. The zone every window and date is computed in for the active tenant (run windows, dateFrom/dateTo, dataset and
     * audit days, extract windows): the tenant's zone, else UTC, as the scheduler reads it ({@link #tenantTimeZoneFor}).
     * Never the signed-in user's zone, so every user of one tenant gets the same days. For showing times, use
     * {@link #resolveActiveTenantDisplayTimeZone}.
     */
    static String resolveActiveTenantTimeZone(def ec) {
        String tenantId = currentActiveTenantUserGroupId(ec)
        def tenantSettings = tenantId ? findTenantSettingsForTenant(ec, tenantId) : null
        return resolveTenantSettingsTimeZone(tenantSettings)
    }

    /** The zone times are SHOWN in (session info, tenant settings): the tenant's zone, else the user's, else l10n, else
     *  UTC. Display only; never compute a window in it (that is {@link #resolveActiveTenantTimeZone}). */
    static String resolveActiveTenantDisplayTimeZone(def ec) {
        String tenantId = currentActiveTenantUserGroupId(ec)
        def tenantSettings = tenantId ? findTenantSettingsForTenant(ec, tenantId) : null
        return resolveDisplayTimeZone(tenantSettings, ec)
    }

    static String resolveRawTenantTimeZone(def ec) {
        String tenantId = currentActiveTenantUserGroupId(ec)
        def tenantSettings = tenantId ? findTenantSettingsForTenant(ec, tenantId) : null
        return normalizeTimeZoneId(tenantSettings?.timeZone)
    }

    static String validateTimeZone(Object rawTimeZone) {
        String timeZone = normalizeTimeZoneId(rawTimeZone)
        if (!timeZone) return "Timezone is required."
        try {
            ZoneId.of(timeZone)
            return null
        } catch (DateTimeException ignored) {
            return "Timezone is invalid."
        }
    }

    /** OC70, windows and dates: the tenant's zone, else UTC; a stored id that is not a zone reads as UTC, as the scheduler. */
    protected static String resolveTenantSettingsTimeZone(def tenantSettings) {
        String zone = normalizeTimeZoneId(tenantSettings?.timeZone)
        return zone && validateTimeZone(zone) == null ? zone : DEFAULT_TIME_ZONE
    }

    /** Display: the tenant's zone, else the signed-in user's, else l10n, else UTC (unchanged by OC70; the per-user
     *  preferred timezone decides what a person sees). */
    protected static String resolveDisplayTimeZone(def tenantSettings, def ec) {
        return normalizeTimeZoneId(tenantSettings?.timeZone) ?:
                normalizeTimeZoneId(ec?.user?.userAccount?.timeZone) ?:
                normalizeTimeZoneId(ec?.l10n?.timeZone) ?:
                DEFAULT_TIME_ZONE
    }

    protected static String normalizeTimeZoneId(Object rawTimeZone) {
        if (rawTimeZone instanceof TimeZone) return normalize(rawTimeZone.ID)
        return normalize(rawTimeZone)
    }

    /**
     * DAR-BE-328. The zone of one named tenant (TenantSetting.timeZone), for a scheduler thread: it needs no active tenant,
     * and has no user or l10n fallback, because a cron has no user. UTC when unset; an id that is not a zone reads as UTC
     * and is logged once at warn.
     */
    static ZoneId tenantTimeZoneFor(def ec, String tenantId) {
        String tenant = normalize(tenantId)
        String raw = tenant ? normalizeTimeZoneId(findTenantSettingsForTenant(ec, tenant)?.timeZone) : null
        if (!raw) return ZoneId.of(DEFAULT_TIME_ZONE)
        try {
            return ZoneId.of(raw)
        } catch (DateTimeException ignored) {
            if (WARNED_BAD_ZONES.add("${tenant}|${raw}".toString())) {
                logger.warn("Tenant {} has time zone '{}', which is not a zone id; scheduling reads it as UTC", tenant, raw)
            }
            return ZoneId.of(DEFAULT_TIME_ZONE)
        }
    }

    protected static def findTenantSettingsForTenant(def ec, String tenantId) {
        if (!tenantId) return null
        return ec?.entity?.find(TENANT_SETTING_ENTITY_NAME)
                ?.condition("companyUserGroupId", tenantId)
                ?.disableAuthz()
                ?.useCache(false)
                ?.one()
    }

    /**
     * The tenant's streaks space id exactly as stored, without checking it still resolves. Chat-space
     * delete and list ask this to treat the space as in use; a delete has to see the pointer even when
     * the space has since been deactivated.
     */
    static String readStoredStreaksChatSpaceId(def ec, String tenantId) {
        return tenantId ? normalize(findTenantSettingsForTenant(ec, tenantId)?.streaksChatSpaceId) : null
    }

    /**
     * The streaks space to deliver to, or null. Like get#UserNotificationDefault, a pointer at a space
     * that was deactivated or no longer belongs to the tenant reads as not configured.
     */
    static String resolveStreaksChatSpaceId(def ec, def tenantSettings, String tenantId) {
        String spaceId = normalize(tenantSettings?.streaksChatSpaceId)
        if (!spaceId || !tenantId) return null
        def spaceRow = TenantScopedFinder.findOneOwnedByTenant(ec, CHAT_SPACE_ENTITY_NAME, "chatSpaceId", spaceId,
                tenantId, "streaks chat space read verified against the active tenant after a primary-key read")
        return (spaceRow != null && normalize(spaceRow.isActive) != "N") ? spaceId : null
    }

    protected static Map<String, Object> buildTenantSettingsResponse(def ec, def tenantSettings, String tenantId,
            Map<String, Object> fallbackSettings = null) {
        String resolvedTenantId = tenantId ?: normalize(fallbackSettings?.companyUserGroupId)
        return [
                companyUserGroupId: resolvedTenantId,
                companyLabel      : resolveTenantLabelForUserGroupId(ec, resolvedTenantId),
                timeZone          : resolveDisplayTimeZone(tenantSettings ?: fallbackSettings, ec),
                streaksChatSpaceId: resolveStreaksChatSpaceId(ec, tenantSettings ?: fallbackSettings, resolvedTenantId),
                createdByUserId   : normalize(tenantSettings?.createdByUserId ?: fallbackSettings?.createdByUserId),
                createdDate       : tenantSettings?.createdDate ?: fallbackSettings?.createdDate,
                lastUpdatedDate   : tenantSettings?.lastUpdatedDate ?: fallbackSettings?.lastUpdatedDate,
        ]
    }

    static boolean canAccessTenantRecord(def ec, def record, String companyField = "companyUserGroupId") {
        if (record == null) return false
        String activeTenantUserGroupId = currentActiveTenantUserGroupId(ec)
        if (!activeTenantUserGroupId) return false
        String recordCompanyUserGroupId = extractString(record, companyField)
        return recordCompanyUserGroupId != null && recordCompanyUserGroupId == activeTenantUserGroupId
    }

    /** DAR-BE-135: one message for a missing row and another tenant's row, so the answer never says which. */
    static void requireTenantRecordAccess(def ec, def record, String missingMessage = "Requested record was not found.",
            String companyField = "companyUserGroupId") {
        if (!canAccessTenantRecord(ec, record, companyField)) ec?.message?.addError(missingMessage)
    }

    /**
     * DAR-OPS-029 S99-042 (S22 R2). The shared first half of the facade's lifecycle switches
     * (archive/restore/disable/enable#SavedRun, archive/restore/pause/resume#Automation): the id given, the active tenant's
     * write access, the row, the tenant gate, each refusal in the words those services always used and in that order. The
     * row, or null with an error added; the caller sets its one flag. An XML internal service cannot share this, because a
     * nested service-call either returns early on an error (skipping ok/errors) or, with ignore-error, clears it.
     */
    static def ownedRowForWrite(def ec, String entityName, String idField, String idParameter, Object rawId,
                                String readOnlyMessage, String notFoundLabel) {
        String id = ((rawId)?.toString()?.trim())
        if (!id) {
            ec.message.addError("${idParameter} is required".toString())
            return null
        }
        if (!requireActiveTenantWriteAccess(ec, readOnlyMessage)) return null
        def row = ec.entity.find(entityName).condition(idField, id).disableAuthz().useCache(false).one()
        requireTenantRecordAccess(ec, row, "${notFoundLabel} '${id}' was not found.".toString())
        return ec.message.hasError() ? null : row
    }

    static void assignTenantOwnershipOnCreate(def value, def ec, String companyField = "companyUserGroupId",
            String createdByField = "createdByUserId") {
        if (value == null) return

        // A write: the scope's tenant, re-checked now (D41), never another one.
        String activeTenantUserGroupId = currentActiveTenantUserGroupIdLive(ec)
        if (!activeTenantUserGroupId) {
            ec?.message?.addError("An active tenant is required for tenant-scoped data.")
            return
        }

        String userId = currentUserId(ec)
        if (value instanceof Map) {
            value[companyField] = activeTenantUserGroupId
            if (userId) value[createdByField] = userId
        } else {
            value."${companyField}" = activeTenantUserGroupId
            if (userId) value."${createdByField}" = userId
        }
    }

    static String resolveScopedRuntimeLocation(def ec, String baseLocation) {
        String normalizedBase = normalize(baseLocation)
        if (!normalizedBase) return normalizedBase

        String scopedSuffix = resolveRuntimeScopeSuffix(ec)
        if (normalizedBase.endsWith(scopedSuffix)) return normalizedBase
        return normalizedBase + (normalizedBase.endsWith("/") ? "" : "/") + scopedSuffix
    }

    static String resolveGenericTempLocation(def ec) {
        String baseLocation = ec?.resource?.properties?.get("reconciliation.temp.location")?.toString()
        return resolveScopedRuntimeLocation(ec, baseLocation ?: "runtime://tmp/reconciliation/generic")
    }

    static String resolveGenericOutputLocation(def ec) {
        String tempLocation = resolveGenericTempLocation(ec)
        return tempLocation + (tempLocation.endsWith("/") ? "" : "/") + "output"
    }

    static String currentUserId(def ec) {
        return normalize(ec?.user?.userId)
    }

    protected static List listTenantMembershipRecords(def ec) {
        String userId = currentUserId(ec)
        if (!userId) return []

        def finder = ec?.entity?.find("moqui.security.UserGroupAndMember")
        if (finder == null) return []

        finder.condition("userId", userId).condition("groupTypeEnumId", DARPAN_COMPANY_GROUP_TYPE_ENUM_ID)
        applyFinderDefaults(finder, ec)

        def membershipList = finder.list()
        return membershipList instanceof Collection ? membershipList as List : []
    }

    /**
     * Enumerates ALL tenant UserGroup records across every tenant. Only super-admins may call
     * this — a non-super-admin caller would be able to discover tenant IDs they do not belong to.
     * Non-super-admin callers receive an empty list and a logged warning rather than an exception,
     * so that display-path callers degrade gracefully instead of breaking the UI.
     */
    protected static List listAllTenantRecords(def ec) {
        if (!isDarpanAdmin(ec)) {
            // Guard: tenant enumeration is super-admin only. Return empty so callers that iterate
            // this list produce no output rather than leaking tenant IDs across the boundary.
            logger.warn("listAllTenantRecords called by non-super-admin userId={}; returning empty list", currentUserId(ec))
            return []
        }
        return readAllTenantRecords(ec)
    }

    /** Every tenant UserGroup, no guard: only for a caller already known to be a Darpan admin (buildUserAccess). */
    private static List readAllTenantRecords(def ec) {
        def finder = ec?.entity?.find("moqui.security.UserGroup")
        if (finder == null) return []

        finder.condition("groupTypeEnumId", DARPAN_COMPANY_GROUP_TYPE_ENUM_ID)
        applyFinderDefaults(finder, ec, false)

        def companyList = finder.list()
        return companyList instanceof Collection ? companyList as List : []
    }

    /** Tenants flagged disabled on TenantSetting are hidden from the tenant app for every caller.
     *  This is invoked from every request via syncUserContext()'s <before-request> hook, so it
     *  must not depend on the caller's own entity-level grant on TenantSetting (only ADMIN has
     *  one, via DARPAN_APP). disableAuthz() is safe here — unlike listAllTenantRecords() above,
     *  this method is NOT gated behind isSuperAdmin(), so that is not the safeguard — because the
     *  primary safeguard is the shape of what it does: a bounded, id-only system lookup (just
     *  companyUserGroupId, for rows already flagged disabled) used purely to filter the caller's
     *  own already-scoped tenant list, and the result is never returned to the caller directly. */
    private static Set<String> listDisabledTenantIds(def ec) {
        def finder = ec?.entity?.find(TENANT_SETTING_ENTITY_NAME)
        // DAR-BE-417 R8: an empty answer here would SHOW disabled tenants, so no list is a failure, never "none disabled".
        if (finder == null) throw new IllegalStateException("Disabled tenants could not be read (no entity facade).")

        finder.disableAuthz()
        finder.condition("disabled", "Y")
        finder.useCache(true)

        def rows = finder.list()
        return (rows instanceof Collection ? rows : [])
                .collect { extractString(it, "companyUserGroupId") }
                .findAll { it } as Set<String>
    }

    /** Apply disableAuthz, the fromDate/thruDate filter and useCache(false). */
    private static void applyFinderDefaults(def finder, def ec, boolean includeDateFilter = true) {
        finder.disableAuthz()
        if (includeDateFilter) finder.conditionDate("fromDate", "thruDate", ec?.user?.nowTimestamp)
        finder.useCache(false)
    }

    protected static String extractString(def record, String fieldName) {
        if (record == null || !fieldName) return null
        Object value = record instanceof Map ? record[fieldName] : record."${fieldName}"
        return normalize(value)
    }

    protected static String readPreferredActiveTenantUserGroupId(def ec) {
        return ec?.user?.getPreference(ACTIVE_TENANT_PREFERENCE_KEY)?.toString()?.trim()
    }

    protected static String resolveDisplayName(def ec) {
        return ec?.user?.getPreference(DISPLAY_NAME_PREFERENCE_KEY)?.toString()?.trim()
                ?: normalize(ec?.user?.userAccount?.userFullName)
                ?: normalize(ec?.user?.username)
                ?: currentUserId(ec)
    }

    protected static Object resolveLastLoginDate(def ec) {
        String userId = currentUserId(ec)
        if (!userId) return null

        def finder = ec?.entity?.find("moqui.security.UserLoginHistory")
        if (finder == null) return null

        finder.condition("userId", userId).condition("successfulLogin", "Y")
        applyFinderDefaults(finder, ec, false)
        finder.orderBy("-fromDate")

        def lastLogin = finder.one()
        return lastLogin instanceof Map ? lastLogin.fromDate : lastLogin?.fromDate
    }

    protected static Map<String, Object> resolveLastRun(def ec) {
        String userId = currentUserId(ec)
        if (!userId) return null

        def finder = ec?.entity?.find(DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
        if (finder == null) return null

        // S26a: only within the active tenant. With none, the user's latest run in ANY tenant was read (authz off),
        // including one in a tenant they have since left.
        String activeTenantUserGroupId = currentActiveTenantUserGroupId(ec)
        if (!activeTenantUserGroupId) return null
        finder.condition("createdByUserId", userId).condition("companyUserGroupId", activeTenantUserGroupId)
        applyFinderDefaults(finder, ec, false)
        finder.orderBy("-createdDate")

        def lastRunResult = finder.one()
        if (lastRunResult == null) return null

        return [
            reconciliationRunResultId: extractString(lastRunResult, "reconciliationRunResultId"),
            savedRunId              : extractString(lastRunResult, "savedRunId"),
            savedRunType            : extractString(lastRunResult, "savedRunType"),
            reconciliationRunId     : extractString(lastRunResult, "reconciliationRunId"),
            createdDate             : lastRunResult instanceof Map ? lastRunResult.createdDate : lastRunResult.createdDate,
        ].findAll { it.value != null } as Map<String, Object>
    }

    protected static List<String> listTenantPermissionGroupIds(def ec, String tenantUserGroupId) {
        String userId = currentUserId(ec)
        String normalizedTenantUserGroupId = normalize(tenantUserGroupId)
        if (!userId || !normalizedTenantUserGroupId) return []

        def finder = ec?.entity?.find(TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME)
        if (finder == null) return []

        finder.condition("userId", userId).condition("tenantUserGroupId", normalizedTenantUserGroupId)
        applyFinderDefaults(finder, ec)

        def assignmentList = finder.list()
        return (assignmentList instanceof Collection ? assignmentList : [])
                .collect { assignment -> extractString(assignment, "permissionUserGroupId") }
                .findAll { it != null }
                .unique()
                .sort() as List<String>
    }

    protected static Map<String, Object> resolveActiveTenantPermissionScope(def ec, Object activeTenantUserGroupId, boolean superAdmin, boolean darpanAdmin) {
        String normalizedActiveTenantUserGroupId = normalize(activeTenantUserGroupId)
        if (!normalizedActiveTenantUserGroupId) {
            return [permissionGroupIds: [], canView: false, canRun: false, canEdit: false]
        }
        if (darpanAdmin) {
            return [
                    permissionGroupIds: [superAdmin ? DARPAN_SUPER_ADMIN_GROUP_ID : DARPAN_ADMIN_GROUP_ID, DARPAN_TENANT_ADMIN_GROUP_ID, DARPAN_TENANT_USER_GROUP_ID],
                    canView           : true,
                    canRun            : true,
                    canEdit           : true,
            ]
        }

        List<String> effectivePermissionGroupIds = listTenantPermissionGroupIds(ec, normalizedActiveTenantUserGroupId)
        boolean canView = effectivePermissionGroupIds.any { String permissionGroupId -> permissionGroupId in TENANT_VIEW_PERMISSION_GROUP_IDS }
        boolean canRun = effectivePermissionGroupIds.any { String permissionGroupId -> permissionGroupId in TENANT_RUN_PERMISSION_GROUP_IDS }
        boolean canEdit = effectivePermissionGroupIds.any { String permissionGroupId -> permissionGroupId in TENANT_EDIT_PERMISSION_GROUP_IDS }
        return [permissionGroupIds: effectivePermissionGroupIds, canView: canView, canRun: canRun, canEdit: canEdit]
    }

    protected static void applyAccessScopeToUserContext(def ec, Map<String, Object> scope) {
        Map<String, Object> userContext = ec?.user?.context as Map<String, Object>
        if (userContext == null) return

        if (!currentUserId(ec)) {
            ACCESS_SCOPE_CONTEXT_KEYS.each { String key -> userContext.remove(key) }
            return
        }

        List<String> availableTenantUserGroupIds = ((scope?.availableTenants ?: []) as List)
                .collect { Map<String, Object> tenant -> normalize(tenant?.userGroupId) }
                .findAll { it != null } as List<String>
        List<String> activeTenantPermissionGroupIds = ((scope?.activeTenantPermissionGroupIds ?: []) as List)
                .collect { Object permissionUserGroupId -> normalize(permissionUserGroupId) }
                .findAll { it != null } as List<String>
        String contextTenantUserGroupId = normalize(scope?.activeTenantUserGroupId) ?: NO_ACTIVE_TENANT_FILTER_VALUE

        userContext.activeTenantUserGroupId = contextTenantUserGroupId
        userContext.activeTenantLabel = normalize(scope?.activeTenantLabel)
        userContext.availableTenantUserGroupIds = availableTenantUserGroupIds
        userContext.activeTenantPermissionGroupIds = activeTenantPermissionGroupIds
        userContext.canViewActiveTenantData = scope?.canViewActiveTenantData == true
        userContext.canRunActiveTenantReconciliation = scope?.canRunActiveTenantReconciliation == true
        userContext.canEditActiveTenantData = scope?.canEditActiveTenantData == true
        userContext.canManageDarpanCore = scope?.canManageDarpanCore == true
        userContext.isSuperAdmin = scope?.isSuperAdmin == true
        userContext.scopeType = normalize(scope?.scopeType)
    }

    protected static Map<String, Object> resolveActiveTenant(List<Map<String, Object>> availableTenants, String preferredTenantUserGroupId) {
        if (!availableTenants) return null
        if (preferredTenantUserGroupId) {
            Map<String, Object> preferredTenant = availableTenants.find {
                it.userGroupId == preferredTenantUserGroupId
            }
            if (preferredTenant != null) return preferredTenant
        }
        return availableTenants.first()
    }

    protected static String resolveTenantLabel(def record, String fallbackUserGroupId) {
        return extractString(record, "description") ?: fallbackUserGroupId
    }

    /**
     * The tenant UserGroup with this id, or null when there is none or the group is not a tenant (ADMIN, a permission
     * group). A by-PK read: it enumerates nothing, so any caller may use it. The type is checked on the row, because a
     * {@code groupTypeEnumId} condition beside the full PK is dropped by {@code one()} (DAR-BE-077).
     */
    static def findTenantGroup(def ec, Object userGroupId) {
        String normalizedUserGroupId = normalize(userGroupId)
        def finder = normalizedUserGroupId ? ec?.entity?.find("moqui.security.UserGroup") : null
        if (finder == null) return null
        finder.condition("userGroupId", normalizedUserGroupId)
        applyFinderDefaults(finder, ec, false)
        def record = finder.one()
        return extractString(record, "groupTypeEnumId") == DARPAN_COMPANY_GROUP_TYPE_ENUM_ID ? record : null
    }

    /** A tenant's display label (its UserGroup description), or the raw id when it is not a tenant group. */
    static String resolveTenantLabelForUserGroupId(def ec, Object userGroupId) {
        String normalizedUserGroupId = normalize(userGroupId)
        if (!normalizedUserGroupId) return null
        // DAR-BE-417: one of the caller's own tenants is labelled from the scope already built (never built for this);
        // any other id is read, as before. Both come from the group's description, else its id.
        Map<String, Object> ownTenant = memo(ec, false)?.user(currentUserId(ec))?.tenant(normalizedUserGroupId)
        if (ownTenant != null) return ownTenant.label as String
        return resolveTenantLabel(findTenantGroup(ec, normalizedUserGroupId), normalizedUserGroupId)
    }

    protected static String resolveRuntimeScopeSuffix(def ec) {
        String activeTenantUserGroupId = currentActiveTenantUserGroupId(ec)
        if (activeTenantUserGroupId) {
            return "tenant/${sanitizePathToken(activeTenantUserGroupId)}"
        }

        String userId = currentUserId(ec)
        return "no-tenant/${sanitizePathToken(userId ?: 'anonymous')}"
    }

    protected static String sanitizePathToken(String rawToken) {
        return sanitizeFileToken(rawToken, "anonymous")
    }
}
