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

    /**
     * DAR-BE-455. A window builds on each check's last complete run in the period: the one that covered the latest day (the
     * later recorded on a tie, as a play the same morning), by its execution, once each. A check with no such run, or whose
     * run names no execution, leaves no complete basis.
     */
    @Test
    void theBasisIsEachChecksLastCompleteRunsExecution() {
        List<Map> runs = [[checkId: "A", windowThruDate: java.sql.Date.valueOf("2026-12-03"), runStamp: at("2026-12-04"), automationExecutionId: "E_DEC03"],
                          [checkId: "A", windowThruDate: java.sql.Date.valueOf("2026-12-04"), runStamp: at("2026-12-05"), automationExecutionId: "E_DEC04"],
                          [checkId: "A", windowThruDate: java.sql.Date.valueOf("2026-12-04"), runStamp: at("2026-12-04"), automationExecutionId: "E_PLAY_EARLIER"],
                          [checkId: "B", windowThruDate: java.sql.Date.valueOf("2026-12-04"), runStamp: at("2026-12-05"), automationExecutionId: "E_DEC04"]]
        assertEquals(["E_DEC04"], AuditRecentReadSupport.basisExecutionIds(runs, ["A", "B"]), "both checks ran in one execution: once")
        assertEquals(["E_DEC04", "E_C"], AuditRecentReadSupport.basisExecutionIds(runs +
                [[checkId: "C", windowThruDate: java.sql.Date.valueOf("2026-12-02"), runStamp: at("2026-12-03"), automationExecutionId: "E_C"]], ["A", "C"]))
        assertEquals([], AuditRecentReadSupport.basisExecutionIds(runs, ["A", "D"]), "D never ran complete")
        assertEquals([], AuditRecentReadSupport.basisExecutionIds(runs +
                [[checkId: "D", windowThruDate: java.sql.Date.valueOf("2026-12-04"), runStamp: at("2026-12-05"), automationExecutionId: null]], ["A", "D"]),
                "a run recorded before runs named their execution")
        assertEquals([], AuditRecentReadSupport.basisExecutionIds(runs, []))
    }

    /**
     * DAR-BE-455 (review 2026-12-05). A play of Dec 4 only, after the Dec 5 morning, ties on the last day covered and was
     * recorded later; its snapshot holds only orders from Dec 4. A run that did not read from the window's first day is no
     * basis, and does not move where the read starts either.
     */
    @Test
    void aNarrowPlayIsNeverABasis() {
        Map morning = [checkId: "A", windowFromDate: java.sql.Date.valueOf("2026-12-01"), windowThruDate: java.sql.Date.valueOf("2026-12-04"),
                       runStamp: at("2026-12-05"), automationExecutionId: "E_MORNING"]
        Map play = [checkId: "A", windowFromDate: java.sql.Date.valueOf("2026-12-04"), windowThruDate: java.sql.Date.valueOf("2026-12-04"),
                    runStamp: at("2026-12-06"), automationExecutionId: "E_PLAY_DEC04"]
        assertEquals(["E_PLAY_DEC04"], AuditRecentReadSupport.basisExecutionIds([morning, play], ["A"]), "unfiltered, the play wins the tie")
        List<Map> fromStart = AuditRecentReadSupport.runsFromWindowStart([morning, play], LocalDate.parse("2026-12-01"))
        assertEquals([morning], fromStart)
        assertEquals(["E_MORNING"], AuditRecentReadSupport.basisExecutionIds(fromStart, ["A"]))
        assertEquals([morning, play], AuditRecentReadSupport.runsFromWindowStart([morning, play], LocalDate.parse("2026-12-04")),
                "a window starting Dec 4 (a play of its own) may build on either")
        Map undated = [checkId: "B", windowThruDate: java.sql.Date.valueOf("2026-12-04")]
        assertEquals([undated], AuditRecentReadSupport.runsFromWindowStart([undated], LocalDate.parse("2026-12-01")), "no first day: kept")
    }

    /** DAR-BE-455 (review). A basis run older than BASIS_MAX_AGE_DAYS (darpan-hotwax deletes snapshots at 45) is no basis. */
    @Test
    void aStaleBasisRunIsNoBasis() {
        Map run = [checkId: "A", windowFromDate: java.sql.Date.valueOf("2026-10-01"), windowThruDate: java.sql.Date.valueOf("2026-10-20"),
                   runStamp: at("2026-10-21"), automationExecutionId: "E_OLD"]
        assertEquals(40, AuditRecentReadSupport.BASIS_MAX_AGE_DAYS)
        assertEquals(["E_OLD"], AuditRecentReadSupport.basisExecutionIds([run], ["A"], at("2026-10-20")))
        assertEquals([], AuditRecentReadSupport.basisExecutionIds([run], ["A"], at("2026-10-22")), "recorded before the cut-off")
        assertEquals([], AuditRecentReadSupport.basisExecutionIds([run + [runStamp: null]], ["A"], at("2026-10-22")), "no stamp: not trusted")
    }

    /**
     * DAR-BE-455 (Aditi 2026-12-05: no status timeline). A side read from the recent start is told what changed from the
     * change marks its basis reads answered: each basis execution's mark for the side, once each, comma-joined when sent.
     */
    @Test
    void theBasisReadsChangeMarksAreGatheredPerSide() {
        Map window = [auditRecentReadStartDate: at("2026-12-04"), childWindowStartDate: at("2026-12-01"), auditBasisExecutionIds: ["E1", "E2"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(window, [FILE_1: true, FILE_2: false],
                [E1: [FILE_1: "SNAP_A", FILE_2: "SNAP_X"], E2: [FILE_1: "SNAP_B", FILE_2: "SNAP_X"]]))
        assertEquals(at("2026-12-04"), window.auditRecentReadStartDate, "the recent read stands")
        assertEquals([FILE_1: ["SNAP_A", "SNAP_B"], FILE_2: ["SNAP_X"]], window.auditChangeMarks)
        assertEquals("SNAP_A,SNAP_B", AuditRecentReadSupport.changeMarkSince(window, "FILE_1"))
        assertEquals("SNAP_X", AuditRecentReadSupport.changeMarkSince(window, "FILE_2"))
        assertNull(AuditRecentReadSupport.changeMarkSince(window, "FILE_3"))
        assertNull(AuditRecentReadSupport.changeMarkSince([:], "FILE_1"))
    }

    /**
     * DAR-BE-455. A basis read without a mark for a recent-only (HotWax) side (read before the marks existed: the first
     * morning after the release; or its extract answered none) reads the whole window, once, and says so.
     */
    @Test
    void aBasisReadWithoutAChangeMarkReadsTheWholeWindow() {
        Map window = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1", "E2"], auditChangeMarks: [FILE_1: ["STALE"]]]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(window, [FILE_1: true],
                [E1: [FILE_1: "SNAP_A"], E2: [:]]))
        assertNull(window.auditRecentReadStartDate, "the whole window")
        assertNull(window.auditChangeMarks)
        assertEquals("no open-order snapshot from the last complete read: whole window", AuditRecentReadSupport.NO_BASIS_CHANGE_MARK)

        Map unknown = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1", "E_GONE"]]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(unknown, [FILE_1: true], [E1: [FILE_1: "SNAP_A"]]))
        Map noBasis = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: []]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(noBasis, [FILE_1: true], [:]),
                "no complete basis (a check's run names no execution)")
        Map otherSide = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(otherSide, [FILE_2: true], [E1: [FILE_1: "SNAP_A"]]),
                "a mark for the other side is not this side's")
    }

    /**
     * DAR-BE-455 (review 2026-12-05). A side read by change (NetSuite) whose basis has no mark keeps its recent start and is
     * sent none: its extract refuses only a query that needs one, and the run reads whole only on that refusal. A plain
     * query never answers a mark; forcing it whole would read it whole every morning. With marks, it gets them.
     */
    @Test
    void aSideReadByChangeWithoutABasisMarkKeepsItsRecentStart() {
        Map window = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(window, [FILE_1: false], [E1: [:]]))
        assertEquals(at("2026-12-04"), window.auditRecentReadStartDate, "the read by change stands")
        assertNull(window.auditChangeMarks)
        assertNull(AuditRecentReadSupport.changeMarkSince(window, "FILE_1"), "sent none")
        Map noBasis = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: []]
        assertNull(AuditRecentReadSupport.applyChangeMarks(noBasis, [FILE_1: false], [:]))
        assertEquals(at("2026-12-04"), noBasis.auditRecentReadStartDate)
        Map marked = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(marked, [FILE_1: false], [E1: [FILE_1: "SNAP_A"]]))
        assertEquals("SNAP_A", AuditRecentReadSupport.changeMarkSince(marked, "FILE_1"))
        // a recent-only side without one still reads whole, whatever the side read by change has
        Map pair = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(pair, [FILE_1: false, FILE_2: true],
                [E1: [FILE_1: "SNAP_A"]]))
        assertNull(pair.auditRecentReadStartDate)
        assertNull(pair.auditChangeMarks)
    }

    /**
     * DAR-BE-455 (review 2026-12-05). A mark is only good for the connection that answered it (its snapshot is of that
     * connection's orders). A side reading through another connection today has no mark: a recent-only side reads whole, a
     * side read by change is sent none.
     */
    @Test
    void aMarkFromAnotherConnectionIsNoMark() {
        Map<String, Map> marks = [E1: [FILE_1: [mark: "SNAP_A", connection: "CFG_OLD"], FILE_2: [mark: "SNAP_N", connection: "NS_1"]]]
        Map same = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(same, [FILE_1: true], marks, [FILE_1: "CFG_OLD"]))
        assertEquals("SNAP_A", AuditRecentReadSupport.changeMarkSince(same, "FILE_1"))
        Map moved = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(moved, [FILE_1: true], marks, [FILE_1: "CFG_NEW"]))
        assertNull(moved.auditRecentReadStartDate, "the HotWax side's connection changed: whole window")
        Map byChange = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(byChange, [FILE_2: false], marks, [FILE_2: "NS_2"]))
        assertEquals(at("2026-12-04"), byChange.auditRecentReadStartDate)
        assertNull(AuditRecentReadSupport.changeMarkSince(byChange, "FILE_2"), "read by change through another connection: sent none")
        Map unnamed = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertEquals(AuditRecentReadSupport.NO_BASIS_CHANGE_MARK, AuditRecentReadSupport.applyChangeMarks(unnamed, [FILE_1: true],
                [E1: [FILE_1: [mark: "SNAP_A"]]], [FILE_1: "CFG_1"]), "a mark kept with no connection is not today's connection's")
    }

    /** DAR-BE-455. No side needs marks (none declares changeMarkSince), or the window reads whole already: untouched. */
    @Test
    void aWindowWithNoSideNeedingMarksIsUntouched() {
        Map window = [auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(window, [:], [:]))
        assertEquals([auditRecentReadStartDate: at("2026-12-04"), auditBasisExecutionIds: ["E1"]], window)
        Map whole = [auditRecentReadStartDate: null, auditBasisExecutionIds: ["E1"]]
        assertNull(AuditRecentReadSupport.applyChangeMarks(whole, [FILE_1: true], [:]))
        assertFalse(whole.containsKey("auditChangeMarks"))
    }
}
