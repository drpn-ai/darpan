package darpan.migration

import groovy.transform.CompileDynamic
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-461: deletes the tenant welcome's copy blocks that the B3 layout (a sign-in facts table) stopped reading:
 * signin.with, signin.without and password. A seed load never deletes, so without this the rows stay and the admin Emails
 * page keeps listing three blocks no email uses. The list is explicit, never "every block the seed does not ship":
 * EmailCopy.seedBlockDefaults reads only some of the files that hold copy blocks.
 *
 * <p>An unedited row is deleted. A row an admin edited (copyText set) is kept and named: its words are someone's, so a person
 * resets it in the admin app first, then runs this again. The dry run names each row. Idempotent.</p>
 */
@CompileDynamic
class RetiredWelcomeBlocks {
    private static final Logger logger = LoggerFactory.getLogger(RetiredWelcomeBlocks.class)
    static final String TEMPLATE = "DARPAN_TENANT_WELCOME"
    static final List<String> RETIRED = ["signin.with", "signin.without", "password"].asImmutable()

    static Map run(def ec, boolean dryRun) {
        List<String> messages = []
        int deleted = 0
        RETIRED.each { String blockId ->
            def row = ec.entity.find("darpan.email.EmailCopyBlock").condition([emailTemplateId: TEMPLATE, blockId: blockId]).useCache(false).one()
            if (row == null) return
            String what = "${TEMPLATE}/${blockId}".toString()
            if (row.getString("copyText")?.trim()) {
                messages << "Kept ${what}: an admin edited it. Reset it on the admin Emails page, then run this again.".toString()
                return
            }
            deleted++
            if (dryRun) {
                messages << "Would delete ${what}".toString()
                return
            }
            row.delete()
            messages << "Deleted ${what}".toString()
        }
        if (!deleted && !messages) messages << "No retired welcome blocks left."
        logger.info("RETIRED_WELCOME_BLOCKS${dryRun ? ' (dry run)' : ''}: ${deleted} block(s)")
        return [deleted: deleted, messages: messages]
    }
}
