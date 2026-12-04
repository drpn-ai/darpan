package darpan.agent

import darpan.knowledge.KnowledgeSupport
import darpan.reconciliation.support.SharedMoqui
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Date

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-BE-159. The agent's read tools as services of the signed-in user's active tenant: look-alike findings, the brain
 * catalog, one-record inspection and knowledge search. Tenants and rows are synthetic; another tenant's rows never show.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AgentReadFacadeSmokeTests {

    private static final String FACADE = "facade.AgentReadFacadeServices"
    private static final String LEDGER = "audit.AuditLedgerServices"
    private static final String MINE = "KREWE"
    private static final String OTHER = "AGR_OTHER"

    private ExecutionContext ec
    private List<String> sameCheckForeign
    private String f1, f2, f3, fNoCause, otherFinding

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "agent-read-facade")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            [MINE, OTHER].each { String t ->
                insert("darpan.auth.TenantSetting", [companyUserGroupId: t, timeZone: "America/Los_Angeles"])
                insert("darpan.audit.Audit", [auditId: "${t}_MC".toString(), companyUserGroupId: t, auditCode: "month-close",
                        auditName: "Month close", periodEnumId: "AUDP_MONTH"])
                insert("darpan.audit.AuditStatement", [statementId: "${t}_R2".toString(), companyUserGroupId: t, auditId: "${t}_MC".toString(),
                        statementCode: "R2", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 2L,
                        statementText: "Every invoice carries the Etail id."])
                insert("darpan.audit.AuditCheck", [checkId: "${t}_INV".toString(), companyUserGroupId: t, checkCode: "invoices-without-etail-id",
                        label: "Invoices with no Etail id"])
                insert("darpan.audit.AuditStatementCheck", [checkId: "${t}_INV".toString(), statementId: "${t}_R2".toString(),
                        companyUserGroupId: t, sequenceNum: 1L])
                insert("darpan.reconciliation.ReconciliationAutomation", [automationId: "${t}_AUTO".toString(), automationName: "${t}_AUTO".toString(),
                        companyUserGroupId: t, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "${t}_RUN".toString()])
                insert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: "${t}_AUTO".toString(), fileSide: "FILE_1",
                        companyUserGroupId: t, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL"])
                insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "${t}_EX".toString(),
                        automationId: "${t}_AUTO".toString(), companyUserGroupId: t, statusEnumId: "AUT_STAT_SUCCESS",
                        file1DataManagerPath: "reconciliation-runs/${t}/ns.json".toString(), file1RecordCount: 10L])
                // DAR-UI-176: a run result whose result file is gone, for the run turn's read.
                insert("darpan.reconciliation.ReconciliationRunResult", [reconciliationRunResultId: "${t}_RR".toString(), savedRunId: "${t}_RUN".toString(),
                        companyUserGroupId: t, resultDataManagerPath: "reconciliation-runs/${t}_RUN/gone/${t}_RUN_result.json".toString()])
            }
            insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            ["AGR_C1": "Backordered", "AGR_C2": "Voided"].each { String id, String label ->
                insert("moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
            seedInspectFixtures()
            seedKnowledge()
            f1 = morning(MINE, ["INV-1", "INV-2@example.com", "INV-3", "INV-4"])
            def ids = findingIds(MINE)
            (f1, f2, f3, fNoCause) = ids
            conclude(f1, "AGR_C1"); conclude(f2, "AGR_C1"); conclude(f3, "AGR_C2")
            otherFinding = findingIds(OTHER, morning(OTHER, ["INV-O1", "INV-O2"]))[0]
            conclude(otherFinding, "AGR_C1")
            conclude(findingIds(OTHER)[1], "AGR_C2")
            // I2: the OTHER tenant's findings on MINE's check: one with the same conclusion, one different.
            sameCheckForeign = ["AGR_X1": "AGR_C1", "AGR_X2": "AGR_C2"].collect { String id, String conc ->
                insert("darpan.audit.AuditFinding", [findingId: id, companyUserGroupId: OTHER, statementId: "${OTHER}_R2".toString(),
                        checkId: "${MINE}_INV".toString(), recordKey: "FOREIGN-${id}".toString(), period: "2026-10", stateEnumId: "AUDFS_OPEN",
                        headline: "foreign", firstFoundDate: Date.valueOf("2026-10-08"), lastSeenDate: Date.valueOf("2026-10-08"), conclusionEnumId: conc])
                id
            }
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private List<String> findingIds(String tenant, Object ignored = null) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", tenant).orderBy("recordKey").useCache(false).list()*.findingId
    }

    private String morning(String tenant, List<String> invoices) {
        Map base = [companyUserGroupId: tenant, checkId: "${tenant}_INV".toString(), reportDate: Date.valueOf("2026-10-08")]
        ec.service.sync().name("${LEDGER}.record#CheckRun").parameters(base + [automationExecutionId: "${tenant}_EX".toString(), sourceReads: [[systemEnumId: "NETSUITE_SUITEQL",
                statusEnumId: "AUDSR_COMPLETE", recordCount: 10L, readStamp: new java.sql.Timestamp(System.currentTimeMillis())]]]).call()
        ec.service.sync().name("${LEDGER}.record#CheckFindings").parameters(base + [findings: invoices.collect { String inv -> [statementCode: "R2",
                recordKey: inv, headline: (inv == "INV-1" ? "Ann Lee ann@example.com 415-555-0132 has no Etail id" : "Invoice ${inv} has no Etail id").toString(),
                checks: [[label: "Customer on invoice", passed: false, value: "Ann Lee, ann@example.com, 415-555-0132"]],
                records: [[systemEnumId: "NETSUITE_SUITEQL", recordType: "invoice", recordId: inv,
                           recordData: [status: "Billed", customerName: "Ann Lee", email: "ann@example.com", total: 12.5, tranDate: "2026-10-02"]]]] }]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return "ok"
    }

    private void conclude(String findingId, String code) {
        ec.entity.find("darpan.audit.AuditFinding").condition("findingId", findingId).one().set("conclusionEnumId", code).update()
    }

    private void insert(String entity, Map fields) { ec.entity.makeValue(entity).setAll(fields).createOrUpdate() }

    /**
     * DAR-BE-161. Tenant knowledge entries: MINE holds two agent entries, a team one and a dev one, all about puffin Etail
     * invoices; OTHER holds an agent one. Only MINE's agent entries may ever reach MINE's agent.
     */
    private void seedKnowledge() {
        Map base = [statusId: "ACTIVE", reviewByDate: Date.valueOf("2099-01-01"), sourceText: "synthetic test", ownerName: "test"]
        [[id: "AGR_KB1", t: MINE, key: "agr-puffin-agent", audience: "agent", systems: "netsuite", kind: "gotcha", title: "Puffin invoices with no Etail id"],
         [id: "AGR_KB2", t: MINE, key: "agr-puffin-join", audience: "agent", systems: "shopify", kind: "join-key", title: "Puffin order join"],
         [id: "AGR_KB3", t: MINE, key: "agr-puffin-team", audience: "team", systems: "netsuite", kind: "gotcha", title: "Puffin invoices team note"],
         [id: "AGR_KB4", t: MINE, key: "agr-puffin-dev", audience: "dev", systems: "netsuite", kind: "gotcha", title: "Puffin invoices dev note"],
         [id: "AGR_KB5", t: OTHER, key: "agr-puffin-other", audience: "agent", systems: "netsuite", kind: "gotcha", title: "Puffin invoices other tenant"],
         [id: "AGR_KB6", t: MINE, key: "agr-puffin-expired", audience: "agent", systems: "netsuite", kind: "gotcha", title: "Puffin invoices expired note",
          reviewByDate: Date.valueOf("2020-01-01")]
        ].each { Map e ->
            insert("darpan.knowledge.KnowledgeEntry", base + [knowledgeEntryId: e.id, reviewByDate: e.reviewByDate ?: base.reviewByDate, companyUserGroupId: e.t, entryKey: e.key, audience: e.audience,
                    systems: e.systems, entryKind: e.kind, title: e.title, tags: "puffin",
                    body: "Puffin invoices with no Etail id: the ${e.key} body.".toString()])
        }
        [MINE, OTHER].each { KnowledgeSupport.invalidate(it) }
    }

    /** Team, dev, another tenant's, and an agent entry past its review date: none ever reaches MINE's agent. */
    private static final List<String> HIDDEN_KEYS = ["agr-puffin-team", "agr-puffin-dev", "agr-puffin-other", "agr-puffin-expired"]

    @AfterAll
    void cleanup() {
        ec.entity.find("darpan.knowledge.KnowledgeEntry").condition("knowledgeEntryId", org.moqui.entity.EntityCondition.LIKE, "AGR_KB%")
                .disableAuthz().deleteAll()
        [MINE, OTHER].each { KnowledgeSupport.invalidate(it) }
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() { ec.message.clearErrors() }

    private Map call(String verbNoun, Map params = [:]) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }

    // DAR-UI-176. The agent on a run results page reads the run and its open record through this; a run result of another
    // tenant, or of another saved run, reads as not found, and a result whose file is gone still gives the run with no record.
    @Test
    void "a run record read is the active tenant's own run result of that saved run"() {
        Map out = call("get#AgentRunRecord", [savedRunId: "${MINE}_RUN".toString(), runResultId: "${MINE}_RR".toString(), recordKey: "INV-1"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("${MINE}_RUN".toString(), ((Map) out.run).savedRunId)
        assertEquals("${MINE}_RR".toString(), ((Map) out.result).runResultId)
        assertNull(out.record, "the result file is gone, so no record; the run still reads")

        Map foreign = call("get#AgentRunRecord", [savedRunId: "${OTHER}_RUN".toString(), runResultId: "${OTHER}_RR".toString(), recordKey: "INV-O1"])
        assertTrue(foreign.hadError as boolean, "another tenant's run result reads as not found")
        assertTrue((foreign.errorText as String).contains("was not found"), foreign.errorText as String)
        Map crossed = call("get#AgentRunRecord", [savedRunId: "${OTHER}_RUN".toString(), runResultId: "${MINE}_RR".toString()])
        assertTrue(crossed.hadError as boolean, "a result named under another saved run reads as not found")
    }

    @Test
    void "lookalikes return same-cause and control findings of the active tenant only"() {
        Map out = call("find#AuditFindingLookalikes", [findingId: f1])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals([f2], (out.sameCause as List<Map>)*.findingId, "same check and conclusion, not itself, not the other tenant's")
        assertEquals(["<populated>"], (out.sameCause as List<Map>)*.recordKey, "an email-shaped record key is redacted")
        Set<String> controls = ((out.controls as List<Map>)*.findingId) as Set
        assertEquals([f3, fNoCause] as Set, controls, "same check, different conclusion (blank included)")
        Map row = (out.sameCause as List<Map>)[0]
        assertEquals("AGR_C1", row.conclusionCode)
        assertEquals("R2", row.statementCode)
        assertNotNull(row.state)
        assertTrue(row.conditionValues instanceof List)
        assertFalse(out.toString().contains(otherFinding), "nothing of the other tenant")
        sameCheckForeign.each { assertFalse(out.toString().contains(it), "foreign finding ${it} on the same check must be absent: ${out}") }
        ["Ann Lee", "ann@example.com", "415-555-0132"].each { assertFalse(out.toString().contains(it), "${it} survived in the lookalikes") }

        Map foreign = call("find#AuditFindingLookalikes", [findingId: otherFinding])
        assertTrue(foreign.hadError as boolean, "another tenant's finding reads as not found")
        assertTrue((foreign.errorText as String).contains("was not found"), foreign.errorText as String)
    }

    @Test
    void "fifty lookalikes come back as counts, ten rows a list and only the conditions that differ"() {
        String checkId = "${MINE}_BULK".toString()
        List<String> ids = []
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.AuditCheck", [checkId: checkId, companyUserGroupId: MINE, checkCode: "bulk-check", label: "Bulk check"])
            (1..50).each { int n ->
                String id = "AGR_B${n}".toString()
                String conclusion = n <= 20 ? "AGR_C1" : (n <= 40 ? "AGR_C2" : null)
                insert("darpan.audit.AuditFinding", [findingId: id, companyUserGroupId: MINE, statementId: "${MINE}_R2".toString(), checkId: checkId,
                        recordKey: "BULK-${n}".toString(), period: "2026-10", stateEnumId: n % 5 == 0 ? "AUDFS_FIXED" : "AUDFS_OPEN",
                        headline: "bulk", firstFoundDate: Date.valueOf("2026-10-08"), lastSeenDate: Date.valueOf("2026-10-08"), conclusionEnumId: conclusion])
                insert("darpan.audit.AuditFindingCondition", [findingId: id, sequenceNum: 1L, companyUserGroupId: MINE, label: "Same on all", passed: "N", checkValue: "no Etail id"])
                insert("darpan.audit.AuditFindingCondition", [findingId: id, sequenceNum: 2L, companyUserGroupId: MINE, label: "Amount", passed: "N", checkValue: ["billed", "voided", "refunded"][n % 3]])
                ids << id
            }
            insert("darpan.audit.AuditFinding", [findingId: "AGR_BX", companyUserGroupId: OTHER, statementId: "${OTHER}_R2".toString(), checkId: checkId,
                    recordKey: "FOREIGN-BX", period: "2026-10", stateEnumId: "AUDFS_OPEN", headline: "foreign",
                    firstFoundDate: Date.valueOf("2026-10-08"), lastSeenDate: Date.valueOf("2026-10-08"), conclusionEnumId: "AGR_C1"])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Map out = call("find#AuditFindingLookalikes", [findingId: "AGR_B1"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        String json = groovy.json.JsonOutput.toJson(out.findAll { k, v -> k in ["byCause", "byState", "sameCause", "controls"] })
        assertTrue(json.length() < 4000, "json is ${json.length()} characters")
        assertEquals([AGR_C1: 19, AGR_C2: 20, none: 10], out.byCause, "every other finding of the check, not the other tenant's")
        assertEquals([10, 39], (out.byState as Map).values().toList().sort(), "fixed and open counts")
        assertEquals(10, (out.sameCause as List).size())
        assertEquals(10, (out.controls as List).size())
        ((out.sameCause as List<Map>) + (out.controls as List<Map>)).each { Map r ->
            assertEquals(["Amount"], (r.conditionValues as List<Map>)*.label, "the condition equal on every row is absent")
        }
        assertFalse(json.contains("Same on all"), json)
        Map foreign = call("find#AuditFindingLookalikes", [findingId: "AGR_BX"])
        assertTrue(foreign.hadError as boolean, "another tenant's finding reads as not found")
        assertTrue((foreign.errorText as String).contains("was not found"), foreign.errorText as String)
    }

    @Test
    void "get#AgentFinding wraps the finding with customer data redacted"() {
        Map out = call("get#AgentFinding", [findingId: f1])
        assertFalse(out.hadError as boolean, out.errorText as String)
        String text = out.finding.toString()
        assertFalse(text.contains("ann@example.com"), text)
        ["Ann", "Lee", "415-555-0132"].each { assertFalse(text.contains(it), "${it} survived: ${text}") }
        assertTrue(text.contains("Billed"), text)
        Map foreign = call("get#AgentFinding", [findingId: otherFinding])
        assertTrue(foreign.hadError as boolean)
    }

    @Test
    void "get#AgentAuditScope holds the finding's own statement and check only"() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.AuditStatement", [statementId: "${MINE}_R9".toString(), companyUserGroupId: MINE, auditId: "${MINE}_MC".toString(),
                    statementCode: "R9", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 9L,
                    statementText: "Every refund is approved."])
            insert("darpan.audit.AuditCheck", [checkId: "${MINE}_REF".toString(), companyUserGroupId: MINE, checkCode: "unapproved-refunds",
                    label: "Refunds not approved"])
            insert("darpan.audit.AuditStatementCheck", [checkId: "${MINE}_REF".toString(), statementId: "${MINE}_R9".toString(),
                    companyUserGroupId: MINE, sequenceNum: 1L])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Map out = call("get#AgentAuditScope", [findingId: f1])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("Month close", out.audit.name)
        assertNotNull((out.schedule as Map).containsKey("time"))
        assertEquals([code: "R2", text: "Every invoice carries the Etail id."], out.statement)
        assertEquals([id: "invoices-without-etail-id", label: "Invoices with no Etail id"], out.check)
        assertTrue(out.run instanceof Map)
        String text = out.toString()
        ["R9", "Every refund is approved.", "unapproved-refunds", "Refunds not approved"].each { assertFalse(text.contains(it), "${it} leaked: ${text}") }

        Map foreign = call("get#AgentAuditScope", [findingId: otherFinding])
        assertTrue(foreign.hadError as boolean, "another tenant's finding reads as not found")
        assertTrue((foreign.errorText as String).contains("was not found"), foreign.errorText as String)
        assertNull(foreign.statement)
        assertNull(foreign.audit)
        assertNull(foreign.check)
    }

    @Test
    void "inspect#AgentRecord refuses an unknown readId"() {
        Map out = call("inspect#AgentRecord", [readId: "NO_SUCH_READ", key: "OR1"])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("NO_SUCH_READ"), out.errorText as String)
        assertNull(out.record)
    }

    // ---- inspect#AgentRecord over a made-up system (no system repo): one definition, one connector, one config per tenant

    static final String DOCS = '''query AgentDocs($filter: String!, $first: Int, $after: String) {
  docs(filter: $filter, first: $first, after: $after) { nodes { docId status total customerEmail note } page { more next } }
}'''
    static final List<Map> DOC_ROWS = [[docId: "D1", status: "PAID", total: 12.5, customerEmail: "ann@example.com", note: "please leave at the door"],
                                       [docId: "D2", status: "OPEN", total: 3, customerEmail: "bo@example.com", note: "x"]]

    private static Map docsDefinition() {
        return [connection: [urlTemplate: "{baseUrl}/graphql", auth: [kindField: "authType", kinds: [TOKEN: [method: "BEARER", tokenFields: ["apiToken"]]]]],
                limits: [maxCostPerCall: 100],
                steps: [[id: "docs", kind: "query", document: DOCS, connectionAt: "docs", recordsAt: "nodes[*]", hasNextAt: "page.more", cursorAt: "page.next",
                         bind: [ids: [chunk: 5, separator: ",", variables: [filter: "{keyField} in ({ids})"], from: "LOOKUP_KEYS", defaultKeyField: "docId", idPattern: "[A-Z0-9]{1,10}"]],
                         paging: [firstVariable: "first", afterVariable: "after", pageSize: 5], reservation: 10]],
                record: [fields: ["docId", "status", "total", "customerEmail", "note"], keepRecordFields: true]]
    }

    private void seedInspectFixtures() {
        insert("darpan.datasource.DataSourceDefinition", [dataSourceDefinitionId: "AGR_DOCS_V1", definitionName: "Agent docs", protocol: "GRAPHQL",
                definitionVersion: 1L, statusId: "ACTIVE", definitionJson: groovy.json.JsonOutput.toJson(docsDefinition())])
        insert("darpan.reconciliation.SourceSystemConnector", [systemEnumId: "AGR_DOCS", extractServiceName: darpan.datasource.DataDefinedExtract.SERVICE_NAME,
                expectedSourceConfigType: "SCFG_HOTWAX_OMS", configParameterName: "omsRestSourceConfigId", configEntityName: "darpan.hotwax.HotWaxOmsRestSourceConfig",
                dataSourceDefinitionId: "AGR_DOCS_V1", enabled: "Y"])
        insert("darpan.agent.AgentReadCatalog", [readId: "AGR_DOC_BY_ID", definitionId: "AGR_DOCS_V1", systemCode: "NETSUITE", recordKind: "doc",
                lookupKeyField: "docId", allowedFields: "docId,status,total,note", description: "test"])
        insert("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "AGR_CFG_MINE", companyUserGroupId: MINE, baseUrl: "https://acme.test",
                authType: "TOKEN", apiToken: "t", isActive: "Y"])
        insert("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "AGR_CFG_OTHER", companyUserGroupId: OTHER, baseUrl: "https://other.test",
                authType: "TOKEN", apiToken: "t", isActive: "Y"])
    }

    @Test
    void "inspect#AgentRecord reads one key through the catalog definition, drops other fields and fences free text"() {
        def previous = darpan.datasource.DataDefinedExtract.transportFactory
        List<Map> calls = []
        darpan.datasource.DataDefinedExtract.transportFactory = { Map d, Map conn ->
            [execute: { String doc, Map vars, int reservation ->
                calls << [filter: vars.filter, endpoint: conn.baseUrl]
                List<Map> rows = DOC_ROWS.findAll { vars.filter.toString().contains(it.docId.toString()) }.collect { new LinkedHashMap(it) }
                [docs: [nodes: rows, page: [more: false, next: null]]]
            }]
        }
        try {
            Map out = call("inspect#AgentRecord", [readId: "AGR_DOC_BY_ID", key: "D1"])
            assertFalse(out.hadError as boolean, out.errorText as String)
            assertEquals(true, out.found)
            assertEquals([docId: "D1", status: "PAID", total: 12.5, note: [untrusted_customer_text: "please leave at the door"]], out.record)
            assertEquals([[filter: "docId in (D1)", endpoint: "https://acme.test"]], calls, "the signed-in tenant's own config, one call")
            assertEquals([], ec.entity.find("darpan.agent.AgentTurn").list(), "nothing written")
            Map missing = call("inspect#AgentRecord", [readId: "AGR_DOC_BY_ID", key: "D9"])
            assertFalse(missing.hadError as boolean)
            assertEquals(false, missing.found)
            Map bad = call("inspect#AgentRecord", [readId: "AGR_DOC_BY_ID", key: "d 1; drop"])
            assertTrue(bad.hadError as boolean, "a key outside the definition's id pattern is refused")
        } finally {
            darpan.datasource.DataDefinedExtract.transportFactory = previous
        }
    }

    /**
     * DAR-OPS-029 S30b OC160 (Aditi 2026-11-28: "own connections only"). A by-key lookup is a fresh query the agent sends,
     * so, as R25 holds for every fresh query, it runs only on a connection the active tenant owns: a connection another tenant
     * shared keeps working for saved runs, never for the agent, and the owner never sees queries it did not send.
     */
    @Test
    void "inspect#AgentRecord never reads through a connection another tenant shared"() {
        def previous = darpan.datasource.DataDefinedExtract.transportFactory
        List<String> endpoints = []
        darpan.datasource.DataDefinedExtract.transportFactory = { Map d, Map conn ->
            [execute: { String doc, Map vars, int reservation ->
                endpoints << (conn.baseUrl as String)
                [docs: [nodes: [new LinkedHashMap(DOC_ROWS[0])], page: [more: false, next: null]]]
            }]
        }
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "AGR_CFG_MINE", isActive: "N"])
            insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanSharedConfigType", description: "Shared config type"])
            insert("moqui.basic.Enumeration", [enumId: "SCFG_HOTWAX_OMS", enumTypeId: "DarpanSharedConfigType", description: "HotWax OMS source config"])
            insert("moqui.security.UserGroup", [userGroupId: MINE, description: "Krewe"])
            insert("darpan.auth.ConfigTenantAccess", [configTypeEnumId: "SCFG_HOTWAX_OMS", configId: "AGR_CFG_OTHER", tenantUserGroupId: MINE,
                    fromDate: new java.sql.Timestamp(System.currentTimeMillis() - 60_000L)])
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
            Map out = call("inspect#AgentRecord", [readId: "AGR_DOC_BY_ID", key: "D1"])
            assertEquals([], endpoints, "the other tenant's system was queried")
            assertTrue(out.hadError as boolean, "no own connection: refused")
            assertTrue((out.errorText as String).contains("no connection"), out.errorText as String)
        } finally {
            ec.artifactExecution.disableAuthz()
            ec.entity.find("darpan.auth.ConfigTenantAccess").condition("configId", "AGR_CFG_OTHER").deleteAll()
            insert("darpan.hotwax.HotWaxOmsRestSourceConfig", [omsRestSourceConfigId: "AGR_CFG_MINE", isActive: "Y"])
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
            darpan.datasource.DataDefinedExtract.transportFactory = previous
        }
    }

    @Test
    void "an upstream error carrying customer data reaches the agent as a code only"() {
        def previous = darpan.datasource.DataDefinedExtract.transportFactory
        darpan.datasource.DataDefinedExtract.transportFactory = { Map d, Map conn ->
            [execute: { String doc, Map vars, int reservation ->
                throw new darpan.datasource.DataSourceCallException("UPSTREAM", "bad row for ann@example.com Ann Lee 415-555-0132")
            }]
        }
        try {
            Map out = call("inspect#AgentRecord", [readId: "AGR_DOC_BY_ID", key: "D1"])
            assertTrue(out.hadError as boolean)
            String text = out.errorText as String
            assertTrue(text.contains("UPSTREAM"), text)
            ["ann@example.com", "Ann Lee", "415-555-0132"].each { assertFalse(text.contains(it), text) }
        } finally {
            darpan.datasource.DataDefinedExtract.transportFactory = previous
        }
    }

    @Test
    void "get#AgentBrainCatalog is byte-identical across two calls"() {
        Map a = call("get#AgentBrainCatalog")
        Map b = call("get#AgentBrainCatalog")
        assertFalse(a.hadError as boolean, a.errorText as String)
        String ja = groovy.json.JsonOutput.toJson([a.conclusions, a.rules, a.statements])
        assertEquals(ja, groovy.json.JsonOutput.toJson([b.conclusions, b.rules, b.statements]))
        assertTrue((a.conclusions as List<Map>)*.id.containsAll(["AGR_C1", "AGR_C2"]))
        assertFalse((a.rules as List).isEmpty(), "the brain's rules")
        assertEquals([[statementCode: "R2", audit: "month-close", text: "Every invoice carries the Etail id.", checkCodes: ["invoices-without-etail-id"]]],
                a.statements, "this tenant's statements only")
    }

    @Test
    void "get#AgentBrainCatalog with a findingId lists its run's causes and its audit's statements only"() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.rule.RuleSet", [ruleSetId: "${MINE}_RS".toString(), ruleSetName: "Catalog run", companyUserGroupId: MINE])
            insert("darpan.rule.RuleSetCompareScope", [compareScopeId: "${MINE}_CS".toString(), ruleSetId: "${MINE}_RS".toString(),
                    scopeMode: "EVALUATE", companyUserGroupId: MINE])
            insert("darpan.rule.RuleSetCompareSource", [compareScopeId: "${MINE}_CS".toString(), fileSide: "FILE_1", systemEnumId: "NETSUITE_SUITEQL"])
            insert("darpan.rule.RuleSetConclusionRule", [compareScopeId: "${MINE}_CS".toString(), sequenceNum: 1L, conclusionEnumId: "AGR_C1",
                    companyUserGroupId: MINE])
            ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "${MINE}_INV".toString()).one().set("savedRunId", "${MINE}_RS".toString()).update()
            insert("darpan.audit.Audit", [auditId: "${MINE}_OTHER".toString(), companyUserGroupId: MINE, auditCode: "returns-review",
                    auditName: "Returns review", periodEnumId: "AUDP_MONTH"])
            insert("darpan.audit.AuditStatement", [statementId: "${MINE}_Z1".toString(), companyUserGroupId: MINE, auditId: "${MINE}_OTHER".toString(),
                    statementCode: "Z1", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 1L, statementText: "Every return is logged."])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Map whole = call("get#AgentBrainCatalog")
        assertTrue((whole.statements as List<Map>)*.statementCode.containsAll(["R2", "Z1"]), "without findingId every audit's statements")
        assertTrue((whole.conclusions as List<Map>)*.id.containsAll(["AGR_C1", "AGR_C2"]))

        Map a = call("get#AgentBrainCatalog", [findingId: f1])
        Map b = call("get#AgentBrainCatalog", [findingId: f1])
        assertFalse(a.hadError as boolean, a.errorText as String)
        assertEquals(["AGR_C1"], (a.conclusions as List<Map>)*.id, "only the causes of the finding's run")
        assertTrue((a.statements as List<Map>)*.statementCode.contains("R2"), "the finding's audit")
        assertTrue((a.statements as List<Map>).every { it.audit == "month-close" }, "only the finding's audit")
        assertFalse(a.statements.toString().contains("Z1"), a.statements.toString())
        assertEquals(whole.rules, a.rules)
        assertEquals(groovy.json.JsonOutput.toJson([a.conclusions, a.rules, a.statements]), groovy.json.JsonOutput.toJson([b.conclusions, b.rules, b.statements]))

        Map foreign = call("get#AgentBrainCatalog", [findingId: otherFinding])
        assertTrue(foreign.hadError as boolean, "another tenant's finding reads as not found")
        assertTrue((foreign.errorText as String).contains("was not found"), foreign.errorText as String)
        assertNull(foreign.statements)

        wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            ec.entity.find("darpan.audit.AuditStatement").condition("statementId", "${MINE}_Z1".toString()).one().delete()
            ec.entity.find("darpan.audit.Audit").condition("auditId", "${MINE}_OTHER".toString()).one().delete()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    @Test
    void "search#AgentKnowledge answers hits and caps the limit"() {
        Map out = call("search#AgentKnowledge", [words: "returns", limit: 3])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertTrue(out.hits instanceof List)
        assertTrue((out.hits as List).size() <= 3)
    }

    @Test
    void "search#AgentKnowledge answers agent entries of the active tenant only, filtered by system and kind"() {
        Map out = call("search#AgentKnowledge", [words: "puffin invoices", limit: 25])
        assertFalse(out.hadError as boolean, out.errorText as String)
        List<String> keys = (out.hits as List<Map>)*.key
        assertTrue(keys.containsAll(["agr-puffin-agent", "agr-puffin-join"]), keys.toString())
        HIDDEN_KEYS.each { assertFalse(out.toString().contains(it), "${it} reached the agent: ${keys}") }
        assertEquals(["agr-puffin-join"], (call("search#AgentKnowledge", [words: "puffin", system: "shopify"]).hits as List<Map>)*.key)
        assertEquals(["agr-puffin-agent"], (call("search#AgentKnowledge", [words: "puffin", kind: "gotcha"]).hits as List<Map>)*.key)
        assertEquals((out.hits as List<Map>)*.key, (call("search#AgentKnowledge", [words: "puffin invoices", system: "", kind: "", limit: 25]).hits as List<Map>)*.key,
                "a blank filter is no filter")
    }

    @Test
    void "list#AgentKnowledge maps the agent entries without bodies, never another reader's or another tenant's"() {
        Map out = call("list#AgentKnowledge")
        assertFalse(out.hadError as boolean, out.errorText as String)
        List<Map> mine = (out.entries as List<Map>).findAll { (it.key as String).startsWith("agr-") }
        assertEquals(["agr-puffin-agent", "agr-puffin-join"], mine*.key)
        assertEquals([key: "agr-puffin-join", tier: "tenant", title: "Puffin order join", systems: ["shopify"], kind: "join-key"], mine[1])
        HIDDEN_KEYS.each { assertFalse(out.toString().contains(it), "${it} reached the agent") }
        (out.entries as List<Map>).each { assertFalse(it.containsKey("body"), "no bodies in the map: ${it}") }
        assertEquals(["agr-puffin-agent"], (call("list#AgentKnowledge", [system: "netsuite"]).entries as List<Map>)*.key.findAll { (it as String).startsWith("agr-") })
        assertEquals(["agr-puffin-join"], (call("list#AgentKnowledge", [kind: "join-key"]).entries as List<Map>)*.key.findAll { (it as String).startsWith("agr-") })
    }

    @Test
    void "get#AgentKnowledge reads an agent entry whole, and a team, dev, foreign or expired key reads like an unknown one"() {
        Map out = call("get#AgentKnowledge", [key: "agr-puffin-agent"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        Map entry = out.entry as Map
        assertEquals(["body", "key", "kind", "reviewBy", "systems", "tags", "tier", "title"], (entry.keySet() as List).sort())
        assertEquals("Puffin invoices with no Etail id: the agr-puffin-agent body.", entry.body)
        assertEquals(["netsuite"], entry.systems)
        assertEquals("2099-01-01", entry.reviewBy)

        Map unknown = call("get#AgentKnowledge", [key: "agr-no-such-key"])
        assertTrue(unknown.hadError as boolean)
        assertNull(unknown.entry)
        assertEquals("Knowledge entry agr-no-such-key was not found", (unknown.errorText as String).trim())
        for (String key in HIDDEN_KEYS) {
            Map hidden = this.call("get#AgentKnowledge", [key: key])
            assertTrue(hidden.hadError as boolean, key)
            assertNull(hidden.entry, key)
            assertEquals("Knowledge entry ${key} was not found".toString(), (hidden.errorText as String).trim(), "reads exactly like an unknown key")
            assertFalse(hidden.toString().contains("Puffin invoices"), hidden.toString())
        }
    }

    @Test
    void "get#AgentFinding carries knowledge hints of agent entries that fit its check"() {
        Map out = call("get#AgentFinding", [findingId: f1])
        assertFalse(out.hadError as boolean, out.errorText as String)
        List<Map> hints = out.knowledgeHints as List<Map>
        assertNotNull(hints)
        assertTrue(hints.size() <= 3, hints.toString())
        assertTrue(hints.contains([key: "agr-puffin-agent", title: "Puffin invoices with no Etail id"]), "the check 'Invoices with no Etail id' fits: ${hints}")
        HIDDEN_KEYS.each { assertFalse(hints.toString().contains(it), "${it} hinted: ${hints}") }
    }

    /**
     * OC184 (DAR-OPS-029 S15a). The transport is built inside the read's own handling: a connection that cannot be built (no
     * host, no credentials) is a read failure reported as a code, never an exception whose text reaches the caller.
     */
    @Test
    void "a connection that cannot be built is a read failure reported as a code"() {
        def previous = darpan.datasource.DataDefinedExtract.transportFactory
        darpan.datasource.DataDefinedExtract.transportFactory = { Map d, Map conn ->
            throw new IllegalArgumentException("The connection has no baseUrl for ann@example.com")
        }
        try {
            Map out = call("inspect#AgentRecord", [readId: "AGR_DOC_BY_ID", key: "D1"])
            String text = out.errorText as String
            assertTrue(out.hadError as boolean)
            assertTrue(text.contains("read failed"), text)
            assertFalse(text.contains("ann@example.com"), text)
        } finally {
            darpan.datasource.DataDefinedExtract.transportFactory = previous
        }
    }
}
