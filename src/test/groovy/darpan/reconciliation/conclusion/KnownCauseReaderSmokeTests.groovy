package darpan.reconciliation.conclusion

import darpan.facade.common.TenantAccessSupport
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
 * KnownCause facts. Another tenant's index rows and findings, and a closed finding, are never read. Synthetic rows.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KnownCauseReaderSmokeTests {

    private static final String MINE = "KREWE"
    private static final String OTHER = "TKCR_OTHER"
    private static final String ROW = "19066945929310"
    private static final String INDEX = "darpan.idindex.RecordIdIndex"
    private static final String FINDING = "darpan.audit.AuditFinding"
    /** The run being concluded: its own audit check's finding on 166712 is never borrowed back. */
    private static final String SCOPE = "TKCR_SCOPE"
    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "known-cause-reader")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml")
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
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "${MINE}_TKCR_OWN".toString(), companyUserGroupId: MINE, checkCode: "tkcr-own",
                    label: "Shopify orders reach NetSuite", savedRunId: "TKCR_RS"])
            // Mine: the Shopify order, and the HotWax order that holds its id. Theirs: a record of theirs holding the same id.
            indexRow("K1", MINE, "SHOPIFY", ROW)
            indexRow("K2", MINE, "HOTWAX", "166712")
            indexRow("K3", OTHER, "HOTWAX", "777")
            finding("F-TKCR1", MINE, "166712", "AUDFS_OPEN", "CONC_TKCR_ZERO", "2026-12-08")
            finding("F-TKCR2", MINE, "166712", "AUDFS_OPEN", "CONC_TKCR_GENERIC", "2026-12-01", "2026-11")
            finding("F-TKCR3", MINE, "166712", "AUDFS_FIXED", "CONC_TKCR_CLOSED", "2026-12-08", "2026-10")
            finding("F-TKCR4", OTHER, "166712", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-08")
            // Mine, but linked only through the other tenant's index row: not this row's record.
            finding("F-TKCR5", MINE, "777", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-08")
            // Mine, newest, but found by the run's own check.
            finding("F-TKCR6", MINE, "166712", "AUDFS_OPEN", "CONC_TKCR_THEIRS", "2026-12-09", "2026-12", "${MINE}_TKCR_OWN".toString())
        }
        actAs(MINE)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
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
    void borrowIsOffUntilTheTenantIsListed() {
        assertEquals([:], KnownCauseReader.forRun(ec, MINE, [ROW], SCOPE), "conclusions.borrow.enabled defaults to false")
    }

    private void indexRow(String rowKey, String tenant, String system, String recordKey) {
        upsert(ec, INDEX, [rowKey: "TKCR_${rowKey}".toString(), companyUserGroupId: tenant, idNorm: ROW, idRaw: ROW, systemCode: system,
                systemEnumId: system, connectionId: "TKCR_${system}".toString(), recordKind: "order", recordKey: recordKey,
                fieldPath: system == "SHOPIFY" ? "id" : "externalId", role: system == "SHOPIFY" ? "OWN" : "REF",
                lastSeenAt: Timestamp.valueOf("2026-12-08 00:00:00")])
    }

    private void finding(String id, String tenant, String recordKey, String state, String conclusion, String lastSeen,
                         String period = "2026-12", String checkId = null) {
        upsert(ec, FINDING, [findingId: id, companyUserGroupId: tenant, statementId: "${tenant}_TKCR_R1".toString(),
                checkId: checkId ?: "${tenant}_TKCR_CHK".toString(), recordKey: recordKey, period: period, stateEnumId: state,
                headline: "Order ${recordKey} is not in NetSuite".toString(), firstFoundDate: Date.valueOf("2026-12-01"),
                lastSeenDate: Date.valueOf(lastSeen), timesSeen: 1L, conclusionEnumId: conclusion])
    }

    private void actAs(String tenant) {
        assertTrue(ec.user.internalLoginUser("test.customer"), "could not log in")
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, tenant)
        TenantAccessSupport.syncUserContext(ec)
        ec.message.clearAll()
    }
}
