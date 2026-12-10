package darpan.migration

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-461: RETIRED_WELCOME_BLOCKS deletes the three tenant welcome copy blocks the B3 layout stopped reading (signin.with,
 * signin.without, password), which a seed load leaves behind and the admin Emails page would keep listing. An unedited one
 * goes; one an admin edited is kept and named (its words are someone's, so a person resets it first, then runs it again).
 * Every other block, of the welcome or any email, stays. The dry run deletes nothing; a second run deletes nothing more.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class RetiredWelcomeBlocksSmokeTests {
    private static final String SERVICE = "migration.MigrationServices.migrate#RetiredWelcomeBlocks"
    private static final String BLOCK = "darpan.email.EmailCopyBlock"
    private static final String WELCOME = "DARPAN_TENANT_WELCOME"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "retired-welcome-blocks")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/EmailCopySeedData.xml")
    }

    @AfterAll
    void teardown() {
        ec?.destroy()
    }

    @Test
    void deletesTheUneditedRetiredBlocksKeepsAnEditedOneAndEveryLiveBlock() {
        asSystem(ec) {
            upsert(ec, BLOCK, [emailTemplateId: WELCOME, blockId: "signin.with", defaultText: "Sign in at \${appBaseUrl}.", copyText: null])
            upsert(ec, BLOCK, [emailTemplateId: WELCOME, blockId: "signin.without", defaultText: "Sign in to Darpan.", copyText: null])
            upsert(ec, BLOCK, [emailTemplateId: WELCOME, blockId: "password", defaultText: "Your temporary password is below.",
                               copyText: "Here's your password, keep it secret."])
            // the same block name on another email is not the welcome's
            upsert(ec, BLOCK, [emailTemplateId: "DARPAN_PASSWORD_RESET_CODE", blockId: "password", defaultText: "Not retired.", copyText: null])
        }

        Map dry = run(true)
        assertEquals(2, dry.rowsUpdated, dry.toString())
        assertTrue(dry.messages.any { it.contains("Would delete ${WELCOME}/signin.with") }, dry.toString())
        assertTrue(dry.messages.any { it.contains("Kept ${WELCOME}/password") && it.contains("edited") }, dry.toString())
        assertNotNull(block(WELCOME, "signin.with"), "a dry run deletes nothing")

        Map real = run(false)
        assertEquals(2, real.rowsUpdated, real.toString())
        assertNull(block(WELCOME, "signin.with"))
        assertNull(block(WELCOME, "signin.without"))
        assertNotNull(block(WELCOME, "password"), "an admin's edit is kept until a person resets it")
        assertNotNull(block("DARPAN_PASSWORD_RESET_CODE", "password"), "another email's block of the same name stays")
        ["greeting", "body", "label.signin", "label.username", "label.password", "label.tenant", "next", "note", "smile", "guides"].each {
            assertNotNull(block(WELCOME, it), "the welcome's live block ${it} stays")
        }

        Map again = run(false)
        assertEquals(0, again.rowsUpdated, "idempotent: ${again}")
    }

    private Map run(boolean dryRun) {
        Map out = asSystem(ec) { ec.service.sync().name(SERVICE).parameters([dryRun: dryRun]).call() } as Map
        assertTrue(out.ok as boolean, out.toString())
        return out
    }

    private def block(String templateId, String blockId) {
        return asSystem(ec) { ec.entity.find(BLOCK).condition([emailTemplateId: templateId, blockId: blockId]).useCache(false).one() }
    }
}
