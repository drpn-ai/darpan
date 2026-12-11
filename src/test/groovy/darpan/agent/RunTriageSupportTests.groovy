package darpan.agent

import darpan.agent.pipeline.TreeFoldGate
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-OPS-034 (A7). Core's side of the in-run triage: the hand-off after NOTIFY (async, never in the notice's way), what a
 * row's data hash covers, the one pass over a result document, and the fold a triage drafts. Pure: no Moqui.
 */
class RunTriageSupportTests {

    @AfterEach
    void restore() { RunTriageSupport.resetForTests() }

    @Test
    void theHandOffIsAsyncAndNeverThrows() {
        List<String> calls = []
        Map async = [:]
        def call = new Expando()
        call.name = { String n -> async.name = n; call }
        call.parameters = { Map p -> async.parameters = p; call }
        call.call = { -> calls << "async-call"; null }
        def ec = new Expando(service: new Expando(
                isServiceDefined: { String n -> calls << "defined:${n}".toString(); true },
                async: { -> calls << "async"; call },
                sync: { -> fail("the triage is never run in line with the notice") }))

        RunTriageSupport.afterNotify(ec, "MINE", "RR_1")
        assertEquals(["defined:${RunTriageSupport.SERVICE}".toString(), "async", "async-call"], calls)
        assertEquals(RunTriageSupport.SERVICE, async.name)
        assertEquals([companyUserGroupId: "MINE", runResultId: "RR_1"], async.parameters)

        // Without darpan-agent nothing is sent; no run, no tenant, nothing is asked.
        calls.clear()
        ec.service.isServiceDefined = { String n -> calls << "defined"; false }
        RunTriageSupport.afterNotify(ec, "MINE", "RR_1")
        assertEquals(["defined"], calls)
        calls.clear()
        RunTriageSupport.afterNotify(ec, null, "RR_1")
        RunTriageSupport.afterNotify(ec, "MINE", null)
        assertEquals([], calls)

        // A hand-off that fails is logged; the run and its notice stand.
        ec.service.isServiceDefined = { String n -> true }
        RunTriageSupport.dispatcher = { def e, Map p -> throw new IllegalStateException("worker pool full") }
        RunTriageSupport.afterNotify(ec, "MINE", "RR_1")
    }

    /** Final review item 8: a give-back that fails after a failed claim is logged; the claim's own error is the one thrown. */
    @Test
    void claimFailureKeepsTheOriginalError() {
        List<Map> given = []
        int n = 0
        Closure<Boolean> claimer = { Map r -> if (++n == 2) throw new IllegalStateException("the claim failed"); true }
        Closure releaser = { List<Map> got -> given.addAll(got); throw new AssertionError("the give-back failed too") }
        IllegalStateException e = assertThrows(IllegalStateException) {
            RunTriageSupport.claim(null, "T1", [savedRunId: "RS_1"], [[recordKey: "A"], [recordKey: "B"]], 5, claimer, releaser)
        }
        assertEquals("the claim failed", e.message)
        assertEquals([[recordKey: "A"]], given, "the claim made so far was offered back")
    }

    /**
     * DAR-OPS-034 (Aditi 2026-12-11, "i want to see it work in the audit"): a run that feeds an audit is triaged on the audit's
     * own Unexplained findings, never on the rows the audit left unjudged (27,261 Dec 5-7 GORJANA orders whose HotWax twin was
     * not re-read crowded out its 6 real ones). A run no audit check uses keeps every Unexplained row.
     */
    @Test
    void anAuditRunIsTriagedOnItsUnexplainedFindingsOnly() {
        List<Map> rows = [[recordKey: "A"], [recordKey: "B"], [recordKey: "C"]]
        assertEquals([[recordKey: "B"]], RunTriageSupport.auditOnly(rows, ["B", "Z"] as Set<String>))
        assertEquals([], RunTriageSupport.auditOnly(rows, [] as Set<String>), "an audit run with no Unexplained finding sends none")
        assertEquals(rows, RunTriageSupport.auditOnly(rows, null), "no audit check uses the run: every row")
    }

    @Test
    void theDataHashIsTheComparedValuesOnly() {
        Map row = [primaryId: "1001", bucket: "MISSING_FROM_FILE_2", data: '{"totalPrice":"0.00","name":"#1001"}', ids: [file1: [id: "1"]]]
        String hash = RunTriageSupport.dataHash(row)
        assertEquals(64, hash.length())
        // What the conclude pass adds (and a person's note) does not move it; key order does not either.
        Map concluded = [bucket: "MISSING_FROM_FILE_2", primaryId: "1001", data: row.data, ids: [file1: [id: "1"], file2: [tranId: "SO1"]],
                         conclusion: [code: "UNEXPLAINED"], lookedUp: [[x: 1]], firstKeyRecords: [file1: [[a: 1]]],
                         firstKeyRecordsOmitted: [file1: 2], sideRecords: [file2: [b: 2]], acknowledgement: [note: "seen"]]
        assertEquals(hash, RunTriageSupport.dataHash(concluded))
        // A changed value is a changed row.
        assertNotEquals(hash, RunTriageSupport.dataHash(row + [data: '{"totalPrice":"12.00","name":"#1001"}']))
    }

    @Test
    void onePassReadsTheUnexplainedRowsTheirLookAlikesAndTheBorrowedRows() {
        File doc = document([
                row("1001", "UNEXPLAINED", [totalPrice: "5.00"]),
                row("1002", "CONC_A", [totalPrice: "0.00"]),
                row("1003", "CONC_A", [totalPrice: "0.00"]),
                row("1004", "CONC_A", [totalPrice: "0.00"]),
                row("1005", "CONC_B", [totalPrice: "0.00"]),
                row("", "UNEXPLAINED", [totalPrice: "1.00"]),
                row("1006", "UNEXPLAINED", [totalPrice: "7.00"])])
        try {
            Map scan = RunTriageSupport.scan(doc, null, ["1005"] as Set)
            assertEquals(["1001", "1006"], scan.unexplained*.recordKey, "a blank key is never triaged")
            assertEquals(["MISSING_FROM_FILE_2"], scan.unexplained*.bucket.unique())
            assertTrue(scan.unexplained.every { (it.dataHash as String).length() == 64 })
            assertNull(scan.views, "the first pass reads keys and hashes only")

            Map detail = RunTriageSupport.scan(doc, ["1006"] as Set, ["1005"] as Set)
            assertEquals(["1006"], (detail.views as Map).keySet().toList())
            assertEquals(["CONC_A"], (detail.lookalikes as Map).keySet().toList(), "a borrowed row is no look-alike")
            assertEquals(RunTriageSupport.LOOKALIKES_PER_CODE, ((detail.lookalikes as Map).CONC_A as List).size())
            assertEquals(["1005"], ((detail.borrowed as Map).CONC_B as List)*.key)
            assertEquals(["MISSING_FROM_FILE_2"], (detail.borrowedBuckets as Map).CONC_B)
            // The model reads the row, never what the conclude pass said about it.
            assertFalse(JsonOutput.toJson(detail.views).contains("UNEXPLAINED"))
        } finally {
            doc.delete()
        }
    }

    /** Malbon's RS_100714 (TreeFoldGateTests' fixture): the fold a triage drafts for CONC_100572 is one the gate passes. */
    @Test
    void theDraftedFoldIsOneTheGatePasses() {
        List<Map> before = (List<Map>) ((Map) new JsonSlurper().parse(getClass().getResource("/agent/fold/RS_100714.before.json"))).conclusions
        String fix = (String) ((List<Map>) ((Map) new JsonSlurper().parse(getClass().getResource("/agent/fold/RS_100714.applied.json"))).conclusions)[3].fix
        List<Map> after = RunTriageSupport.foldTree(before, "CONC_100572",
                [[subject: "FILE_1", field: "totalPrice", operator: "LT", values: ["0.01"]]], ["MISSING_FROM_FILE_2"], [fix], "Order total 0")
        assertEquals(before.size() + 1, after.size())
        Map node = after.last()
        assertEquals([key: "40", parent: null, conclusion: "CONC_100572", bucket: "MISSING_FROM_FILE_2", question: null, fix: fix,
                      outcome: null, engine: null, suggestedFilterJson: null, owner: null],
                node.subMap(["key", "parent", "conclusion", "bucket", "question", "fix", "outcome", "engine", "suggestedFilterJson", "owner"]))
        assertEquals([[subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "totalPrice", operator: "LT",
                       values: ["0.01"], checkLabel: "totalPrice LT 0.01"]], node.conditions)
        assertEquals(before, after.take(before.size()), "every node of the tree stays as it was")

        Map facts = [savedRunId: "RS_100714", code: "CONC_100572", before: before, after: after, knownFixes: [fix],
                     backtest: [supported: true, closed: [], opened: [], recausedRecords: [], borrowsBefore: [CONC_100572: 2], borrowsAfter: [:],
                                treeRowsAfter: [CONC_100572: 2],
                                borrowedSides: [CONC_100572: [[FILE_1: [presence: "KEPT", record: [totalPrice: "0.00"]], asOf: 1_765_200_000_000L]]]],
                     borrowCount: 4, foldsTodayRun: 0, foldsTodayTenant: 0, now: 1_765_200_000_000L]
        assertNull(TreeFoldGate.refusal(facts, new TreeFoldGate.Settings(true, 1, 5, 7)))

        // The run already expected the code: the folded node expects it too. Mixed buckets: none.
        List<Map> expecting = before.collect { it.conclusion == "CONC_100969" ? it : it } + [[key: "50", parent: null, conclusion: "CONC_100572",
                outcome: "EXPECTED", conditions: []]]
        Map widened = RunTriageSupport.foldTree(expecting, "CONC_100572", [[subject: "FILE_2", field: "status", operator: "IN", values: ["a", "b"]]],
                ["MISSING_FROM_FILE_2", "RULE"], [], null).last()
        assertEquals("60", widened.key)
        assertEquals("EXPECTED", widened.outcome)
        assertNull(widened.bucket)
        assertNull(widened.fix, "no fix written for the code: blank, never a model's words")
        assertEquals("status IN a, b", widened.conditions[0].checkLabel)
    }

    // DAR-OPS-037: rows as a result document writes them. A row carries no bucket of its own (the old fixture's bucket field
    // let every row reach the model with a null bucket); its bucket is read from its diffType and the document's labels.
    @Test
    void aRowsBucketIsReadAsTheConcludeStepReadsIt() {
        File twoSided = document([
                row("2001", "UNEXPLAINED", [totalPrice: "5.00"]),
                [primaryId: "2002", diffType: "FIELD_MISMATCH", field: "total", file1Value: "5.00", file2Value: "4.00",
                 conclusion: [code: "UNEXPLAINED", label: "Unexplained"]],
                [primaryId: "2003", diffType: "MISSING_IN_FILE_1", presentIn: "NetSuite SuiteQL", missingIn: "Shopify",
                 data: '{"tranId":"SO1"}', conclusion: [code: "UNEXPLAINED", label: "Unexplained"]]])
        File oneSided = document([[primaryId: "3001", data: '{"status":"open"}', conclusion: [code: "UNEXPLAINED", label: "Unexplained"]]],
                [file1Label: "NetSuite SuiteQL"])
        try {
            assertEquals(["MISSING_FROM_FILE_2", "RULE", "MISSING_FROM_FILE_1"], RunTriageSupport.scan(twoSided, null, null).unexplained*.bucket)
            assertEquals(["FINDING"], RunTriageSupport.scan(oneSided, null, null).unexplained*.bucket, "a one-system run's rows are findings")
        } finally {
            twoSided.delete(); oneSided.delete()
        }
    }

    private static Map row(String key, String code, Map record) {
        return [primaryId: key, diffType: "MISSING_IN_FILE_2", presentIn: "Shopify", missingIn: "NetSuite SuiteQL",
                data: JsonOutput.toJson(record), conclusion: [code: code, label: code]]
    }

    private static File document(List<Map> rows, Map metadata = [file1Label: "Shopify", file2Label: "NetSuite SuiteQL"]) {
        File f = File.createTempFile("run-triage-", ".json")
        f.setText('{\n"metadata":' + JsonOutput.toJson(metadata) + ',\n"summary":{},\n"differences":[\n' +
                rows.collect { JsonOutput.toJson(it) }.join(",\n") + "\n]\n}\n", "UTF-8")
        return f
    }

    /** 2026-12-11: a person rejected three triage drafts; a turned-down answer is no answer, so those rows are asked again. */
    @Test
    void aRowWhoseProposalWasRejectedIsAskedAgain() {
        assertEquals("TRIED", RunTriageSupport.retrySort("CONC_1", "P1", ["P1"] as Set))
        assertEquals("CONC_1", RunTriageSupport.retrySort("CONC_1", "P2", ["P1"] as Set), "another proposal's rejection is not this row's")
        assertEquals("CONC_1", RunTriageSupport.retrySort("CONC_1", null, ["P1"] as Set), "a row with no proposal keeps its sort")
        assertEquals("CLAIMED", RunTriageSupport.retrySort("CLAIMED", "P1", ["P1"] as Set), "a row in flight stays someone's")
        assertNull(RunTriageSupport.retrySort(null, null, [] as Set))
    }
}
