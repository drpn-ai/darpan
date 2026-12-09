package darpan.reconciliation.automation

import darpan.facade.common.DataManagerSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-427. The next run reads the held keys of its automation's latest COMPLETE run, its tenant named explicitly (a
 * scheduled run has no active tenant to scope by): never another tenant's run, never a failed one (a partial run keeps
 * the carry), never a run that kept no carry (a verify), never itself.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HeldKeyCarrySmokeTests {

    private static final String TENANT_A = "HKC_TENANT_A"
    private static final String TENANT_B = "HKC_TENANT_B"
    private static final String AUTOMATION = "HKC_AUTO_FULFILLED"
    private static final String AUTOMATION_P = "HKC_AUTO_PARTIAL"
    private static final String FOLDER = "held-key-carry-smoke"

    private ExecutionContext ec
    private final List<String> executions = []

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "held-key-carry")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ec.artifactExecution.disableAuthz()
        try {
            [TENANT_A, TENANT_B].each { String t ->
                ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: t, description: t]).createOrUpdate()
            }
            [AUTOMATION, AUTOMATION_P].each { String a ->
                ec.entity.makeValue("darpan.reconciliation.ReconciliationAutomation").setAll([automationId: a,
                        automationName: "Held key carry", companyUserGroupId: TENANT_A, inputModeEnumId: "AUT_IN_API_RANGE",
                        savedRunId: "HKC_SR", isActive: "Y", windowTimeZone: "UTC"]).createOrUpdate()
            }
        } finally { ec.artifactExecution.enableAuthz() }
    }

    @AfterAll
    void cleanup() {
        ec.artifactExecution.disableAuthz()
        try {
            executions.each { String id ->
                ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationExecutionId", id).deleteAll()
            }
            ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", EntityCondition.ComparisonOperator.IN,
                    [AUTOMATION, AUTOMATION_P]).deleteAll()
        } finally { ec.artifactExecution.enableAuthz() }
        DataManagerSupport.resolveDataManagerFile(ec, FOLDER, false)?.deleteDir()
    }

    /** One run of the automation, `hoursAgo` old; heldKeys null writes no sidecar (a run that kept no carry). */
    private void run(String id, String tenant, String status, int hoursAgo, List<String> heldKeys, String automationId = AUTOMATION) {
        String path = "${FOLDER}/${id}/result.json".toString()
        File result = DataManagerSupport.resolveDataManagerFile(ec, path, true)
        result.text = '{"differences":[]}'
        if (heldKeys != null) HeldKeyCarry.write(HeldKeyCarry.sidecarFor(result), heldKeys.collect { [key: it, code: "CONC_X", times: 1] })
        Timestamp at = new Timestamp(System.currentTimeMillis() - hoursAgo * 3_600_000L)
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("darpan.reconciliation.ReconciliationAutomationExecution").setAll([automationExecutionId: id,
                    automationId: automationId, companyUserGroupId: tenant, statusEnumId: status, triggerType: "scheduled",
                    createdDate: at, completedDate: at, resultDataManagerPath: path]).create()
        } finally { ec.artifactExecution.enableAuthz() }
        executions << id
    }

    @Test
    void theNextRunReadsItsOwnTenantsLatestCompleteRunOnly() {
        run("HKC_E1", TENANT_A, "AUT_STAT_SUCCESS", 5, ["1001"])
        run("HKC_E2", TENANT_A, "AUT_STAT_FAILED", 4, ["9999"])         // failed: the carry stays the earlier complete run's
        run("HKC_E3", TENANT_B, "AUT_STAT_SUCCESS", 3, ["6666"])      // another tenant's row, though it names the automation
        run("HKC_E4", TENANT_A, "AUT_STAT_SUCCESS", 2, null)          // a verify: it kept no carry
        run("HKC_E5", TENANT_A, "AUT_STAT_RUNNING", 0, ["7777"])        // this run itself

        List<Map> held = HeldKeyCarry.priorHeld(ec, [automationId: AUTOMATION, companyUserGroupId: TENANT_A], "HKC_E5")
        assertEquals(["1001"], held*.key)

        // tenant B, asking for the same automation id, reads only its own row
        assertEquals(["6666"], HeldKeyCarry.priorHeld(ec, [automationId: AUTOMATION, companyUserGroupId: TENANT_B], "HKC_E9")*.key)
        // no tenant named: nothing, never every tenant's
        assertEquals([], HeldKeyCarry.priorHeld(ec, [automationId: AUTOMATION], "HKC_E9"))
    }

    /**
     * DAR-BE-415 x DAR-BE-427 (Aditi 2026-12-09): a PARTIAL run's carry is read. It already keeps every key it could not
     * judge (readFailed) and adds the keys it held; skipping it would leave the keys only it held never read again.
     */
    @Test
    void aPartialRunsCarryIsReadLikeACompleteRunsOne() {
        String automation = AUTOMATION_P
        run("HKC_P1", TENANT_A, "AUT_STAT_SUCCESS", 5, ["1001"], automation)
        run("HKC_P2", TENANT_A, "AUT_STAT_PARTIAL", 3, ["1001", "2002"], automation)
        run("HKC_P3", TENANT_A, "AUT_STAT_RUNNING", 0, null, automation)

        assertEquals(["1001", "2002"], HeldKeyCarry.priorHeld(ec, [automationId: automation, companyUserGroupId: TENANT_A], "HKC_P3")*.key)
    }
}
