package darpan.reconciliation.notification

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.AfterEach
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue
import java.time.ZoneId
import java.time.ZonedDateTime
import static org.junit.jupiter.api.Assertions.assertNotNull

class RunNotificationVoiceTests {

    private static Map counts(int onlyIn1, int onlyIn2, int ruleDiffs, Map extra = [:]) {
        return ([onlyInFile1Count: onlyIn1, onlyInFile2Count: onlyIn2,
                 ruleDifferenceCount: ruleDiffs] + extra) as Map
    }

    @Test
    void allZeroCountsClassifyClean() {
        assertEquals(RunNotificationVoice.BUCKET_CLEAN,
                RunNotificationVoice.classify(counts(0, 0, 0)).bucket)
    }

    @Test
    void warningsOutrankEveryShapeBucket() {
        Map result = RunNotificationVoice.classify(counts(39, 0, 0, [hasWarnings: true]))
        assertEquals(RunNotificationVoice.BUCKET_ISSUES, result.bucket)
    }

    /**
     * OC54: repeated keys are a difference of their own and never read clean. differenceCount holds missing, duplicate
     * and rule differences, so what it holds beyond the other two is the duplicate count when the caller does not give it.
     */
    @Test
    void repeatedKeysAreCountedAndNeverClean() {
        Map alone = RunNotificationVoice.classify(counts(0, 0, 0, [differenceCount: 6]))
        assertEquals(RunNotificationVoice.BUCKET_DUPLICATES, alone.bucket)
        assertEquals(6, alone.duplicateCount)
        assertEquals(6, alone.totalCount)

        Map given = RunNotificationVoice.classify(counts(0, 0, 0, [differenceCount: 0, duplicateDifferenceCount: 4]))
        assertEquals(4, given.duplicateCount, "a count the caller gives wins")

        Map beside = RunNotificationVoice.classify(counts(0, 3, 0, [differenceCount: 4]))
        assertEquals(RunNotificationVoice.BUCKET_MIXED, beside.bucket)
        assertEquals(1, beside.duplicateCount)
        assertEquals(4, beside.totalCount)

        Map legacy = RunNotificationVoice.classify(counts(0, 3, 2, [differenceCount: 3]))
        assertEquals(0, legacy.duplicateCount, "a differenceCount of the missing records alone holds no repeats")
        assertEquals(RunNotificationVoice.BUCKET_MIXED, legacy.bucket)
    }

    /**
     * DAR-BE-404 OC-1: an evaluate (single-sided: no side counts) reports its findings as value differences. Its payload
     * carries only differenceCount, which used to read as that many repeated keys.
     */
    @Test
    void anEvaluatesFindingsAreValueDifferencesNeverRepeatedKeys() {
        Map evaluate = RunNotificationVoice.classify([differenceCount: 12])
        assertEquals([RunNotificationVoice.BUCKET_VALUE_DRIFT, 12, 0, 12],
                [evaluate.bucket, evaluate.mismatchCount, evaluate.duplicateCount, evaluate.totalCount])
        // the automation path's payload names the side counts but leaves them empty for an evaluate
        Map automation = RunNotificationVoice.classify([differenceCount: 5, onlyInFile1Count: null, onlyInFile2Count: null, ruleDifferenceCount: null])
        assertEquals([RunNotificationVoice.BUCKET_VALUE_DRIFT, 5, 0], [automation.bucket, automation.mismatchCount, automation.duplicateCount])
        assertEquals(RunNotificationVoice.BUCKET_CLEAN, RunNotificationVoice.classify([differenceCount: 0]).bucket)
    }

    @Test
    void aRepeatedKeyRunNamesItsShapeAndListsTheRepeats() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        List<String> alone = VoiceSeed.render(RunNotificationVoice.classify(counts(0, 0, 0, [differenceCount: 2])) +
                [runName: "R", file1SystemLabel: "Shopify", file2SystemLabel: "HotWax", completedMoment: null])
        assertEquals("R — 2 to look at, all duplicate keys.", alone.first())
        assertTrue(alone.contains("Duplicate keys: 2"), alone.toString())

        String beside = VoiceSeed.render(RunNotificationVoice.classify(counts(2, 0, 1, [differenceCount: 5])) +
                [runName: "R", file1SystemLabel: "Shopify", file2SystemLabel: "HotWax", completedMoment: null]).first()
        assertEquals("R — 5 to look at, missing, mismatched and duplicate keys.", beside)
    }

    @Test
    void balancedMissingCountsClassifyEvenSplit() {
        assertEquals(RunNotificationVoice.BUCKET_EVEN_SPLIT,
                RunNotificationVoice.classify(counts(12, 12, 0)).bucket)
    }

    @Test
    void nearlyBalancedMissingCountsStillClassifyEvenSplit() {
        // 9 / 12 = 0.75 -> below the 0.8 floor, so this is NOT an even split.
        assertEquals(RunNotificationVoice.BUCKET_MIXED,
                RunNotificationVoice.classify(counts(12, 9, 0)).bucket)
        // 10 / 12 = 0.83 -> at or above the floor.
        assertEquals(RunNotificationVoice.BUCKET_EVEN_SPLIT,
                RunNotificationVoice.classify(counts(12, 10, 0)).bucket)
    }

    @Test
    void singleSidedMissingCountsClassifyOneSided() {
        assertEquals(RunNotificationVoice.BUCKET_ONE_SIDED,
                RunNotificationVoice.classify(counts(39, 0, 0)).bucket)
    }

    @Test
    void mismatchesWithNothingMissingClassifyValueDrift() {
        assertEquals(RunNotificationVoice.BUCKET_VALUE_DRIFT,
                RunNotificationVoice.classify(counts(0, 0, 8)).bucket)
    }

    @Test
    void missingAndMismatchesTogetherClassifyMixed() {
        assertEquals(RunNotificationVoice.BUCKET_MIXED,
                RunNotificationVoice.classify(counts(39, 0, 8)).bucket)
    }

    @Test
    void totalCountsMissingPlusMismatches() {
        // The old differenceCount excluded mismatches entirely. The headline number must not.
        assertEquals(47, RunNotificationVoice.classify(counts(39, 0, 8)).totalCount)
    }

    @Test
    void missingCountsInvertToTheOppositeSystem() {
        // onlyInFile1Count means "present only in file 1" == "missing from file 2's system".
        Map result = RunNotificationVoice.classify(counts(39, 4, 0))
        assertEquals(39, result.missingFromFile2Count)
        assertEquals(4, result.missingFromFile1Count)
    }

    @Test
    void nullAndNonNumericCountsAreTreatedAsZero() {
        Map result = RunNotificationVoice.classify(
                [onlyInFile1Count: null, onlyInFile2Count: "", ruleDifferenceCount: "not a number"])
        assertEquals(RunNotificationVoice.BUCKET_CLEAN, result.bucket)
        assertEquals(0, result.totalCount)
    }

    @AfterEach
    void resetPicker() {
        RunNotificationVoice.resetLinePicker()
    }

    @Test
    void injectedPickerControlsLineSelection() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        assertEquals(VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).first(),
                RunNotificationVoice.pickLine(VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE), "headline"))
    }

    @Test
    void pickLineReturnsNullForAnEmptyPool() {
        assertEquals(null, RunNotificationVoice.pickLine([], "headline"))
    }

    @Test
    void defaultPickerAlwaysReturnsAPoolMember() {
        // No seeding: production selection is genuinely random. Sequential result ids under a
        // modulo would march through the pool in order, which reads as more robotic, not less.
        30.times {
            assertTrue(VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE)
                    .contains(RunNotificationVoice.pickLine(VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE), "headline")))
        }
    }

    @Test
    void copyCorpusNeverUsesTheBannedAgreeWording() {
        // Project copy rule: systems "line up", they never "agree".
        (VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE) + VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL)).each { String line ->
            assertFalse(line.toLowerCase().contains("agree"), "banned wording in copy: ${line}")
        }
    }

    @Test
    void timeOfDayLineReadsTheZonedMomentNotTheServerClock() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // 2026-08-21 is a Friday. 15:00 in Asia/Kolkata is 09:30 UTC — the same instant would read
        // as morning in UTC and afternoon in IST.
        ZonedDateTime fridayAfternoonIst = ZonedDateTime.of(
                2026, 8, 21, 15, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertTrue(VoiceSeed.timeOfDayLine(fridayAfternoonIst).toLowerCase().contains("friday"))
    }

    @Test
    void timeOfDayLineHandlesEarlyMorning() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        ZonedDateTime earlyWednesday = ZonedDateTime.of(
                2026, 8, 19, 6, 15, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertNotNull(VoiceSeed.timeOfDayLine(earlyWednesday))
    }

    @Test
    void timeOfDayLineIsNullWithoutAMoment() {
        assertEquals(null, VoiceSeed.timeOfDayLine(null))
    }

    @Test
    void cleanRunOmitsTheDetailsBlock() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        List<String> lines = VoiceSeed.render(
                cleanModel() + [runName: "Production Orders Automation"])
        assertFalse(lines.join("\n").contains("*Details*"),
                "three zeros is noise on a clean run: ${lines}")
    }

    @Test
    void detailsBlockNamesTheOppositeSystemForEachMissingCount() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify(
                [onlyInFile1Count: 39, onlyInFile2Count: 0, ruleDifferenceCount: 8]) +
                [runName: "Production Orders Automation",
                 file1SystemLabel: "HotWax", file2SystemLabel: "Shopify",
                 completedMoment: null]
        String text = VoiceSeed.render(model).join("\n")

        // onlyInFile1Count is the HotWax-side count, so it is what SHOPIFY is missing.
        assertTrue(text.contains("Missing from Shopify: 39"), text)
        assertTrue(text.contains("Missing from HotWax: 0"), text)
        assertTrue(text.contains("Field mismatches: 8"), text)
    }

    @Test
    void detailsBlockKeepsZeroMissingLinesButDropsZeroMismatches() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify(
                [onlyInFile1Count: 39, onlyInFile2Count: 0, ruleDifferenceCount: 0]) +
                [runName: "R", file1SystemLabel: "A", file2SystemLabel: "B",
                 completedMoment: null]
        String text = VoiceSeed.render(model).join("\n")
        // A missing line names a system, so its zero says that side came back complete.
        assertTrue(text.contains("Missing from A: 0"), text)
        assertFalse(text.contains("Mismatches"), text)
    }

    @Test
    void detailsHeaderUsesSingleAsteriskBoldForGoogleChat() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify(
                [onlyInFile1Count: 1, onlyInFile2Count: 0, ruleDifferenceCount: 0]) +
                [runName: "R", file1SystemLabel: "A", file2SystemLabel: "B",
                 completedMoment: null]
        String text = VoiceSeed.render(model).join("\n")
        assertTrue(text.contains("*Details*"), text)
        assertFalse(text.contains("**Details**"), "double asterisks render literally in Google Chat")
    }

    @Test
    void headlineCountsMissingPlusMismatches() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify(
                [onlyInFile1Count: 39, onlyInFile2Count: 0, ruleDifferenceCount: 8]) +
                [runName: "Production Orders Automation", file1SystemLabel: "A",
                 file2SystemLabel: "B", completedMoment: null]
        assertTrue(VoiceSeed.render(model).first().contains("47"))
    }

    @Test
    void warnedRunsCarryNoFlavourAtAll() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify(
                [onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 0, hasWarnings: true]) +
                [runName: "R", file1SystemLabel: "A", file2SystemLabel: "B",
                 storedStreakDays: 9, completedMoment: null]
        String text = VoiceSeed.render(model).join("\n")
        VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL).each { assertFalse(text.contains(it), text) }
        assertFalse(text.contains("9 days"), text)
    }

    @Test
    void cleanRunPastTwentyDaysStatesTheStoredDayCountNotAFloor() {
        // DAR-BE-144: RAILS "no differences. At least 20, possibly more." read as twenty differences.
        // The streak is the stored day count, with no ceiling and always in days.
        RunNotificationVoice.resetLinePicker()
        WEEK_OF_RUNS.times {
            List<String> lines = VoiceSeed.render(cleanModel() +
                    [runName: "Daily Order Reconciliation EU", storedStreakDays: 34, completedMoment: null])
            assertEquals(2, lines.size(), lines.toString())
            assertTrue(lines.get(1).contains("34"), lines.toString())
            assertTrue(lines.get(1).contains("day"), "a streak line names its unit: ${lines}".toString())
            assertFalse(lines.join(" ").toLowerCase().contains("at least"), lines.toString())
        }
    }

    @Test
    void cleanRunWithAStreakRendersTheVerdictAndTheStreakOnly() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // Early morning AND a streak: both closers are available, and only the streak may fire.
        ZonedDateTime earlyFriday = ZonedDateTime.of(2026, 8, 21, 5, 30, 0, 0, ZoneId.of("Asia/Kolkata"))
        List<String> lines = VoiceSeed.render(
                cleanModel() + [runName: "Production Orders Automation",
                                storedStreakDays: 4, completedMoment: earlyFriday])

        assertEquals(2, lines.size(), "a clean run carries exactly one closer: ${lines}".toString())
        assertTrue(lines.get(1).contains("4"), lines.toString())
        VoiceSeed.pool(RunNotificationVoice.TIME_EARLY).each { String timeLine ->
            assertFalse(lines.contains(timeLine), "time closer stacked on the streak: ${lines}".toString())
        }
    }

    @Test
    void cleanRunWithoutAStreakFallsBackToTheTimeOfDayCloser() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        ZonedDateTime earlyWednesday = ZonedDateTime.of(2026, 8, 19, 5, 30, 0, 0, ZoneId.of("Asia/Kolkata"))
        List<String> lines = VoiceSeed.render(
                cleanModel() + [runName: "SM Prod Orders Automation",
                                completedMoment: earlyWednesday])

        assertEquals(2, lines.size(), "a clean run carries exactly one closer: ${lines}".toString())
        assertEquals(VoiceSeed.pool(RunNotificationVoice.TIME_EARLY).first(), lines.get(1))
    }

    @Test
    void cleanRunWithNoStreakAndNoTimeHookCollapsesToOneFusedLine() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // 16:00 on a Wednesday hits none of the time windows, so there is no closer to spend a
        // second line on. Three lines of identical rhythm on every clean run is what made the
        // message read as assembled rather than written.
        ZonedDateTime plainWednesday = ZonedDateTime.of(2026, 8, 19, 16, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
        List<String> lines = VoiceSeed.render(
                cleanModel() + [runName: "Production Orders Automation",
                                completedMoment: plainWednesday])

        assertEquals(1, lines.size(), "with no context hook the verdict and tail fuse: ${lines}".toString())
        String only = lines.first()
        assertTrue(only.startsWith(VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).first().replace("{run}", "Production Orders Automation")), only)
        assertTrue(only.endsWith(VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL).first()), only)
    }

    @Test
    void cleanHeadlinesEndWithoutPunctuationSoTheyCanFuse() {
        VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).each { String headline ->
            assertFalse(headline.endsWith(".") || headline.endsWith("!"),
                    "a headline must fuse with a tail clause, so it carries no terminator: ${headline}".toString())
        }
    }

    @Test
    void everyCleanVerdictNamesTheRunExactlyOnceAndTheNameMoves() {
        // DAR-BE-121: twenty messages a day all shaped "<run> — <clause>" read as one message reworded,
        // however deep the pool. The run's name has to move around the sentence, not only the words after it.
        VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).each { String headline ->
            assertEquals(1, headline.count("{run}"), "a verdict names the run exactly once: ${headline}".toString())
        }
        int dashed = VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).count { it.startsWith("{run} \u2014 ") } as int
        int nameLater = VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).count { !it.startsWith("{run}") } as int
        assertTrue(dashed * 4 <= VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).size(),
                "the dashed shape is one of several, not the default: ${dashed} of ${VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).size()}".toString())
        assertTrue(nameLater * 3 >= VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).size(),
                "at least a third of verdicts put the run's name after the opening: ${nameLater}".toString())
    }

    @Test
    void aRenderedCleanVerdictCarriesTheRunsNameAndNoPlaceholder() {
        VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).each { String headline ->
            RunNotificationVoice.setLinePicker { List<String> pool, String slotName ->
                slotName == "headline" ? headline : null
            }
            String text = VoiceSeed.render(cleanModel() + [runName: "Daily Return Reconciliation UK",
                    completedMoment: null]).join("\n")
            assertTrue(text.contains("Daily Return Reconciliation UK"), text)
            assertFalse(text.contains("{run}"), text)
            assertTrue(text.endsWith("."), text)
        }
    }

    @Test
    void cleanTailsAreGrammaticalContinuationsNotStandaloneSentences() {
        VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL).each { String tail ->
            assertTrue(tail.startsWith(",") || tail.startsWith(";"),
                    "a tail attaches to the verdict; it is not its own sentence: ${tail}".toString())
            // The verdict already spends an em dash between the run name and the headline, so a
            // dashed tail puts two in one sentence.
            assertFalse(tail.contains("\u2014"),
                    "a dashed tail doubles the verdict's own dash: ${tail}".toString())
        }
    }

    @Test
    void everyCloserCarriesASinglePunchline() {
        // Two punchlines in one breath compete and cancel. One sentence per closer.
        allCloserLines().each { String closer ->
            assertEquals(1, closer.count("."), "closer must be a single sentence: ${closer}".toString())
        }
    }

    @Test
    void noCloserRestatesTheVerdictsCleanlinessClaim() {
        // Dimension ownership: the headline is the ONLY place cleanliness is asserted, and every
        // closer adds a different axis - time, or the length of the series. A closer that says it
        // again is the synonym collision this restructure exists to remove. Applies to the streak
        // templates too: "clean the whole way through." followed by "That's 4 clean runs in a row"
        // echoes the verdict one line after making it.
        (allCloserLines() + VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL)).each { String closer ->
            assertFalse(closer.toLowerCase().contains("clean"),
                    "the headline already said it was clean: ${closer}".toString())
        }
    }

    private static Map shapeModel(int onlyIn1, int onlyIn2, int ruleDiffs) {
        return RunNotificationVoice.classify(
                [onlyInFile1Count: onlyIn1, onlyInFile2Count: onlyIn2, ruleDifferenceCount: ruleDiffs]) +
                [runName: "Production Orders Automation",
                 file1SystemLabel: "HotWax", file2SystemLabel: "Shopify",
                 completedMoment: null]
    }

    /** Every bucket that renders a headline + diagnosis pair, with counts that produce it. */
    private static List<Map> everyShapeBucket() {
        return [[label: "ONE_SIDED", model: shapeModel(39, 0, 0)],
                [label: "EVEN_SPLIT", model: shapeModel(12, 12, 0)],
                [label: "VALUE_DRIFT", model: shapeModel(0, 0, 8)],
                [label: "MIXED missing+mismatched", model: shapeModel(39, 0, 8)],
                [label: "MIXED missing only", model: shapeModel(1, 3, 0)]]
    }

    @Test
    void diagnosisLinesCarryNoNumbersBecauseTheDetailsBlockOwnsThem() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // The old sublines re-narrated the very counts printed three lines below them
        // ("39 went out and never checked in" over "Missing from Shopify: 39"). Prose may name the
        // SHAPE of a run; the Details block owns the arithmetic.
        everyShapeBucket().each { Map bucketCase ->
            String diagnosis = VoiceSeed.render(bucketCase.model as Map).get(1)
            assertFalse(diagnosis ==~ /.*\d.*/,
                    "${bucketCase.label} diagnosis repeats a count: ${diagnosis}".toString())
        }
    }

    @Test
    void diagnosisLinesAreSingleSentences() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // Stacked fragments ("Nothing's missing. They just don't line up.") are the mechanical
        // rhythm that made these read as assembled.
        everyShapeBucket().each { Map bucketCase ->
            String diagnosis = VoiceSeed.render(bucketCase.model as Map).get(1)
            assertEquals(1, diagnosis.count("."),
                    "${bucketCase.label} diagnosis is more than one sentence: ${diagnosis}".toString())
        }
    }

    @Test
    void oneSidedHeadlineNamesTheSystemMissingTheRecords() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // onlyInFile1Count 39 means HotWax has them and SHOPIFY does not.
        String headline = VoiceSeed.render(shapeModel(39, 0, 0)).first()
        assertTrue(headline.contains("39 to look at, all missing from Shopify"), headline)
    }

    @Test
    void evenSplitHeadlineNamesTheSplitSoTheDiagnosisNeedNot() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        String headline = VoiceSeed.render(shapeModel(12, 12, 0)).first()
        assertTrue(headline.contains("24 to look at, near-evenly split"), headline)
    }

    @Test
    void valueDriftHeadlineSaysNothingIsActuallyMissing() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        String headline = VoiceSeed.render(shapeModel(0, 0, 8)).first()
        assertTrue(headline.contains("8 to look at, all value mismatches"), headline)
    }

    // DAR-BE-155: RAILS Daily Order Reconciliation USA, one mismatch on isCompleted = isFulfilled, read
    // "Partial refunds or adjustments ... amount drift". The lines now say what differs, and nothing else.
    private static Map tally(String field, int count, String file1Value = null, String file2Value = null) {
        return [field: field, count: count, file1Value: file1Value, file2Value: file2Value, sameValues: file1Value != null || file2Value != null]
    }

    // DAR-BE-155 on DAR-BE-210: a typed rule name is said as typed; with no system names the formula stays plain.
    @Test
    void aTypedRuleNameIsNotRewrittenAndNoSystemsKeepThePlainFormula() {
        List<String> named = VoiceSeed.render(shapeModel(0, 0, 1) +
                [mismatchFields: [tally("isCompleted = isFulfilled", 1, "Y", "N") + [ruleName: "Fulfillment status"]]])
        assertEquals("On Fulfillment status, HotWax has Y and Shopify has N.", named[1], named.join("\n"))
        List<String> plain = VoiceSeed.render(shapeModel(0, 0, 1) + [file1SystemLabel: null, file2SystemLabel: null] +
                [mismatchFields: [tally("isCompleted = isFulfilled", 1, "Y", "N")]])
        assertEquals("File 1 has Y and File 2 has N.", plain[1], plain.join("\n"))
        assertFalse(plain.join("\n").contains("isCompleted"), plain.join("\n"))
    }

    @Test
    void valueDriftSaysWhatDiffersWhenEveryMismatchAgrees() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 1) +
                [mismatchFields: [tally("isCompleted = isFulfilled", 1, "Y", "N")]])
        assertEquals("HotWax has Y and Shopify has N.", lines[1], lines.join("\n"))
        assertTrue(lines.contains("Field mismatches: 1"), lines.join("\n"))
    }

    @Test
    void valueDriftSaysEveryTimeWhenManyMismatchesAgree() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 4) +
                [mismatchFields: [tally("isCompleted = isFulfilled", 4, "Y", "N")]])
        assertEquals("HotWax has Y and Shopify has N every time.", lines[1], lines.join("\n"))
    }

    @Test
    void valueDriftSaysValuesVaryRatherThanGuessingACause() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 6) +
                [mismatchFields: [tally("grand_total = total_amount", 6)]])
        assertEquals("The values differ from record to record.", lines[1], lines.join("\n"))
    }

    @Test
    void valueDriftLeadsWithTheBusiestFieldWhenThereAreSeveral() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 12) +
                [mismatchFields: [tally("grand_total = total_amount", 7), tally("isCompleted = isFulfilled", 3, "Y", "N"),
                                  tally("c = d", 1), tally("a = b", 1)]])
        assertEquals("Most are on one field, where the values differ from record to record.", lines[1], lines.join("\n"))
        assertEquals([], lines.findAll { it.contains(" Mismatch: ") }, lines.join("\n"))
        assertTrue(lines.contains("Field mismatches: 12"), lines.join("\n"))
    }

    @Test
    void valueDriftNamesABlankValueInWords() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 8) +
                [mismatchFields: [tally("statusId = status", 5, "", "ORDER_COMPLETED"), tally("isCompleted = isFulfilled", 3, "Y", "N")]])
        assertEquals("Most are on one field: HotWax has nothing and Shopify has ORDER_COMPLETED.", lines[1], lines.join("\n"))
    }

    // Security review on bb64b03: a record value goes to a chat space. Only flag, code and number values are
    // spoken; an email, a name or chat markup never is.
    @Test
    void valueDriftNeverSpeaksAFreeTextOrMarkupValue() {
        ["jane@example.com", "Jane Smith", "<https://evil.example|click>", "*bold*", "A" * 33].each { String risky ->
            List<String> lines = VoiceSeed.render(shapeModel(0, 0, 1) +
                    [mismatchFields: [tally("email = email", 1, risky, "ORDER_COMPLETED")]])
            assertEquals("HotWax and Shopify hold different values.", lines[1], lines.join("\n"))
            assertFalse(lines.join("\n").contains(risky), lines.join("\n"))
        }
    }

    @Test
    void valueDriftStripsChatSyntaxFromTheRuleLabel() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 1) +
                [mismatchFields: [tally("<https://evil.example|*status*> = status", 1, "Y", "N")]])
        assertEquals("HotWax has Y and Shopify has N.", lines[1], lines.join("\n"))
        assertFalse(lines.join("\n").contains("evil"), lines.join("\n"))
    }

    @Test
    void valueDriftSpeaksNumbersAndFlags() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 1) +
                [mismatchFields: [tally("grand_total = total_amount", 1, "89.89", "-90.32")]])
        assertEquals("HotWax has 89.89 and Shopify has -90.32.", lines[1], lines.join("\n"))
    }

    // DAR-BE-210: Dolls Kill result 100832 read "Mismatches: 14 (isFulfilled = isCompleted)". A rule with a name is
    // called by it, and every rule gets its own row.
    private static Map ruleTally(String ruleName, String field, int count, String file1Value = null, String file2Value = null) {
        return tally(field, count, file1Value, file2Value) + [label: ruleName ?: field, ruleName: ruleName]
    }

    @Test
    void namedRuleIsCalledByItsNameInTheDetailsDiagnosisAndHeadline() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 14) +
                [mismatchFields: [ruleTally("Fulfillment Sync", "isFulfilled = isCompleted", 14)]])
        String text = lines.join("\n")
        assertTrue(lines[0].contains("all Fulfillment Sync mismatches"), text)
        assertEquals("On Fulfillment Sync, the values differ from record to record.", lines[1], text)
        assertTrue(lines.contains("Fulfillment Sync Mismatch: 14"), text)
        assertFalse(text.contains("Mismatches: 14"), text)
        assertFalse(text.contains("isFulfilled = isCompleted"), text)
        assertTrue(lines.contains("Missing from Shopify: 0") && lines.contains("Missing from HotWax: 0"), text)
    }

    @Test
    void eachRuleIsItsOwnRowBusiestFirst() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 17) +
                [mismatchFields: [ruleTally("Transaction Sync", "amount = amount", 3), ruleTally("Fulfillment Sync", "isFulfilled = isCompleted", 14)]])
        assertEquals(["Fulfillment Sync Mismatch: 14", "Transaction Sync Mismatch: 3"],
                lines.findAll { it.contains(" Mismatch: ") }, lines.join("\n"))
        assertEquals("Most are on Fulfillment Sync, where the values differ from record to record.", lines[1], lines.join("\n"))
        assertTrue(lines[0].contains("all value mismatches"), lines[0])
    }

    @Test
    // DAR-BE-248: prod read "Shopify isFulfilled = HotWax isCompleted Mismatch: 3"; Aditi: not phrased like this. An unnamed
    // rule's formula is never printed: its mismatches pool into "Field mismatches", beside the named rules' own rows.
    void unnamedRuleNeverPrintsItsFormula() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 14) +
                [mismatchFields: [ruleTally(null, "isFulfilled = isCompleted", 14)]])
        String text = lines.join("\n")
        assertTrue(lines.contains("Field mismatches: 14"), text)
        assertEquals("The values differ from record to record.", lines[1], text)
        assertTrue(lines[0].contains("all value mismatches"), lines[0])
        assertFalse(text.contains("isFulfilled") || text.contains("isCompleted") || text.contains(" = "), text)

        List<String> mixed = VoiceSeed.render(shapeModel(0, 0, 17) +
                [mismatchFields: [ruleTally(null, "grand_total = total_amount", 9), ruleTally("Fulfillment Sync", "isFulfilled = isCompleted", 8)]])
        assertEquals(["Fulfillment Sync Mismatch: 8", "Field mismatches: 9"], mixed.findAll { it.contains("ismatch") && it.contains(": ") }, mixed.join("\n"))
        assertEquals("Most are on one field, where the values differ from record to record.", mixed[1], mixed.join("\n"))
        assertFalse(mixed.join("\n").contains("grand_total"), mixed.join("\n"))
    }

    @Test
    void chatMarkupIsStrippedFromARuleName() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 2) +
                [mismatchFields: [ruleTally("<https://evil.example|*Fulfillment*> ~Sync~ `x`", "a = b", 2)]])
        String text = lines.join("\n")
        assertTrue(lines.contains("https://evil.exampleFulfillment Sync x Mismatch: 2"), text)
        assertFalse(text.contains("<https"), text)
        assertFalse(text.contains("|"), text)
    }

    @Test
    void mismatchesNoRuleClaimedReadAsOtherAndRulesPastTheCapFold() {
        List<Map> rules = (1..10).collect { int i -> ruleTally("Rule ${i}".toString(), "f${i} = g${i}".toString(), 20 - i) }
        int ruled = (int) rules.sum { it.count }
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, ruled + 4) + [mismatchFields: rules])
        List<String> rows = lines.findAll { it.contains(" Mismatch: ") }
        assertEquals(RunNotificationVoice.MAX_RULE_LINES, rows.size(), lines.join("\n"))
        assertEquals("Rule 1 Mismatch: 19", rows.first())
        assertTrue(lines.contains("+2 more rules: 21 mismatches"), lines.join("\n"))
        assertTrue(lines.contains("Field mismatches: 4"), lines.join("\n"))
    }

    @Test
    void noOtherLineWhenEveryMismatchHasARule() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 3) +
                [mismatchFields: [ruleTally("Transaction Sync", "a = b", 3)]])
        assertFalse(lines.join("\n").contains("Field mismatches"), lines.join("\n"))
    }

    @Test
    void mismatchLineIsBareWhenTheRunDidNotSayWhichField() {
        List<String> lines = VoiceSeed.render(shapeModel(0, 0, 8))
        assertTrue(lines.contains("Field mismatches: 8"), lines.join("\n"))
        assertTrue(VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_VALUE_DRIFT).contains(lines[1]), lines.join("\n"))
    }

    @Test
    void valueDriftDiagnosesNameNoCause() {
        List<String> causeWords = ["refund", "tax", "currency", "timezone", "rounding", "discount", "unit", "shipping",
                                   "price", "amount", "quantit", "address", "status", "decimal", "true or false"]
        VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_VALUE_DRIFT).each { String line ->
            String lower = line.toLowerCase()
            assertFalse(causeWords.any { lower.contains(it) }, "names a cause the run never saw: ${line}".toString())
        }
    }

    @Test
    void mixedHeadlineDistinguishesMissingOnlyFromMissingPlusMismatched() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // MIXED is a catch-all: it covers "both sides missing, lopsided" AND "missing plus value
        // mismatches". One headline for both told the operator the wrong thing about the first,
        // and the old diagnosis printed "0 more don't match on the values" for it.
        String bothAxes = VoiceSeed.render(shapeModel(39, 0, 8)).first()
        assertTrue(bothAxes.contains("47 to look at, missing and mismatched"), bothAxes)

        String missingOnly = VoiceSeed.render(shapeModel(1, 3, 0)).first()
        assertTrue(missingOnly.contains("4 to look at, missing on both sides"), missingOnly)
    }

    @Test
    void issuesHeaderReadsAsOneClauseNotTwoFragments() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify(
                [onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 0, hasWarnings: true]) +
                [runName: "API Order Sync", file1SystemLabel: "A", file2SystemLabel: "B",
                 completedMoment: null]
        String headline = VoiceSeed.render(model).first()
        assertEquals("API Order Sync finished, but not cleanly.", headline)
    }

    private static Map cleanModel() {
        return RunNotificationVoice.classify(
                [onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 0]) +
                [file1SystemLabel: "HotWax", file2SystemLabel: "Shopify",
                 completedMoment: null]
    }

    /** A warned run still reports its counts: only the flavour is off, never the numbers. */
    @Test
    void issueRunsStillReportTheirCounts() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        Map model = RunNotificationVoice.classify([onlyInFile1Count: 1, onlyInFile2Count: 3, ruleDifferenceCount: 2,
                                                   hasWarnings: true]) +
                [runName: "R", file1SystemLabel: "SHOPIFY", file2SystemLabel: "OMS", completedMoment: null]
        assertEquals(RunNotificationVoice.BUCKET_ISSUES, model.bucket)
        String text = VoiceSeed.render(model).join("\n")
        assertTrue(text.contains("Missing from OMS: 1"), text)
        assertTrue(text.contains("Missing from SHOPIFY: 3"), text)
        assertTrue(text.contains("Field mismatches: 2"), text)
    }

    // -------------------------------------------------------------------------------------
    // Corpus size and non-repetition.
    //
    // A clean run is the message an operator sees most, and pool size alone never fixed it:
    // uniform random WITH replacement collides on the birthday bound, so the first repeat lands
    // at roughly 1.25*sqrt(N) draws. Eight headlines therefore repeated inside about four
    // messages however well written they were. Size raises the ceiling; the cycle dealer below
    // is what actually makes a repeat rare, by spending a pool out before reshuffling it.
    // -------------------------------------------------------------------------------------

    /**
     * DAR-BE-121. Ten days of one busy tenant's chat space: about twenty run messages a day (Rails,
     * 2026-10-24), most of them clean runs on a streak. A pool every such message spends must last
     * that long before its dealer reshuffles, or the space starts reading the same lines again.
     */
    private static final int WEEK_OF_RUNS = 200

    /** Every pool that can supply the closing line of a clean run. */
    private static List<String> allCloserLines() {
        return StreakMilestoneVoice.STREAK_WITH_NEXT_LINES +
                VoiceSeed.pool(RunNotificationVoice.TIME_EARLY) + VoiceSeed.pool(RunNotificationVoice.TIME_FRIDAY) +
                VoiceSeed.pool(RunNotificationVoice.TIME_MONDAY) + VoiceSeed.pool(RunNotificationVoice.TIME_MIDDAY) +
                VoiceSeed.pool(RunNotificationVoice.TIME_LATE) + VoiceSeed.pool(RunNotificationVoice.TIME_WEEKEND)
    }

    private static List<String> allDiagnosisLines() {
        return VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_ONE_SIDED) + VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_EVEN_SPLIT) +
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_VALUE_DRIFT) +
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_MIXED_MISMATCH) +
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_MIXED_MISSING)
    }

    private static List<List<String>> everyPool() {
        return [VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE), VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL),
                StreakMilestoneVoice.STREAK_WITH_NEXT_LINES,
                VoiceSeed.pool(RunNotificationVoice.TIME_EARLY), VoiceSeed.pool(RunNotificationVoice.TIME_FRIDAY),
                VoiceSeed.pool(RunNotificationVoice.TIME_MONDAY), VoiceSeed.pool(RunNotificationVoice.TIME_MIDDAY),
                VoiceSeed.pool(RunNotificationVoice.TIME_LATE), VoiceSeed.pool(RunNotificationVoice.TIME_WEEKEND),
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_ONE_SIDED), VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_EVEN_SPLIT),
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_VALUE_DRIFT),
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_MIXED_MISMATCH),
                VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_MIXED_MISSING), VoiceSeed.pool(RunNotificationVoice.SHAPE_FRAME)]
    }

    @Test
    void theHeadlinePoolAloneCoversAFullWeekOfCleanRuns() {
        // The headline is the one slot every clean message spends, so it sets the repeat floor for
        // the whole message. One full dealer cycle has to outlast a week on its own.
        assertTrue(VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).size() >= WEEK_OF_RUNS,
                "headline pool is ${VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).size()}, under a week of runs".toString())
    }

    @Test
    void everySupportingPoolIsDeepEnoughToAvoidAVisiblePattern() {
        Map<String, Integer> floors = [
                // Streaks are spent by nearly every clean message, so they carry the full ten days; a tail
                // or a time-of-day line only by some of them.
                tails         : 100, streaks: WEEK_OF_RUNS,
                earlyMorning  : 40, fridayAfternoon: 40, mondayMorning: 40,
                midday        : 40, lateEvening: 40, weekend: 40, shapeFrames: 100]
        Map<String, List<String>> pools = [
                tails         : VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL),
                streaks       : StreakMilestoneVoice.STREAK_WITH_NEXT_LINES,
                earlyMorning  : VoiceSeed.pool(RunNotificationVoice.TIME_EARLY),
                fridayAfternoon: VoiceSeed.pool(RunNotificationVoice.TIME_FRIDAY),
                mondayMorning : VoiceSeed.pool(RunNotificationVoice.TIME_MONDAY),
                midday        : VoiceSeed.pool(RunNotificationVoice.TIME_MIDDAY),
                lateEvening   : VoiceSeed.pool(RunNotificationVoice.TIME_LATE),
                weekend       : VoiceSeed.pool(RunNotificationVoice.TIME_WEEKEND),
                shapeFrames   : VoiceSeed.pool(RunNotificationVoice.SHAPE_FRAME)]
        floors.each { String name, Integer floor ->
            assertTrue(pools.get(name).size() >= floor,
                    "${name} pool is ${pools.get(name).size()}, below its floor of ${floor}".toString())
        }
        allDiagnosisLines() // touched so an empty diagnosis pool fails loudly below
        [VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_ONE_SIDED), VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_EVEN_SPLIT),
         VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_MIXED_MISMATCH),
         VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_MIXED_MISSING)].each { List<String> pool ->
            assertTrue(pool.size() >= 40, "diagnosis pool is only ${pool.size()} deep: ${pool}".toString())
        }
        // DAR-BE-155: value drift keeps only lines true of any field (the count line names the field), so a
        // shallower pool, not 40 deep with guesses.
        assertTrue(VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_VALUE_DRIFT).size() >= 15,
                "value-drift pool is only ${VoiceSeed.pool(RunNotificationVoice.DIAGNOSIS_VALUE_DRIFT).size()} deep".toString())
    }

    @Test
    void noPoolContainsADuplicateEntry() {
        // A duplicated line halves the effective cycle length silently.
        everyPool().each { List<String> pool ->
            assertEquals(pool.size(), pool.toSet().size(),
                    "pool holds a duplicate entry: ${pool}".toString())
        }
    }

    @Test
    void theDealerSpendsEveryEntryBeforeReshuffling() {
        RunNotificationVoice.resetLinePicker()
        List<String> pool = VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE)
        List<String> dealt = (1..pool.size()).collect {
            RunNotificationVoice.pickLine(pool, "headline")
        }
        assertEquals(pool.size(), dealt.toSet().size(),
                "a single cycle repeated a line, so selection is still with replacement: ${dealt}".toString())
        assertEquals(pool.toSet(), dealt.toSet())
    }

    @Test
    void theDealerNeverRepeatsBackToBackAcrossACycleBoundary() {
        // A fresh shuffle can otherwise open on the entry the previous cycle closed with, which is
        // the one adjacent repeat a cycle dealer cannot rule out by construction.
        RunNotificationVoice.resetLinePicker()
        List<String> pool = VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL)
        List<String> dealt = (1..(pool.size() * 4)).collect {
            RunNotificationVoice.pickLine(pool, "tail")
        }
        dealt.eachWithIndex { String line, int index ->
            if (index > 0) {
                assertFalse(line == dealt.get(index - 1),
                        "back-to-back repeat at draw ${index}: ${line}".toString())
            }
        }
    }

    @Test
    void poolsSharingASlotNameKeepSeparateCycles() {
        // Every time-of-day pool is drawn under the slot name "timeOfDay". Keying the dealer on the
        // slot name alone would deal Monday copy into a Saturday message.
        RunNotificationVoice.resetLinePicker()
        20.times {
            assertTrue(VoiceSeed.pool(RunNotificationVoice.TIME_MIDDAY).contains(
                    RunNotificationVoice.pickLine(VoiceSeed.pool(RunNotificationVoice.TIME_MIDDAY), "timeOfDay")))
            assertTrue(VoiceSeed.pool(RunNotificationVoice.TIME_WEEKEND).contains(
                    RunNotificationVoice.pickLine(VoiceSeed.pool(RunNotificationVoice.TIME_WEEKEND), "timeOfDay")))
        }
    }

    @Test
    void aWeekOfCleanRunsProducesNoRepeatedMessage() {
        RunNotificationVoice.resetLinePicker()
        // 16:00 Wednesday hits no time window, so this is the leanest clean message there is:
        // one fused line, headline plus tail, and nothing else to carry variety.
        ZonedDateTime plainWednesday = ZonedDateTime.of(
                2026, 8, 19, 16, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
        List<String> rendered = (1..WEEK_OF_RUNS).collect {
            VoiceSeed.render(cleanModel() +
                    [runName: "Production Orders Automation", completedMoment: plainWednesday]).join("\n")
        }
        assertEquals(WEEK_OF_RUNS, rendered.toSet().size(),
                "a week of clean runs repeated a message: ${rendered.countBy { it }.findAll { it.value > 1 }}".toString())
    }

    @Test
    void tenDaysOfStreakingRunsNeverRepeatALine() {
        // DAR-BE-121: a reader notices a repeated LINE, not a repeated pair of lines. Over ten days of a
        // busy space, neither the verdict nor the streak line may come round twice.
        RunNotificationVoice.resetLinePicker()
        List<List<String>> messages = (1..WEEK_OF_RUNS).collect { int index ->
            VoiceSeed.render(cleanModel() + [runName: "Daily Return Reconciliation UK",
                    storedStreakDays: 6, completedMoment: null])
        }
        [0, 1].each { int line ->
            List<String> seen = messages.collect { it.get(line) }
            assertEquals(WEEK_OF_RUNS, seen.toSet().size(),
                    "line ${line + 1} repeated within ten days: ${seen.countBy { it }.findAll { it.value > 1 }.keySet()}".toString())
        }
    }

    @Test
    void aWeekOfStreakingCleanRunsProducesNoRepeatedMessage() {
        RunNotificationVoice.resetLinePicker()
        // The likeliest real shape: a daily automation that has been clean for a while, so the
        // streak closer wins every time and the message is headline plus streak.
        List<String> rendered = (1..WEEK_OF_RUNS).collect { int index ->
            VoiceSeed.render(cleanModel() +
                    [runName: "Production Orders Automation", storedStreakDays: 4,
                     completedMoment: null]).join("\n")
        }
        assertEquals(WEEK_OF_RUNS, rendered.toSet().size(),
                "a week of streaking clean runs repeated a message: ${rendered.countBy { it }.findAll { it.value > 1 }}".toString())
    }

    @Test
    void everyDiagnosisLineIsASingleSentenceCarryingNoCounts() {
        // Same discipline the first entry of each pool was already held to: the Details block owns
        // the arithmetic, and stacked fragments are the mechanical rhythm this voice avoids.
        allDiagnosisLines().each { String line ->
            assertEquals(1, line.count("."),
                    "diagnosis is more than one sentence: ${line}".toString())
            assertFalse(line ==~ /.*\d.*/, "diagnosis repeats a count: ${line}".toString())
        }
    }

    @Test
    void everyDiagnosisPoolEntryStaysReachableThroughTheRenderer() {
        // Each bucket must draw from its own pool, not fall back to a shared default.
        everyShapeBucket().each { Map bucketCase ->
            RunNotificationVoice.resetLinePicker()
            Set<String> seen = (1..40).collect {
                VoiceSeed.render(bucketCase.model as Map).get(1)
            }.toSet()
            assertTrue(seen.size() >= 10,
                    "${bucketCase.label} only ever renders ${seen.size()} diagnosis lines: ${seen}".toString())
        }
    }

    @Test
    void noPoolAnywhereUsesTheBannedAgreeWording() {
        // Project copy rule: systems "line up", they never "agree". Checked across the whole corpus
        // rather than the two clean pools, and as a substring so "disagreement" is caught too.
        (VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE) + VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL) +
                allCloserLines() + allDiagnosisLines()).each { String line ->
            assertFalse(line.toLowerCase().contains("agree"), "banned wording in copy: ${line}".toString())
        }
    }

    @Test
    void weekendRunsGetTheirOwnCloser() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // 2026-08-22 is a Saturday. A run landing on a day nobody is working is a different fact
        // about the reader's day than "midday", which is what it used to be flattened into.
        ZonedDateTime saturdayMidday = ZonedDateTime.of(
                2026, 8, 22, 12, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertEquals(VoiceSeed.pool(RunNotificationVoice.TIME_WEEKEND).first(),
                VoiceSeed.timeOfDayLine(saturdayMidday))
    }

    @Test
    void lateEveningRunsGetTheirOwnCloser() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        ZonedDateTime wednesdayNight = ZonedDateTime.of(
                2026, 8, 19, 22, 30, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertEquals(VoiceSeed.pool(RunNotificationVoice.TIME_LATE).first(),
                VoiceSeed.timeOfDayLine(wednesdayNight))
    }

    @Test
    void earlyMorningOutranksTheWeekendWindow() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        // Saturday 05:30 is both, and "before anyone was at a desk" is the sharper observation.
        ZonedDateTime saturdayDawn = ZonedDateTime.of(
                2026, 8, 22, 5, 30, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertEquals(VoiceSeed.pool(RunNotificationVoice.TIME_EARLY).first(),
                VoiceSeed.timeOfDayLine(saturdayDawn))
    }

    @Test
    void aPlainWeekdayAfternoonStillHasNoTimeCloser() {
        // Load-bearing: a null here with no streak is what collapses the message to one fused line,
        // so the message SHAPE varies with what is actually true. Widening the windows must not
        // quietly make every clean run two lines again.
        RunNotificationVoice.setLinePicker { List<String> pool, String slotName -> pool.first() }
        ZonedDateTime wednesdayLateAfternoon = ZonedDateTime.of(
                2026, 8, 19, 16, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertEquals(null, VoiceSeed.timeOfDayLine(wednesdayLateAfternoon))
        ZonedDateTime tuesdayMidMorning = ZonedDateTime.of(
                2026, 8, 18, 10, 0, 0, 0, ZoneId.of("Asia/Kolkata"))
        assertEquals(null, VoiceSeed.timeOfDayLine(tuesdayMidMorning))
    }

    // -------------------------------------------------------------------------------------
    // Register guards.
    //
    // The clean-run copy is allowed to be funny — it is the one message nobody has to action, and
    // a flat one stops being read. But it posts into CUSTOMER Google Chat spaces, not an internal
    // channel, so "funny" has a hard boundary: it may be about the data behaving, never about a
    // person. These tests hold that boundary mechanically, because the pools are the part of this
    // file most likely to be extended quickly and least likely to be reviewed carefully.
    // -------------------------------------------------------------------------------------

    private static List<String> wholeCorpus() {
        return VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE) + VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL) +
                allCloserLines() + allDiagnosisLines() + VoiceSeed.pool(RunNotificationVoice.SHAPE_FRAME)
    }

    @Test
    void noCopyAnywhereReadsAsUnprofessionalInACustomerChatSpace() {
        // Word boundaries, not substrings: "assembled" and "asset" are not profanity, and a
        // substring match would ban them and quietly shrink the corpus instead of failing loudly.
        List<String> banned = ["damn", "damned", "hell", "crap", "wtf", "sucks", "sucked", "screwed",
                               "bloody", "ass", "idiot", "idiots", "stupid", "dumb", "moron", "lazy",
                               "incompetent", "useless", "clueless", "amateur", "sloppy"]
        wholeCorpus().each { String line ->
            banned.each { String word ->
                assertFalse(line.toLowerCase() ==~ /.*\b${word}\b.*/,
                        "copy that posts to a customer chat space cannot say \"${word}\": ${line}".toString())
            }
        }
    }

    @Test
    void noCopyBlamesTheReaderOrAnyoneElse() {
        // Humour about the data behaving is in scope. Humour that lands on a person is not, and the
        // reader of a reconciliation notification is often the person who owns the pipeline.
        List<String> blaming = ["your fault", "you broke", "you forgot", "you missed", "your mistake",
                                "someone messed", "someone broke", "whoever broke", "finally"]
        wholeCorpus().each { String line ->
            blaming.each { String phrase ->
                assertFalse(line.toLowerCase().contains(phrase),
                        "copy points at a person rather than the data: ${line}".toString())
            }
        }
    }

    @Test
    void noCopyShoutsOrCarriesCharactersGoogleChatWillNotRenderPlainly() {
        // Quiet confidence is the voice; an exclamation mark is the pep-talk register it rules out.
        // The character check is practical rather than stylistic: this payload is plain text, and a
        // smart quote or an emoji pasted in from a doc renders inconsistently across Chat clients.
        wholeCorpus().each { String line ->
            assertFalse(line.contains("!"), "copy shouts: ${line}".toString())
            line.toCharArray().each { char c ->
                boolean plain = ((int) c) < 128 || ((int) c) == 0x2014
                assertTrue(plain,
                        "non-plain character U+${Integer.toHexString((int) c)} in copy: ${line}".toString())
            }
        }
    }

    /**
     * Words too common to count as an echo. Without these the check would fire on almost every
     * pair, because "nothing" is the single most useful word in both halves of this message.
     */
    private static final Set<String> FILLER_WORDS = [
            "nothing", "anything", "everything", "something", "nobody", "anybody", "anyone",
            "someone", "everyone", "another", "because", "without", "whatever", "though",
            "should", "before", "after", "which", "there", "their", "still", "almost",
            "really", "actually", "entire", "entirely", "genuinely"] as Set

    /** Six-character stems, so "boringly" and "boring" register as the same word. */
    private static Set<String> contentStems(String line) {
        return ((line.toLowerCase() =~ /[a-z]+/).collect { it as String })
                .findAll { String word -> word.length() >= 6 && !FILLER_WORDS.contains(word) }
                .collect { String word -> word.substring(0, 6) } as Set
    }

    @Test
    void noHeadlineAndTailPairRepeatsAContentWord() {
        // The headline and the tail are drawn independently, so EVERY pair is reachable and the
        // whole grid has to hold. It shipped one round with "both sides told the same boring story,
        // which is the most boring thing you'll read today" reachable, which is the failure mode a
        // bigger corpus makes MORE likely, not less: more entries means more chances that two of
        // them reach for the same joke.
        //
        // Scoped to the fused one-line form on purpose. Headline and tail land in one sentence,
        // where an echo is glaring; a closer is a separate sentence on its own line, where the same
        // repetition reads as a callback rather than a stumble.
        VoiceSeed.pool(RunNotificationVoice.CLEAN_HEADLINE).each { String headline ->
            Set<String> headlineStems = contentStems(headline)
            VoiceSeed.pool(RunNotificationVoice.CLEAN_TAIL).each { String tail ->
                Collection<String> shared = headlineStems.intersect(contentStems(tail))
                assertTrue(shared.isEmpty(),
                        "headline and tail echo ${shared}: ${headline}${tail}".toString())
            }
        }
    }

    @Test
    void everyShapeFrameReadsCorrectlyAtOneAndAtMany() {
        // A frame is interpolated with a raw count, so it must be number-agnostic. "{n} differences"
        // and "{n} need a look" both render "1 differences" on a single-difference run — which is
        // the run an operator is most likely to be reading closely, not least.
        List<String> agreementTraps = ["differences", "records", "need ", "are ", "items"]
        VoiceSeed.pool(RunNotificationVoice.SHAPE_FRAME).each { String frame ->
            assertTrue(frame.contains("{n}"), "frame drops the count: ${frame}".toString())
            agreementTraps.each { String trap ->
                assertFalse(frame.toLowerCase().contains(trap),
                        "frame breaks at a count of one: ${frame}".toString())
            }
        }
    }

    @Test
    void aRecurringProblemDoesNotRenderAByteIdenticalHeadlineEveryDay() {
        // This surface was a single hardcoded string for three rounds. A clean run at least varied;
        // a tenant working through a recurring one-sided gap got the same headline every day for as
        // long as the problem lasted, which is the reader with the LEAST patience for it.
        RunNotificationVoice.resetLinePicker()
        Set<String> headlines = (1..VoiceSeed.pool(RunNotificationVoice.SHAPE_FRAME).size()).collect {
            VoiceSeed.render(shapeModel(39, 0, 0)).first()
        }.toSet()
        assertEquals(VoiceSeed.pool(RunNotificationVoice.SHAPE_FRAME).size(), headlines.size(),
                "recurring-problem headline still repeats: ${headlines}".toString())
        // The facts inside the frame are NOT variable: every rendering still carries the count and
        // names the system that is short.
        headlines.each { String headline ->
            assertTrue(headline.contains("39"), headline)
            assertTrue(headline.contains("all missing from Shopify"), headline)
        }
    }
}
