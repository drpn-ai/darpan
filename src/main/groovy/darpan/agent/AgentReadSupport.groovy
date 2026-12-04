package darpan.agent

import darpan.audit.AuditAutomationSupport
import darpan.audit.AuditRecordFacts
import darpan.audit.AuditReportGraph
import darpan.audit.AuditSettingsSupport
import darpan.conclusion.brain.BrainConclude
import darpan.conclusion.brain.BrainEngine
import darpan.datasource.DataDefinedExtract
import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.ReconciliationSavedRunSupport
import darpan.knowledge.KnowledgeSupport
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import darpan.reconciliation.conclusion.ConclusionCatalogSupport
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-159. The reads behind the embedded agent's tools (facade.AgentReadFacadeServices). Every read is of the signed-in
 * user's ACTIVE tenant, taken from the session: no method here takes a tenant id from a caller, and each tenant-owned find
 * also names companyUserGroupId (the entity filter is skipped when authz is off). Another tenant's finding reads as missing.
 */
class AgentReadSupport {

    static final int MAX_LOOKALIKES = 10
    static final int DEFAULT_LOOKALIKES = 10
    static final String CATALOG = "darpan.agent.AgentReadCatalog"
    private static final String WHY = "agent read: explicit companyUserGroupId condition applied"
    /** The only knowledge audience the customer-facing agent reads (team and dev entries never reach it). */
    static final String AGENT_AUDIENCE = "agent"
    static final int MAX_KNOWLEDGE_HINTS = 3
    private static final Logger logger = LoggerFactory.getLogger(AgentReadSupport)

    // ---------------------------------------------------------------- look-alikes

    /**
     * [byCause, byState, sameCause, controls] of one finding, or null (with an error) when the finding is not the active tenant's.
     * The counts cover every other finding of the check; each list holds at most limit rows. A condition that is the same on
     * every row is left out of the rows.
     */
    static Map lookalikes(def ec, String findingId, Object limitValue) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!tenantId || !AuditReportGraph.ownsFinding(ec, tenantId, findingId)) {
            ec.message.addError("Finding ${findingId} was not found".toString())
            return null
        }
        int limit = clamp(limitValue, DEFAULT_LOOKALIKES, MAX_LOOKALIKES)
        def base = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", findingId, tenantId, WHY)
        String conclusion = base.conclusionEnumId as String
        def sameCause = findings(ec, tenantId, base.checkId as String)
                .condition(ec.entity.conditionFactory.makeCondition("conclusionEnumId", EntityCondition.EQUALS, conclusion ?: null))
                .condition("findingId", EntityCondition.NOT_EQUAL, findingId).orderBy("findingId").limit(limit).list()
        EntityCondition different = conclusion == null
                ? ec.entity.conditionFactory.makeCondition("conclusionEnumId", EntityCondition.NOT_EQUAL, null)
                : ec.entity.conditionFactory.makeCondition([
                        ec.entity.conditionFactory.makeCondition("conclusionEnumId", EntityCondition.NOT_EQUAL, conclusion),
                        ec.entity.conditionFactory.makeCondition("conclusionEnumId", EntityCondition.EQUALS, null)], EntityCondition.OR)
        def controls = findings(ec, tenantId, base.checkId as String).condition(different).orderBy("findingId").limit(limit).list()
        Map<String, String> stateWords = enumWords(ec, "AuditFindingState")
        Map<String, Integer> byCause = new TreeMap<String, Integer>()
        Map<String, Integer> byState = new TreeMap<String, Integer>()
        findings(ec, tenantId, base.checkId as String).condition("findingId", EntityCondition.NOT_EQUAL, findingId)
                .selectField("conclusionEnumId").selectField("stateEnumId").list().each { def f ->
            String cause = (f.conclusionEnumId as String) ?: "none"
            String state = stateWords.get(f.stateEnumId as String) ?: (f.stateEnumId as String)
            byCause.put(cause, (byCause.get(cause) ?: 0) + 1)
            byState.put(state, (byState.get(state) ?: 0) + 1)
        }
        Map<String, String> statementCodes = [:]
        Closure row = { def f ->
            String statementId = f.statementId as String
            if (!statementCodes.containsKey(statementId)) {
                statementCodes.put(statementId, TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditStatement", "statementId", statementId, tenantId, WHY)?.statementCode as String)
            }
            List<Map> checks = ec.entity.find("darpan.audit.AuditFindingCondition").condition("companyUserGroupId", tenantId)
                    .condition("findingId", f.findingId).orderBy("sequenceNum").useCache(false).list()
                    .collect { [label: it.label, passed: it.passed == "Y", value: AgentRedaction.safeValue(it.checkValue ?: null)] as Map }
            [findingId: f.findingId, recordKey: AgentRedaction.safeValue(f.recordKey), state: stateWords.get(f.stateEnumId as String) ?: f.stateEnumId,
             conclusionCode: f.conclusionEnumId, statementCode: statementCodes.get(statementId), conditionValues: checks] as Map
        }
        List<Map> sameRows = sameCause.collect(row)
        List<Map> controlRows = controls.collect(row)
        dropSharedConditions(sameRows + controlRows)
        return [byCause: byCause, byState: byState, sameCause: sameRows, controls: controlRows]
    }

    /** Removes from every row each condition (label, passed, value) that all rows share; with fewer than two rows nothing is shared. */
    private static void dropSharedConditions(List<Map> rows) {
        if (rows.size() < 2) return
        List<Map> shared = (rows[0].conditionValues as List<Map>).findAll { Map c -> rows.every { Map r -> (r.conditionValues as List<Map>).contains(c) } }
        if (!shared) return
        rows.each { Map r -> r.put("conditionValues", (r.conditionValues as List<Map>).findAll { Map c -> !shared.contains(c) }) }
    }

    private static def findings(def ec, String tenantId, String checkId) {
        return TenantScopedFinder.findGlobalUnscoped(ec, "darpan.audit.AuditFinding", WHY)
                .condition("companyUserGroupId", tenantId).condition("checkId", checkId).useCache(false)
    }

    // ---------------------------------------------------------------- brain catalog

    /** Conclusions, rules and the active tenant's statements, each list sorted so two calls give the same bytes. */
    static Map brainCatalog(def ec) { return brainCatalog(ec, null) }

    /**
     * DAR-BE-216. With a findingId the conclusions are only the causes the finding's run can reach (the conclusion rules of its
     * compare scope) and the statements only those of the finding's audit. Null (with an error) when the finding is not the
     * active tenant's. Without one the catalog is the active tenant's whole.
     */
    static Map brainCatalog(def ec, String findingId) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        String auditId = null
        Set<String> runCauses = null
        if (findingId) {
            def finding = tenantId ? TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", findingId, tenantId, WHY) : null
            def statement = finding == null ? null : TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditStatement", "statementId", finding.statementId, tenantId, WHY)
            if (statement == null) {
                ec.message.addError("Finding ${findingId} was not found".toString())
                return null
            }
            auditId = statement.auditId as String
            def check = finding.checkId == null ? null : TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditCheck", "checkId", finding.checkId, tenantId, WHY)
            runCauses = new HashSet<String>()
            Map resolved = check?.savedRunId ? ReconciliationSavedRunSupport.resolveRuleSetRun(ec, check.savedRunId as String) : null
            if (resolved?.compareScope != null) {
                // Read as the active tenant, like RunConclusionStep.scopeRules, rather than trusting the scope's gate alone.
                TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetConclusionRule")
                        .condition("compareScopeId", resolved.compareScope.compareScopeId).useCache(false).list()
                        .each { runCauses.add(it.conclusionEnumId as String) }
            }
        }
        List<Map> conclusions = ConclusionCatalogSupport.catalog(ec).findAll { Map c -> runCauses == null || runCauses.contains(c.id as String) }
                .collect { Map c -> [id: c.id, label: c.label, own: c.own] as Map }
                .sort { Map a, Map b -> (a.id as String) <=> (b.id as String) }
        Map<String, Map<String, Object>> meta = BrainEngine.forPacks(BrainConclude.PILOT_PACKS).ruleMetadata()
        List<Map> rules = meta.keySet().sort().collect { String name ->
            Map<String, Object> m = meta.get(name)
            [name: name, concludes: text(m.concludes), rank: text(m.rank), asks: text(m.asks)] as Map
        }
        List<Map> statements = []
        if (tenantId) {
            Map<String, String> checkCodeById = [:]
            ec.entity.find("darpan.audit.AuditCheck").condition("companyUserGroupId", tenantId).useCache(false).list()
                    .each { checkCodeById.put(it.checkId as String, it.checkCode as String) }
            Map<String, List<String>> checksByStatement = [:].withDefault { [] }
            ec.entity.find("darpan.audit.AuditStatementCheck").condition("companyUserGroupId", tenantId).useCache(false).list()
                    .each { checksByStatement[it.statementId as String] << checkCodeById.get(it.checkId as String) }
            Map<String, String> auditCodes = [:]
            ec.entity.find("darpan.audit.Audit").condition("companyUserGroupId", tenantId).useCache(false).list()
                    .each { auditCodes.put(it.auditId as String, it.auditCode as String) }
            def statementFind = ec.entity.find("darpan.audit.AuditStatement").condition("companyUserGroupId", tenantId).useCache(false)
            if (auditId) statementFind.condition("auditId", auditId)
            statements = statementFind.list()
                    .collect { [statementCode: it.statementCode, audit: auditCodes.get(it.auditId as String), text: it.statementText,
                                checkCodes: (checksByStatement[it.statementId as String] as List<String>).findAll { it }.unique().sort()] as Map }
                    .sort { Map a, Map b -> ((a.audit ?: "") as String) <=> ((b.audit ?: "") as String) ?: (a.statementCode as String) <=> (b.statementCode as String) }
        }
        return [conclusions: conclusions, rules: rules, statements: statements]
    }

    // ---------------------------------------------------------------- one record by key

    /** The one record the catalog's read finds for key, redacted, or null (with an error). Writes no file. */
    static Map inspect(def ec, String readId, String key) {
        def entry = readId ? ec.entity.find(CATALOG).condition("readId", readId).useCache(false).one() : null
        if (entry == null) { ec.message.addError("Unknown read ${readId}".toString()); return null }
        String trimmed = key?.trim()
        if (!trimmed) { ec.message.addError("Give the key to look up."); return null }
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!tenantId) { ec.message.addError("No active tenant."); return null }

        Map connector = ec.entity.find(SourceSystemConnectorSupport.ENTITY_NAME).condition("dataSourceDefinitionId", entry.definitionId)
                .useCache(false).orderBy("systemEnumId").list().collect { SourceSystemConnectorSupport.resolve(ec, it.systemEnumId as String) }
                .find { it != null }
        if (connector == null) { ec.message.addError("Read ${readId} has no endpoint on this installation.".toString()); return null }
        String configType = connector.expectedSourceConfigType as String
        Map<String, String> type = SharedConfigAccessSupport.configType(configType)
        // OC160 (Aditi 2026-11-28, R25): a lookup is a fresh query, so it runs only on a connection the tenant owns, never
        // on one another tenant shared.
        Object config = type == null ? null : SharedConfigAccessSupport.listAccessibleConfigRows(ec, configType).find { row ->
            AgentQuerySupport.requireOwnedConnection(ec, row.get("companyUserGroupId")) == null &&
                    "N" != row.get("isActive")?.toString()?.toUpperCase() &&
                    darpan.reconciliation.automation.SourceEndpointAccessSupport.isEndpointEnabled(ec, configType, row.get(type.pkField) as String, connector.systemEnumId as String)
        }
        if (config == null) { ec.message.addError("Your tenant has no connection for ${entry.systemCode}.".toString()); return null }

        Set<String> allowed = (entry.allowedFields as String).split(",").collect { it.trim() }.findAll { it } as LinkedHashSet<String>
        Map context = [systemEnumId: connector.systemEnumId, sourceConfigId: config.get(type.pkField), lookupKeys: [trimmed],
                       lookupKeyField: entry.lookupKeyField, keepRecordFields: new ArrayList<String>(allowed),
                       companyUserGroupId: tenantId, returnRecords: true]
        DataDefinedExtract.run(ec, context)
        List errors = (List) (context.errors ?: [])
        if (errors) { errors.each { ec.message.addError(it.toString()) }; return null }
        List<Map> records = (List<Map>) (context.records ?: [])
        return [record: records ? AgentRedaction.redactRecord(records[0], allowed) : null, found: !records.isEmpty(),
                recordKind: entry.recordKind, systemCode: entry.systemCode]
    }

    // ---------------------------------------------------------------- knowledge

    // DAR-BE-161. Every knowledge read here names the agent audience: a team or dev entry never reaches the agent, and a
    // key of one reads exactly like a key that does not exist.

    /** Agent-audience entries of the product tier and the active tenant matching words, best first; system and kind optional. */
    static List<Map> searchKnowledge(def ec, String words, String system, String kind, Object limitValue) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        Map result = KnowledgeSupport.search(ec, tenantId, words, blankToNull(system), blankToNull(kind), clamp(limitValue, 8, 25), AGENT_AUDIENCE)
        return (List<Map>) result.hits
    }

    /** The agent-audience entries the agent may open, by key, without bodies: [key, tier, title, systems, kind]. */
    static List<Map> listKnowledge(def ec, String system, String kind) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        return KnowledgeSupport.catalog(ec, tenantId, blankToNull(system), blankToNull(kind), AGENT_AUDIENCE)
                .collect { Map e -> [key: e.key, tier: e.tier, title: e.title, systems: e.systems, kind: e.kind] as Map }
    }

    /**
     * One agent-audience entry whole: [key, tier, title, body, systems, kind, tags, reviewBy]. Null (with a not-found error)
     * when the key is unknown, the entry is meant for another reader, or it is past its review date (search and list hide
     * those too); all read the same, so no team or dev key leaks.
     */
    static Map getKnowledge(def ec, String key) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        Map entry = KnowledgeSupport.entry(ec, tenantId, key)
        if (entry == null || entry.audience != AGENT_AUDIENCE || pastReview(entry.reviewBy as String)) {
            ec.message.addError("Knowledge entry ${key?.trim()} was not found".toString())
            return null
        }
        return [key: entry.key, tier: entry.tier, title: entry.title, body: entry.body, systems: entry.systems, kind: entry.kind,
                tags: entry.tags, reviewBy: entry.reviewBy]
    }

    /**
     * Up to three agent-audience entries [key, title] that fit a finding, from one search of its check, statement, rule and
     * conclusion codes. Never fails the finding read: a knowledge failure logs a warning and gives no hints.
     */
    static List<Map> knowledgeHints(def ec, Map finding) {
        return knowledgeHints(finding) { String words ->
            KnowledgeSupport.search(ec, TenantAccessSupport.currentActiveTenantUserGroupId(ec), words, null, null, MAX_KNOWLEDGE_HINTS, AGENT_AUDIENCE)
        }
    }

    /** As knowledgeHints(ec, finding), with the search given (words to a KnowledgeSupport.search result). */
    static List<Map> knowledgeHints(Map finding, Closure<Map> search) {
        String words = hintWords(finding)
        if (!words) return []
        try {
            List<Map> hits = (List<Map>) (search.call(words)?.hits ?: [])
            return hits.take(MAX_KNOWLEDGE_HINTS).collect { Map h -> [key: h.key, title: h.title] as Map }
        } catch (Exception e) {
            logger.warn("Knowledge hints for finding ${findingIdOf(finding)} failed; the finding is read without them: ${e.class.simpleName}".toString(), e)
            return []
        }
    }

    /** The words a finding's hints search for: its check id and label, statement code, evidence rule and conclusion code. */
    static String hintWords(Map finding) {
        Map f = findingBody(finding)
        if (f == null) return null
        List<Object> parts = [at(f, "check", "id"), at(f, "check", "label"), at(f, "statement", "id"), at(f, "evidence", "rule"),
                              at(f, "diagnosis", "conclusion", "code")]
        String words = parts.findAll { it != null }.collect { it.toString().trim() }.findAll { it }.unique().join(" ")
        return words ?: null
    }

    private static Map findingBody(Map finding) {
        return finding?.get("finding") instanceof Map ? (Map) finding.get("finding") : finding
    }

    private static Object findingIdOf(Map finding) { return findingBody(finding)?.get("id") }

    private static Object at(Map m, String... path) {
        Object v = m
        for (String k in path) { v = v instanceof Map ? ((Map) v).get(k) : null }
        return v
    }

    /** Past its review date as search and list judge it (reviewBy before today); a date that does not parse is past. */
    private static boolean pastReview(String reviewBy) {
        try {
            return !reviewBy || java.time.LocalDate.parse(reviewBy).isBefore(java.time.LocalDate.now())
        } catch (java.time.format.DateTimeParseException ignored) {
            return true
        }
    }

    private static String blankToNull(String value) { return value?.trim() ?: null }

    // ---------------------------------------------------------------- helpers

    private static Map<String, String> enumWords(def ec, String enumTypeId) {
        return ec.entity.find("moqui.basic.Enumeration").condition("enumTypeId", enumTypeId).useCache(true).list()
                .collectEntries { [(it.enumId as String): ((it.description ?: it.enumId) as String).toLowerCase()] }
    }

    private static int clamp(Object value, int fallback, int max) {
        int n = value == null ? fallback : (value as Integer)
        return Math.max(1, Math.min(n, max))
    }

    private static String text(Object v) { v?.toString()?.replaceAll(/^"|"$/, "")?.trim() }

    /**
     * The run a finding's check reads and the system on each side: [savedRunId, sides: [FILE_1: [system, endpoint], ...]],
     * system as the finding's records name it (AuditRecordFacts.systemKey: NetSuite, Shopify, OMS), endpoint the side's
     * systemEnumId. An exclusion names its side as FILE_1 or FILE_2, and the finding's records name only systems, so this is
     * what lets the agent pick the side. Null when the finding or its check is not the active tenant's, or the check has
     * no run that resolves.
     */
    static Map findingRun(def ec, String findingId) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!tenantId || !findingId) return null
        def finding = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", findingId, tenantId, WHY)
        if (finding?.checkId == null) return null
        def check = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditCheck", "checkId", finding.checkId, tenantId, WHY)
        return check?.savedRunId ? runSides(ec, check.savedRunId as String) : null
    }

    /**
     * DAR-BE-215. What one finding's audit tells the agent: [audit: [name], schedule: [active, time, timeZone], statement: [code, text],
     * check: [id, label], run], and no other statement or check of the audit. Null (with an error) when the finding is not the active
     * tenant's. run is empty when the check has no run that resolves.
     */
    static Map auditScope(def ec, String findingId) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        def finding = tenantId && findingId ? TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditFinding", "findingId", findingId, tenantId, WHY) : null
        def statement = finding == null ? null : TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditStatement", "statementId", finding.statementId, tenantId, WHY)
        def audit = statement == null ? null : TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.Audit", "auditId", statement.auditId, tenantId, WHY)
        if (audit == null) {
            ec.message.addError("Finding ${findingId} was not found".toString())
            return null
        }
        def check = finding.checkId == null ? null : TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.AuditCheck", "checkId", finding.checkId, tenantId, WHY)
        Map settings = AuditSettingsSupport.settings(ec, tenantId, audit.getMap())
        Map schedule = settings.schedule as Map
        Map own = (settings.statements as List<Map>).find { it.id == statement.statementId }
        Map ownCheck = check == null ? null : (own?.checks as List<Map>)?.find { it.id == check.checkCode }
        return [audit    : [name: audit.auditName],
                schedule : [active: schedule.active, time: schedule.time, timeZone: schedule.timeZone],
                statement: [code: statement.statementCode, text: statement.statementText],
                check    : ownCheck == null ? null : [id: ownCheck.id, label: ownCheck.label],
                run      : (check?.savedRunId ? runSides(ec, check.savedRunId as String) : null) ?: [:]]
    }

    /** The active tenant's run and the system on each of its sides (see {@link #findingRun}); null when it does not resolve. */
    /**
     * DAR-UI-176. The run a run results page is on, for the agent: [savedRunId, runName, sides, runResultId]. The saved run
     * resolves tenant-scoped (resolveRuleSetRun); the run result, when named, must be the active tenant's own and of that saved
     * run. Null when either is not found, so another tenant's run or result reads as missing.
     */
    static Map runScope(def ec, String savedRunId, String runResultId) {
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!tenantId || !savedRunId) return null
        if (runResultId && runResult(ec, tenantId, savedRunId, runResultId) == null) return null
        Map resolved = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId)
        Map savedRun = (Map) resolved.savedRun
        // A result of the tenant's names its saved run, which may be an automation's mapping rather than a rule set: the run
        // then has no sides to give, but it is still the tenant's.
        if (savedRun == null && !runResultId) return null
        Map sides = savedRun == null ? [:] : (Map) (runSides(ec, savedRunId)?.sides ?: [:])
        return [savedRunId: savedRunId, runName: savedRun?.runName, sides: sides, runResultId: runResultId].findAll { it.value != null }
    }

    /**
     * DAR-UI-176. What get#AgentRunRecord gives: [run: runScope, result: [runResultId, windowStart, windowEnd, windowTimeZone],
     * record: the open record (AgentRedaction.agentRunRecordView) or null when none is named, the result file is gone, or no
     * record has that id]. Null with an error when the run or result is not the active tenant's.
     */
    static Map runRecord(def ec, String savedRunId, String runResultId, String recordKey) {
        Map scope = runScope(ec, savedRunId, runResultId)
        if (scope == null) {
            ec.message.addError("Run ${runResultId ?: savedRunId} was not found".toString())
            return null
        }
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        def result = runResultId ? runResult(ec, tenantId, savedRunId, runResultId) : null
        Map resultView = result == null ? null : [runResultId: runResultId, windowStart: result.windowStartDate?.toString(),
                windowEnd: result.windowEndDate?.toString(), windowTimeZone: result.windowTimeZone].findAll { it.value != null }
        return [run: scope, result: resultView, record: result != null && recordKey ? readRunRecord(ec, result, recordKey) : null]
    }

    private static def runResult(def ec, String tenantId, String savedRunId, String runResultId) {
        def row = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT, "reconciliationRunResultId",
                runResultId, tenantId, WHY)
        return row != null && row.savedRunId == savedRunId ? row : null
    }

    /**
     * The record through the run page's own read (search by id, every state and bucket); its errors stay out of the caller's,
     * and it runs in its own transaction, so a gone result file does not mark the caller's rollback-only.
     */
    private static Map readRunRecord(def ec, def result, String recordKey) {
        String fileName = DataManagerSupport.relativeStamp(ec, result.resultDataManagerPath)
        if (!fileName) return null
        ec.message.pushErrors()
        try {
            Map out = ec.service.sync().name("facade.ReconciliationFacadeServices.get#GeneratedOutputDifferences").requireNewTransaction(true)
                    .parameters([fileName: fileName, pageIndex: 0, pageSize: 50, buckets: "", ruleFilterKey: "all", search: recordKey,
                                 includeFacets: false, state: "all"]).call()
            if (ec.message.hasError()) return null
            return AgentRedaction.agentRunRecordView((List<Map>) out?.differences, recordKey)
        } catch (Exception e) {
            logger.warn("Run record ${recordKey} of run result ${result.reconciliationRunResultId} could not be read".toString(), e)
            return null
        } finally {
            ec.message.clearErrors()
            ec.message.popErrors()
        }
    }

    static Map runSides(def ec, String savedRunId) {
        Map resolved = ReconciliationSavedRunSupport.resolveRuleSetRun(ec, savedRunId)
        if (resolved.error || resolved.savedRun == null) return null
        Map sides = new TreeMap()
        ((Map) resolved.sourceBySide).each { Object side, Object source ->
            String endpoint = source?.get("systemEnumId") as String
            sides[side as String] = [system: AuditRecordFacts.systemKey(AuditAutomationSupport.rootSystem(endpoint)), endpoint: endpoint]
        }
        return [savedRunId: savedRunId, sides: sides]
    }
}
