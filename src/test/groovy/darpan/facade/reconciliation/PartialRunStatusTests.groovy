package darpan.facade.reconciliation

import darpan.audit.AuditAutomationSupport
import darpan.ops.RunErrorKinds
import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.notification.RunNotificationVoice
import darpan.reconciliation.streak.AutomationStreakFold
import org.junit.jupiter.api.Test

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-415 (Aditi 2026-12-09: "unchecked records is a error and should be reported"). A step that left records unchecked,
 * and the run it belongs to, end AUT_STAT_PARTIAL, decided only from what DAR-BE-447 (4) already notes for the audit
 * (VerificationGaps' uncheckedBySide, a side's recheckFailure), so the run and the audit's AUDSR_PARTIAL never disagree.
 * One test per site the design's inventory names (P1-P7), then the skips that are not partial, the rollup, the alerts
 * line, the card, the streak and the readers. Pure: no Moqui.
 */
class PartialRunStatusTests {

    static final String PARTIAL = RunObservability.STATUS_PARTIAL

    private static Map compare() { [differenceCount: 3L, missingInFile1Count: 1L, missingInFile2Count: 2L] }

    // ------------------------------------------------------------------ the inventory, one site each

    @Test
    void p1aNoCountSideLeavesItsRecordsUncheckedAndSaysWhy() {
        Map result = compare()
        VerificationGaps.noteSideOutcomes(result, [FILE_2: [skipped: "NO_COUNT", unchecked: 5]])
        assertTrue(PartialRunSupport.isPartial(result))
        assertEquals(PARTIAL, PartialRunSupport.passStatus(true, false))
        String why = PartialRunSupport.reasons(result).join(" ")
        assertTrue(why.contains("5 record(s)") && why.contains("did not say how many"), why)
        assertEquals(PARTIAL, PartialRunSupport.finishedStatus(RunObservability.STATUS_SUCCESS, PartialRunSupport.isPartial(result)))
    }

    @Test
    void p1IdsALookupLeftUnresolvedArePartial() {
        Map result = compare()
        VerificationGaps.noteSideOutcomes(result, [FILE_1: [lookedUp: 10, unchecked: 3]])
        assertTrue(PartialRunSupport.isPartial(result))
        assertTrue(PartialRunSupport.reasons(result).join(" ").contains("3 record(s)"))
    }

    @Test
    void p2AMissingRecordPassThatFailedButLetTheRunFinishIsPartialNotFailed() {
        // Aditi Q2: a step failure the run contained reads PARTIAL; FAILED is for a step that stopped the run
        Map result = compare()
        VerificationGaps.note(result, null, "The missing-record lookup could not finish.")
        assertEquals(PARTIAL, PartialRunSupport.passStatus(false, true))
        assertTrue(PartialRunSupport.isPartial(result))
    }

    @Test
    void p3AMissingRecordPassThatCouldNotStartMakesTheRunPartial() {
        Map result = compare()
        VerificationGaps.note(result, null, "The missing-record lookup could not start.")
        assertEquals(PARTIAL, PartialRunSupport.finishedStatus(RunObservability.STATUS_SUCCESS, PartialRunSupport.isPartial(result)))
    }

    @Test
    void p4AnExchangeSweepThatReadOnlyPartIsPartial() {
        Map result = compare()
        VerificationGaps.notePass(result, "FILE_1", [unchecked: ["The exchange presence check read only part of the exchanges in Shopify."]])
        assertTrue(PartialRunSupport.isPartial(result))
        assertEquals(PARTIAL, PartialRunSupport.passStatus(true, false))
    }

    @Test
    void p5AReturnLookupChunkThatAnsweredNotOkTwiceIsPartial() {
        Map result = compare()
        VerificationGaps.notePass(result, "FILE_2", [unchecked: ["The return presence check could not look up 40 order(s)."]])
        assertTrue(PartialRunSupport.isPartial(result))
        assertEquals(PARTIAL, PartialRunSupport.passStatus(true, true), "a contained check failure too")
    }

    @Test
    void p6ARebuiltPairingThatCouldNotFinishMakesTheRunPartial() {
        Map result = compare()
        VerificationGaps.note(result, null, "The rebuilt return pairing could not finish.")
        assertTrue(PartialRunSupport.isPartial(result))
    }

    @Test
    void p7AFailedRecheckOfOlderFindingsIsPartialNotFailed() {
        Map file1 = [recordCount: 10L, recheckFailure: "The older findings could not be read again in HotWax."]
        assertTrue(PartialRunSupport.isPartial(compare(), file1, [recordCount: 4L]))
        assertEquals(PARTIAL, PartialRunSupport.recheckStatus(true))
        assertEquals(RunObservability.STATUS_SUCCESS, PartialRunSupport.recheckStatus(false))
        assertTrue(PartialRunSupport.reasons(compare(), file1, null).contains("The older findings could not be read again in HotWax."))
    }

    // ------------------------------------------------------------------ not partial, by Aditi's rulings

    @Test
    void aSkipAditiRuledNotPartialStaysSuccess() {
        Map result = compare()
        // DRP-149 "Skip, no partial" and DAR-BE-351 (an audit's 5% gate): no unchecked count, so nothing noted
        VerificationGaps.noteSideOutcomes(result, [FILE_1: [skipped: "COMPOSITE_KEY"], FILE_2: [skipped: "OVER_SHARE"]])
        assertFalse(PartialRunSupport.isPartial(result))
        assertEquals(RunObservability.STATUS_SUCCESS, PartialRunSupport.passStatus(false, false))
        assertEquals(RunObservability.STATUS_SUCCESS, PartialRunSupport.finishedStatus(RunObservability.STATUS_SUCCESS, false))
        assertEquals([], PartialRunSupport.reasons(result))
    }

    // ------------------------------------------------------------------ the rollup

    @Test
    void theRollupIsFailedThenCancelledThenPartialThenSuccessThenNoData() {
        assertEquals(RunObservability.STATUS_FAILED, PartialRunSupport.finishedStatus(RunObservability.STATUS_FAILED, true))
        assertEquals(RunObservability.STATUS_CANCELLED, PartialRunSupport.finishedStatus(RunObservability.STATUS_CANCELLED, true))
        assertEquals(PARTIAL, PartialRunSupport.finishedStatus(RunObservability.STATUS_SUCCESS, true))
        assertEquals(RunObservability.STATUS_NO_DATA, PartialRunSupport.finishedStatus(RunObservability.STATUS_NO_DATA, true),
                "a run with nothing to compare reached no verify pass")
        assertEquals(["AUT_STAT_FAILED", "AUT_STAT_CANCELLED", PARTIAL, "AUT_STAT_SUCCESS", "AUT_STAT_NO_DATA"], PartialRunSupport.ROLLUP_ORDER)
        assertEquals(PARTIAL, PartialRunSupport.rollup(["AUT_STAT_SUCCESS", PARTIAL, "AUT_STAT_NO_DATA"]))
        assertEquals("AUT_STAT_FAILED", PartialRunSupport.rollup([PARTIAL, "AUT_STAT_FAILED"]))
        assertEquals("AUT_STAT_CANCELLED", PartialRunSupport.rollup([PARTIAL, "AUT_STAT_CANCELLED"]))
        assertTrue(RunObservability.isTerminalStatus(PARTIAL))
        assertEquals(PARTIAL, AutomationExecutionSupport.STATUS_PARTIAL)
    }

    // ------------------------------------------------------------------ the guard: run status == the audit's read

    @Test
    void aRunIsPartialExactlyWhenTheAuditReadsASidePartial() {
        Map sys1 = [systemEnumId: "SYS_A"], sys2 = [systemEnumId: "SYS_B"]
        Timestamp now = new Timestamp(1_700_000_000_000L)
        List<List> cases = [
                [compare(), [recordCount: 1L], [recordCount: 1L]],
                [compare().with { VerificationGaps.noteSideOutcomes(it, [FILE_2: [skipped: "NO_COUNT", unchecked: 2]]); it }, [recordCount: 1L], [recordCount: 1L]],
                [compare().with { VerificationGaps.note(it, null, "x could not finish."); it }, [recordCount: 1L], [recordCount: 1L]],
                [compare().with { VerificationGaps.noteSideOutcomes(it, [FILE_1: [skipped: "COMPOSITE_KEY"]]); it }, [recordCount: 1L], [recordCount: 1L]],
                [compare(), [recordCount: 1L, recheckFailure: "Not read again."], [recordCount: 1L]],
        ]
        cases.each { List c ->
            Map result = (Map) c[0], f1 = (Map) c[1], f2 = (Map) c[2]
            List<Map> reads = AuditAutomationSupport.sourceReads(sys1, sys2, f1, f2, null, now, [reconcileResult: result])
            boolean auditPartial = reads.any { it.statusEnumId == "AUDSR_PARTIAL" }
            assertEquals(auditPartial, PartialRunSupport.isPartial(result, f1, f2), "${result} ${f1}")
        }
    }

    // ------------------------------------------------------------------ the alerts room, the card

    @Test
    void aPartialRunIsOneErrorLineInTheAlertsRoomNamingTheRunTheTenantAndWhy() {
        String line = PartialRunSupport.alertLine("Gorjana", "Daily Order Sync",
                ["The missing-record lookup could not check 12 record(s): the run did not say how many records it read.",
                 "The return presence check could not look up 40 order(s)."])
        assertEquals("Error · Gorjana · Daily Order Sync: records were left unchecked. The missing-record lookup could not check " +
                "12 record(s): the run did not say how many records it read. The return presence check could not look up 40 order(s).", line)
        assertEquals(null, PartialRunSupport.alertLine("Gorjana", "Daily Order Sync", []), "a run with nothing unchecked says nothing")
    }

    @Test
    void aPartialRunsCardNeverReadsCleanAndCarriesNoErrorText() {
        Map counts = [onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 0, differenceCount: 0,
                      duplicateDifferenceCount: 0, hasWarnings: false, partial: true]
        Map model = RunNotificationVoice.classify(counts) + [runName: "Daily Order Sync"]
        assertEquals(RunNotificationVoice.BUCKET_ISSUES, model.bucket)
        List<String> lines = RunNotificationVoice.renderLines(model)
        assertEquals("Daily Order Sync finished, but not cleanly.", lines.first())
        assertFalse(lines.any { it.toLowerCase().contains("unchecked") || it.toLowerCase().contains("lookup") }, "${lines}")
        assertEquals(RunNotificationVoice.BUCKET_CLEAN, RunNotificationVoice.classify(counts + [partial: false]).bucket)
    }

    // ------------------------------------------------------------------ readers

    @Test
    void aPartialDayDoesNotBreakACleanStreak() {
        // Aditi Q5
        assertEquals(AutomationStreakFold.CLEAN, AutomationStreakFold.classifySlot([executions: [[statusEnumId: PARTIAL, differenceCount: 0]]]).outcome)
        assertEquals(AutomationStreakFold.BROKEN, AutomationStreakFold.classifySlot([executions: [[statusEnumId: "AUT_STAT_FAILED", differenceCount: 0]]]).outcome)
    }

    @Test
    void theDailyDigestListsAPartialRunAsAnError() {
        assertEquals(RunErrorKinds.UNCHECKED, RunErrorKinds.of([statusEnumId: PARTIAL]))
        assertEquals(null, RunErrorKinds.of([statusEnumId: "AUT_STAT_SUCCESS"]))
    }

    @Test
    void aPartialRunFinishedItsReadsSoReadersOfAFinishedRunTakeIt() {
        // health durations, last success, audit progress, query after run, replay, backtest, kept counts
        assertEquals([RunObservability.STATUS_SUCCESS, PARTIAL] as Set, RunObservability.FINISHED_STATUSES)
        assertTrue(darpan.query.QueryAfterRun.COMPLETE.contains(PARTIAL))
        assertEquals("Partial", ReconciliationOutputSupport.STATUS_LABELS[PARTIAL])
    }
}
