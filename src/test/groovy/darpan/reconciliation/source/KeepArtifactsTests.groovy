package darpan.reconciliation.source

import groovy.json.JsonOutput
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-318 plan 3b-2b Task 2. The set-aside artifact, on a made-up system (ACME). */
class KeepArtifactsTests {

    @TempDir
    File dir

    @org.junit.jupiter.api.AfterEach
    void forgetFingerprints() { ExtractFingerprint.resetForTests() }

    /** A Keep's whole artifact for file: its rows and a summary whose counts add up to records, as KeepStepSupport writes them. */
    private static void keep(File file, List<List> rows, long records) {
        KeepArtifacts.writeRows(file, rows.iterator())
        KeepArtifacts.writeSummary(file, summary() + [keptCount: records - rows.size(), setAsideCount: (long) rows.size()])
    }

    /** The summary as read back, without the identity writeSummary stamps on it. */
    private static Map withoutIdentity(Map read) {
        return read?.findAll { k, v -> k != KeepArtifacts.IDENTITY }
    }

    private File extract(List records, String name = "acme-orders.json") {
        File file = new File(dir, name)
        file.text = JsonOutput.toJson([records: records, metadata: [system: "ACME"]])
        return file
    }

    private static Map summary() {
        return [sourceFileName: "acme-orders.json",
                rules: [[id: "A:1", sequenceNum: 1, label: "salesChannelEnumId", source: "TENANT"]],
                configuredExclusions: [[sequenceNum: 1, fieldExpression: "salesChannelEnumId", operator: "EXCLUDE_IN", values: ["POS"],
                                        excludedCount: 3, fieldAbsentCount: 0]],
                builtIn: [], keptCount: 3, setAsideCount: 3]
    }

    @Test
    void theSummaryRoundTrips() {
        File file = extract([[n: 0]])
        assertNull(KeepArtifacts.forExtract(file))

        KeepArtifacts.writeSummary(file, summary())

        assertEquals("acme-orders.keep.json", KeepArtifacts.keepFile(file).name)
        assertEquals(summary(), withoutIdentity(KeepArtifacts.forExtract(file)))
        assertEquals([6L, file.length()], (KeepArtifacts.forExtract(file).get(KeepArtifacts.IDENTITY) as Map).with { [it.records as long, it.bytes as long] },
                "writeSummary stamps the extract's identity: its kept plus set-aside records, and its size")
        KeepArtifacts.writeSummary(file, summary() + [configuredExclusions: []])
        assertEquals([], KeepArtifacts.forExtract(file).configuredExclusions)
    }

    /**
     * Final review m3: only a Spark Keep writes a summary, so one beside the extract means its read did not filter it, whatever
     * the read's signals (configuredExclusions, missing flags) say.
     */
    @Test
    void aKeepSummaryBesideTheExtractMeansItWasNotFilteredAtTheRead() {
        File ruled = new File(dir, "ruled-before.json")
        ruled.text = JsonOutput.toJson([records: [[id: "K1"]], metadata: [filters: [configuredExclusions: [[sequenceNum: 1,
                fieldExpression: "status", operator: "EXCLUDE_IN", values: ["VOID"], excludedCount: 0, fieldAbsentCount: 0]]]]])
        File unflagged = extract([[id: "K1"]], "unflagged.json")
        assertTrue(KeepArtifacts.filteredAtRead(ruled), "test precondition")
        assertTrue(KeepArtifacts.filteredAtRead(unflagged, ["isTest"]), "test precondition")

        KeepArtifacts.writeSummary(ruled, summary())
        KeepArtifacts.writeSummary(unflagged, summary())

        assertFalse(KeepArtifacts.filteredAtRead(ruled))
        assertFalse(KeepArtifacts.filteredAtRead(unflagged, ["isTest"]))
        assertTrue(KeepArtifacts.filteredAtRead(new File(dir, "gone.json")), "a missing extract still answers true")
    }

    @Test
    void forEachKeptRecordSkipsExactlyTheListedRows() {
        // A non-object entry in records takes no ordinal: rows count objects only.
        File file = new File(dir, "acme-orders.json")
        file.text = '{"records":[{"n":0},7,{"n":1},{"n":2},"x",{"n":3},{"n":4},{"n":5}],"metadata":{"k":1}}'
        keep(file, [[0, "A:1"], [3, "A:1"], [4, "A:2"]], 6)

        List seen = []
        Map head = KeepArtifacts.forEachKeptRecord(file) { Map record -> seen.add(record.n) }

        assertEquals([1, 2, 5], seen)
        assertEquals([k: 1], head.metadata)
        assertEquals("0\tA:1\n3\tA:1\n4\tA:2\n", KeepArtifacts.rowsFile(file).text)
    }

    @Test
    void forEachKeptRecordReadsEverythingWhenNothingWasSetAside() {
        File file = extract([[n: 0], [n: 1]])
        List seen = []
        KeepArtifacts.forEachKeptRecord(file) { Map record -> seen.add(record.n) }
        assertEquals([0, 1], seen)
    }

    @Test
    void forEachSetAsideRecordNamesEachRecordsRule() {
        File file = extract((0..5).collect { [n: it] })
        keep(file, [[1, "A:1"], [2, "B:9"], [5, "A:1"]], 6)

        List seen = []
        KeepArtifacts.forEachSetAsideRecord(file) { Map record, String ruleId -> seen.add([record.n, ruleId]) }

        assertEquals([[1, "A:1"], [2, "B:9"], [5, "A:1"]], seen)
    }

    @Test
    void writingNoRowsRemovesAStaleRowsFile() {
        File file = extract([[n: 0]])
        KeepArtifacts.writeRows(file, [[0, "A:1"]].iterator())
        assertTrue(KeepArtifacts.rowsFile(file).exists())
        KeepArtifacts.writeRows(file, [].iterator())
        assertFalse(KeepArtifacts.rowsFile(file).exists())
    }

    @Test
    void rowsMustBeStrictlyAscendingAndNothingIsLeftBehind() {
        File file = extract((0..4).collect { [n: it] })
        [[[3, "A:1"], [1, "A:1"]], [[2, "A:1"], [2, "A:1"]]].each { List rows ->
            IllegalArgumentException thrown = assertThrows(IllegalArgumentException) { KeepArtifacts.writeRows(file, rows.iterator()) }
            assertTrue(thrown.message.contains("row ${rows[1][0]}"), thrown.message)
            assertFalse(KeepArtifacts.rowsFile(file).exists())
            assertEquals(["acme-orders.json"], dir.list().toList())
        }
    }

    @Test
    void theRowsReaderIsClosedWhenVisitThrowsAndWhenRowsRunPastTheRecords() {
        File file = extract((0..2).collect { [n: it] })
        int before = KeepArtifacts.OPEN_ROW_READERS.get()
        // a summary matching the extract beside rows from a larger one (a Keep that died between its two writes; KeepArtifacts.pastLastRecord)
        KeepArtifacts.writeRows(file, [[0, "A:1"], [1, "A:1"], [9, "A:1"]].iterator())
        KeepArtifacts.writeSummary(file, summary())
        assertThrows(IllegalStateException) { KeepArtifacts.forEachKeptRecord(file) { Map r -> throw new IllegalStateException("boom") } }
        assertThrows(IllegalStateException) { KeepArtifacts.forEachSetAsideRecord(file) { Map r, String id -> throw new IllegalStateException("boom") } }
        assertThrows(IllegalStateException) { KeepArtifacts.forEachKeptRecord(file) { Map r -> } }
        assertThrows(IllegalStateException) { KeepArtifacts.forEachSetAsideRecord(file) { Map r, String id -> } }

        assertEquals(before, KeepArtifacts.OPEN_ROW_READERS.get(), "a rows reader was left open")
    }

    /**
     * DAR-OPS-029 S05 (conservation): a rows file naming a row the extract does not have was written for another extract (a
     * stale artifact beside a file read again under the same name). Which records it sets aside here is a guess, so both readers
     * refuse it, naming the row and the record count, rather than skip whatever records the numbers happen to land on.
     */
    @Test
    void setAsideRowsPastTheLastRecordAreRefused() {
        // DAR-BE-418: an artifact with an identity never gets here (another extract fails forExtract first); a legacy one can,
        // for the one release it is accepted.
        File file = extract((0..2).collect { [n: it] })
        KeepArtifacts.writeRows(file, [[1, "A:1"], [3, "A:1"]].iterator())
        KeepArtifacts.writeSummary(file, summary())

        List kept = []
        IllegalStateException keptRead = assertThrows(IllegalStateException) { KeepArtifacts.forEachKeptRecord(file) { Map r -> kept.add(r.n) } }
        assertTrue(keptRead.message.contains("row 3") && keptRead.message.contains("3 records"), keptRead.message)
        assertEquals([0, 2], kept, "every record was visited before the mismatch was found")

        IllegalStateException asideRead = assertThrows(IllegalStateException) { KeepArtifacts.forEachSetAsideRecord(file) { Map r, String id -> } }
        assertTrue(asideRead.message.contains("row 3") && asideRead.message.contains("3 records"), asideRead.message)

        KeepArtifacts.writeRows(file, [[0, "A:1"], [2, "A:1"]].iterator())
        List seen = []
        KeepArtifacts.forEachSetAsideRecord(file) { Map r, String id -> seen.add(r.n) }
        assertEquals([0, 2], seen, "the last record can still be set aside")
    }

    /**
     * DAR-BE-418. The case no other guard caught: the extract is read again under the same name, as long as before, with its
     * rows all in range. The artifact describes the earlier file, so it is not this extract's: every record reads as kept,
     * none as set aside, and a read-time filter is judged on the file's own signals again.
     */
    @Test
    void anArtifactAnswersOnlyForTheExtractItWasWrittenOver() {
        File file = extract((0..3).collect { [n: it, status: "A"] })
        keep(file, [[1, "A:1"], [2, "A:1"]], 4)
        assertNotNull(KeepArtifacts.forExtract(file))
        assertEquals([records: 4L, bytes: file.length(), sha256: ExtractFingerprint.of(file)],
                (KeepArtifacts.forExtract(file).get(KeepArtifacts.IDENTITY) as Map).collectEntries { k, v -> [k, k == "sha256" ? v : (v as long)] })
        List skipped = []
        KeepArtifacts.forEachKeptRecord(file) { Map r -> skipped.add(r.n) }
        assertEquals([0, 3], skipped, "precondition: the rows apply to their own extract")

        long length = file.length()
        file.text = JsonOutput.toJson([records: (0..3).collect { [n: it + 4, status: "B"] }, metadata: [system: "ACME"]])
        file.setLastModified(file.lastModified() + 2_000L)
        assertEquals(length, file.length(), "test precondition: a rewrite of the same length")

        assertNull(KeepArtifacts.forExtract(file))
        List kept = []
        KeepArtifacts.forEachKeptRecord(file) { Map r -> kept.add(r.n) }
        assertEquals([4, 5, 6, 7], kept)
        List aside = []
        KeepArtifacts.forEachSetAsideRecord(file) { Map r, String id -> aside.add(r.n) }
        assertEquals([], aside)
        assertTrue(KeepArtifacts.filteredAtRead(file, ["isTest"]), "a stale summary no longer says Keep ran over this file")
    }

    @Test
    void anExtractOfAnotherSizeIsStaleWithoutBeingHashed() {
        File file = extract([[n: 0], [n: 1]])
        keep(file, [[0, "A:1"]], 2)
        file.text = JsonOutput.toJson([records: [[n: 0]], metadata: [system: "ACME"]])
        int hashed = ExtractFingerprint.HASHED.get()
        assertNull(KeepArtifacts.forExtract(file))
        assertEquals(hashed, ExtractFingerprint.HASHED.get())
    }

    /**
     * DAR-BE-418 (Aditi 2026-11-29 10:04, accepted for one release; resolved for 3.8.0, Aditi 2026-12-09): a summary written
     * before identities were recorded is stale like a mismatched one, so every record reads as kept and none as set aside.
     */
    @Test
    void aSummaryWithNoIdentityIsStale() {
        File file = extract([[n: 0], [n: 1]])
        KeepArtifacts.writeRows(file, [[1, "A:1"]].iterator())
        KeepArtifacts.keepFile(file).setText(JsonOutput.toJson(summary()), "UTF-8")
        assertNull(KeepArtifacts.forExtract(file))
        List kept = []
        KeepArtifacts.forEachKeptRecord(file) { Map r -> kept.add(r.n) }
        assertEquals([0, 1], kept)
        List aside = []
        KeepArtifacts.forEachSetAsideRecord(file) { Map r, String id -> aside.add(r.n) }
        assertEquals([], aside)
    }

    /** One version of a file is hashed once; a changed file is hashed again; the stream never holds the file. */
    @Test
    void anExtractIsHashedOncePerVersion() {
        File file = extract((0..50).collect { [n: it] })
        String first = ExtractFingerprint.of(file)
        assertEquals(first, ExtractFingerprint.of(file))
        assertEquals(1, ExtractFingerprint.HASHED.get())
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(file.bytes).encodeHex().toString(), first)

        file.text = JsonOutput.toJson([records: [[n: 99]], metadata: [system: "ACME"]])
        file.setLastModified(file.lastModified() + 2_000L)
        String second = ExtractFingerprint.of(file)
        assertTrue(first != second)
        assertEquals(2, ExtractFingerprint.HASHED.get())
    }

    @Test
    void aFailingFirstReadClosesTheReader() {
        boolean[] closed = [false]
        BufferedReader failing = new BufferedReader(new StringReader("")) {
            @Override
            String readLine() { throw new IOException("disk gone") }

            @Override
            void close() { closed[0] = true; super.close() }
        }
        int before = KeepArtifacts.OPEN_ROW_READERS.get()

        assertThrows(IOException) { new KeepArtifacts.RowReader(failing) }

        assertTrue(closed[0])
        assertEquals(before, KeepArtifacts.OPEN_ROW_READERS.get())
    }

    /**
     * Task 16e (review 16d-M6): a capture whose read applied only its built-in drops (no tenant rules) reports no
     * configuredExclusions. Its records carry none of the fields the side's built-in Keep lines read, which a Spark-era extractor
     * writes on what it flags, so it reads as filtered when those fields are given, and as before when they are not.
     */
    @Test
    void aCaptureWhoseReadAppliedOnlyItsBuiltInsReadsAsFilteredByItsMissingFlags() {
        File builtInOnly = new File(dir, "built-in-only.json")
        // records first, metadata last, as a streaming extractor writes them; its filter block holds built-in counts only
        builtInOnly.text = '{"records":[{"id":"K1","lines":[{"sku":"A"}]},{"id":"K2"}],' +
                '"metadata":{"filters":{"excludedFlaggedCount":2},"isTest":"a metadata key is not a record field"}}'
        assertFalse(KeepArtifacts.filteredAtRead(builtInOnly), "without the fields, only configuredExclusions tells")
        assertTrue(KeepArtifacts.filteredAtRead(builtInOnly, ["isTest"]))
        assertFalse(KeepArtifacts.filteredAtRead(builtInOnly, []))

        File sparkEra = new File(dir, "spark-era.json")
        sparkEra.text = '{"metadata":{"filters":{}},"records":[{"id":"K1"},{"id":"K2","isTest":"Y"},{"id":"K3"}]}'
        assertFalse(KeepArtifacts.filteredAtRead(sparkEra, ["isTest"]), "a record carries the flag: its read left the built-in to Spark")
        File nestedFlag = new File(dir, "nested-flag.json")
        nestedFlag.text = '{"records":[{"id":"K1","lines":[{"isTest":"N","x":{"y":[1,{"z":2}]}}],"after":{"a":1}},{"id":"K2"}],"metadata":{}}'
        assertFalse(KeepArtifacts.filteredAtRead(nestedFlag, ["isTest"]))
        // DAR-OPS-029 S05: Keep reads a record's keys trimmed (JsonRecordLines), so a padded flag key is the flag
        File paddedFlag = new File(dir, "padded-flag.json")
        paddedFlag.text = '{"records":[{"id":"K1"},{"id":"K2"," isTest ":"Y"}],"metadata":{}}'
        assertFalse(KeepArtifacts.filteredAtRead(paddedFlag, ["isTest"]))

        File ruled = new File(dir, "ruled.json")
        ruled.text = JsonOutput.toJson([records: [[id: "K1", isTest: "N"]], metadata: [filters: [configuredExclusions: [[sequenceNum: 1,
                fieldExpression: "status", operator: "EXCLUDE_IN", values: ["VOID"], excludedCount: 0, fieldAbsentCount: 0]]]]])
        assertTrue(KeepArtifacts.filteredAtRead(ruled, ["isTest"]), "read-time configuredExclusions decide, whatever the records carry")
        assertTrue(KeepArtifacts.filteredAtRead(new File(dir, "missing.json"), ["isTest"]))
    }
}
