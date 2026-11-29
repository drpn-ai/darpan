package darpan.reconciliation.core

import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-404. A run's difference counts as one record, built once at COMPARE and carried through every step that changes
 * them (verification clears or appends missing rows, conclusions HIDE findings), so every reader shows the same numbers
 * and conservation can be checked after each step. Design: docs/superpowers/specs/2026-11-29-dar-be-404-run-counts-record-design.md.
 *
 * <p>The four buckets are disjoint and hold the SHOWN findings; {@link #getTotal} is their sum, never stored apart from
 * them. Hidden findings are counted per bucket beside them, outside the total. A single-sided run (an evaluate, which never
 * checked a second side) has no missing buckets: {@link #twoSided} is false and its findings are {@code rule}.</p>
 *
 * <p>Naming: {@code missingInFile2} is present only in file 1 (the stored {@code onlyInFile1Count}), and the reverse.</p>
 *
 * <p>Immutable: every step returns a new record. A step that would take a bucket below 0, or a total that disagrees with
 * what a step counted, is a conservation break: logged at WARN with the run and step, clamped, and never fails the run.</p>
 */
final class RunCounts {
    private static final Logger logger = LoggerFactory.getLogger(RunCounts)

    static final String MISSING_IN_FILE_1 = "MISSING_IN_FILE_1"
    static final String MISSING_IN_FILE_2 = "MISSING_IN_FILE_2"
    static final String RULE = "RULE"
    static final String DUPLICATE = "DUPLICATE"
    static final List<String> BUCKETS = [MISSING_IN_FILE_1, MISSING_IN_FILE_2, RULE, DUPLICATE].asImmutable()

    final boolean twoSided
    final long missingInFile1
    final long missingInFile2
    final long rule
    final long duplicate
    /** Hidden findings per bucket (every key of {@link #BUCKETS}), outside the total. */
    final Map<String, Long> hiddenByBucket

    private RunCounts(boolean twoSided, long missingInFile1, long missingInFile2, long rule, long duplicate, Map<String, Long> hidden) {
        this.twoSided = twoSided
        this.missingInFile1 = twoSided ? missingInFile1 : 0L
        this.missingInFile2 = twoSided ? missingInFile2 : 0L
        this.rule = rule
        this.duplicate = duplicate
        Map<String, Long> h = new LinkedHashMap<String, Long>()
        BUCKETS.each { String b -> h.put(b, (hidden?.get(b) ?: 0L) as long) }
        this.hiddenByBucket = Collections.unmodifiableMap(h)
    }

    static RunCounts of(boolean twoSided, long missingInFile1, long missingInFile2, long rule, long duplicate,
                        Map<String, Long> hiddenByBucket = [:]) {
        return new RunCounts(twoSided, missingInFile1, missingInFile2, rule, duplicate, hiddenByBucket)
    }

    long getTotal() { return missingInFile1 + missingInFile2 + rule + duplicate }

    long getHidden() { return (hiddenByBucket.values().sum(0L) ?: 0L) as long }

    long count(String bucket) {
        switch (bucket) {
            case MISSING_IN_FILE_1: return missingInFile1
            case MISSING_IN_FILE_2: return missingInFile2
            case RULE: return rule
            case DUPLICATE: return duplicate
            default: throw new IllegalArgumentException("Unknown count bucket ${bucket}")
        }
    }

    /**
     * The record a compare result describes: missingInFile1/2Count (else onlyInFile2/1Count), ruleDifferenceCount,
     * duplicateDifferenceCount. A result with neither side's count is single-sided (an evaluate): all of its findings are
     * rule findings. Its differenceCount is checked against the buckets (a break is logged, the buckets win).
     */
    static RunCounts ofCompareResult(Map result, String runId = null, String step = "COMPARE") {
        Long m1 = longOrNull(first(result, "missingInFile1Count", "onlyInFile2Count"))
        Long m2 = longOrNull(first(result, "missingInFile2Count", "onlyInFile1Count"))
        Long total = longOrNull(result?.get("differenceCount"))
        long duplicate = longOrNull(result?.get("duplicateDifferenceCount")) ?: 0L
        RunCounts counts
        if (m1 == null && m2 == null) {
            Long ruleOnly = longOrNull(result?.get("ruleDifferenceCount"))
            counts = of(false, 0L, 0L, ruleOnly != null ? ruleOnly : Math.max(0L, (total ?: 0L) - duplicate), duplicate)
        } else {
            counts = of(true, m1 ?: 0L, m2 ?: 0L, longOrNull(result?.get("ruleDifferenceCount")) ?: 0L, duplicate)
        }
        // the hidden counts a conclude step recorded on the result (its buckets are already lowered by them)
        if (result?.get("hiddenByBucket") instanceof Map) {
            counts = of(counts.twoSided, counts.missingInFile1, counts.missingInFile2, counts.rule, counts.duplicate,
                    fromConclusionBuckets((Map) result.get("hiddenByBucket")))
        }
        if (total != null) counts.checkTotal(total, runId, step)
        return counts
    }

    /**
     * DAR-BE-404, decided by Aditi 2026-11-29: a run stored before the record has no rule, duplicate or hidden columns;
     * they are computed here when read, never backfilled. Stored columns first; else the result document's summary; else
     * the duplicate count is what differenceCount holds beyond the missing and rule counts (RunNotificationVoice's rule,
     * moved here). {@code row} and {@code summary} may be null.
     */
    static RunCounts ofStored(Map row, Map summary) {
        // an entity value throws on a field its entity does not define: read its defined fields only
        if (row != null && row.metaClass.respondsTo(row, "getMap")) row = (Map) row.getMap()
        // a stored 0 is a count: each value falls back to the summary only when the row has none (never `?:`)
        Long m1 = firstLong(longOrNull(first(row, "onlyInFile2Count")), longOrNull(first(summary, "missingInFile1Count", "onlyInFile2Count")))
        Long m2 = firstLong(longOrNull(first(row, "onlyInFile1Count")), longOrNull(first(summary, "missingInFile2Count", "onlyInFile1Count")))
        Long total = firstLong(longOrNull(first(row, "differenceCount")), longOrNull(first(summary, "totalDifferences", "differenceCount")))
        Long rule = firstLong(longOrNull(first(row, "ruleDifferenceCount")), longOrNull(first(summary, "ruleDifferenceCount")))
        Long duplicate = firstLong(longOrNull(first(row, "duplicateDifferenceCount")), longOrNull(first(summary, "duplicateDifferenceCount")))
        boolean twoSided = m1 != null || m2 != null
        long missing = (m1 ?: 0L) + (m2 ?: 0L)
        if (!twoSided && rule == null) rule = Math.max(0L, (total ?: 0L) - (duplicate ?: 0L))
        if (duplicate == null) duplicate = Math.max(0L, (total ?: 0L) - missing - (rule ?: 0L))
        Map<String, Long> hidden = [:]
        if (row != null && BUCKETS.any { longOrNull(row.get(hiddenColumn(it))) != null }) {
            BUCKETS.each { String b -> hidden.put(b, longOrNull(row.get(hiddenColumn(b))) ?: 0L) }
        } else if (summary?.get("conclusions") instanceof Map && ((Map) summary.conclusions).get("hiddenByBucket") instanceof Map) {
            hidden = fromConclusionBuckets((Map) ((Map) summary.conclusions).hiddenByBucket)
        }
        return of(twoSided, m1 ?: 0L, m2 ?: 0L, rule ?: 0L, duplicate, hidden)
    }

    /** Verification cleared {@code n} missing rows from one side (MISSING_IN_FILE_1 or MISSING_IN_FILE_2). */
    RunCounts clearMissing(String bucket, long n, String runId = null, String step = "VERIFY") {
        requireMissing(bucket)
        if (!twoSided || n == 0L) return this
        long left = count(bucket) - n
        if (left < 0L) breakLogged(runId, step, "cleared ${n} ${bucket} rows but the record held ${count(bucket)}")
        return withBucket(bucket, Math.max(0L, left))
    }

    /** Verification appended {@code n} missing rows on one side (the exchange-pair pass). */
    RunCounts appendMissing(String bucket, long n) {
        requireMissing(bucket)
        if (!twoSided || n == 0L) return this
        return withBucket(bucket, count(bucket) + n)
    }

    /**
     * Conclusions hid findings: {@code hiddenByBucket} in RunConclusionSupport's keys (MISSING_FROM_FILE_1/2, RULE,
     * DUPLICATE_IN_FILE_1/2). Each bucket loses what was hidden from it and gains it as hidden.
     */
    RunCounts hide(Map hiddenByConclusionBucket, String runId = null) {
        Map<String, Long> hidden = fromConclusionBuckets(hiddenByConclusionBucket)
        if (hidden.values().every { it == 0L }) return this
        Map<String, Long> shown = [:]
        BUCKETS.each { String b ->
            long left = count(b) - hidden[b]
            if (left < 0L) breakLogged(runId, "CONCLUDE", "hid ${hidden[b]} ${b} findings but the record held ${count(b)}")
            shown.put(b, Math.max(0L, left))
        }
        Map<String, Long> allHidden = [:]
        BUCKETS.each { String b -> allHidden.put(b, hiddenByBucket[b] + hidden[b]) }
        return of(twoSided, shown[MISSING_IN_FILE_1], shown[MISSING_IN_FILE_2], shown[RULE], shown[DUPLICATE], allHidden)
    }

    /**
     * The conservation check after a step: the shown findings the step left, counted per bucket, against the record.
     * Returns the break (null when they agree) and logs it at WARN; never throws.
     */
    String checkAgainst(Map<String, Long> shownByBucket, String runId, String step) {
        List<String> off = BUCKETS.findAll { String b -> shownByBucket?.containsKey(b) && (shownByBucket.get(b) as long) != count(b) }
        if (off.isEmpty()) return null
        return breakLogged(runId, step, off.collect { "${it}: record ${count(it)}, rows ${shownByBucket.get(it)}" }.join("; "))
    }

    /** The total a step reported, against the record's; a break is logged, never thrown. */
    String checkTotal(long reportedTotal, String runId, String step) {
        if (reportedTotal == total) return null
        return breakLogged(runId, step, "reported total ${reportedTotal}, buckets sum to ${total}")
    }

    /** The result document's summary keys, as the record holds them. */
    Map<String, Object> toSummary() {
        Map<String, Object> out = [totalDifferences: total, ruleDifferenceCount: rule, duplicateDifferenceCount: duplicate] as Map<String, Object>
        if (twoSided) out.putAll([onlyInFile1Count: missingInFile2, onlyInFile2Count: missingInFile1])
        return out
    }

    /** The ReconciliationRunResult columns, as the record holds them. A single-sided run leaves the side counts absent. */
    Map<String, Object> toRunRowFields() {
        Map<String, Object> out = [differenceCount: total, ruleDifferenceCount: rule, duplicateDifferenceCount: duplicate] as Map<String, Object>
        if (twoSided) out.putAll([onlyInFile1Count: missingInFile2, onlyInFile2Count: missingInFile1])
        BUCKETS.each { String b -> out.put(hiddenColumn(b), hiddenByBucket[b]) }
        return out
    }

    /**
     * The tile contract (design doc, "Tile contract"): get#GeneratedOutputDifferences' {@code counts} and every descriptor's.
     * A single-sided run has no missing tiles: its missing counts are null.
     */
    Map<String, Object> toContract() {
        return [total         : total, twoSided: twoSided,
                missingInFile1: twoSided ? missingInFile1 : null, missingInFile2: twoSided ? missingInFile2 : null,
                rule          : rule, duplicate: duplicate, hidden: hidden,
                hiddenByBucket: new LinkedHashMap<String, Long>(hiddenByBucket)] as Map<String, Object>
    }

    /** The counts RunNotificationVoice classifies, as the record holds them. */
    Map<String, Object> toNotificationCounts() {
        Map<String, Object> out = [differenceCount: total, ruleDifferenceCount: rule, duplicateDifferenceCount: duplicate] as Map<String, Object>
        if (twoSided) out.putAll([onlyInFile1Count: missingInFile2, onlyInFile2Count: missingInFile1])
        return out
    }

    static String hiddenColumn(String bucket) {
        switch (bucket) {
            case MISSING_IN_FILE_1: return "hiddenMissingInFile1Count"
            case MISSING_IN_FILE_2: return "hiddenMissingInFile2Count"
            case RULE: return "hiddenRuleCount"
            case DUPLICATE: return "hiddenDuplicateCount"
            default: throw new IllegalArgumentException("Unknown count bucket ${bucket}")
        }
    }

    @Override
    boolean equals(Object other) {
        if (!(other instanceof RunCounts)) return false
        RunCounts o = (RunCounts) other
        return twoSided == o.twoSided && missingInFile1 == o.missingInFile1 && missingInFile2 == o.missingInFile2 &&
                rule == o.rule && duplicate == o.duplicate && hiddenByBucket == o.hiddenByBucket
    }

    @Override
    int hashCode() { return Objects.hash(twoSided, missingInFile1, missingInFile2, rule, duplicate, hiddenByBucket) }

    @Override
    String toString() {
        return "RunCounts(total ${total}: missingInFile1 ${missingInFile1}, missingInFile2 ${missingInFile2}, rule ${rule}, " +
                "duplicate ${duplicate}${twoSided ? '' : ', single-sided'}; hidden ${hiddenByBucket})"
    }

    private RunCounts withBucket(String bucket, long value) {
        return of(twoSided, bucket == MISSING_IN_FILE_1 ? value : missingInFile1, bucket == MISSING_IN_FILE_2 ? value : missingInFile2,
                rule, duplicate, hiddenByBucket)
    }

    private static void requireMissing(String bucket) {
        if (bucket != MISSING_IN_FILE_1 && bucket != MISSING_IN_FILE_2) throw new IllegalArgumentException("${bucket} is not a missing bucket")
    }

    /** RunConclusionSupport's hidden keys (MISSING_FROM_FILE_1 is missing from file 1) in this record's buckets. */
    private static Map<String, Long> fromConclusionBuckets(Map raw) {
        Map<String, Long> out = [:]
        BUCKETS.each { out.put(it, 0L) }
        (raw ?: [:]).each { Object k, Object v ->
            String key = k?.toString()
            long n = longOrNull(v) ?: 0L
            if (key == "MISSING_FROM_FILE_1" || key == MISSING_IN_FILE_1) out[MISSING_IN_FILE_1] += n
            else if (key == "MISSING_FROM_FILE_2" || key == MISSING_IN_FILE_2) out[MISSING_IN_FILE_2] += n
            else if (key == RULE) out[RULE] += n
            else if (key?.startsWith("DUPLICATE")) out[DUPLICATE] += n
        }
        return out
    }

    private static String breakLogged(String runId, String step, String detail) {
        String message = "Run ${runId ?: '(no id)'} counts conservation broke at ${step}: ${detail}".toString()
        logger.warn(message)
        return message
    }

    private static Long firstLong(Long stored, Long fallback) { return stored != null ? stored : fallback }

    private static Object first(Map m, String... keys) {
        if (m == null) return null
        for (String k : keys) { if (m.get(k) != null) return m.get(k) }
        return null
    }

    private static Long longOrNull(Object raw) {
        if (raw == null) return null
        if (raw instanceof Number) return ((Number) raw).longValue()
        String text = raw.toString().trim()
        return text.isLong() ? text.toLong() : null
    }
}
