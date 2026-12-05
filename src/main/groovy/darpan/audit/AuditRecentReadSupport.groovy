package darpan.audit

import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

/**
 * DAR-BE-116 / DAR-BE-122. An audit reads rate-limited HotWax OMS from its checks' last complete read (incrementalStart);
 * the other system of an OMS-paired check reads EDGE_SLACK_DAYS earlier and is judged from EDGE_SLACK_DAYS later.
 * DAR-BE-320: a one-sided check reads another system so too when its extractor can say what changed (readsByChange).
 */
class AuditRecentReadSupport {

    /**
     * Slack at the edge of the recent read: the other system is read this many days earlier than OMS, and a record only it
     * holds is judged from this many days later, so every judged record's twin, dated a little either side, was read.
     */
    static final int EDGE_SLACK_DAYS = 3


    /** Where the non-OMS side of an OMS-paired check starts reading: EDGE_SLACK_DAYS before the OMS read, never before the window. */
    static Timestamp otherSideStart(Timestamp recentStart, Timestamp windowStart) {
        Timestamp early = new Timestamp(recentStart.time - EDGE_SLACK_DAYS * 86_400_000L)
        return windowStart != null && windowStart.after(early) ? windowStart : early
    }

    /** From when a record only the non-OMS side holds is judged: EDGE_SLACK_DAYS after the OMS read starts. */
    static Timestamp judgedFrom(Timestamp recentStart) {
        return new Timestamp(recentStart.time + EDGE_SLACK_DAYS * 86_400_000L)
    }

    /**
     * DAR-BE-122. Where a window's read starts: the earliest of the checks' last covered days (lastCoveredByCheck: the
     * windowThruDate of each check's last complete run in the period), re-read; past the window, its last day. Null, the
     * whole window, when a check has no complete run yet or the start would be the window's own first day.
     */
    static Timestamp incrementalStart(Map<String, java.util.Date> lastCoveredByCheck, List<String> checkIds, Timestamp windowStart,
                                      Timestamp windowEnd, ZoneId zone) {
        if (checkIds.any { !lastCoveredByCheck.get(it) }) return null
        LocalDate last = checkIds.collect { new java.sql.Date(lastCoveredByCheck.get(it).time).toLocalDate() }.min()
        LocalDate windowLast = windowEnd.toInstant().atZone(zone).toLocalDate().minusDays(1)
        if (last.isAfter(windowLast)) last = windowLast
        Timestamp start = Timestamp.from(last.atStartOfDay(zone).toInstant())
        return start.after(windowStart) ? start : null
    }

    /** DAR-BE-455. A basis run recorded longer ago than this is no basis: darpan-hotwax deletes snapshots at 45 days. */
    static final int BASIS_MAX_AGE_DAYS = 40

    /**
     * DAR-BE-455 (review 2026-12-05). The complete runs a window can build on: those whose own window started on or before
     * the window's first day (windowFromDate, a tenant calendar day, against windowStartDay). A run that started later (a
     * play of Dec 4 only) did not cover the days before it, so it says nothing of them: neither where the read starts nor
     * whose change marks tell it what changed (its snapshot holds only orders from its own first day). A run with no
     * windowFromDate is kept. Pure.
     */
    static List<Map> runsFromWindowStart(Collection<Map> runs, LocalDate windowStartDay) {
        return (runs ?: []).findAll { Map r ->
            Object from = r.windowFromDate
            if (!(from instanceof java.util.Date) || windowStartDay == null) return true
            return !new java.sql.Date(((java.util.Date) from).time).toLocalDate().isAfter(windowStartDay)
        } as List<Map>
    }

    /**
     * DAR-BE-455. The basis of a window's recent read: each check's last complete run in the period (runs: AUDCS_RAN rows
     * with checkId, windowThruDate, runStamp, automationExecutionId, already runsFromWindowStart), the one that covered the
     * latest day, the later recorded on a tie, by its automationExecutionId; unique, in check order. Empty when a check has no
     * such run, its run names no execution (recorded before DAR-UI-072), or its run was recorded before staleBefore
     * (BASIS_MAX_AGE_DAYS: its snapshot may be gone): there is then no complete basis, and a side that needs its marks reads
     * its whole window (or, read by change, is sent none). Pure.
     */
    static List<String> basisExecutionIds(Collection<Map> runs, List<String> checkIds, java.util.Date staleBefore = null) {
        if (!checkIds) return []
        Map<String, Map> last = [:]
        (runs ?: []).each { Map r ->
            String checkId = r.checkId as String
            Map seen = last.get(checkId)
            if (seen == null || laterRun(r, seen)) last.put(checkId, r)
        }
        List<String> ids = []
        for (String checkId : checkIds) {
            Map run = last.get(checkId)
            String id = darpan.common.ValueSupport.normalize(run?.automationExecutionId)
            if (!id) return []
            if (staleBefore != null && compareDates(run.runStamp, staleBefore) < 0) return []
            if (!ids.contains(id)) ids.add(id)
        }
        return ids
    }

    private static boolean laterRun(Map a, Map b) {
        int byDay = compareDates(a.windowThruDate, b.windowThruDate)
        return byDay != 0 ? byDay > 0 : compareDates(a.runStamp, b.runStamp) > 0
    }

    private static int compareDates(Object a, Object b) {
        long x = a instanceof java.util.Date ? ((java.util.Date) a).time : Long.MIN_VALUE
        long y = b instanceof java.util.Date ? ((java.util.Date) b).time : Long.MIN_VALUE
        return x <=> y
    }

    /** DAR-BE-455. Why a window with a recent start reads whole after all: a basis read left a side no change mark. */
    static final String NO_BASIS_CHANGE_MARK = "no open-order snapshot from the last complete read: whole window"

    /**
     * DAR-BE-455. For a window with a recent start (auditRecentReadStartDate), the change marks its basis reads
     * (auditBasisExecutionIds) answered for each of markSides (side -> true for a recent-only side, HotWax; false for a side
     * read by change; each a side whose extract declares changeMarkSince); marksByExecution: execution id -> its side ->
     * [mark, connection] (AutomationRunRecords.parseChangeMarks; a bare string is a mark with no connection); connections:
     * the connection each side reads through today (AutomationSourceConfig.sideConfigIds). A side every basis execution holds
     * a mark for, read through today's connection, gets window.auditChangeMarks[side] = its marks (unique, in basis order).
     * A side without (none recorded, a basis read before the marks existed, no complete basis, or a mark another connection
     * answered: its snapshot is of that connection's orders):
     * - recent-only: the window reads whole (auditRecentReadStartDate null, no marks) and NO_BASIS_CHANGE_MARK is answered;
     * - read by change: it is sent none and keeps its recent start (review 2026-12-05): its extract refuses a read by change
     *   that needs a mark (CHANGED_READ_REFUSED), and the run's refusal fallback reads whole only then. A plain NetSuite
     *   query never answers a mark, and forcing it whole would read it whole every morning.
     * No markSides, or no recent start: the window is untouched.
     */
    static String applyChangeMarks(Map window, Map<String, Boolean> markSides, Map<String, Map> marksByExecution,
                                   Map<String, String> connections = null) {
        if (window?.auditRecentReadStartDate == null || !markSides) return null
        List<String> basis = ((window.auditBasisExecutionIds ?: []) as List).collect { darpan.common.ValueSupport.normalize(it) }
        Map<String, List<String>> bySide = [:]
        for (Map.Entry<String, Boolean> entry : markSides.entrySet()) {
            String side = entry.key
            String today = darpan.common.ValueSupport.normalize(connections?.get(side))
            List<String> marks = basis.collect { String id -> markOn(marksByExecution?.get(id)?.get(side), today) }
            if (basis && !marks.any { !it }) {
                bySide.put(side, marks.unique())
            } else if (entry.value == true) {
                window.auditRecentReadStartDate = null
                window.remove("auditChangeMarks")
                return NO_BASIS_CHANGE_MARK
            }
        }
        if (bySide) window.auditChangeMarks = bySide
        else window.remove("auditChangeMarks")
        return null
    }

    /** DAR-BE-455. A basis entry's mark when it was read through `connection` (both blank counts as the same); else null. */
    private static String markOn(Object entry, String connection) {
        String mark = darpan.common.ValueSupport.normalize(entry instanceof Map ? ((Map) entry).get("mark") : entry)
        String kept = entry instanceof Map ? darpan.common.ValueSupport.normalize(((Map) entry).get("connection")) : null
        return mark && kept == connection ? mark : null
    }

    /** DAR-BE-455. A side's basis change marks as changeMarkSince sends them (comma-joined); null when it has none. */
    static String changeMarkSince(Map window, String fileSide) {
        Object marks = window?.auditChangeMarks instanceof Map ? ((Map) window.auditChangeMarks).get(fileSide) : null
        List<String> list = marks instanceof Collection ? ((Collection) marks).collect { darpan.common.ValueSupport.normalize(it) }.findAll { it }.unique() : []
        return list ? list.join(",") : null
    }

    /**
     * True for a HotWax OMS endpoint, the system read from the last complete read, unless its connector reads the whole
     * population whatever the window (DAR-BE-157: windowed N, the product catalogue).
     */
    static boolean readsRecentOnly(String systemEnumId, Map connector) {
        if (connector?.windowed == false) return false
        return AuditAutomationSupport.rootSystem(systemEnumId) == "OMS"
    }

    /**
     * DAR-BE-320 (Aditi 2026-11-26: "no runs pull month to date on a daily run"). Whether a source that readsRecentOnly does
     * not cover may still be read from the recent start: only in a one-sided (EVALUATE) check, on a windowed connector, whose
     * extractor can read the window's records that changed since an instant (declares changedSince, as DAR-BE-356 asks of
     * HotWax) and whose compare key is a plain record field (keyField: the re-check reads open findings by it). Whether its
     * query can be read so is the extractor's own answer, asked first (readByChangeFirst). A pair keeps today's reads: an
     * OMS pair's other side reads from otherSideStart and is judged from judgedFrom; a pair of two other systems (Shopify and
     * NetSuite) keeps the whole window on both sides, as twins dated either side of a recent edge would read as missing.
     */
    static boolean readsByChange(boolean oneSided, String systemEnumId, Map connector, boolean declaresChangedSince, String keyField) {
        if (!oneSided || !declaresChangedSince || !keyField || connector?.windowed == false) return false
        return !readsRecentOnly(systemEnumId, connector)
    }

    /** DAR-BE-320. How an extractor's refusal to read a query by change begins (netsuite-darpan NsSuiteQlOrderSupport). */
    static final String CHANGED_READ_REFUSED = "Not read by what changed"

    /**
     * DAR-BE-320. For a source that readsByChange (candidate), its read by change IS its read: readChanged() answers the
     * window's records that could have moved since the recent start (the new days among them), whole orders, with what the
     * extractor folds in (NetSuite: lines in a live state, orders HotWax changed). Answered: [changed: that result]. When the
     * extractor refuses the query (a message starting CHANGED_READ_REFUSED) or cannot say (null), [changed: null, reason]:
     * the side reads its whole window as before. Any other failure is the side's read failing, thrown as such: reading the
     * whole window after a failed read would ask the same failing systems for far more.
     */
    static Map readByChangeFirst(Map<String, Object> window, boolean candidate, Closure readChanged) {
        if (!candidate || window?.auditRecentReadStartDate == null) return [changed: null]
        try {
            Map changed = (Map) readChanged.call()
            if (!changed?.fileLocation) return [changed: null, reason: "its extractor cannot say what changed"]
            return [changed: changed]
        } catch (Exception e) {
            if (!refused(e)) throw e
            return [changed: null, reason: e.message]
        }
    }

    /** DAR-BE-320. Whether a failed read by change was the extractor refusing the query, not a read that failed. */
    static boolean refused(Throwable e) {
        for (Throwable t = e; t != null; t = t.cause) {
            if (t.message?.contains(CHANGED_READ_REFUSED)) return true
        }
        return false
    }

    /** readsRecentOnly for a run or automation source, through its endpoint's connector row. */
    static boolean sourceReadsRecentOnly(def ec, def source) {
        String systemEnumId = darpan.common.ValueSupport.normalize(darpan.common.ValueSupport.readField(source, "systemEnumId"))
        Map connector = ec != null && systemEnumId ? darpan.reconciliation.automation.SourceSystemConnectorSupport.resolveBySystemEnumId(ec, systemEnumId) : null
        return readsRecentOnly(systemEnumId, connector)
    }

    /**
     * Whether a record only the other system holds is judged this run: its `dateField` names a day on or after
     * `judgedFrom`. No field, or no readable date on the record: not judged (it can be neither raised nor closed).
     */
    static boolean judged(Map record, String dateField, Timestamp judgedFrom, ZoneId zone) {
        if (!dateField || record == null) return false
        // DAR-OPS-029 S99-016: the finding facts' parser, so the window and the card read the same day.
        LocalDate day = AuditRecordFacts.dayOf(record.get(dateField), zone)
        return day != null && !day.isBefore(judgedFrom.toInstant().atZone(zone).toLocalDate())
    }
}
