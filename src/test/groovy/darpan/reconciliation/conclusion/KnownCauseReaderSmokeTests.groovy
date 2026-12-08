package darpan.reconciliation.conclusion

import darpan.facade.common.TenantAccessSupport
import darpan.idindex.IdIndexSearch
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-034 (A6). KnownCauseReader's two batched reads, as the active tenant: the ID index links a run row's key to the
 * records that hold it (Shopify 19066945929310 -> HotWax 166712), and the open audit findings on those records become
 * KnownCause facts. Another tenant's index rows and findings, a closed finding, a finding on the same key in another system
 * or connection, a finding whose own cause was borrowed, and a hub value's records are never read. Synthetic rows.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KnownCauseReaderSmokeTests {

    private static final String MINE = "KREWE"
    private static final String OTHER = "TKCR_OTHER"
    private static final String ROW = "19066945929310"
    private static final String INDEX = "darpan.idindex.RecordIdIndex"
    private static final String FINDING = "darpan.audit.AuditFinding"
    private static final String FINDING_RECORD = "darpan.audit.AuditFindingRecord"
    /** A Shopify order no index row holds; and one an index row holds as well (its own record linked twice). */
    private static final String OWN = "5550001", OWN_INDEXED = "5550002"
    /** A value seven records share (a store id indexed by mistake). */
    private static final String HUB = "TKCRHUB"
    /** The run being concluded: its own audit check's finding on 166712 is never borrowed back. */
    private static final String SCOPE = "TKCR_SCOPE"
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "known-cause-reader")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml")   // OMS, NETSUITE
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)   // signs in a KREWE editor, KREWE active
        asSystem(ec) {
            upsert(ec, "moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            upsert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Conclusion"])
            [CONC_TKCR_ZERO: "Order total 0, never sent to NetSuite", CONC_TKCR_GENERIC: "Not in NetSuite",
             CONC_TKCR_THEIRS: "Their cause", CONC_TKCR_CLOSED: "Closed cause"].each { String id, String label ->
                upsert(ec, "moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
            upsert(ec, ConclusionCatalogSupport.KIND_ENTITY, [companyUserGroupId: MINE, enumId: "CONC_TKCR_GENERIC", causeKind: "GENERIC"])
            [MINE, OTHER].each { String t ->
                upsert(ec, "darpan.audit.Audit", [auditId: "${t}_TKCR".toString(), companyUserGroupId: t, auditCode: "tkcr",
                        auditName: "Month close", periodEnumId: "AUDP_MONTH"])
                upsert(ec, "darpan.audit.AuditStatement", [statementId: "${t}_TKCR_R1".toString(), companyUserGroupId: t,
                        auditId: "${t}_TKCR".toString(), statementCode: "R1", categoryEnumId: "AUDC_RETURNS", weightEnumId: "AUDSW_FIRM",
                        sequenceNum: 1L, statementText: "R1 text", isActive: "Y"])
                upsert(ec, "darpan.audit.AuditCheck", [checkId: "${t}_TKCR_CHK".toString(), companyUserGroupId: t, checkCode: "tkcr",
                        label: "Orders reach NetSuite"])
            }
            upsert(ec, "darpan.rule.RuleSet", [ruleSetId: "TKCR_RS", companyUserGroupId: MINE])
            upsert(ec, "darpan.rule.RuleSetCompareScope", [compareScopeId: SCOPE, ruleSetId: "TKCR_RS", companyUserGroupId: MINE])
            // The scope reads Shopify on FILE_1 and NetSuite (an endpoint, root NETSUITE) on FILE_2.
            upsert(ec, "darpan.rule.RuleSetCompareSource", [compareScopeId: SCOPE, fileSide: "FILE_1", systemEnumId: "SHOPIFY"])
            upsert(ec, "darpan.rule.RuleSetCompareSource", [compareScopeId: SCOPE, fileSide: "FILE_2", systemEnumId: "NETSUITE_SUITEQL"])
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "${MINE}_TKCR_OWN".toString(), companyUserGroupId: MINE, checkCode: "tkcr-own",
                    label: "Shopify orders reach NetSuite", savedRunId: "TKCR_RS"])
            // Mine: the Shopify order, and the HotWax order that holds its id. Theirs: a record of theirs holding the same id.
            indexRow("K1", MINE, "SHOPIFY", ROW)
            indexRow("K2", MINE, "OMS", "166712")
            indexRow("K3", OTHER, "OMS", "777")
            (1..7).each { indexRow("H${it}".toString(), MINE, "OMS", "H${it}".toString(), HUB) }
            finding("F-TKCR1", MINE, "166712", "AUDFS_OPEN", "CONC_TKCR_ZERO", "2026-12-08")
            finding("F-TKCR2", MINE, "166712", "AUDFS_OPEN", "CONC_TKCR_GENERIC", "2026-12-01", "2026-11")
            finding("F-TKCR3", MINE, "166712", "AUDFS_FIXED", "CONC_TKCR_CLOSED", "2026-12-08", "2026-10")
            finding("F-TKCR4", OTHER, "166712", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-08")
            // Mine, but linked only through the other tenant's index row: not this row's record.
            finding("F-TKCR5", MINE, "777", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-08")
            // Mine, newest, but found by the run's own check.
            finding("F-TKCR6", MINE, "166712", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-09", "2026-12", "${MINE}_TKCR_OWN".toString())
            // Newer still, each on a record with the key 166712 that is not the HotWax order the index holds: a NetSuite
            // record, and a HotWax record read through another connection. And one whose own cause was borrowed.
            finding("F-TKCR7", MINE, "TKCR-7", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-10", "2026-12", null, "NETSUITE")
            finding("F-TKCR8", MINE, "TKCR-8", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-10", "2026-12", null, "OMS", "TKCR_OTHER_CONN")
            finding("F-TKCR9", MINE, "TKCR-9", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-10", "2026-12", null, "OMS", "TKCR_OMS", "Y")
            // On H1, one of the hub value's seven records.
            finding("F-TKCR10", MINE, "H1", "AUDFS_OPEN", "CONC_TKCR_ZERO", "2026-12-08")
            // The row OWN's own records, with no index row: its Shopify order, a NetSuite record of that key, and the run's own
            // check's finding on the Shopify order (newest, read through the same store: the key keeps one origin).
            finding("F-TKCR11", MINE, "TKCR-11", "AUDFS_OPEN", "CONC_TKCR_ZERO", "2026-12-08", "2026-12", null, "SHOPIFY", "TKCR_SHOP_CONN", null, OWN)
            finding("F-TKCR12", MINE, "TKCR-12", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-07", "2026-12", null, "NETSUITE", null, null, OWN)
            finding("F-TKCR13", MINE, "TKCR-13", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-09", "2026-12", "${MINE}_TKCR_OWN".toString(),
                    "SHOPIFY", "TKCR_SHOP_CONN", null, OWN)
            // OWN_INDEXED: its own Shopify order is also an index row, read through the index's connection.
            indexRow("K4", MINE, "SHOPIFY", OWN_INDEXED, OWN_INDEXED)
            finding("F-TKCR14", MINE, "TKCR-14", "AUDFS_OPEN", "CONC_TKCR_ZERO", "2026-12-08", "2026-12", null, "SHOPIFY", "TKCR_SHOPIFY", null, OWN_INDEXED)
            // Order #1001 in two Shopify stores (SHOP_A, SHOP_B): two orders. #1002 only in SHOP_B.
            finding("F-TKCR15", MINE, "TKCR-15", "AUDFS_OPEN", "CONC_TKCR_ZERO", "2026-12-08", "2026-12", null, "SHOPIFY", "TKCR_SHOP_A", null, "#1001")
            finding("F-TKCR16", MINE, "TKCR-16", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-09", "2026-12", null, "SHOPIFY", "TKCR_SHOP_B", null, "#1001")
            finding("F-TKCR17", MINE, "TKCR-17", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-08", "2026-12", null, "SHOPIFY", "TKCR_SHOP_B", null, "#1002")
        }
        actAs(MINE)
    }

    @AfterAll
    void cleanup() {
        // Shared Moqui: everything this class seeded goes, children first.
        try {
            asSystem(ec) {
                List<String> findingIds = (1..17).collect { "F-TKCR${it}".toString() }
                ec.entity.find(FINDING_RECORD).condition("findingId", org.moqui.entity.EntityCondition.IN, findingIds).deleteAll()
                ec.entity.find(FINDING).condition("findingId", org.moqui.entity.EntityCondition.IN, findingIds).deleteAll()
                ec.entity.find(INDEX).condition("rowKey", org.moqui.entity.EntityCondition.LIKE, "TKCR_%").deleteAll()
                ec.entity.find("darpan.audit.AuditCheck").condition("checkId", org.moqui.entity.EntityCondition.LIKE, "%_TKCR_%").deleteAll()
                ec.entity.find("darpan.audit.AuditStatement").condition("statementId", org.moqui.entity.EntityCondition.LIKE, "%_TKCR_R1").deleteAll()
                ec.entity.find("darpan.audit.Audit").condition("auditId", org.moqui.entity.EntityCondition.IN, ["${MINE}_TKCR".toString(), "${OTHER}_TKCR".toString()]).deleteAll()
                ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", SCOPE).deleteAll()
                ec.entity.find("darpan.rule.RuleSetCompareScope").condition("compareScopeId", SCOPE).deleteAll()
                ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", "TKCR_RS").deleteAll()
                ec.entity.find(ConclusionCatalogSupport.KIND_ENTITY).condition("enumId", "CONC_TKCR_GENERIC").deleteAll()
                ec.entity.find("moqui.basic.Enumeration").condition("enumId", org.moqui.entity.EntityCondition.LIKE, "CONC_TKCR_%").deleteAll()
                ec.entity.find("moqui.security.UserGroup").condition("userGroupId", OTHER).deleteAll()
            }
        } finally {
            ReconciliationSmokeTestSupport.cleanupMoqui(ec)
        }
    }

    @Test
    void readsTheLinkedRecordsOpenFindingsWithKindAndRank() {
        List<Map> causes = KnownCauseReader.read(ec, MINE, [ROW], SCOPE).get(ROW)
        assertEquals(["F-TKCR1", "F-TKCR2"], causes*.findingId, "newest first")
        Map zero = causes.find { it.findingId == "F-TKCR1" }
        assertEquals([_type: "KnownCause", rowKey: ROW, code: "CONC_TKCR_ZERO", kind: "CAUSE", findingId: "F-TKCR1",
                      label: "Order total 0, never sent to NetSuite"], zero.subMap(["_type", "rowKey", "code", "kind", "findingId", "label"]))
        assertEquals("GENERIC", causes.find { it.findingId == "F-TKCR2" }.kind)
        assertTrue((zero.rank as int) > (causes.find { it.findingId == "F-TKCR2" }.rank as int), "the newer finding ranks higher")
    }

    @Test
    void otherTenantFindingNotRead() {
        Set<String> read = KnownCauseReader.read(ec, MINE, [ROW], SCOPE).values().flatten()*.findingId as Set<String>
        assertFalse(read.contains("F-TKCR4"), "another tenant's finding on the same record key")
        assertFalse(read.contains("F-TKCR5"), "a link only another tenant's index holds")
        assertEquals([:], KnownCauseReader.read(ec, OTHER, [ROW], SCOPE), "a tenant that is not the active one reads nothing")
    }

    @Test
    void closedFindingNotRead() {
        Set<String> read = KnownCauseReader.read(ec, MINE, [ROW], SCOPE).values().flatten()*.findingId as Set<String>
        assertFalse(read.contains("F-TKCR3"))
    }

    @Test
    void theRunsOwnCheckFindingNotRead() {
        assertFalse((KnownCauseReader.read(ec, MINE, [ROW], SCOPE).values().flatten()*.findingId).contains("F-TKCR6"),
                "the run's own finding would hand its row back the cause it already took")
        assertEquals("F-TKCR6", KnownCauseReader.read(ec, MINE, [ROW], null).get(ROW)[0].findingId, "another run's pass reads it")
    }

    @Test
    void sameKeyOtherSystemNotLinked() {
        Set<String> read = KnownCauseReader.read(ec, MINE, [ROW], SCOPE).values().flatten()*.findingId as Set<String>
        assertFalse(read.contains("F-TKCR7"), "a NetSuite record whose key equals the HotWax order's")
        assertFalse(read.contains("F-TKCR8"), "a HotWax record read through another connection")
        assertTrue(read.contains("F-TKCR1"))
    }

    @Test
    void borrowedFindingIsNotBorrowedAgain() {
        assertFalse((KnownCauseReader.read(ec, MINE, [ROW], SCOPE).values().flatten()*.findingId).contains("F-TKCR9"),
                "its cause was itself borrowed: lending it on would let it outlive its source")
    }

    @Test
    void hubValueIsNotLinked() {
        // Seven records hold the hub value: above a bound of six it links nothing, read value by value past the batch's bound.
        assertEquals([:], KnownCauseReader.read(ec, MINE, [HUB], null, 6))
        assertEquals(["F-TKCR10"], KnownCauseReader.read(ec, MINE, [HUB], null).get(HUB)*.findingId, "under the default bound it links")
        // Beside an ordinary value in the same batch: the ordinary value still links, the hub does not.
        Map<String, List<Map>> both = KnownCauseReader.read(ec, MINE, [ROW, HUB], SCOPE, 6)
        assertEquals([ROW] as Set, both.keySet())
        // The ROW value's two records: at a bound of one it is a hub too.
        assertEquals([:], KnownCauseReader.read(ec, MINE, [ROW], SCOPE, 1))
    }

    @Test
    void ownRecordFindingLinksWithoutIndexRow() {
        Closure<List<String>> idsOn = { List<String> sides ->
            (KnownCauseReader.read(ec, MINE, [OWN], SCOPE, IdIndexSearch.MAX_ROWS_PER_VALUE, [(OWN): sides]).get(OWN) ?: [])*.findingId
        }
        assertEquals(["F-TKCR11"], idsOn(["FILE_1"]), "missing in NetSuite: its Shopify order's finding (the key's one connection)")
        assertEquals(["F-TKCR12"], idsOn(["FILE_2"]), "missing in Shopify: the NetSuite record's, through NETSUITE_SUITEQL's root")
        assertEquals(["F-TKCR11", "F-TKCR12"], idsOn(["FILE_1", "FILE_2"]), "a field difference: both, newest first")
        assertEquals([:], KnownCauseReader.read(ec, MINE, [OWN], SCOPE), "with no present side given, only the index links")
        assertEquals([:], KnownCauseReader.read(ec, MINE, [OWN], null, IdIndexSearch.MAX_ROWS_PER_VALUE, [(OWN): ["FILE_1"]]),
                "no scope: no side's system is known, so no own record")
        // Linked through the index and as its own record: one fact.
        assertEquals(["F-TKCR14"], KnownCauseReader.read(ec, MINE, [OWN_INDEXED], SCOPE, IdIndexSearch.MAX_ROWS_PER_VALUE,
                [(OWN_INDEXED): ["FILE_1"]]).get(OWN_INDEXED)*.findingId)
    }

    @Test
    void ownLinkNeverCrossesConnections() {
        Closure<List<String>> idsOf = { String key, Map<String, String> connections ->
            (KnownCauseReader.read(ec, MINE, [key], SCOPE, IdIndexSearch.MAX_ROWS_PER_VALUE, [(key): ["FILE_1"]], connections)
                    .get(key) ?: [])*.findingId
        }
        assertEquals(["F-TKCR15"], idsOf("#1001", [FILE_1: "TKCR_SHOP_A"]), "read through store A: store A's #1001 only")
        assertEquals(["F-TKCR16"], idsOf("#1001", [FILE_1: "TKCR_SHOP_B"]))
        assertEquals([], idsOf("#1001", null), "connection unknown, two stores hold #1001: no link, the row stays Unexplained")
        assertEquals(["F-TKCR17"], idsOf("#1002", null), "connection unknown, one store holds #1002: it links")
        assertEquals([], idsOf("#1002", [FILE_1: "TKCR_SHOP_A"]), "store A's row never takes store B's #1002")
        // The pure rule: a link naming store A never takes a record that names no connection, even alone on the key.
        Map link = [systemCode: "SHOPIFY", connectionId: "TKCR_SHOP_A", recordKey: "#1001"]
        List<Map> records = [[findingId: "F-X", systemEnumId: "SHOPIFY", recordId: "#1001", sourceConfigId: null],
                             [findingId: "F-Y", systemEnumId: "SHOPIFY", recordId: "#1001", sourceConfigId: "TKCR_SHOP_B"]]
        assertEquals([], KnownCauseReader.linkedRecords(link, records))
        assertEquals([], KnownCauseReader.linkedRecords(link, records.take(1)), "alone, it could still be another store's #1001")
    }

    @Test
    void borrowIsOffUntilTheTenantIsListed() {
        assertEquals([:], KnownCauseReader.forRun(ec, MINE, [ROW], SCOPE), "conclusions.borrow.enabled defaults to false")
    }

    private void indexRow(String rowKey, String tenant, String system, String recordKey, String value = ROW) {
        upsert(ec, INDEX, [rowKey: "TKCR_${rowKey}".toString(), companyUserGroupId: tenant, idNorm: value, idRaw: value, systemCode: system,
                systemEnumId: system, connectionId: "TKCR_${system}".toString(), recordKind: "order", recordKey: recordKey,
                fieldPath: system == "SHOPIFY" ? "id" : "externalId", role: system == "SHOPIFY" ? "OWN" : "REF",
                lastSeenAt: Timestamp.valueOf("2026-12-08 00:00:00")])
    }

    /**
     * A finding and its one record: by default the HotWax (OMS) order recordKey names, read through TKCR_OMS (the index's
     * connection). TKCR-n keys name the order 166712 in recordSystem through sourceConfigId.
     */
    private void finding(String id, String tenant, String recordKey, String state, String conclusion, String lastSeen,
                         String period = "2026-12", String checkId = null, String recordSystem = "OMS", String sourceConfigId = "TKCR_OMS",
                         String borrowed = null, String recordId = null) {
        upsert(ec, FINDING, [findingId: id, companyUserGroupId: tenant, statementId: "${tenant}_TKCR_R1".toString(),
                checkId: checkId ?: "${tenant}_TKCR_CHK".toString(), recordKey: recordKey, period: period, stateEnumId: state,
                headline: "Order ${recordKey} is not in NetSuite".toString(), firstFoundDate: Date.valueOf("2026-12-01"),
                lastSeenDate: Date.valueOf(lastSeen), timesSeen: 1L, conclusionEnumId: conclusion, conclusionBorrowed: borrowed])
        upsert(ec, FINDING_RECORD, [findingId: id, recordSeqId: "01", companyUserGroupId: tenant, systemEnumId: recordSystem,
                recordType: "order", recordId: recordId ?: (recordKey.startsWith("TKCR-") ? "166712" : recordKey), sourceConfigId: sourceConfigId])
    }

    private void actAs(String tenant) {
        assertTrue(ec.user.internalLoginUser("test.customer"), "could not log in")
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, tenant)
        TenantAccessSupport.syncUserContext(ec)
        ec.message.clearAll()
    }
}
