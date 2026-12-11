package darpan.reconciliation.notification

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Connection

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue
import darpan.reconciliation.support.SharedMoqui

/**
 * CHAT_WEBHOOK_URLS (reconciliation.ReconciliationNotificationServices.migrate#ChatSpaceWebhookUrls) through Moqui. DAR-BE-479
 * removed TenantChatSpace.googleChatWebhookUrl from the model, so the service reads the old column by SQL on its own
 * connection (LegacyChatWebhookCopy, unit-tested in LegacyChatWebhookCopyTests): this proves the wiring on a database that
 * still has the column (an instance that skipped releases) and on one that never had it.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChatSpaceWebhookMigrationSmokeTests {
    private static final String TENANT_ID = "TEN_MIG"
    private static final String MIGRATE_SERVICE =
            "reconciliation.ReconciliationNotificationServices.migrate#ChatSpaceWebhookUrls"
    private static final String LEGACY_URL =
            "https://chat.googleapis.com/v1/spaces/LEGACY/messages?key=k&token=t"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "chat-space-webhook-migration-smoke")
        // TenantChatSpace.chatProviderEnumId FKs moqui.basic.Enumeration (TCSPACE_PROVIDER): the copy stamps CHAT_PROV_GOOGLE.
        ec.artifactExecution.disableAuthz()
        ec.entity.makeValue("moqui.basic.EnumerationType")
                .setAll([enumTypeId: "DarpanChatProvider", description: "Chat providers"]).createOrUpdate()
        ec.entity.makeValue("moqui.basic.Enumeration")
                .setAll([enumId: "CHAT_PROV_GOOGLE", enumTypeId: "DarpanChatProvider", description: "Google Chat"]).createOrUpdate()
        ec.entity.makeValue("moqui.security.UserGroup")
                .setAll([userGroupId: TENANT_ID, description: "Migration tenant"]).createOrUpdate()
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @Test
    void theOldFieldIsGoneFromTheModel() {
        assertFalse(ec.entity.getEntityDefinition("darpan.reconciliation.TenantChatSpace").isField("googleChatWebhookUrl"))
    }

    @Test
    void onADatabaseThatStillHasTheColumnTheServiceCopiesAnOldOnlyWebhook() {
        String id = "MIG_OLD_ONLY"
        withConnection { Connection c -> sql(c, "ALTER TABLE TENANT_CHAT_SPACE ADD COLUMN GOOGLE_CHAT_WEBHOOK_URL VARCHAR(4000)") }
        try {
            ec.entity.makeValue("darpan.reconciliation.TenantChatSpace")
                    .setAll([chatSpaceId: id, companyUserGroupId: TENANT_ID, spaceName: "Pre-Slack space", isActive: "Y"]).create()
            withConnection { Connection c ->
                c.prepareStatement("UPDATE TENANT_CHAT_SPACE SET GOOGLE_CHAT_WEBHOOK_URL = ? WHERE CHAT_SPACE_ID = ?").withCloseable { ps ->
                    ps.setString(1, LEGACY_URL); ps.setString(2, id); ps.executeUpdate()
                }
            }

            Map dry = (Map) ec.service.sync().name(MIGRATE_SERVICE).parameters([dryRun: true]).call()
            assertFalse(ec.message.hasError(), ec.message.errors?.toString())
            assertEquals(true, dry.ok)
            assertEquals(1, dry.migratedSpaceCount as Integer)
            String words = (dry.messages as List).join(" ")
            assertTrue(words.contains("Would copy") && words.contains(TENANT_ID + " 1"), words)
            assertFalse(words.contains("https://"), "a URL never reaches the ledger: " + words)
            assertNull(find(id).webhookUrl, "a dry run writes nothing")

            Map real = (Map) ec.service.sync().name(MIGRATE_SERVICE).parameters([:]).call()
            assertFalse(ec.message.hasError(), ec.message.errors?.toString())
            assertEquals(1, real.migratedSpaceCount as Integer)
            assertEquals(LEGACY_URL, find(id).webhookUrl, "read back through the entity facade")
            assertEquals("CHAT_PROV_GOOGLE", find(id).chatProviderEnumId)
            assertEquals(0, ((Map) ec.service.sync().name(MIGRATE_SERVICE).parameters([:]).call()).migratedSpaceCount as Integer,
                    "a second run changes nothing")
        } finally {
            find(id)?.delete()
            withConnection { Connection c -> sql(c, "ALTER TABLE TENANT_CHAT_SPACE DROP COLUMN IF EXISTS GOOGLE_CHAT_WEBHOOK_URL") }
            ec.message.clearErrors()
        }
    }

    @Test
    void onADatabaseWithoutTheColumnTheServiceHasNothingToDo() {
        Map out = (Map) ec.service.sync().name(MIGRATE_SERVICE).parameters([:]).call()
        assertFalse(ec.message.hasError(), ec.message.errors?.toString())
        assertEquals(true, out.ok)
        assertEquals(0, out.migratedSpaceCount as Integer)
        assertTrue((out.messages as List).join(" ").contains("no old webhook column"), out.messages as String)
    }

    @Test
    void theCopyShipsDisabledBeforeTheColumnDropAndTheBlankIsGone() {
        String seed = new File(ReconciliationSmokeTestSupport.resolveBackendRoot().toFile(),
                "runtime/component/darpan/data/MigrationRegistrySeedData.xml").text
        String row = registryRow(seed, "CHAT_WEBHOOK_URLS")
        assertTrue(row.contains('serviceName="' + MIGRATE_SERVICE + '"'), row)
        assertTrue(row.contains('enabled="N"') && row.contains('supportsDryRun="Y"'), row)
        // A sweep in sequence copies the webhooks before ORPHAN_SCHEMA_DROPS drops the old column with whatever copies it holds.
        assertTrue(sequenceOf(row) < sequenceOf(registryRow(seed, "ORPHAN_SCHEMA_DROPS")), row)
        // The column drop removes the clear-text copies, so the blank (never released) went with the field.
        assertFalse(seed.contains("CHAT_WEBHOOK_OLD_COLUMN_BLANK"))
        assertFalse(ec.service.isServiceDefined("reconciliation.ReconciliationNotificationServices.blank#OldChatSpaceWebhookColumn"))
    }

    private static String registryRow(String seed, String migrationId) {
        int at = seed.indexOf('migrationId="' + migrationId + '"')
        assertTrue(at >= 0, "the registry row ${migrationId} exists")
        return seed.substring(at, seed.indexOf('/>', at))
    }

    private static int sequenceOf(String row) {
        return (row =~ /sequenceNum="(\d+)"/)[0][1] as int
    }

    private Map find(String chatSpaceId) {
        return ec.entity.find("darpan.reconciliation.TenantChatSpace").condition("chatSpaceId", chatSpaceId)
                .disableAuthz().useCache(false).one()
    }

    private static void sql(Connection c, String statement) { c.createStatement().withCloseable { it.execute(statement) } }

    /** A connection outside any transaction (DDL). */
    private void withConnection(Closure work) {
        boolean suspended = ec.transaction.isTransactionInPlace() ? ec.transaction.suspend() : false
        try {
            Connection c = ec.entity.getConnection(ec.entity.getEntityGroupName("darpan.reconciliation.TenantChatSpace"))
            try { work.call(c) } finally { c.close() }
        } finally {
            if (suspended) ec.transaction.resume()
        }
    }
}
