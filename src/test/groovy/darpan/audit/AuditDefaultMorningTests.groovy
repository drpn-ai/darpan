package darpan.audit

import org.junit.jupiter.api.Test

import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

import static org.junit.jupiter.api.Assertions.assertEquals

/**
 * DAR-BE-347 (no Moqui). A blank date shows the last morning that was reported, so the page never opens on a morning
 * with no runs ("0 of N checks ran" when nothing is wrong). DAR-BE-438: a morning's run reports the day before its fire
 * (it reads whole days, through yesterday), so once today's run has fired the page shows yesterday, and before it the
 * day before yesterday.
 */
class AuditDefaultMorningTests {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata")
    private static final LocalDate NOV_22 = LocalDate.of(2026, 11, 22)
    private static final LocalDate NOV_23 = LocalDate.of(2026, 11, 23)
    private static final LocalDate NOV_24 = LocalDate.of(2026, 11, 24)
    private static final Closure<Boolean> ANY_DAY = { LocalDate d -> true }

    private static ZonedDateTime la(int day, int hour, int minute) { ZonedDateTime.of(2026, 11, day, hour, minute, 0, 0, LA) }

    private static Closure<Boolean> month(int m) { { LocalDate d -> d.monthValue == m } }

    @Test
    void aRunReportsTheDayBeforeItsFire() {
        assertEquals(LocalDate.of(2026, 11, 30), AuditPeriods.reportDayOfFire(LocalDate.of(2026, 12, 1)),
                "the 1 Dec run closes November's last day")
        assertEquals(NOV_23, AuditPeriods.reportDayOfFire(NOV_24))
    }

    @Test
    void beforeTodaysRunShowsTheDayYesterdaysRunReported() {
        // Malbon, 2026-11-24 15:02 IST = 01:34 PST; its audit runs at 01:45 Los Angeles. The 23 Nov run reported 22 Nov.
        assertEquals(NOV_22, AuditReportGraph.defaultMorning(la(24, 1, 34), LA, "01:45", LA, true, false, ANY_DAY))
        assertEquals(NOV_22, AuditReportGraph.defaultMorning(la(24, 0, 0), LA, "01:45", LA, true, false, ANY_DAY),
                "the first minute of the tenant's day")
    }

    @Test
    void fromTheScheduledTimeShowsYesterday() {
        assertEquals(NOV_23, AuditReportGraph.defaultMorning(la(24, 1, 45), LA, "01:45", LA, true, false, ANY_DAY))
        assertEquals(NOV_23, AuditReportGraph.defaultMorning(la(24, 23, 59), LA, "01:45", LA, true, false, ANY_DAY))
    }

    @Test
    void todaysRunThatAlreadyReportedShowsYesterday() {
        assertEquals(NOV_23, AuditReportGraph.defaultMorning(la(24, 1, 0), LA, "01:45", LA, true, true, ANY_DAY),
                "a run filed under yesterday before the scheduled time (moved earlier) is shown")
    }

    @Test
    void anAuditOffScheduleShowsToday() {
        // Only plays file its reports, and a play reports on the day it is played.
        assertEquals(NOV_24, AuditReportGraph.defaultMorning(la(24, 1, 0), LA, "01:45", LA, false, false, ANY_DAY))
    }

    @Test
    void aPeriodWithNoReportedMorningYetShowsItsFirstDay() {
        // 1 Dec, 2026-12 asked for: its first report (1 Dec) comes with the 2 Dec run, so 1 Dec is the morning to show.
        assertEquals(LocalDate.of(2026, 12, 1),
                AuditReportGraph.defaultMorning(ZonedDateTime.of(2026, 12, 1, 0, 30, 0, 0, LA), LA, "01:45", LA, true, false, month(12)))
        assertEquals(LocalDate.of(2026, 12, 1),
                AuditReportGraph.defaultMorning(ZonedDateTime.of(2026, 12, 1, 9, 0, 0, 0, LA), LA, "01:45", LA, true, false, month(12)))
        assertEquals(LocalDate.of(2026, 12, 1),
                AuditReportGraph.defaultMorning(ZonedDateTime.of(2026, 12, 2, 1, 0, 0, 0, LA), LA, "01:45", LA, true, false, month(12)),
                "2 Dec before its run: 30 Nov (the last reported) is not December's")
    }

    @Test
    void theEndedPeriodShowsItsLastDayOnTheFirst() {
        // 1 Dec after the run, 2026-11 asked for: the 1 Dec run reported 30 Nov.
        assertEquals(LocalDate.of(2026, 11, 30),
                AuditReportGraph.defaultMorning(ZonedDateTime.of(2026, 12, 1, 9, 0, 0, 0, LA), LA, "01:45", LA, true, false, month(11)))
    }

    @Test
    void theScheduledTimeIsReadInTheScheduleZone() {
        // Tenant in IST, schedule 01:45 Los Angeles: 24 Nov's run fires at 01:45 PST on 24 Nov = 15:15 IST and reports 23 Nov.
        ZonedDateTime before = ZonedDateTime.of(2026, 11, 24, 15, 2, 0, 0, IST)
        ZonedDateTime after = ZonedDateTime.of(2026, 11, 24, 15, 20, 0, 0, IST)
        assertEquals(NOV_22, AuditReportGraph.defaultMorning(before, IST, "01:45", LA, true, false, ANY_DAY))
        assertEquals(NOV_23, AuditReportGraph.defaultMorning(after, IST, "01:45", LA, true, false, ANY_DAY))
    }
}
