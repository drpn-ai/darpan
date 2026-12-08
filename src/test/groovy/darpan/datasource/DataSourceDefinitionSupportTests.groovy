package darpan.datasource

import groovy.json.JsonOutput
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-176. A data-defined source is checked before it is stored or run, and the checks are generic: the definition
 * here is for a made-up system ("Acme Ledger"), so the tests pass with no system component installed
 * (Aditi 2026-11-02: "system specific repos are optional").
 */
class DataSourceDefinitionSupportTests {

    private static final String INVOICES = '''query AcmeInvoices($filter: String, $first: Int, $after: String) {
  invoices(filter: $filter, first: $first, after: $after) {
    edges { node { invoiceNo customerRef total } }
    pageInfo { hasNextPage endCursor }
  }
}'''

    private static final String LINES = '''query AcmeLines($filter: String!, $first: Int, $after: String) {
  lines(filter: $filter, first: $first, after: $after) { nodes { invoiceNo lineNo amount } page { more next } }
}'''

    private static final List<String> CONNECTION_FIELDS = ["baseUrl", "authType", "token", "user", "secret", "extraHeaders"]

    private static Map definition(Map overrides = [:]) {
        Map d = [
                connection: [urlTemplate: "{baseUrl}/api/graphql",
                             auth: [kindField: "authType", headersJsonField: "extraHeaders",
                                    kinds: [TOKEN: [method: "BEARER", tokenFields: ["token"]],
                                            KEY: [method: "HEADER", header: "X-Acme-Key", tokenFields: ["token", "secret"]],
                                            PASSWORD: [method: "BASIC", userField: "user", passwordField: "secret"],
                                            OPEN: [method: "NONE"]]],
                             timeoutSeconds: 60],
                limits: [maxCostPerCall: 500, maxInFlight: 4, errorCodeAt: "errors[*].extensions.code",
                         throttledCodes: ["SLOW_DOWN"], costRefusedCodes: ["TOO_EXPENSIVE"], maxThrottleWaitSeconds: 120,
                         retryStatuses: [429, 503], maxAttempts: 3, retryBackoffMillis: 1000,
                         costBucket: [at: "extensions.cost.bucket", available: "left", maximum: "max", restoreRate: "perSecond"]],
                steps: [
                        [id: "invoices", kind: "query", document: INVOICES, connectionAt: "invoices", recordsAt: "edges[*].node",
                         hasNextAt: "pageInfo.hasNextPage", cursorAt: "pageInfo.endCursor",
                         bind: [window: [variables: [filter: "issued>={from} issued<{thru}"], field: "issued", sliceHours: 24,
                                         instantFormat: "ISO_INSTANT", parallel: 2],
                                ids: [variables: [filter: "{keyField} in ({ids})"], from: "LOOKUP_KEYS", chunk: 50, parallel: 2,
                                      keyFields: [invoiceNo: "invoiceNo"], idPattern: "[A-Z0-9-]{1,30}", separator: ","]],
                         paging: [firstVariable: "first", afterVariable: "after", pageSize: [budget: 400, costPerRecord: 4.5],
                                  maxPages: 1000],
                         reservation: 450],
                        [id: "lines", kind: "query", document: LINES, connectionAt: "lines", recordsAt: "nodes[*]",
                         hasNextAt: "page.more", cursorAt: "page.next",
                         bind: [ids: [variables: [filter: "invoiceNo in ({ids})"], from: "invoices.invoiceNo", chunk: 100]],
                         paging: [firstVariable: "first", afterVariable: "after", pageSize: 100], reservation: 300],
                        [id: "linesOnInvoice", kind: "join", into: "invoices", from: "lines",
                         on: [[into: "invoiceNo", from: "invoiceNo"]], many: true, as: "lines"],
                        [id: "perLine", kind: "split", from: "invoices", path: "lines[*]", levels: ["invoice", "line"],
                         copy: [invoiceNo: "invoice.invoiceNo", lineNo: "line.lineNo", amount: "line.amount",
                                customerRef: "invoice.customerRef", total: "invoice.total"]],
                        [id: "noAmount", kind: "count", name: "linesWithoutAmount", when: [[field: "line.amount", op: "BLANK"]]],
                ],
                record: [fields: ["invoiceNo", "lineNo", "amount", "customerRef"], optionalFields: ["total"]],
                counts: [[name: "linesWithoutAmount"]],
        ]
        return d + overrides
    }

    private static List<String> errorsOf(Map d, String protocol = "GRAPHQL") {
        return DataSourceDefinitionSupport.check(protocol, d, CONNECTION_FIELDS)
    }

    private static Map withStep(int index, Map change) {
        Map d = definition()
        List steps = ((List) d.steps).collect { new LinkedHashMap((Map) it) }
        steps[index] = steps[index] + change
        return d + [steps: steps]
    }

    @Test
    void aWholeDefinitionForAnyGraphQlSystemPasses() {
        assertEquals([], errorsOf(definition()))
        Map parsed = DataSourceDefinitionSupport.parse("GRAPHQL", JsonOutput.toJson(definition()), CONNECTION_FIELDS)
        assertEquals("invoices", ((List<Map>) parsed.steps)[0].id)
    }

    /**
     * DRP-174 (darpan-hotwax CI 2026-11-30): one parsed definition is read by a run's parallel readers at once (bind.*.parallel),
     * so every map in it must be a plain, fully built map. JsonSlurper's LazyMap builds itself on first read and is not
     * thread-safe: two readers deriving the same row (a "map" value) saw it half-built, wrote the row's default (an
     * ORDER_COMPLETED order read isCompleted N and passed an isCompleted exclusion) or threw "this.keys is null".
     */
    @Test
    void aParsedDefinitionHoldsOnlyPlainMapsThatParallelReadersCanShare() {
        Map d = definition()
        ((List<Map>) d.steps)[0].put("rules", [[set: "isDone", value: [map: [DONE: "Y"], from: "status", default: "N"]]])
        Map parsed = DataSourceDefinitionSupport.parse("GRAPHQL", JsonOutput.toJson(d), CONNECTION_FIELDS)
        List<String> lazy = []
        Closure walk
        walk = { Object o, String at ->
            if (o instanceof Map) {
                if (!o.getClass().name.startsWith("java.util.")) lazy << "${at}: ${o.getClass().name}".toString()
                ((Map) o).each { k, v -> walk(v, "${at}.${k}".toString()) }
            } else if (o instanceof Collection) {
                ((Collection) o).eachWithIndex { Object v, int i -> walk(v, "${at}[${i}]".toString()) }
            }
        }
        walk(parsed, "definition")
        assertEquals([], lazy)
        assertEquals("Y", ((Map) ((Map) ((List<Map>) ((List<Map>) parsed.steps)[0].rules)[0].value).map).DONE)
    }

    @Test
    void onlyAQueryMayBeStored() {
        String mutation = 'mutation Wipe { deleteInvoices(all: true) { count } }'
        assertTrue(errorsOf(withStep(0, [document: mutation])).any { it.contains("Only a query may be stored, not a mutation") })
        String subscription = 'subscription Watch { invoices { invoiceNo } }'
        assertTrue(errorsOf(withStep(0, [document: subscription])).any { it.contains("not a subscription") })
        String two = INVOICES + '\nquery Other { invoices(first: 1) { edges { node { invoiceNo } } } }'
        assertTrue(errorsOf(withStep(0, [document: two])).any { it.contains("exactly one operation, found 2") })
        assertTrue(errorsOf(withStep(0, [document: "query {"])).any { it.contains("does not parse") })
    }

    @Test
    void introspectionIsRefusedEvenInsideAFragment() {
        String viaFragment = '''query Peek($filter: String, $first: Int, $after: String) {
  invoices(filter: $filter, first: $first, after: $after) { ...F pageInfo { hasNextPage endCursor } }
}
fragment F on InvoiceConnection { edges { node { invoiceNo } } meta: __schema { types { name } } }'''
        assertTrue(errorsOf(withStep(0, [document: viaFragment])).any { it.contains("may not ask for __schema") })
        String typename = INVOICES.replace("invoiceNo customerRef", "__typename invoiceNo customerRef")
        assertEquals([], errorsOf(withStep(0, [document: typename])))
    }

    @Test
    void everyVariableTheBindingFillsIsDeclaredAndEveryRequiredOneIsFilled() {
        Map undeclared = withStep(0, [bind: [ids: [variables: [where: "{keyField}:{ids}"], from: "LOOKUP_KEYS", chunk: 10]]])
        assertTrue(errorsOf(undeclared).any { it.contains("fills \$where, which the query does not declare") })
        // lines declares $filter String!; a binding that fills only paging leaves it empty.
        Map unfilled = withStep(1, [bind: [ids: [variables: [:], from: "invoices.invoiceNo", chunk: 10]]])
        assertTrue(errorsOf(unfilled).any { it.contains("nothing fills the required \$filter") })
    }

    @Test
    void templatesUseOnlyTheirOwnPlaceholders() {
        Map d = withStep(0, [bind: [window: [variables: [filter: "issued>={from} {ids}"], field: "issued", sliceHours: 24]]])
        assertTrue(errorsOf(d).any { it.contains("bind.window may use {from} {thru}, not {ids}") })
    }

    @Test
    void aStepReadsIdsOnlyFromAnEarlierStep() {
        Map later = withStep(0, [bind: [ids: [variables: [filter: "{ids}"], from: "lines.invoiceNo", chunk: 10]]])
        assertTrue(errorsOf(later).any { it.contains("bind.ids.from is LOOKUP_KEYS or <an earlier step>.<field>") })
    }

    @Test
    void aCallCannotHoldMoreThanTheCostLimit() {
        assertTrue(errorsOf(withStep(0, [reservation: 501])).any { it.contains("reservation 501 is above maxCostPerCall 500") })
    }

    @Test
    void theRootFieldAndAnswerPathsMustBeThere() {
        assertTrue(errorsOf(withStep(0, [connectionAt: "payments"])).any { it.contains("does not select 'payments' at its root") })
        assertTrue(errorsOf(withStep(0, [cursorAt: "page info"])).any { it.contains("needs cursorAt") })
    }

    @Test
    void theConnectionNamesOnlyFieldsTheConnectionRecordHas() {
        Map d = definition()
        d.connection = ((Map) d.connection) + [urlTemplate: "{host}/graphql"]
        assertTrue(errorsOf(d).any { it.contains("names host, which the connection record does not have") })
        d.connection = ((Map) d.connection) + [urlTemplate: "http://10.0.0.1/graphql"]
        assertTrue(errorsOf(d).any { it.contains("starts with https:// or a connection field") })
    }

    @Test
    void signInMethodsAreOnlyTheOnesCoreImplements() {
        Map d = definition()
        d.connection = ((Map) d.connection) + [auth: [kindField: "authType", kinds: [MAGIC: [method: "OAUTH9"]]]]
        assertTrue(errorsOf(d).any { it.contains("Auth kind 'MAGIC' uses NONE, BASIC, BEARER, HEADER, not 'OAUTH9'") })
    }

    @Test
    void stepsAreNamedOnceAndOfAKnownKind() {
        Map d = definition()
        d.steps = ((List) d.steps) + [[id: "invoices", kind: "query"], [id: "guess", kind: "script"]]
        List<String> errors = errorsOf(d)
        assertTrue(errors.any { it.contains("Two steps are named 'invoices'") })
        assertTrue(errors.any { it.contains("Step 'guess' is one of query, unwrap, join, split, repeat, number, derive, count, filter, drop, not 'script'") })
    }

    @Test
    void joinSplitRepeatNumberAndCountStepsAreCheckedToo() {
        Map d = definition()
        d.steps = ((List) d.steps) + [
                [id: "keyless", kind: "join", into: "invoices", from: "lines", as: "x"],
                [id: "badLevels", kind: "split", from: "invoices", path: "lines[*]", levels: ["invoice"]],
                [id: "units", kind: "repeat", times: "line.qty", parse: "ROUND"],
                [id: "ordinal", kind: "number", partitionBy: ["invoice.invoiceNo"]],
                [id: "weird", kind: "count", name: "odd", when: [[field: "line.qty", op: "LIKE"]]],
                [id: "later", kind: "join", into: "nope", from: "lines", on: [[into: "a", from: "b"]], copy: [x: "y"]],
        ]
        List<String> errors = errorsOf(d)
        ["Step 'keyless': a join needs on or atOn keys", "Step 'badLevels': levels names the record and each list",
         "Step 'units': parse is STRICT_INT or NUMERIC", "Step 'ordinal': field is the name the number is written to",
         "Step 'weird': a condition is one of IN, NOT_IN, BLANK, NOT_BLANK, MATCHES, AFTER_NOW, not 'LIKE'",
         "Step 'later': into names an earlier step"].each { String expected ->
            assertTrue(errors.any { it.contains(expected) }, expected + " in " + errors)
        }
    }

    @Test
    void parseNamesEveryProblemAtOnceAndAnUnknownProtocolIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException) {
            DataSourceDefinitionSupport.parse("SOAP", JsonOutput.toJson([steps: []]), CONNECTION_FIELDS)
        }
        ["The protocol is GRAPHQL, REST_JSON or HTTP_POST, not 'SOAP'", "needs a connection", "needs limits", "needs steps",
         "needs record"].each { String expected -> assertTrue(e.message.contains(expected), expected) }
        assertThrows(IllegalArgumentException) { DataSourceDefinitionSupport.parse("GRAPHQL", "{not json", null) }
    }
}
