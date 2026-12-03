package darpan.facade.reconciliation

import darpan.config.DarpanSettings
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-450 (Aditi 2026-12-03, "Per saved run"). A record of a saved run is acknowledged for every later run of it, until
 * its remind day, with the audit's rules. Another tenant's saved run reads as not found and nothing is written; another
 * tenant's acknowledgement never reaches this tenant's run page.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class RunRecordAcknowledgeSmokeTests {

    private static final String FACADE = "facade.ReconciliationFacadeServices"
    private static final String ACK = "darpan.reconciliation.RunRecordAcknowledgement"
    private static final String MINE = "KREWE"
    private static final String OTHER = "RRACK_OTHER"
    private static final String ZONE = "America/Los_Angeles"
    private static final String RUN = "RS_RRACK"
    private static final String OTHER_RUN = "RS_RRACK_OTHER"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "run-record-acknowledge")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)   // signs in a KREWE editor, KREWE active
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            [MINE, OTHER].each { String t -> insert("darpan.auth.TenantSetting", [companyUserGroupId: t, timeZone: ZONE]) }
            insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: "RRACK_1", savedRunId: RUN,
                    companyUserGroupId: MINE])
            insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: "RRACK_2", savedRunId: OTHER_RUN,
                    companyUserGroupId: OTHER])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clean() {
        ec.message.clearErrors()
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find(ACK).condition("savedRunId", "in", [RUN, OTHER_RUN]).deleteAll()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    @Test
    void acknowledgingARecordKeepsItForTheSavedRunUntilItsRemindDay() {
        Map out = call("acknowledge#RunRecord", [savedRunId: RUN, recordKey: "EX-3305", note: "  known: NetSuite import paused  ",
                remind: true])
        assertFalse(out.hadError as boolean, out.errorText as String)

        List rows = acks(RUN)
        assertEquals(1, rows.size())
        Map row = rows[0] as Map
        assertEquals(MINE, row.companyUserGroupId)
        assertEquals("EX-3305", row.recordKey)
        assertEquals("known: NetSuite import paused", row.note)
        assertEquals(ec.user.userId, row.acknowledgedByUserId)
        LocalDate today = LocalDate.now(ZoneId.of(ZONE))
        assertEquals(Date.valueOf(today.plusDays(DarpanSettings.intValue('audit.acknowledge.remindDays'))), row.remindDate)

        Map summary = out.acknowledgement as Map
        assertEquals("known: NetSuite import paused", summary.note)
        assertEquals(ec.user.userId, (summary.by as Map).id)
        assertEquals(row.remindDate.toString(), summary.remindOn)

        // Acknowledged again: replaced, not added; remind off keeps it acknowledged with no day.
        assertFalse(call("acknowledge#RunRecord", [savedRunId: RUN, recordKey: "EX-3305", note: "", remind: false]).hadError as boolean)
        List again = acks(RUN)
        assertEquals(1, again.size())
        assertNull((again[0] as Map).remindDate)
        assertNull((again[0] as Map).note)
    }

    @Test
    void anotherTenantsSavedRunReadsAsNotFoundAndNothingIsWritten() {
        Map out = call("acknowledge#RunRecord", [savedRunId: OTHER_RUN, recordKey: "EX-1"])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("not found"), out.errorText as String)
        assertEquals(0, acks(OTHER_RUN).size())

        Map missing = call("acknowledge#RunRecord", [savedRunId: "RS_NO_SUCH_RUN", recordKey: "EX-1"])
        assertTrue(missing.hadError as boolean)
    }

    @Test
    void unacknowledgingRemovesItAndNothingToRemoveIsNotAnError() {
        call("acknowledge#RunRecord", [savedRunId: RUN, recordKey: "EX-3305"])
        assertFalse(call("delete#RunRecordAcknowledgement", [savedRunId: RUN, recordKey: "EX-3305"]).hadError as boolean)
        assertEquals(0, acks(RUN).size())
        assertFalse(call("delete#RunRecordAcknowledgement", [savedRunId: RUN, recordKey: "EX-3305"]).hadError as boolean)
        assertTrue(call("delete#RunRecordAcknowledgement", [savedRunId: OTHER_RUN, recordKey: "EX-1"]).hadError as boolean)
    }

    @Test
    void theRunPageReadsOnlyThisTenantsAcknowledgementsThatStillHold() {
        call("acknowledge#RunRecord", [savedRunId: RUN, recordKey: "EX-3305", note: "held"])
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            LocalDate today = LocalDate.now(ZoneId.of(ZONE))
            // Past its remind day: back to Open.
            insert(ACK, [companyUserGroupId: MINE, savedRunId: RUN, recordKey: "EX-OLD", acknowledgedStamp: Timestamp.valueOf("2026-11-01 10:00:00"),
                    remindDate: Date.valueOf(today)])
            // Another tenant's row under the same saved run id never reaches this tenant.
            insert(ACK, [companyUserGroupId: OTHER, savedRunId: RUN, recordKey: "EX-THEIRS", acknowledgedStamp: Timestamp.valueOf("2026-11-01 10:00:00")])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }

        Map<String, Map> held = ReconciliationOutputSupport.acknowledgedRecords(ec, RUN)
        assertEquals(["EX-3305"] as Set, held.keySet())
        assertEquals("held", held["EX-3305"].note)
        assertEquals([:], ReconciliationOutputSupport.acknowledgedRecords(ec, OTHER_RUN))
        assertEquals([:], ReconciliationOutputSupport.acknowledgedRecords(ec, null))
    }

    private List acks(String savedRunId) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            return ec.entity.find(ACK).condition("savedRunId", savedRunId).useCache(false).list()*.getMap()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
    }

    private Map call(String verbNoun, Map params) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }
}
