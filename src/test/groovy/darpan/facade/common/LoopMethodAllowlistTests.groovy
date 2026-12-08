package darpan.facade.common

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/** DAR-OPS-034: a LOOP-scope CLI key reaches only the loop's own methods. Pure: no Moqui. */
class LoopMethodAllowlistTests {

    /** Config and run writes a loop must never reach, whatever the loop user's role allows. */
    private static final List<String> NEVER = [
            "facade.RunConclusionFacadeServices.save#RunConclusions",
            "facade.RunConclusionFacadeServices.set#ConclusionKind",
            "facade.ReconciliationFacadeServices.sync#Automation",
            "facade.TenantConfigFacadeServices.restore#TenantConfigVersion",
            "facade.AuditFacadeServices.run#Audit",
            "facade.AuditFacadeServices.retry#AuditCheck",
            "facade.ReconciliationFacadeServices.run#Reconciliation",
            "facade.ReconciliationFacadeServices.run#AutomationNow",
            "facade.ReconciliationFacadeServices.save#Automation",
    ]

    @Test void "every loop method is one the CLI may call"() {
        Set<String> outside = LoopMethodAllowlist.ALLOWED - CliMethodAllowlist.ALLOWED
        assertTrue(outside.isEmpty(), "not in CliMethodAllowlist.ALLOWED: ${outside}")
    }

    @Test void "no config or run write is reachable"() {
        assertEquals([], NEVER.findAll { LoopMethodAllowlist.ALLOWED.contains(it) })
    }

    @Test void "no admin method is reachable"() {
        assertEquals([], LoopMethodAllowlist.ALLOWED.findAll { it.startsWith("admin.") } as List)
    }

    @Test void "the categorization path is reachable"() {
        ["facade.AgentChangeFacadeServices.propose#AuditChange", "facade.AgentChangeFacadeServices.get#AuditChangeProposal",
         "facade.AgentChangeFacadeServices.plan#AuditChange", "facade.AgentChangeFacadeServices.apply#AuditChange",
         "facade.AgentChangeFacadeServices.revert#AuditChange", "facade.AuditFacadeServices.verify#AuditFindings",
         "facade.RunConclusionFacadeServices.get#RunConclusions", "facade.AgentReadFacadeServices.find#AuditFindingLookalikes"].each {
            assertTrue(LoopMethodAllowlist.ALLOWED.contains(it), it)
        }
    }
}
