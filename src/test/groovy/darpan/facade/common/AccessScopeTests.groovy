package darpan.facade.common

import darpan.agent.AgentAccess
import darpan.common.DarpanEntityConstants
import darpan.facade.auth.CliAccess
import darpan.query.TenantQuerySupport
import darpan.reconciliation.support.FakeEntityFacade
import darpan.reconciliation.support.FakeTenantEc
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.moqui.context.ArtifactAuthorizationException

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-417: one access scope per request (design note docs/superpowers/specs/2026-11-29-dar-be-417-access-scope-design.md,
 * security review section 7). Reads answer from the scope; write gates (require*, *Live) re-read the database and only
 * ever narrow it (Aditi, 2026-11-29 17:21, D41). No Moqui: {@link FakeEntityFacade} answers the reads and counts them.
 */
class AccessScopeTests {
    private static final String UGM = "moqui.security.UserGroupMember"
    private static final String UGAM = "moqui.security.UserGroupAndMember"
    private static final String UG = "moqui.security.UserGroup"
    private static final String PERMISSION = DarpanEntityConstants.TENANT_USER_PERMISSION_GROUP_MEMBER
    private static final String TENANT_SETTING = DarpanEntityConstants.TENANT_SETTING
    private static final List<String> ACCESS_ENTITIES = [UGM, UGAM, UG, PERMISSION, TENANT_SETTING].asImmutable()
    private static final String EDITOR = TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID
    private static final String VIEW_ONLY = TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID
    private static final String TENANT_ADMIN = TenantAccessSupport.DARPAN_TENANT_ADMIN_GROUP_ID

    @AfterEach
    void forgetTenantOverrides() { TenantAccessSupport.resetForTests() }

    // ---- one scope per request ----

    @Test
    void everyReadGateAfterTheHookAnswersFromTheScope() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["GORJANA", "KREWE"], [KREWE: EDITOR], "KREWE")
        TenantAccessSupport.syncUserContext(ec)

        int before = reads(entity)
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        assertTrue(TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "KREWE"]))
        assertFalse(TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "GORJANA"]))
        assertTrue(TenantAccessSupport.canEditActiveTenantData(ec))
        assertTrue(TenantAccessSupport.canRunActiveTenantReconciliation(ec))
        assertFalse(TenantAccessSupport.isSuperAdmin(ec))
        assertFalse(TenantAccessSupport.isDarpanAdmin(ec))
        assertEquals(["GORJANA", "KREWE"], TenantAccessSupport.listAvailableTenants(ec)*.userGroupId)
        TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RULE_SET)
        assertEquals(before, reads(entity), "no access read after the hook built the scope")
    }

    @Test
    void aNestedTenantGetsItsOwnScopeAndTheOuterOneComesBackWithoutAReread() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["GORJANA", "KREWE"], [KREWE: EDITOR], "KREWE")

        TenantAccessSupport.withSystemTenant("SYS") {
            assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec), "a user tenant beats the system tenant (F4)")
            TenantAccessSupport.withRequestedTenant("GORJANA") {
                assertEquals("GORJANA", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
                assertFalse(TenantAccessSupport.canEditActiveTenantData(ec), "no role in GORJANA")
            }
            int before = reads(entity)
            assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
            assertTrue(TenantAccessSupport.canEditActiveTenantData(ec))
            assertEquals(before, reads(entity), "the outer scope is still held")
        }
    }

    @Test
    void aReadThatThrowsStoresNothingSoEveryGateThrowsAgain() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["KREWE"], [KREWE: EDITOR], "KREWE")
        entity.failOn(UGAM, new IllegalStateException("membership read failed"))

        assertThrows(IllegalStateException) { TenantAccessSupport.currentActiveTenantUserGroupId(ec) }
        assertThrows(IllegalStateException) { TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "KREWE"]) }
        assertThrows(IllegalStateException) { TenantAccessSupport.listAvailableTenants(ec) }

        entity.failOn(UGAM, null)
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec), "nothing was stored by the failed builds")
    }

    @Test
    void aNewExecutionContextCarriesNothing() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def first = member(entity, "EX_EDITOR", ["KREWE"], [KREWE: EDITOR], "KREWE")
        TenantAccessSupport.syncUserContext(first)

        def next = FakeTenantEc.ec("EX_EDITOR", "KREWE", entity)
        int before = reads(entity)
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(next))
        assertTrue(reads(entity) > before, "a new ec (a pooled thread's next request) builds its own scope")
    }

    @Test
    void anotherUserOnTheSameContextGetsItsOwnScope() {
        FakeEntityFacade entity = new FakeEntityFacade()
        entity.table(UGAM, [membership("EX_EDITOR", "KREWE"), membership("EX_OTHER", "GORJANA")])
        entity.table(UGM, [[userGroupId: "KREWE", userId: "EX_EDITOR"] as Map, [userGroupId: "GORJANA", userId: "EX_OTHER"] as Map])
        def ec = FakeTenantEc.ec("EX_EDITOR", null, entity)
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))

        // An anonymous UserInfo is reused at login (Moqui UserInfo.setInfo keeps its context): the userId tells them apart.
        ec.user.userId = "EX_OTHER"
        assertEquals("GORJANA", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
    }

    @Test
    void savingTheActiveTenantAndForgettingDropTheScope() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["GORJANA", "KREWE"], [KREWE: EDITOR], "KREWE")
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))

        assertTrue(TenantAccessSupport.saveActiveTenant(ec, "GORJANA"))
        assertEquals("GORJANA", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        assertEquals("GORJANA", ec.user.context.activeTenantUserGroupId)

        ec.user.preferences.put(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, "KREWE")
        assertEquals("GORJANA", TenantAccessSupport.currentActiveTenantUserGroupId(ec), "a preference written elsewhere waits for the next request")
        TenantAccessSupport.forgetAccessScope(ec)
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
    }

    // ---- R1: writes re-check live, and only narrow ----

    @Test
    void aMemberRemovedMidRequestKeepsReadingButCannotWrite() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["KREWE"], [KREWE: EDITOR], "KREWE")
        TenantAccessSupport.syncUserContext(ec)

        entity.table(UGAM, [])
        entity.table(UGM, [])
        entity.table(PERMISSION, [])

        assertTrue(TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "KREWE"]), "reads answer from the scope (Q1)")
        assertTrue(TenantAccessSupport.hasActiveTenantWriteAccess(ec), "the scope's own answer")
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec), "the scope's tenant, for reads")
        assertNull(TenantAccessSupport.currentActiveTenantUserGroupIdLive(ec), "no tenant to stamp a key or row with (review M1)")
        assertFalse(TenantAccessSupport.isTenantAdminLive(ec, null), "so create#ApiKey refuses, as it does with no tenant today")
        assertFalse(TenantAccessSupport.hasActiveTenantWriteAccessLive(ec))
        assertFalse(TenantAccessSupport.hasActiveTenantRunAccessLive(ec))
        assertFalse(TenantAccessSupport.requireActiveTenantWriteAccess(ec))
        assertFalse(TenantAccessSupport.requireActiveTenantRunAccess(ec))
        assertEquals([TenantAccessSupport.ACTIVE_TENANT_WRITE_REQUIRED_MESSAGE] * 2, ec.message.errors)

        ec.message.errors.clear()
        Map row = [:]
        TenantAccessSupport.assignTenantOwnershipOnCreate(row, ec)
        assertNull(row.companyUserGroupId, "no row is stamped with a tenant the caller no longer reaches")
        assertEquals(["An active tenant is required for tenant-scoped data."], ec.message.errors)
    }

    @Test
    void aTenantDisabledMidRequestRefusesWritesThoughItsRowsRemain() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["KREWE"], [KREWE: EDITOR], "KREWE")
        TenantAccessSupport.syncUserContext(ec)

        // deactivate#Tenant sets only TenantSetting.disabled; memberships and role rows stay.
        entity.table(TENANT_SETTING, [[companyUserGroupId: "KREWE", disabled: "Y"] as Map])

        assertFalse(TenantAccessSupport.requireActiveTenantWriteAccess(ec))
        assertEquals([TenantAccessSupport.ACTIVE_TENANT_WRITE_REQUIRED_MESSAGE], ec.message.errors)
    }

    @Test
    void aDarpanAdminWhoLosesTheFlagMidRequestCannotWrite() {
        FakeEntityFacade entity = darpanAdminTables(new FakeEntityFacade(), "EX_ADMIN", TenantAccessSupport.DARPAN_ADMIN_GROUP_ID)
        def ec = FakeTenantEc.ec("EX_ADMIN", "KREWE", entity)
        assertEquals("KREWE", TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        assertTrue(TenantAccessSupport.requireActiveTenantWriteAccess(ec))
        assertTrue(TenantAccessSupport.requireDarpanAdmin(ec))

        entity.table(UGM, [])

        assertTrue(TenantAccessSupport.isDarpanAdmin(ec), "reads answer from the scope")
        assertFalse(TenantAccessSupport.isDarpanAdminLive(ec))
        assertFalse(TenantAccessSupport.requireDarpanAdmin(ec))
        assertFalse(TenantAccessSupport.requireActiveTenantWriteAccess(ec), "not a member of KREWE, and no longer an admin")
    }

    @Test
    void aSuperAdminWhoLosesTheFlagMidRequestIsRefusedByTheSuperAdminGate() {
        FakeEntityFacade entity = darpanAdminTables(new FakeEntityFacade(), "EX_SUPER", TenantAccessSupport.DARPAN_SUPER_ADMIN_GROUP_ID)
        def ec = FakeTenantEc.ec("EX_SUPER", "KREWE", entity)
        assertTrue(TenantAccessSupport.isSuperAdmin(ec))

        entity.table(UGM, [])

        assertTrue(TenantAccessSupport.isSuperAdmin(ec))
        assertFalse(TenantAccessSupport.isSuperAdminLive(ec))
        assertFalse(TenantAccessSupport.requireSuperAdmin(ec))
    }

    @Test
    void aTenantAdminDemotedMidRequestIsRefusedByTheTenantAdminGate() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_TADMIN", ["KREWE"], [KREWE: TENANT_ADMIN], "KREWE")
        assertTrue(TenantAccessSupport.isTenantAdmin(ec, "KREWE"))

        entity.table(PERMISSION, [permission("EX_TADMIN", "KREWE", EDITOR)])

        assertTrue(TenantAccessSupport.isTenantAdmin(ec, "KREWE"), "reads answer from the scope")
        assertFalse(TenantAccessSupport.isTenantAdminLive(ec, "KREWE"))
        assertFalse(TenantAccessSupport.requireTenantAdmin(ec, "KREWE"))
        assertEquals([TenantAccessSupport.TENANT_ADMIN_REQUIRED_MESSAGE], ec.message.errors)
    }

    /** Review N1 (design 3.4): the admin write gates AND with the scope, so a promotion granted mid-request waits for the
     *  next request (a removal takes effect at once: the three tests above). */
    @Test
    void aPromotionGrantedMidRequestWaitsForTheNextRequest() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_RISER", ["KREWE"], [KREWE: EDITOR], "KREWE")
        assertFalse(TenantAccessSupport.isSuperAdmin(ec))
        assertFalse(TenantAccessSupport.isTenantAdmin(ec, "KREWE"))

        entity.table(UGM, [[userGroupId: "KREWE", userId: "EX_RISER"] as Map,
                           [userGroupId: TenantAccessSupport.ADMIN_USER_GROUP_ID, userId: "EX_RISER"] as Map])
        entity.table(PERMISSION, [permission("EX_RISER", "KREWE", TENANT_ADMIN)])

        assertFalse(TenantAccessSupport.isSuperAdminLive(ec), "the database says yes, the scope said no")
        assertFalse(TenantAccessSupport.isDarpanAdminLive(ec))
        assertFalse(TenantAccessSupport.isTenantAdminLive(ec, "KREWE"))
        assertFalse(TenantAccessSupport.requireSuperAdmin(ec))
        assertFalse(TenantAccessSupport.requireDarpanAdmin(ec))
        assertFalse(TenantAccessSupport.requireTenantAdmin(ec, "KREWE"))

        TenantAccessSupport.forgetAccessScope(ec)
        assertTrue(TenantAccessSupport.isSuperAdminLive(ec), "the next request's scope has it")
        assertTrue(TenantAccessSupport.isDarpanAdminLive(ec))
        assertTrue(TenantAccessSupport.isTenantAdminLive(ec, "KREWE"))
    }

    @Test
    void theWriteReCheckNeverWidensTheScope() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_VIEWER", ["KREWE"], [KREWE: VIEW_ONLY], "KREWE")
        TenantAccessSupport.syncUserContext(ec)

        entity.table(PERMISSION, [permission("EX_VIEWER", "KREWE", EDITOR)])

        assertFalse(TenantAccessSupport.requireActiveTenantWriteAccess(ec), "a role granted by another request waits for the next one")
        assertEquals([TenantAccessSupport.ACTIVE_TENANT_READ_ONLY_MESSAGE], ec.message.errors)
    }

    @Test
    void theWriteReCheckCostsOneReadForAnAdminAndTwoForATenantUser() {
        FakeEntityFacade userEntity = new FakeEntityFacade()
        def user = member(userEntity, "EX_EDITOR", ["KREWE"], [KREWE: EDITOR], "KREWE")
        TenantAccessSupport.syncUserContext(user)
        assertEquals(2, readsOf(userEntity) { assertTrue(TenantAccessSupport.requireActiveTenantWriteAccess(user)) },
                "one UserGroupMember read (admin ids and the tenant) and the permission rows")

        FakeEntityFacade adminEntity = darpanAdminTables(new FakeEntityFacade(), "EX_ADMIN", TenantAccessSupport.DARPAN_ADMIN_GROUP_ID)
        def admin = FakeTenantEc.ec("EX_ADMIN", "KREWE", adminEntity)
        TenantAccessSupport.syncUserContext(admin)
        assertEquals(1, readsOf(adminEntity) { assertTrue(TenantAccessSupport.requireActiveTenantWriteAccess(admin)) },
                "one UserGroupMember read; a Darpan admin's role comes from the flags")
    }

    /**
     * R1 (d) and (e), and review M2/N2: a write path decides on a live answer, never on the request's scope. Every component's
     * service/, src/main/, screen/, entity/ and root *.xml are scanned for the scope-served rights gates; only the read and display sites below may use
     * one. A new call, a write or not, fails here until it moves to require*, a *Live gate, or this list. canAccessTenantRecord
     * (a row gate) and the current* and list* reads are not rights gates: a write stamps the scope's tenant after a require* re-checked it.
     */
    @Test
    void writePathsDecideOnLiveAnswers() {
        Path components = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component")
        Map<String, Integer> readSites = [
                "darpan/service/facade/SettingsFacadeServices.xml#canEditActiveTenantData"                                         : 1, // withWebhookUrl, a display flag
                "darpan/src/main/groovy/darpan/facade/reconciliation/AutomationRowSupport.groovy#hasActiveTenantWriteAccess"       : 1, // row flags
                "darpan/src/main/groovy/darpan/facade/reconciliation/AutomationRowSupport.groovy#hasActiveTenantRunAccess"         : 1,
                "darpan/src/main/groovy/darpan/facade/common/SharedConfigGrantSupport.groovy#isTenantAdmin"                        : 2, // canManage on a read
                "darpan/src/main/groovy/darpan/audit/AuditRunUpdateSupport.groovy#isTenantAdmin"                                   : 1, // runEmail.canEdit
                // DAR-BE-451: an automation's runEmail.canEdit; set#AutomationRunEmail decides on isTenantAdminLive
                "darpan/src/main/groovy/darpan/reconciliation/notification/RunEmailSupport.groovy#isTenantAdmin"                   : 1,
                "darpan-agent/src/main/groovy/darpan/agent/AgentOrchestrator.groovy#canEditActiveTenantData"                       : 1, // status canApprove
                "database-darpan/src/main/groovy/darpan/database/facade/previewDatabaseQuery.groovy#canRunActiveTenantReconciliation"     : 1,
                "database-darpan/src/main/groovy/darpan/database/facade/validateDatabaseConnection.groovy#canRunActiveTenantReconciliation": 1,
        ]
        ["darpan", "darpan-agent", "moqui-gql", "database-darpan", "darpan-hotwax"].each { String c ->
            assertTrue(Files.isDirectory(components.resolve(c).resolve("src/main")) || Files.isDirectory(components.resolve(c).resolve("service")),
                    "${c} is scanned; a missing component would let the scan pass on nothing")
        }
        def rightsGate = ~/TenantAccessSupport\.((?:is|has|can)[A-Z][A-Za-z]*)\(/
        String self = "darpan/src/main/groovy/darpan/facade/common/TenantAccessSupport.groovy"
        Map<String, Integer> found = new TreeMap<>()
        Files.list(components).withCloseable { dirs ->
            dirs.filter { Files.isDirectory(it) }.forEach { Path component ->
                List<Path> tops = ["service", "src/main", "screen", "entity"].collect { component.resolve(it) }.findAll { Files.isDirectory(it) }
                Files.list(component).withCloseable { roots ->
                    roots.filter { Path it -> Files.isRegularFile(it) && it.toString().endsWith(".xml") }.forEach { Path it -> tops << it }
                }
                tops.each { Path top ->
                    Files.walk(top).withCloseable { files ->
                        files.filter { Path it -> Files.isRegularFile(it) && [".groovy", ".java", ".xml"].any { String ext -> it.toString().endsWith(ext) } }.forEach { Path f ->
                            String rel = components.relativize(f).toString().replace(File.separatorChar, '/' as char)
                            if (rel == self) return
                            new String(Files.readAllBytes(f), "UTF-8").findAll(rightsGate) { String all, String gate -> gate }
                                    .findAll { String gate -> !gate.endsWith("Live") && gate != "canAccessTenantRecord" }
                                    .each { String gate -> found.merge("${rel}#${gate}".toString(), 1, Integer::sum) }
                        }
                    }
                }
            }
        }
        assertEquals(new TreeMap<>(readSites), found, "a rights gate outside the read sites: move a write to require* or *Live")
    }

    // ---- R2: no user under a system tenant ----

    @Test
    void noUserUnderASystemTenantGetsThatTenantAndNoRights() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = FakeTenantEc.ec(null, null, entity)

        TenantAccessSupport.withSystemTenant("SYS") {
            int before = reads(entity)
            assertEquals("SYS", TenantAccessSupport.currentActiveTenantUserGroupId(ec), "scheduled runs and pulses scope to it")
            assertTrue(TenantAccessSupport.canAccessTenantRecord(ec, [companyUserGroupId: "SYS"]))
            assertFalse(TenantAccessSupport.canEditActiveTenantData(ec))
            assertFalse(TenantAccessSupport.canRunActiveTenantReconciliation(ec))
            assertEquals(before, reads(entity), "no user, nothing to read")
            assertFalse(TenantAccessSupport.requireActiveTenantWriteAccess(ec))
            assertEquals([TenantAccessSupport.ACTIVE_TENANT_READ_ONLY_MESSAGE], ec.message.errors, "as today")
        }
        assertNull(TenantAccessSupport.currentActiveTenantUserGroupId(ec))
    }

    // ---- R3: deep immutability ----

    @Test
    void whatAGateHandsOutCannotChangeTheScope() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["GORJANA", "KREWE"], [KREWE: EDITOR], "KREWE")

        List<Map<String, Object>> tenants = TenantAccessSupport.listAvailableTenants(ec)
        assertThrows(UnsupportedOperationException) { tenants.add([userGroupId: "EVIL", label: "Evil"]) }
        assertThrows(UnsupportedOperationException) { tenants[0].put("userGroupId", "EVIL") }

        Map<String, Object> published = TenantAccessSupport.buildAccessScope(ec)
        published.availableTenants << [userGroupId: "EVIL", label: "Evil"]
        published.availableTenants[0].userGroupId = "EVIL2"
        assertEquals(["GORJANA", "KREWE"], TenantAccessSupport.buildAccessScope(ec).availableTenants*.userGroupId,
                "a caller's copy is its own")
        assertFalse(TenantAccessSupport.withRequestedTenant("EVIL") {
            try { TenantAccessSupport.currentActiveTenantUserGroupId(ec); true } catch (ArtifactAuthorizationException ignored) { false }
        })
    }

    // ---- R6, R7, R8, R10 ----

    @Test
    void withCallerTenantChecksTheDatabaseEvenWithAScopeInHand() {
        FakeEntityFacade entity = new FakeEntityFacade()
        def ec = member(entity, "EX_EDITOR", ["KREWE"], [KREWE: EDITOR], "KREWE")
        TenantAccessSupport.syncUserContext(ec)
        entity.table(UGAM, [])

        assertThrows(ArtifactAuthorizationException) { TenantAccessSupport.withCallerTenant(ec, "KREWE") { "ran" } }
    }

    @Test
    void theScopeKeyIsPlainStrings() {
        String part = "KRE"
        List<String> fromGString = AccessScope.key("U", "${part}WE", null, "SYS")
        List<String> fromString = AccessScope.key("U", "KREWE", null, "SYS")
        assertEquals(fromString, fromGString)
        assertEquals(fromString.hashCode(), fromGString.hashCode())
        assertTrue(fromGString.every { it == null || it instanceof String })
        assertFalse(AccessScope.key("U", null, "KREWE", null) == AccessScope.key("U", "KREWE", null, null), "position matters")
    }

    @Test
    void theDisabledTenantListFailsClosedWhenItCannotBeRead() {
        FakeEntityFacade entity = new FakeEntityFacade()
        FakeTenantEc.tenantTables(entity, "EX_EDITOR", ["KREWE"])
        def noTenantSetting = new Expando(find: { String name -> name == TENANT_SETTING ? null : entity.find(name) })
        def ec = FakeTenantEc.ec("EX_EDITOR", "KREWE", entity, [entity: noTenantSetting])
        assertThrows(IllegalStateException) { TenantAccessSupport.currentActiveTenantUserGroupId(ec) }

        def noTenants = FakeTenantEc.ec("EX_NOBODY", null, new FakeEntityFacade(), [:])
        noTenants.entity = new Expando(find: { String name -> name == TENANT_SETTING ? null : new FakeEntityFacade().find(name) })
        assertNull(TenantAccessSupport.currentActiveTenantUserGroupId(noTenants), "nothing to filter, nothing read")
    }

    @Test
    void theMemoIsSynchronized() {
        List<Method> open = AccessScope.Memo.declaredMethods.findAll {
            !it.synthetic && !Modifier.isPrivate(it.modifiers) && !Modifier.isStatic(it.modifiers) && !it.name.contains('$') &&
                    !(it.name in ["getMetaClass", "setMetaClass", "invokeMethod", "getProperty", "setProperty"]) &&
                    !Modifier.isSynchronized(it.modifiers)
        }
        assertEquals([], open*.name)
    }

    @Test
    void theMemoKeepsTheMostRecentlyUsedScopesOnly() {
        AccessScope.Memo memo = new AccessScope.Memo()
        AccessScope.UserAccess user = AccessScope.UserAccess.anonymous()
        List<List<String>> keys = (1..AccessScope.MAX_TENANT_SCOPES + 1).collect { AccessScope.key("U", "T${it}", null, null) }
        keys.take(AccessScope.MAX_TENANT_SCOPES).each { memo.putScope(it, new AccessScope.TenantScope(user, null, null, null)) }
        assertNotNull(memo.scope(keys[0]), "reading the oldest makes it the newest")
        memo.putScope(keys.last(), new AccessScope.TenantScope(user, null, null, null))
        assertNotNull(memo.scope(keys[0]))
        assertNull(memo.scope(keys[1]), "the least recently used goes")
        assertTrue(keys.drop(2).every { memo.scope(it) != null })
    }

    // ---- one admin-flag source ----

    @Test
    void everyAdminFlagComesFromOneRead() {
        [TenantAccessSupport.ADMIN_USER_GROUP_ID, TenantAccessSupport.DARPAN_SUPER_ADMIN_GROUP_ID,
         TenantAccessSupport.DARPAN_ADMIN_GROUP_ID, TENANT_ADMIN, null].each { String groupId ->
            FakeEntityFacade entity = new FakeEntityFacade()
            entity.table(UGM, groupId ? [[userGroupId: groupId, userId: "EX_U"] as Map] : [])
            def ec = FakeTenantEc.ec("EX_U", null, entity)

            Map<String, Boolean> flags = readsAndValue(entity) { TenantAccessSupport.adminFlagsFor(ec, "EX_U") }
            boolean darpanAdmin = groupId in TenantAccessSupport.DARPAN_ADMIN_GROUP_IDS
            assertEquals(darpanAdmin, flags.darpanAdmin, "darpanAdmin for ${groupId}")
            assertEquals(groupId in TenantAccessSupport.SUPER_ADMIN_GROUP_IDS, flags.superAdmin, "superAdmin for ${groupId}")
            assertEquals(1, flags.reads, "one UserGroupMember read for ${groupId}")
            assertEquals(darpanAdmin, CliAccess.isDarpanAdmin(ec, "EX_U"), "CliAccess for ${groupId}")
            assertEquals(darpanAdmin, AgentAccess.isDarpanAdminUser(ec, "EX_U"), "AgentAccess for ${groupId}")
            assertEquals(darpanAdmin, TenantAccessSupport.isDarpanAdminLive(ec), "the caller's live flag for ${groupId}")
        }
    }

    /** OC-417b (Aditi, 2026-11-29): every Darpan admin group passes the schedule owner check, Moqui ADMIN included, the
     *  same set isTenantAdmin lets save a schedule. Anyone else must still be the tenant's member and admin. */
    @Test
    void aScheduleOwnerWhoIsADarpanAdminPassesTheOwnerCheck() {
        TenantAccessSupport.DARPAN_ADMIN_GROUP_IDS.each { String groupId ->
            FakeEntityFacade entity = new FakeEntityFacade()
            entity.table(UGM, [[userGroupId: groupId, userId: "EX_OWNER"] as Map])
            assertNull(TenantQuerySupport.ownerProblem(FakeTenantEc.ec("EX_OWNER", null, entity), "EX_OWNER", "KREWE"), groupId)
        }
        FakeEntityFacade nobody = new FakeEntityFacade()
        nobody.table(UGM, [[userGroupId: "ALL_USERS", userId: "EX_OWNER"] as Map])
        assertEquals("The owner is no longer a member of KREWE.",
                TenantQuerySupport.ownerProblem(FakeTenantEc.ec("EX_OWNER", null, nobody), "EX_OWNER", "KREWE"))
    }

    // ---- fixtures ----

    /** A user who belongs to {@code tenants}, holds {@code roles} (tenant: permission group) and prefers {@code active}. */
    private static def member(FakeEntityFacade entity, String userId, List<String> tenants, Map<String, String> roles, String active) {
        entity.table(UGAM, tenants.collect { membership(userId, it) })
        entity.table(UGM, tenants.collect { [userGroupId: it, userId: userId] as Map })
        entity.table(PERMISSION, roles.collect { String tenant, String role -> permission(userId, tenant, role) })
        return FakeTenantEc.ec(userId, active, entity)
    }

    private static Map membership(String userId, String tenant) {
        return [userGroupId: tenant, userId: userId, description: tenant, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID] as Map
    }

    private static Map permission(String userId, String tenant, String role) {
        return [tenantUserGroupId: tenant, userId: userId, permissionUserGroupId: role] as Map
    }

    /** A Darpan admin (by {@code groupId}) who belongs to no tenant; GORJANA and KREWE exist. */
    private static FakeEntityFacade darpanAdminTables(FakeEntityFacade entity, String userId, String groupId) {
        entity.table(UGM, [[userGroupId: groupId, userId: userId] as Map])
        entity.table(UGAM, [])
        entity.table(UG, ["GORJANA", "KREWE"].collect { String t ->
            [userGroupId: t, description: t, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID] as Map
        })
        return entity
    }

    /** Database reads on the access entities so far; the cached disabled-tenant list is a memory hit, not counted. */
    private static int reads(FakeEntityFacade entity) {
        return ACCESS_ENTITIES.sum { String e ->
            entity.issuedFor(e).count { e != TENANT_SETTING || it.cacheUsed != true }
        } as int
    }

    private static int readsOf(FakeEntityFacade entity, Closure work) {
        int before = reads(entity)
        work.call()
        return reads(entity) - before
    }

    private static Map<String, Object> readsAndValue(FakeEntityFacade entity, Closure work) {
        int before = reads(entity)
        def value = work.call()
        return [darpanAdmin: value?.darpanAdmin == true, superAdmin: value?.superAdmin == true, reads: reads(entity) - before]
    }
}
