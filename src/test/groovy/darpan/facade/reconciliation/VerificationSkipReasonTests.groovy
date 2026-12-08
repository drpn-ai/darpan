package darpan.facade.reconciliation

import darpan.reconciliation.support.FakeTransactionFacade
import org.junit.jupiter.api.Test

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * A run that does not verify its differences must SAY SO, and say why.
 *
 * <p>Every gate in front of the missing-diff pass used to return before the STAGE_VERIFY_MISSING step was
 * opened — the kill switch, an unresolvable config id, a missing diff artifact — so all of them
 * looked identical from the outside: no VERIFY row at all. That is what let v1.5.0 ship a scheduled
 * pass that never ran (indistinguishable from the switch being off), and what made the 2026-08-27
 * production report "403 missing, no VERIFY step" unreadable without reading the source.</p>
 *
 * <p>These tests pin the decision AND its report, in the one place both run entry points call.</p>
 */
class VerificationSkipReasonTests {

    // ---- Recording fakes (no DB), same shape RunObservabilityWriteTest uses --------------------
    static class FakeVal {
        String entityName
        Map<String, Object> v = [:]
        FakeVal(String n) { entityName = n }
        def set(String k, Object val) { v[k] = val; this }
        Object get(String k) { v[k] }
        def setSequencedIdPrimary() {
            if (!v.reconciliationRunStepId) v.reconciliationRunStepId = "STEP_${++FakeEc.seq}".toString()
            this
        }
        def create() { this }
        def update() { this }
    }
    static class FakeFind {
        String entityName; FakeEc ec; Map<String, Object> cond = [:]
        FakeFind(String n, FakeEc e) { entityName = n; ec = e }
        FakeFind condition(String k, Object val) { cond[k] = val; this }
        FakeFind useCache(boolean b) { this }
        FakeFind disableAuthz() { this }
        FakeVal one() { ec.store.find { it.entityName == entityName && cond.every { c -> it.v[c.key] == c.value } } }
    }
    static class FakeEntity {
        FakeEc ec
        FakeEntity(FakeEc e) { ec = e }
        FakeVal makeValue(String n) { def x = new FakeVal(n); ec.store << x; x }
        FakeFind find(String n) { new FakeFind(n, ec) }
    }
    static class FakeUser { Timestamp nowTimestamp = new Timestamp(1_700_000_000_000L) }
    static class FakeMessage {
        boolean hasError() { false }
        List getErrors() { [] }
        void clearErrors() {}
    }
    static class FakeEc {
        static int seq = 0
        List<FakeVal> store = []
        FakeEntity entity = new FakeEntity(this)
        FakeTransactionFacade transaction = new FakeTransactionFacade()
        FakeUser user = new FakeUser()
        FakeMessage message = new FakeMessage()
    }

    private static Map serviceResultWithMissingRows() {
        return [differenceCount: 403L, missingInFile1Count: 403L, missingInFile2Count: 0L,
                file1Label: "Shopify", file2Label: "HotWax"] as Map
    }

    // ---- the decision -------------------------------------------------------------------------

    @Test
    void theKillSwitchIsReportedAsASkipReasonRatherThanSilence() {
        // The operator-facing half of the 2026-08-27 incident: a run with 403 unverified differences
        // and no VERIFY row could mean "switched off" or "the pass broke". It must say which.
        Map outcome = RunVerificationSupport.prepareMissingDiffPass([
                enabled: false, serviceResult: serviceResultWithMissingRows()])

        assertFalse(outcome.applies as boolean)
        assertEquals(RunVerificationSupport.SKIP_DISABLED, outcome.skipReason)
        assertTrue(((String) outcome.skipDetail).contains("verifyMissingDiffs"),
                "the reason must name the property an operator would check, got: ${outcome.skipDetail}")
    }

    @Test
    void aRunWithNothingMissingIsNotReportedAsSkipped() {
        // Nothing to recheck is not a skip; reporting one would put a permanent "unverified" note on
        // every clean run.
        Map outcome = RunVerificationSupport.prepareMissingDiffPass([
                enabled: true, serviceResult: [missingInFile1Count: 0L, missingInFile2Count: 0L]])

        assertFalse(outcome.applies as boolean)
        assertNull(outcome.skipReason)
    }

    @Test
    void aRuleExecutionFailureIsNotReportedAsSkipped() {
        // Partial diffs are preserved deliberately; the run already reports the rule failure.
        Map outcome = RunVerificationSupport.prepareMissingDiffPass([
                enabled: true,
                serviceResult: [ruleExecutionFailed: true, missingInFile1Count: 403L, missingInFile2Count: 0L]])

        assertFalse(outcome.applies as boolean)
        assertNull(outcome.skipReason)
    }

    @Test
    void anUnreadableDiffArtifactIsReported() {
        Map outcome = RunVerificationSupport.prepareMissingDiffPass([
                enabled: true, serviceResult: serviceResultWithMissingRows(), diffFile: null])

        assertFalse(outcome.applies as boolean)
        assertEquals(RunVerificationSupport.SKIP_NO_DIFF_FILE, outcome.skipReason)
    }

    @Test
    void aRunWhoseSidesOfferNoPointLookupAtAllIsNotReportedAsSkipped() {
        // Two uploaded CSVs have no source of record to recheck against — verification never applied
        // to that kind of run, and saying "not verified" on every one of them would make the report
        // meaningless exactly where it matters. Only a side that COULD be point-checked and was not
        // is worth a word (proved end to end in AutomationExecutionServiceSmokeTests, where
        // OMS_RETURNS declares a lookup service but no config id resolves).
        File diffFile = File.createTempFile("verify-skip", ".jsonl")
        diffFile.text = '{"id":"1"}\n'
        try {
            Map outcome = RunVerificationSupport.prepareMissingDiffPass([
                    ec: null, enabled: true, serviceResult: serviceResultWithMissingRows(),
                    diffFile: diffFile, file1Source: null, file2Source: null,
                    file1Label: "Shopify", file2Label: "HotWax"])

            assertFalse(outcome.applies as boolean)
            assertNull(outcome.skipReason,
                    "no side declares a point-lookup, so there is nothing that failed to happen")
        } finally {
            diffFile.delete()
        }
    }

    // ---- the report ---------------------------------------------------------------------------

    @Test
    void theSkipIsRecordedAsAVerifyStepOnTheRunTimeline() {
        // "Count the run steps" is how operators read these runs, so the absence of verification has
        // to be a row on that timeline, not an inference from its length.
        def ec = new FakeEc()
        Map serviceResult = serviceResultWithMissingRows()

        boolean ran = RunVerificationSupport.runMissingDiffPass([
                ec: ec, runResultId: "RUN_SKIP_1", stepCtx: [companyUserGroupId: "KREWE"],
                enabled: false, serviceResult: serviceResult])

        assertFalse(ran, "the pass did not run")
        FakeVal step = ec.store.find { it.v.stageCode == RunObservability.STAGE_VERIFY_MISSING }
        assertNotNull(step, "a run that skipped verification must still record a VERIFY step")
        assertEquals(RunObservability.STATUS_NO_DATA, step.v.statusEnumId)
        assertTrue(((String) step.v.errorMessage).toLowerCase().contains("not verified"),
                "the step must carry the reason, got: ${step.v.errorMessage}")
    }

    @Test
    void theSkipAlsoTravelsWithTheResultAsAProcessingWarning() {
        // The step row lives on the timeline; the warning is what reaches the artifact and the
        // notification, which is where anyone reading the counts elsewhere would see it.
        def ec = new FakeEc()
        Map serviceResult = serviceResultWithMissingRows()

        RunVerificationSupport.runMissingDiffPass([
                ec: ec, runResultId: "RUN_SKIP_2", stepCtx: [:],
                enabled: false, serviceResult: serviceResult])

        List warnings = (serviceResult.processingWarnings ?: []) as List
        assertEquals(1, warnings.size(), "exactly one warning, got: ${warnings}")
        assertTrue(((String) warnings.first()).contains("verifyMissingDiffs"))
    }
    // ---- one side blocked, the other checked ---------------------------------------------------

    /** A connector registry the lookup resolution reads: rows are plain maps. */
    static class ConnectorEc {
        Map entity
        FakeMessage message = new FakeMessage()
        ConnectorEc(List<Map> rows) {
            entity = [find: { String n -> new ConnectorFind(rows) }]
        }
    }
    static class ConnectorFind {
        List<Map> rows; Map cond = [:]
        ConnectorFind(List<Map> r) { rows = r }
        ConnectorFind condition(String k, Object v) { cond[k] = v; this }
        ConnectorFind useCache(boolean b) { this }
        Map one() { rows.find { r -> cond.every { c -> r[c.key] == c.value } } }
        List list() { rows }
    }

    private static List<Map> connectorRows() {
        return [[systemEnumId: "SYS_A", lookupServiceName: "facade.demoFacadeServices.lookup#Orders", configParameterName: "sourceConfigId"],
                [systemEnumId: "SYS_B", lookupServiceName: "facade.demoFacadeServices.lookup#Orders", configParameterName: "sourceConfigId"]]
    }

    private static Map twoSidedResult() {
        return [differenceCount: 2L, missingInFile1Count: 1L, missingInFile2Count: 1L] as Map
    }

    private static Map prepareWithSides(Map file1Source, Map file2Source) {
        File diffFile = File.createTempFile("verify-skip", ".jsonl")
        diffFile.text = '{"id":"1"}\n'
        try {
            return RunVerificationSupport.prepareMissingDiffPass([
                    ec: new ConnectorEc(connectorRows()), enabled: true, serviceResult: twoSidedResult(), diffFile: diffFile,
                    dispatcher: { String n, Map p -> [:] }, file1Source: file1Source, file2Source: file2Source,
                    file1Label: "Alpha", file2Label: "Beta"])
        } finally {
            diffFile.delete()
        }
    }

    @Test
    void aBlockedSideIsNamedWhenTheOtherSideCanBeChecked() {
        // Alpha has no config id (blocked); Beta has one (checked).
        Map outcome = prepareWithSides([systemEnumId: "SYS_A"], [systemEnumId: "SYS_B", sourceConfigId: "CFG_B"])

        assertTrue(outcome.applies as boolean)
        List blocked = outcome.blockedSides as List
        assertEquals(1, blocked.size(), "${blocked}")
        assertTrue(((String) blocked.first()).startsWith("Alpha: "), "${blocked}")
        assertTrue(((String) blocked.first()).contains("sourceConfigId"), "${blocked}")
    }

    @Test
    void theBlockedSideTravelsWithTheRunAsAProcessingWarning() {
        File diffFile = File.createTempFile("verify-skip", ".jsonl")
        diffFile.text = '{"id":"1"}\n'
        try {
            Map serviceResult = twoSidedResult()
            RunVerificationSupport.runMissingDiffPass([
                    ec: new ConnectorEc(connectorRows()), stepCtx: [:], enabled: true, serviceResult: serviceResult,
                    diffFile: diffFile, dispatcher: { String n, Map p -> [:] },
                    file1Source: [systemEnumId: "SYS_A"], file2Source: [systemEnumId: "SYS_B", sourceConfigId: "CFG_B"],
                    file1Label: "Alpha", file2Label: "Beta"])

            List warnings = (serviceResult.processingWarnings ?: []) as List
            assertEquals(1, warnings.count { it.toString().contains("Alpha") }, "${warnings}")
            assertFalse(warnings.any { it.toString().contains("Beta") }, "${warnings}")
        } finally {
            diffFile.delete()
        }
    }

    @Test
    void aRunWithNoBlockedSideCarriesNoBlockedSideNote() {
        Map outcome = prepareWithSides([systemEnumId: "SYS_A", sourceConfigId: "CFG_A"],
                [systemEnumId: "SYS_B", sourceConfigId: "CFG_B"])

        assertTrue(outcome.applies as boolean)
        assertTrue((outcome.blockedSides as List).isEmpty())
    }

    @Test
    void aRunWithBothSidesBlockedStillReportsNoPointLookup() {
        Map outcome = prepareWithSides([systemEnumId: "SYS_A"], [systemEnumId: "SYS_B"])

        assertFalse(outcome.applies as boolean)
        assertEquals(RunVerificationSupport.SKIP_NO_LOOKUP, outcome.skipReason)
    }

    // ---- OC97 (errors-warnings-to-alerts-room-only) ----------------------------------------------

    /**
     * A verify pass that breaks posts its reason to Darpan's alerts room; the run keeps only a neutral line, because
     * processingWarnings reach the result document and the client's notification. The raw text here stands in for an
     * exception carrying a connector's request details.
     */
    @Test
    void aDiffDocumentThatCannotBeLocatedPostsItsReasonToTheAlertsRoomNotTheRun() {
        List<Map> cards = []
        RunVerificationSupport.errorCardPoster = { def ec, Map card -> cards.add(card) }
        try {
            Map serviceResult = serviceResultWithMissingRows()
            RunVerificationSupport.runMissingDiffPass([
                    ec: new FakeEc(), runResultId: "RUN_OC97_1", stepCtx: [:], enabled: true, serviceResult: serviceResult,
                    runOwnerUserGroupId: "KREWE", diffFile: { throw new IllegalStateException("GET /orders?token=s3cr3t refused") }])

            List warnings = (serviceResult.processingWarnings ?: []) as List
            assertEquals(1, warnings.size(), "${warnings}")
            assertFalse(warnings.any { it.toString().contains("s3cr3t") }, "raw text must not reach the run: ${warnings}")
            assertTrue(((String) warnings.first()).contains("not verified"))
            assertEquals(1, cards.size())
            assertEquals("KREWE", cards[0].tenantId)
            assertTrue(((String) cards[0].errorFirstLine).contains("s3cr3t"), "the alerts room gets the reason: ${cards[0]}")
        } finally {
            RunVerificationSupport.errorCardPoster = null
        }
    }

    @Test
    void aRebuiltPairingThatBreaksPostsItsReasonToTheAlertsRoomNotTheRun() {
        List<Map> cards = []
        RunVerificationSupport.errorCardPoster = { def ec, Map card -> cards.add(card) }
        try {
            Map serviceResult = serviceResultWithMissingRows()
            boolean ran = RunVerificationSupport.pairRebuiltReturns([
                    ec: new FakeEc(), serviceResult: serviceResult, runOwnerUserGroupId: "KREWE",
                    diffFile: { throw new IllegalStateException("token=s3cr3t") }])

            assertFalse(ran)
            List warnings = (serviceResult.processingWarnings ?: []) as List
            assertFalse(warnings.any { it.toString().contains("s3cr3t") }, "${warnings}")
            assertTrue(warnings.any { it.toString().contains("Rebuilt return pairing") }, "${warnings}")
            assertEquals(1, cards.size())
            assertTrue(((String) cards[0].errorFirstLine).contains("s3cr3t"))
        } finally {
            RunVerificationSupport.errorCardPoster = null
        }
    }
}
