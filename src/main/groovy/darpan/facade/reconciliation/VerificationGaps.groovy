package darpan.facade.reconciliation

import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-447 (4). Aditi 2026-12-02: "nothing should be left unchecked EVER". A verify lookup is asked once more when it
 * throws or does not answer ok; a pass that still could not check some records names the side it left unchecked on the
 * compare's result (uncheckedBySide), and the audit reads that side as partial: the check closes nothing and reads again
 * next run, where it used to be a complete run with rows "left as reported".
 */
class VerificationGaps {

    private static final Logger logger = LoggerFactory.getLogger(VerificationGaps)

    /** The compare result's key: side (FILE_1 / FILE_2, or ANY for every side) to the neutral reasons it was left unchecked. */
    static final String KEY = "uncheckedBySide"
    /**
     * DAR-BE-401 (Q1, Aditi 2026-12-09). The compare result's key for gaps that name their rows: side to [reasons, rowIds].
     * Those rows are absent from the run's verdicts (their findings stay open, the rest close); the read stays complete.
     */
    static final String ROWS_KEY = "uncheckedRowsBySide"
    private static final String ANY = "ANY"

    /** The attempt's answer, tried once more when the first try threw or did not answer ok; the second try's throw is the caller's. */
    static Map retryOnce(Closure attempt) {
        try {
            Object first = attempt.call()
            if (first instanceof Map && ((Map) first).get("ok") == true) return (Map) first
            logger.warn("Verify lookup did not answer ok ({}); asking once more", first instanceof Map ? ((Map) first).get("errors") : first)
        } catch (Exception e) {
            logger.warn("Verify lookup failed; asking once more", e)
        }
        return (Map) attempt.call()
    }

    /** Record that a pass left records on side (FILE_1 / FILE_2; null when it cannot tell, which is every side) unchecked. */
    static void note(Map compareResult, String side, String reason) {
        if (compareResult == null || !reason) return
        Map<String, List<String>> gaps = compareResult.get(KEY) instanceof Map ? (Map<String, List<String>>) compareResult.get(KEY) : [:]
        String key = side?.trim() ?: ANY
        List<String> reasons = gaps.get(key) ?: []
        if (!reasons.contains(reason)) reasons.add(reason)
        gaps.put(key, reasons)
        compareResult.put(KEY, gaps)
    }

    /** The missing-record lookup's per-side outcomes (MissingDiffVerificationSupport sideOutcomes): each side it left records unchecked on. */
    static void noteSideOutcomes(Map compareResult, Map sideOutcomes) {
        (sideOutcomes ?: [:]).each { Object side, Object outcome ->
            Object unchecked = outcome instanceof Map ? ((Map) outcome).get("unchecked") : null
            if (unchecked instanceof Number && ((Number) unchecked).longValue() > 0L) {
                // DAR-BE-415: the reason says why when the pass knows it (the alerts room's error line carries it)
                String why = ((Map) outcome).get("skipped") == "NO_COUNT" ? ": the run did not say how many records it read" : ""
                note(compareResult, side as String, "The missing-record lookup could not check ${unchecked} record(s)${why}.".toString())
            }
        }
    }

    /**
     * A pass's own unchecked reasons, on the side it looked up: `unchecked` (it cannot say which rows) and `uncheckedRows`
     * ([reason, rowIds], DAR-BE-401: only those rows stay open).
     */
    static void notePass(Map compareResult, String side, Map verification) {
        Object reasons = verification?.get("unchecked")
        if (reasons instanceof List) ((List) reasons).each { note(compareResult, side, it as String) }
        Object rows = verification?.get("uncheckedRows")
        if (rows instanceof List) ((List) rows).each { Object gap ->
            if (gap instanceof Map) noteRows(compareResult, side, ((Map) gap).get("reason") as String, (Collection) ((Map) gap).get("rowIds"))
        }
    }

    /** DAR-BE-401. A gap naming the rows it left unchecked; naming none, it is a gap for the whole side (note). */
    static void noteRows(Map compareResult, String side, String reason, Collection rowIds) {
        if (compareResult == null || !reason) return
        List<String> ids = (rowIds ?: []).collect { it?.toString()?.trim() }.findAll { it } as List<String>
        if (!ids) { note(compareResult, side, reason); return }
        Map<String, Map> gaps = compareResult.get(ROWS_KEY) instanceof Map ? (Map<String, Map>) compareResult.get(ROWS_KEY) : [:]
        Map gap = gaps.computeIfAbsent(side?.trim() ?: ANY) { [reasons: [], rowIds: []] }
        if (!((List) gap.reasons).contains(reason)) ((List) gap.reasons).add(reason)
        ids.each { if (!((List) gap.rowIds).contains(it)) ((List) gap.rowIds).add(it) }
        compareResult.put(ROWS_KEY, gaps)
    }

    /** DAR-BE-401. The reasons side's named rows were left unchecked: its own, then those that named no side. */
    static List<String> rowReasonsFor(Map compareResult, String side) {
        Object gaps = compareResult?.get(ROWS_KEY)
        if (!(gaps instanceof Map)) return []
        List<String> out = []
        [side, ANY].each { String key ->
            Object gap = ((Map) gaps).get(key)
            if (gap instanceof Map) ((List) (((Map) gap).get("reasons") ?: [])).each { if (!out.contains(it as String)) out.add(it as String) }
        }
        return out
    }

    /** DAR-BE-401. Every row a pass named as unchecked, on any side: absent from the run's verdicts. */
    static Set<String> uncheckedRowIds(Map compareResult) {
        Object gaps = compareResult?.get(ROWS_KEY)
        Set<String> out = new LinkedHashSet<String>()
        if (gaps instanceof Map) ((Map) gaps).values().each { Object gap ->
            if (gap instanceof Map) ((List) (((Map) gap).get("rowIds") ?: [])).each { out.add(it as String) }
        }
        return out
    }

    /** The reasons side's records were left unchecked: its own, then those that named no side. */
    static List<String> reasonsFor(Map compareResult, String side) {
        Object gaps = compareResult?.get(KEY)
        if (!(gaps instanceof Map)) return []
        List<String> out = []
        (((Map) gaps).get(side) ?: []).each { out.add(it as String) }
        (((Map) gaps).get(ANY) ?: []).each { if (!out.contains(it as String)) out.add(it as String) }
        return out
    }
}
