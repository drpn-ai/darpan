package darpan.facade.reconciliation

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-447 (4). Aditi 2026-12-02: "nothing should be left unchecked EVER". A verify lookup that throws or does not answer
 * is asked once more; if it still cannot answer, the pass says which side it left unchecked, so the audit's read of that
 * side is partial (closes nothing, reads again next run) instead of a complete run with rows "left as reported".
 */
class VerificationGapsTests {

    @Test
    void aLookupThatFailsOnceIsAskedAgain() {
        int calls = 0
        Map out = VerificationGaps.retryOnce { calls++; calls == 1 ? [ok: false, errors: ["timeout"]] : [ok: true, foundIds: ["1"]] }
        assertEquals(2, calls)
        assertEquals([ok: true, foundIds: ["1"]], out)
    }

    @Test
    void aLookupThatThrowsOnceIsAskedAgain() {
        int calls = 0
        Map out = VerificationGaps.retryOnce { calls++; if (calls == 1) throw new IllegalStateException("reset"); [ok: true] }
        assertEquals(2, calls)
        assertEquals([ok: true], out)
    }

    @Test
    void aLookupThatAnswersIsAskedOnce() {
        int calls = 0
        VerificationGaps.retryOnce { calls++; [ok: true] }
        assertEquals(1, calls)
    }

    @Test
    void theSecondFailureIsTheCallersToHandle() {
        int calls = 0
        assertEquals([ok: false, errors: ["still down"]], VerificationGaps.retryOnce { calls++; [ok: false, errors: ["still down"]] })
        assertEquals(2, calls)
        assertThrows(IllegalStateException) { VerificationGaps.retryOnce { throw new IllegalStateException("down") } }
    }

    /** DAR-BE-401 (Q1, Aditi 2026-12-09): a gap that names its rows keeps only those open; the read itself stays complete. */
    @Test
    void aGapThatNamesItsRowsIsKeptApartFromOneThatCannot() {
        Map result = [:]
        VerificationGaps.notePass(result, "FILE_1", [unchecked: [], uncheckedRows: [[reason: "could not look up 2 order(s).", rowIds: ["R1", "R2"]]]])
        VerificationGaps.notePass(result, null, [uncheckedRows: [[reason: "could not look up 1 order(s).", rowIds: ["R3"]]]])
        assertTrue(VerificationGaps.reasonsFor(result, "FILE_1").isEmpty(), "no gap that closes nothing")
        assertEquals(["could not look up 2 order(s).", "could not look up 1 order(s)."], VerificationGaps.rowReasonsFor(result, "FILE_1"))
        assertEquals(["could not look up 1 order(s)."], VerificationGaps.rowReasonsFor(result, "FILE_2"))
        assertEquals(["R1", "R2", "R3"] as Set, VerificationGaps.uncheckedRowIds(result))
    }

    @Test
    void aGapNamingNoRowsIsAGapForTheWholeSide() {
        Map result = [:]
        VerificationGaps.notePass(result, "FILE_1", [uncheckedRows: [[reason: "could not look up 0 order(s).", rowIds: []]]])
        assertEquals(["could not look up 0 order(s)."], VerificationGaps.reasonsFor(result, "FILE_1"))
        assertTrue(VerificationGaps.uncheckedRowIds(result).isEmpty())
        assertTrue(VerificationGaps.uncheckedRowIds(null).isEmpty())
    }

    @Test
    void aGapIsKeptPerSideAndAGapOnNoSideIsEverySides() {
        Map result = [:]
        VerificationGaps.note(result, "FILE_2", "The return presence check could not look up 22 order(s).")
        VerificationGaps.note(result, null, "The exchange presence check could not finish.")
        VerificationGaps.note(null, "FILE_1", "ignored")
        assertEquals(["The exchange presence check could not finish."], VerificationGaps.reasonsFor(result, "FILE_1"))
        assertEquals(["The return presence check could not look up 22 order(s).", "The exchange presence check could not finish."],
                VerificationGaps.reasonsFor(result, "FILE_2"))
        assertTrue(VerificationGaps.reasonsFor([:], "FILE_1").isEmpty())
        assertTrue(VerificationGaps.reasonsFor(null, "FILE_1").isEmpty())
    }

    @Test
    void aMissingRecordLookupNotesEachSideItLeftUnchecked() {
        Map result = [:]
        VerificationGaps.noteSideOutcomes(result, [FILE_1: [candidates: 3, lookedUp: 3, found: 3, unchecked: 0],
                                                    FILE_2: [candidates: 5, lookedUp: 5, found: 1, unchecked: 4]])
        assertEquals([FILE_2: ["The missing-record lookup could not check 4 record(s)."]], result.uncheckedBySide)
    }

    @Test
    void aPassNotesWhatItLeftUncheckedOnTheSideItLookedUp() {
        Map result = [:]
        VerificationGaps.notePass(result, "FILE_1", [unchecked: ["The return presence check could not look up 2 order(s) in HotWax OMS."]])
        VerificationGaps.notePass(result, "FILE_2", [unchecked: []])
        VerificationGaps.notePass(result, "FILE_2", null)
        assertEquals([FILE_1: ["The return presence check could not look up 2 order(s) in HotWax OMS."]], result.uncheckedBySide)
    }
}
