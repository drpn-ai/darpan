package darpan.facade.settings

import darpan.reconciliation.support.SharedMoqui
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class TenantChatSpaceFacadeSmokeTests {
    private static final String TENANT_ID = "KREWE"
    static final String WEBHOOK = "https://chat.googleapis.com/v1/spaces/AAAA1234ZZZZ/messages?key=k&token=t"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "tenant-chat-space-facade-smoke")
        // ReconciliationAutomation.inputModeEnumId FKs to moqui.basic.Enumeration; pull the seeded
        // AutomationInputMode enums (same convention as AutomationFacadeSmokeTests).
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void resetTenantScope() {
        // seedCompanyScope logs in as the KREWE-tenant test user, seeds the KREWE UserGroup with
        // editor permission, sets it as the active tenant, and clears any prior message state.
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
    }

    @Test
    void saveListDeleteLifecycle() {
        def save = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [spaceName: "Finance space", webhookUrl: WEBHOOK, isActive: true])
        assertTrue(save.ok as boolean)
        String chatSpaceId = save.chatSpace.chatSpaceId
        assertEquals("Finance space", save.chatSpace.spaceName)
        assertTrue(save.chatSpace.webhookConfigured as boolean)
        // Inverted 2026-08-14: masking removed, so save echoes the webhook URL back verbatim.
        assertEquals(WEBHOOK, save.chatSpace.webhookUrl as String)

        def dup = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [spaceName: "finance SPACE", webhookUrl: WEBHOOK])
        assertFalse(dup.ok as boolean)   // case-insensitive per-tenant name uniqueness

        // ServiceCallSyncImpl.ignorePreviousError defaults to false, so a prior-call error blocks the
        // next service invocation outright unless cleared (same convention as
        // AutomationFacadeSmokeTests, which clears errors after every intentionally-failed call).
        ec.message.clearErrors()

        def list = callFacade("facade.SettingsFacadeServices.list#TenantChatSpaces", [:])
        assertTrue(list.chatSpaces.any { it.chatSpaceId == chatSpaceId && it.inUse == false })

        def del = callFacade("facade.SettingsFacadeServices.delete#TenantChatSpace", [chatSpaceId: chatSpaceId])
        assertTrue(del.ok as boolean)
        def listAfter = callFacade("facade.SettingsFacadeServices.list#TenantChatSpaces", [:])
        assertFalse(listAfter.chatSpaces.any { it.chatSpaceId == chatSpaceId })
    }

    @Test
    void deleteBlockedWhenReferencedByAutomation() {
        def save = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [spaceName: "Ops space", webhookUrl: WEBHOOK, isActive: true])
        assertTrue(save.ok as boolean)
        String chatSpaceId = save.chatSpace.chatSpaceId

        // FK prerequisite: ReconciliationAutomation.chatSpaceId -> TenantChatSpace (RECAUT_CHAT_SPACE).
        // Minimal not-null fields: automationName, companyUserGroupId, inputModeEnumId, savedRunId.
        ec.service.sync()
                .name("create#darpan.reconciliation.ReconciliationAutomation")
                .parameters([
                        automationName    : "T",
                        companyUserGroupId: TENANT_ID,
                        inputModeEnumId   : "AUT_IN_API_RANGE",
                        savedRunId        : "RS_TEST",
                        chatSpaceId       : chatSpaceId,
                ])
                .disableAuthz()
                .call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())

        def del = callFacade("facade.SettingsFacadeServices.delete#TenantChatSpace", [chatSpaceId: chatSpaceId])
        assertFalse(del.ok as boolean)
        assertTrue((del.errors ?: []).join(" ").contains("in use"))

        def row = ec.entity.find("darpan.reconciliation.TenantChatSpace")
                .condition("chatSpaceId", chatSpaceId)
                .disableAuthz()
                .useCache(false)
                .one()
        assertNotNull(row)

        // The blocked delete above is an intentional error-producing call; ServiceCallSyncImpl
        // refuses to run a new top-level service while a prior error is still set
        // (ignorePreviousError defaults to false), so clear it before the next call.
        ec.message.clearErrors()

        def resave = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [chatSpaceId: chatSpaceId, spaceName: "Ops space renamed", webhookUrl: WEBHOOK, isActive: true])
        assertTrue(resave.ok as boolean)
        assertTrue(resave.chatSpace.inUse as boolean)
    }

    // clear#UndecryptableChatSpaceWebhooks exists for the 2026-08-14 removal of encrypt="true": rows
    // written while the field was encrypted now read back as ciphertext, and deliverGoogleChat feeds
    // the value straight into URI.create(). A ciphertext-shaped value is simulated here by writing a
    // non-URL directly to the entity, bypassing save#TenantChatSpace's validation.
    @Test
    void clearUndecryptableWebhooksNullsUnreadableValuesAndKeepsValidOnes() {
        def good = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [spaceName: "Readable space", webhookUrl: WEBHOOK, isActive: true])
        assertTrue(good.ok as boolean)
        String goodId = good.chatSpace.chatSpaceId

        String badId = "CIPHERTEXT_SPACE"
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.TenantChatSpace",
                [chatSpaceId: badId, companyUserGroupId: TENANT_ID, spaceName: "Ciphertext space",
                 googleChatWebhookUrl: "j8Fq1nZk3xQ==ciphertext-not-a-url", isActive: "Y"])

        def result = callFacade("reconciliation.ReconciliationNotificationServices.clear#UndecryptableChatSpaceWebhooks", [:])
        assertEquals(1, result.clearedSpaceCount as Integer)
        assertEquals(1, result.keptSpaceCount as Integer)

        assertNull(ec.entity.find("darpan.reconciliation.TenantChatSpace")
                .condition("chatSpaceId", badId).disableAuthz().useCache(false).one().get("googleChatWebhookUrl"))
        def goodRow = ec.entity.find("darpan.reconciliation.TenantChatSpace")
                .condition("chatSpaceId", goodId).disableAuthz().useCache(false).one()
        assertEquals(WEBHOOK, goodRow.get("webhookUrl"))
        assertNull(goodRow.get("googleChatWebhookUrl"), "DAR-BE-479: a save keeps no second copy in the old column")

        // Idempotent: the cleared row no longer has a value, so a second pass clears nothing.
        def again = callFacade("reconciliation.ReconciliationNotificationServices.clear#UndecryptableChatSpaceWebhooks", [:])
        assertEquals(0, again.clearedSpaceCount as Integer)
        assertEquals(1, again.keptSpaceCount as Integer)
    }

    /**
     * The provider decides which credential a space carries and which address shape is valid for it,
     * so changing it on an existing row is a different destination wearing the same id. Hiding the
     * card in the UI is not the guard — this service is reachable over RPC, so the refusal lives here.
     */
    @Test
    void refusesAProviderChangeOnAnExistingSpace() {
        def created = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [spaceName: "Provider locked", webhookUrl: WEBHOOK, chatProviderEnumId: "CHAT_PROV_GOOGLE"])
        assertTrue(created.ok as boolean)
        String chatSpaceId = created.chatSpace.chatSpaceId

        def switched = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [chatSpaceId: chatSpaceId, spaceName: "Provider locked",
                 chatProviderEnumId: "CHAT_PROV_SLACK",
                 webhookUrl: "https://hooks.slack.com/services/T00000000/B00000000/placeholderplaceholder"])
        assertFalse(switched.ok as boolean)

        // The row must be untouched, not merely un-acknowledged: a refusal that still wrote would
        // leave a Slack-labelled space holding a chat.googleapis.com URL.
        // Asserted on the RESOLVED provider, not the stored column. resolvePersistableProvider writes
        // null when the provider catalog is absent (as it is here) to avoid the TCSPACE_PROVIDER FK,
        // and null reads back as Google Chat — so the raw column would make this test pass or fail on
        // whether seed data happened to be loaded rather than on the behaviour under test.
        def after = ec.entity.find("darpan.reconciliation.TenantChatSpace")
                .condition("chatSpaceId", chatSpaceId).disableAuthz().useCache(false).one()
        assertEquals("CHAT_PROV_GOOGLE",
                darpan.reconciliation.notification.TenantNotificationSupport
                        .resolveChatProvider(after.chatProviderEnumId))
        assertEquals(WEBHOOK, after.webhookUrl as String)
    }

    /** Re-sending the provider a space already has is an ordinary edit, not a change. */
    @Test
    void allowsAnEditThatRepeatsTheExistingProvider() {
        def created = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [spaceName: "Provider repeated", webhookUrl: WEBHOOK, chatProviderEnumId: "CHAT_PROV_GOOGLE"])
        assertTrue(created.ok as boolean)

        String movedWebhook = "https://chat.googleapis.com/v1/spaces/MOVED5678/messages?key=k2&token=t2"
        def edited = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                [chatSpaceId: created.chatSpace.chatSpaceId, spaceName: "Provider repeated",
                 chatProviderEnumId: "CHAT_PROV_GOOGLE", webhookUrl: movedWebhook])
        assertTrue(edited.ok as boolean)
        assertEquals(movedWebhook, edited.chatSpace.webhookUrl as String)
    }

    // OC122 (security): a webhook URL lets anyone post into the client's room, so list#TenantChatSpaces gives it only to
    // those who may edit a space (save#TenantChatSpace's edit access). A viewer or a User still sees that it is set.
    @Test
    void onlyEditAccessReadsAChatSpacesWebhookUrl() {
        def save = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [spaceName: "Webhook gate", webhookUrl: WEBHOOK, isActive: true])
        assertTrue(save.ok as boolean)
        String chatSpaceId = save.chatSpace.chatSpaceId
        try {
            assertEquals(WEBHOOK, listedSpace(chatSpaceId).webhookUrl as String, "an editor reads the URL")
            ["DARPAN_COMPANY_VIEW_ONLY", "DARPAN_TENANT_USER"].each { String role ->
                actAs(role)
                Map row = listedSpace(chatSpaceId)
                assertNull(row.webhookUrl, "${role} must not receive the webhook URL")
                assertTrue(row.webhookConfigured as boolean, "${role} still sees that the space is set up")
            }
        } finally {
            actAs("DARPAN_COMPANY_EDITOR")
            callFacade("facade.SettingsFacadeServices.delete#TenantChatSpace", [chatSpaceId: chatSpaceId])
        }
    }

    // OC122 follow-up (Session 010 re-verify): a refused save builds no chat space into its result, so a viewer who names an
    // existing space never gets its webhook URL back (today only the JSON-RPC dispatcher dropping an errored result hid it).
    @Test
    void aRefusedSaveReturnsNoChatSpace() {
        def save = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [spaceName: "Refusal gate", webhookUrl: WEBHOOK, isActive: true])
        assertTrue(save.ok as boolean)
        String chatSpaceId = save.chatSpace.chatSpaceId
        try {
            actAs("DARPAN_COMPANY_VIEW_ONLY")
            def refused = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace", [chatSpaceId: chatSpaceId, spaceName: "Refusal gate"])
            assertFalse(refused.ok as boolean, "a viewer may not edit a space")
            assertNull(refused.chatSpace, "a refused save returns no chat space, so no webhook URL")
        } finally {
            ec.message.clearErrors()
            actAs("DARPAN_COMPANY_EDITOR")
            callFacade("facade.SettingsFacadeServices.delete#TenantChatSpace", [chatSpaceId: chatSpaceId])
        }
    }

    // DRP-160: switching a space off only stops posting, so it needs no webhook. A space whose webhook went missing (or no
    // longer decrypts, which reads back as text that is not a URL) was stuck on. Its stored webhook is left as it was, and
    // switching it on again still needs a valid one.
    @Test
    void aSpaceWithoutAUsableWebhookCanBeSwitchedOffButNotBackOn() {
        String noneId = "NO_WEBHOOK_SPACE"
        String unreadableId = "UNREADABLE_WEBHOOK_SPACE"
        String unreadable = "j8Fq1nZk3xQ==ciphertext-not-a-url"
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.TenantChatSpace",
                [chatSpaceId: noneId, companyUserGroupId: TENANT_ID, spaceName: "No webhook space", isActive: "Y"])
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.reconciliation.TenantChatSpace",
                [chatSpaceId: unreadableId, companyUserGroupId: TENANT_ID, spaceName: "Unreadable webhook space",
                 googleChatWebhookUrl: unreadable, isActive: "Y"])
        try {
            def off = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                    [chatSpaceId: noneId, spaceName: "No webhook space", isActive: false])
            assertTrue(off.ok as boolean, String.valueOf(ec.message.errors))
            def offUnreadable = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                    [chatSpaceId: unreadableId, spaceName: "Unreadable webhook space", isActive: false])
            assertTrue(offUnreadable.ok as boolean, String.valueOf(ec.message.errors))

            def none = ec.entity.find("darpan.reconciliation.TenantChatSpace").condition("chatSpaceId", noneId).disableAuthz().useCache(false).one()
            assertEquals("N", none.getString("isActive"))
            def kept = ec.entity.find("darpan.reconciliation.TenantChatSpace").condition("chatSpaceId", unreadableId).disableAuthz().useCache(false).one()
            assertEquals("N", kept.getString("isActive"))
            // DAR-BE-479: nothing reads the old column, so any save (switching off too) blanks it rather than keep it at rest.
            assertNull(kept.getString("googleChatWebhookUrl"), "switching off blanks the old column")
            assertNull(kept.get("webhookUrl"), "and does not copy it into the new column")

            def backOn = callFacade("facade.SettingsFacadeServices.save#TenantChatSpace",
                    [chatSpaceId: noneId, spaceName: "No webhook space", isActive: true])
            assertFalse(backOn.ok as boolean, "switching on still needs a webhook")
            assertTrue(ec.message.errors.any { it.contains("Webhook URL is required") }, String.valueOf(ec.message.errors))
        } finally {
            ec.message.clearErrors()
            [noneId, unreadableId].each { callFacade("facade.SettingsFacadeServices.delete#TenantChatSpace", [chatSpaceId: it]) }
            ec.message.clearErrors()
        }
    }

    private Map listedSpace(String chatSpaceId) {
        def list = callFacade("facade.SettingsFacadeServices.list#TenantChatSpaces", [:])
        assertTrue(list.ok as boolean)
        return (Map) list.chatSpaces.find { it.chatSpaceId == chatSpaceId }
    }

    /** The KREWE test user (seedCompanyScope) holds exactly this tenant role. */
    private void actAs(String roleId) {
        ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: roleId, groupTypeEnumId: "UgtDarpanPermission"])
                .createOrUpdate()
        ec.entity.find("darpan.auth.TenantUserPermissionGroupMember").condition("tenantUserGroupId", "KREWE")
                .condition("userId", "TEST_CUSTOMER_USER").disableAuthz().deleteAll()
        ec.entity.makeValue("darpan.auth.TenantUserPermissionGroupMember").setAll([tenantUserGroupId: "KREWE",
                userId: "TEST_CUSTOMER_USER", permissionUserGroupId: roleId,
                fromDate: java.sql.Timestamp.valueOf("2026-04-21 00:00:00")]).create()
    }

    private Map<String, Object> callFacade(String serviceName, Map<String, Object> parameters) {
        return (Map<String, Object>) ec.service.sync()
                .name(serviceName)
                .parameters(parameters)
                .disableAuthz()
                .call()
    }
}
