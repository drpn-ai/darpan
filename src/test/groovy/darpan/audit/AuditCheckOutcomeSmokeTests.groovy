package darpan.audit

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonOutput
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-401 (S13 RD1). record#CheckOutcome writes one check run's run row, broken findings and clean closes in one
 * transaction, and closes a finding only when its own statement judged its record clean. Each test uses its own record
 * keys and report days, so the class-wide database never couples two tests.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditCheckOutcomeSmokeTests {

    private static final String SVC = "audit.AuditLedgerServices"
    private static final String A = "COUT_A"
    private static final String B = "COUT_B"
    private static final String CHECK = "COUT_CHECK"        // tests R10 and R11
    private static final String OWNER = "COUT_OWNER"        // the check a hand-off names
    private static final String B_CHECK = "COUT_B_CHECK"
    private static final List<Map> COMPLETE = [[systemEnumId: "NETSUITE_SUITEQL", statusEnumId: "AUDSR_COMPLETE", recordCount: 3],
                                               [systemEnumId: "OMS_RETURNS_GQL", statusEnumId: "AUDSR_COMPLETE", recordCount: 3]]

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-outcome")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml")
        [A, B].each { insert("moqui.security.UserGroup", [userGroupId: it, description: it]) }
        [[A, "COUT_AUDIT"], [B, "COUT_B_AUDIT"]].each { List<String> t ->
            insert("darpan.audit.Audit", [auditId: t[1], companyUserGroupId: t[0], auditCode: "month-close", auditName: "Month close",
                                          periodEnumId: "AUDP_MONTH"])
        }
        ["R10", "R11"].each { String code ->
            insert("darpan.audit.AuditStatement", [statementId: "COUT_${code}".toString(), companyUserGroupId: A, auditId: "COUT_AUDIT",
                    statementCode: code, categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "${code} text".toString()])
        }
        insert("darpan.audit.AuditStatement", [statementId: "COUT_B_R10", companyUserGroupId: B, auditId: "COUT_B_AUDIT",
                statementCode: "R10", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "B R10"])
        insert("darpan.audit.AuditCheck", [checkId: CHECK, companyUserGroupId: A, checkCode: "lines", label: "lines"])
        insert("darpan.audit.AuditCheck", [checkId: OWNER, companyUserGroupId: A, checkCode: "owner-lines", label: "owner"])
        insert("darpan.audit.AuditCheck", [checkId: B_CHECK, companyUserGroupId: B, checkCode: "lines", label: "B lines"])
        [[CHECK, "COUT_R10"], [CHECK, "COUT_R11"], [OWNER, "COUT_R10"]].each { List<String> link ->
            insert("darpan.audit.AuditStatementCheck", [checkId: link[0], statementId: link[1], companyUserGroupId: A])
        }
        insert("darpan.audit.AuditStatementCheck", [checkId: B_CHECK, statementId: "COUT_B_R10", companyUserGroupId: B])
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    @Test
    void aStatementWithNoEntryClosesNothing() {
        Map ids = seed(A, CHECK, "2026-10-02", "NOENTRY-1", ["R10", "R11"])
        Map out = outcome(A, CHECK, "2026-10-03", COMPLETE, [scope: ["NOENTRY-1"], statements: [[statementCode: "R10"]]])
        assertEquals("AUDCS_RAN", out.checkStatusEnumId)
        assertEquals([ids.R10], out.closedFindingIds)
        assertEquals(["AUDFS_FIXED", "AUDFS_OPEN"], [state(ids.R10), state(ids.R11)], "R11 said nothing about the record: it stays open")
    }

    /** Q1 (Aditi 2026-12-09): a complete read whose verify pass could not check some records leaves only those open. */
    @Test
    void aFailedChunkLeavesOnlyItsKeysOpenAndTheRestClose() {
        List<String> keys = ["CHUNK-1", "CHUNK-2", "CHUNK-3"]
        Map<String, String> ids = keys.collectEntries { [(it): seed(A, CHECK, "2026-10-04", it, ["R10"]).R10] }
        Map out = outcome(A, CHECK, "2026-10-05", COMPLETE, [scope: keys, absentKeys: ["CHUNK-2"],
                                                            statements: [[statementCode: "R10"], [statementCode: "R11"]]])
        assertEquals("AUDCS_RAN", out.checkStatusEnumId)
        assertEquals([ids["CHUNK-1"], ids["CHUNK-3"]] as Set, out.closedFindingIds as Set)
        assertEquals("AUDFS_OPEN", state(ids["CHUNK-2"]), "the record the pass could not check stays open")
    }

    @Test
    void aReadPartialCheckRecordsWhatItFoundAndClosesNothing() {
        String id = seed(A, CHECK, "2026-10-06", "PARTIAL-1", ["R10"]).R10
        List<Map> reads = [COMPLETE[0], COMPLETE[1] + [statusEnumId: "AUDSR_PARTIAL", reason: "page 4 failed"]]
        Map out = outcome(A, CHECK, "2026-10-07", reads, [scope: ["PARTIAL-1", "PARTIAL-2"],
                statements: [[statementCode: "R10", broken: [finding("PARTIAL-2")]]]])
        assertEquals("AUDCS_PARTIAL", out.checkStatusEnumId)
        assertEquals(0, out.closedCount)
        assertEquals("AUDFS_OPEN", state(id))
        assertEquals(1, out.foundCount, "a partial read still records what it found")
    }

    @Test
    void aReasonNeverLandsOnAnotherStatementsFinding() {
        Map ids = seed(A, CHECK, "2026-10-08", "REASON-1", ["R10", "R11"])
        outcome(A, CHECK, "2026-10-09", COMPLETE, [scope: ["REASON-1"], statements: [
                [statementCode: "R10", cleanReasons: ["REASON-1": [diagnosisText: "Billed late in NetSuite", headline: "R10 headline"]]],
                [statementCode: "R11"]]])
        Map r10 = row(ids.R10), r11 = row(ids.R11)
        assertEquals(["AUDFS_FIXED", "AUDFS_FIXED"], [r10.stateEnumId, r11.stateEnumId])
        assertEquals(["Billed late in NetSuite", "R10 headline"], [r10.diagnosisText, r10.headline])
        assertNull(r11.diagnosisText, "R10's reason is not R11's")
        assertEquals("seeded", r11.headline)
    }

    /** DAR-BE-444 (d): a covered hand-off closes the handing statement's finding, never the handing check's others. */
    @Test
    void aCoveredHandOffClosesOnlyTheHandingStatementsFinding() {
        Map ids = seed(A, CHECK, "2026-10-10", "HAND-1", ["R10", "R11"])
        Date day = Date.valueOf("2026-10-11")
        insert("darpan.audit.AuditHandOff", [handOffId: "COUT_HO_1", companyUserGroupId: A, fromCheckId: CHECK,
                ownerCheckCode: "owner-lines", reportDate: day, period: "2026-10", recordKey: "HAND-1", ownerKey: "HAND-1",
                firstHandedDate: day, stateCode: AuditHandOffSupport.PENDING, createdDate: new Timestamp(System.currentTimeMillis()),
                findingJson: JsonOutput.toJson([finding: finding("HAND-1") + [statementCode: "R10"],
                                                handedAs: [diagnosisText: "The owner judges it"]])])
        Map settled = AuditHandOffSupport.settle(ec, A, [checkId: OWNER, checkCode: "owner-lines"],
                [auditReportDate: day, auditPeriod: "2026-10"], ["HAND-1"], "AUDCS_RAN")
        assertEquals(1, settled.covered)
        assertEquals(["AUDFS_FIXED", "AUDFS_OPEN"], [state(ids.R10), state(ids.R11)])
        assertEquals("The owner judges it", row(ids.R10).diagnosisText)
    }

    /** Review of DAR-BE-401: an owner whose read was partial settles nothing, so the handing finding stays open and is asked again. */
    @Test
    void aPartialOwnerSettlesNoHandOffAndClosesNothing() {
        Map ids = seed(A, CHECK, "2026-10-14", "HAND-2", ["R10"])
        Date day = Date.valueOf("2026-10-15")
        insert("darpan.audit.AuditHandOff", [handOffId: "COUT_HO_2", companyUserGroupId: A, fromCheckId: CHECK,
                ownerCheckCode: "owner-lines", reportDate: day, period: "2026-10", recordKey: "HAND-2", ownerKey: "HAND-2",
                firstHandedDate: day, stateCode: AuditHandOffSupport.PENDING, createdDate: new Timestamp(System.currentTimeMillis()),
                findingJson: JsonOutput.toJson([finding: finding("HAND-2") + [statementCode: "R10"],
                                                handedAs: [diagnosisText: "The owner judges it"]])])
        Map settled = AuditHandOffSupport.settle(ec, A, [checkId: OWNER, checkCode: "owner-lines"],
                [auditReportDate: day, auditPeriod: "2026-10"], ["HAND-2"], "AUDCS_PARTIAL")
        assertEquals(0, settled.covered)
        assertEquals("AUDFS_OPEN", state(ids.R10), "a partial owner's read closes nothing")
        assertTrue(ec.entity.find("darpan.audit.AuditHandOff").condition("handOffId", "COUT_HO_2").disableAuthz().one().stateCode
                != AuditHandOffSupport.COVERED,
                "not covered, so a complete read can still settle it")
    }

    @Test
    void anotherTenantsCheckIsRefusedAndItsFindingsNeverClose() {
        String theirs = seed(B, B_CHECK, "2026-10-12", "TENANT-1", ["R10"]).R10
        outcome(A, CHECK, "2026-10-13", COMPLETE, [scope: ["TENANT-1"], statements: [[statementCode: "R10"], [statementCode: "R11"]]])
        assertEquals("AUDFS_OPEN", state(theirs), "the same record key in another tenant is not this tenant's")
        call([companyUserGroupId: A, checkId: B_CHECK, reportDate: Date.valueOf("2026-10-13"), run: [:], sourceReads: COMPLETE,
              verdicts: [scope: ["TENANT-1"], statements: [[statementCode: "R10"]]]], true)
        assertEquals("AUDFS_OPEN", state(theirs))
        assertEquals(0L, runCount(B, B_CHECK, "2026-10-13") + runCount(A, B_CHECK, "2026-10-13"))
    }

    /** H4 by construction: a write that fails after the run row leaves no run, no finding and no close. */
    @Test
    void aFailureWhileWritingLeavesNothingBehind() {
        String id = seed(A, CHECK, "2026-10-14", "TX-1", ["R10"]).R10
        call([companyUserGroupId: A, checkId: CHECK, reportDate: Date.valueOf("2026-10-15"), run: [:], sourceReads: COMPLETE,
              verdicts: [scope: ["TX-1", "TX-2"], statements: [[statementCode: "R10", broken: [finding("TX-2") + [conclusionEnumId: "COUT_NO_SUCH_ENUM"]]],
                                                               [statementCode: "R11"]]]], true)
        assertEquals(0L, runCount(A, CHECK, "2026-10-15"), "no run row")
        assertEquals("AUDFS_OPEN", state(id), "no close")
        assertEquals(0L, ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", A)
                .condition("recordKey", "TX-2").disableAuthz().count(), "no finding")
    }

    @Test
    void aVerifyWritesNoRunAndClosesByTheSameRule() {
        Map ids = seed(A, CHECK, "2026-10-16", "VERIFY-1", ["R10", "R11"])
        Map out = call([companyUserGroupId: A, checkId: CHECK, reportDate: Date.valueOf("2026-10-16"),
                        checkStamp: new Timestamp(System.currentTimeMillis() + 1000), sourceReads: COMPLETE,
                        verdicts: [scope: ["VERIFY-1"], statements: [[statementCode: "R11"]]]], false)
        assertEquals([ids.R11], out.closedFindingIds)
        assertEquals("AUDFS_OPEN", state(ids.R10))
        assertEquals(0L, runCount(A, CHECK, "2026-10-16"), "a verify moves neither health nor its read")
    }

    @Test
    void aCheckThatDidNotRunWritesItsRunOnly() {
        String id = seed(A, CHECK, "2026-10-17", "NOTRUN-1", ["R10"]).R10
        Map out = call([companyUserGroupId: A, checkId: CHECK, reportDate: Date.valueOf("2026-10-18"), run: [:], sourceReads: COMPLETE,
                        notRunReason: "The compare failed.", verdicts: [scope: ["NOTRUN-1"], statements: [[statementCode: "R10"]]]], false)
        assertEquals(["AUDCS_NOT_RUN", 0], [out.checkStatusEnumId, out.closedCount])
        assertEquals(1L, runCount(A, CHECK, "2026-10-18"))
        assertEquals("AUDFS_OPEN", state(id))
    }

    /** DAR-BE-444 (a), now counted by the ledger: an open finding neither this morning nor the complete one before read again. */
    @Test
    void theLedgerCountsOpenFindingsThatCanNeverClose() {
        String b = B
        seed(b, B_CHECK, "2026-11-02", "UNCL-1", ["R10"], true)
        outcome(b, B_CHECK, "2026-11-03", COMPLETE, [scope: [], statements: [[statementCode: "R10"]]])
        Map day4 = outcome(b, B_CHECK, "2026-11-04", COMPLETE, [scope: ["OTHER"], statements: [[statementCode: "R10"]]])
        assertEquals(1, day4.unclosableCount)
        assertEquals(1L, ec.entity.find("darpan.audit.AuditCheckRun").condition("companyUserGroupId", b).condition("checkId", B_CHECK)
                .condition("reportDate", Date.valueOf("2026-11-04")).disableAuthz().one().unclosableCount as Long)
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    /** Opens one finding per statement for key on day (a run-less outcome, or a run when asked); answers code -> findingId. */
    private Map<String, String> seed(String tenant, String check, String day, String key, List<String> codes, boolean asRun = false) {
        Map params = [companyUserGroupId: tenant, checkId: check, reportDate: Date.valueOf(day),
                      verdicts: [statements: codes.collect { [statementCode: it, broken: [finding(key)]] }]]
        Map out = call(asRun ? params + [run: [:], sourceReads: COMPLETE] : params + [checkStatusEnumId: "AUDCS_RAN"], false)
        return codes.collectEntries { String code ->
            [(code): ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", tenant).condition("checkId", check)
                    .condition("recordKey", key).condition("statementId", tenant == A ? "COUT_${code}".toString() : "COUT_B_${code}".toString())
                    .disableAuthz().one().findingId]
        }
    }

    private Map outcome(String tenant, String check, String day, List<Map> reads, Map verdicts) {
        return call([companyUserGroupId: tenant, checkId: check, reportDate: Date.valueOf(day), run: [:], sourceReads: reads,
                     verdicts: verdicts], false)
    }

    private Map call(Map params, boolean expectError) {
        ec.message.clearErrors()
        Map out = ec.service.sync().name("${SVC}.record#CheckOutcome").parameters(params).disableAuthz().call()
        boolean failed = ec.message.hasError()
        String errors = ec.message.errorsString
        ec.message.clearErrors()
        assertEquals(expectError, failed, "record#CheckOutcome errors: ${errors}")
        return out ?: [:]
    }

    private static Map finding(String key) {
        return [recordKey: key, headline: "seeded"]
    }

    private String state(String findingId) {
        return row(findingId).stateEnumId
    }

    private Map row(String findingId) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("findingId", findingId).disableAuthz().one().getMap()
    }

    private long runCount(String tenant, String check, String day) {
        return ec.entity.find("darpan.audit.AuditCheckRun").condition("companyUserGroupId", tenant).condition("checkId", check)
                .condition("reportDate", Date.valueOf(day)).disableAuthz().count()
    }

    private void insert(String entity, Map fields) {
        ec.entity.makeValue(entity).setAll(fields).createOrUpdate()
    }
}
