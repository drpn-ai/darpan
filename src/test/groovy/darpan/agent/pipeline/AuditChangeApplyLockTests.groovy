package darpan.agent.pipeline

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 S99-034: apply#AuditChange is a remote method the app and the CLI both call, so a double click (or the
 * app and the CLI at once) could both pass the PLANNED and plan-hash checks and save twice. apply re-reads the proposal
 * FOR UPDATE before those checks: the second apply waits for the first to commit, then sees APPLIED and is refused.
 */
class AuditChangeApplyLockTests {

    @Test
    void applyLocksTheProposalBeforeItChecksThatItIsPlanned() {
        File root = [new File('.'), new File('runtime/component/darpan')].find { new File(it, 'src/main/groovy/darpan').isDirectory() }
        String source = new File(root, 'src/main/groovy/darpan/agent/pipeline/AuditChangePlanner.groovy').text
        String apply = source.substring(source.indexOf('static Map apply('), source.indexOf('// ---------------------------------------------------------------- reject'))
        int lock = apply.indexOf('lockedForApply(')
        int planned = apply.indexOf('row.status != "PLANNED"')
        assertTrue(lock >= 0 && planned > lock, "apply must read its proposal through lockedForApply before the PLANNED check")
        String helper = source.substring(source.indexOf('private static def lockedForApply('))
        helper = helper.substring(0, helper.indexOf('\n    }\n'))
        assertTrue(helper.contains('.forUpdate(true)'), "lockedForApply must read FOR UPDATE")
    }
}
