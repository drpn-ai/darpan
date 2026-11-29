package darpan.facade.common

import darpan.common.DarpanEntityConstants
import darpan.facade.reconciliation.ReconciliationSavedRunSupport
import darpan.reconciliation.support.FakeEntityFacade
import darpan.reconciliation.support.FakeEntityFind
import darpan.reconciliation.support.FakeTenantEc
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-417 step 1: how many access reads each tenant gate costs TODAY, per call, per request and per row of a gated
 * list. No production change: it drives the real TenantAccessSupport gates and the real list#SavedRuns body over
 * {@link FakeEntityFacade}, and sorts every finder issued on an access entity into a kind:
 * <ul>
 *   <li>adminFlag: a UserGroupMember read (isSuperAdmin 2, isDarpanAdmin up to 3: one per group id until one hits);</li>
 *   <li>membership: the caller's tenant list (UserGroupAndMember, or every tenant UserGroup for a Darpan admin);</li>
 *   <li>tenantLabel: one tenant UserGroup by id (a row's companyLabel);</li>
 *   <li>permission: the caller's TenantUserPermissionGroupMember rows in the active tenant;</li>
 *   <li>disabledTenantsCached: the disabled-tenant TenantSetting list, read with useCache(true), so a memory hit in
 *       production, counted apart from the database reads.</li>
 * </ul>
 * One tenant resolution (currentActiveTenantUserGroupId, so every canAccessTenantRecord and findTenantScoped) is 4
 * database reads for a tenant user and 7 for a Darpan admin. The AccessScope build (wave 2) changes the expected numbers
 * here in one place; the answers asserted beside them must not change.
 */
class TenantAccessReadCountTests {

    private static final String UGM = "moqui.security.UserGroupMember"
    private static final String UGAM = "moqui.security.UserGroupAndMember"
    private static final String UG = "moqui.security.UserGroup"
    private static final String PERMISSION = DarpanEntityConstants.TENANT_USER_PERMISSION_GROUP_MEMBER
    private static final String TENANT_SETTING = DarpanEntityConstants.TENANT_SETTING
    private static final List<String> ACCESS_ENTITIES = [UGM, UGAM, UG, PERMISSION, TENANT_SETTING].asImmutable()
    /** Declared before the resolutions below: a static initializer reads only what is declared above it. */
    private static final List<String> KINDS = ["adminFlag", "membership", "tenantLabel", "permission", "disabledTenantsCached"].asImmutable()

    /** One tenant resolution: isDarpanAdmin's 3 misses, the membership list, the cached disabled-tenant list. */
    private static final Map<String, Integer> TENANT_USER_RESOLUTION = reads(adminFlag: 3, membership: 1, disabledTenantsCached: 1)
    /** A Darpan admin: isDarpanAdmin twice (listAvailableTenants, then listAllTenantRecords' own guard), every tenant group. */
    private static final Map<String, Integer> DARPAN_ADMIN_RESOLUTION = reads(adminFlag: 6, membership: 1, disabledTenantsCached: 1)

    @AfterEach
    void forgetTenantOverrides() {
        TenantAccessSupport.resetForTests()
    }

    // ---- per call ----

    @Test
    void eachGateReReadsTheScopeForATenantUser() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = tenantEditor(entity)
        Map krewe = [companyUserGroupId: "KREWE"]
        Map gorjana = [companyUserGroupId: "GORJANA"]

        assertEquals(reads(adminFlag: 2), count(entity) { assertFalse(TenantAccessSupport.isSuperAdmin(ec)) }, "isSuperAdmin")
        assertEquals(reads(adminFlag: 3), count(entity) { assertFalse(TenantAccessSupport.isDarpanAdmin(ec)) }, "isDarpanAdmin")
        assertEquals(TENANT_USER_RESOLUTION, count(entity) {
            assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        }, "currentActiveTenantUserGroupId")
        assertEquals(TENANT_USER_RESOLUTION, count(entity) {
            assertTrue(TenantAccessSupport.canAccessTenantRecord(ec, krewe))
        }, "canAccessTenantRecord, own row")
        // Another tenant the user also belongs to: still refused, because it is not the active one. Same cost.
        assertEquals(TENANT_USER_RESOLUTION, count(entity) {
            assertFalse(TenantAccessSupport.canAccessTenantRecord(ec, gorjana))
        }, "canAccessTenantRecord, another tenant's row")
        assertEquals(TENANT_USER_RESOLUTION, count(entity) {
            TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RULE_SET)
        }, "findTenantScoped (a list gated once)")
        // canEdit/canRun: a resolution, then isSuperAdmin and isDarpanAdmin again, then the permission rows.
        Map<String, Integer> permissionScope = plus(TENANT_USER_RESOLUTION, reads(adminFlag: 5, permission: 1))
        assertEquals(permissionScope, count(entity) { assertTrue(TenantAccessSupport.canEditActiveTenantData(ec)) }, "canEditActiveTenantData")
        assertEquals(permissionScope, count(entity) {
            assertTrue(TenantAccessSupport.canRunActiveTenantReconciliation(ec))
        }, "canRunActiveTenantReconciliation")
        // The write gate every save/delete opens with: a resolution for "is there a tenant", then canEdit's whole scope.
        assertEquals(plus(TENANT_USER_RESOLUTION, permissionScope), count(entity) {
            assertTrue(TenantAccessSupport.requireActiveTenantWriteAccess(ec))
        }, "requireActiveTenantWriteAccess")
        assertEquals([], ec.message.errors)
    }

    @Test
    void eachGateReReadsTheScopeForADarpanAdmin() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = darpanAdmin(entity)

        assertEquals(reads(adminFlag: 2), count(entity) { assertFalse(TenantAccessSupport.isSuperAdmin(ec)) }, "isSuperAdmin")
        assertEquals(reads(adminFlag: 3), count(entity) { assertTrue(TenantAccessSupport.isDarpanAdmin(ec)) }, "isDarpanAdmin")
        assertEquals(DARPAN_ADMIN_RESOLUTION, count(entity) {
            assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        }, "currentActiveTenantUserGroupId")
        assertEquals(DARPAN_ADMIN_RESOLUTION, count(entity) {
            assertTrue(TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "KREWE"]))
        }, "canAccessTenantRecord")
        // A Darpan admin's role comes from the flags, so no permission read; the flags are read again instead.
        assertEquals(plus(DARPAN_ADMIN_RESOLUTION, reads(adminFlag: 5)), count(entity) {
            assertTrue(TenantAccessSupport.canEditActiveTenantData(ec))
        }, "canEditActiveTenantData")
    }

    // ---- per request ----

    @Test
    void theBeforeRequestHookBuildsTheWholeScopeAndNoGateReadsItBack() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = tenantEditor(entity)

        // MoquiConf.xml <before-request>: syncUserContext. It publishes the scope on ec.user.context ...
        assertEquals(plus(TENANT_USER_RESOLUTION, reads(adminFlag: 5, permission: 1)),
                count(entity) { TenantAccessSupport.syncUserContext(ec) }, "syncUserContext")
        assertEquals("KREWE", ec.user.context.activeTenantUserGroupId)
        assertTrue(ec.user.context.canEditActiveTenantData as boolean)

        // ... and the first gate after it re-derives every bit of it anyway.
        assertEquals(TENANT_USER_RESOLUTION, count(entity) {
            assertTrue(TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "KREWE"]))
        }, "canAccessTenantRecord right after the hook")
    }

    // ---- per row: list#SavedRuns, the one list gated row by row ----

    @Test
    void savedRunsCostSevenResolutionsAndALabelReadPerRowForATenantUser() {
        Map<String, Map<String, Integer>> cost = savedRunsCost({ FakeEntityFacade e -> tenantEditor(e) })

        // Per row: collectRuleSetRows' canAccessTenantRecord; resolveRuleSetRun's findTenantScoped, canAccessTenantRecord
        // and findTenantScopedChildren (scope); collectRuleRows' findTenantScopedChildren; two exclude-filter
        // findTenantScoped reads; and the row's companyLabel.
        assertEquals(plus(times(TENANT_USER_RESOLUTION, 7), reads(tenantLabel: 1)), cost.perRow, "per row")
        // Fixed: the mapping and rule-set findTenantScoped reads.
        assertEquals(times(TENANT_USER_RESOLUTION, 2), cost.fixed, "per list")
        assertEquals(29, cost.perRow.dbReads)
    }

    @Test
    void savedRunsCostSevenResolutionsAndALabelReadPerRowForADarpanAdmin() {
        Map<String, Map<String, Integer>> cost = savedRunsCost({ FakeEntityFacade e -> darpanAdmin(e) })

        assertEquals(plus(times(DARPAN_ADMIN_RESOLUTION, 7), reads(tenantLabel: 1)), cost.perRow, "per row")
        assertEquals(times(DARPAN_ADMIN_RESOLUTION, 2), cost.fixed, "per list")
        assertEquals(50, cost.perRow.dbReads)
    }

    /**
     * list#SavedRuns over 1 and then 4 rule-set runs of the active tenant (plus one of another tenant the caller also
     * belongs to, which never lists): fixed = cost(1) - perRow, perRow = (cost(4) - cost(1)) / 3.
     */
    private static Map<String, Map<String, Integer>> savedRunsCost(Closure caller) {
        Map<Integer, Map<String, Integer>> byRows = [1, 4].collectEntries { int n ->
            FakeEntityFacade entity = new FakeEntityFacade()
            def ec = caller.call(entity)
            seedRuleSetRuns(entity, "KREWE", n)
            seedRuleSetRuns(entity, "GORJANA", 1)
            Map<String, Object> listed = null
            Map<String, Integer> measured = count(entity) {
                listed = ReconciliationSavedRunSupport.listSavedRuns(ec, null, 0, 200)
            }
            assertEquals([], ec.message.errors, "list#SavedRuns errors")
            assertEquals((1..n).collect { "KREWE_RS_${it}".toString() }, listed.savedRuns*.savedRunId, "the active tenant's runs only")
            [(n): measured]
        }
        Map<String, Integer> perRow = byRows[4].collectEntries { String k, Integer v -> [(k): (v - byRows[1][k]).intdiv(3)] }
        Map<String, Integer> fixed = byRows[1].collectEntries { String k, Integer v -> [(k): v - perRow[k]] }
        return [perRow: perRow, fixed: fixed]
    }

    // ---- fixtures ----

    /** A tenant user in GORJANA and KREWE, active in KREWE, company editor there. */
    private static def tenantEditor(FakeEntityFacade entity) {
        FakeTenantEc.tenantTables(entity, "EX_EDITOR", ["GORJANA", "KREWE"])
        entity.table(PERMISSION, [[tenantUserGroupId    : "KREWE", userId: "EX_EDITOR",
                                   permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID] as Map])
        return FakeTenantEc.ec("EX_EDITOR", "KREWE", entity, [message: new EnvelopeMessages()])
    }

    /** A DARPAN_ADMIN (the last of the three admin group ids, so isDarpanAdmin reads all three), active in KREWE. */
    private static def darpanAdmin(FakeEntityFacade entity) {
        entity.table(UGM, [[userGroupId: TenantAccessSupport.DARPAN_ADMIN_GROUP_ID, userId: "EX_DARPAN_ADMIN"] as Map])
        entity.table(UG, ["GORJANA", "KREWE"].collect { String t ->
            [userGroupId: t, description: t, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID] as Map
        })
        return FakeTenantEc.ec("EX_DARPAN_ADMIN", "KREWE", entity, [message: new EnvelopeMessages()])
    }

    /** list#SavedRuns ends in FacadeSupport.envelope, which also reads the validation errors. */
    static class EnvelopeMessages extends FakeTenantEc.MessageFacadeStub {
        List getValidationErrors() { [] }
    }

    /** n listable rule-set runs for a tenant: the RuleSet, its one COMPARE scope and its two file-side sources. */
    private static void seedRuleSetRuns(FakeEntityFacade entity, String tenant, int n) {
        List<Map> ruleSets = entity.rows(DarpanEntityConstants.RULE_SET) ?: []
        List<Map> scopes = entity.rows(DarpanEntityConstants.RULE_SET_COMPARE_SCOPE) ?: []
        List<Map> sources = entity.rows("darpan.rule.RuleSetCompareSource") ?: []
        (1..n).each { int i ->
            String id = "${tenant}_RS_${i}".toString()
            ruleSets << ([ruleSetId: id, ruleSetName: id, companyUserGroupId: tenant] as Map)
            scopes << ([compareScopeId: "${id}_CS".toString(), ruleSetId: id, scopeMode: "COMPARE", companyUserGroupId: tenant] as Map)
            ["FILE_1", "FILE_2"].each { String side ->
                sources << ([compareScopeId: "${id}_CS".toString(), fileSide: side, systemEnumId: "DarSysOms",
                             companyUserGroupId: tenant] as Map)
            }
        }
        entity.table(DarpanEntityConstants.RULE_SET, ruleSets)
        entity.table(DarpanEntityConstants.RULE_SET_COMPARE_SCOPE, scopes)
        entity.table("darpan.rule.RuleSetCompareSource", sources)
    }

    // ---- counting ----

    /** A full count map: every kind (0 unless given) and dbReads, the kinds that reach the database. */
    private static Map<String, Integer> reads(Map<String, Integer> given) {
        Map<String, Integer> m = new LinkedHashMap<>()
        KINDS.each { String k -> m.put(k, given.get(k) ?: 0) }
        given.keySet().findAll { !(it in KINDS) }.each { throw new IllegalArgumentException("unknown read kind ${it}") }
        m.put("dbReads", KINDS.findAll { it != "disabledTenantsCached" }.sum { String k -> m.get(k) } as Integer)
        return m
    }

    private static Map<String, Integer> plus(Map<String, Integer> a, Map<String, Integer> b) {
        return reads(KINDS.collectEntries { String k -> [(k): a.get(k) + b.get(k)] })
    }

    private static Map<String, Integer> times(Map<String, Integer> a, int n) {
        return reads(KINDS.collectEntries { String k -> [(k): a.get(k) * n] })
    }

    /** The access reads {@code work} issued, by kind. A finder of a kind this test does not know fails the count. */
    private static Map<String, Integer> count(FakeEntityFacade entity, Closure work) {
        Map<String, Integer> mark = ACCESS_ENTITIES.collectEntries { String e -> [(e): entity.issuedFor(e).size()] }
        work.call()
        Map<String, Integer> byKind = [:]
        ACCESS_ENTITIES.each { String e ->
            entity.issuedFor(e).drop(mark.get(e)).each { FakeEntityFind f -> byKind.merge(kind(e, f), 1, Integer::sum) }
        }
        return reads(byKind)
    }

    private static String kind(String entityName, FakeEntityFind f) {
        switch (entityName) {
            case UGM: return "adminFlag"
            case UGAM: return "membership"
            case UG: return f.conditions.containsKey("userGroupId") ? "tenantLabel" : "membership"
            case PERMISSION: return "permission"
            case TENANT_SETTING:
                if (f.cacheUsed && f.conditions == [disabled: "Y"]) return "disabledTenantsCached"
                throw new IllegalStateException("an uncounted TenantSetting read: ${f.conditions}")
            default: throw new IllegalStateException(entityName)
        }
    }
}
