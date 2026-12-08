package darpan.audit

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-460 (no Moqui). A peak period can hold an audit's due fire past its time, and the held run files under its own
 * fire's day: gorjana's "Sale Dec 1-23" started the 7 Dec fire on 8 Dec and filed it under 6 Dec, while the blank date
 * showed 7 Dec with no check run. heldMorning names the morning the held runs file under.
 */
class AuditHeldMorningTests {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")
    // gorjana's R7 automation on 8 Dec at 03:00 Los Angeles: the 7 Dec fire started at 01:40, the 8 Dec fire is due and
    // held until 9 Dec 01:30.
    private static final Instant NOW = la(8, 3, 0)

    private static Instant la(int day, int hour, int minute) { ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, LA).toInstant() }

    private static Timestamp ts(Instant i) { Timestamp.from(i) }

    private static Map automation(Map overrides = [:]) {
        [automationId: "100204", isActive: "Y", windowTimeZone: "America/Los_Angeles",
         nextScheduledFireTime: ts(la(8, 1, 30)), lastScheduledFireTime: ts(la(7, 1, 30))] + overrides
    }

    private static Closure<Timestamp> startsAt(Instant start) { { Map a -> ts(start) } }

    @Test
    void aHeldFireShowsTheMorningItsLastStartedFireFiledUnder() {
        assertEquals(LocalDate.of(2026, 12, 6), AuditReportGraph.heldMorning([automation()], NOW, startsAt(la(9, 1, 30))),
                "the 7 Dec fire reports 6 Dec")
    }

    @Test
    void aFireNotYetDueHoldsNothing() {
        // Before 01:30 the 8 Dec fire is not due: the schedule's own rule shows the right morning.
        assertNull(AuditReportGraph.heldMorning([automation()], la(8, 1, 0), startsAt(la(9, 1, 30))))
    }

    @Test
    void aDueFireTheSchedulerStartsNowIsNotHeld() {
        // Due, and its start is not after now: the next scan tick starts it (deferred by admission at most), no hold.
        assertNull(AuditReportGraph.heldMorning([automation()], NOW, startsAt(la(8, 1, 30))))
        assertNull(AuditReportGraph.heldMorning([automation()], NOW, startsAt(NOW)), "a start of exactly now is not later")
    }

    @Test
    void aPausedAutomationOrOneNeverStartedHoldsNothing() {
        assertNull(AuditReportGraph.heldMorning([automation(isActive: "N")], NOW, startsAt(la(9, 1, 30))))
        assertNull(AuditReportGraph.heldMorning([automation(lastScheduledFireTime: null)], NOW, startsAt(la(9, 1, 30))),
                "no fire started yet: no morning to name")
        assertNull(AuditReportGraph.heldMorning([automation(nextScheduledFireTime: null)], NOW, startsAt(la(9, 1, 30))))
        assertNull(AuditReportGraph.heldMorning([automation()], NOW, { Map a -> null }), "no start known")
        assertNull(AuditReportGraph.heldMorning([], NOW, startsAt(la(9, 1, 30))))
        assertNull(AuditReportGraph.heldMorning(null, NOW, startsAt(la(9, 1, 30))))
    }

    @Test
    void ofSeveralHeldAutomationsTheLatestMorningShows() {
        Map behind = automation(automationId: "100205", lastScheduledFireTime: ts(la(6, 1, 30)))
        Map unheld = automation(automationId: "100206", lastScheduledFireTime: ts(la(8, 1, 30)), nextScheduledFireTime: ts(la(9, 1, 30)))
        assertEquals(LocalDate.of(2026, 12, 6), AuditReportGraph.heldMorning([behind, automation(), unheld], NOW, startsAt(la(9, 1, 30))),
                "a held automation a day further behind does not pull the page back; one not due is not held")
    }

    @Test
    void theReportDayIsTheFiresDateInTheAutomationsZone() {
        // The 7 Dec 01:30 Los Angeles fire is 6 Dec 23:30 in Honolulu: read in Honolulu it is a 6 Dec fire, reporting 5 Dec.
        assertEquals(LocalDate.of(2026, 12, 5), AuditReportGraph.heldMorning([automation(windowTimeZone: "Pacific/Honolulu")],
                NOW, startsAt(la(9, 1, 30))))
    }
}
