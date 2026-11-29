package darpan.reconciliation.core

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-404: one counts record, built at COMPARE, carried through verification and conclusions, read back from old rows. */
class RunCountsTests {

    private static Map<String, Long> hidden(Map m) { return RunCounts.BUCKETS.collectEntries { [(it): (m[it] ?: 0L) as long] } }

    @Test
    void aCompareResultIsFourDisjointBucketsWhoseSumIsTheTotal() {
        RunCounts c = RunCounts.ofCompareResult([missingInFile1Count: 3, missingInFile2Count: 5L, ruleDifferenceCount: "7",
                                                 duplicateDifferenceCount: 2, differenceCount: 17])
        assertEquals([true, 3L, 5L, 7L, 2L, 17L, 0L], [c.twoSided, c.missingInFile1, c.missingInFile2, c.rule, c.duplicate, c.total, c.hidden])
        // the onlyIn spelling: onlyInFile1Count is missing in file 2
        assertEquals(c, RunCounts.ofCompareResult([onlyInFile2Count: 3, onlyInFile1Count: 5, ruleDifferenceCount: 7, duplicateDifferenceCount: 2]))
        // a reported total that disagrees is a logged break; the buckets win
        assertEquals(17L, RunCounts.ofCompareResult([missingInFile1Count: 3, missingInFile2Count: 5, ruleDifferenceCount: 7,
                                                     duplicateDifferenceCount: 2, differenceCount: 99]).total)
    }

    /** A result a conclude step already lowered carries its hidden counts beside the buckets: recorded, never taken off again. */
    @Test
    void aConcludedResultRecordsItsHiddenCountsWithoutLoweringTheBucketsAgain() {
        RunCounts c = RunCounts.ofCompareResult([missingInFile1Count: 3, missingInFile2Count: 5, ruleDifferenceCount: 7, duplicateDifferenceCount: 2,
                                                 differenceCount: 17, hiddenByBucket: [MISSING_FROM_FILE_1: 4, RULE: 1]], "R1", "WRITE_OUTPUT")
        assertEquals([3L, 5L, 7L, 2L, 17L, 5L], [c.missingInFile1, c.missingInFile2, c.rule, c.duplicate, c.total, c.hidden])
        assertEquals(hidden([MISSING_IN_FILE_1: 4L, RULE: 1L]), c.hiddenByBucket)
    }

    /** OC-1: an evaluate's findings are rule findings, never duplicates, and it has no sides. */
    @Test
    void anEvaluateIsSingleSidedAndItsFindingsAreRuleFindings() {
        RunCounts c = RunCounts.ofCompareResult([differenceCount: 12])
        assertEquals([false, 12L, 0L, 12L], [c.twoSided, c.rule, c.duplicate, c.total])
        assertFalse(c.toRunRowFields().containsKey("onlyInFile1Count"), "a single-sided run leaves its side counts absent")
        assertEquals([differenceCount: 12L, ruleDifferenceCount: 12L, duplicateDifferenceCount: 0L], c.toNotificationCounts())
    }

    @Test
    void verificationAndConclusionsMoveTheBucketsAndKeepTheSum() {
        RunCounts c = RunCounts.of(true, 10, 4, 6, 2)
        RunCounts verified = c.clearMissing(RunCounts.MISSING_IN_FILE_1, 3).appendMissing(RunCounts.MISSING_IN_FILE_2, 1)
        assertEquals([7L, 5L, 6L, 2L, 20L], [verified.missingInFile1, verified.missingInFile2, verified.rule, verified.duplicate, verified.total])
        RunCounts concluded = verified.hide([MISSING_FROM_FILE_1: 2, RULE: 1, DUPLICATE_IN_FILE_1: 1, DUPLICATE_IN_FILE_2: 1])
        assertEquals([5L, 5L, 5L, 0L, 15L, 5L], [concluded.missingInFile1, concluded.missingInFile2, concluded.rule, concluded.duplicate,
                                                 concluded.total, concluded.hidden])
        assertEquals(hidden([MISSING_IN_FILE_1: 2L, RULE: 1L, DUPLICATE: 2L]), concluded.hiddenByBucket)
        assertEquals(c, RunCounts.of(true, 10, 4, 6, 2), "every step returns a new record")
    }

    @Test
    void aStepThatTakesABucketBelowZeroIsALoggedBreakNeverAThrow() {
        RunCounts c = RunCounts.of(true, 2, 0, 1, 0)
        assertEquals(0L, c.clearMissing(RunCounts.MISSING_IN_FILE_1, 5, "R1").missingInFile1)
        assertEquals(0L, c.hide([RULE: 4], "R1").rule)
        assertNull(c.checkAgainst([MISSING_IN_FILE_1: 2L, RULE: 1L], "R1", "VERIFY"))
        String broke = c.checkAgainst([MISSING_IN_FILE_1: 2L, RULE: 3L], "R1", "VERIFY")
        assertNotNull(broke)
        assertTrue(broke.contains("RULE: record 1, rows 3") && broke.contains("VERIFY") && broke.contains("R1"), broke)
    }

    @Test
    void theRecordWritesTheSummaryRowAndNotificationKeysAsItHoldsThem() {
        RunCounts c = RunCounts.of(true, 3, 5, 7, 2).hide([MISSING_FROM_FILE_2: 1])
        assertEquals([totalDifferences: 16L, ruleDifferenceCount: 7L, duplicateDifferenceCount: 2L, onlyInFile1Count: 4L, onlyInFile2Count: 3L],
                c.toSummary())
        assertEquals([differenceCount: 16L, ruleDifferenceCount: 7L, duplicateDifferenceCount: 2L, onlyInFile1Count: 4L, onlyInFile2Count: 3L,
                      hiddenMissingInFile1Count: 0L, hiddenMissingInFile2Count: 1L, hiddenRuleCount: 0L, hiddenDuplicateCount: 0L],
                c.toRunRowFields())
    }

    /** A row that throws on a field it does not define (an entity value) is read through its defined fields. */
    private static class StrictRow extends LinkedHashMap<String, Object> {
        StrictRow(Map m) { super(m) }
        @Override Object get(Object key) { if (!containsKey(key)) throw new IllegalArgumentException("no field ${key}"); return super.get(key) }
        Map<String, Object> getMap() { return new LinkedHashMap<String, Object>(this) }
    }

    @Test
    void anEntityRowWithoutTheNewColumnsReadsThroughItsDefinedFields() {
        assertEquals(RunCounts.of(true, 2, 3, 0, 5), RunCounts.ofStored(new StrictRow([differenceCount: 10, onlyInFile1Count: 3, onlyInFile2Count: 2]), null))
    }

    /** The tile contract (design doc): the page reads these as-is; a single-sided run has no missing tiles. */
    @Test
    void theTileContractCarriesTheRecordAsIs() {
        assertEquals([total: 15L, twoSided: true, missingInFile1: 3L, missingInFile2: 4L, rule: 6L, duplicate: 2L, hidden: 1L,
                      hiddenByBucket: [MISSING_IN_FILE_1: 0L, MISSING_IN_FILE_2: 1L, RULE: 0L, DUPLICATE: 0L]],
                RunCounts.of(true, 3, 5, 6, 2).hide([MISSING_FROM_FILE_2: 1]).toContract())
        Map single = RunCounts.of(false, 0, 0, 12, 0).toContract()
        assertEquals([false, null, null, 12L, 12L], [single.twoSided, single.missingInFile1, single.missingInFile2, single.rule, single.total])
    }

    /** Decided 2026-11-29 (Aditi): a run stored before the record reads a computed fallback, no backfill. */
    @Test
    void anOldRowReadsAComputedFallback() {
        // the stored record round-trips
        RunCounts stored = RunCounts.of(true, 3, 5, 7, 2).hide([RULE: 1])
        assertEquals(stored, RunCounts.ofStored(stored.toRunRowFields(), null))
        // an old row: rule and duplicate from the document summary
        assertEquals(RunCounts.of(true, 3, 5, 7, 2), RunCounts.ofStored([differenceCount: 17, onlyInFile1Count: 5, onlyInFile2Count: 3],
                [ruleDifferenceCount: 7, duplicateDifferenceCount: 2]))
        // an old row with no summary: the duplicate count is what the total holds beyond the missing and rule counts
        assertEquals(RunCounts.of(true, 3, 5, 0, 9), RunCounts.ofStored([differenceCount: 17, onlyInFile1Count: 5, onlyInFile2Count: 3], null))
        // an old evaluate (no side counts): its findings are rule findings
        assertEquals(RunCounts.of(false, 0, 0, 12, 0), RunCounts.ofStored([differenceCount: 12], null))
        // hidden counts an old summary recorded
        assertEquals(hidden([MISSING_IN_FILE_1: 2L]), RunCounts.ofStored([differenceCount: 1, onlyInFile1Count: 0, onlyInFile2Count: 1],
                [conclusions: [hiddenByBucket: [MISSING_FROM_FILE_1: 2]]]).hiddenByBucket)
        // nothing at all
        assertEquals(RunCounts.of(false, 0, 0, 0, 0), RunCounts.ofStored(null, null))
        // a stored 0 is a count: a clean two-sided row stays two-sided, and its 0 is never replaced by the summary's
        assertEquals(RunCounts.of(true, 0, 0, 0, 6), RunCounts.ofStored([differenceCount: 6, onlyInFile1Count: 0, onlyInFile2Count: 0], null))
        assertEquals(RunCounts.of(true, 0, 0, 0, 0), RunCounts.ofStored([differenceCount: 0, onlyInFile1Count: 0, onlyInFile2Count: 0,
                ruleDifferenceCount: 0], [ruleDifferenceCount: 9, totalDifferences: 9]))
    }
}
