package darpan.query

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/** DAR-BE-452, no Moqui: which automation run makes its after-automation query schedules due, and the run it is stamped with. */
class QueryAfterRunUnitTests {
    private static final String OK = "AUT_STAT_SUCCESS"
    private static final String NO_DATA = "AUT_STAT_NO_DATA"

    private static Map run(List<List<String>> windows) {
        return [automationId: "A1", executionResults: windows.collect { [automationExecutionId: it[0], statusEnumId: it[1]] }]
    }

    @Test
    void aRunWhoseEveryWindowEndedCompleteIsStampedWithItsLastExecution() {
        assertEquals("AE:E1", QueryAfterRun.completeRunStamp(run([["E1", OK]])))
        assertEquals("AE:E3", QueryAfterRun.completeRunStamp(run([["E1", OK], ["E2", NO_DATA], ["E3", OK]])),
                "a window with no data still ended complete")
        assertEquals("AE:E2", QueryAfterRun.completeRunStamp(run([["E1", OK], ["E2", OK], ["E9", "AUT_STAT_SKIP_DUP"]])),
                "a window another execution already holds is not this run's")
    }

    @Test
    void aFailedCancelledOrUnfinishedWindowKeepsTheWholeRunFromFiring() {
        ["AUT_STAT_FAILED", "AUT_STAT_CANCELLED", "AUT_STAT_PENDING", "AUT_STAT_DEAD_LETTER", "AUT_STAT_RUNNING", null].each { String status ->
            assertNull(QueryAfterRun.completeRunStamp(run([["E1", OK], ["E2", status]])), "${status}")
        }
    }

    @Test
    void aRunThatDidNothingOrThrewNeverFires() {
        assertNull(QueryAfterRun.completeRunStamp(null), "the execution threw")
        assertNull(QueryAfterRun.completeRunStamp(run([])))
        assertNull(QueryAfterRun.completeRunStamp(run([["E9", "AUT_STAT_SKIP_DUP"]])), "a redelivered fire another execution runs")
        assertNull(QueryAfterRun.completeRunStamp(run([[null, OK]])), "no execution to stamp it with")
    }

    @Test
    void anSftpRunReportsItsOneExecutionFlat() {
        assertEquals("AE:S1", QueryAfterRun.completeRunStamp([automationExecutionId: "S1", statusEnumId: OK]))
        assertEquals("AE:S1", QueryAfterRun.completeRunStamp([automationExecutionId: "S1", statusEnumId: NO_DATA]))
        assertNull(QueryAfterRun.completeRunStamp([automationExecutionId: "S1", statusEnumId: "AUT_STAT_FAILED"]))
        assertNull(QueryAfterRun.completeRunStamp([automationExecutionId: "S1", statusEnumId: "AUT_STAT_CANCELLED"]))
    }
}
