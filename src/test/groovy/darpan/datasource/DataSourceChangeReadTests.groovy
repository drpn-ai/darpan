package darpan.datasource

import darpan.audit.AuditRecentReadSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-308 T4 (DAR-BE-356 / DAR-BE-455 ported into definitions). A definition with a changeRead reads the keys its
 * system's change reader names, only where they fall in the window, through the first step's bind.changed; one without
 * refuses a read by change (the caller reads the whole window), never answering it as a narrower read. A made-up system
 * (ACME) throughout.
 */
class DataSourceChangeReadTests {

    private static final long FROM = java.time.Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
    private static final long THRU = java.time.Instant.parse("2026-10-02T00:00:00Z").toEpochMilli()

    @AfterEach
    void forget() { ChangeReaders.resetForTests() }

    /** The ACME ledger, able to read by change: its first step's changed bind names the keys and the window. */
    private static Map changing() {
        Map d = AcmeLedgerFixture.definition()
        Map first = (Map) ((List) d.steps)[0]
        ((Map) first.bind).put("changed", [variables: [filter: "invoiceNo in ({ids}) issued>={from} issued<{thru}"], chunk: 2,
                                           idPattern: "[A-Z0-9]{1,10}", instantFormat: "ISO_INSTANT"])
        return d + [changeRead: [reader: "ACME_CHANGES"]]
    }

    /** The fixture's server, answering a changed read's filter (keys AND window) as a server would. */
    private static class ChangedServer {
        final AcmeLedgerFixture.ScriptedTransport inner = new AcmeLedgerFixture.ScriptedTransport()
        final List<String> invoiceFilters = []

        Map execute(String document, Map variables, int reservation) {
            String filter = variables.filter as String
            def both = filter =~ /invoiceNo in \(([^)]*)\) issued>=(\S+) issued<(\S+)/
            if (!document.contains("AcmeInvoices") || !both.find()) return inner.execute(document, variables, reservation)
            invoiceFilters << filter
            List<String> keys = both.group(1).split(",") as List
            String from = both.group(2), thru = both.group(3)
            List<Map> rows = AcmeLedgerFixture.INVOICE_ROWS.findAll { keys.contains(it.invoiceNo) && it.issued >= from && it.issued < thru }
            return [invoices: [edges: rows.collect { [node: new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(it))] },
                               pageInfo: [hasNextPage: false, endCursor: null]]]
        }
    }

    @Test
    @DisplayName("a read by change sends the named keys with the window in one filter, chunked, and keeps only what the window holds")
    void aChangeReadReadsTheKeysWithinTheWindow() {
        ChangedServer server = new ChangedServer()
        List<Map> records = []
        Map out = new DataSourceRunner(changing(), server).run([mode: "changed", keys: ["A1", "A2", "B9"], from: FROM, thru: THRU],
                { List<Map> batch -> records.addAll(batch) })
        assertEquals(["invoiceNo in (A1,A2) issued>=2026-10-01T00:00:00Z issued<2026-10-02T00:00:00Z",
                      "invoiceNo in (B9) issued>=2026-10-01T00:00:00Z issued<2026-10-02T00:00:00Z"], server.invoiceFilters.sort())
        // What the same window read holds of those keys, and nothing else: B9 is outside the window.
        List<Map> whole = []
        new DataSourceRunner(AcmeLedgerFixture.definition(), new AcmeLedgerFixture.ScriptedTransport())
                .run([mode: "window", from: FROM, thru: THRU], { List<Map> batch -> whole.addAll(batch) })
        assertEquals(whole.findAll { it.invoiceNo in ["A1", "A2", "B9"] }.collect { it.toString() }.sort(),
                records.collect { it.toString() }.sort())
        assertTrue(out.rootRecords as int <= 2)
    }

    @Test
    @DisplayName("a change reader that names no key reads nothing: no call, no record")
    void noChangedKeysReadsNothing() {
        ChangedServer server = new ChangedServer()
        List<Map> records = []
        new DataSourceRunner(changing(), server).run([mode: "changed", keys: [], from: FROM, thru: THRU], { List<Map> batch -> records.addAll(batch) })
        assertEquals([], server.invoiceFilters)
        assertEquals([], server.inner.calls)
        assertEquals([], records)
    }

    @Test
    @DisplayName("aReadByChangeIsRefusedNotNarrowed: no change reader is a refusal the audit reads as 'read the whole window'")
    void aReadByChangeIsRefusedNotNarrowed() {
        String refusal = DataDefinedExtract.changeReadRefusal("ACME_LEDGER_V1", null, null)
        assertTrue(refusal.startsWith(AuditRecentReadSupport.CHANGED_READ_REFUSED), refusal)
        assertTrue(AuditRecentReadSupport.refused(new IllegalStateException("read failed", new RuntimeException(refusal))))
        // A reader the definition names but no component lent is refused the same way.
        String unloaded = DataDefinedExtract.changeReadRefusal("ACME_LEDGER_V1", "ACME_CHANGES", null)
        assertTrue(unloaded.startsWith(AuditRecentReadSupport.CHANGED_READ_REFUSED), unloaded)
        // Keys and change at once is a wrong call, not a refusal: it is not read whole instead.
        String both = DataDefinedExtract.changeReadRefusal("ACME_LEDGER_V1", "ACME_CHANGES", ["A1"])
        assertTrue(both.contains("by key or by change, not both"), both)
        assertTrue(!both.startsWith(AuditRecentReadSupport.CHANGED_READ_REFUSED))
        ChangeReaders.register("ACME_CHANGES", { def ec, Map c, Map r, String id -> [:] } as ChangeReader)
        assertNull(DataDefinedExtract.changeReadRefusal("ACME_LEDGER_V1", "ACME_CHANGES", null))
    }

    @Test
    @DisplayName("the reader's half: keys into the request, the mark answered, its errors fail the read, no reader takes no mark")
    void theReadersHalf() {
        List<Map> asked = []
        ChangeReaders.register("ACME_CHANGES", { def ec, Map c, Map r, String id ->
            asked << [context: c, record: r, configId: id]
            return c.changedSince ? [errors: [], warnings: ["one basis was old"], changedKeys: ["A1"], changeMark: "M2"]
                    : [errors: [], warnings: [], changeMark: "M1"]
        } as ChangeReader)
        Map record = [baseUrl: "https://acme.example", companyUserGroupId: "BLUE"]

        Map byChange = [mode: "changed", from: FROM, thru: THRU]
        Map answer = DataDefinedExtract.readChanges(null, [changedSince: "2026-10-01T12:00:00Z", changeMarkSince: "M0"],
                [request: byChange, changeReaderKey: "ACME_CHANGES", connectionRecord: record, configId: "C1"])
        assertEquals([errors: [], warnings: ["one basis was old"], changeMark: "M2"], answer)
        assertEquals(["A1"], byChange.keys)
        assertEquals("C1", asked[0].configId)
        assertEquals("BLUE", asked[0].record.companyUserGroupId)

        Map window = [mode: "window", from: FROM, thru: THRU]
        assertEquals("M1", DataDefinedExtract.readChanges(null, [takeChangeMark: true],
                [request: window, changeReaderKey: "ACME_CHANGES", connectionRecord: record, configId: "C1"]).changeMark)
        assertNull(window.keys, "taking a mark leaves the window read as it is")

        // A definition without a reader (every other data-defined read in an audit is sent takeChangeMark): no mark, no call.
        int calls = asked.size()
        assertEquals([errors: [], warnings: [], changeMark: null], DataDefinedExtract.readChanges(null, [takeChangeMark: true],
                [request: [mode: "window", from: FROM, thru: THRU], changeReaderKey: null, connectionRecord: record, configId: "C1"]))
        assertEquals([errors: [], warnings: [], changeMark: null], DataDefinedExtract.readChanges(null, [:],
                [request: [mode: "window", from: FROM, thru: THRU], changeReaderKey: "ACME_CHANGES", connectionRecord: record, configId: "C1"]))
        assertEquals(calls, asked.size())
    }

    @Test
    @DisplayName("a reader's error, a reader that throws, or one that names no keys fails a read by change (it is not refused)")
    void aFailingReaderFailsTheRead() {
        Map prepared = [request: [mode: "changed", from: FROM, thru: THRU], changeReaderKey: "ACME_CHANGES", connectionRecord: [:], configId: "C1"]
        ChangeReaders.register("ACME_CHANGES", { def ec, Map c, Map r, String id -> [errors: ["the basis snapshot is gone"]] } as ChangeReader)
        assertEquals(["the basis snapshot is gone"], DataDefinedExtract.readChanges(null, [changedSince: "x"], prepared).errors)
        ChangeReaders.register("ACME_CHANGES", { def ec, Map c, Map r, String id -> throw new IllegalStateException("snapshot read THROTTLED") } as ChangeReader)
        assertEquals(["The change reader ACME_CHANGES failed: snapshot read THROTTLED"], DataDefinedExtract.readChanges(null, [changedSince: "x"], prepared).errors)
        ChangeReaders.register("ACME_CHANGES", { def ec, Map c, Map r, String id -> [errors: [], changeMark: "M1"] } as ChangeReader)
        assertEquals(["The change reader ACME_CHANGES named no changed keys."], DataDefinedExtract.readChanges(null, [changedSince: "x"], prepared).errors)
        ChangeReaders.resetForTests()
        assertTrue(((List<String>) DataDefinedExtract.readChanges(null, [changedSince: "x"], prepared).errors)[0]
                .startsWith(AuditRecentReadSupport.CHANGED_READ_REFUSED), "a reader gone between the check and the read is a refusal")
    }

    @Test
    @DisplayName("the definition check: changeRead and bind.changed come together, on the first step, with {ids} {from} {thru} and a window")
    void theCheck() {
        assertEquals([], DataSourceDefinitionSupport.check("GRAPHQL", changing()))
        Map noReader = changing()
        noReader.remove("changeRead")
        assertTrue(DataSourceDefinitionSupport.check("GRAPHQL", noReader).contains("The first step's bind.changed needs a top-level changeRead naming its reader."))
        Map noBind = AcmeLedgerFixture.definition() + [changeRead: [reader: "ACME_CHANGES"]]
        assertTrue(DataSourceDefinitionSupport.check("GRAPHQL", noBind).contains("changeRead needs the first step's bind.changed: how the changed keys are read."))
        assertTrue(DataSourceDefinitionSupport.check("GRAPHQL", changing() + [changeRead: [reader: "acme"]]).contains("changeRead needs reader, a key: capitals, digits and _."))

        Map noWindow = changing()
        ((Map) ((Map) ((List) noWindow.steps)[0]).bind).changed = [variables: [filter: "invoiceNo in ({ids})"], chunk: 2]
        assertTrue(DataSourceDefinitionSupport.check("GRAPHQL", noWindow).any { it.contains("bind.changed must use {ids}, {from} and {thru}; it lacks {from} {thru}") },
                DataSourceDefinitionSupport.check("GRAPHQL", noWindow).toString())

        Map later = changing()
        ((Map) ((Map) ((List) later.steps)[1]).bind).changed = [variables: [filter: "invoiceNo in ({ids}) issued>={from} issued<{thru}"], chunk: 2]
        assertTrue(DataSourceDefinitionSupport.check("GRAPHQL", later).contains("Step 'lines': only the first step reads by change."))
    }
}
