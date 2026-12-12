package darpan.agent.pipeline

import darpan.agent.AgentCallMarker
import darpan.config.DarpanSettings
import darpan.facade.auth.CliAuthSupport
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.conclusion.RunConclusionAuthoringSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.*
import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert

/**
 * DAR-BE-159. An agent's draft proposal becomes a live change only through the existing saves, only when a person applies
 * it, only while the plan still matches the config (planHash), and with a config version kept before and after. Plan
 * checks the change with the real save validators and rolls it back. Tenants and rows are synthetic.
 */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditChangeApplySmokeTests {

    private static final String FACADE = "facade.AgentChangeFacadeServices"
    private static final String PROPOSAL = "darpan.agent.AuditChangeProposal"
    private static final String VERSION = "darpan.config.TenantConfigVersion"
    private static final String PENDING = "darpan.config.TenantConfigPending"
    private static final String FILTER = "darpan.rule.RuleSetCompareSourceFilter"
    private static final String AUTO_FILTER = "darpan.reconciliation.ReconciliationAutomationSourceFilter"
    private static final String MINE = "KREWE"
    private static final String OTHER = "TAC_OTHER"
    private static final String USER = "TEST_CUSTOMER_USER"
    private static final String USERNAME = "test.customer"
    private static final String CONV = "TAC_CONV"
    private static final String AUTO = "TAC_AUTO"
    private static final String AUTO2 = "TAC_AUTO2"
    private static final List<String> LOOP_KEYS = [LoopApplyPolicy.ENABLED, LoopApplyPolicy.TENANTS, LoopApplyPolicy.DAILY_CAP,
            LoopApplyPolicy.KINDS, LoopApplyPolicy.MAX_RECAUSED]
    private static final String NEW_FIELD = '$.records[*].tranId'
    private static final Timestamp FROM = Timestamp.valueOf("2026-04-21 00:00:00")

    private ExecutionContext ec
    private String runId
    private String scopeId
    private String run2Id
    private String scope2Id

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "agent-change-apply")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml", "component://darpan/data/MappingSeedData.xml",
                "component://darpan/data/SystemMessageRemoteSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            upsert(ec, "moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
            upsert(ec, "moqui.security.UserGroupMember", [userGroupId: OTHER, userId: USER, fromDate: FROM])
            upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: OTHER, userId: USER,
                    permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, fromDate: FROM])
            upsert(ec, "moqui.security.UserGroup", [userGroupId: TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID,
                    description: "Can view tenant-scoped Darpan data", groupTypeEnumId: "UgtDarpanPermission"])
            upsert(ec, "moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            ["CONC_TAC_A": "Memo left open", "CONC_TAC_B": "Store kept the item", "CONC_TAC_C": "Memo voided"].each { String id, String label ->
                upsert(ec, "moqui.basic.Enumeration", [enumId: id, enumTypeId: "DarpanConclusion", enumCode: id, description: label])
            }
            // R25: no description, as many real NetSuite connections have; every config version must still be kept.
            upsert(ec, "darpan.reconciliation.NsAuthConfig", [nsAuthConfigId: "TAC_AUTH", companyUserGroupId: MINE, authType: "NONE", isActive: "Y"])
            ["TAC_Q": "open credit memos", "TAC_Q2": "credit memo applications"].each { String q, String label ->
                upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQuery", [nsSuiteQlSourceQueryId: q, nsAuthConfigId: "TAC_AUTH",
                        recordType: "CustCred", companyUserGroupId: MINE, isActive: "Y", description: label])
                [["tranId", "tranid"], ["memoOrigin", "memoorigin"], ["status", "status"]].eachWithIndex { List f, int i ->
                    upsert(ec, "darpan.reconciliation.NsSuiteQlSourceQueryField", [nsSuiteQlSourceQueryId: q, recordFieldName: f[0],
                            sourceColumn: f[1], sequenceNum: (i + 1) as Long])
                }
            }
        }
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Open credit memos", scopeMode: "EVALUATE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TAC_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        runId = run.savedRun.savedRunId as String
        scopeId = run.savedRun.compareScopeId as String
        Map run2 = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters([
                runName: "Memos against applications", scopeMode: "COMPARE",
                file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TAC_Q",
                file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId',
                file2SystemEnumId: "NETSUITE_SUITEQL", file2SourceTypeEnumId: "AUT_SRC_API", file2SourceConfigId: "TAC_Q2",
                file2SourceConfigType: "NETSUITE_SUITEQL", file2PrimaryIdExpression: '$.records[*].tranId', rules: []]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        run2Id = run2.savedRun.savedRunId as String
        scope2Id = run2.savedRun.compareScopeId as String
        asSystem(ec) {
            upsert(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: AUTO, automationName: "credit memos",
                    companyUserGroupId: MINE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: runId, savedRunType: "ruleset",
                    ruleSetId: runId, compareScopeId: scopeId, isActive: "N", relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    windowTimeZone: "UTC", scheduleExpr: "0 0 6 * * ?"])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTO, fileSide: "FILE_1",
                    companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                    safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"TAC_Q"}}'])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomation", [automationId: AUTO2, automationName: "memos against applications",
                    companyUserGroupId: MINE, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: run2Id, savedRunType: "ruleset",
                    ruleSetId: run2Id, compareScopeId: scope2Id, isActive: "N", relativeWindowTypeEnumId: "AUT_WIN_PREV_DAY",
                    windowTimeZone: "UTC", scheduleExpr: "0 0 6 * * ?"])
            ["FILE_1": "TAC_Q", "FILE_2": "TAC_Q2"].each { String side, String q ->
                upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTO2, fileSide: side,
                        companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL",
                        safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"' + q + '"}}'])
            }
            upsert(ec, "darpan.audit.Audit", [auditId: "${MINE}_MC".toString(), companyUserGroupId: MINE, auditCode: "month-close",
                    auditName: "Month close", periodEnumId: "AUDP_MONTH"])
            ["R1", "R2"].eachWithIndex { String code, int i ->
                upsert(ec, "darpan.audit.AuditStatement", [statementId: "${MINE}_${code}".toString(), companyUserGroupId: MINE,
                        auditId: "${MINE}_MC".toString(), statementCode: code, categoryEnumId: "AUDC_RETURNS", weightEnumId: "AUDSW_FIRM",
                        sequenceNum: (i + 1) as Long, statementText: "${code} text".toString(), isActive: "Y"])
            }
            upsert(ec, "darpan.agent.AgentConversation", [conversationId: CONV, companyUserGroupId: MINE, userId: USER,
                    auditId: "${MINE}_MC".toString(), createdDate: FROM])
            upsert(ec, "darpan.agent.AgentMessage", [messageId: "TAC_MSG1", conversationId: CONV, companyUserGroupId: MINE, sequenceNum: 1,
                    kind: "USER", contentJson: '[{"type":"text","text":"Exclude M1088731 from R1; it is a test order. Memos marked Voided are fine."}]'])
            // A tool result naming an id is never the human's word, even inside a USER row's blocks.
            upsert(ec, "darpan.agent.AgentMessage", [messageId: "TAC_MSG2", conversationId: CONV, companyUserGroupId: MINE, sequenceNum: 2,
                    kind: "USER", contentJson: '[{"type":"tool_result","content":"M7777777"}]'])
            upsert(ec, "darpan.agent.AgentMessage", [messageId: "TAC_MSG3", conversationId: CONV, companyUserGroupId: MINE, sequenceNum: 3,
                    kind: "TOOL_RESULT", contentJson: '{"text":"M7777777"}'])
        }
    }

    @AfterAll
    void cleanup() {
        loopOff()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    /** DAR-OPS-034: no test leaves a LOOP session or loop settings behind. */
    @AfterEach
    void loopOff() {
        CliAuthSupport.sharedMap(ec)?.remove(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY)
        asSystem(ec) { ec.entity.find(DarpanSettings.ENTITY).condition("settingKey", "in", LOOP_KEYS).deleteAll() }
        DarpanSettings.expire()
    }

    /** One filter on the run and the same on its automation; a check linked to R1 and R2; a two-cause tree. */
    @BeforeEach
    void reset() {
        actAs(MINE)
        asSystem(ec) {
            setPermission(TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
            ec.entity.find(PROPOSAL).deleteAll()
            ec.entity.find(VERSION).deleteAll()
            ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", runId).one().set("ruleSetName", "Open credit memos").update()
            [scopeId, scope2Id].each { String scope -> ec.entity.find(FILTER).condition("compareScopeId", scope).deleteAll() }
            upsert(ec, FILTER, [compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 1L, fieldExpression: '$.records[*].memoOrigin',
                    operator: "INCLUDE_IN", filterValues: "HOTWAX", companyUserGroupId: MINE])
            upsert(ec, FILTER, [compareScopeId: scope2Id, fileSide: "FILE_1", sequenceNum: 1L, fieldExpression: '$.records[*].memoOrigin',
                    operator: "INCLUDE_IN", filterValues: "HOTWAX", companyUserGroupId: MINE])
            upsert(ec, FILTER, [compareScopeId: scope2Id, fileSide: "FILE_2", sequenceNum: 1L, fieldExpression: '$.records[*].status',
                    operator: "EXCLUDE_IN", filterValues: "DRAFT", companyUserGroupId: MINE])
            upsert(ec, "darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTO2, fileSide: "FILE_2",
                    companyUserGroupId: MINE, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL"])
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("companyUserGroupId", MINE).deleteAll()
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "TAC_CHK", companyUserGroupId: MINE, checkCode: "credits-open",
                    label: "Open credit memos", savedRunId: runId, headlineTemplate: "Memo {tranId} is open"])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: "TAC_CHK", statementId: "${MINE}_R1".toString(), companyUserGroupId: MINE,
                    sequenceNum: 1L, diffTypes: "FINDING"])
            upsert(ec, "darpan.audit.AuditStatementCheck", [checkId: "TAC_CHK", statementId: "${MINE}_R2".toString(), companyUserGroupId: MINE,
                    sequenceNum: 1L, diffTypes: "FINDING"])
        }
        Map tree = ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: runId,
                conclusions: [
                        [key: "1", conclusion: "CONC_TAC_A", bucket: "FINDING", fix: "Re-sync the memo",
                         conditions: [[field: "status", operator: "IN", values: ["Open", "Pending"], checkLabel: "Memo is open"]]],
                        [key: "2", conclusion: "CONC_TAC_B", bucket: "FINDING", fix: "Ask the store",
                         conditions: [[field: "memoOrigin", operator: "NOT_BLANK", checkLabel: "Has an origin"]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertNotNull(tree)
        // DAR-BE-198: the save keeps a rule's outcome, so an EXPECTED a test set would outlive it; every test starts with none.
        // DAR-BE-489: the same for engine (a BRAIN a test set).
        asSystem(ec) { ruleRows().each { if (it.outcome != null || it.engine != null) { it.setAll([outcome: null, engine: null]); it.update() } } }
        // Each automation starts exactly in sync with its run, as Sync leaves it.
        [AUTO, AUTO2].each { sync(it) }
        assertEquals(filterRows(), automationFilterRows())
        ec.message.clearAll()
    }

    // ------------------------------------------------------------------ the run a finding sits on

    @Test
    void "a finding's run names the system on each side, so an exclusion can name FILE_1 or FILE_2"() {
        // The first paid eval (2026-11-04): the agent saw only system names and asked the person which side to exclude on.
        asSystem(ec) {
            upsert(ec, "darpan.audit.AuditFinding", [findingId: "F-TAC-SIDES", companyUserGroupId: MINE, statementId: "${MINE}_R1".toString(),
                    checkId: "TAC_CHK", recordKey: "M1", period: "2026-10", stateEnumId: "AUDFS_OPEN", headline: "Memo M1 is open",
                    firstFoundDate: java.sql.Date.valueOf("2026-10-08"), lastSeenDate: java.sql.Date.valueOf("2026-10-08")])
        }
        Map netsuite = [system: "NetSuite", endpoint: "NETSUITE_SUITEQL"]
        assertEquals([savedRunId: runId, sides: [FILE_1: netsuite]], darpan.agent.AgentReadSupport.findingRun(ec, "F-TAC-SIDES"))
        assertEquals([FILE_1: netsuite, FILE_2: netsuite], darpan.agent.AgentReadSupport.runSides(ec, run2Id).sides)
        assertNull(darpan.agent.AgentReadSupport.runSides(ec, "NO_SUCH_RUN"))
        Map read = ec.service.sync().name("facade.AgentReadFacadeServices.get#AgentFinding").parameters([findingId: "F-TAC-SIDES"]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals([savedRunId: runId, sides: [FILE_1: netsuite]], read.run, "get_finding carries the run beside the finding")
        actAs(OTHER)
        assertNull(darpan.agent.AgentReadSupport.findingRun(ec, "F-TAC-SIDES"), "another tenant's finding has no run to read")
        assertNull(darpan.agent.AgentReadSupport.runSides(ec, runId), "nor another tenant's run")
        ec.message.clearAll()
    }

    // ------------------------------------------------------------------ plan

    @Test
    void "plan validates without persisting"() {
        settle()
        asSystem(ec) { ec.entity.find(PENDING).deleteAll() }
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("PLANNED", p.status)
        assertEquals("PASS", p.provenanceStatus)
        assertEquals(false, p.backtest.supported, "the run has never landed an extract: ${p.backtest}")
        assertEquals("NO_LANDED_EXTRACT", p.backtest.reason)
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertFalse(plan.hadError as boolean, plan.errorText as String)
        assertTrue((plan.planHash as String) ==~ /[0-9a-f]{64}/)
        assertEquals(proposal(p.proposalId).planHash, plan.planHash, "planning the same config twice gives the same hash")
        assertTrue(plan.after.toString().contains("M1088731"), "the plan shows the change: ${plan.after}")
        assertFalse(plan.before.toString().contains("M1088731"))
        assertEquals(before, filterRows(), "the validating save was rolled back")
        settle()
        assertNull(asSystem(ec) { ec.entity.find(PENDING).condition("companyUserGroupId", MINE).useCache(false).one() },
                "a rolled-back save marks no tenant pending")

        Map bad = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: '$.records[*]', filterValues: ["M1088731"]])
        assertFalse(bad.hadError as boolean, bad.errorText as String)
        assertEquals("INVALID", bad.status, "the save's own validator refused it")
        assertTrue((bad.statusMessage as String).contains("does not resolve to a record field"), bad.statusMessage as String)
        assertEquals(before, filterRows())
    }

    @Test
    void "a proposal off the contract is refused and nothing is written"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, values: ["M1088731"]])
        assertTrue(p.hadError as boolean, "unknown key 'values'")
        assertEquals(0L, asSystem(ec) { ec.entity.find(PROPOSAL).count() })
        Map t = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_3"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        assertTrue(t.hadError as boolean, "unknown side")
    }

    // ------------------------------------------------------------------ apply

    @Test
    void "long text is refused or kept within its column"() {
        Map fits = call("create#AuditChangeProposal", [conversationId: CONV, kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_A"],
                after: [fixActionTemplate: "Re-import the memo"], reasonText: "x" * 1000])
        assertFalse(fits.hadError as boolean, "a 1000-character reason fits (R24): ${fits.errorText}")
        Map r = call("create#AuditChangeProposal", [conversationId: CONV, kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_A"],
                after: [fixActionTemplate: "Re-import the memo"], reasonText: "x" * 1100])
        assertTrue(r.hadError as boolean, "a reason over 1023 characters is refused in words")
        assertTrue((r.errorText as String).contains("1023"), r.errorText as String)
        List<String> many = (1..100).collect { "M1000${String.format('%04d', it)}".toString() }
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: many])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("BLOCKED", p.provenanceStatus)
        assertEquals(many, p.blockedIds, "the service answers every blocked id")
        String stored = proposal(p.proposalId).blockedIds as String
        assertTrue(stored.length() <= 1023 && stored.contains("more"), stored)
    }

    @Test
    void "apply writes the change and two AGENT_APPLY versions"() {
        Map sourceBefore = sourceRow()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("APPLIED", out.status)
        List<Map> rows = filterRows()
        assertEquals([[fieldExpression: '$.records[*].memoOrigin', operator: "INCLUDE_IN", filterValues: "HOTWAX"],
                      [fieldExpression: NEW_FIELD, operator: "EXCLUDE_IN", filterValues: "M1088731"]], rows)
        assertEquals(rows, automationFilterRows(), "the automation was synced with its run")
        assertEquals(sourceBefore, sourceRow(), "the whole-run save resends the run's setup unchanged")
        List versions = asSystem(ec) { ec.entity.find(VERSION).condition("companyUserGroupId", MINE).orderBy("versionSeq").useCache(false).list() }
        assertEquals(["AGENT_APPLY", "AGENT_APPLY"], versions*.changeSource)
        String reason = "Agent proposal ${p.proposalId} for ${USER}, approved by ${USER}".toString()
        assertEquals([reason, reason], versions*.reasonText)
        def row = proposal(p.proposalId)
        assertEquals("APPLIED", row.status)
        assertEquals(USER, row.approvedByUserId)
        assertNotNull(row.approvedDate)
        assertEquals(versions[0].configVersionId, row.beforeVersionId)
        assertEquals(versions[1].configVersionId, row.appliedVersionId)
        assertEquals(row.appliedVersionId, out.appliedVersionId)
        assertTrue(call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash]).hadError as boolean, "applied once only")
    }

    @Test
    void "apply refuses a stale plan"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        ec.service.sync().name("facade.ReconciliationFacadeServices.save#RuleSetRun").parameters([savedRunId: runId,
                runName: "Open credit memos", file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API",
                file1SourceConfigId: "TAC_Q", file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: '$.records[*].tranId',
                file1ExcludeFilters: [[fieldExpression: '$.records[*].status', operator: "EXCLUDE_IN", values: ["VOIDED"]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        List<Map> direct = filterRows()
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("STALE", out.status)
        assertEquals("STALE", proposal(p.proposalId).status)
        assertEquals(direct, filterRows(), "the direct edit stands")
        assertEquals([[fieldExpression: '$.records[*].status', operator: "EXCLUDE_IN", filterValues: "VOIDED"]], direct)
        assertEquals(0L, versionCount(), "no snapshot for a stale plan")
    }

    @Test
    void "apply refuses a BLOCKED proposal"() {
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M7777777"]])
        assertEquals("BLOCKED", p.provenanceStatus, "the id came only from tool data")
        assertEquals(["M7777777"], p.blockedIds)
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertEquals("PLANNED", plan.status)
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("BLOCKED"), out.errorText as String)
        assertEquals(before, filterRows())
        assertEquals("PLANNED", proposal(p.proposalId).status)
        assertEquals(0L, versionCount())
    }

    // ------------------------------------------------------------------ DAR-CLI-008: person-origin proposals (the CLI)

    @Test
    void "a person's words do not vouch for a value: the person sees and names back every new value"() {
        // Aditi 2026-11-26: the same AI writes the values and the words, so the words are kept as the record of why but
        // vouch for nothing; only the named finding and the config do.
        Map p = personPropose(["M5550001"], "M5550001 is a test order; leave it out of R1")
        assertEquals("BLOCKED", p.provenanceStatus)
        assertEquals(["M5550001"], p.unconfirmedIds)
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        assertNotNull(p.backtest)
        def row = proposal(p.proposalId)
        assertNull(row.conversationId, "no agent conversation: the person proposed it")
        assertEquals(USER, row.proposedForUserId)
        assertTrue((row.evidenceJson as String).contains('"origin":"PERSON"'), row.evidenceJson as String)
        assertTrue((row.evidenceJson as String).contains("M5550001 is a test order"), "the person's words are kept with the proposal")
    }

    @Test
    void "a value already in the run's config needs no confirmation"() {
        Map p = personPropose(["HOTWAX"], "leave HotWax memos out")
        assertEquals("PASS", p.provenanceStatus, "HOTWAX is already a filter value on this run")
        assertEquals([], p.unconfirmedIds)
    }

    @Test
    void "a long unconfirmed list is kept whole: naming back the cut list is refused, the whole list applies"() {
        List<String> values = (1..150).collect { "M9${String.format('%06d', it)}".toString() }
        Map p = personPropose(values, "these are all test orders")
        assertEquals(values, p.unconfirmedIds)
        def row = proposal(p.proposalId)
        List cut = new groovy.json.JsonSlurper().parseText(row.blockedIds as String) as List
        assertTrue(cut.last().toString().startsWith("+"), "the column holds a cut list: ${cut.last()}")
        String hash = row.planHash as String
        Map refused = personApply(p.proposalId as String, hash, cut.collect { it as String })
        assertTrue(refused.hadError as boolean, "the cut list is not the list")
        Map shown = call("get#AuditChangeProposal", [proposalId: p.proposalId])
        assertEquals(values, (shown.proposal as Map).unconfirmedIds, "change show lists every value")
        Map ok = personApply(p.proposalId as String, hash, values)
        assertFalse(ok.hadError as boolean, ok.errorText as String)
        assertEquals("APPLIED", ok.status)
    }

    @Test
    void "a person-origin proposal cannot be made from inside the agent loop"() {
        Map p = AgentCallMarker.run {
            AuditChangePlanner.createForPerson(ec, "EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"],
                    [fieldExpression: NEW_FIELD, filterValues: ["M5550001"]], "test", "words", null, [:])
        }
        assertNull(p)
        assertTrue(ec.message.errorsString.contains("AGENT_CANNOT_APPROVE") || ec.message.hasError())
        ec.message.clearAll()
        assertEquals(0L, proposalCount())
    }

    @Test
    void "a value the person never said is listed as unconfirmed"() {
        Map p = personPropose(["M5550002"], "these are test orders, leave them out")
        assertEquals("BLOCKED", p.provenanceStatus)
        assertEquals(["M5550002"], p.unconfirmedIds)
        assertEquals("PLANNED", p.status, "it is still planned, so the person can see it")
    }

    @Test
    void "apply needs exactly the unconfirmed values named back"() {
        List<Map> before = filterRows()
        Map p = personPropose(["M5550002", "M5550003"], "these are test orders, leave them out")
        String hash = proposal(p.proposalId).planHash as String
        [null, ["M5550002"], ["M5550002", "M5550003", "M5550004"]].each { List<String> named ->
            Map r = personApply(p.proposalId as String, hash, named)
            assertTrue(r.hadError as boolean, "refused with ${named}")
            assertTrue((r.errorText as String).contains("confirmedIds"), r.errorText as String)
            assertEquals("PLANNED", proposal(p.proposalId).status)
        }
        assertEquals(before, filterRows())
        assertEquals(0L, versionCount())
        Map ok = personApply(p.proposalId as String, hash, ["M5550003", "M5550002"])
        assertFalse(ok.hadError as boolean, ok.errorText as String)
        assertEquals("APPLIED", ok.status)
        assertEquals("CONFIRMED", proposal(p.proposalId).provenanceStatus)
        assertEquals(2L, versionCount(), "applied like any proposal: a version before and after")
    }

    @Test
    void "an agent's blocked proposal cannot be confirmed from outside its conversation"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M7777777"]])
        assertEquals("BLOCKED", p.provenanceStatus)
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        Map r = personApply(p.proposalId as String, plan.planHash as String, ["M7777777"])
        assertTrue(r.hadError as boolean)
        assertTrue((r.errorText as String).contains("Confirm them in the conversation first"), r.errorText as String)
        assertEquals(0L, versionCount())
    }

    @Test
    void "the finding the person names vouches for its own key"() {
        asSystem(ec) {
            upsert(ec, "darpan.audit.AuditFinding", [findingId: "F-TAC-PERSON", companyUserGroupId: MINE, statementId: "${MINE}_R1".toString(),
                    checkId: "TAC_CHK", recordKey: "M5550009", period: "2026-10", stateEnumId: "AUDFS_OPEN", headline: "Memo M5550009 is open",
                    firstFoundDate: java.sql.Date.valueOf("2026-10-08"), lastSeenDate: java.sql.Date.valueOf("2026-10-08")])
        }
        Map p = AuditChangePlanner.createForPerson(ec, "EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"],
                [fieldExpression: NEW_FIELD, filterValues: ["M5550009"]], "test", "leave this one out", "F-TAC-PERSON", [:])
        ec.message.clearAll()
        assertEquals("PASS", p.provenanceStatus)
    }

    @Test
    void "a view-only member cannot propose a change through the facade"() {
        asSystem(ec) { setPermission(TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID) }
        Map r = call("propose#AuditChange", personParams(["M5550001"], "M5550001 is a test order"))
        assertTrue(r.hadError as boolean)
        assertTrue((r.errorText as String).contains("Your role can't change this audit; an editor can."), r.errorText as String)
        assertEquals(0L, proposalCount(), "nothing is written")
    }

    @Test
    void "propose, get and apply through the facade, the way the CLI does"() {
        Map p = call("propose#AuditChange", personParams(["M5550001", "M5550005"], "M5550001 is a test order"))
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("PLANNED", p.status)
        assertEquals(["M5550001", "M5550005"], p.unconfirmedIds)
        Map got = call("get#AuditChangeProposal", [proposalId: p.proposalId])
        Map view = got.proposal as Map
        assertEquals("PERSON", view.origin)
        assertEquals(["M5550001", "M5550005"], view.unconfirmedIds)
        assertEquals(64, (view.planHash as String).length())
        assertNotNull(view.backtest)
        assertEquals([savedRunId: runId, fileSide: "FILE_1"], view.target)
        assertEquals(["M5550001", "M5550005"], (view.after as Map).filterValues)
        assertNotNull(view.before, "the before state the person compares against")
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: view.planHash, confirmedIds: ["M5550005", "M5550001"]])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("APPLIED", out.status)
        assertEquals("CONFIRMED", (call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).provenanceStatus)
    }

    @Test
    void "the proposal list filters by status and origin, newest first"() {
        Map person = call("propose#AuditChange", personParams(["M5550001"], "M5550001 is a test order"))
        Map agent = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
        List<Map> persons = call("list#AuditChangeProposals", [origin: "PERSON"]).proposals as List<Map>
        assertEquals([person.proposalId], persons*.proposalId)
        assertNull(persons[0].after, "the list carries no before/after")
        List<Map> open = call("list#AuditChangeProposals", [status: "OPEN"]).proposals as List<Map>
        assertEquals([agent.proposalId, person.proposalId] as Set, open*.proposalId as Set)
        assertTrue((call("list#AuditChangeProposals", [status: "APPLIED"]).proposals as List).isEmpty())
        assertEquals([person.proposalId], (call("list#AuditChangeProposals", [origin: "person"]).proposals as List<Map>)*.proposalId, "origin in any case")
        Map badOrigin = call("list#AuditChangeProposals", [origin: "HUMAN"])
        assertTrue(badOrigin.hadError as boolean, "an unknown origin is refused, not read as everything")
        assertTrue(call("list#AuditChangeProposals", [status: "DONE"]).hadError as boolean, "an unknown status is refused")
    }

    @Test
    void "a view-only member cannot list or read proposals, as in the app where only editors reach them"() {
        Map p = call("propose#AuditChange", personParams(["M5550001"], "M5550001 is a test order"))
        asSystem(ec) { setPermission(TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID) }
        Map got = call("get#AuditChangeProposal", [proposalId: p.proposalId])
        assertTrue(got.hadError as boolean)
        assertNull(got.proposal)
        assertTrue((got.errorText as String).contains("editor"), got.errorText as String)
        Map listed = call("list#AuditChangeProposals", [:])
        assertTrue(listed.hadError as boolean)
        assertNull(listed.proposals)
    }

    @Test
    void "another tenant cannot read a proposal"() {
        Map p = call("propose#AuditChange", personParams(["M5550001"], "M5550001 is a test order"))
        actAs(OTHER)
        try {
            Map got = call("get#AuditChangeProposal", [proposalId: p.proposalId])
            assertTrue(got.hadError as boolean, "another tenant's proposal is not found")
            assertNull(got.proposal)
            assertTrue((call("list#AuditChangeProposals", [:]).proposals as List).isEmpty())
        } finally {
            actAs(MINE)
        }
    }

    @Test
    void "exclusion apply refuses automation drift"() {
        asSystem(ec) {
            upsert(ec, AUTO_FILTER, [automationId: AUTO, fileSide: "FILE_1", sequenceNum: 2L, fieldExpression: '$.records[*].status',
                    operator: "EXCLUDE_IN", filterValues: "DRAFT", companyUserGroupId: MINE])
        }
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("AUTOMATION_DRIFT: ${AUTO}"), out.errorText as String)
        assertEquals(before, filterRows())
        assertEquals(2, automationFilterRows().size(), "the automation's own filters are left as they were")
        assertEquals(0L, versionCount())
    }

    // ------------------------------------------------------------------ other levers

    @Test
    void "statement narrowing resends the check whole"() {
        Map target = [auditId: "${MINE}_MC".toString(), checkCode: "credits-open", statementCode: "R1"]
        Map p = propose("STATEMENT_NARROWING", target, [diffTypes: ["FIELD_MISMATCH"]])
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        def check = asSystem(ec) { ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAC_CHK").useCache(false).one() }
        assertEquals("Memo {tranId} is open", check.headlineTemplate, "resent, not nulled")
        assertEquals("FIELD_MISMATCH", link("R1").diffTypes)
        assertEquals("FINDING", link("R2").diffTypes, "the other statement's link is untouched")
    }

    @Test
    void "a narrowing by conclusion code is refused: since DAR-BE-196 a cause is expected on its run, not left off a link"() {
        Map target = [auditId: "${MINE}_MC".toString(), checkCode: "credits-open", statementCode: "R1"]
        Map p = propose("STATEMENT_NARROWING", target, [conclusionCodes: ["CONC_TAC_A"]])
        assertTrue(p.hadError as boolean, "unknown key 'conclusionCodes'")
        assertEquals(0L, asSystem(ec) { ec.entity.find(PROPOSAL).count() })
    }

    @Test
    void "expected causes mark the run's rules EXPECTED through the check's own save"() {
        Map p = propose("EXPECTED_CAUSES", expectedTarget(), [expectedCodes: ["CONC_TAC_B"]])
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertEquals([], plan.before.check.expectedCodes)
        assertEquals(["CONC_TAC_B"], plan.after.check.expectedCodes)
        long versions = versionCount()
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("APPLIED", out.status)
        assertEquals([CONC_TAC_A: null, CONC_TAC_B: "EXPECTED"], ruleOutcomes())
        def check = asSystem(ec) { ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAC_CHK").useCache(false).one() }
        assertEquals("Memo {tranId} is open", check.headlineTemplate, "the check is resent whole")
        assertEquals(["FINDING", "FINDING"], [link("R1").diffTypes, link("R2").diffTypes], "the links are resent unchanged")
        assertEquals(versions + 2, versionCount(), "two AGENT_APPLY versions")
    }

    @Test
    void "expected causes add to the run's set, and an unchanged set or a cause the run does not conclude is INVALID"() {
        asSystem(ec) { ruleRows().find { it.conclusionEnumId == "CONC_TAC_A" }.set("outcome", "EXPECTED").update() }
        Map p = propose("EXPECTED_CAUSES", expectedTarget(), [expectedCodes: ["CONC_TAC_B"]])
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        assertEquals(["CONC_TAC_A", "CONC_TAC_B"], call("plan#AuditChange", [proposalId: p.proposalId]).after.check.expectedCodes)

        Map same = propose("EXPECTED_CAUSES", expectedTarget(), [expectedCodes: ["CONC_TAC_A"]])
        assertEquals("INVALID", same.status)
        assertEquals(AuditChangeLevers.NO_CHANGE_EXPECTED_MESSAGE, same.statusMessage)

        Map foreign = propose("EXPECTED_CAUSES", expectedTarget(), [expectedCodes: ["CONC_TAC_C"]])
        assertEquals("INVALID", foreign.status, "the run never concludes CONC_TAC_C")
    }

    @Test
    void "reverting expected causes restores the run's exact earlier set"() {
        asSystem(ec) { ruleRows().find { it.conclusionEnumId == "CONC_TAC_A" }.set("outcome", "EXPECTED").update() }
        Map p = propose("EXPECTED_CAUSES", expectedTarget(), [expectedCodes: ["CONC_TAC_B"]])
        applied(p)
        assertEquals([CONC_TAC_A: "EXPECTED", CONC_TAC_B: "EXPECTED"], ruleOutcomes())
        revertApplied(p.proposalId)
        assertEquals([CONC_TAC_A: "EXPECTED", CONC_TAC_B: null], ruleOutcomes(), "only the proposal's own cause is taken back")
    }

    @Test
    void "an expected-causes plan names the other checks on its run, which it also changes"() {
        asSystem(ec) {
            upsert(ec, "darpan.audit.AuditCheck", [checkId: "TAC_CHK2", companyUserGroupId: MINE, checkCode: "credits-open-two",
                    label: "Open credit memos again", savedRunId: runId])
        }
        try {
            Map p = propose("EXPECTED_CAUSES", expectedTarget(), [expectedCodes: ["CONC_TAC_B"]])
            assertEquals("PLANNED", p.status, p.statusMessage as String)
            assertEquals(["credits-open-two"], call("plan#AuditChange", [proposalId: p.proposalId]).after.otherChecks)
        } finally {
            asSystem(ec) { ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "TAC_CHK2").deleteAll() }
        }
    }

    @Test
    void "fix text changes one cause's fix only"() {
        // DAR-BE-448: the cause's Fixed when, where, owner and headline ride through the tree save untouched.
        Map causeFields = [passesWhenTemplate: "The memo {tranId} is closed.", fixWhereEnumId: "NETSUITE", fixOwner: "Finance",
                           headlineTemplate: "Memo {tranId} left open"]
        setRule(10L, causeFields)
        try {
            List<Map> before = tree()
            Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo for {tranId}"])
            assertEquals("PASS", p.provenanceStatus)
            Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
            Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
            assertFalse(out.hadError as boolean, out.errorText as String)
            List<Map> after = tree()
            assertEquals("Re-import the memo for {tranId}", node(after, "CONC_TAC_A").fix)
            assertEquals("Ask the store", node(after, "CONC_TAC_B").fix)
            assertEquals(before.collect { it.subMap(["conclusion", "bucket", "conditions"]) }, after.collect { it.subMap(["conclusion", "bucket", "conditions"]) })
            assertEquals(causeFields, ruleRows().find { it.conclusionEnumId == "CONC_TAC_A" }.getMap().subMap(causeFields.keySet()))
        } finally {
            setRule(10L, causeFields.collectEntries { k, v -> [(k): null] })
        }
    }

    @Test
    void "conclusion rows replace a named row and add one"() {
        Map p = propose("CONCLUSION_ROWS", [savedRunId: runId], [rows: [
                [conclusionCode: "CONC_TAC_B", fixActionTemplate: "Ask the store again"],
                [conclusionCode: "CONC_TAC_C", bucket: "FINDING", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Voided"]]]]])
        assertEquals("PASS", p.provenanceStatus, "Voided is the human's word")
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertFalse(call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash]).hadError as boolean)
        List<Map> after = tree()
        assertEquals(["CONC_TAC_A", "CONC_TAC_B", "CONC_TAC_C"], after*.conclusion)
        assertEquals("Ask the store again", node(after, "CONC_TAC_B").fix)
        assertEquals(["memoOrigin"], (node(after, "CONC_TAC_B").conditions as List<Map>)*.field, "a row without conditions keeps them")
        Map c = (node(after, "CONC_TAC_C").conditions as List<Map>)[0]
        assertEquals([field: "status", operator: "IN", values: ["Voided"]], c.subMap(["field", "operator", "values"]))
        assertEquals("Re-sync the memo", node(after, "CONC_TAC_A").fix)
    }

    // ------------------------------------------------------------------ DAR-OPS-034: a self-starting loop

    @Test
    void "a loop's proposal is recorded and shown as LOOP, a person's stays PERSON"() {
        String person = loopFixText(false).proposalId as String
        String loop = loopFixText(true).proposalId as String
        assertEquals("PERSON", (call("get#AuditChangeProposal", [proposalId: person]).proposal as Map).origin)
        assertEquals("LOOP", (call("get#AuditChangeProposal", [proposalId: loop]).proposal as Map).origin)
    }

    @Test
    void "a loop's apply is refused while loops are off, and the proposal stays planned"() {
        Map p = loopFixText(true)
        Map out = loopApply(p.proposalId as String)
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("LOOP_POLICY: loops may not apply changes"), out.errorText as String)
        assertEquals("PLANNED", proposal(p.proposalId).status)
        assertEquals(0L, versionCount(), "nothing was written")
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)
    }

    @Test
    void "a loop applies a fix text within policy, and its tenant must be listed"() {
        loopSettings(enabled: "true", tenants: "SOME_OTHER")
        Map p = loopFixText(true)
        assertTrue((loopApply(p.proposalId as String).errorText as String).contains("LOOP_POLICY: this tenant is not enabled"))
        loopSettings(enabled: "true", tenants: "SOME_OTHER, ${MINE}".toString())
        Map out = loopApply(p.proposalId as String)
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("APPLIED", out.status)
        assertEquals("Re-import the memo for {tranId}", node(tree(), "CONC_TAC_A").fix)
    }

    @Test
    void "a loop may not apply expected causes, even with every value named back"() {
        loopSettings(enabled: "true", tenants: MINE)
        loopOn()
        Map p = call("propose#AuditChange", [kind: "EXPECTED_CAUSES", target: expectedTarget(), after: [expectedCodes: ["CONC_TAC_B"]],
                personWords: "loop: CONC_TAC_B is expected", reasonText: "test"])
        assertFalse(p.hadError as boolean, p.errorText as String)
        Map out = loopApply(p.proposalId as String, (p.unconfirmedIds ?: []) as List)
        assertTrue((out.errorText as String).contains("LOOP_POLICY: EXPECTED_CAUSES needs Aditi's yes"), out.errorText as String)
        assertEquals([CONC_TAC_A: null, CONC_TAC_B: null], ruleOutcomes())
    }

    @Test
    void "a loop's conclusion rows need an established cause and a preview that moves findings"() {
        loopSettings(enabled: "true", tenants: MINE)
        loopOn()
        Map fresh = call("propose#AuditChange", [kind: "CONCLUSION_ROWS", target: [savedRunId: runId], after: [rows: [
                [conclusionCode: "CONC_TAC_C", bucket: "FINDING", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Open"]]]]],
                personWords: "loop: open memos are CONC_TAC_C", reasonText: "test"])
        assertEquals("PASS", (call("get#AuditChangeProposal", [proposalId: fresh.proposalId]).proposal as Map).provenanceStatus,
                "Open is in the run's config, so only the new cause stops it")
        Map refusedFresh = loopApply(fresh.proposalId as String, (fresh.unconfirmedIds ?: []) as List)
        assertTrue((refusedFresh.errorText as String).contains("LOOP_POLICY: a new cause (CONC_TAC_C)"), refusedFresh.errorText as String)
        Map known = call("propose#AuditChange", [kind: "CONCLUSION_ROWS", target: [savedRunId: runId], after: [rows: [
                [conclusionCode: "CONC_TAC_B", fixActionTemplate: "Ask the store again"]]],
                personWords: "loop: ask the store again", reasonText: "test"])
        Map refusedKnown = loopApply(known.proposalId as String, (known.unconfirmedIds ?: []) as List)
        assertTrue((refusedKnown.errorText as String).startsWith("LOOP_POLICY: "), "no finding sits on this run: ${refusedKnown.errorText}")
        assertEquals(["CONC_TAC_A", "CONC_TAC_B"], tree()*.conclusion)
    }

    @Test
    void "a loop's daily cap stops its next change but never the undo of its own"() {
        loopSettings(enabled: "true", tenants: MINE, dailyCap: "1")
        Map first = loopFixText(true)
        assertEquals("APPLIED", loopApply(first.proposalId as String).status)
        Map second = call("propose#AuditChange", [kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_B"],
                after: [fixActionTemplate: "Ask the store twice"], personWords: "loop: ask twice", reasonText: "test"])
        assertTrue((loopApply(second.proposalId as String).errorText as String).contains("LOOP_POLICY: today's 1 loop changes"))
        Map r = call("revert#AuditChange", [proposalId: first.proposalId])
        assertFalse(r.hadError as boolean, r.errorText as String)
        assertEquals("LOOP", (call("get#AuditChangeProposal", [proposalId: r.newProposalId]).proposal as Map).origin)
        Map undone = loopApply(r.newProposalId as String)
        assertFalse(undone.hadError as boolean, undone.errorText as String)
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)
        assertEquals("REVERTED", proposal(first.proposalId).status)
    }

    @Test
    void "a loop's undo of its own undo is held to the policy"() {
        loopSettings(enabled: "true", tenants: MINE, dailyCap: "1")
        Map first = loopFixText(true)
        assertEquals("APPLIED", loopApply(first.proposalId as String).status)
        Map undo = call("revert#AuditChange", [proposalId: first.proposalId])
        assertEquals("APPLIED", loopApply(undo.newProposalId as String).status)
        Map redo = call("revert#AuditChange", [proposalId: undo.newProposalId])
        assertFalse(redo.hadError as boolean, redo.errorText as String)
        Map out = loopApply(redo.newProposalId as String)
        assertTrue((out.errorText as String).contains("LOOP_POLICY: today's 1 loop changes"), "a redo is a change: ${out.errorText}")
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)
    }

    /**
     * Final review B (Aditi's ruling 2026-12-08): a loop never undoes a person's edit without a yes. A change a person applied
     * (here one a loop proposed) is reverted by a loop key only in name: its apply is refused whatever the cap, and the
     * change stays.
     */
    @Test
    void loopCannotRevertAPersonsChange() {
        loopSettings(enabled: "true", tenants: MINE, dailyCap: "5")
        Map p = loopFixText(true)
        CliAuthSupport.sharedMap(ec).remove(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY)
        String hash = (call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).planHash
        assertEquals("APPLIED", call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash]).status, "the person applies it")
        loopOn()
        Map undo = call("revert#AuditChange", [proposalId: p.proposalId])
        assertFalse(undo.hadError as boolean, undo.errorText as String)
        Map out = loopApply(undo.newProposalId as String)
        assertTrue((out.errorText as String).contains("LOOP_POLICY: a loop never undoes a person's change"), out.errorText as String)
        assertEquals("APPLIED", proposal(p.proposalId).status)
        assertEquals("PLANNED", proposal(undo.newProposalId).status)
        assertEquals("Re-import the memo for {tranId}", node(tree(), "CONC_TAC_A").fix)
        // The same revert applied by the person goes through.
        CliAuthSupport.sharedMap(ec).remove(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY)
        String undoHash = (call("get#AuditChangeProposal", [proposalId: undo.newProposalId]).proposal as Map).planHash
        assertEquals("APPLIED", call("apply#AuditChange", [proposalId: undo.newProposalId, planHash: undoHash]).status)
    }

    /** Final review item 11: change show names the change's open revert, so a retry finds it exactly; none once applied. */
    @Test
    void showNamesTheOpenRevert() {
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo for {tranId}"])
        applied(p)
        assertNull((call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).openRevertProposalId, "no revert yet")
        Map r = call("revert#AuditChange", [proposalId: p.proposalId])
        assertFalse(r.hadError as boolean, r.errorText as String)
        assertEquals(r.newProposalId, (call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).openRevertProposalId)
        Map revertPlan = call("plan#AuditChange", [proposalId: r.newProposalId])
        assertFalse(call("apply#AuditChange", [proposalId: r.newProposalId, planHash: revertPlan.planHash]).hadError as boolean)
        assertNull((call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).openRevertProposalId, "applied: not open")
    }

    @Test
    void "a person's applies do not use a loop's daily cap"() {
        loopSettings(enabled: "true", tenants: MINE, dailyCap: "1")
        Map person = loopFixText(false)
        String hash = (call("get#AuditChangeProposal", [proposalId: person.proposalId]).proposal as Map).planHash
        assertEquals("APPLIED", call("apply#AuditChange", [proposalId: person.proposalId, planHash: hash]).status)
        Map loop = call("propose#AuditChange", [kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_B"],
                after: [fixActionTemplate: "Ask the store twice"], personWords: "loop: ask twice", reasonText: "test"])
        loopOn()
        Map out = loopApply(loop.proposalId as String)
        assertFalse(out.hadError as boolean, out.errorText as String)
    }

    @Test
    void "an agent's evidence cannot claim a loop's apply or a LOOP origin"() {
        loopSettings(enabled: "true", tenants: MINE, dailyCap: "0")
        Map p = call("create#AuditChangeProposal", [conversationId: CONV, kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_A"],
                after: [fixActionTemplate: "Re-import the memo for {tranId}"], reasonText: "test",
                evidence: [findings: [], origin: "LOOP", appliedByLoop: true, loopUndo: false]])
        assertEquals("AGENT", (call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).origin)
        String hash = (call("get#AuditChangeProposal", [proposalId: p.proposalId]).proposal as Map).planHash
        assertEquals("APPLIED", call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash]).status, "a person applies it")
        loopOn()
        Map undo = call("revert#AuditChange", [proposalId: p.proposalId])
        Map out = loopApply(undo.newProposalId as String)
        assertTrue((out.errorText as String).contains("LOOP_POLICY: a loop never undoes a person's change"), "not a loop's own change: ${out.errorText}")
    }

    // ------------------------------------------------------------------ revert and tenants

    @Test
    void "revert restores the before value through a new proposal"() {
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo for {tranId}"])
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertFalse(call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash]).hadError as boolean)
        Map r = call("revert#AuditChange", [proposalId: p.proposalId])
        assertFalse(r.hadError as boolean, r.errorText as String)
        def revert = proposal(r.newProposalId)
        assertEquals("PLANNED", revert.status, revert.statusMessage as String)
        assertEquals("PASS", revert.provenanceStatus)
        assertEquals(p.proposalId, revert.revertOfProposalId)
        assertTrue(call("revert#AuditChange", [proposalId: p.proposalId]).hadError as boolean, "one open revert at a time")
        Map revertPlan = call("plan#AuditChange", [proposalId: r.newProposalId])
        Map out = call("apply#AuditChange", [proposalId: r.newProposalId, planHash: revertPlan.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)
        assertEquals("REVERTED", proposal(p.proposalId).status)
        assertEquals(3L, versionCount(), "before, applied, reverted: the revert's before is the apply's version, kept once")
        assertEquals(proposal(p.proposalId).appliedVersionId, proposal(r.newProposalId).beforeVersionId)
        assertEquals(r.planHash, revertPlan.planHash, "revert planned once; planning again gives the same hash")
    }

    @Test
    void "apply, reject and revert each leave one operator message naming the proposal and status"() {
        asSystem(ec) { ec.entity.find("darpan.agent.AgentMessage").condition("conversationId", CONV).condition("kind", "OPERATOR").deleteAll() }
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
        applied(p)
        assertEquals(["Proposal ${p.proposalId} is now APPLIED.".toString()], operatorTexts())
        Map r = call("revert#AuditChange", [proposalId: p.proposalId])
        assertFalse(r.hadError as boolean, r.errorText as String)
        assertEquals(["Proposal ${p.proposalId} is now APPLIED.".toString(), "Proposal ${r.newProposalId} is now PLANNED.".toString()], operatorTexts())
        Map q = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_B"], [fixActionTemplate: "Ask again"])
        assertFalse(call("reject#AuditChange", [proposalId: q.proposalId, reason: "no"]).hadError as boolean)
        List<String> texts = operatorTexts()
        assertEquals(3, texts.size())
        assertEquals("Proposal ${q.proposalId} is now REJECTED.".toString(), texts[2])
    }

    private List<String> operatorTexts() {
        asSystem(ec) {
            ec.entity.find("darpan.agent.AgentMessage").condition("conversationId", CONV).condition("kind", "OPERATOR")
                    .orderBy("sequenceNum").useCache(false).list().collect { ((List<Map>) new JsonSlurper().parseText(it.contentJson as String))[0].text as String }
        }
    }

    @Test
    void "tenant B cannot plan or apply tenant A's proposal"() {
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        actAs(OTHER)
        Map otherPlan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertTrue(otherPlan.hadError as boolean)
        assertTrue((otherPlan.errorText as String).contains("was not found"), otherPlan.errorText as String)
        assertTrue(call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash]).hadError as boolean)
        assertTrue(call("reject#AuditChange", [proposalId: p.proposalId, reason: "no"]).hadError as boolean)
        assertTrue(call("revert#AuditChange", [proposalId: p.proposalId]).hadError as boolean)
        assertTrue(propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Do it"]).hadError as boolean,
                "tenant A's conversation is not B's")
        actAs(MINE)
        assertEquals("PLANNED", proposal(p.proposalId).status)
        assertEquals(before, filterRows())
        assertEquals(0L, versionCount())
    }

    @Test
    void "reject closes a proposal so it cannot be applied"() {
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        Map out = call("reject#AuditChange", [proposalId: p.proposalId, reason: "Not this one"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("REJECTED", proposal(p.proposalId).status)
        assertTrue(call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash]).hadError as boolean)
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)
    }

    // ------------------------------------------------------------------ fix round 1

    @Test
    void "a two-sided exclusion apply keeps the other side"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: run2Id, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: call("plan#AuditChange", [proposalId: p.proposalId]).planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals(2, filterRowsOf(scope2Id, "FILE_1").size())
        assertEquals([[fieldExpression: '$.records[*].status', operator: "EXCLUDE_IN", filterValues: "DRAFT"]], filterRowsOf(scope2Id, "FILE_2"))
        assertEquals(filterRowsOf(scope2Id, "FILE_2"), automationFilterRowsOf(AUTO2, "FILE_2"), "the other side's filters survive the sync")
        assertEquals(filterRowsOf(scope2Id, "FILE_1"), automationFilterRowsOf(AUTO2, "FILE_1"))
    }

    @Test
    void "exclusion apply refuses drift on the other side's filters or a source"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: run2Id, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        String hash = call("plan#AuditChange", [proposalId: p.proposalId]).planHash
        asSystem(ec) {
            upsert(ec, AUTO_FILTER, [automationId: AUTO2, fileSide: "FILE_2", sequenceNum: 2L, fieldExpression: '$.records[*].memoOrigin',
                    operator: "EXCLUDE_IN", filterValues: "SHOPIFY", companyUserGroupId: MINE])
        }
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash])
        assertTrue(out.hadError as boolean)
        assertTrue((out.errorText as String).contains("AUTOMATION_DRIFT: ${AUTO2}"), out.errorText as String)
        assertTrue((out.errorText as String).contains("FILE_2.excludeFilters"), out.errorText as String)
        assertEquals(2, automationFilterRowsOf(AUTO2, "FILE_2").size(), "the operator's FILE_2 filter is left alone")

        sync(AUTO2)
        asSystem(ec) {
            ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource").condition([automationId: AUTO2, fileSide: "FILE_2"]).one()
                    .set("systemEnumId", "NETSUITE").update()
        }
        Map source = call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash])
        assertTrue(source.hadError as boolean)
        assertTrue((source.errorText as String).contains("AUTOMATION_DRIFT: ${AUTO2}"), source.errorText as String)
        assertTrue((source.errorText as String).contains("FILE_2.systemEnumId"), source.errorText as String)
        assertEquals(1, filterRowsOf(scope2Id, "FILE_1").size(), "nothing applied")
        assertEquals(0L, versionCount())
    }

    @Test
    void "a viewer's proposal waits for an editor and a viewer cannot plan"() {
        asSystem(ec) { setPermission(TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID) }
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("DRAFT", p.status)
        assertEquals("An editor must plan and approve this change.", p.statusMessage)
        assertEquals("PASS", p.provenanceStatus)
        assertEquals([supported: true, reason: "DISPLAY_ONLY", basisExecutionId: null, closed: [], opened: [], unchanged: 0, limits: [], recaused: [], recausedRecords: []], p.backtest)
        assertNull(proposal(p.proposalId).planHash)
        Map viewerPlan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertTrue(viewerPlan.hadError as boolean, "a viewer cannot plan")
        assertEquals("DRAFT", proposal(p.proposalId).status)
        asSystem(ec) { setPermission(TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID) }
        Map editorPlan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertFalse(editorPlan.hadError as boolean, editorPlan.errorText as String)
        assertEquals("PLANNED", editorPlan.status)
    }

    @Test
    void "apply refuses a hash recomputed for a changed config"() {
        Map target = [savedRunId: runId, fileSide: "FILE_1"]
        Map after = [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]]
        Map p = propose("EXCLUSION_FILTER", target, after)
        String stored = call("plan#AuditChange", [proposalId: p.proposalId]).planHash
        asSystem(ec) {
            upsert(ec, FILTER, [compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 2L, fieldExpression: '$.records[*].status',
                    operator: "EXCLUDE_IN", filterValues: "VOIDED", companyUserGroupId: MINE])
        }
        sync(AUTO)
        List<Map> edited = filterRows()
        Map current = AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target)
        String forged = AuditChangePlanner.planHash(p.proposalId as String, AuditChangeLevers.merge("EXCLUSION_FILTER", current, after), current)
        assertNotEquals(stored, forged)
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: forged])
        assertEquals("STALE", out.status, "only the hash the plan stored is accepted")
        assertEquals(edited, filterRows())
        assertEquals(0L, versionCount())
    }

    @Test
    void "apply goes stale when another part of the run changes"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        String hash = call("plan#AuditChange", [proposalId: p.proposalId]).planHash
        asSystem(ec) { ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", runId).one().set("ruleSetName", "Renamed memos").update() }
        assertEquals("STALE", call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash]).status, "a renamed run")

        Map q = propose("EXCLUSION_FILTER", [savedRunId: run2Id, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        String hash2 = call("plan#AuditChange", [proposalId: q.proposalId]).planHash
        asSystem(ec) {
            ec.entity.find(FILTER).condition([compareScopeId: scope2Id, fileSide: "FILE_2", sequenceNum: 1L]).one().set("filterValues", "DRAFT,VOID").update()
        }
        assertEquals("STALE", call("apply#AuditChange", [proposalId: q.proposalId, planHash: hash2]).status, "the other side's filter")
        assertEquals(1, filterRowsOf(scope2Id, "FILE_1").size())
        assertEquals(0L, versionCount())
    }

    @Test
    void "reverting an exclusion takes out only its own filter"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, filterValues: ["M1088731"]])
        assertFalse(call("apply#AuditChange", [proposalId: p.proposalId, planHash: call("plan#AuditChange", [proposalId: p.proposalId]).planHash]).hadError as boolean)
        asSystem(ec) {
            upsert(ec, FILTER, [compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 3L, fieldExpression: '$.records[*].status',
                    operator: "EXCLUDE_IN", filterValues: "VOIDED", companyUserGroupId: MINE])
        }
        sync(AUTO)
        Map r = call("revert#AuditChange", [proposalId: p.proposalId])
        assertEquals("PLANNED", r.status, r.statusMessage as String)
        Map out = call("apply#AuditChange", [proposalId: r.newProposalId, planHash: r.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals([[fieldExpression: '$.records[*].memoOrigin', operator: "INCLUDE_IN", filterValues: "HOTWAX"],
                      [fieldExpression: '$.records[*].status', operator: "EXCLUDE_IN", filterValues: "VOIDED"]], filterRows(),
                "the later, unrelated filter survives the revert")
    }

    @Test
    void "a stale or invalid revert still counts as the open one"() {
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo for {tranId}"])
        assertFalse(call("apply#AuditChange", [proposalId: p.proposalId, planHash: call("plan#AuditChange", [proposalId: p.proposalId]).planHash]).hadError as boolean)
        Map r = call("revert#AuditChange", [proposalId: p.proposalId])
        asSystem(ec) {
            ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", scopeId).condition("conclusionEnumId", "CONC_TAC_B")
                    .list().each { it.set("fixActionTemplate", "Ask the store twice").update() }
        }
        assertEquals("STALE", call("apply#AuditChange", [proposalId: r.newProposalId, planHash: r.planHash]).status)
        Map again = call("revert#AuditChange", [proposalId: p.proposalId])
        assertTrue(again.hadError as boolean, "the stale revert is still open")
        asSystem(ec) { ec.entity.find(PROPOSAL).condition("proposalId", r.newProposalId).one().set("status", "INVALID").update() }
        assertTrue(call("revert#AuditChange", [proposalId: p.proposalId]).hadError as boolean, "an invalid one too")
        assertFalse(call("reject#AuditChange", [proposalId: r.newProposalId, reason: "superseded"]).hadError as boolean)
        assertFalse(call("revert#AuditChange", [proposalId: p.proposalId]).hadError as boolean, "once rejected, a new revert may start")
    }

    @Test
    void "inside the agent loop apply, reject and revert refuse"() {
        Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
        String hash = call("plan#AuditChange", [proposalId: p.proposalId]).planHash
        Map applied = AgentCallMarker.run { this.call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash]) }
        assertTrue(applied.hadError as boolean)
        assertTrue((applied.errorText as String).contains("AGENT_CANNOT_APPROVE"), applied.errorText as String)
        Map rejected = AgentCallMarker.run { AgentCallMarker.run { this.call("reject#AuditChange", [proposalId: p.proposalId, reason: "x"]) } }
        assertTrue((rejected.errorText as String).contains("AGENT_CANNOT_APPROVE"), rejected.errorText as String)
        assertFalse(AgentCallMarker.inAgentLoop(), "the mark ends with the run")
        assertEquals("PLANNED", proposal(p.proposalId).status)
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)

        assertFalse(call("apply#AuditChange", [proposalId: p.proposalId, planHash: hash]).hadError as boolean, "a person outside the loop may")
        Map reverted = AgentCallMarker.run { this.call("revert#AuditChange", [proposalId: p.proposalId]) }
        assertTrue((reverted.errorText as String).contains("AGENT_CANNOT_APPROVE"), reverted.errorText as String)
        assertEquals(1L, asSystem(ec) { ec.entity.find(PROPOSAL).count() }, "no revert proposal was made")
    }

    // ------------------------------------------------------------------ Task 5 fix round 1

    /**
     * DAR-BE-489 (was R29, which refused these): since DAR-BE-198 the tree save keeps what a node does not name from the rule
     * with the same key and conclusion, and a change keeps every existing key, so a tree change on a run with hidden or brain
     * rows is planned and applied, and those rows stay hidden and brain.
     */
    @Test
    void "a tree change on a run with hidden and brain rows keeps them hidden and brain"() {
        ["FIX_TEXT"       : [[savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"]],
         "CONCLUSION_ROWS": [[savedRunId: runId], [rows: [[conclusionCode: "CONC_TAC_A", fixActionTemplate: "Re-import the memo"],
                                                          [conclusionCode: "CONC_TAC_C", bucket: "FINDING",
                                                           conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Pending"]]]]]]
        ].each { String kind, List targetAndAfter ->
            setRule(10L, [outcome: "HIDE"])
            setRule(20L, [engine: "BRAIN"])
            try {
                Map p = propose(kind, (Map) targetAndAfter[0], (Map) targetAndAfter[1])
                assertFalse(p.hadError as boolean, p.errorText as String)
                assertEquals("PLANNED", p.status, kind)
                Map out = this.call("apply#AuditChange", [proposalId: p.proposalId, planHash: proposal(p.proposalId).planHash])
                assertFalse(out.hadError as boolean, out.errorText as String)
                assertEquals("APPLIED", proposal(p.proposalId).status, kind)
                assertEquals("Re-import the memo", node(tree(), "CONC_TAC_A").fix, kind)
                Map byCode = ruleRows().collectEntries { [(it.conclusionEnumId as String): it] }
                assertEquals("HIDE", byCode.CONC_TAC_A.outcome, "${kind}: the hidden row stays hidden".toString())
                assertEquals("BRAIN", byCode.CONC_TAC_B.engine, "${kind}: the brain row stays brain".toString())
                assertNull(byCode.CONC_TAC_B.outcome, kind)
                if (kind == "CONCLUSION_ROWS") {
                    assertNotNull(byCode.CONC_TAC_C, "the new row is saved")
                    assertNull(byCode.CONC_TAC_C.outcome, "a new row shows its findings")
                    assertNull(byCode.CONC_TAC_C.engine)
                }
            } finally {
                reset()  // the next kind starts from the two-node tree, neither hidden nor brain
            }
        }
    }

    @Test
    void "a backtest that throws is recorded and the plan still completes"() {
        Closure was = AuditChangePlanner.backtest
        AuditChangePlanner.backtest = { def ec, String tenantId, String kind, Map target, Map merged, Map current -> throw new IOException("disk gone") }
        try {
            Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
            assertFalse(p.hadError as boolean, p.errorText as String)
            assertEquals("PLANNED", p.status)
            assertEquals(false, p.backtest.supported)
            assertEquals("BACKTEST_FAILED", p.backtest.reason)
            assertEquals("disk gone", p.backtest.detail)
        } finally {
            AuditChangePlanner.backtest = was
        }
    }

    @Test
    void "a backtest that leaves an error is recorded and the plan still completes"() {
        Closure was = AuditChangePlanner.backtest
        AuditChangePlanner.backtest = { def ec, String tenantId, String kind, Map target, Map merged, Map current ->
            ec.message.addError("x" * 300)
            [supported: true, reason: null, basisExecutionId: null, closed: [], opened: [], unchanged: 0, limits: []]
        }
        try {
            Map p = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
            assertFalse(p.hadError as boolean, "the backtest's error is not the plan's: ${p.errorText}")
            assertEquals("PLANNED", p.status)
            assertEquals(false, p.backtest.supported)
            assertEquals("BACKTEST_FAILED", p.backtest.reason)
            assertEquals("x" * 255, p.backtest.detail, "the first message, at most 255 characters")
        } finally {
            AuditChangePlanner.backtest = was
        }
    }

    // ------------------------------------------------------------------ R44: an exclusion that names no field

    /** A fresh run of the tenant: FILE_1 on TAC_Q by tranId and, when file2Primary is given, FILE_2 on TAC_Q2 by it. */
    private Map newRun(String name, String file2Primary = null) {
        Map params = [runName: name, scopeMode: file2Primary ? "COMPARE" : "EVALUATE",
                      file1SystemEnumId: "NETSUITE_SUITEQL", file1SourceTypeEnumId: "AUT_SRC_API", file1SourceConfigId: "TAC_Q",
                      file1SourceConfigType: "NETSUITE_SUITEQL", file1PrimaryIdExpression: NEW_FIELD, rules: []]
        if (file2Primary) params += [file2SystemEnumId: "NETSUITE_SUITEQL", file2SourceTypeEnumId: "AUT_SRC_API", file2SourceConfigId: "TAC_Q2",
                                     file2SourceConfigType: "NETSUITE_SUITEQL", file2PrimaryIdExpression: file2Primary]
        Map run = ec.service.sync().name("facade.ReconciliationFacadeServices.create#RuleSetRun").parameters(params).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return (Map) run.savedRun
    }

    private Map storedAfter(Object proposalId) { (Map) new JsonSlurper().parseText(proposal(proposalId).afterJson as String) }

    @Test
    void "an exclusion that names no field excludes by the run's primary id expression"() {
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        assertEquals("PASS", p.provenanceStatus)
        assertEquals([filterValues: ["M1088731"], fieldExpression: NEW_FIELD], storedAfter(p.proposalId), "the stored proposal shows the resolved field")
        assertEquals(NEW_FIELD, p.backtest.excludesBy, "so does the backtest")
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertFalse(plan.hadError as boolean, plan.errorText as String)
        Map added = ((List<Map>) plan.after.filters.FILE_1).find { it.filterValues == ["M1088731"] }
        assertEquals([fieldExpression: NEW_FIELD, operator: "EXCLUDE_IN", filterValues: ["M1088731"]], added)
    }

    @Test
    void "a two-sided run defaults each side to its own primary id expression"() {
        Map run = newRun("Memos against origins", '$.records[*].memoOrigin')
        Map second = propose("EXCLUSION_FILTER", [savedRunId: run.savedRunId, fileSide: "FILE_2"], [filterValues: ["STORE"]])
        assertFalse(second.hadError as boolean, second.errorText as String)
        assertEquals('$.records[*].memoOrigin', storedAfter(second.proposalId).fieldExpression)
        assertEquals('$.records[*].memoOrigin', second.backtest.excludesBy)
        Map first = propose("EXCLUSION_FILTER", [savedRunId: run.savedRunId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        assertEquals(NEW_FIELD, storedAfter(first.proposalId).fieldExpression)
        assertEquals(["PLANNED", "PLANNED"], [second.status, first.status])
    }

    @Test
    void "with no single primary id expression the exclusion is INVALID, never a guess"() {
        Map run = newRun("Memos with no key")
        asSystem(ec) {
            ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", run.compareScopeId).condition("fileSide", "FILE_1")
                    .one().set("primaryIdExpression", null).update()
        }
        Map p = propose("EXCLUSION_FILTER", [savedRunId: run.savedRunId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("INVALID", p.status)
        assertEquals(AuditChangeLevers.NO_PRIMARY_ID_MESSAGE, p.statusMessage)
        assertNull(proposal(p.proposalId).planHash)
        assertEquals([filterValues: ["M1088731"]], storedAfter(p.proposalId), "nothing was filled in")
        assertNull(AuditChangeLevers.primaryIdExpressionOf([run: [sides: [FILE_1: [primaryIdExpression: null, primaryIdExpressions: ['$.a', '$.b']]]]], "FILE_1"),
                "a composite key is no single primary id")
        assertNull(AuditChangeLevers.primaryIdExpressionOf([run: [sides: [FILE_1: [primaryIdExpression: NEW_FIELD]]]], "FILE_2"), "a side the run lacks")
    }

    // ------------------------------------------------------------------ R51: exclusions add to the field's list

    /** The run's FILE_1 exclusion on NEW_FIELD, as config already holds it; its automation synced to it. */
    private void existingFilter(String operator, String values) {
        asSystem(ec) {
            upsert(ec, FILTER, [compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 2L, fieldExpression: NEW_FIELD, operator: operator,
                    filterValues: values, companyUserGroupId: MINE])
        }
        sync(AUTO)
    }

    private Map applied(Map p) {
        Map plan = call("plan#AuditChange", [proposalId: p.proposalId])
        assertEquals("PLANNED", plan.status, plan.statusMessage as String)
        Map out = call("apply#AuditChange", [proposalId: p.proposalId, planHash: plan.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("APPLIED", out.status)
        return plan
    }

    @Test
    void "an exclusion adds its values to the field's existing exclusions"() {
        existingFilter("EXCLUDE_IN", "M1000001,M1000002")
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        assertEquals("PASS", p.provenanceStatus, "the existing values are config; the new one is the human's")
        assertEquals(["M1088731"], p.backtest.adds, "the backtest shows what is added, not the whole list")
        assertEquals(NEW_FIELD, p.backtest.excludesBy)
        Map plan = applied(p)
        assertEquals([fieldExpression: NEW_FIELD, operator: "EXCLUDE_IN", filterValues: ["M1000001", "M1000002", "M1088731"]],
                ((List<Map>) plan.after.filters.FILE_1).find { it.fieldExpression == NEW_FIELD })
        assertEquals([[fieldExpression: '$.records[*].memoOrigin', operator: "INCLUDE_IN", filterValues: "HOTWAX"],
                      [fieldExpression: NEW_FIELD, operator: "EXCLUDE_IN", filterValues: "M1000001,M1000002,M1088731"]], filterRows(),
                "the scope on memoOrigin stands and the earlier exclusions stay excluded")
        assertEquals(filterRows(), automationFilterRows())

        // A second agent exclusion on the same field keeps the first one's value too.
        Map second = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["Voided", "M1088731"]])
        assertEquals(["Voided"], second.backtest.adds, "a value already excluded is not added twice")
        applied(second)
        assertEquals("M1000001,M1000002,M1088731,Voided", filterRows().find { it.fieldExpression == NEW_FIELD }.filterValues)
    }

    @Test
    void "an exclusion of values all already excluded is INVALID NO_CHANGE"() {
        existingFilter("EXCLUDE_IN", "M1000001,M1000002")
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1000002"]])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("INVALID", p.status)
        assertEquals(AuditChangeLevers.NO_CHANGE_MESSAGE, p.statusMessage)
        assertNull(proposal(p.proposalId).planHash)
        assertEquals(before, filterRows())
    }

    @Test
    void "an exclusion never replaces an include scope on its field"() {
        existingFilter("INCLUDE_PREFIX", "M10")
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("INVALID", p.status)
        assertTrue((p.statusMessage as String).startsWith(AuditChangeLevers.EXISTING_FILTER_OPERATOR_PREFIX), p.statusMessage as String)
        assertTrue((p.statusMessage as String).contains("INCLUDE_PREFIX"), "it names the operator: ${p.statusMessage}")
        Map scope = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: '$.records[*].memoOrigin', filterValues: ["Voided"]])
        assertEquals("INVALID", scope.status)
        assertTrue((scope.statusMessage as String).contains("INCLUDE_IN"), scope.statusMessage as String)
        assertEquals(before, filterRows())
        assertEquals(0L, versionCount())
    }

    @Test
    void "an exclusion proposal may not name another operator"() {
        ["INCLUDE_IN", "INCLUDE_PREFIX", "exclude_in"].each { String op ->
            Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [fieldExpression: NEW_FIELD, operator: op, filterValues: ["M1088731"]])
            assertTrue(p.hadError as boolean, op)
            assertTrue((p.errorText as String).contains("EXCLUDE_IN"), p.errorText as String)
        }
        assertEquals(0L, asSystem(ec) { ec.entity.find(PROPOSAL).count() }, "nothing was written")
        assertThrows(IllegalArgumentException) {
            AuditChangeLevers.merge("EXCLUSION_FILTER", AuditChangeLevers.current(ec, "EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"]),
                    [fieldExpression: '$.records[*].memoOrigin', operator: "INCLUDE_IN", filterValues: ["HOTWAX", "STORE"]])
        }
    }

    @Test
    void "reverting an added exclusion restores the field's exact earlier list"() {
        existingFilter("EXCLUDE_IN", "M1000001,M1000002")
        List<Map> before = filterRows()
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        applied(p)
        assertNotEquals(before, filterRows())
        Map r = call("revert#AuditChange", [proposalId: p.proposalId])
        assertFalse(r.hadError as boolean, r.errorText as String)
        assertEquals("PLANNED", r.status, r.statusMessage as String)
        assertEquals([fieldExpression: NEW_FIELD, entry: [fieldExpression: NEW_FIELD, operator: "EXCLUDE_IN", filterValues: ["M1000001", "M1000002"]]],
                storedAfter(r.newProposalId), "the revert carries the exact earlier entry")
        Map out = call("apply#AuditChange", [proposalId: r.newProposalId, planHash: r.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals(before, filterRows(), "[A,B] again, in order")
        assertEquals(filterRows(), automationFilterRows())
        assertEquals("REVERTED", proposal(p.proposalId).status)
    }

    // ------------------------------------------------------------------ R55: a revert never undoes a later change

    private long proposalCount() { asSystem(ec) { ec.entity.find(PROPOSAL).count() } }

    private void refusedStale(Object proposalId) {
        long proposals = proposalCount(), versions = versionCount()
        List<Map> rows = filterRows()
        Map r = call("revert#AuditChange", [proposalId: proposalId])
        assertTrue(r.hadError as boolean, "the revert is refused")
        assertTrue((r.errorText as String).contains(AuditChangePlanner.REVERT_STALE_PREFIX) &&
                (r.errorText as String).contains("changed after proposal ${proposalId} was applied"), r.errorText as String)
        assertEquals(proposals, proposalCount(), "no revert row was written")
        assertEquals(versions, versionCount(), "no version was kept")
        assertEquals(rows, filterRows())
        assertEquals("APPLIED", proposal(proposalId).status)
    }

    private void revertApplied(Object proposalId) {
        Map r = call("revert#AuditChange", [proposalId: proposalId])
        assertFalse(r.hadError as boolean, r.errorText as String)
        assertEquals("PLANNED", r.status, r.statusMessage as String)
        Map out = call("apply#AuditChange", [proposalId: r.newProposalId, planHash: r.planHash])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals("REVERTED", proposal(proposalId).status)
    }

    @Test
    void "reverting an exclusion a later exclusion built on is refused, and newest first restores the list"() {
        existingFilter("EXCLUDE_IN", "M1000001,M1000002")
        List<Map> original = filterRows()
        Map p1 = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        applied(p1)
        Map p2 = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["Voided"]])
        applied(p2)
        assertEquals("M1000001,M1000002,M1088731,Voided", filterRows().find { it.fieldExpression == NEW_FIELD }.filterValues)
        refusedStale(p1.proposalId)

        revertApplied(p2.proposalId)
        assertEquals("M1000001,M1000002,M1088731", filterRows().find { it.fieldExpression == NEW_FIELD }.filterValues)
        revertApplied(p1.proposalId)
        assertEquals(original, filterRows(), "newest first, both reverts land and the list is the original")
        assertEquals(filterRows(), automationFilterRows())
    }

    @Test
    void "a hand edit of the filter after the apply makes its revert refuse"() {
        existingFilter("EXCLUDE_IN", "M1000001,M1000002")
        Map p = propose("EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"], [filterValues: ["M1088731"]])
        applied(p)
        asSystem(ec) {
            ec.entity.find(FILTER).condition([compareScopeId: scopeId, fileSide: "FILE_1", sequenceNum: 2L]).one()
                    .set("filterValues", "M1000001,M1000002,M1088731,M5555555").update()
        }
        sync(AUTO)
        refusedStale(p.proposalId)
    }

    @Test
    void "a later fix text makes reverting the earlier one refuse"() {
        Map f1 = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo"])
        applied(f1)
        Map f2 = propose("FIX_TEXT", [savedRunId: runId, conclusionCode: "CONC_TAC_A"], [fixActionTemplate: "Re-import the memo for {tranId}"])
        applied(f2)
        refusedStale(f1.proposalId)
        assertEquals("Re-import the memo for {tranId}", node(tree(), "CONC_TAC_A").fix, "the later fix stands")
        revertApplied(f2.proposalId)
        revertApplied(f1.proposalId)
        assertEquals("Re-sync the memo", node(tree(), "CONC_TAC_A").fix)
    }

    @Test
    void "an unchanged narrowing or tree change still reverts"() {
        Map target = [auditId: "${MINE}_MC".toString(), checkCode: "credits-open", statementCode: "R1"]
        Map n = propose("STATEMENT_NARROWING", target, [diffTypes: ["FIELD_MISMATCH"]])
        applied(n)
        revertApplied(n.proposalId)
        assertEquals("FINDING", link("R1").diffTypes, "the narrowing is gone")

        Map rows = propose("CONCLUSION_ROWS", [savedRunId: runId], [rows: [
                [conclusionCode: "CONC_TAC_B", fixActionTemplate: "Ask the store again"],
                [conclusionCode: "CONC_TAC_C", bucket: "FINDING", conditions: [[fieldExpression: "status", operator: "IN", checkValue: "Voided"]]]]])
        applied(rows)
        revertApplied(rows.proposalId)
        assertEquals(["CONC_TAC_A", "CONC_TAC_B"], tree()*.conclusion)
        assertEquals("Ask the store", node(tree(), "CONC_TAC_B").fix)
    }

    // ------------------------------------------------------------------ R50: agent text columns hold long text

    /**
     * R50. text-long is VARCHAR(4095) (MoquiDefaultConf), but the agent writes up to 20,000-character messages, 60,000-character
     * tool results and ticket text, and whole lever states. Every such column is text-very-long, so these writes land.
     */
    @Test
    void "agent text columns hold more than 4095 characters"() {
        String conv = "TAC_CONV_LONG"
        String longText = ("Exclude nothing yet; this is a long note. " * 250).take(10_000)
        assertEquals(10_000, longText.length())
        asSystem(ec) {
            upsert(ec, "darpan.agent.AgentConversation", [conversationId: conv, companyUserGroupId: MINE, userId: USER,
                    auditId: "${MINE}_MC".toString(), createdDate: FROM])
            upsert(ec, "darpan.agent.AgentMessage", [messageId: "TAC_LONG_USER", conversationId: conv, companyUserGroupId: MINE, sequenceNum: 1,
                    kind: "USER", contentJson: groovy.json.JsonOutput.toJson([[type: "text", text: longText]])])
            upsert(ec, "darpan.agent.AgentMessage", [messageId: "TAC_LONG_TOOL", conversationId: conv, companyUserGroupId: MINE, sequenceNum: 2,
                    kind: "TOOL_RESULT", contentJson: groovy.json.JsonOutput.toJson([text: longText])])
        }
        def stored = asSystem(ec) { ec.entity.find("darpan.agent.AgentMessage").condition("messageId", "TAC_LONG_TOOL").useCache(false).one() }
        assertTrue((stored.contentJson as String).length() > 10_000, "the whole tool result is kept")

        Map ticket = call("create#BrainChangeTicket", [conversationId: conv, category: "FIX_WORDING", verbatimText: longText])
        assertFalse(ticket.hadError as boolean, ticket.errorText as String)
        def ticketRow = asSystem(ec) { ec.entity.find("darpan.agent.BrainChangeTicket").condition("ticketId", ticket.ticketId).useCache(false).one() }
        assertEquals(longText, ticketRow.verbatimText)

        // A tree whose state is well over 4 KB, so the plan's beforeJson is too.
        String fix = "Re-sync the memo and check the store " * 27
        List<Map> conditions = ["status", "memoOrigin", "tranId"].collect { String f ->
            [field: f, operator: "NOT_BLANK", checkLabel: ("${f} is present on the memo " * 7).take(200).trim()] as Map
        }
        Map tree = ec.service.sync().name("facade.RunConclusionFacadeServices.save#RunConclusions").parameters([savedRunId: runId,
                conclusions: ["CONC_TAC_A", "CONC_TAC_B", "CONC_TAC_C"].withIndex().collect { String code, int i ->
                    [key: "${i + 1}".toString(), conclusion: code, bucket: "FINDING", fix: fix.take(1000).trim(),
                     question: ("Is the memo still open in the store " * 8).take(255).trim(), conditions: conditions]
                }]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertNotNull(tree)
        ec.message.clearAll()
        Map p = call("create#AuditChangeProposal", [conversationId: conv, kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_A"],
                after: [fixActionTemplate: "Re-import the memo"], reasonText: "test", evidence: [notes: [longText]]])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        def row = proposal(p.proposalId)
        assertTrue((row.beforeJson as String).length() > 4096, "beforeJson is ${(row.beforeJson as String).length()} characters")
        assertTrue((row.evidenceJson as String).length() > 10_000)
    }

    private void setRule(Long sequenceNum, Map fields) {
        asSystem(ec) {
            ec.entity.find("darpan.rule.RuleSetConclusionRule").condition("compareScopeId", scopeId).condition("sequenceNum", sequenceNum)
                    .one().setAll(fields).update()
        }
    }

    // ------------------------------------------------------------------ helpers

    private Map propose(String kind, Map target, Map after) {
        return call("create#AuditChangeProposal", [conversationId: CONV, kind: kind, target: target, after: after,
                reasonText: "test", evidence: [findings: []]])
    }

    private Map personParams(List<String> values, String words) {
        return [kind: "EXCLUSION_FILTER", target: [savedRunId: runId, fileSide: "FILE_1"], after: [fieldExpression: NEW_FIELD, filterValues: values],
                personWords: words, reasonText: "test"]
    }

    private Map personPropose(List<String> values, String words) {
        Map p = AuditChangePlanner.createForPerson(ec, "EXCLUSION_FILTER", [savedRunId: runId, fileSide: "FILE_1"],
                [fieldExpression: NEW_FIELD, filterValues: values], "test", words, null, [findings: []])
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
        return p
    }

    private Map personApply(String proposalId, String hash, List<String> confirmedIds) {
        Map out = AuditChangePlanner.apply(ec, proposalId, hash, confirmedIds) ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearAll()
        return result
    }

    private Map call(String verbNoun, Map params = [:]) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearAll()
        return result
    }

    private def proposal(Object id) {
        return asSystem(ec) { ec.entity.find(PROPOSAL).condition("proposalId", id).useCache(false).one() }
    }

    private List<Map> filterRows() {
        return asSystem(ec) {
            ec.entity.find(FILTER).condition("compareScopeId", scopeId).condition("fileSide", "FILE_1").orderBy("sequenceNum")
                    .useCache(false).list().collect { [fieldExpression: it.fieldExpression, operator: it.operator, filterValues: it.filterValues] as Map }
        }
    }

    private Map sourceRow() {
        return asSystem(ec) {
            def s = ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", scopeId).condition("fileSide", "FILE_1")
                    .useCache(false).one()
            ["systemEnumId", "sourceTypeEnumId", "systemMessageRemoteId", "sourceConfigId", "sourceConfigType",
             "fileTypeEnumId", "schemaFileName", "recordRootExpression", "primaryIdExpression", "duplicateKeyHandling",
             "extractParametersJson"].collectEntries { [(it): s.get(it)] }
        }
    }

    private List<Map> filterRowsOf(String scope, String side) {
        return asSystem(ec) {
            ec.entity.find(FILTER).condition("compareScopeId", scope).condition("fileSide", side).orderBy("sequenceNum")
                    .useCache(false).list().collect { [fieldExpression: it.fieldExpression, operator: it.operator, filterValues: it.filterValues] as Map }
        }
    }

    private List<Map> automationFilterRowsOf(String automationId, String side) {
        return asSystem(ec) {
            ec.entity.find(AUTO_FILTER).condition("automationId", automationId).condition("fileSide", side).orderBy("sequenceNum")
                    .useCache(false).list().collect { [fieldExpression: it.fieldExpression, operator: it.operator, filterValues: it.filterValues] as Map }
        }
    }

    private void sync(String automationId) {
        ec.service.sync().name("facade.ReconciliationFacadeServices.sync#Automation").parameters([automationId: automationId]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
    }

    private void setPermission(String permissionGroupId) {
        ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME)
                .condition("tenantUserGroupId", MINE).condition("userId", USER).deleteAll()
        upsert(ec, TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: MINE, userId: USER,
                permissionUserGroupId: permissionGroupId, fromDate: FROM])
    }

    private List<Map> automationFilterRows() {
        return asSystem(ec) {
            ec.entity.find(AUTO_FILTER).condition("automationId", AUTO).condition("fileSide", "FILE_1").orderBy("sequenceNum")
                    .useCache(false).list().collect { [fieldExpression: it.fieldExpression, operator: it.operator, filterValues: it.filterValues] as Map }
        }
    }

    private def link(String statementCode) {
        return asSystem(ec) {
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", "TAC_CHK")
                    .condition("statementId", "${MINE}_${statementCode}".toString()).useCache(false).list().find()
        }
    }

    private Map expectedTarget() {
        return [auditId: "${MINE}_MC".toString(), checkCode: "credits-open"]
    }

    /** The run's conclusion rules (RuleSetConclusionRule), read as system. */
    private List ruleRows() {
        return asSystem(ec) {
            ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("compareScopeId", scopeId).orderBy("sequenceNum").useCache(false).list()
        }
    }

    /** {conclusionEnumId: outcome} of the run's rules. */
    private Map ruleOutcomes() {
        return ruleRows().collectEntries { [(it.conclusionEnumId as String): it.outcome as String] }
    }

    private List<Map> tree() {
        Map out = ec.service.sync().name("facade.RunConclusionFacadeServices.get#RunConclusions").parameters([savedRunId: runId]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        ec.message.clearAll()
        return (List<Map>) out.conclusions.conclusions
    }

    private static Map node(List<Map> nodes, String code) {
        return nodes.find { it.conclusion == code }
    }

    private long versionCount() {
        return asSystem(ec) { ec.entity.find(VERSION).condition("companyUserGroupId", MINE).count() }
    }

    private void actAs(String tenant) {
        assertTrue(ec.user.internalLoginUser(USERNAME), "could not log in")
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, tenant)
        TenantAccessSupport.syncUserContext(ec)
        ec.message.clearAll()
    }

    /** Async pending marks from earlier saves land before a test looks. */
    private void settle() {
        sleep(1000)
    }

    // ------------------------------------------------------------------ DAR-OPS-034 helpers

    /** The LOOP session as isLoopCliSession reads it (its shared-map memo); loopOff removes it. */
    private void loopOn() { CliAuthSupport.sharedMap(ec).put(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY, true) }

    /** Loop settings rows by short name (enabled, tenants, dailyCap, kinds, maxRecaused); loopOff deletes them. */
    private void loopSettings(Map<String, String> values) {
        Map<String, String> keys = [enabled: LoopApplyPolicy.ENABLED, tenants: LoopApplyPolicy.TENANTS, dailyCap: LoopApplyPolicy.DAILY_CAP,
                                    kinds: LoopApplyPolicy.KINDS, maxRecaused: LoopApplyPolicy.MAX_RECAUSED]
        asSystem(ec) { values.each { String k, String v -> upsert(ec, DarpanSettings.ENTITY, [settingKey: keys[k], settingValue: v]) } }
        DarpanSettings.expire()
    }

    /** A FIX_TEXT on CONC_TAC_A proposed through the facade, by a loop (LOOP session) or a person. */
    private Map loopFixText(boolean asLoop) {
        if (asLoop) loopOn() else CliAuthSupport.sharedMap(ec)?.remove(CliAuthSupport.LOOP_CLI_SESSION_CONTEXT_KEY)
        Map p = call("propose#AuditChange", [kind: "FIX_TEXT", target: [savedRunId: runId, conclusionCode: "CONC_TAC_A"],
                after: [fixActionTemplate: "Re-import the memo for {tranId}"], personWords: "loop: the memo needs a re-import", reasonText: "test"])
        assertFalse(p.hadError as boolean, p.errorText as String)
        assertEquals("PLANNED", p.status, p.statusMessage as String)
        return p
    }

    /** Applies as a LOOP session with the plan's own hash. */
    private Map loopApply(String proposalId, List confirmedIds = null) {
        loopOn()
        String hash = (call("get#AuditChangeProposal", [proposalId: proposalId]).proposal as Map).planHash
        return call("apply#AuditChange", [proposalId: proposalId, planHash: hash] + (confirmedIds ? [confirmedIds: confirmedIds] : [:]))
    }
}
