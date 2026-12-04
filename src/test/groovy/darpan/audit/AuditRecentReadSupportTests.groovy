package darpan.audit

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-116 phase 1 / DAR-BE-122. HotWax OMS is read for the days since the last complete read;
 * the other systems for the whole period. A record only the other system holds is judged only when its own date is
 * in those days, so an older one, whose OMS twin may simply be older than the read, neither raises nor closes a finding.
 */
class AuditRecentReadSupportTests {

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")

    private static Timestamp at(String day) { Timestamp.from(LocalDate.parse(day).atStartOfDay(LA).toInstant()) }

    /**
     * DAR-BE-122 (Aditi 2026-10-24: "lookups that build on each other and only a complete one when explicitly asked"): a
     * run reads from the last day its checks covered with a complete run, re-reading that day; a check never run, or a
     * day outside the window, reads it all. The earliest of the checks' days, so no check misses a day.
     */
    @Test
    void theReadStartsAtTheLastDayEveryCheckCoveredAndReReadsIt() {
        Timestamp from = at("2026-10-01"), end = at("2026-10-24")
        assertEquals(at("2026-10-22"), AuditRecentReadSupport.incrementalStart(
                ["A": java.sql.Date.valueOf("2026-10-23"), "B": java.sql.Date.valueOf("2026-10-22")], ["A", "B"], from, end, LA))
        assertNull(AuditRecentReadSupport.incrementalStart(["A": java.sql.Date.valueOf("2026-10-23")], ["A", "B"], from, end, LA),
                "B never ran: read the whole window")
        assertNull(AuditRecentReadSupport.incrementalStart([:], ["A"], from, end, LA), "first run: read it all")
        assertEquals(at("2026-10-23"), AuditRecentReadSupport.incrementalStart(["A": java.sql.Date.valueOf("2026-10-30")], ["A"], from, end, LA),
                "covered past the window: re-read its last day")
        assertNull(AuditRecentReadSupport.incrementalStart(["A": java.sql.Date.valueOf("2026-10-01")], ["A"], from, end, LA),
                "the window's first day: that is the whole window")
    }

    /**
     * DAR-BE-455. A HotWax that cannot say what changed (New Era Caps: no orderStatusTimeline) has its window read from
     * lookbackDays before the recent start, never before the window: reaching the window's first day is the whole window.
     */
    @Test
    void aLookbackStartsDaysEarlierButNeverBeforeTheWindow() {
        Timestamp from = at("2026-11-01")
        assertEquals(at("2026-11-20"), AuditRecentReadSupport.lookbackStart(at("2026-11-27"), from, 7, LA))
        assertEquals(at("2026-11-17"), AuditRecentReadSupport.lookbackStart(at("2026-11-27"), from, 10, LA))
        assertEquals(at("2026-11-02"), AuditRecentReadSupport.lookbackStart(at("2026-11-09"), from, 7, LA), "one day inside the window")
        // Los Angeles left daylight time on Nov 1, 2026: a week back from Nov 8 is Nov 1's midnight, the window's start
        assertNull(AuditRecentReadSupport.lookbackStart(at("2026-11-08"), from, 7, LA), "reaches the window's first day: the whole window")
        assertNull(AuditRecentReadSupport.lookbackStart(at("2026-11-03"), from, 7, LA), "past it: the whole window, never before it")
        assertNull(AuditRecentReadSupport.lookbackStart(null, from, 7, LA), "a window read whole stays whole")
        assertEquals(at("2026-10-20"), AuditRecentReadSupport.lookbackStart(at("2026-10-27"), null, 7), "no window start: days back")
    }

    /** DAR-BE-455. Prod's New Era Caps connection predates the field: null (and zero, negative, unreadable) is 7 days. */
    @Test
    void aBlankZeroOrNegativeLookbackIsSevenDays() {
        Timestamp from = at("2026-11-01"), recent = at("2026-11-27")
        [null, 0, -2, "", "seven"].each {
            assertEquals(at("2026-11-20"), AuditRecentReadSupport.lookbackStart(recent, from, it, LA), "${it}")
            assertEquals(7, AuditRecentReadSupport.lookbackDays(it), "${it}")
        }
        assertEquals(1, AuditRecentReadSupport.lookbackDays(1))
        assertEquals(14, AuditRecentReadSupport.lookbackDays("14"))
    }

    /**
     * DAR-BE-455. Only a connection that answered "cannot" moves the window: the longest look-back among those, the window
     * marked so its changed read is skipped, and the reason in words. "Can" answers, or none, leave it exactly as it was.
     */
    @Test
    void onlyACannotAnswerMovesTheWindowAndMarksIt() {
        Map window = [childWindowStartDate: at("2026-11-01"), auditRecentReadStartDate: at("2026-11-27")]
        Map untouched = new LinkedHashMap(window)
        assertNull(AuditRecentReadSupport.applyChangedReadAnswers(window, []))
        assertNull(AuditRecentReadSupport.applyChangedReadAnswers(window, [[canReadChanged: true, lookbackDays: 7], null]))
        assertEquals(untouched, window, "a connection that can say what changed keeps today's read exactly")

        String reason = AuditRecentReadSupport.applyChangedReadAnswers(window,
                [[canReadChanged: true, lookbackDays: 30], [canReadChanged: false, lookbackDays: null], [canReadChanged: false, lookbackDays: 9]], LA)
        assertEquals("HotWax cannot say what changed; read 9 more days by order date", reason)
        assertEquals(at("2026-11-18"), window.auditRecentReadStartDate)
        assertTrue(window.auditChangedReadUnavailable as boolean)
        assertEquals(at("2026-11-15"), AuditRecentReadSupport.otherSideStart((Timestamp) window.auditRecentReadStartDate,
                (Timestamp) window.childWindowStartDate), "the other side reads from the new start, with its slack")

        Map early = [childWindowStartDate: at("2026-11-01"), auditRecentReadStartDate: at("2026-11-05")]
        assertEquals("HotWax cannot say what changed; read the whole window",
                AuditRecentReadSupport.applyChangedReadAnswers(early, [[canReadChanged: false, lookbackDays: 7]], LA))
        assertNull(early.auditRecentReadStartDate)
        Map whole = [childWindowStartDate: at("2026-11-01"), auditRecentReadStartDate: null]
        assertNull(AuditRecentReadSupport.applyChangedReadAnswers(whole, [[canReadChanged: false]]), "a whole-window read is left alone")
        assertNull(whole.auditChangedReadUnavailable)
    }

    @Test
    void aRecordDateIsReadInEveryShapeTheSourcesWrite() {
        LocalDate d = LocalDate.parse("2026-10-17")
        assertEquals(d, AuditRecordFacts.dayOf("2026-10-17", LA))                 // NetSuite TO_CHAR(trandate, 'YYYY-MM-DD')
        assertEquals(d, AuditRecordFacts.dayOf("10/17/2026", LA))                 // NetSuite bare trandate
        assertEquals(d, AuditRecordFacts.dayOf("2026-10-17T19:30:00Z", LA))       // Shopify createdAt, still the 17th in LA
        assertNull(AuditRecordFacts.dayOf("not a date", LA))
        assertNull(AuditRecordFacts.dayOf(null, LA))
    }

    /**
     * DAR-OPS-029 S99-016: the judged window reads a record's date with the same parser the finding facts use, so an epoch
     * millis, an offset timestamp or a "YYYY-MM-DD hh:mm" date is judged (it read "not judged", so it was neither raised
     * nor closed, while the finding card showed the same date).
     */
    @Test
    void theJudgedWindowReadsEveryDateShapeTheFactsRead() {
        Timestamp start = at("2026-10-16")
        String epochMillis = java.time.Instant.parse("2026-10-17T19:30:00Z").toEpochMilli().toString()
        assertTrue(AuditRecentReadSupport.judged([createdAt: epochMillis], "createdAt", start, LA), "epoch millis")
        assertTrue(AuditRecentReadSupport.judged([createdAt: "2026-10-17T12:30:00-07:00"], "createdAt", start, LA), "offset")
        assertTrue(AuditRecentReadSupport.judged([orderDate: "2026-10-17 08:15:00"], "orderDate", start, LA), "date and time")
        assertFalse(AuditRecentReadSupport.judged([orderDate: "2026-10-15 08:15:00"], "orderDate", start, LA))
    }

    @Test
    void anOtherSideOnlyRecordIsJudgedOnlyInsideTheRecentDays() {
        Timestamp start = at("2026-10-16")
        assertTrue(AuditRecentReadSupport.judged([tranDate: "2026-10-16"], "tranDate", start, LA))
        assertFalse(AuditRecentReadSupport.judged([tranDate: "2026-10-15"], "tranDate", start, LA))
        assertTrue(AuditRecentReadSupport.judged([tranDate: "10/20/2026"], "tranDate", start, LA))
        assertFalse(AuditRecentReadSupport.judged([tranDate: "2026-10-20"], null, start, LA), "no date field: not judged")
        assertFalse(AuditRecentReadSupport.judged([other: 1], "tranDate", start, LA), "no date on the record: not judged")
    }

    /** Live 2026-10-23: a month of NetSuite lines took 12 minutes, so the other side is narrowed too, with slack both ways. */
    @Test
    void theOtherSideReadsThreeDaysEarlierAndIsJudgedFromThreeDaysLater() {
        Timestamp recent = at("2026-10-16")
        assertEquals(at("2026-10-13"), AuditRecentReadSupport.otherSideStart(recent, at("2026-10-01")))
        assertEquals(at("2026-10-15"), AuditRecentReadSupport.otherSideStart(recent, at("2026-10-15")), "never before the window")
        assertEquals(at("2026-10-19"), AuditRecentReadSupport.judgedFrom(recent))
        assertFalse(AuditRecentReadSupport.judged([tranDate: "2026-10-18"], "tranDate", AuditRecentReadSupport.judgedFrom(recent), LA),
                "its OMS twin may be dated just before the OMS read")
        assertTrue(AuditRecentReadSupport.judged([tranDate: "2026-10-19"], "tranDate", AuditRecentReadSupport.judgedFrom(recent), LA))
    }

    /**
     * DAR-BE-157: a connector that reads its whole population whatever the window (windowed N) is never "recent only", even
     * under OMS. Otherwise an audit narrows the HotWax product sweep's start and drops every NetSuite-only item as
     * unjudged, so "missing in HotWax" could never be raised or closed.
     */
    @Test
    void anUnwindowedOmsEndpointIsNotRecentOnly() {
        assertFalse(AuditRecentReadSupport.readsRecentOnly("OMS_PRODUCTS_GQL", [windowed: false]))
        assertTrue(AuditRecentReadSupport.readsRecentOnly("OMS_GQL", [windowed: true]))
        assertTrue(AuditRecentReadSupport.readsRecentOnly("OMS_GQL", null), "no connector row: today's rule")
        assertFalse(AuditRecentReadSupport.readsRecentOnly("NETSUITE_SUITEQL", [windowed: true]))
    }

    /**
     * DAR-BE-320 (Aditi 2026-11-26: "no runs pull month to date on a daily run"). gorjana's one-sided NetSuite checks read
     * ~165k November lines every morning. A one-sided check's source reads from the recent start when its extractor can say
     * what changed in the window since then; a pair keeps today's reads, and HotWax OMS keeps its own rule.
     */
    @Test
    void aOneSidedNetsuiteCheckIsACandidateToReadByChangeAndPairsAreNot() {
        Map netsuite = [systemEnumId: "NETSUITE_SUITEQL", windowed: true]
        assertTrue(AuditRecentReadSupport.readsByChange(true, "NETSUITE_SUITEQL", netsuite, true, "orderLineId"))
        assertFalse(AuditRecentReadSupport.readsByChange(false, "NETSUITE_SUITEQL", netsuite, true, "orderLineId"),
                "a pair (Shopify and NetSuite, or OMS and NetSuite) keeps today's reads")
        assertFalse(AuditRecentReadSupport.readsByChange(true, "SHOPIFY_ORDERS", [windowed: true], false, "orderId"),
                "an extractor that cannot say what changed keeps the whole window")
        assertFalse(AuditRecentReadSupport.readsByChange(true, "NETSUITE_SUITEQL", netsuite, true, null),
                "no plain key: its open findings could not be read again by key")
        assertFalse(AuditRecentReadSupport.readsByChange(true, "NETSUITE_SUITEQL", [windowed: false], true, "id"),
                "a connector that reads its whole population whatever the window")
        assertFalse(AuditRecentReadSupport.readsByChange(true, "OMS_GQL", [windowed: true], true, "omsOrderId"),
                "HotWax OMS already reads recent (readsRecentOnly): unchanged")
        assertTrue(AuditRecentReadSupport.readsRecentOnly("OMS_GQL", [windowed: true]), "OMS unchanged")
        assertFalse(AuditRecentReadSupport.readsRecentOnly("NETSUITE_SUITEQL", [windowed: true]),
                "NetSuite is not recent-only: an OMS pair still reads it from otherSideStart, a Shopify pair for the whole window")
    }

    /**
     * DAR-BE-320. The read by change is the side's read (the new days are in it): answered, it is used as is; refused (a
     * query that reads other transactions, or HotWax statuses with no omsChangedStatusIds) or unanswerable, the side reads
     * the whole window; any other failure is the read failing, never a quiet fallback to a read of the whole month.
     */
    @Test
    void theReadByChangeIsTheSidesReadAndOnlyARefusalReadsTheWholeWindow() {
        Map<String, Object> window = [childWindowStartDate: at("2026-11-01"), childWindowEndDate: at("2026-11-26"),
                                      auditRecentReadStartDate: at("2026-11-24")]
        int asked = 0
        Map read = AuditRecentReadSupport.readByChangeFirst(window, true, { -> asked++; [fileLocation: "/tmp/ns-changed.json", recordCount: 3] })
        assertEquals("/tmp/ns-changed.json", read.changed.fileLocation)
        assertEquals(at("2026-11-01"), window.childWindowStartDate, "the run's window is left as it was")

        Map refused = AuditRecentReadSupport.readByChangeFirst(window, true, { ->
            throw new IllegalStateException("Not read by what changed: NetSuite query NS_R11 asks HotWax for each record's " +
                    "status, which changes there while no NetSuite stamp moves; set omsChangedStatusIds")
        })
        assertNull(refused.changed, "a query it cannot read by change keeps the whole window")
        assertTrue((refused.reason as String).contains("omsChangedStatusIds"), refused.reason as String)
        assertNull(AuditRecentReadSupport.readByChangeFirst(window, true, { -> null }).changed)

        IllegalStateException failed = assertThrows(IllegalStateException) {
            AuditRecentReadSupport.readByChangeFirst(window, true, { -> throw new IllegalStateException("HotWax changed orders read failed: 503") })
        }
        assertTrue(failed.message.contains("503"), "a failed read fails the side; it does not read the whole month instead")

        assertNull(AuditRecentReadSupport.readByChangeFirst(window, false, { -> asked++; [fileLocation: "x"] }).changed)
        assertNull(AuditRecentReadSupport.readByChangeFirst(window + [auditRecentReadStartDate: null], true, { -> asked++; [fileLocation: "x"] }).changed)
        assertEquals(1, asked, "nothing is read for a source that is no candidate, or on a full read")
    }
}
