package darpan.audit

import darpan.reconciliation.support.SharedMoqui
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-100 — read-only agent keys for the public GraphQL tier (moqui-gql gql.GqlAuthServices): mint, resolve, list,
 * disable, rotate. A key's digest never leaves the database; a refused key always reads as the same generic
 * "invalid API key".
 * DAR-BE-136 — a tenant admin (or super-admin) manages keys, and only for the tenant they are signed into: a key is
 * minted for the active tenant, even when the caller also administers another, and another tenant's key reads as missing.
 * DAR-DOCS-010 — the Tenant Settings page manages them through facade.SettingsFacadeServices *#GraphqlApiKey(s), thin
 * wrappers with the same gates; list#ApiKeys is gated live, like the writes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class GqlApiKeyManagementTests {

    private static final String AUTH = "gql.GqlAuthServices"
    private static final String FACADE = "facade.SettingsFacadeServices"
    private static final String TENANT = "TKEY_A"
    private static final String OTHER_TENANT = "TKEY_B"
    private static final String PLAIN_USER = "TKEY_PLAIN"
    private static final String ADMIN_USER = "TKEY_ADMIN"
    private static final String TENANT_ADMIN_USER = "TKEY_TADMIN"
    private static final Timestamp FROM_DATE = new Timestamp(System.currentTimeMillis() - 60000L)

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "gql-api-keys")
        ec.entity.makeValue("moqui.basic.EnumerationType").setAll([enumTypeId: "UserGroupType", description: "User Group Type"]).createOrUpdate()
        [TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID, "UgtDarpanPermission"].each { String enumId ->
            ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: enumId, enumTypeId: "UserGroupType",
                    description: enumId]).createOrUpdate()
        }
        [TENANT, OTHER_TENANT].each { String tenant ->
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: tenant, description: "Key tenant ${tenant}",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]).createOrUpdate()
        }
        [TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID, TenantAccessSupport.DARPAN_TENANT_USER_GROUP_ID].each { String group ->
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: group, description: group,
                    groupTypeEnumId: "UgtDarpanPermission"]).createOrUpdate()
        }
        [(PLAIN_USER): "tkey.plain", (ADMIN_USER): "tkey.admin", (TENANT_ADMIN_USER): "tkey.tadmin"].each { String userId, String username ->
            ec.entity.makeValue("moqui.security.UserAccount").setAll([userId: userId, username: username,
                    userFullName: username, emailAddress: "${username}@example.com".toString()]).createOrUpdate()
        }
        ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: TenantAccessSupport.DARPAN_SUPER_ADMIN_GROUP_ID,
                description: "Darpan super admin"]).createOrUpdate()
        ec.entity.makeValue("moqui.security.UserGroupMember").setAll([userGroupId: TenantAccessSupport.DARPAN_SUPER_ADMIN_GROUP_ID,
                userId: ADMIN_USER, fromDate: FROM_DATE]).createOrUpdate()
        // The tenant admin administers BOTH tenants; the plain user is an ordinary member of the first.
        member(TENANT_ADMIN_USER, TENANT, TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID)
        member(TENANT_ADMIN_USER, OTHER_TENANT, TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID)
        member(PLAIN_USER, TENANT, TenantAccessSupport.DARPAN_TENANT_USER_GROUP_ID)
        signInAs("tkey.admin", TENANT)
        assertTrue(TenantAccessSupport.isSuperAdmin(ec), "the test admin must be a super-admin")
    }

    private void member(String userId, String tenant, String permissionGroupId) {
        ec.entity.makeValue("moqui.security.UserGroupMember").setAll([userGroupId: tenant, userId: userId,
                fromDate: FROM_DATE]).createOrUpdate()
        ec.entity.makeValue(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME).setAll([tenantUserGroupId: tenant,
                userId: userId, permissionUserGroupId: permissionGroupId, fromDate: FROM_DATE]).createOrUpdate()
    }

    private void signInAs(String username, String activeTenant) {
        ec.user.logoutUser()
        assertTrue(ec.user.internalLoginUser(username))
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, activeTenant)
        assertEquals(activeTenant, TenantAccessSupport.currentActiveTenantUserGroupId(ec), "${username} signed into ${activeTenant}")
        ec.message.clearErrors()
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    private Map svc(String verbNoun, Map params) {
        return call("${AUTH}.${verbNoun}", params)
    }

    private Map facade(String verbNoun, Map params) {
        return call("${FACADE}.${verbNoun}", params)
    }

    private Map call(String serviceName, Map params) {
        Map out = ec.service.sync().name(serviceName).parameters(params).call() ?: [:]
        String errors = ec.message.hasError() ? ec.message.errorsString : null
        ec.message.clearErrors()
        return out + [errors: errors]
    }

    private Map mint(String label, Timestamp expireDate = null) {
        Map out = svc("create#ApiKey", [clientName: label, expireDate: expireDate])
        assertEquals(null, out.errors)
        return out
    }

    private boolean resolves(String rawKey) {
        Map out = svc("resolve#ApiKey", [apiKey: rawKey])
        if (out.valid != true) assertTrue((out.errors as String).contains("invalid API key"), "refusal is generic: ${out.errors}")
        return out.valid == true
    }

    private Map row(String apiKeyId) {
        return ec.entity.find("moqui.gql.GqlApiKey").condition("apiKeyId", apiKeyId).useCache(false).one().getMap()
    }

    private static Timestamp minutesFromNow(long minutes) {
        return new Timestamp(System.currentTimeMillis() + minutes * 60000L)
    }

    @Test
    void anExpiredOrDisabledKeyIsRefusedLikeAnUnknownOne() {
        Map expired = mint("expired agent", minutesFromNow(-1))
        assertFalse(resolves(expired.apiKey as String))
        Map live = mint("live agent")
        assertTrue(resolves(live.apiKey as String))
        assertEquals(null, svc("disable#ApiKey", [apiKeyId: live.apiKeyId]).errors)
        assertFalse(resolves(live.apiKey as String))
        assertEquals(null, svc("disable#ApiKey", [apiKeyId: live.apiKeyId]).errors, "disable is idempotent")
        assertFalse(resolves("dgql_not-a-key"))
    }

    @Test
    void rotationHandsOverWithAGraceThenTheOldKeyStops() {
        Map old = mint("rotating agent")
        Map rotated = svc("rotate#ApiKey", [apiKeyId: old.apiKeyId, graceMinutes: 60])
        assertEquals(null, rotated.errors)
        assertNotEquals(old.apiKey, rotated.apiKey)
        assertTrue((rotated.apiKey as String).startsWith("dgql_"))
        assertTrue(resolves(rotated.apiKey as String), "the new key works")
        assertTrue(resolves(old.apiKey as String), "the old key works during the grace")
        Map newRow = row(rotated.newApiKeyId as String)
        assertEquals([TENANT, "rotating agent"], [newRow.companyUserGroupId, newRow.clientName])
        long graceLeft = (rotated.oldKeyExpireDate as Timestamp).time - System.currentTimeMillis()
        assertTrue(graceLeft > 55 * 60000L && graceLeft <= 60 * 60000L, "grace ${graceLeft}ms")

        // Rotating the new key with no grace ends it now; an ended key cannot be rotated again.
        Map again = svc("rotate#ApiKey", [apiKeyId: rotated.newApiKeyId, graceMinutes: 0])
        assertEquals(null, again.errors)
        assertFalse(resolves(rotated.apiKey as String))
        assertTrue(resolves(again.apiKey as String))
        assertTrue((svc("rotate#ApiKey", [apiKeyId: rotated.newApiKeyId]).errors as String).contains("disabled or expired"))
        assertTrue((svc("rotate#ApiKey", [apiKeyId: again.newApiKeyId, graceMinutes: 2000]).errors as String).contains("graceMinutes"))
    }

    @Test
    void theListNeverCarriesAKeyOrItsDigest() {
        Map minted = mint("listed agent")
        Map out = svc("list#ApiKeys", [:])
        assertEquals(null, out.errors)
        Map listed = (out.apiKeys as List<Map>).find { it.apiKeyId == minted.apiKeyId }
        assertEquals(["listed agent", TENANT, true, true], [listed.clientName, listed.companyUserGroupId, listed.enabled, listed.active])
        assertFalse(listed.containsKey("keyHash"))
        String everything = out.apiKeys.toString()
        assertFalse(everything.contains(minted.apiKey as String), "no raw key")
        assertFalse(everything.contains(row(minted.apiKeyId as String).keyHash as String), "no digest")
        assertFalse(everything.contains("dgql_"))
    }

    @Test
    void aTenantMemberWhoIsNotAnAdminManagesNoKeys() {
        Map minted = mint("guarded agent")
        signInAs("tkey.plain", TENANT)
        try {
            assertFalse(TenantAccessSupport.isTenantAdmin(ec, TENANT))
            ["list#ApiKeys": [:], "disable#ApiKey": [apiKeyId: minted.apiKeyId], "rotate#ApiKey": [apiKeyId: minted.apiKeyId],
             "create#ApiKey": [clientName: "self-served"]].each { String service, Map params ->
                Map out = svc(service, params)
                assertTrue((out.errors as String)?.contains("requires tenant-admin"), "${service}: ${out.errors}")
                assertEquals(null, out.apiKey, "${service} returned a key")
                assertEquals(null, out.apiKeys, "${service} listed keys")
            }
        } finally {
            signInAs("tkey.admin", TENANT)
        }
        assertTrue(resolves(minted.apiKey as String), "the refused calls changed nothing")
    }

    @Test
    void aTenantAdminMintsOnlyForTheTenantTheyAreSignedInto() {
        signInAs("tkey.tadmin", TENANT)
        try {
            assertTrue(TenantAccessSupport.isTenantAdmin(ec, OTHER_TENANT), "the caller also administers the other tenant")
            // Naming the other tenant changes nothing: the key's tenant is not an input.
            Map out = svc("create#ApiKey", [clientName: "tenant admin agent", companyUserGroupId: OTHER_TENANT])
            assertEquals(null, out.errors)
            assertEquals(TENANT, out.companyUserGroupId)
            assertEquals(TENANT, row(out.apiKeyId as String).companyUserGroupId)
            assertEquals(TENANT, svc("resolve#ApiKey", [apiKey: out.apiKey]).companyUserGroupId, "every read is fixed to the active tenant")

            signInAs("tkey.tadmin", OTHER_TENANT)
            Map other = svc("create#ApiKey", [clientName: "other tenant agent"])
            assertEquals(null, other.errors)
            assertEquals(OTHER_TENANT, row(other.apiKeyId as String).companyUserGroupId)

            Map profiled = svc("create#ApiKey", [clientName: "unlimited agent", profileId: "ANY_PROFILE"])
            assertTrue((profiled.errors as String)?.contains("super-admin"), "a tenant admin cannot pick a key's limits: ${profiled.errors}")
            assertEquals(null, profiled.apiKey)
        } finally {
            signInAs("tkey.admin", TENANT)
        }
    }

    @Test
    void anotherTenantsKeyReadsAsMissing() {
        signInAs("tkey.tadmin", OTHER_TENANT)
        Map foreign
        Map own
        try {
            foreign = svc("create#ApiKey", [clientName: "other tenant key"])
            assertEquals(null, foreign.errors)
            signInAs("tkey.tadmin", TENANT)
            own = svc("create#ApiKey", [clientName: "own tenant key"])
            assertEquals(null, own.errors)

            List<Map> listed = svc("list#ApiKeys", [companyUserGroupId: OTHER_TENANT]).apiKeys as List<Map>
            assertTrue(listed*.apiKeyId.contains(own.apiKeyId))
            assertEquals([TENANT] as Set, listed*.companyUserGroupId as Set, "only the active tenant's keys")

            String missing = svc("disable#ApiKey", [apiKeyId: "NO_SUCH_KEY"]).errors as String
            assertEquals(missing.replace("NO_SUCH_KEY", foreign.apiKeyId as String),
                    svc("disable#ApiKey", [apiKeyId: foreign.apiKeyId]).errors, "foreign = missing")
            assertTrue((svc("rotate#ApiKey", [apiKeyId: foreign.apiKeyId]).errors as String).contains("was not found"))
            assertTrue(resolves(foreign.apiKey as String), "the other tenant's key is untouched")

            assertEquals(null, svc("disable#ApiKey", [apiKeyId: own.apiKeyId]).errors, "the active tenant's key is the admin's to disable")
            assertFalse(resolves(own.apiKey as String))
        } finally {
            signInAs("tkey.admin", TENANT)
        }
    }

    // ---- DAR-BE-267: a maximum lifetime, an owner, and an audit row per mint, disable and rotate ----

    @Test
    void aKeyMintedWithNoExpiryGetsTheMaximumLifetimeAndAnOwner() {
        long before = System.currentTimeMillis()
        Map minted = mint("capped agent")
        Map key = row(minted.apiKeyId as String)
        long lifetime = (key.expireDate as Timestamp).time - before
        assertTrue(lifetime > 89L * 86_400_000L && lifetime <= 90L * 86_400_000L + 60_000L, "lifetime ${lifetime}ms")
        assertEquals(ADMIN_USER, key.createdByUserId)
        Map listed = (svc("list#ApiKeys", [:]).apiKeys as List<Map>).find { it.apiKeyId == minted.apiKeyId }
        assertEquals(ADMIN_USER, listed.createdByUserId)
    }

    @Test
    void aKeyCannotBeMintedOrRotatedPastTheMaximumLifetime() {
        Map refused = svc("create#ApiKey", [clientName: "forever agent", expireDate: minutesFromNow(91L * 24 * 60)])
        assertTrue((refused.errors as String)?.contains("at most 90 days"), "refusal: ${refused.errors}")
        assertEquals(null, refused.apiKey, "no key is handed out on a refusal")
        assertEquals(null, svc("create#ApiKey", [clientName: "ok agent", expireDate: minutesFromNow(89L * 24 * 60)]).errors)

        Map live = mint("rotate-cap agent")
        Map rotateRefused = svc("rotate#ApiKey", [apiKeyId: live.apiKeyId, expireDate: minutesFromNow(91L * 24 * 60)])
        assertTrue((rotateRefused.errors as String)?.contains("at most 90 days"), "refusal: ${rotateRefused.errors}")
        assertTrue(resolves(live.apiKey as String), "a refused rotation leaves the old key alone")
    }

    @Test
    void anOlderKeyWithNoExpiryStillResolvesAndRotatesOntoTheMaximum() {
        // Keys minted before DAR-BE-267 have no expiry. They are not backfilled (a migration is a separate
        // decision), so they keep working; rotating one gives the new key the maximum lifetime.
        Map legacy = mint("legacy agent")
        def key = ec.entity.find("moqui.gql.GqlApiKey").condition("apiKeyId", legacy.apiKeyId).useCache(false).one()
        key.set("expireDate", null); key.set("createdByUserId", null); key.update()
        assertTrue(resolves(legacy.apiKey as String))

        long before = System.currentTimeMillis()
        Map rotated = svc("rotate#ApiKey", [apiKeyId: legacy.apiKeyId, graceMinutes: 5])
        assertEquals(null, rotated.errors)
        long lifetime = (row(rotated.newApiKeyId as String).expireDate as Timestamp).time - before
        assertTrue(lifetime > 89L * 86_400_000L && lifetime <= 90L * 86_400_000L + 60_000L, "lifetime ${lifetime}ms")
        assertEquals(ADMIN_USER, row(rotated.newApiKeyId as String).createdByUserId)
    }

    @Test
    void mintDisableAndRotateEachLeaveOneAuditRowWithNoKeyMaterial() {
        Map minted = mint("audited agent")
        List<Map> mintRows = auditRows(minted.apiKeyId as String)
        assertEquals(["gql.GqlAuthServices.create#ApiKey"], mintRows*.serviceName)
        assertEquals([ADMIN_USER, "GqlApiKey"], [mintRows[0].adminUserId, mintRows[0].targetType])
        assertTrue((mintRows[0].detailText as String).contains(TENANT))

        Map rotated = svc("rotate#ApiKey", [apiKeyId: minted.apiKeyId, graceMinutes: 0])
        assertEquals(["gql.GqlAuthServices.rotate#ApiKey"], auditRows(rotated.newApiKeyId as String)*.serviceName)

        assertEquals(null, svc("disable#ApiKey", [apiKeyId: rotated.newApiKeyId]).errors)
        assertEquals(null, svc("disable#ApiKey", [apiKeyId: rotated.newApiKeyId]).errors)
        assertEquals(["gql.GqlAuthServices.rotate#ApiKey", "gql.GqlAuthServices.disable#ApiKey"],
                auditRows(rotated.newApiKeyId as String)*.serviceName, "a repeat disable changes nothing and records nothing")

        String everything = (auditRows(minted.apiKeyId as String) + auditRows(rotated.newApiKeyId as String)).toString()
        [minted.apiKey, rotated.apiKey, row(minted.apiKeyId as String).keyHash, row(rotated.newApiKeyId as String).keyHash].each {
            assertFalse(everything.contains(it as String), "no key or digest in the audit trail")
        }
        assertFalse(everything.contains("dgql_"))
    }

    private List<Map> auditRows(String apiKeyId) {
        return ec.entity.find("darpan.admin.AdminAuditLog").condition("targetType", "GqlApiKey")
                .condition("targetId", apiKeyId).orderBy("auditTimestamp").orderBy("adminAuditLogId")
                .useCache(false).disableAuthz().list()*.getMap()
    }

    @Test
    void lastUsedIsWrittenAtMostOnceAMinute() {
        Map minted = mint("busy agent")
        def key = ec.entity.find("moqui.gql.GqlApiKey").condition("apiKeyId", minted.apiKeyId).useCache(false).one()
        Timestamp recent = new Timestamp(System.currentTimeMillis() - 30000L)
        key.set("lastUsedDate", recent); key.update()
        assertTrue(resolves(minted.apiKey as String))
        assertEquals(recent, row(minted.apiKeyId as String).lastUsedDate, "30s ago: not rewritten")
        Timestamp stale = new Timestamp(System.currentTimeMillis() - 120000L)
        key.set("lastUsedDate", stale); key.update()
        assertTrue(resolves(minted.apiKey as String))
        assertTrue((row(minted.apiKeyId as String).lastUsedDate as Timestamp).after(stale), "2 minutes ago: rewritten")
    }

    // ---- DAR-DOCS-010: list#ApiKeys is gated live; the Tenant Settings facade ----

    @Test
    void aTenantAdminDemotedSinceTheScopeWasBuiltNoLongerListsKeys() {
        signInAs("tkey.tadmin", TENANT)
        try {
            assertEquals(null, svc("list#ApiKeys", [:]).errors, "the admin lists, and the request's scope now says admin")
            // Demoted by another request: this context's scope is not told (no EECA here), as on a long-lived context.
            boolean ecaAlreadyDisabled = ec.artifactExecution.disableEntityEca()
            try {
                ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME).condition("tenantUserGroupId", TENANT)
                        .condition("userId", TENANT_ADMIN_USER).disableAuthz().useCache(false).list().each { it.delete() }
            } finally {
                if (!ecaAlreadyDisabled) ec.artifactExecution.enableEntityEca()
            }
            assertTrue(TenantAccessSupport.isTenantAdmin(ec, TENANT), "the read scope still says admin")
            Map out = svc("list#ApiKeys", [:])
            assertTrue((out.errors as String ?: "").contains("requires tenant-admin"), "listed on a stale scope: ${out.errors}")
            assertEquals(null, out.apiKeys)
            Map viaFacade = facade("list#GraphqlApiKeys", [:])
            assertTrue((viaFacade.errors as String ?: "").contains("requires tenant-admin"), "facade: ${viaFacade.errors}")
            assertEquals(null, viaFacade.apiKeys)
        } finally {
            member(TENANT_ADMIN_USER, TENANT, TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID)
            signInAs("tkey.admin", TENANT)
        }
    }

    @Test
    void aTenantAdminCreatesListsRotatesAndDisablesThroughTheSettingsFacade() {
        signInAs("tkey.tadmin", TENANT)
        try {
            long before = System.currentTimeMillis()
            // A tenant and a cost profile are not inputs: both are dropped, the key is the active tenant's with no profile.
            Map created = facade("create#GraphqlApiKey", [clientName: "  warehouse sync  ", expireDays: 30,
                    companyUserGroupId: OTHER_TENANT, profileId: "ANY_PROFILE"])
            assertEquals(null, created.errors)
            assertTrue((created.apiKey as String).startsWith("dgql_"), "the raw key comes back once")
            Map key = row(created.apiKeyId as String)
            assertEquals([TENANT, null, "warehouse sync", TENANT_ADMIN_USER], [key.companyUserGroupId, key.profileId, key.clientName, key.createdByUserId])
            assertEquals(key.expireDate, created.expireDate)
            long lifetime = (created.expireDate as Timestamp).time - before
            assertTrue(lifetime > 29L * 86_400_000L && lifetime <= 30L * 86_400_000L + 60_000L, "lifetime ${lifetime}ms")
            assertTrue(resolves(created.apiKey as String))

            Map listed = facade("list#GraphqlApiKeys", [:])
            assertEquals(null, listed.errors)
            assertEquals(90, listed.maxExpireDays)
            Map entry = (listed.apiKeys as List<Map>).find { it.apiKeyId == created.apiKeyId }
            assertEquals(["active", "apiKeyId", "clientName", "createdByUserId", "createdDate", "enabled", "expireDate", "lastUsedDate"] as Set,
                    entry.keySet(), "the published fields only: no tenant, profile, key or digest")
            assertEquals(["warehouse sync", true, true, TENANT_ADMIN_USER], [entry.clientName, entry.enabled, entry.active, entry.createdByUserId])
            assertEquals([TENANT] as Set, (listed.apiKeys as List<Map>).collect { row(it.apiKeyId as String).companyUserGroupId } as Set)
            String everything = listed.toString()
            assertFalse(everything.contains("dgql_"), "no raw key in the list")
            assertFalse(everything.contains(key.keyHash as String), "no digest in the list")
            assertFalse(everything.contains("keyHash"))

            Map rotated = facade("rotate#GraphqlApiKey", [apiKeyId: created.apiKeyId, graceMinutes: 0, expireDays: 10])
            assertEquals(null, rotated.errors)
            assertTrue((rotated.apiKey as String).startsWith("dgql_"))
            assertNotEquals(created.apiKey, rotated.apiKey)
            assertEquals(row(rotated.newApiKeyId as String).expireDate, rotated.expireDate)
            assertTrue((rotated.expireDate as Timestamp).time - before <= 10L * 86_400_000L + 60_000L)
            assertTrue((rotated.oldKeyExpireDate as Timestamp).time <= System.currentTimeMillis())
            assertFalse(resolves(created.apiKey as String), "grace 0 ends the old key now")
            assertTrue(resolves(rotated.apiKey as String))

            Map disabled = facade("disable#GraphqlApiKey", [apiKeyId: rotated.newApiKeyId])
            assertEquals(null, disabled.errors)
            assertFalse(disabled.containsKey("apiKey"), "only create and rotate return a key")
            assertFalse(disabled.toString().contains("dgql_"))
            assertFalse(resolves(rotated.apiKey as String))
            Map after = (facade("list#GraphqlApiKeys", [:]).apiKeys as List<Map>).find { it.apiKeyId == rotated.newApiKeyId }
            assertEquals([false, false], [after.enabled, after.active])
        } finally {
            signInAs("tkey.admin", TENANT)
        }
    }

    @Test
    void theSettingsFacadeHoldsTheExpiryBoundsAndNeedsAName() {
        Map defaulted = facade("create#GraphqlApiKey", [clientName: "default expiry"])
        assertEquals(null, defaulted.errors)
        long lifetime = (defaulted.expireDate as Timestamp).time - System.currentTimeMillis()
        assertTrue(lifetime > 89L * 86_400_000L && lifetime <= 90L * 86_400_000L, "blank = the maximum: ${lifetime}ms")
        assertEquals(null, facade("create#GraphqlApiKey", [clientName: "longest", expireDays: 90]).errors, "the maximum itself is allowed")
        [[clientName: "too long", expireDays: 91]: "at most 90 days", [clientName: "none", expireDays: 0]: "at least 1",
         [clientName: "   "]: "clientName is required", [clientName: "x" * 256]: "at most 255"].each { Map params, String refusal ->
            Map out = facade("create#GraphqlApiKey", params)
            assertTrue((out.errors as String ?: "").contains(refusal), "${params.clientName}: ${out.errors}")
            assertEquals(null, out.apiKey, "no key on a refusal")
        }
        Map live = facade("create#GraphqlApiKey", [clientName: "rotate bounds"])
        Map refused = facade("rotate#GraphqlApiKey", [apiKeyId: live.apiKeyId, expireDays: 91])
        assertTrue((refused.errors as String ?: "").contains("at most 90 days"), "rotate: ${refused.errors}")
        assertEquals(null, refused.apiKey)
        assertTrue(resolves(live.apiKey as String), "a refused rotation leaves the key alone")
    }

    @Test
    void aTenantMemberWhoIsNotAnAdminIsRefusedByEveryFacadeMethod() {
        Map minted = mint("facade guarded agent")
        signInAs("tkey.plain", TENANT)
        try {
            ["list#GraphqlApiKeys": [:], "create#GraphqlApiKey": [clientName: "self-served"],
             "rotate#GraphqlApiKey": [apiKeyId: minted.apiKeyId], "disable#GraphqlApiKey": [apiKeyId: minted.apiKeyId]].each { String service, Map params ->
                Map out = facade(service, params)
                assertTrue((out.errors as String ?: "").contains("requires tenant-admin"), "${service}: ${out.errors}")
                assertEquals(null, out.apiKey, "${service} returned a key")
                assertEquals(null, out.apiKeys, "${service} listed keys")
            }
        } finally {
            signInAs("tkey.admin", TENANT)
        }
        assertTrue(resolves(minted.apiKey as String), "the refused calls changed nothing")
    }

    @Test
    void anotherTenantsKeyReadsAsMissingThroughTheSettingsFacade() {
        signInAs("tkey.tadmin", OTHER_TENANT)
        try {
            Map foreign = facade("create#GraphqlApiKey", [clientName: "other tenant facade key"])
            assertEquals(null, foreign.errors)
            signInAs("tkey.tadmin", TENANT)
            assertFalse((facade("list#GraphqlApiKeys", [:]).apiKeys as List<Map>)*.apiKeyId.contains(foreign.apiKeyId), "not listed")
            String missing = facade("disable#GraphqlApiKey", [apiKeyId: "NO_SUCH_KEY"]).errors as String
            assertEquals(missing.replace("NO_SUCH_KEY", foreign.apiKeyId as String),
                    facade("disable#GraphqlApiKey", [apiKeyId: foreign.apiKeyId]).errors, "foreign = missing")
            Map rotated = facade("rotate#GraphqlApiKey", [apiKeyId: foreign.apiKeyId])
            assertTrue((rotated.errors as String ?: "").contains("was not found"))
            assertEquals(null, rotated.apiKey)
            assertTrue(resolves(foreign.apiKey as String), "the other tenant's key is untouched")
        } finally {
            signInAs("tkey.admin", TENANT)
        }
    }
}
