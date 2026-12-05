package darpan.reconciliation.conclusion

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

class ExcludedRecordsSidecarTests {

    @TempDir
    File dir

    private static final Map RULE = [sequenceNum: 1, fieldExpression: "quantityShipped"]

    @Test
    void namesSitNextToTheExtract() {
        assertEquals("oms-units.excluded.json", ExcludedRecordsSidecar.fileNameFor("oms-units.json"))
        assertEquals("extract.excluded.json", ExcludedRecordsSidecar.fileNameFor("extract"))
    }

    @Test
    void theCollectorKeepsEveryRecordHoweverManyThereAre() {
        // DAR-BE-447 (5), Aditi 2026-12-02: "nothing should be left unchecked EVER". It used to stop at 50,000, and the conclude
        // pass then read every rule-set-aside record as UNKNOWN; the spill is on disk, one record deep in memory.
        Map c = ExcludedRecordsSidecar.newCollector()
        50_003.times { int i -> ExcludedRecordsSidecar.collect(c, [id: i], RULE) }
        assertEquals(50_003, ExcludedRecordsSidecar.records(c).size())
        assertFalse(c.truncated as boolean)
        assertEquals(50_003, c.total)
        assertEquals("1:quantityShipped", ((Map) ExcludedRecordsSidecar.records(c)[0])._excludedBy)
    }

    @Test
    void collectingDoesNotMutateTheCallersRecord() {
        Map record = [id: 1]
        ExcludedRecordsSidecar.collect(ExcludedRecordsSidecar.newCollector(), record, RULE)
        assertFalse(record.containsKey("_excludedBy"))
    }

    @Test
    void roundTripsAndReportsAbsence() {
        File extract = new File(dir, "ns.json")
        extract.text = '{"records":[]}'
        assertFalse(ExcludedRecordsSidecar.read(extract).present as boolean)

        Map c = ExcludedRecordsSidecar.newCollector()
        ExcludedRecordsSidecar.collect(c, [orderId: "M1", orderLineId: "01"], RULE)
        ExcludedRecordsSidecar.write(new File(dir, ExcludedRecordsSidecar.fileNameFor("ns.json")), c, "ns.json")

        Map back = ExcludedRecordsSidecar.read(extract)
        assertTrue(back.present as boolean)
        assertFalse(back.truncated as boolean)
        assertEquals("M1", ((Map) ((List) back.records)[0]).orderId)
    }

    @Test
    void anIntegerBeyondLongRoundTripsExactly() {
        BigInteger big = new BigInteger("123456789012345678901")
        File extract = new File(dir, "big.json")
        extract.text = '{"records":[]}'
        Map c = ExcludedRecordsSidecar.newCollector()
        ExcludedRecordsSidecar.collect(c, [id: big, nested: [n: big, list: [big, 2.5]], d: 1.5, s: "x", l: 42L], RULE)
        Map spilled = ExcludedRecordsSidecar.records(c)[0]
        assertEquals(big, spilled.id, "the spill reader")
        ExcludedRecordsSidecar.write(new File(dir, ExcludedRecordsSidecar.fileNameFor("big.json")), c, "big.json")

        List<Map> seen = []
        Map head = ExcludedRecordsSidecar.forEachRecord(extract) { Map r -> seen.add(r) }
        assertTrue(head.present as boolean)
        Map record = seen[0]
        assertEquals(big, record.id)
        assertEquals(big, ((Map) record.nested).n)
        assertEquals([big, new BigDecimal("2.5")], ((Map) record.nested).list)
        assertEquals(new BigDecimal("1.5"), record.d)
        assertEquals("x", record.s)
        assertEquals(42, record.l)
    }

    @Test
    void aCorruptSidecarReadsAsAbsentNotEmpty() {
        File extract = new File(dir, "ns.json")
        extract.text = '{}'
        new File(dir, "ns.excluded.json").text = '{"records":['
        assertFalse(ExcludedRecordsSidecar.read(extract).present as boolean,
                "a sidecar we cannot read must not claim nothing was excluded")
    }

    @Test
    void mergingPagesKeepsEveryRecordAndTheTrueTotal() {
        Map into = ExcludedRecordsSidecar.newCollector()
        Map page = ExcludedRecordsSidecar.newCollector()
        49_999.times { int i -> ExcludedRecordsSidecar.collect(into, [id: i], RULE) }
        3.times { int i -> ExcludedRecordsSidecar.collect(page, [id: "p${i}"], RULE) }
        ExcludedRecordsSidecar.merge(into, page)
        assertEquals(50_002, ExcludedRecordsSidecar.records(into).size())
        assertEquals(50_002, into.total)
        assertFalse(into.truncated as boolean)
        assertEquals("1:quantityShipped", ((Map) ExcludedRecordsSidecar.records(into).last())._excludedBy, "merged rows keep their rule tag")
    }

    @Test
    void mergingNothingIsHarmless() {
        Map into = ExcludedRecordsSidecar.newCollector()
        ExcludedRecordsSidecar.merge(into, null)
        assertEquals(0, into.total)
    }

    // DRP-152: a re-read whose extractor excludes nothing must not leave the last read's side file beside the new extract,
    // where Keep (EXTRACTOR_SIDE_FILE) and the Judge replay would still read it. A read that excludes rows still writes one.
    @Test
    void aReReadThatExcludesNothingRemovesTheLastReadsSideFile() {
        def ec = [resource: [getLocationReference: { String loc -> [getFile: { new File(dir, loc.substring(loc.lastIndexOf('/') + 1)) }] }]]
        File extract = new File(dir, "ns.json")
        extract.text = '{"records":[]}'
        Map first = ExcludedRecordsSidecar.newCollector()
        ExcludedRecordsSidecar.collect(first, [orderId: "M1"], RULE)
        assertEquals("dm://out/ns.excluded.json", ExcludedRecordsSidecar.writeBeside(ec, first, "dm://out", "ns.json", dir))
        assertTrue(ExcludedRecordsSidecar.read(extract).present as boolean)

        assertNull(ExcludedRecordsSidecar.writeBeside(ec, ExcludedRecordsSidecar.newCollector(), "dm://out", "ns.json", dir))
        assertFalse(new File(dir, ExcludedRecordsSidecar.fileNameFor("ns.json")).exists(), "the stale side file is gone")
        assertFalse(ExcludedRecordsSidecar.read(extract).present as boolean)
        assertNull(ExcludedRecordsSidecar.writeBeside(null, null, "dm://out", "ns.json", dir), "no ec, nothing to clear: no throw")
    }

    // Security review 2026-10-22: the spill holds customer records, so it is owner-only and gone once written.
    @Test
    void theSpillIsOwnerOnlyAndDeletedOnceWritten() {
        Map c = ExcludedRecordsSidecar.newCollector()
        ExcludedRecordsSidecar.collect(c, [orderId: "M1"], RULE)
        File spill = (File) c.spill
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(spill.toPath())))
        }
        ExcludedRecordsSidecar.write(new File(dir, "ns.excluded.json"), c, "ns.json")
        assertFalse(spill.exists(), "written, then deleted")
        Map other = ExcludedRecordsSidecar.newCollector()
        ExcludedRecordsSidecar.collect(other, [orderId: "M2"], RULE)
        File otherSpill = (File) other.spill
        ExcludedRecordsSidecar.discard(other)
        assertFalse(otherSpill.exists(), "an extract that fails discards it")
    }
}
