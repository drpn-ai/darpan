package darpan.migration

import darpan.reconciliation.support.SharedMoqui
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * The surface an operator — or an agent acting for one — needs to finish a client's migration work
 * without SSH or a Gradle task: run one migration by name, park a broken one, and read back WHY
 * something failed.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationAgentSurfaceSmokeTests {
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "migration-agent-smoke")
        ReconciliationSmokeTestSupport.loadSeedData(ec,
                "component://darpan/data/MigrationRegistrySeedData.xml")
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void resetState() {
        ec.entity.find("darpan.migration.DarpanMigrationRun").disableAuthz().deleteAll()
        // setEnabled tests mutate the registry, which is a cached configuration entity — reset it
        // so an unordered runner cannot let one test decide another's result.
        ec.entity.find("darpan.migration.DarpanMigration").disableAuthz().list().each { row ->
            if (row.getString("enabled") != "Y") { row.set("enabled", "Y"); row.update() }
        }
        ec.message.clearErrors()
    }

    // ---- run one migration by name ----

    @Test
    void runMigrationAppliesExactlyTheNamedMigrationAndNothingElse() {
        Map<String, Object> out = ec.service.sync()
                .name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "RETIRED_FIELDS"])
                .disableAuthz().call()

        assertEquals("APPLIED", out.outcome)
        assertNotNull(out.runId)
        assertEquals(1L, ec.entity.find("darpan.migration.DarpanMigrationRun")
                .disableAuthz().count(),
                "targeted run wrote a ledger row for something other than the named migration")
    }

    @Test
    void runMigrationOnAnUnknownIdFailsLoudlyRatherThanReportingSuccess() {
        // An agent looping over ids from a stale list must not read a typo as "done".
        Map<String, Object> out = ec.service.sync()
                .name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "NO_SUCH_MIGRATION"])
                .disableAuthz().call()

        assertEquals("NOT_FOUND", out.outcome)
        assertFalse(out.ok as Boolean)
        assertTrue(ec.message.hasError(), "an unknown id must put an error on the message facade, not just an outcome")
        assertEquals(["No registered migration with id NO_SUCH_MIGRATION"], ec.message.errors)
        assertEquals(0L, ec.entity.find("darpan.migration.DarpanMigrationRun").disableAuthz().count())
        ec.message.clearErrors()
    }

    @Test
    void runMigrationSkipsAnAlreadyAppliedMigrationUnlessForced() {
        ec.service.sync().name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "RETIRED_FIELDS"]).disableAuthz().call()

        Map<String, Object> second = ec.service.sync()
                .name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "RETIRED_FIELDS"]).disableAuthz().call()
        assertEquals("ALREADY_APPLIED", second.outcome)

        Map<String, Object> forced = ec.service.sync()
                .name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "RETIRED_FIELDS", force: true]).disableAuthz().call()
        assertEquals("APPLIED", forced.outcome,
                "force is what makes re-running a client's backfill possible without editing the ledger by hand")
    }

    @Test
    void forceCannotOverridePrerequisites() {
        // force re-runs something already applied. It must NEVER let an agent run a migration ahead
        // of a prerequisite — that is the one ordering guarantee the whole design rests on.
        ReconciliationSmokeTestSupport.insertEntityDirect(ec, "darpan.migration.DarpanMigrationPrereq",
                [migrationId: "TENANT_NOTIF_SETTINGS", prereqMigrationId: "RETIRED_FIELDS"])
        try {
            Map<String, Object> out = ec.service.sync()
                    .name("migration.MigrationServices.run#Migration")
                    .parameters([migrationId: "TENANT_NOTIF_SETTINGS", force: true])
                    .disableAuthz().call()

            assertEquals("BLOCKED", out.outcome)
            assertTrue((out.detail as String).contains("RETIRED_FIELDS"),
                    "a blocked result must name the prerequisite an agent has to satisfy first")
        } finally {
            ec.entity.find("darpan.migration.DarpanMigrationPrereq")
                    .condition("migrationId", "TENANT_NOTIF_SETTINGS")
                    .disableAuthz().deleteAll()
        }
    }

    // ---- park a broken migration ----

    @Test
    void aDisabledMigrationIsSkippedByRunPendingAndRefusedByTargetedRun() {
        ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "RETIRED_FIELDS", enabled: false])
                .disableAuthz().call()

        Map<String, Object> sweep = ec.service.sync()
                .name("migration.MigrationServices.run#PendingMigrations")
                .parameters([:]).disableAuthz().call()
        assertEquals(MigrationRegistrySmokeTests.registeredInSeed().size() - 1, sweep.appliedCount, "a parked migration must not run in the sweep")

        Map<String, Object> targeted = ec.service.sync()
                .name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "RETIRED_FIELDS"]).disableAuthz().call()
        assertEquals("DISABLED", targeted.outcome,
                "naming a parked migration explicitly must say it is parked, not silently run it")
    }

    // DRP-195: a dry run changes nothing, so the switch guards only a real run. Checking what a parked destructive migration
    // would do must not mean switching it on, where any sweep would run it for real.
    @Test
    void aDisabledMigrationCanBeDryRunByNameButNotRunForReal() {
        ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "AUTOMATION_FILTER_COPY", enabled: false])
                .disableAuthz().call()

        Map<String, Object> dry = ec.service.sync()
                .name("migration.MigrationServices.dryRun#Migration")
                .parameters([migrationId: "AUTOMATION_FILTER_COPY"]).disableAuthz().call()
        assertEquals("APPLIED", dry.outcome, String.valueOf(dry))
        assertEquals(1L, ec.entity.find("darpan.migration.DarpanMigrationRun")
                .condition("migrationId", "AUTOMATION_FILTER_COPY")
                .condition("statusId", MigrationLedgerSupport.STATUS_DRY_RUN).disableAuthz().count())
        assertEquals("N", registryRow("AUTOMATION_FILTER_COPY").getString("enabled"), "the dry run leaves it parked")

        Map<String, Object> real = ec.service.sync()
                .name("migration.MigrationServices.run#Migration")
                .parameters([migrationId: "AUTOMATION_FILTER_COPY"]).disableAuthz().call()
        assertEquals("DISABLED", real.outcome)
        Map<String, Object> sweepPreview = ec.service.sync()
                .name("migration.MigrationServices.run#PendingMigrations")
                .parameters([dryRun: true]).disableAuthz().call()
        assertFalse(((sweepPreview.results ?: []) as List<Map>).any { it.migrationId == "AUTOMATION_FILTER_COPY" },
                "a sweep never touches a parked migration, dry run or not")
        assertEquals(0L, ec.entity.find("darpan.migration.DarpanMigrationRun")
                .condition("migrationId", "AUTOMATION_FILTER_COPY")
                .condition("statusId", MigrationLedgerSupport.STATUS_SUCCESS).disableAuthz().count())
    }

    @Test
    void aDisabledMigrationReportsAsDisabledInStatusRatherThanPending() {
        // THE DEFECT THIS TEST EXISTS FOR: statusList does not filter on enabled, so a parked
        // migration used to read PENDING while run#PendingMigrations skipped it — an agent would
        // run the sweep, see nothing happen, and have no way to tell why.
        ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "ENDPOINT_ACCESS", enabled: false])
                .disableAuthz().call()

        Map<String, Object> row = (ec.service.sync()
                .name("migration.MigrationServices.list#MigrationStatus")
                .parameters([:]).disableAuthz().call()
                .migrations as List<Map<String, Object>>)
                .find { it.migrationId == "ENDPOINT_ACCESS" }

        assertEquals("DISABLED", row.status)
        assertFalse(row.enabled as Boolean)
    }

    // ---- characterization of set#MigrationEnabled / get#MigrationHistory (DAR-BE-074) ----

    private def registryRow(String migrationId) {
        return ec.entity.find("darpan.migration.DarpanMigration")
                .condition("migrationId", migrationId).useCache(false).disableAuthz().one()
    }

    @Test
    void setEnabledParksAndUnparksAndStampsTheRow() {
        Map<String, Object> parked = ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "RULE_TENANT_STAMPS", enabled: false])
                .disableAuthz().call()
        assertEquals(true, parked.ok)
        assertFalse(ec.message.hasError())
        def row = registryRow("RULE_TENANT_STAMPS")
        assertEquals("N", row.getString("enabled"))
        assertNotNull(row.get("lastUpdatedDate"))

        Map<String, Object> unparked = ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "RULE_TENANT_STAMPS", enabled: true])
                .disableAuthz().call()
        assertEquals(true, unparked.ok)
        assertEquals("Y", registryRow("RULE_TENANT_STAMPS").getString("enabled"))
    }

    // DAR-BE-319: every deploy reloads the registry seed (createOrUpdate). A migration an operator disabled
    // in production must stay disabled; a migration a database has never seen still starts enabled.
    @Test
    void aSeedReloadKeepsADisabledMigrationDisabled() {
        ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "ENDPOINT_ACCESS", enabled: false]).disableAuthz().call()
        assertEquals("N", registryRow("ENDPOINT_ACCESS").getString("enabled"))

        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/MigrationRegistrySeedData.xml")

        assertEquals("N", registryRow("ENDPOINT_ACCESS").getString("enabled"))
    }

    @Test
    void aMigrationNewToTheDatabaseStartsEnabled() {
        ec.entity.find("darpan.migration.DarpanMigrationPrereq").condition("migrationId", "RULE_TENANT_STAMPS")
                .disableAuthz().deleteAll()
        ec.entity.find("darpan.migration.DarpanMigrationPrereq").condition("prereqMigrationId", "RULE_TENANT_STAMPS")
                .disableAuthz().deleteAll()
        registryRow("RULE_TENANT_STAMPS").delete()

        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/MigrationRegistrySeedData.xml")

        assertEquals("Y", registryRow("RULE_TENANT_STAMPS").getString("enabled"))
    }

    @Test
    void setEnabledOnAnUnknownIdReportsNotOkWithExactlyOneError() {
        Map<String, Object> out = ec.service.sync().name("migration.MigrationServices.set#MigrationEnabled")
                .parameters([migrationId: "NO_SUCH_MIGRATION", enabled: false])
                .disableAuthz().call()

        assertEquals(false, out.ok)
        assertEquals(["No registered migration with id NO_SUCH_MIGRATION"], ec.message.errors)
        ec.message.clearErrors()
    }

    @Test
    void historyRowsCarryExactlyTheLedgerFieldsInOrder() {
        Timestamp started = new Timestamp(1_700_000_000_000L)
        String runId = ec.service.sync().name("migration.MigrationServices.record#MigrationRun")
                .parameters([migrationId  : "UNDECRYPTABLE_HOOKS",
                             statusId     : MigrationLedgerSupport.STATUS_SUCCESS,
                             startedDate  : started,
                             rowsAffected : 9,
                             messageDetail: "nine"])
                .disableAuthz().call().runId as String

        Map<String, Object> out = ec.service.sync()
                .name("migration.MigrationServices.get#MigrationHistory")
                .parameters([migrationId: "UNDECRYPTABLE_HOOKS"])
                .disableAuthz().call()
        Map<String, Object> attempt = (out.attempts as List<Map<String, Object>>)[0]

        // Key order is part of the wire shape: the admin wrapper serialises these maps as-is.
        assertEquals(["runId", "statusId", "startedDate", "completedDate", "appliedByUserId",
                      "rowsAffected", "messageDetail"], attempt.keySet() as List)
        assertEquals(runId, attempt.runId)
        assertEquals("SUCCESS", attempt.statusId)
        assertEquals(started, attempt.startedDate)
        assertNotNull(attempt.completedDate)
        assertEquals(ec.user.userId, attempt.appliedByUserId)
        assertEquals(9, attempt.rowsAffected)
        assertEquals("nine", attempt.messageDetail)
    }

    @Test
    void historyHonoursMaxRowsAndFallsBackToTheDefaultCapForZero() {
        (1..3).each { int i ->
            ec.service.sync().name("migration.MigrationServices.record#MigrationRun")
                    .parameters([migrationId: "UNDECRYPTABLE_HOOKS",
                                 statusId   : MigrationLedgerSupport.STATUS_FAILED,
                                 startedDate: new Timestamp(1_700_000_000_000L + i * 1000L),
                                 messageDetail: "attempt ${i}".toString()])
                    .disableAuthz().call()
        }

        List<Map<String, Object>> one = ec.service.sync()
                .name("migration.MigrationServices.get#MigrationHistory")
                .parameters([migrationId: "UNDECRYPTABLE_HOOKS", maxRows: 1])
                .disableAuthz().call().attempts as List<Map<String, Object>>
        assertEquals(["attempt 3"], one*.messageDetail)

        List<Map<String, Object>> zero = ec.service.sync()
                .name("migration.MigrationServices.get#MigrationHistory")
                .parameters([migrationId: "UNDECRYPTABLE_HOOKS", maxRows: 0])
                .disableAuthz().call().attempts as List<Map<String, Object>>
        assertEquals(["attempt 3", "attempt 2", "attempt 1"], zero*.messageDetail)
    }

    // ---- read back why something failed ----

    @Test
    void statusCarriesTheFailureDetailSoAnAgentCanDiagnoseWithoutDatabaseAccess() {
        ec.service.sync().name("migration.MigrationServices.record#MigrationRun")
                .parameters([migrationId  : "AUTOMATION_STREAKS",
                             statusId     : MigrationLedgerSupport.STATUS_FAILED,
                             messageDetail: "connection refused reaching the OMS host"])
                .disableAuthz().call()

        Map<String, Object> row = (ec.service.sync()
                .name("migration.MigrationServices.list#MigrationStatus")
                .parameters([:]).disableAuthz().call()
                .migrations as List<Map<String, Object>>)
                .find { it.migrationId == "AUTOMATION_STREAKS" }

        assertEquals("FAILED", row.lastStatusId)
        assertEquals("connection refused reaching the OMS host", row.lastMessageDetail,
                "the supervisor sanitizes and stores failure text; nothing read it back, making the " +
                        "ledger write-only from the API's point of view")
        assertNotNull(row.lastRunId)
    }

    @Test
    void historyReturnsEveryAttemptNewestFirstWithItsOwnDetail() {
        ec.service.sync().name("migration.MigrationServices.record#MigrationRun")
                .parameters([migrationId: "UNDECRYPTABLE_HOOKS",
                             statusId   : MigrationLedgerSupport.STATUS_FAILED,
                             messageDetail: "first attempt"])
                .disableAuthz().call()
        ec.service.sync().name("migration.MigrationServices.record#MigrationRun")
                .parameters([migrationId : "UNDECRYPTABLE_HOOKS",
                             statusId    : MigrationLedgerSupport.STATUS_SUCCESS,
                             rowsAffected: 4,
                             messageDetail: "second attempt"])
                .disableAuthz().call()

        Map<String, Object> out = ec.service.sync()
                .name("migration.MigrationServices.get#MigrationHistory")
                .parameters([migrationId: "UNDECRYPTABLE_HOOKS"])
                .disableAuthz().call()

        List<Map<String, Object>> attempts = out.attempts as List<Map<String, Object>>
        assertEquals(2, attempts.size())
        assertEquals("SUCCESS", attempts[0].statusId)
        assertEquals("second attempt", attempts[0].messageDetail)
        assertEquals("FAILED", attempts[1].statusId)
        assertEquals("first attempt", attempts[1].messageDetail,
                "the failed attempt must stay readable — it is the whole reason runId is in the key")
    }

    @Test
    void historyForAMigrationThatNeverRanIsEmptyRatherThanAnError() {
        Map<String, Object> out = ec.service.sync()
                .name("migration.MigrationServices.get#MigrationHistory")
                .parameters([migrationId: "RULE_TENANT_STAMPS"])
                .disableAuthz().call()

        assertEquals([], out.attempts)
        assertTrue(out.ok as Boolean)
    }
}
