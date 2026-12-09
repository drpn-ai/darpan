package darpan.reconciliation.automation

import darpan.config.DarpanSettings
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue
import static org.junit.jupiter.api.Assertions.fail

/**
 * DAR-BE-410 against a real Moqui: the AdmissionTicket rows the entity store writes through its anonymous-all services, read
 * back across tenants; a store call from a plain thread (RunAdmission's) opens and destroys its own context; the scan's
 * semaphore refuses a second scan while one holds it and ignores a lock older than 15 minutes; maxTicketAgeHours reads 6.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdmissionTicketSmokeTests {
    private static final String TENANT = "ADM_TKT_T"
    private static final String SCAN = "reconciliation.ReconciliationAutomationServices.scan#DueAutomations"
    private static final String SEMAPHORE = "moqui.service.semaphore.ServiceParameterSemaphore"
    private ExecutionContext ec
    private EntityAdmissionStore store

    @BeforeAll
    void setup() {
        ec = ReconciliationSmokeTestSupport.initMoqui(ReconciliationSmokeTestSupport.resolveBackendRoot(), "admission-ticket-smoke")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: TENANT, description: TENANT,
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]).createOrUpdate()
            ec.entity.makeValue("darpan.reconciliation.ReconciliationAutomation").setAll([automationId: "ADM_AUT",
                    automationName: "ADM_AUT", companyUserGroupId: TENANT, inputModeEnumId: "AUT_IN_API_RANGE",
                    savedRunId: "SR_ADM_AUT", scheduleExpr: "0 0 2 * * ?", windowTimeZone: "UTC", isActive: "N"]).createOrUpdate()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
        store = new EntityAdmissionStore(ec.factory)
    }

    @AfterAll
    void cleanup() {
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find("darpan.reconciliation.AdmissionTicket").condition("companyUserGroupId", TENANT).deleteAll()
            ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", "ADM_AUT").deleteAll()
            ec.entity.find(SEMAPHORE).condition("serviceName", SCAN).deleteAll()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    private Map ticket(String label) {
        return [tenantId: TENANT, label: label, serviceName: AdmissionStore.EXECUTE_AUTOMATION, runTrigger: "play", submittedByUserId: "aditi",
                parameters: [automationId: "ADM_AUT", scheduledFireTime: new Timestamp(1_765_260_123_456L), auditVerifyKeys: ["#1"]]]
    }

    private Map row(String ticketId) {
        return store.otherInstanceTickets("NOBODY").find { it.ticketId == ticketId } ?: [:]
    }

    @Test
    void aTicketIsWrittenStartedAndEndedThroughTheStore() {
        String id = store.recordWaiting(ticket("adm:1") + [instanceId: "OLD_JVM"])
        Map waiting = row(id)
        assertEquals(AdmissionStore.WAITING, waiting.statusId)
        assertEquals("OLD_JVM", waiting.instanceId)
        assertEquals("1765260123456", (waiting.parameters as Map).scheduledFireTime, "the epoch is stored as a digit string")
        assertEquals(["#1"], (waiting.parameters as Map).auditVerifyKeys)

        store.markStarted(id, "OLD_JVM")
        assertEquals(AdmissionStore.STARTED, row(id).statusId)
        store.markWaiting(id)
        assertEquals(AdmissionStore.WAITING, row(id).statusId)
        store.markDone(id)
        assertTrue(row(id).isEmpty(), "a DONE ticket is no rebuild candidate")
    }

    @Test
    void onlyAnotherInstancesTicketsAreRebuildCandidates() {
        String mine = store.recordWaiting(ticket("adm:mine") + [instanceId: "THIS_JVM"])
        String theirs = store.recordWaiting(ticket("adm:theirs") + [instanceId: "OLD_JVM"])
        List<String> ids = store.otherInstanceTickets("THIS_JVM")*.ticketId
        assertTrue(ids.contains(theirs))
        assertFalse(ids.contains(mine))
        store.markEnded(theirs, AdmissionStore.EXPIRED, "test")
        store.delete(mine)
        assertFalse(store.otherInstanceTickets("NOBODY")*.ticketId.contains(theirs))
    }

    @Test
    void aStoreCallFromAPlainThreadOpensAndDestroysItsOwnContext() {
        String id = store.recordWaiting(ticket("adm:thread") + [instanceId: "OLD_JVM"])
        Throwable failure = null
        boolean contextLeft = true
        Thread worker = new Thread({ ->
            try {
                store.markStarted(id, "OLD_JVM")
                contextLeft = ec.factory.activeContext.get() != null
            } catch (Throwable t) { failure = t }
        } as Runnable)
        worker.start()
        worker.join(30_000)
        assertNull(failure, "a run thread has no context of its own: ${failure}")
        assertFalse(contextLeft, "the store destroys the context it opened")
        assertEquals(AdmissionStore.STARTED, row(id).statusId)
        store.markDone(id)
    }

    @Test
    void anExecutionRowSinceTheStartIsFound() {
        Timestamp start = new Timestamp(System.currentTimeMillis() - 60_000)
        assertFalse(store.executionSince("ADM_AUT", start))
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("darpan.reconciliation.ReconciliationAutomationExecution").setAll([automationExecutionId: "ADM_EX_1",
                    automationId: "ADM_AUT", companyUserGroupId: TENANT, statusEnumId: "AUT_STAT_RUNNING",
                    createdDate: new Timestamp(start.time - 3_600_000), lastUpdatedDate: new Timestamp(start.time + 1000)]).createOrUpdate()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
        assertTrue(store.executionSince("ADM_AUT", start), "a reused row touched after the start counts")
        assertFalse(store.executionSince("ADM_AUT", new Timestamp(start.time + 60_000)))
    }

    @Test
    void aSecondScanIsRefusedWhileOneHoldsTheSemaphore() {
        holdScan(new Timestamp(System.currentTimeMillis()))
        try {
            Map out = ec.service.sync().name(SCAN).parameters([limit: 1]).call()
            assertTrue(ec.message.hasError(), "the second scan is refused, not run: ${out}")
            assertTrue(ec.message.errorsString.contains("semaphore"), ec.message.errorsString)
        } catch (Exception refused) {
            assertTrue(refused.toString().contains("semaphore"), refused.toString())
        } finally {
            ec.message.clearErrors()
            releaseScan()
        }
    }

    @Test
    void aScanLockOlderThanFifteenMinutesIsIgnored() {
        holdScan(new Timestamp(System.currentTimeMillis() - 901_000L))
        try {
            ec.service.sync().name(SCAN).parameters([limit: 1]).call()
            assertFalse(ec.message.hasError(), "a dead scan's lock is ignored after semaphore-ignore=900: ${ec.message.errorsString}")
        } catch (Exception unexpected) {
            fail("a 15-minute-old lock must not refuse the scan: ${unexpected}")
        } finally {
            ec.message.clearErrors()
            releaseScan()
        }
    }

    @Test
    void maxTicketAgeHoursIsReadStrictlyAndIsSix() {
        assertEquals(6, DarpanSettings.intValueStrict(AdmissionBoot.MAX_AGE_KEY))
    }

    private void holdScan(Timestamp lockTime) {
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue(SEMAPHORE).setAll([serviceName: SCAN, parameterValue: "_NA_", lockThread: "another-instance",
                                                   lockTime: lockTime]).createOrUpdate()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void releaseScan() {
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find(SEMAPHORE).condition("serviceName", SCAN).deleteAll()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }
}
