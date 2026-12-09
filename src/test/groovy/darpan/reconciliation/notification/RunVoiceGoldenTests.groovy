package darpan.reconciliation.notification

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-312: every line of every run voice pool, rendered on every message path that uses it, is byte for byte what the
 * pools in code rendered before they became data (data/RunVoiceSeedData.xml, read as the service reads its rows).
 * src/test/resources/voice-golden/run-voice.txt was written by this test on darpan 706ff6da, when the pools were still
 * static lists in RunNotificationVoice; it is never rewritten.
 */
class RunVoiceGoldenTests {
    static final Path GOLDEN = Path.of("src/test/resources/voice-golden/run-voice.txt")
    static final ZoneId UTC = ZoneId.of("UTC")

    @AfterEach
    void reset() { RunNotificationVoice.resetForTests() }

    /** A message path: its counts, its completion moment, and the bucket it must land in. */
    static List<List> paths() {
        return [
                ["clean, tail", [differenceCount: 0], null, RunNotificationVoice.BUCKET_CLEAN],
                ["clean, early morning", [differenceCount: 0], ZonedDateTime.of(2026, 12, 8, 5, 0, 0, 0, UTC), RunNotificationVoice.BUCKET_CLEAN],
                ["clean, late evening", [differenceCount: 0], ZonedDateTime.of(2026, 12, 8, 22, 0, 0, 0, UTC), RunNotificationVoice.BUCKET_CLEAN],
                ["clean, weekend", [differenceCount: 0], ZonedDateTime.of(2026, 12, 12, 10, 0, 0, 0, UTC), RunNotificationVoice.BUCKET_CLEAN],
                ["clean, friday afternoon", [differenceCount: 0], ZonedDateTime.of(2026, 12, 11, 13, 0, 0, 0, UTC), RunNotificationVoice.BUCKET_CLEAN],
                ["clean, monday morning", [differenceCount: 0], ZonedDateTime.of(2026, 12, 7, 9, 0, 0, 0, UTC), RunNotificationVoice.BUCKET_CLEAN],
                ["clean, midday", [differenceCount: 0], ZonedDateTime.of(2026, 12, 9, 13, 0, 0, 0, UTC), RunNotificationVoice.BUCKET_CLEAN],
                ["one sided", [onlyInFile1Count: 5, onlyInFile2Count: 0, ruleDifferenceCount: 0], null, RunNotificationVoice.BUCKET_ONE_SIDED],
                ["even split", [onlyInFile1Count: 5, onlyInFile2Count: 5, ruleDifferenceCount: 0], null, RunNotificationVoice.BUCKET_EVEN_SPLIT],
                ["value drift", [onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 3], null, RunNotificationVoice.BUCKET_VALUE_DRIFT],
                ["mixed, mismatches", [onlyInFile1Count: 5, onlyInFile2Count: 0, ruleDifferenceCount: 2], null, RunNotificationVoice.BUCKET_MIXED],
                ["mixed, missing", [onlyInFile1Count: 5, onlyInFile2Count: 1, ruleDifferenceCount: 0], null, RunNotificationVoice.BUCKET_MIXED],
                ["duplicates", [onlyInFile1Count: 0, onlyInFile2Count: 0, ruleDifferenceCount: 0, duplicateDifferenceCount: 2], null, RunNotificationVoice.BUCKET_DUPLICATES],
        ]
    }

    /** The model a path renders from. */
    static Map model(Map counts, ZonedDateTime moment) {
        return RunNotificationVoice.classify(counts) +
                [runName: "Orders Check", file1SystemLabel: "Shopify", file2SystemLabel: "HotWax", completedMoment: moment,
                 voicePools: VoiceSeed.pools()]
    }

    /**
     * Each path renders once per index up to its largest pool (the clean headlines count only on the first path), the picker dealing entry (index mod pool size) from every
     * pool it draws: every entry of every pool the path uses is rendered at least once.
     */
    static String renderAll() {
        StringBuilder out = new StringBuilder()
        paths().each { List path ->
            Map model = model(path[1] as Map, path[2] as ZonedDateTime)
            assertEquals(path[3], model.bucket, path[0] as String)
            Set<Integer> sizes = [] as Set
            // The headline pool is walked whole on the first path; elsewhere it rides along with the path's own pools.
            boolean first = path[0] == "clean, tail"
            RunNotificationVoice.setLinePicker { List<String> pool, String slot ->
                if (first || slot != "headline") sizes.add(pool.size())
                pool.first()
            }
            RunNotificationVoice.renderLines(model)
            int rounds = sizes ? sizes.max() : 1
            (0..<rounds).each { int i ->
                RunNotificationVoice.setLinePicker { List<String> pool, String slot -> pool.get(i % pool.size()) }
                out.append("== ").append(path[0]).append(" #").append(i).append('\n')
                RunNotificationVoice.renderLines(model).each { out.append(it).append('\n') }
            }
        }
        return out.toString()
    }

    @Test
    void everyPoolLineRendersAsItDidInCode() {
        String rendered = renderAll()
        assertEquals(Files.readString(GOLDEN), rendered)
        assertTrue(rendered.count("== ") > 400, "every pool entry is rendered")
    }
}
