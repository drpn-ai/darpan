package darpan.query

import darpan.dataset.DatasetRefreshSupport
import darpan.dataset.KeptCopyStore
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonOutput
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.sql.Timestamp

import static darpan.query.QueryTestSupport.EDITOR_ID
import static darpan.query.QueryTestSupport.GORJANA
import static darpan.query.QueryTestSupport.KREWE
import static darpan.query.QueryTestSupport.insert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-334: the dataset and runResult read sources — the query's tenant only, kept fields only, capped. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class QuerySourcesSmokeTests {
    private static final Timestamp RUN = Timestamp.valueOf("2026-11-21 09:00:00")
    private static final Timestamp READ_THRU = Timestamp.valueOf("2026-11-21 00:00:00")
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        ec = QueryTestSupport.boot("query-sources")
        insert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DatasetStatus", description: "Dataset status"])
        insert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DatasetReadRule", description: "Dataset read rule"])
        insert(ec, "moqui.basic.Enumeration", [enumId: "DST_ACTIVE", enumTypeId: "DatasetStatus", description: "Active"])
        insert(ec, "moqui.basic.Enumeration", [enumId: "DRR_ROLLING", enumTypeId: "DatasetReadRule", description: "Rolling"])
        dataset("QS_DS_K", KREWE, true)
        dataset("QS_DS_G", GORJANA, true)
        dataset("QS_DS_EMPTY", KREWE, false)
        ["QS_CAT": "QsCategory", "QS_WT": "QsWeight", "QS_PER": "QsPeriod", "QS_OPEN": "QsState", "QS_CONC": "QsConclusion"].each { String id, String type ->
            insert(ec, "moqui.basic.EnumerationType", [enumTypeId: type, description: type])
            insert(ec, "moqui.basic.Enumeration", [enumId: id, enumTypeId: type, description: id == "QS_CONC" ? "Late shipment" : id])
        }
        audit("QS_AUD_K", KREWE)
        audit("QS_AUD_G", GORJANA)
        insert(ec, "jexl.script.UserScript", [userScriptId: "QS_SCRIPT_K", companyUserGroupId: KREWE, scriptName: "Backorders",
                scriptProfile: "QUERY", scriptBody: "size(input.orders)", isActive: "Y", ownerUserId: EDITOR_ID,
                readSpecJson: JsonOutput.toJson([inputs: [[name: "orders", source: "dataset", datasetId: "QS_DS_K", fields: ["id", "status"],
                        where: [field: "status", op: "equals", value: "B"]]]])])
    }

    @AfterAll
    void cleanup() {
        DatasetQuerySource.resetForTests()
        RunResultQuerySource.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @AfterEach
    void reset() {
        DatasetQuerySource.resetForTests()
        RunResultQuerySource.resetForTests()
        ec.message.clearAll()
    }

    private void dataset(String id, String tenant, boolean withCopy) {
        insert(ec, "darpan.dataset.Dataset", [datasetId: id, companyUserGroupId: tenant, systemEnumId: "QS_SYS", sourceConfigId: "QS_CONN",
                optionsJson: "{}", optionsHash: id.padRight(64, "0"), statusId: "DST_ACTIVE", readRuleEnumId: "DRR_ROLLING",
                idField: "id", stampField: "updatedAt", windowField: "createdAt"])
        if (!withCopy) return
        List<Map> records = [
                [id: "1", status: "B", qty: 2, createdAt: "2026-11-20T10:00:00Z", updatedAt: "2026-11-20T10:00:00Z"],
                [id: "2", status: "A", qty: 4, createdAt: "2026-11-19T10:00:00Z", updatedAt: "2026-11-19T10:00:00Z"],
                [id: "3", status: "B", qty: 1, createdAt: "2026-11-18T10:00:00Z", updatedAt: "2026-11-18T10:00:00Z"],
                [id: "4", status: "B", qty: 9, createdAt: "2026-09-01T10:00:00Z", updatedAt: "2026-09-01T10:00:00Z"],
                [id: "5", status: "C", qty: 3, createdAt: "2026-11-17T10:00:00Z", updatedAt: "2026-11-17T10:00:00Z"]]
        KeptCopyStore.replace(DatasetRefreshSupport.datasetDir(ec, tenant, id), records.iterator(), "id", "updatedAt", "createdAt",
                Timestamp.valueOf("2026-08-01 00:00:00"), READ_THRU, READ_THRU, 2, null, false, null)
    }

    private void audit(String id, String tenant) {
        insert(ec, "darpan.audit.Audit", [auditId: id, companyUserGroupId: tenant, auditCode: id, auditName: "Month close", periodEnumId: "QS_PER"])
        insert(ec, "darpan.audit.AuditStatement", [statementId: id + "_S1", companyUserGroupId: tenant, auditId: id, statementCode: "R1",
                categoryEnumId: "QS_CAT", weightEnumId: "QS_WT", statementText: "Every order ships within 2 days", isActive: "Y"])
        insert(ec, "darpan.audit.AuditCheck", [checkId: id + "_C1", companyUserGroupId: tenant, checkCode: "SHIP", label: "Shipped on time"])
        [[n: "1", first: "2026-11-20", closed: null], [n: "2", first: "2026-09-01", closed: null],
         [n: "3", first: "2026-11-19", closed: Timestamp.valueOf("2026-11-20 08:00:00")]].each { Map f ->
            insert(ec, "darpan.audit.AuditFinding", [findingId: id + "_F" + f.n, companyUserGroupId: tenant, statementId: id + "_S1",
                    checkId: id + "_C1", recordKey: "SO-" + f.n, period: "2026-11", stateEnumId: "QS_OPEN", headline: "SO-" + f.n + " late",
                    firstFoundDate: java.sql.Date.valueOf(f.first as String), lastSeenDate: java.sql.Date.valueOf("2026-11-20"), timesSeen: 2,
                    conclusionEnumId: "QS_CONC", closedStamp: f.closed])
        }
    }

    private Map read(String service, Map input, Map extra = [:]) {
        Map out = ec.service.sync().name("query.QueryHostServices.${service}").parameters([input: input, ownerUserId: EDITOR_ID,
                ownerKey: KREWE, runDate: RUN, timeZone: "UTC", maxRows: 100] + extra).call()
        ec.message.clearErrors()
        return out
    }

    private static Map orders(Map extra = [:]) { [name: "orders", source: "dataset", datasetId: "QS_DS_K", fields: ["id", "status"]] + extra }

    @Test
    void aDatasetReadsKeptFieldsWithFilters() {
        Map out = read("read#DatasetSource", orders(where: [field: "status", op: "equals", value: "B"], orderBy: ["id"]))
        assertNull(out.error, "${out.error}")
        assertEquals(["1", "3", "4"], out.rows*.id)
        assertEquals(["id", "status"] as Set, (out.rows[0] as Map).keySet())
    }

    @Test
    void aFieldNoLongerKeptIsAReadError() {
        DatasetQuerySource.keptFieldsOf = { def c, Map ds -> ["id", "status", "createdAt", "updatedAt"] as Set<String> }
        Map out = read("read#DatasetSource", orders(fields: ["id", "qty"]))
        assertEquals("READ_ERROR", out.error?.kind)
        assertTrue((out.error.message as String).contains("qty is no longer kept"), "${out.error}")
    }

    @Test
    void anotherTenantsDatasetIsRefused() {
        Map out = read("read#DatasetSource", orders(datasetId: "QS_DS_G"))
        assertEquals("READ_NOT_ALLOWED", out.error?.kind)
    }

    @Test
    void anOwnerWhoLeftTheTenantReadsNothing() {
        Map out = read("read#DatasetSource", orders(datasetId: "QS_DS_G"), [ownerKey: GORJANA])
        assertEquals("READ_NOT_ALLOWED", out.error?.kind)
        assertTrue((out.error.message as String).contains("not a member"), "${out.error}")
    }

    @Test
    void aScheduledReadSeesTheScriptsTenant() {
        // through moqui-jexl: the read runs as the owner in a fresh context; the source takes the tenant from the saved query
        Map out = ec.service.sync().name("moqui.jexl.ScriptServices.run#UserScript").parameters([userScriptId: "QS_SCRIPT_K"]).call()
        String errors = ec.message.errorsString
        ec.message.clearErrors()
        assertTrue(out.ok as boolean, "${out.error} ${errors}")
        assertEquals(3, out.scriptResult)
        assertEquals(3L, (out.readCounts as Map).orders as long)
    }

    @Test
    void aDatasetWithNoCopyYetSaysSo() {
        Map out = read("read#DatasetSource", orders(datasetId: "QS_DS_EMPTY"))
        assertEquals("READ_ERROR", out.error?.kind)
        assertTrue((out.error.message as String).contains("no kept copy yet"), "${out.error}")
    }

    @Test
    void overTheRowCapStopsEarly() {
        Map out = read("read#DatasetSource", orders(), [maxRows: 2])
        assertEquals("READ_TOO_LARGE", out.error?.kind)
    }

    @Test
    void windowUsesTheDatasetWindowField() {
        Map out = read("read#DatasetSource", orders(where: [field: "status", op: "equals", value: "B"], window: [field: "ignored", lastDays: 30], orderBy: ["id"]))
        assertNull(out.error, "${out.error}")
        assertEquals(["1", "3"], out.rows*.id)
    }

    @Test
    void aRunResultReadsTheNewestDifferences() {
        RunResultQuerySource.resultFileOf = { def c, String savedRunId -> savedRunId == "QS_RUN" ? "result-1.json" : null }
        RunResultQuerySource.differencesPage = { def c, String fileName, int pageIndex, int pageSize ->
            pageIndex == 0 ? [pageCount: 1, differences: [[bucket: "MISSING", record: [key: "SO-1", data: [sku: "A", qty: 2]]],
                                                          [bucket: "MISSING", record: [key: "SO-2", data: [sku: "B", qty: 5]]]]] : [differences: []]
        }
        Map out = read("read#RunResultSource", [name: "diffs", source: "runResult", savedRunId: "QS_RUN", fields: ["key", "sku", "qty", "bucket"],
                where: [field: "qty", op: "greater", value: 3]])
        assertNull(out.error, "${out.error}")
        assertEquals([[key: "SO-2", sku: "B", qty: 5, bucket: "MISSING"]], out.rows)
        Map none = read("read#RunResultSource", [name: "diffs", source: "runResult", savedRunId: "NO_RUN", fields: ["key"]])
        assertEquals("READ_ERROR", none.error?.kind)
    }

    private static Map findings(Map extra = [:]) { [name: "findings", source: "auditFindings", auditId: "QS_AUD_K", fields: ["recordKey", "check", "conclusion"]] + extra }

    @Test
    void openFindingsOfAnAuditRead() {
        Map out = read("read#AuditFindingSource", findings(orderBy: ["recordKey"]))
        assertNull(out.error, "${out.error}")
        assertEquals([[recordKey: "SO-1", check: "Shipped on time", conclusion: "Late shipment"],
                      [recordKey: "SO-2", check: "Shipped on time", conclusion: "Late shipment"]], out.rows)
        assertEquals(["SO-1", "SO-2", "SO-3"], read("read#AuditFindingSource", findings(includeClosed: true, orderBy: ["recordKey"])).rows*.recordKey)
    }

    /** OC155: with no orderBy of its own, a findings read comes in statement, record key, finding id order, so a scheduled
     *  query's CSV keeps its row order from run to run. The finding ids here run against their record keys. */
    @Test
    void findingsWithNoOrderByComeInStatementThenRecordKeyOrder() {
        String id = "QS_AUD_O"
        insert(ec, "darpan.audit.Audit", [auditId: id, companyUserGroupId: KREWE, auditCode: id, auditName: "Order", periodEnumId: "QS_PER"])
        insert(ec, "darpan.audit.AuditStatement", [statementId: id + "_S1", companyUserGroupId: KREWE, auditId: id, statementCode: "R1",
                categoryEnumId: "QS_CAT", weightEnumId: "QS_WT", statementText: "Ordered", isActive: "Y"])
        [["1", "SO-9"], ["2", "SO-1"], ["3", "SO-5"]].each { List f ->
            insert(ec, "darpan.audit.AuditFinding", [findingId: id + "_F" + f[0], companyUserGroupId: KREWE, statementId: id + "_S1",
                    checkId: "QS_AUD_K_C1", recordKey: f[1], period: "2026-11", stateEnumId: "QS_OPEN", headline: f[1],
                    firstFoundDate: java.sql.Date.valueOf("2026-11-20"), lastSeenDate: java.sql.Date.valueOf("2026-11-20"), timesSeen: 1])
        }
        Map input = [name: "findings", source: "auditFindings", auditId: id, fields: ["recordKey"]]
        Map out = read("read#AuditFindingSource", input)
        assertNull(out.error, "${out.error}")
        assertEquals(["SO-1", "SO-5", "SO-9"], out.rows*.recordKey)
        assertEquals(["SO-9", "SO-5", "SO-1"], read("read#AuditFindingSource", input + [orderBy: ["-recordKey"]]).rows*.recordKey,
                "a query's own orderBy still wins")
    }

    @Test
    void aFieldOutsideTheListIsRefused() {
        Map out = read("read#AuditFindingSource", findings(fields: ["recordKey", "diagnosisText"]))
        assertEquals("READ_ERROR", out.error?.kind)
        assertTrue((out.error.message as String).contains("diagnosisText"), "${out.error}")
    }

    /** DAR-BE-449: a finding's record fields come from its own records of its own tenant; none read as nulls. */
    @Test
    void findingsCarryTheirRecordsSkuLocationAndBackorderedItems() {
        insert(ec, "moqui.basic.EnumerationType", [enumTypeId: "QsSystem", description: "QsSystem"])
        ["QS_OMS", "QS_NS"].each { insert(ec, "moqui.basic.Enumeration", [enumId: it, enumTypeId: "QsSystem", description: it]) }
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: "QS_AUD_K_F1", recordSeqId: "01", companyUserGroupId: KREWE,
                systemEnumId: "QS_OMS", recordType: "orderItem", recordId: "SO-1/01", recordData: JsonOutput.toJson([
                omsOrderName: "#K1001", sku: "RING-7", facilityId: "152", facilityName: "New Orleans"])])
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: "QS_AUD_K_F1", recordSeqId: "02", companyUserGroupId: KREWE,
                systemEnumId: "QS_NS", recordType: "salesOrderLine", recordId: "SO7463345", recordData: JsonOutput.toJson([
                lineLocation: "152", backorderedItems: [[sku: "RING-7", quantity: "1"], [sku: "RING-8", quantity: "2"]]])])
        // A record row stamped with another tenant under this tenant's finding is never read.
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: "QS_AUD_K_F2", recordSeqId: "01", companyUserGroupId: GORJANA,
                systemEnumId: "QS_OMS", recordType: "orderItem", recordId: "X/01", recordData: JsonOutput.toJson([sku: "LEAK", facilityId: "9"])])
        Map out = read("read#AuditFindingSource", findings(fields: ["recordKey", "orderName", "sku", "location", "locationName", "backorderedItems"],
                where: [field: "conclusion", op: "equals", value: "Late shipment"], orderBy: ["recordKey"]))
        assertNull(out.error, "${out.error}")
        assertEquals([[recordKey: "SO-1", orderName: "#K1001", sku: "RING-7", location: "152", locationName: "New Orleans",
                       backorderedItems: [[sku: "RING-7", quantity: new BigDecimal("1")], [sku: "RING-8", quantity: new BigDecimal("2")]]],
                      [recordKey: "SO-2", orderName: null, sku: null, location: null, locationName: null, backorderedItems: null]], out.rows)
    }

    /**
     * DAR-BE-465: a finding's plain codes, every record whole, and its finding document (the page's, so its fix and
     * diagnosis) read with no backend change per field; another tenant's record rows stay out of both.
     */
    @Test
    void findingsCarryTheirCodesEveryRecordWholeAndTheirDocument() {
        String id = "QS_AUD_R"
        insert(ec, "darpan.audit.Audit", [auditId: id, companyUserGroupId: KREWE, auditCode: id, auditName: "Records", periodEnumId: "QS_PER"])
        insert(ec, "darpan.audit.AuditStatement", [statementId: id + "_S1", companyUserGroupId: KREWE, auditId: id, statementCode: "R4",
                categoryEnumId: "QS_CAT", weightEnumId: "QS_WT", statementText: "Every sale is billed", isActive: "Y"])
        insert(ec, "darpan.audit.AuditCheck", [checkId: id + "_C1", companyUserGroupId: KREWE, checkCode: "BILLED", label: "Billed",
                fixOwner: "Store ops"])
        insert(ec, "darpan.audit.AuditFinding", [findingId: id + "_F1", companyUserGroupId: KREWE, statementId: id + "_S1",
                checkId: id + "_C1", recordKey: "SO-77", period: "2026-11", stateEnumId: "QS_OPEN", headline: "SO-77 not billed",
                firstFoundDate: java.sql.Date.valueOf("2026-11-20"), lastSeenDate: java.sql.Date.valueOf("2026-11-20"), timesSeen: 1,
                conclusionEnumId: "QS_CONC", diagnosisText: "NetSuite holds it on backorder."])
        insert(ec, "moqui.basic.EnumerationType", [enumTypeId: "QsSystemR", description: "QsSystemR"])
        ["QS_R_NS", "QS_R_OMS"].each { insert(ec, "moqui.basic.Enumeration", [enumId: it, enumTypeId: "QsSystemR", description: it]) }
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: id + "_F1", recordSeqId: "01", companyUserGroupId: KREWE,
                systemEnumId: "QS_R_NS", recordType: "salesOrder", recordId: "SO-77", internalId: "777", recordData: JsonOutput.toJson([
                itemsBackordered: [[sku: "RAIL-1", quantity: 2]], lineLocation: "12"])])
        insert(ec, "darpan.audit.AuditFindingRecord", [findingId: id + "_F1", recordSeqId: "02", companyUserGroupId: GORJANA,
                systemEnumId: "QS_R_OMS", recordType: "orderItem", recordId: "LEAK/01", recordData: JsonOutput.toJson([sku: "LEAK"])])

        Map out = read("read#AuditFindingSource", [name: "findings", source: "auditFindings", auditId: id,
                fields: ["findingId", "statementCode", "checkCode", "category", "conclusionCode", "diagnosis", "records", "finding"],
                where: [field: "statementCode", op: "equals", value: "R4"]])
        assertNull(out.error, "${out.error}")
        assertEquals(1, out.rows.size())
        Map row = (Map) out.rows[0]
        assertEquals([id + "_F1", "R4", "BILLED", "Uncategorised", "QS_CONC", "NetSuite holds it on backorder."],
                [row.findingId, row.statementCode, row.checkCode, row.category, row.conclusionCode, row.diagnosis])
        assertEquals([[id: "SO-77", system: "QS_R_NS", recordType: "salesOrder", internalId: "777", status: null,
                       data: [itemsBackordered: [[sku: "RAIL-1", quantity: 2]], lineLocation: "12"]]], row.records,
                "every record of the finding's own tenant, whole")
        Map finding = (Map) row.finding
        assertEquals(id + "_F1", finding.id)
        assertEquals("Late shipment", finding.diagnosis.conclusion.label)
        assertEquals("Store ops", finding.fix.owner)
        assertEquals(["QS_R_NS"], (finding.records as Map).keySet() as List, "the document reads its own tenant's records only")
    }

    @Test
    void anotherTenantsAuditIsRefused() {
        assertEquals("READ_NOT_ALLOWED", read("read#AuditFindingSource", findings(auditId: "QS_AUD_G")).error?.kind)
    }

    @Test
    void windowAppliesToFirstFound() {
        Map out = read("read#AuditFindingSource", findings(window: [lastDays: 30], orderBy: ["recordKey"]))
        assertNull(out.error, "${out.error}")
        assertEquals(["SO-1"], out.rows*.recordKey)
    }

    // ---- Task 9: the read catalog and a proposal checked against it, then run before anyone sees it

    private Map propose(Map read, String body = "size(input.orders)") {
        QueryTestSupport.actAsKreweEditor(ec)
        Map out = ec.service.sync().name("facade.TenantScriptFacadeServices.create#TenantQueryProposal").parameters([queryName: "Backorders now",
                description: "Open backorders", readSpecJson: JsonOutput.toJson([inputs: [read]]), scriptBody: body]).call()
        String errors = ec.message.errorsString
        ec.message.clearErrors()
        assertTrue(!errors, errors)
        return out
    }

    @Test
    void theCatalogListsWhatAQueryMayRead() {
        DatasetQuerySource.keptFieldsOf = { def c, Map d -> ["id", "status", "createdAt"] as Set<String> }
        QueryTestSupport.actAsKreweEditor(ec)
        Map catalog = QueryCatalog.catalog(ec, KREWE)
        Map ds = ((List<Map>) catalog.datasets).find { it.datasetId == "QS_DS_K" }
        assertEquals(["createdAt", "id", "status"], ds.fields)
        assertEquals("createdAt", ds.windowField)
        assertTrue(((List<Map>) catalog.datasets).every { it.datasetId != "QS_DS_G" }, "another tenant's dataset is not listed")
        assertEquals(AuditFindingQuerySource.FIELDS, ((List<Map>) catalog.audits).find { it.auditId == "QS_AUD_K" }.fields)
        assertTrue(((List<Map>) catalog.audits).every { it.auditId != "QS_AUD_G" })
    }

    @Test
    void aProposalWithAnUnkeptFieldIsRefused() {
        DatasetQuerySource.keptFieldsOf = { def c, Map d -> ["id", "status", "createdAt"] as Set<String> }
        Map out = propose(orders(fields: ["id", "qty"]))
        assertEquals("REFUSED", out.status)
        assertEquals("NOT_KEPT", out.code)
        assertEquals("qty", out.field)
        assertTrue((out.message as String).contains("not kept by any audit"), out.message as String)
        assertNull(out.preview, "a refused read never runs")
    }

    @Test
    void aProposalOnAnotherTenantsDatasetIsRefused() {
        Map out = propose(orders(datasetId: "QS_DS_G"))
        assertEquals(["REFUSED", "UNKNOWN_SOURCE"], [out.status, out.code])
    }

    @Test
    void aValidProposalRunsBeforeItIsShown() {
        DatasetQuerySource.keptFieldsOf = { def c, Map d -> ["id", "status", "createdAt"] as Set<String> }
        long before = ec.entity.find("jexl.script.UserScript").disableAuthz().count()
        Map out = propose(orders(where: [field: "status", op: "equals", value: "B"]))
        assertEquals("PROPOSED", out.status, "${out}")
        assertTrue(out.preview.ok as boolean, "${out.preview}")
        assertEquals(3L, (out.preview.readCounts as Map).orders as long)
        assertEquals("Backorders now", out.proposal.queryName)
        assertTrue((out.proposal.readText as String).startsWith("Reads dataset QS_DS_K"), out.proposal.readText as String)
        assertEquals(before, ec.entity.find("jexl.script.UserScript").disableAuthz().count(), "a proposal saves nothing")
    }
}
