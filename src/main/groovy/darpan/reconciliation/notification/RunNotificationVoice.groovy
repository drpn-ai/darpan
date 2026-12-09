package darpan.reconciliation.notification

import darpan.reconciliation.core.RunCounts
import java.time.DayOfWeek
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns a completed run's counts into a verdict bucket and, in later stages, into the Google Chat
 * message text. Deliberately free of Moqui and I/O so it runs in the fast unitTest pool.
 */
class RunNotificationVoice {

    static final String BUCKET_ISSUES = "ISSUES"
    static final String BUCKET_CLEAN = "CLEAN"
    static final String BUCKET_EVEN_SPLIT = "EVEN_SPLIT"
    static final String BUCKET_ONE_SIDED = "ONE_SIDED"
    static final String BUCKET_VALUE_DRIFT = "VALUE_DRIFT"
    static final String BUCKET_MIXED = "MIXED"
    /** OC54: the only differences are records under a key repeated on its side. */
    static final String BUCKET_DUPLICATES = "DUPLICATES"

    /**
     * Fraction of the larger missing count that the smaller must reach to read as an even split.
     * Arbitrary, and gates a copy variant only — it must never affect a number the operator acts on.
     */
    static final double EVEN_SPLIT_FLOOR = 0.8d

    /**
     * DAR-BE-312: the pools the message draws its lines from. The words are data: EmailCopyBlock rows of DARPAN_RUN_VOICE,
     * one block per pool, one line per entry (data/RunVoiceSeedData.xml ships them, with each pool's writing rules), editable
     * in production. The notification service reads them (RunVoiceCopy.pools) and passes them in the model as
     * {@code voicePools}, pool id -> lines, so this class stays free of Moqui. A pool the model lacks yields no line: the
     * headline and the frame have last-resort words, the closers and the reading are left out.
     */
    static final String CLEAN_HEADLINE = "clean.headline"
    static final String CLEAN_TAIL = "clean.tail"
    static final String TIME_EARLY = "time.early"
    static final String TIME_FRIDAY = "time.friday"
    static final String TIME_MONDAY = "time.monday"
    static final String TIME_MIDDAY = "time.midday"
    static final String TIME_LATE = "time.late"
    static final String TIME_WEEKEND = "time.weekend"
    static final String SHAPE_FRAME = "shape.frame"
    static final String DIAGNOSIS_ONE_SIDED = "diagnosis.onesided"
    static final String DIAGNOSIS_EVEN_SPLIT = "diagnosis.evensplit"
    static final String DIAGNOSIS_VALUE_DRIFT = "diagnosis.valuedrift"
    static final String DIAGNOSIS_MIXED_MISMATCH = "diagnosis.mixedmismatch"
    static final String DIAGNOSIS_MIXED_MISSING = "diagnosis.mixedmissing"
    static final List<String> POOLS = [CLEAN_HEADLINE, CLEAN_TAIL, TIME_EARLY, TIME_FRIDAY, TIME_MONDAY, TIME_MIDDAY, TIME_LATE,
                                       TIME_WEEKEND, SHAPE_FRAME, DIAGNOSIS_ONE_SIDED, DIAGNOSIS_EVEN_SPLIT, DIAGNOSIS_VALUE_DRIFT,
                                       DIAGNOSIS_MIXED_MISMATCH, DIAGNOSIS_MIXED_MISSING].asImmutable()

    /** The model's pools (voicePools), empty when it carries none. */
    private static Map<String, List<String>> pools(Map model) {
        Object raw = model?.get("voicePools")
        return raw instanceof Map ? (Map<String, List<String>>) raw : [:]
    }

    private static int toCount(Object rawValue) {
        if (rawValue instanceof Number) return ((Number) rawValue).intValue()
        String text = ((rawValue)?.toString()?.trim())
        if (!text || !text.isInteger()) return 0
        return text.toInteger()
    }

    static Map<String, Object> classify(Map<String, Object> counts) {
        Map<String, Object> safeCounts = (counts ?: [:]) as Map<String, Object>

        // onlyInFile1Count == "present only in file 1" == "missing from file 2's system".
        // The names below pair with the label of the same number, so a mismatched pairing is
        // visible at the call site. See AutomationExecutionSupport.groovy:1743.
        // DAR-BE-404: the counts as the one record reads them (RunCounts.ofStored): a given duplicate count, else what
        // differenceCount holds beyond the missing and rule counts (OC54); a payload with no side counts is single-sided (an
        // evaluate), its findings value differences, never repeated keys (OC-1).
        RunCounts record = RunCounts.ofStored(safeCounts, null)
        int missingFromFile2Count = (int) record.missingInFile2
        int missingFromFile1Count = (int) record.missingInFile1
        int mismatchCount = (int) record.rule
        int duplicateCount = (int) record.duplicate
        int totalCount = (int) record.total

        String bucket = resolveBucket(safeCounts, missingFromFile1Count, missingFromFile2Count, mismatchCount, duplicateCount)

        return [
                bucket               : bucket,
                missingFromFile1Count: missingFromFile1Count,
                missingFromFile2Count: missingFromFile2Count,
                mismatchCount        : mismatchCount,
                duplicateCount       : duplicateCount,
                totalCount           : totalCount,
        ] as Map<String, Object>
    }

    private static String resolveBucket(Map<String, Object> counts, int missingFromFile1Count,
                                        int missingFromFile2Count, int mismatchCount, int duplicateCount) {
        // A run whose rules failed never reaches the voice: every caller sends it down the error path (DAR-BE-015/362).
        if (counts.get("hasWarnings") == true) return BUCKET_ISSUES
        // DAR-BE-415: a run that left records unchecked never reads clean; the why goes to Darpan's alerts room, not here
        if (counts.get("partial") == true) return BUCKET_ISSUES

        int missingTotal = missingFromFile1Count + missingFromFile2Count
        // OC54: a run with repeated keys is never clean; alone they are their own shape, beside anything else they are mixed.
        if (duplicateCount > 0) return missingTotal == 0 && mismatchCount == 0 ? BUCKET_DUPLICATES : BUCKET_MIXED
        if (missingTotal == 0 && mismatchCount == 0) return BUCKET_CLEAN
        if (missingTotal == 0) return BUCKET_VALUE_DRIFT

        boolean bothSidesMissing = missingFromFile1Count > 0 && missingFromFile2Count > 0
        if (bothSidesMissing && mismatchCount == 0) {
            int larger = Math.max(missingFromFile1Count, missingFromFile2Count)
            int smaller = Math.min(missingFromFile1Count, missingFromFile2Count)
            if (larger > 0 && (smaller / (double) larger) >= EVEN_SPLIT_FLOOR) return BUCKET_EVEN_SPLIT
            return BUCKET_MIXED
        }
        if (!bothSidesMissing && mismatchCount == 0) return BUCKET_ONE_SIDED
        return BUCKET_MIXED
    }

    private static Closure linePicker = null
    private static final Random RANDOM = new Random()

    /**
     * One shuffled, partly-dealt cycle per pool. Keyed on slot name AND pool contents, because
     * every time-of-day pool is drawn under the slot name "timeOfDay" — keying on the slot alone
     * would deal Monday copy into a Saturday message.
     */
    private static final Map<String, List<String>> CYCLES = new ConcurrentHashMap<String, List<String>>()
    private static final Map<String, String> LAST_DEALT = new ConcurrentHashMap<String, String>()
    private static final Object CYCLE_LOCK = new Object()

    /**
     * Callers pass constant pools, so this map is naturally tiny. The bound only exists so a caller
     * passing freshly-built lists can never grow it without limit.
     */
    private static final int MAX_TRACKED_POOLS = 64

    static void setLinePicker(Closure picker) { linePicker = picker }

    /** Also clears the dealer, so one test's draws can never bias the next. */
    static void resetLinePicker() {
        linePicker = null
        resetLineHistory()
    }

    private static void resetLineHistory() {
        synchronized (CYCLE_LOCK) {
            CYCLES.clear()
            LAST_DEALT.clear()
        }
    }

    /** Test-harness reset: restores every mutable static (picker, cycles, last-dealt). Never called from src/main. */
    static void resetForTests() {
        linePicker = null
        resetLineHistory()
    }

    /**
     * Deals a line, pinned by tests through {@link #setLinePicker}.
     *
     * Selection is a shuffled cycle, not an independent draw per message. Uniform random WITH
     * replacement was the original approach and it is why this copy went stale in days: the
     * birthday bound puts the first repeat at roughly 1.25*sqrt(N) draws, so eight headlines
     * repeated inside about four messages and no amount of rewriting moved that. A cycle spends
     * every entry of a pool before reshuffling, which turns "N entries" into a guarantee of N
     * draws without repetition rather than an average of four.
     *
     * A deterministic seed off reconciliationRunResultId was rejected separately: ids are
     * sequential, so a modulo marches through the pool in visible order.
     */
    static String pickLine(List<String> pool, String slotName) {
        if (!pool) return null
        if (linePicker != null) return (String) linePicker.call(pool, slotName)
        if (pool.size() == 1) return pool.get(0)
        return dealFromCycle(pool, slotName)
    }

    private static String dealFromCycle(List<String> pool, String slotName) {
        String key = "${slotName}|${pool.size()}|${pool.hashCode()}".toString()
        synchronized (CYCLE_LOCK) {
            if (CYCLES.size() > MAX_TRACKED_POOLS) resetLineHistory()

            List<String> cycle = CYCLES.get(key)
            if (cycle == null || cycle.isEmpty()) {
                cycle = shuffledCycle(pool, LAST_DEALT.get(key))
                CYCLES.put(key, cycle)
            }
            String dealt = cycle.remove(0)
            LAST_DEALT.put(key, dealt)
            return dealt
        }
    }

    private static List<String> shuffledCycle(List<String> pool, String lastDealt) {
        List<String> cycle = new ArrayList<String>(pool)
        Collections.shuffle(cycle, RANDOM)
        // A fresh cycle can open on the entry the previous one closed with. That back-to-back
        // repeat is the single collision a cycle cannot rule out by construction, and it is also
        // the most visible one, so it is swapped away rather than tolerated.
        if (lastDealt != null && cycle.size() > 1 && cycle.get(0) == lastDealt) {
            Collections.swap(cycle, 0, 1 + RANDOM.nextInt(cycle.size() - 1))
        }
        return cycle
    }

    /**
     * Picks a time-of-day flavour line for an already-zoned moment. The zone must be the tenant's,
     * not the server's — completedDate is a server timestamp, and reading it in the JVM default zone
     * computes "Friday afternoon" five and a half hours out for a team on IST, flipping the day for
     * anything after 18:30.
     *
     * Returning null outside these windows is deliberate. It is also load-bearing: a null here with
     * no streak is what drops the message to a single fused line, so most clean runs are one
     * sentence and the ones that earn a second line read as observed rather than mechanical. The
     * windows are widened only where the observation is genuinely different — a run finishing late
     * at night, or on a day nobody is working — never merely to fire more often.
     *
     * Order is precedence, not coverage. Early morning outranks the weekend because "before anyone
     * was at a desk" is the sharper reading of a 5am Saturday than "it's the weekend" is.
     */
    static String timeOfDayLine(ZonedDateTime moment, Map<String, List<String>> pools) {
        if (moment == null) return null
        int hour = moment.hour
        DayOfWeek day = moment.dayOfWeek
        boolean weekend = day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY

        if (hour < 7) return pickLine(pools?.get(TIME_EARLY), "timeOfDay")
        if (hour >= 21) return pickLine(pools?.get(TIME_LATE), "timeOfDay")
        if (weekend) return pickLine(pools?.get(TIME_WEEKEND), "timeOfDay")
        if (day == DayOfWeek.FRIDAY && hour >= 12) return pickLine(pools?.get(TIME_FRIDAY), "timeOfDay")
        if (day == DayOfWeek.MONDAY && hour < 12) return pickLine(pools?.get(TIME_MONDAY), "timeOfDay")
        if (hour >= 12 && hour < 15) return pickLine(pools?.get(TIME_MIDDAY), "timeOfDay")
        return null
    }

    static List<String> renderLines(Map<String, Object> model) {
        Map<String, Object> safeModel = (model ?: [:]) as Map<String, Object>
        String bucket = ((safeModel.get("bucket"))?.toString()?.trim()) ?: BUCKET_CLEAN
        String runName = ((safeModel.get("runName"))?.toString()?.trim()) ?: "reconciliation run"
        String file1Label = ((safeModel.get("file1SystemLabel"))?.toString()?.trim()) ?: "File 1"
        String file2Label = ((safeModel.get("file2SystemLabel"))?.toString()?.trim()) ?: "File 2"
        int missingFromFile1 = toCount(safeModel.get("missingFromFile1Count"))
        int missingFromFile2 = toCount(safeModel.get("missingFromFile2Count"))
        int mismatches = toCount(safeModel.get("mismatchCount"))
        int duplicates = toCount(safeModel.get("duplicateCount"))
        int total = toCount(safeModel.get("totalCount"))
        List<Map> mismatchFields = mismatchTallies(safeModel.get("mismatchFields"), safeModel.get("file1SystemLabel"), safeModel.get("file2SystemLabel"))

        List<String> lines = []

        if (bucket == BUCKET_ISSUES) {
            // Humour is off here, and so is variation: this line is the one a Chat filter or an on-call runbook is most
            // likely to key on, and a rotating corpus would make bad news harder to match than good news. The XML service
            // adds the warning count.
            lines << "${runName} finished, but not cleanly.".toString()
            // The FLAVOUR is switched off for ISSUES; the NUMBERS are not. They are the operator's handle on what was
            // compared, and dropping them would trade one silent alert (an all-zeros, clean-looking run) for another.
            lines.addAll(detailsBlock(missingFromFile1, missingFromFile2, mismatches, duplicates, file1Label, file2Label, mismatchFields))
            return lines
        }

        if (bucket == BUCKET_CLEAN) return renderClean(runName, safeModel)

        lines << headlineFor(pools(safeModel), bucket, runName, total, missingFromFile2, mismatches, file1Label, file2Label, mismatchFields,
                missingFromFile1 + missingFromFile2, duplicates)
        // OC54: the diagnosis pools read missing records and mismatched values; with repeated keys in the run they would
        // misread it, so the headline's shape and the Details stand alone.
        if (duplicates == 0) {
            String reading = (bucket == BUCKET_VALUE_DRIFT && mismatchFields) ?
                    valueDriftFact(mismatchFields, file1Label, file2Label) : diagnosisFor(pools(safeModel), bucket, mismatches)
            // DAR-BE-312: a pool with no usable line (no row, no seed) leaves its reading out; the message still posts.
            if (reading != null) lines << reading
        }
        lines.addAll(detailsBlock(missingFromFile1, missingFromFile2, mismatches, duplicates, file1Label, file2Label, mismatchFields))
        return lines
    }

    /**
     * A clean run renders as a verdict plus AT MOST ONE closer.
     *
     * An earlier shape drew a headline, a subline and a time line from three independent pools and
     * printed all of them (plus a streak, so a clean run on a streak stacked four lines). Every pool
     * asserted the same proposition, so lines two onward carried no information line one had not
     * already spent, and each arrived with its own subject and its own punchline. Independent random
     * draws across synonymous pools do not produce variety; they produce noise.
     *
     * Closers are ranked by information value. A streak is a fact the operator does not already
     * have. A time-of-day hook is context. With neither there is nothing worth a second line, so the
     * tail fuses into the verdict and the whole message is one sentence — that length change is the
     * point, because a message whose shape varies with what is actually true reads as written rather
     * than assembled.
     */
    private static List<String> renderClean(String runName, Map<String, Object> model) {
        String verdict = (pickLine(pools(model).get(CLEAN_HEADLINE), "headline") ?: "{run} matched every record").replace("{run}", runName)

        // DAR-BE-108: a badge or side quest this run earned takes the closer's place; it already says the streak.
        List<String> earned = [model.get("badgeLine"), model.get("questLine")].findAll { it } as List<String>
        // DAR-BE-138: the celebration's astronomy fact closes it.
        if (earned) return [verdict + "."] + earned + ([model.get("factLine")].findAll { it } as List<String>)

        // DAR-BE-144: the stored streak is the only streak, in days and with no ceiling.
        String streak = StreakMilestoneVoice.streakLine(toCount(model.get("storedStreakDays")))
        if (streak) return [verdict + ".", streak]

        String timeLine = timeOfDayLine((ZonedDateTime) model.get("completedMoment"), pools(model))
        if (timeLine) return [verdict + ".", timeLine]

        String tail = pickLine(pools(model).get(CLEAN_TAIL), "tail")
        return [tail ? (verdict + tail) : (verdict + ".")]
    }

    /**
     * The count block. Both missing lines print even at zero: each names a system, and its zero says
     * that side came back complete. The mismatch line prints only when there are mismatches
     * (DAR-BE-121) — at zero it names nothing and is just noise under a missing-records headline.
     * Single-asterisk bold — Google Chat renders `*Details*`; `**Details**` shows the asterisks.
     *
     * DAR-BE-155: the mismatch line names the fields that drifted, so the reader is not left to guess from a
     * diagnosis line that cannot know which field moved.
     *
     * DAR-BE-210: one line per named rule, "<name> Mismatch: <count>", busiest first ("Fulfillment Sync Mismatch: 14").
     * Past MAX_RULE_LINES the rest fold into one "+N more rules" line.
     * DAR-BE-248 (Aditi 2026-11-12): a rule's formula is never printed. Mismatches on unnamed rules, on no rule, or from a
     * run that sent no per-rule tally pool into one "Field mismatches: N" line.
     */
    private static List<String> detailsBlock(int missingFromFile1, int missingFromFile2,
                                             int mismatches, int duplicates, String file1Label, String file2Label,
                                             List<Map> mismatchFields) {
        List<String> lines = [
                "",
                "*Details*",
                // Inversion: missingFromFile2Count is the count of records only file 1 had.
                "Missing from ${file2Label}: ${missingFromFile2}".toString(),
                "Missing from ${file1Label}: ${missingFromFile1}".toString(),
        ]
        // OC54: printed only when there are any, like the mismatch lines; the run page calls these rows "Duplicate in <system>".
        if (duplicates > 0) lines << "Duplicate keys: ${duplicates}".toString()
        if (mismatches > 0) lines.addAll(mismatchLines(mismatches, mismatchFields))
        return lines
    }

    static final int MAX_RULE_LINES = 8

    private static List<String> mismatchLines(int mismatches, List<Map> rules) {
        List<Map> named = (rules ?: []).findAll { it.named }
        List<String> lines = named.take(MAX_RULE_LINES).collect { "${it.label} Mismatch: ${it.count}".toString() }
        List<Map> rest = named.drop(MAX_RULE_LINES)
        if (rest) {
            int restCount = (int) rest.sum { it.count }
            lines.add("+${rest.size()} more rule${rest.size() == 1 ? '' : 's'}: ${restCount} mismatch${restCount == 1 ? '' : 'es'}".toString())
        }
        int pooled = mismatches - (int) named.sum(0) { it.count }
        if (pooled > 0) lines.add("Field mismatches: ${pooled}".toString())
        return lines
    }

    /** RuleDiffSupport.fieldTally rows the run sent, busiest first; empty when the run did not say. */
    private static List<Map> mismatchTallies(Object raw, Object system1 = null, Object system2 = null) {
        if (!(raw instanceof List)) return []
        return ((List) raw).findAll { it instanceof Map && toCount(((Map) it).count) > 0 }
                .collect { Map it ->
                    // Chat link and format syntax is stripped from the rule's label, its name included (security review on bb64b03).
                    String name = clean(it.ruleName)
                    // DAR-BE-155: a rule with no typed name reads both ways, each key beside its system.
                    String label = clean(reconciliation.rule.RuleDiffSupport.twoWayLabel(clean(it.label) ?: clean(it.field), system1?.toString(), system2?.toString()))
                    [label: name ?: label, named: name != null, count: toCount(it.count), file1Value: it.file1Value,
                     file2Value: it.file2Value, sameValues: it.sameValues == true]
                }
                .findAll { it.label }
                .sort { -((int) it.count) }
    }

    private static String clean(Object label) {
        return label?.toString()?.replaceAll(/[<>|*~`]/, "")?.replaceAll(/\s+/, " ")?.trim() ?: null
    }

    /**
     * DAR-BE-155: when the run says which fields drifted, the diagnosis is that fact, not a pooled reading.
     * RAILS read "Partial refunds ... amount drift" over a status mismatch (isCompleted = isFulfilled, Y against N)
     * because the pool could not know the field. The values are named only when every mismatch on the field agrees,
     * and only when both are flags, codes or numbers: a record value goes to a chat space, so an email, a name or
     * chat markup is never spoken (security review on bb64b03); the line then says the two sides differ.
     */
    private static String valueDriftFact(List<Map> fields, String file1Label, String file2Label) {
        Map top = fields.first()
        String value1 = spoken(top.file1Value)
        String value2 = spoken(top.file2Value)
        String values = top.sameValues && value1 && value2 ?
                "${file1Label} has ${value1} and ${file2Label} has ${value2}".toString() : null
        String unnamed = top.sameValues ? "${file1Label} and ${file2Label} hold different values".toString() :
                "the values differ from record to record"
        // DAR-BE-248: an unnamed rule is never spoken by its formula; the fact stands without it.
        String where = top.named ? top.label as String : "one field"
        if (fields.size() == 1) {
            String fact = values ? "${values}${((int) top.count) > 1 ? ' every time' : ''}".toString() : unnamed
            return top.named ? "On ${where}, ${fact}.".toString() : "${fact.capitalize()}.".toString()
        }
        int total = (int) fields.sum { it.count }
        String lead = ((int) top.count) * 2 > total ? "Most are on ${where}" : "The largest share is on ${where}"
        return values ? "${lead}: ${values}.".toString() : "${lead}, where ${unnamed}.".toString()
    }

    private static final java.util.regex.Pattern SPEAKABLE_VALUE =
            ~/^(?:[A-Z0-9_]{1,32}|[YyNn]|true|false|-?\d{1,15}(?:\.\d{1,6})?)$/

    /** A blank reads "nothing"; a flag, code or number reads as itself; anything else is not spoken (null). */
    private static String spoken(Object value) {
        String text = value?.toString()?.trim()
        if (!text) return "nothing"
        return SPEAKABLE_VALUE.matcher(text).matches() ? text : null
    }

    /**
     * Scale and shape in one line, so a reader knows what KIND of run this is before reading further.
     * An earlier headline was a bare total for every bucket, which deferred the whole diagnosis to
     * the line below and left four very different runs looking identical at a glance.
     *
     * The COUNT and the SHAPE are fixed content — they are what an operator scans — but the frame
     * around them is drawn from a pool. It was a single hardcoded string for three rounds, which
     * made this the most repetitive surface left in the whole message: a clean run at least varies,
     * whereas a tenant working through a recurring one-sided gap saw one byte-identical headline
     * every day for as long as the problem lasted, with only the diagnosis line beneath it moving.
     * The frames are number-agnostic on purpose ("{n} flagged", never "{n} differences") so a run
     * with exactly one difference does not render as "1 differences".
     *
     * MIXED is a catch-all over two genuinely different shapes — both sides missing but lopsided, and
     * missing plus value mismatches — so it picks its shape phrase from the mismatch count rather
     * than describing the second and mis-describing the first.
     */
    private static String headlineFor(Map<String, List<String>> pools, String bucket, String runName, int total, int missingFromFile2,
                                      int mismatches, String file1Label, String file2Label, List<Map> mismatchRules = [],
                                      int missing = 0, int duplicates = 0) {
        String shape
        if (bucket == BUCKET_DUPLICATES) {
            shape = "all duplicate keys"
        } else if (duplicates > 0) {
            // OC54: beside repeated keys the shape names the kinds the run holds, never "on both sides" it cannot know.
            List<String> kinds = ([missing > 0 ? "missing" : null, mismatches > 0 ? "mismatched" : null].findAll { it }
                    + ["duplicate keys"]) as List<String>
            shape = kinds.size() == 3 ? "${kinds[0]}, ${kinds[1]} and ${kinds[2]}".toString() : kinds.join(" and ")
        } else if (bucket == BUCKET_ONE_SIDED) {
            // missingFromFile2 > 0 means file 1 held them, so file 2's system is the one short.
            shape = "all missing from ${missingFromFile2 > 0 ? file2Label : file1Label}".toString()
        } else if (bucket == BUCKET_EVEN_SPLIT) {
            shape = "near-evenly split"
        } else if (bucket == BUCKET_VALUE_DRIFT) {
            // DAR-BE-210: one named rule holding every mismatch is named ("all Fulfillment Sync mismatches").
            Map only = mismatchRules?.size() == 1 ? mismatchRules.first() : null
            shape = only?.named && toCount(only.count) == mismatches ? "all ${only.label} mismatches".toString() : "all value mismatches"
        } else {
            shape = mismatches > 0 ? "missing and mismatched" : "missing on both sides"
        }
        String frame = (pickLine(pools?.get(SHAPE_FRAME), "shapeFrame") ?: "{n} to look at")
                .replace("{n}", Integer.toString(total))
        return "${runName} — ${frame}, ${shape}.".toString()
    }

    /**
     * What the shape implies, and nothing else.
     *
     * These lines carry no numbers on purpose. An earlier draft re-narrated the very counts printed
     * three lines below them — "39 went out and never checked in" sitting above
     * "Missing from Shopify: 39" — so the prose and the Details block said the same thing twice, in
     * two registers. The block owns the arithmetic; this line owns the reading of it.
     *
     * One sentence each, and each refers back to the headline's shape so the two lines read as one
     * thought rather than two stacked fragments. Pooled per bucket rather than fixed: a run with
     * differences is not the run an operator sees most, but a tenant working through a recurring
     * one-sided gap sees the same bucket every day, and one frozen sentence stops being read.
     */
    private static String diagnosisFor(Map<String, List<String>> pools, String bucket, int mismatches) {
        if (bucket == BUCKET_EVEN_SPLIT) return pickLine(pools?.get(DIAGNOSIS_EVEN_SPLIT), "diagnosisEvenSplit")
        if (bucket == BUCKET_ONE_SIDED) return pickLine(pools?.get(DIAGNOSIS_ONE_SIDED), "diagnosisOneSided")
        if (bucket == BUCKET_VALUE_DRIFT) return pickLine(pools?.get(DIAGNOSIS_VALUE_DRIFT), "diagnosisValueDrift")
        if (mismatches > 0) return pickLine(pools?.get(DIAGNOSIS_MIXED_MISMATCH), "diagnosisMixedMismatch")
        return pickLine(pools?.get(DIAGNOSIS_MIXED_MISSING), "diagnosisMixedMissing")
    }
}
