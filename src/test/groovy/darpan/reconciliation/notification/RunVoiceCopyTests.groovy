package darpan.reconciliation.notification

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-312: what an edit of a run voice pool can do to a message, and what it falls back to. */
class RunVoiceCopyTests {
    static final String HEADLINE = RunNotificationVoice.CLEAN_HEADLINE
    static final String FRAME = RunNotificationVoice.SHAPE_FRAME
    static final String TAIL = RunNotificationVoice.CLEAN_TAIL

    @AfterEach
    void reset() { RunNotificationVoice.resetForTests() }

    @Test
    void theSeedHoldsEveryPoolTheRendererDrawsAndNoOther() {
        assertEquals(RunNotificationVoice.POOLS as Set, VoiceSeed.pools().keySet())
        VoiceSeed.pools().each { String id, List<String> lines -> assertTrue(lines.size() > 1, id) }
    }

    @Test
    void everyShippedPartFitsAnEditAndThePartsAreNumberedFromOne() {
        Map<String, String> blocks = VoiceSeed.blocks()
        blocks.each { String id, String text -> assertTrue(text.length() <= 1500, "${id}: ${text.length()}") }
        RunNotificationVoice.POOLS.each { String poolId ->
            List<String> parts = RunVoiceCopy.parts(poolId, blocks.keySet())
            assertEquals((1..parts.size()).collect { "${poolId}.${it}".toString() }, parts, poolId)
        }
        assertEquals(blocks.keySet(), RunNotificationVoice.POOLS.collectMany { RunVoiceCopy.parts(it, blocks.keySet()) } as Set, "no stray block")
        assertEquals(["x.1", "x.2", "x.10"], RunVoiceCopy.parts("x", ["x.10", "x.2", "x.1", "x.y", "xx.1", "x"]))
    }

    @Test
    void everyShippedLinePassesItsPoolsRules() {
        VoiceSeed.pools().each { String id, List<String> lines -> assertEquals(lines, RunVoiceCopy.valid(id, lines.join("\n")), id) }
    }

    @Test
    void anEditedLineMissingItsPoolsTokenIsSkippedAndTheRestStay() {
        assertEquals(["{run} is clean", "All clear for {run}"],
                RunVoiceCopy.lines(HEADLINE, "{run} is clean\nEverything matched\nAll clear for {run}", "{run} matched"))
        assertEquals(["{n} to look at"], RunVoiceCopy.lines(FRAME, "{n} to look at\nplenty to look at", "{n} flagged"))
    }

    @Test
    void aLineWithATokenItsPoolDoesNotTakeIsSkipped() {
        assertEquals([", nothing to chase."], RunVoiceCopy.lines(TAIL, ", nothing to chase.\n, {run} is done.\n, {n} left.", ", x."))
        assertEquals(["{run} is clean"], RunVoiceCopy.lines(HEADLINE, "{run} is clean\n{run} has {n} rows", "{run} matched"))
    }

    @Test
    void blankLinesAndWindowsLineEndsAreDroppedButNothingIsTrimmed() {
        assertEquals([", nothing to chase.", "; all square."],
                RunVoiceCopy.lines(TAIL, ", nothing to chase.\r\n\n   \n; all square.\n", ", x."))
    }

    @Test
    void anEditWithNoUsableLineFallsBackToTheShippedLines() {
        assertEquals(["{run} matched", "{run} lined up"], RunVoiceCopy.lines(HEADLINE, "Everything matched\n\n", "{run} matched\n{run} lined up"))
        assertEquals(["{run} matched"], RunVoiceCopy.lines(HEADLINE, null, "{run} matched"))
        assertEquals([], RunVoiceCopy.lines(HEADLINE, null, null))
    }

    @Test
    void withNoPoolsTheMessageStillPostsItsLastResortLines() {
        RunNotificationVoice.setLinePicker { List<String> pool, String slot -> pool.first() }
        Map clean = RunNotificationVoice.classify([differenceCount: 0]) + [runName: "Orders", completedMoment: null]
        assertEquals(["Orders matched every record."], RunNotificationVoice.renderLines(clean))
        Map drift = RunNotificationVoice.classify([onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 3]) +
                [runName: "Orders", file1SystemLabel: "Shopify", file2SystemLabel: "HotWax", voicePools: [:]]
        List<String> lines = RunNotificationVoice.renderLines(drift)
        assertEquals("Orders — 3 to look at, all value mismatches.", lines.first())
        assertTrue(lines.contains("*Details*"), "${lines}")
        assertTrue(!lines.contains(null), "no diagnosis line when its pool is gone: ${lines}")
    }

    @Test
    void anEditedPoolIsDealtAsItsOwnCycle() {
        Map model = RunNotificationVoice.classify([differenceCount: 0]) +
                [runName: "Orders", completedMoment: null, voicePools: [(HEADLINE): ["{run} is square"], (TAIL): [", done."]]]
        assertEquals(["Orders is square, done."], RunNotificationVoice.renderLines(model))
        assertNull(RunNotificationVoice.timeOfDayLine(null, VoiceSeed.pools()))
    }
}
