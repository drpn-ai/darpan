package darpan.agent.pipeline

import darpan.reconciliation.support.SharedMoqui
import darpan.config.DarpanSettings
import darpan.facade.reconciliation.RunConclusionStep
import darpan.reconciliation.conclusion.KnownCauseReader
import darpan.reconciliation.conclusion.RunConclusionSupport
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.conclusion.RunConclusionAuthoringSupport
import darpan.reconciliation.source.KeepArtifacts
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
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

import static org.junit.jupiter.api.Assertions.*
import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert

/**
 * DAR-BE-159. Before a person approves an agent's change, Darpan shows which open findings it would close and which
 * records would newly raise one, from data already landed: the latest succeeded execution's extract and result
 * document, or the findings ledger itself. Nothing is read live and nothing is written. Tenants and rows are synthetic.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditChangeBacktestSmokeTests {

    private static final String MINE = "KREWE"
    private static final String USER = "TEST_CUSTOMER_USER"
    private static final String USERNAME = "test.customer"
    private static final String AUTO = "TBT_AUTO"
    private static final String AUTO2 = "TBT_AUTO2"
    private static final String CHECK = "TBT_CHK"
    private static final String CHECK2 = "TBT_CHK2"
    private static final String CONNECTOR = "darpan.reconciliation.SourceSystemConnector"
    private static final String FINDING = "darpan.audit.AuditFinding"
    private static final String EXECUTION = "darpan.reconciliation.ReconciliationAutomationExecution"
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")
    private static final String RUNS = "reconciliation-runs"

    private ExecutionContext ec
    private String runId
    private String scopeId
    private String run2Id
    private String scope2Id
    private String run3Id

    /** The records the basis execution read, after the run's own filter (memoOrigin HOTWAX). */
    private static final List<Map> RECORDS = [
            [tranId: "CM-1", memoOrigin: "HOTWAX", status: "Open"],
            [tranId: "CM-2", memoOrigin: "HOTWAX", status: "Closed"],
            [tranId: "CM-3", memoOrigin: "HOTWAX", status: "Voided"]].asImmutable()
    /** The two-sided run: memos (FILE_1) against applications (FILE_2); CM-4 has no application. */
    private static final List<Map> MEMOS = [[tranId: "CM-1", memoOrigin: "HOTWAX"], [tranId: "CM-2", memoOrigin: "HOTWAX"],
                                            [tranId: "CM-4", memoOrigin: "HOTWAX"]].asImmutable()
    private static final List<Map> APPLICATIONS = [[tranId: "CM-1", status: "Applied"], [tranId: "CM-2", status: "Applied"]].asImmutable()

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "agent-change-backtest")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml", "component://darpan/data/MappingSeedData.xml",
                "component://darpan/data/SystemMessageRemoteSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: MINE, userId: USER,
                    permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: FROM])
            upsert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            ["CONC_TBT_A": "Memo left open", "CONC_TBT_B": "Store kept the item"].each { String id, String label ->
                upsert(ec, "moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
            upsert(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "TBT_AUTH", companyUserGroupId: MINE, authType: "NONE",
                    isActive: "Y", description: "test"])
            ["TBT_Q": "open credit memos", "TBT_Q2": "credit memo applications"].each { String q, String label ->
                upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: q, nsAuthConfigId: "TBT_AUTH",
                        recordType: "CustCred", companyUserGroupId: MINE, isActive: "Y", description: label])
                [["tranId", "tranid"], ["memoOrigin", "memoorigin"], ["status", "status"]].eachWithIndex { List f, int i ->
                    upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField", [nsSuiteQlSourceQueryId: q, recordFieldName: f[0],
                            sourceColumn: f[1], sequenceNum: (i + 1) as Long])
                }
            }
        }
        actAs(MINE)
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Open credit memos", scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TBT_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        runId = run.savedRun.savedRunId as String
        scopeId = run.savedRun.compareScopeId as String
        Map run2 = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Memos against applications", scopeMode: "COMPARE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TBT_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId',
                file2SystemEnumId: "NETSUITE_SUITEQL", file2SourceTypeEnumId: "AUT_SRC_API", file2SourceConfigId: "TBT_Q2",
                file2SourceConfigType: "NETSUITE_SUITEQL", file2PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        run2Id = run2.savedRun.savedRunId as String
        scope2Id = run2.savedRun.compareScopeId as String
        asSystem(ec) {
            upsert(ec, "darpan.rule.RuleSetCompareSourceFilter", [compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 1L,
                    fieldExpression: '$.records[*].memoOrigin', operator: "INCLUDE_IN", filterValues: "HOTWAX", companyUserGroupId: MINE])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: AUTO, automationName: "credit memos",
                    companyUserGroupId: MINE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: runId, savedRunType: "ruleset",
                    ruleSetId: runId, compareScopeId: scopeId, isActive: "N", relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    windowTimeZone: "UTC", scheduleExpr: "0 0 6 * * ?"])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTO, fileSide: "FILE_1",
                    companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                    safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"TBT_Q"}}'])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: AUTO2, automationName: "memos against applications",
                    companyUserGroupId: MINE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: run2Id, savedRunType: "ruleset",
                    ruleSetId: run2Id, compareScopeId: scope2Id, isActive: "N", relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    windowTimeZone: "UTC", scheduleExpr: "0 0 6 * * ?"])
            ["FILE_1": "TBT_Q", "FILE_2": "TBT_Q2"].each { String side, String q ->
                upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTO2, fileSide: side,
                        companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                        safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"' + q + '"}}'])
            }
            upsert(ec, "darpan.audit.Audit", [auditId: "${MINE}_TBT".toString(), companyUserGroupId: MINE, auditCode: "month-close-tbt",
                    auditName: "Month close", periodEnumId: "AUDP_MONTH"])
            ["R1", "R2", "R3", "R4"].eachWithIndex { String code, int i ->
                upsert(ec, "darpan.audit.AuditStatement", [statementId: "TBT_${code}".toString(), companyUserGroupId: MINE,
                        auditId: "${MINE}_TBT".toString(), statementCode: code, categoryEnumId: "AUDC_RETURNS", weightEnumId: "AUDSW_FIRM",
                        sequenceNum: (i + 1) as Long, statementText: "${code} text".toString(), isActive: "Y"])
            }
            upsert(ec, "darpan.audit.AuditCheck", [checkId: CHECK, companyUserGroupId: MINE, checkCode: "credits-open-tbt",
                    label: "Open credit memos", savedRunId: runId, automationId: AUTO, headlineTemplate: "Memo {tranId} is open"])
            // R1 and R2 count every row whose cause is not expected (DAR-BE-196: a cause is expected on its run, not on a link).
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: CHECK, statementId: "TBT_R1", companyUserGroupId: MINE,
                    sequenceNum: 1L, diffTypes: "FINDING"])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: CHECK, statementId: "TBT_R2", companyUserGroupId: MINE,
                    sequenceNum: 1L, diffTypes: "FINDING"])
            // The two-sided check: R3 counts a memo with no application row on file 1's side missing; R4 a mismatch or a
            // memo with no application.
            upsert(ec, "darpan.audit.AuditCheck", [checkId: CHECK2, companyUserGroupId: MINE, checkCode: "memos-applied-tbt",
                    label: "Memos applied", savedRunId: run2Id, automationId: AUTO2, headlineTemplate: "Memo {tranId}"])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: CHECK2, statementId: "TBT_R3", companyUserGroupId: MINE,
                    sequenceNum: 1L, diffTypes: "MISSING_IN_FILE_1"])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: CHECK2, statementId: "TBT_R4", companyUserGroupId: MINE,
                    sequenceNum: 1L, diffTypes: "FIELD_MISMATCH,MISSING_IN_FILE_2"])
        }
        // A memo still Open or Pending is left open; any other memo with an origin, the store kept the item.
        ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: runId,
                conclusions: [
                        [key: "1", conclusion: "CONC_TBT_A", bucket: "FINDING", fix: "Re-sync the memo",
                         conditions: [[field: "status", operator: "IN", values: ["Open", "Pending"], checkLabel: "Memo is open"]]],
                        [key: "2", conclusion: "CONC_TBT_B", bucket: "FINDING", fix: "Ask the store",
                         conditions: [[field: "memoOrigin", operator: "NOT_BLANK", checkLabel: "Has an origin"]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)

        asSystem(ec) {
            // The basis: succeeded, its extract and result still on disk.
            execution("TBT_EXEC1", "AUT_STAT_SUCCESS", "2026-11-02 06:10:00", true)
            // Newer and succeeded, but its files are gone: not a basis.
            execution("TBT_EXEC2", "AUT_STAT_SUCCESS", "2026-11-03 06:10:00", false)
            // Newer still with its files, but failed: never a basis.
            execution("TBT_EXEC3", "AUT_STAT_FAILED", "2026-11-03 07:10:00", true)
            twoSidedExecution("TBT_EXEC21")
        }
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    /** Five open findings and one fixed one: R1 for CM-1, CM-2, CM-3; R2 for CM-2, CM-3 (concluded CONC_TBT_B). */
    @BeforeEach
    void reset() {
        actAs(MINE)
        asSystem(ec) {
            ec.entity.find(FINDING).condition("companyUserGroupId", MINE).deleteAll()
            finding("F-TBT1", "TBT_R1", "CM-1", "AUDFS_OPEN", "CONC_TBT_A")
            finding("F-TBT2", "TBT_R1", "CM-2", "AUDFS_OPEN", "CONC_TBT_B")
            finding("F-TBT3", "TBT_R2", "CM-2", "AUDFS_OPEN", "CONC_TBT_B")
            finding("F-TBT4", "TBT_R1", "CM-3", "AUDFS_OPEN", "CONC_TBT_B")
            finding("F-TBT5", "TBT_R2", "CM-3", "AUDFS_OPEN", "CONC_TBT_B")
            finding("F-TBT6", "TBT_R1", "CM-2", "AUDFS_FIXED", "CONC_TBT_B", "2026-09")
            // Open, but in the period before the basis window: no basis of this month may close it.
            finding("F-TBT7", "TBT_R1", "CM-2", "AUDFS_OPEN", "CONC_TBT_B", "2026-10")
            finding("F-TBT21", "TBT_R4", "CM-1", "AUDFS_OPEN", null, "2026-11", CHECK2)
            finding("F-TBT22", "TBT_R4", "CM-4", "AUDFS_OPEN", null, "2026-11", CHECK2)
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", CHECK2).condition("statementId", "TBT_R4")
                    .one().setAll([diffTypes: "FIELD_MISMATCH,MISSING_IN_FILE_2"]).update()
            // No cause starts expected on either run; run2 starts with no tree.
            ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", scopeId).useCache(false).list()
                    .each { if (it.outcome != null) { it.set("outcome", null); it.update() } }
            ec.entity.find("darpan.rule.RuleSetConclusionCondition").condition("compareScopeId", scope2Id).deleteAll()
            ec.entity.find("darpan.rule.RuleSetCompareScope").condition("compareScopeId", scope2Id).one().set("unexplainedOutcome", null).update()
            ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", scope2Id).deleteAll()
        }
        ec.message.clearAll()
    }

    @Test
    void "exclusion backtest lists the findings it would close and writes nothing"() {
        Map target = [savedRunId: runId, fileSide: "FILE_1"]
        Map merged = AuditChangeLevers.merge("EXCLUSION_FILTER", AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target),
                [fieldExpression: '$.records[*].tranId', filterValues: ["CM-2"]])
        Map before = snapshot()

        Map out = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, merged)

        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(true, out.supported, out.toString())
        assertEquals("TBT_EXEC1", out.basisExecutionId, "the latest succeeded execution that still has its extract")
        assertEquals(["F-TBT2", "F-TBT3"], out.closed, "both open findings of CM-2 this month; not the fixed one, not October's")
        assertEquals([], out.opened)
        assertEquals(4, out.unchanged)
        assertEquals(["CLOSES_ONLY", "LATEST_WINDOW_ONLY"], out.limits)
        assertEquals(before, snapshot(), "no finding, execution, ledger row, pending mark or file was written")

        Map voided = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, AuditChangeLevers.merge("EXCLUSION_FILTER",
                AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target), [fieldExpression: '$.records[*].status', filterValues: ["voided"]]))
        assertEquals(["F-TBT4", "F-TBT5"], voided.closed, "values match without case, as the extract's own filter does")
        assertEquals(before, snapshot())

        // R51: an agent exclusion never loosens (merge refuses another operator), but a revert's restored state may.
        Map widerState = (Map) AuditChangeLevers.copy(AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target))
        ((List<Map>) ((Map) widerState.filters).FILE_1).find { it.fieldExpression == '$.records[*].memoOrigin' }.filterValues = ["HOTWAX", "STORE"]
        Map wider = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, widerState)
        assertTrue("WIDENING_NOT_COMPUTED" in wider.limits, "an include that lists more lets records back in: ${wider}")

        Map other = AuditChangeBacktest.run(ec, "TBT_OTHER_TENANT", "EXCLUSION_FILTER", target, merged)
        assertEquals([supported: false, reason: "TENANT_MISMATCH", basisExecutionId: null, closed: [], opened: [], unchanged: 0, limits: [], recaused: [], recausedRecords: []], other,
                "only the session's active tenant is ever read")
    }

    @Test
    void "no landed extract reports NO_LANDED_EXTRACT"() {
        File extract = landed("TBT_EXEC1", "memos.json")
        File aside = new File(extract.parentFile, "memos.json.moved")
        assertTrue(extract.renameTo(aside))
        try {
            Map target = [savedRunId: runId, fileSide: "FILE_1"]
            Map merged = AuditChangeLevers.merge("EXCLUSION_FILTER", AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target),
                    [fieldExpression: '$.records[*].tranId', filterValues: ["CM-2"]])
            Map out = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, merged)
            assertEquals(false, out.supported)
            assertEquals("NO_LANDED_EXTRACT", out.reason, "a failed execution's files are never the basis")
            assertNull(out.basisExecutionId)
            assertEquals([], out.closed)
            assertEquals([], out.opened)
            assertEquals(0, out.unchanged)
        } finally {
            assertTrue(aside.renameTo(extract))
        }
    }

    @Test
    void "a narrowing changes only diff types or rules, which findings do not record"() {
        Map target = [auditId: "${MINE}_TBT".toString(), checkCode: "credits-open-tbt", statementCode: "R1"]
        Map byType = AuditChangeBacktest.run(ec, MINE, "STATEMENT_NARROWING", target, AuditChangeLevers.merge("STATEMENT_NARROWING",
                AuditChangeLevers.current(ec, "STATEMENT_NARROWING", target), [diffTypes: ["MISSING_IN_FILE_2"]]))
        assertEquals(false, byType.supported, "a finding does not record its diff type")
        assertEquals("DIFF_TYPE_NOT_ON_FINDINGS", byType.reason)
    }

    @Test
    void "expected causes close that cause's open findings on every check of the run, from the findings alone"() {
        asSystem(ec) {
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "TBT_CHK_TWO", companyUserGroupId: MINE, checkCode: "credits-open-tbt-two",
                    label: "Open credit memos again", savedRunId: runId])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: "TBT_CHK_TWO", statementId: "TBT_R3", companyUserGroupId: MINE,
                    sequenceNum: 2L, diffTypes: "FINDING"])
            finding("F-TBT31", "TBT_R3", "CM-9", "AUDFS_OPEN", "CONC_TBT_B", "2026-11", "TBT_CHK_TWO")
        }
        try {
            Map target = [auditId: "${MINE}_TBT".toString(), checkCode: "credits-open-tbt"]
            Map merged = AuditChangeLevers.merge("EXPECTED_CAUSES", AuditChangeLevers.current(ec, "EXPECTED_CAUSES", target),
                    [expectedCodes: ["CONC_TBT_B"]])
            Map before = snapshot()

            Map out = AuditChangeBacktest.run(ec, MINE, "EXPECTED_CAUSES", target, merged)

            assertEquals(true, out.supported, out.toString())
            assertNull(out.basisExecutionId, "the findings ledger alone")
            assertEquals(["F-TBT2", "F-TBT3", "F-TBT31", "F-TBT4", "F-TBT5", "F-TBT7"], out.closed,
                    "every open CONC_TBT_B finding of both checks on the run, any period; not the fixed one")
            assertEquals([], out.opened)
            assertEquals(1, out.unchanged, "CM-1 (CONC_TBT_A) stays")
            assertEquals(["CLOSES_ONLY"], out.limits)
            assertEquals(before, snapshot())
        } finally {
            asSystem(ec) {
                ec.entity.find(FINDING).condition("findingId", "F-TBT31").deleteAll()
                ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", "TBT_CHK_TWO").deleteAll()
                ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TBT_CHK_TWO").deleteAll()
            }
        }
    }

    @Test
    void "conclusion rows backtest reports a changed conclusion"() {
        Map target = [savedRunId: runId]
        // "Left open" is expected on the run; it now means Closed: CM-1 (Open) falls to "the store kept the item", which
        // counts, and CM-2 (Closed) becomes "left open", which no statement counts.
        asSystem(ec) { ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", scopeId).condition("conclusionEnumId", "CONC_TBT_A")
                .useCache(false).list().each { it.set("outcome", "EXPECTED"); it.update() } }
        Map merged = AuditChangeLevers.merge("CONCLUSION_ROWS", AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target),
                [rows: [[conclusionCode: "CONC_TBT_A", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Closed"]]]]])
        Map before = snapshot()

        Map out = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", target, merged)

        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(true, out.supported, out.toString())
        assertEquals("TBT_EXEC1", out.basisExecutionId)
        assertEquals(["F-TBT2", "F-TBT3"], out.closed, "CM-2's cause is now expected, so neither statement counts it; October's stays")
        assertEquals(["CM-1"], out.opened, "R2 would newly count CM-1 (R1 already has F-TBT1); the candidate keeps the saved EXPECTED, as the save does")
        assertEquals(["F-TBT1"], out.recaused, "CM-1 stays open under a new cause; CM-2's findings close, so they are not also recaused")
        assertEquals(4, out.unchanged)
        assertEquals(["LATEST_WINDOW_ONLY"], out.limits)
        assertEquals(before, snapshot())
    }

    @Test
    void "conclusion rows backtest lists the open findings whose cause changes but stay open"() {
        Map target = [savedRunId: runId]
        // No cause is expected: CM-2 (Closed) moves to CONC_TBT_A and CM-1 (Open) falls to CONC_TBT_B. Both causes count on
        // both statements, so every open finding on those records stays open under its new cause.
        Map merged = AuditChangeLevers.merge("CONCLUSION_ROWS", AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target),
                [rows: [[conclusionCode: "CONC_TBT_A", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Closed"]]]]])

        Map out = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", target, merged)

        assertEquals(true, out.supported, out.toString())
        assertEquals(["F-TBT1", "F-TBT2", "F-TBT3"], out.recaused, "CM-1 and CM-2 stay open under new causes; October's F-TBT7 is another period")
        assertEquals([], out.closed)
        assertFalse(((List) out.statements).isEmpty(), "the run's checks count toward the audit's statements")
    }

    @Test
    void "an unsupported backtest recauses nothing"() {
        assertEquals([], AuditChangeBacktest.unsupported("BRAIN_SCOPE").recaused)
        assertEquals([], AuditChangeBacktest.unsupported("BRAIN_SCOPE").recausedRecords)
    }

    @Test
    void "fix text is display only"() {
        Map target = [savedRunId: runId, conclusionCode: "CONC_TBT_A"]
        Map merged = AuditChangeLevers.merge("FIX_TEXT", AuditChangeLevers.current(ec, "FIX_TEXT", target), [fixActionTemplate: "Re-import the memo"])
        Map out = AuditChangeBacktest.run(ec, MINE, "FIX_TEXT", target, merged)
        assertEquals([supported: true, reason: "DISPLAY_ONLY", basisExecutionId: null, closed: [], opened: [], unchanged: 0, limits: [], recaused: [], recausedRecords: []], out)
    }

    @Test
    void "a two-sided exclusion opens the other side's record it leaves unmatched"() {
        Map target = [savedRunId: run2Id, fileSide: "FILE_1"]
        Map merged = AuditChangeLevers.merge("EXCLUSION_FILTER", AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target),
                [fieldExpression: '$.records[*].tranId', filterValues: ["CM-1", "CM-4"]])
        Map before = snapshot()

        Map out = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, merged)

        assertEquals(true, out.supported, out.toString())
        assertNull(out.reason)
        assertEquals("TBT_EXEC21", out.basisExecutionId)
        assertEquals(["F-TBT21", "F-TBT22"], out.closed, "R4 counts neither a dropped memo nor its application left alone")
        assertEquals(["CM-1"], out.opened, "CM-1's application is now missing on file 1's side, which R3 counts")
        assertEquals(["LATEST_WINDOW_ONLY"], out.limits)
        assertEquals(before, snapshot())

        expectOnRun2("CONC_TBT_A")
        Map undecided = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, merged)
        assertEquals(true, undecided.supported, "closings still hold")
        assertEquals("OPENED_NOT_COMPUTED", undecided.reason, "the run has an expected cause, and the new row's cause is not computed")
        assertEquals(["F-TBT21", "F-TBT22"], undecided.closed)
        assertEquals([], undecided.opened)
        assertTrue("OPENED_NOT_COMPUTED" in undecided.limits)

        // DAR-BE-198 (b): a run that marks only its Unexplained rows expected leaves the new row undecided as well.
        asSystem(ec) {
            ec.entity.find("darpan.rule.RuleSetConclusionCondition").condition("compareScopeId", scope2Id).deleteAll()
            ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", scope2Id).deleteAll()
            ec.entity.find("darpan.rule.RuleSetCompareScope").condition("compareScopeId", scope2Id).one().set("unexplainedOutcome", "EXPECTED").update()
        }
        Map byRun = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, merged)
        assertEquals("OPENED_NOT_COMPUTED", byRun.reason, byRun.toString())
        assertEquals([], byRun.opened)
    }

    @Test
    void "an undecided link never lists the finding the new missing row may keep"() {
        // R4 now also counts a memo whose application stands alone, unless its cause is the run's expected one.
        asSystem(ec) {
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", CHECK2).condition("statementId", "TBT_R4")
                    .one().setAll([diffTypes: "FIELD_MISMATCH,MISSING_IN_FILE_1"]).update()
        }
        expectOnRun2("CONC_TBT_A")
        Map target = [savedRunId: run2Id, fileSide: "FILE_1"]
        Map out = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, AuditChangeLevers.merge("EXCLUSION_FILTER",
                AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target), [fieldExpression: '$.records[*].tranId', filterValues: ["CM-1", "CM-4"]]))
        assertEquals(true, out.supported, out.toString())
        assertEquals(["F-TBT22"], out.closed, "F-TBT21 (CM-1, whose application the other side holds) may stay open under R4")
        assertEquals("OPENED_NOT_COMPUTED", out.reason)
        assertTrue("OPENED_NOT_COMPUTED" in out.limits)
        assertEquals([], out.opened, "the run's expected cause is run-wide, so R3 cannot tell whether the new row counts either")
    }

    @Test
    void "an exclusion the extract would not take is refused as the extract refuses it"() {
        Map target = [savedRunId: runId, fileSide: "FILE_1"]
        Closure<Map> backtest = { String field ->
            AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, AuditChangeLevers.merge("EXCLUSION_FILTER",
                    AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target), [fieldExpression: field, filterValues: ["CM-2"]]))
        }
        withConnector([filterParameterName: null]) {
            assertEquals("SOURCE_TAKES_NO_FILTERS", backtest('$.records[*].tranId').reason)
        }
        asSystem(ec) {
            upsert(ec, "darpan.datasource.DataSourceDefinition", [dataSourceDefinitionId: "TBT_DEF", definitionName: "memos", protocol: "GRAPHQL",
                    definitionVersion: 1L, statusId: "ACTIVE",
                    definitionJson: JsonOutput.toJson([steps: [[id: "exclusions", kind: "filter", fields: ["tranId", "memoOrigin", "batch"]]]])])
            upsert(ec, "darpan.datasource.DataSourceDefinition", [dataSourceDefinitionId: "TBT_DEF_NONE", definitionName: "memos", protocol: "GRAPHQL",
                    definitionVersion: 1L, statusId: "ACTIVE", definitionJson: JsonOutput.toJson([steps: [[id: "read", kind: "query"]]])])
        }
        withConnector([extractServiceName: "reconciliation.DataDefinedExtractionServices.extract#DataDefinedSource",
                       dataSourceDefinitionId: "TBT_DEF"]) {
            Map ok = backtest('$.records[*].tranId')
            assertEquals(true, ok.supported, ok.toString())
            assertEquals(["F-TBT2", "F-TBT3"], ok.closed)
            assertEquals("FILTER_FIELD_NOT_OFFERED", backtest('$.records[*].status').reason, "the filter step does not offer status")
            assertEquals("FIELD_NOT_IN_LANDED_RECORDS", backtest('$.records[*].batch').reason, "offered, but no landed record carries it")
            File extract = landed("TBT_EXEC1", "memos.json")
            String whole = extract.text
            extract.text = JsonOutput.toJson([metadata: [recordCount: 0], records: []])
            try {
                Map empty = backtest('$.records[*].batch')
                assertEquals(true, empty.supported, "an empty window drops nothing, which is an answer: ${empty}")
                assertEquals([], empty.closed)
                assertEquals("TBT_EXEC1", empty.basisExecutionId)
                assertTrue("LATEST_WINDOW_ONLY" in empty.limits)
            } finally {
                extract.text = whole
            }
        }
        withConnector([extractServiceName: "reconciliation.DataDefinedExtractionServices.extract#DataDefinedSource",
                       dataSourceDefinitionId: "TBT_DEF_NONE"]) {
            assertEquals("SOURCE_TAKES_NO_FILTERS", backtest('$.records[*].tranId').reason, "a definition with no filter step")
        }
    }

    @Test
    void "a truncated landed extract is a failed backtest, not a failed plan"() {
        File extract = landed("TBT_EXEC1", "memos.json")
        String whole = extract.text
        extract.text = whole.substring(0, whole.length() - 20)
        try {
            Map target = [savedRunId: runId, fileSide: "FILE_1"]
            Map out = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, AuditChangeLevers.merge("EXCLUSION_FILTER",
                    AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target), [fieldExpression: '$.records[*].tranId', filterValues: ["CM-2"]]))
            assertEquals(false, out.supported)
            assertEquals("BACKTEST_FAILED", out.reason, out.toString())
            assertNotNull(out.detail)
            assertEquals([], out.closed)
        } finally {
            extract.text = whole
        }
    }

    /**
     * DAR-BE-318 (Ruling 3b2b-11). A landed extract whose side kept in Spark holds the records its Keep set aside too; the
     * backtest reads only the kept ones, on the side the change filters and on the other side alike. With no .keep.json the
     * answer is today's, even beside a rows file.
     */
    @Test
    void "a set-aside record in a landed extract is read as not there"() {
        Map target = [savedRunId: runId, fileSide: "FILE_1"]
        Closure<Map> backtest = { ->
            AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, AuditChangeLevers.merge("EXCLUSION_FILTER",
                    AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target), [fieldExpression: '$.records[*].tranId', filterValues: ["CM-2"]]))
        }
        File memos = landed("TBT_EXEC1", "memos.json")
        Map today = backtest()
        assertEquals(["F-TBT2", "F-TBT3"], today.closed)
        try {
            KeepArtifacts.writeRows(memos, [[1L, "A:1"]].iterator())
            assertEquals(today, backtest(), "no summary: today's read, whatever lies beside the extract")

            keepSummary(memos, 1)
            Map kept = backtest()
            assertEquals(true, kept.supported, kept.toString())
            assertEquals("TBT_EXEC1", kept.basisExecutionId)
            assertEquals([], kept.closed, "CM-2 was set aside: the change drops nothing the run kept, so nothing closes")
            assertEquals(6, kept.unchanged)
        } finally {
            removeKeep(memos)
        }
        assertEquals(today, backtest(), "the artifact gone, the answer is today's again")

        // The other side: CM-1's application was set aside, so the dropped memo leaves nothing on file 2 unmatched.
        Map target2 = [savedRunId: run2Id, fileSide: "FILE_1"]
        Closure<Map> twoSided = { ->
            AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target2, AuditChangeLevers.merge("EXCLUSION_FILTER",
                    AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target2), [fieldExpression: '$.records[*].tranId', filterValues: ["CM-1", "CM-4"]]))
        }
        File applications = landed("TBT_EXEC21", "applications.json")
        Map today2 = twoSided()
        assertEquals(["CM-1"], today2.opened)
        try {
            keepSummary(applications, 1)
            KeepArtifacts.writeRows(applications, [[0L, "A:1"]].iterator())
            Map kept2 = twoSided()
            assertEquals(true, kept2.supported, kept2.toString())
            assertEquals(["F-TBT21", "F-TBT22"], kept2.closed)
            assertEquals([], kept2.opened, "CM-1's application was set aside: no record on file 2 is left unmatched")
        } finally {
            removeKeep(applications)
        }
        assertEquals(today2, twoSided())
    }

    // ------------------------------------------------------------------ DAR-OPS-029 S30a: no hollow green (QA refutation)

    private Map conclusionChange() {
        asSystem(ec) { ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", scopeId).condition("conclusionEnumId", "CONC_TBT_A")
                .useCache(false).list().each { it.set("outcome", "EXPECTED"); it.update() } }
        return AuditChangeLevers.merge("CONCLUSION_ROWS", AuditChangeLevers.current(ec, "CONCLUSION_ROWS", [savedRunId: runId]),
                [rows: [[conclusionCode: "CONC_TBT_A", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Closed"]]]]])
    }

    private Map exclusionOfCm2() {
        Map target = [savedRunId: runId, fileSide: "FILE_1"]
        return AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, AuditChangeLevers.merge("EXCLUSION_FILTER",
                AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target), [fieldExpression: '$.records[*].tranId', filterValues: ["CM-2"]]))
    }

    /** OC-A: a result document cut off before its differences end is no answer; it used to read as closing nothing. */
    @Test
    void "a cut-off result document is refused, never read as closing nothing"() {
        Map merged = conclusionChange()
        File result = landed("TBT_EXEC1", "TBT_EXEC1-result.json")
        String whole = result.text
        result.text = whole.substring(0, whole.lastIndexOf("]"))
        try {
            Map out = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", [savedRunId: runId], merged)
            assertEquals(false, out.supported, out.toString())
            assertEquals("RESULT_INCOMPLETE", out.reason)
            assertTrue((out.detail as String).contains("cut off"), out.toString())
            assertEquals([], out.closed)
        } finally {
            result.text = whole
        }
    }

    /** OC-B: a Spark Keep's summary that set records aside, with its rows file gone, cannot tell kept from set aside. */
    @Test
    void "a Keep summary whose rows file is gone is refused, never read as everything kept"() {
        File memos = landed("TBT_EXEC1", "memos.json")
        try {
            keepSummary(memos, 1)
            Map out = exclusionOfCm2()
            assertEquals(false, out.supported, out.toString())
            assertEquals("KEEP_ROWS_LOST", out.reason)
            assertEquals([], out.closed, "it used to close F-TBT2 and F-TBT3 with confidence")
        } finally {
            removeKeep(memos)
        }
    }

    /** OC-C: an execution with no completed or started date has no time to conclude at; it is no basis (asOf was now). */
    @Test
    void "a succeeded execution with neither a completed nor a started date is no basis"() {
        asSystem(ec) { ec.entity.find(EXECUTION).condition("automationExecutionId", "TBT_EXEC1").one().setAll([completedDate: null, startedDate: null]).update() }
        try {
            Map out = exclusionOfCm2()
            assertEquals(false, out.supported, out.toString())
            assertEquals("NO_LANDED_EXTRACT", out.reason)
        } finally {
            asSystem(ec) { ec.entity.find(EXECUTION).condition("automationExecutionId", "TBT_EXEC1").one()
                    .set("completedDate", Timestamp.valueOf("2026-11-02 06:10:00")).update() }
        }
    }

    /** OC-D: an open finding of another period does not hide a record the change newly reports in the basis period. */
    @Test
    void "a record whose open finding is another period's is still opened in the basis period"() {
        Map merged = conclusionChange()
        asSystem(ec) { finding("F-TBT-OCT", "TBT_R2", "CM-1", "AUDFS_OPEN", "CONC_TBT_A", "2026-10") }
        Map out = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", [savedRunId: runId], merged)
        assertEquals(true, out.supported, out.toString())
        assertEquals(["CM-1"], out.opened, "October's open R2 finding is another period's; November's would be new")
    }

    /**
     * S99-215: the basis window's days are read in the automation's zone. An IST tenant's November 1 runs
     * 2026-10-31T18:30Z to 2026-11-01T18:30Z: in IST that is one November day, inside the month-2026-11 findings' period,
     * so they close as in the UTC test above. Read in UTC it would start on October 31 and close nothing.
     */
    @Test
    void "a non-UTC tenant's basis window is read in its own zone at the month boundary"() {
        def automation = asSystem(ec) { ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", AUTO).useCache(false).one() }
        def execution = asSystem(ec) { ec.entity.find(EXECUTION).condition("automationExecutionId", "TBT_EXEC1").useCache(false).one() }
        String zoneBefore = automation.windowTimeZone
        Timestamp startBefore = execution.windowStartDate as Timestamp, endBefore = execution.windowEndDate as Timestamp
        try {
            asSystem(ec) {
                automation.set("windowTimeZone", "Asia/Kolkata"); automation.update()
                execution.set("windowStartDate", Timestamp.from(java.time.Instant.parse("2026-10-31T18:30:00Z")))
                execution.set("windowEndDate", Timestamp.from(java.time.Instant.parse("2026-11-01T18:30:00Z")))
                execution.update()
            }
            Map target = [savedRunId: runId, fileSide: "FILE_1"]
            Map merged = AuditChangeLevers.merge("EXCLUSION_FILTER", AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target),
                    [fieldExpression: '$.records[*].tranId', filterValues: ["CM-2"]])

            Map out = AuditChangeBacktest.run(ec, MINE, "EXCLUSION_FILTER", target, merged)

            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertEquals("TBT_EXEC1", out.basisExecutionId, out.toString())
            assertEquals(["F-TBT2", "F-TBT3"], out.closed, "IST's November 1 is a November day; October's F-TBT7 stays open")
        } finally {
            asSystem(ec) {
                automation.set("windowTimeZone", zoneBefore); automation.update()
                execution.set("windowStartDate", startBefore); execution.set("windowEndDate", endBefore); execution.update()
            }
        }
    }

    // ------------------------------------------------------------------ DAR-OPS-034 A1b: a run in no audit

    private static final List<Map> ORDERS = [[tranId: "O-1", status: "Held", totalPrice: 0.00], [tranId: "O-2", status: "Held", totalPrice: 0.00],
                                             [tranId: "O-3", status: "Held", totalPrice: 121.90], [tranId: "O-4", status: "Held", totalPrice: 174.28]].asImmutable()

    /** A run with a tree (10 hides Voided, 20 Open, 30 Closed), no audit check, and 4 rows no node takes: all Unexplained. */
    private void noAuditRun(boolean withHide = true) {
        if (run3Id == null) setupNoAuditRun()
        List<Map> nodes = [
                [key: "1", conclusion: "CONC_TBT_B", bucket: "FINDING", outcome: withHide ? "HIDE" : null,
                 conditions: [[field: "status", operator: "IN", values: ["Voided"], checkLabel: "Is voided"]]],
                [key: "2", conclusion: "CONC_TBT_A", bucket: "FINDING", conditions: [[field: "status", operator: "IN", values: ["Open"], checkLabel: "Is open"]]],
                [key: "3", conclusion: "CONC_TBT_C", bucket: "FINDING", conditions: [[field: "status", operator: "IN", values: ["Closed"], checkLabel: "Is closed"]]]]
        ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: run3Id, conclusions: nodes]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
    }

    private void setupNoAuditRun() {
        asSystem(ec) {
            ["CONC_TBT_C": "Order closed", "CONC_TBT_D": "Free order"].each { String id, String label ->
                upsert(ec, "moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
        }
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Orders in no audit", scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TBT_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        run3Id = run.savedRun.savedRunId as String
        String scope3Id = run.savedRun.compareScopeId as String
        asSystem(ec) {
            upsert(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: "TBT_AUTO3", automationName: "orders in no audit",
                    companyUserGroupId: MINE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: run3Id, savedRunType: "ruleset",
                    ruleSetId: run3Id, compareScopeId: scope3Id, isActive: "N", relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    windowTimeZone: "UTC", scheduleExpr: "0 0 6 * * ?"])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: "TBT_AUTO3", fileSide: "FILE_1",
                    companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                    safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"TBT_Q"}}'])
            String dir = "${RUNS}/TBT_EXEC31/20261102-060000000"
            upsert(ec, EXECUTION, [automationExecutionId: "TBT_EXEC31", automationId: "TBT_AUTO3", companyUserGroupId: MINE,
                    statusEnumId: "AUT_STAT_SUCCESS", completedDate: Timestamp.valueOf("2026-11-02 06:10:00"),
                    createdDate: Timestamp.valueOf("2026-11-02 06:10:00"), windowStartDate: Timestamp.valueOf("2026-11-01 00:00:00"),
                    windowEndDate: Timestamp.valueOf("2026-11-02 00:00:00"), file1Name: "orders.json", file1DataManagerPath: "${dir}/orders.json".toString(),
                    file1RecordCount: ORDERS.size() as Long, resultFileName: "TBT_EXEC31-result.json", resultDataManagerPath: "${dir}/TBT_EXEC31-result.json".toString()])
            DataManagerSupport.resolveDataManagerFile(ec, "${dir}/orders.json", true).text = JsonOutput.toJson([metadata: [recordCount: ORDERS.size()], records: ORDERS])
            List<String> rows = ORDERS.collect { Map r ->
                JsonOutput.toJson([diffType: "FINDING", primaryId: r.tranId, data: r, conclusion: [code: "UNEXPLAINED"]])
            }
            DataManagerSupport.resolveDataManagerFile(ec, "${dir}/TBT_EXEC31-result.json", true).text =
                    '{\n"metadata":{"file1Label":"NetSuite"},\n"summary":{"totalDifferences":4},\n"differences":[\n' + rows.join(",\n") + "]\n}\n"
        }
    }

    private Map noAuditBacktest(List<Map> rows, boolean withHide = true) {
        noAuditRun(withHide)
        Map target = [savedRunId: run3Id]
        return AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", target, AuditChangeLevers.merge("CONCLUSION_ROWS",
                AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target), [rows: rows]))
    }

    private static final Map FREE = [conclusionCode: "CONC_TBT_D", conditions: [[fieldExpression: "totalPrice", operator: "LT", checkValue: "0.01"]]]

    @Test
    void "a run in no audit reports the records whose cause changes"() {
        Map before = snapshot()
        Map out = noAuditBacktest([FREE])
        assertEquals(true, out.supported, out.toString())
        assertEquals("TBT_EXEC31", out.basisExecutionId)
        assertEquals(["O-1", "O-2"], out.recausedRecords, "the two zero-price orders leave Unexplained for the new node at 40; the paid ones stay")
        assertEquals([], out.closed)
        assertEquals([], out.opened)
        assertEquals([], out.recaused)
        assertEquals([], out.statements, "a run in no audit names no statement, so the loop policy counts its records")
        assertEquals(before, snapshot())
    }

    @Test
    void "a node ahead of a hide node stays unsupported"() {
        noAuditRun()
        Map target = [savedRunId: run3Id]
        Map state = (Map) AuditChangeLevers.copy(AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target))
        Map merged = AuditChangeLevers.merge("CONCLUSION_ROWS", state, [rows: [FREE]])
        List<Map> nodes = (List<Map>) merged.conclusions
        nodes.add(0, nodes.remove(nodes.size() - 1))
        Map out = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", target, merged)
        assertEquals(false, out.supported, out.toString())
        assertEquals("HIDDEN_ROWS", out.reason)
        assertEquals([], out.recausedRecords)
    }

    @Test
    void "childUnderHideNodeStaysUnsupported"() {
        Map out = noAuditBacktest([FREE + [parentConclusionCode: "CONC_TBT_B"]])
        assertEquals(false, out.supported, out.toString())
        assertEquals("HIDDEN_ROWS", out.reason, "a child fires on a fact its hidden parent holds, on rows the backtest cannot see")
    }

    @Test
    void "addedHideNodeAfterLastHideStaysUnsupported"() {
        Map out = noAuditBacktest([FREE])
        assertEquals(true, out.supported, out.toString())
        // The same new node, now hiding what it concludes.
        Map target = [savedRunId: run3Id]
        Map merged = AuditChangeLevers.merge("CONCLUSION_ROWS", AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target), [rows: [FREE]])
        ((List<Map>) merged.conclusions).last().outcome = "HIDE"
        Map hidden = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", target, merged)
        assertEquals(false, hidden.supported, hidden.toString())
        assertEquals("HIDDEN_ROWS", hidden.reason)
    }

    @Test
    void "treeWithNoHideNodeIsSupported"() {
        Map out = noAuditBacktest([FREE], false)
        assertEquals(true, out.supported, out.toString())
        assertEquals(["O-1", "O-2"], out.recausedRecords)
    }

    /**
     * DAR-OPS-034 (A6): with borrowing on, the backtest's two passes take a linked record's cause as the run does. O-1 and O-2
     * (zero price, no node takes them) link through the ID index to HotWax orders whose open findings carry CONC_TBT_D.
     */
    @Test
    void backtestSeesBorrows() {
        noAuditRun(false)
        borrowing {
            // (a) The saved tree leaves O-1 and O-2 at ROOT; its pass concludes them with the linked records' cause.
            String scope3Id = asSystem(ec) {
                ec.entity.find("darpan.rule.RuleSetCompareScope").condition("ruleSetId", run3Id).useCache(false).list().find().compareScopeId as String
            }
            Map<String, String> codes = [:]
            RunConclusionSupport.concludeEach([diffFile: landed("TBT_EXEC31", "TBT_EXEC31-result.json"), file1Label: "NetSuite", singleSided: true,
                    rules: RunConclusionStep.scopeRules(ec, scope3Id),
                    file1: [extractFile: landed("TBT_EXEC31", "orders.json"), keyFields: ["tranId"], evidence: [:]]]) { Map row, Map c ->
                codes.put(row.primaryId as String, c.code as String)
            }
            assertEquals(["O-1": "CONC_TBT_D", "O-2": "CONC_TBT_D", "O-3": "UNEXPLAINED", "O-4": "UNEXPLAINED"], codes)

            // (b) A node with the same code that takes those rows changes no answer.
            Map same = noAuditBacktest([FREE], false)
            assertEquals(true, same.supported, same.toString())
            assertEquals([], same.recausedRecords, "the node concludes what the borrow already did")
            assertEquals([AuditChangeBacktest.LATEST_WINDOW_ONLY, AuditChangeBacktest.TODAYS_FINDINGS], same.limits)
            // DAR-OPS-034 (A8): the saved pass borrowed both; the candidate's node concludes them, so none borrows now.
            assertEquals([CONC_TBT_D: 2], same.borrowsBefore)
            assertEquals([:], same.borrowsAfter)
            assertEquals(2, same.treeRowsAfter.CONC_TBT_D, same.treeRowsAfter.toString())
            assertNull(same.borrowedSides, "the borrowed rows' evidence is the fold's ask only, never a plan's")
            // Fix round 2 (the fold's UNUSED_VALUE check): asked for, each borrowed row's evidence as the tree read it.
            Map target3 = [savedRunId: run3Id]
            Map merged3 = AuditChangeLevers.merge("CONCLUSION_ROWS", AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target3), [rows: [FREE]])
            Map sides = AuditChangeBacktest.run(ec, MINE, "CONCLUSION_ROWS", target3, merged3 + [borrowedSides: true])
            assertEquals(["O-1", "O-2"], ((List<Map>) sides.borrowedSides.CONC_TBT_D).collect { it.FILE_1.record.tranId }.sort())

            // (c) A node with another code moves both.
            Map other = noAuditBacktest([[conclusionCode: "CONC_TBT_E", conditions: FREE.conditions]], false)
            assertEquals(true, other.supported, other.toString())
            assertEquals(["O-1", "O-2"], other.recausedRecords)
            assertEquals([CONC_TBT_D: 2], other.borrowsBefore)
            assertEquals([:], other.borrowsAfter)
        }
        // Off again: the same node moves both rows out of Unexplained, and the result names no today's-findings limit.
        Map off = noAuditBacktest([FREE], false)
        assertEquals(["O-1", "O-2"], off.recausedRecords)
        assertEquals([AuditChangeBacktest.LATEST_WINDOW_ONLY], off.limits)
        assertEquals([:], off.borrowsBefore)
    }

    /**
     * DAR-OPS-034 (A8, fix round 3 item 3): the fold's own backtest call (TreeFold.backtestOf, through the real
     * AuditChangePlanner.backtest) passes borrowedSides through to the result the gate reads. A node of CONC_TBT_D taking the
     * zero-price orders the run borrowed it for applies; without that evidence its LT 0.01 is shown to be needed by no row.
     */
    @Test
    void foldThroughPlannerSeesBorrowedRows() {
        noAuditRun(false)
        AuditChangePlanner.resetForTests()
        borrowing {
            Map target = [savedRunId: run3Id]
            List<Map> before = (List<Map>) RunConclusionAuthoringSupport.get(ec, run3Id).conclusions
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            List<Map> after = before + [[key: "new", parent: null, conclusion: "CONC_TBT_D", bucket: "FINDING",
                    conditions: [[subject: "FILE_1", presence: "KEPT", keyScope: "FULL", quantifier: "ALL", field: "totalPrice",
                                  operator: "LT", values: ["0.01"], checkLabel: "totalPrice LT 0.01"]]]]
            Map backtest = TreeFold.backtestOf(ec, MINE, target, before, after)
            assertEquals(true, backtest.supported, backtest.toString())
            assertEquals(["O-1", "O-2"], ((List<Map>) backtest.borrowedSides.CONC_TBT_D).collect { it.FILE_1.record.tranId }.sort())
            Map facts = [savedRunId: run3Id, code: "CONC_TBT_D", before: before, after: after, knownFixes: [], backtest: backtest]
            TreeFoldGate.Refusal r = TreeFoldGate.broken(facts)
            assertNull(r, r?.toString())
            assertEquals("UNUSED_VALUE", TreeFoldGate.broken(facts + [backtest: backtest.findAll { it.key != "borrowedSides" }])?.code)
        }
    }

    /** Borrowing on for MINE, with O-1 and O-2 linked to HotWax orders whose open findings (another check's) carry CONC_TBT_D. */
    private void borrowing(Closure work) {
        asSystem(ec) {
            upsert(ec, "moqui.basic.Enumeration", [enumId: "CONC_TBT_E", enumTypeId: "DarpanConclusion", enumCode: "CONC_TBT_E",
                    description: "Zero total"])
            ["O-1": "HW-1", "O-2": "HW-2"].each { String order, String hotwax ->
                upsert(ec, "darpan.idindex.RecordIdIndex", [rowKey: "TBT_IDX_${order}".toString(), companyUserGroupId: MINE, idNorm: order,
                        idRaw: order, systemCode: "OMS", systemEnumId: "OMS_GQL", connectionId: "TBT_HW", recordKind: "order",
                        recordKey: hotwax, fieldPath: "externalId", role: "REF", lastSeenAt: Timestamp.valueOf("2026-11-02 00:00:00")])
                // Another check's finding (run2's), so it is not the borrowing run's own.
                finding("F-TBT-${hotwax}".toString(), "TBT_R3", hotwax, "AUDFS_OPEN", "CONC_TBT_D", "2026-11", CHECK2)
                // The finding names the HotWax order it is on, as the index holds it (same system, same connection).
                upsert(ec, "darpan.audit.AuditFindingRecord", [findingId: "F-TBT-${hotwax}".toString(), recordSeqId: "01",
                        companyUserGroupId: MINE, systemEnumId: "OMS", recordType: "order", recordId: hotwax, sourceConfigId: "TBT_HW"])
            }
        }
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(KnownCauseReader.ENABLED): [settingValue: "true"], (KnownCauseReader.TENANTS): [settingValue: MINE]] as Map<String, Map> }
        try {
            work.call()
        } finally {
            DarpanSettings.resetForTests()
            asSystem(ec) {
                ec.entity.find("darpan.idindex.RecordIdIndex").condition("connectionId", "TBT_HW").deleteAll()
                ec.entity.find("darpan.audit.AuditFindingRecord").condition("sourceConfigId", "TBT_HW").deleteAll()
            }
        }
    }

    /**
     * DAR-OPS-034 (A8, fix round 1 item 3): a fold's prediction (treeRowsAfter) counts as the next run's check does: one run's
     * rows, not every automation's summed. Run 3 gains a second automation whose latest window is the same four orders; the
     * prediction is still the 2 zero-price orders, which is what concludeRun's counts (minus borrowed) show for one result.
     */
    @Test
    void predictionAndNextRunCountMatchOnSameData() {
        noAuditRun(false)
        String scope3Id = asSystem(ec) {
            ec.entity.find("darpan.rule.RuleSetCompareScope").condition("ruleSetId", run3Id).useCache(false).list().find().compareScopeId as String
        }
        String dir = "${RUNS}/TBT_EXEC32/20261102-060000000"
        asSystem(ec) {
            upsert(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: "TBT_AUTO3B", automationName: "orders in no audit, again",
                    companyUserGroupId: MINE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: run3Id, savedRunType: "ruleset",
                    ruleSetId: run3Id, compareScopeId: scope3Id, isActive: "N", relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    windowTimeZone: "UTC", scheduleExpr: "0 0 7 * * ?"])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: "TBT_AUTO3B", fileSide: "FILE_1",
                    companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                    safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"TBT_Q"}}'])
            upsert(ec, EXECUTION, [automationExecutionId: "TBT_EXEC32", automationId: "TBT_AUTO3B", companyUserGroupId: MINE,
                    statusEnumId: "AUT_STAT_SUCCESS", completedDate: Timestamp.valueOf("2026-11-02 07:10:00"),
                    createdDate: Timestamp.valueOf("2026-11-02 07:10:00"), windowStartDate: Timestamp.valueOf("2026-11-01 00:00:00"),
                    windowEndDate: Timestamp.valueOf("2026-11-02 00:00:00"), file1Name: "orders.json", file1DataManagerPath: "${dir}/orders.json".toString(),
                    file1RecordCount: 4L, resultFileName: "TBT_EXEC32-result.json", resultDataManagerPath: "${dir}/TBT_EXEC32-result.json".toString()])
            DataManagerSupport.resolveDataManagerFile(ec, "${dir}/orders.json", true).text = landed("TBT_EXEC31", "orders.json").text
            DataManagerSupport.resolveDataManagerFile(ec, "${dir}/TBT_EXEC32-result.json", true).text = landed("TBT_EXEC31", "TBT_EXEC31-result.json").text
        }
        try {
            Map out = noAuditBacktest([FREE], false)
            assertEquals(true, out.supported, out.toString())
            assertEquals(["TBT_EXEC31", "TBT_EXEC32"], (out.basisExecutionId as String).split(",").toList().sort(), "both automations are bases")
            int predicted = out.treeRowsAfter.CONC_TBT_D as int

            // The next run: the candidate saved, one result concluded as a run concludes it.
            Map target = [savedRunId: run3Id]
            Map merged = AuditChangeLevers.merge("CONCLUSION_ROWS", AuditChangeLevers.current(ec, "CONCLUSION_ROWS", target), [rows: [FREE]])
            ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: run3Id,
                    conclusions: merged.conclusions]).call()
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            File copy = File.createTempFile("tbt-next-run", ".json")
            copy.text = landed("TBT_EXEC31", "TBT_EXEC31-result.json").text
            Map next = RunConclusionSupport.concludeRun([diffFile: copy, file1Label: "NetSuite", singleSided: true,
                    rules: RunConclusionStep.scopeRules(ec, scope3Id), knownCauses: null,
                    file1: [extractFile: landed("TBT_EXEC31", "orders.json"), keyFields: ["tranId"], evidence: [:]]])
            copy.delete()
            int nextRunRows = ((next.counts?.CONC_TBT_D ?: 0) as int) - ((next.borrowCounts?.CONC_TBT_D ?: 0) as int)
            assertEquals(2, nextRunRows)
            assertEquals(nextRunRows, predicted, "one run's rows, not the two automations' summed (4)")
        } finally {
            asSystem(ec) {
                ec.entity.find(EXECUTION).condition("automationExecutionId", "TBT_EXEC32").deleteAll()
                ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource").condition("automationId", "TBT_AUTO3B").deleteAll()
                ec.entity.find("darpan.reconciliation.ReconciliationAutomation").condition("automationId", "TBT_AUTO3B").deleteAll()
            }
        }
    }

    @Test
    void "an edited hide node stays unsupported"() {
        Map out = noAuditBacktest([[conclusionCode: "CONC_TBT_B", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Voided,Held"]]]])
        assertEquals(false, out.supported, out.toString())
        assertEquals("HIDDEN_ROWS", out.reason)
    }

    // ------------------------------------------------------------------ fixtures

    /** The summary a Spark Keep leaves beside extract, with setAside records set aside by one tenant rule. */
    private static void keepSummary(File extract, int setAside) {
        KeepArtifacts.writeSummary(extract, [sourceFileName: extract.name,
                rules: [[id: "A:1", sequenceNum: 1, label: "tranId", source: "TENANT"]],
                configuredExclusions: [[sequenceNum: 1, fieldExpression: "tranId", operator: "EXCLUDE_IN", values: ["X"],
                                        excludedCount: setAside, fieldAbsentCount: 0]],
                builtIn: [], setAsideCount: setAside])
    }

    private static void removeKeep(File extract) {
        KeepArtifacts.keepFile(extract).delete()
        KeepArtifacts.rowsFile(extract).delete()
    }

    private void execution(String id, String status, String completed, boolean withFiles) {
        String dir = "${RUNS}/${id}/20261102-060000000"
        String extractPath = "${dir}/memos.json"
        String resultPath = "${dir}/${id}-result.json"
        upsert(ec, EXECUTION, [automationExecutionId: id, automationId: AUTO, companyUserGroupId: MINE, statusEnumId: status,
                completedDate: Timestamp.valueOf(completed), createdDate: Timestamp.valueOf(completed),
                windowStartDate: Timestamp.valueOf("2026-11-01 00:00:00"), windowEndDate: Timestamp.valueOf("2026-11-02 00:00:00"),
                file1Name: "memos.json", file1DataManagerPath: extractPath, file1RecordCount: RECORDS.size() as Long,
                resultFileName: "${id}-result.json".toString(), resultDataManagerPath: resultPath])
        File extract = DataManagerSupport.resolveDataManagerFile(ec, extractPath, true)
        File result = DataManagerSupport.resolveDataManagerFile(ec, resultPath, true)
        if (!withFiles) {
            extract.delete(); result.delete()
            return
        }
        extract.text = JsonOutput.toJson([metadata: [recordCount: RECORDS.size()], records: RECORDS])
        // As the conclude pass left it: one row per line, each already concluded under the saved tree.
        Map<String, String> concluded = ["CM-1": "CONC_TBT_A", "CM-2": "CONC_TBT_B", "CM-3": "CONC_TBT_B"]
        List<String> rows = RECORDS.collect { Map r ->
            JsonOutput.toJson([diffType: "FINDING", primaryId: r.tranId, data: r, conclusion: [code: concluded[r.tranId as String]]])
        }
        result.text = '{\n"metadata":{"file1Label":"NetSuite"},\n"summary":{"totalDifferences":3},\n"differences":[\n' +
                rows.join(",\n") + "]\n}\n"
    }

    private File landed(String executionId, String name) {
        return DataManagerSupport.resolveDataManagerFile(ec, "${RUNS}/${executionId}/20261102-060000000/${name}".toString(), false)
    }

    private void twoSidedExecution(String id) {
        String dir = "${RUNS}/${id}/20261102-060000000"
        upsert(ec, EXECUTION, [automationExecutionId: id, automationId: AUTO2, companyUserGroupId: MINE, statusEnumId: "AUT_STAT_SUCCESS",
                completedDate: Timestamp.valueOf("2026-11-02 06:10:00"), createdDate: Timestamp.valueOf("2026-11-02 06:10:00"),
                windowStartDate: Timestamp.valueOf("2026-11-01 00:00:00"), windowEndDate: Timestamp.valueOf("2026-11-02 00:00:00"),
                file1Name: "memos.json", file1DataManagerPath: "${dir}/memos.json".toString(),
                file2Name: "applications.json", file2DataManagerPath: "${dir}/applications.json".toString(),
                resultFileName: "${id}-result.json".toString(), resultDataManagerPath: "${dir}/${id}-result.json".toString()])
        DataManagerSupport.resolveDataManagerFile(ec, "${dir}/memos.json", true).text = JsonOutput.toJson([records: MEMOS])
        DataManagerSupport.resolveDataManagerFile(ec, "${dir}/applications.json", true).text = JsonOutput.toJson([records: APPLICATIONS])
        String row = JsonOutput.toJson([diffType: "MISSING_IN_FILE_2", primaryId: "CM-4", data: MEMOS[2]])
        DataManagerSupport.resolveDataManagerFile(ec, "${dir}/${id}-result.json", true).text =
                '{\n"metadata":{"file1Label":"Memos","file2Label":"Applications"},\n"summary":{"totalDifferences":1},\n"differences":[\n' + row + "]\n}\n"
    }

    /** The run's NETSUITE_SUITEQL connector with these fields for the closure, then as it was. */
    private void withConnector(Map fields, Closure work) {
        Map was = asSystem(ec) {
            def row = ec.entity.find(CONNECTOR).condition("systemEnumId", "NETSUITE_SUITEQL").one()
            Map before = fields.keySet().collectEntries { [(it): row.get(it)] }
            row.setAll(fields).update()
            before
        }
        try {
            work.call()
        } finally {
            asSystem(ec) { ec.entity.find(CONNECTOR).condition("systemEnumId", "NETSUITE_SUITEQL").one().setAll(was).update() }
        }
    }

    private void finding(String id, String statementId, String recordKey, String state, String conclusion, String period = "2026-11",
                         String checkId = CHECK) {
        upsert(ec, FINDING, [findingId: id, companyUserGroupId: MINE, statementId: statementId, checkId: checkId, recordKey: recordKey,
                period: period, stateEnumId: state, headline: "Memo ${recordKey} is open".toString(),
                firstFoundDate: Date.valueOf("2026-11-01"), lastSeenDate: Date.valueOf("2026-11-02"), timesSeen: 1L,
                conclusionEnumId: conclusion])
    }

    /** Run2 gets a one-rule tree whose cause is EXPECTED (reset() removes it). */
    private void expectOnRun2(String code) {
        ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: run2Id,
                conclusions: [[key: "1", conclusion: code, outcome: "EXPECTED",
                               conditions: [[field: "status", operator: "IN", values: ["Open"], checkLabel: "Memo is open"]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
    }

    /** Every row and file the backtest must leave alone. */
    private Map snapshot() {
        Map rows = asSystem(ec) {
            [findings  : ec.entity.find(FINDING).condition("companyUserGroupId", MINE).orderBy("findingId").useCache(false).list()
                    .collect { [it.findingId, it.stateEnumId, it.lastSeenDate, it.timesSeen, it.closedStamp, it.conclusionEnumId] },
             executions: ec.entity.find(EXECUTION).orderBy("automationExecutionId").useCache(false).list()
                    .collect { [it.automationExecutionId, it.statusEnumId, it.lastUpdatedDate] },
             ledger    : ["darpan.audit.AuditCheckRun", "darpan.audit.AuditFindingEvent", "darpan.audit.AuditFindingRecord",
                          "darpan.audit.AuditFindingCondition", "darpan.config.TenantConfigPending", "darpan.config.TenantConfigVersion",
                          "darpan.reconciliation.ReconciliationRunStep", "darpan.reconciliation.ReconciliationRunResult",
                          "darpan.rule.RuleSetConclusionRule", "darpan.rule.RuleSetCompareSourceFilter"]
                    .collectEntries { [(it): ec.entity.find(it).count()] }]
        }
        File root = DataManagerSupport.resolveDirectoryFile(ec, DataManagerSupport.resolveDataManagerLocation(ec), false)
        List<String> files = []
        root?.eachFileRecurse { File f -> if (f.isFile()) files << "${root.toPath().relativize(f.toPath())}:${f.length()}:${f.lastModified()}".toString() }
        return rows + [files: files.sort()]
    }

    private void actAs(String tenant) {
        assertTrue(ec.user.internalLoginUser(USERNAME), "could not log in")
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, tenant)
        TenantAccessSupport.syncUserContext(ec)
        ec.message.clearAll()
    }
}
