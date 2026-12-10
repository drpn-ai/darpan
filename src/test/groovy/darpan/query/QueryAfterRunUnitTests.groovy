package darpan.query

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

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

    // ---- DAR-BE-463: an after-run schedule held to one weekday

    private static Timestamp utc(String iso) { return Timestamp.from(Instant.parse(iso)) }

    @Test
    void noDayMeansEveryRun() {
        assertTrue(QueryAfterRun.onRunDay(null, "UTC", utc("2026-12-04T12:00:00Z")))
        assertTrue(QueryAfterRun.onRunDay("", "UTC", utc("2026-12-04T12:00:00Z")))
    }

    @Test
    void aDayFiresOnlyOnThatWeekday() {
        assertTrue(QueryAfterRun.onRunDay("SAT", "UTC", utc("2026-12-05T12:00:00Z")), "5 December 2026 is a Saturday")
        assertFalse(QueryAfterRun.onRunDay("SAT", "UTC", utc("2026-12-04T12:00:00Z")))
        assertFalse(QueryAfterRun.onRunDay("SAT", "UTC", utc("2026-12-06T12:00:00Z")))
    }

    @Test
    void severalDaysFireOnAnyOfThem() {
        assertTrue(QueryAfterRun.onRunDay("MON,SAT", "UTC", utc("2026-12-05T12:00:00Z")))
        assertTrue(QueryAfterRun.onRunDay("MON,SAT", "UTC", utc("2026-12-07T12:00:00Z")), "7 December 2026 is a Monday")
        assertFalse(QueryAfterRun.onRunDay("MON,SAT", "UTC", utc("2026-12-04T12:00:00Z")))
    }

    @Test
    void daysAreReadInWeekOrderAndAllSevenIsEveryDay() {
        assertEquals("MON,SAT", QueryAfterRun.runDays("sat, mon"))
        assertEquals("MON,SAT", QueryAfterRun.runDays("SAT,MON,SAT"))
        assertNull(QueryAfterRun.runDays(null))
        assertNull(QueryAfterRun.runDays(" "))
        assertNull(QueryAfterRun.runDays("MON,TUE,WED,THU,FRI,SAT,SUN"), "every day")
        assertEquals("", QueryAfterRun.runDays("MON,FUNDAY"), "a word that is not a day: refused")
    }

    @Test
    void theWeekdayIsTheSchedulesOwnZones() {
        // 02:00 UTC on Saturday is still Friday evening in Chicago, and already Saturday morning in Kolkata
        Timestamp at = utc("2026-12-05T02:00:00Z")
        assertFalse(QueryAfterRun.onRunDay("SAT", "America/Chicago", at))
        assertTrue(QueryAfterRun.onRunDay("FRI", "America/Chicago", at))
        assertTrue(QueryAfterRun.onRunDay("SAT", "Asia/Kolkata", at))
        assertTrue(QueryAfterRun.onRunDay("SAT", null, at), "no zone stored: UTC")
        assertTrue(QueryAfterRun.onRunDay("SAT", "Not/AZone", at), "a zone it cannot read: UTC")
    }
}
