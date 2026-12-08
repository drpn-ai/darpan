package darpan.reconciliation.conclusion

import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import groovy.json.JsonOutput
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static darpan.common.ValueSupport.normalize

/**
 * DAR-UI-064. A run's conclusion tree, read and written from the app: which DarpanConclusion names a finding, by
 * conditions on either side's record (gorjana R16 "cancelled in HotWax, RMA still open", R8 "no order, not synced").
 * Until this the only writer was the lifecycle builder (LifecycleSupport.saveConclusions, FILE_1 / FINDING only, and only
 * for a lifecycle); every audit check's tree arrived by data load.
 *
 * <p>Saving replaces the run's whole tree, like the lifecycle's: a list in order, each node naming its parent by an
 * earlier node's key; the first root that applies and holds names the record, then its children refine it (DAR-BE-063,
 * at most three levels). Everything the conclude step would misread is refused, in words, before anything is written.</p>
 */
class RunConclusionAuthoringSupport {

    private static final Logger logger = LoggerFactory.getLogger(RunConclusionAuthoringSupport.class)

    static final String RULE = "darpan.rule.RuleSetConclusionRule"
    static final String CONDITION = "darpan.rule.RuleSetConclusionCondition"
    /** Every bucket RunConclusionSupport.bucketOf concludes a row in, so a top-level rule can apply to any of them. */
    static final List<String> BUCKETS = ["MISSING_FROM_FILE_1", "MISSING_FROM_FILE_2", "RULE", "DUPLICATE_IN_FILE_1",
                                         "DUPLICATE_IN_FILE_2", "DUPLICATE_IN_FILE_1_PAIRED", "DUPLICATE_IN_FILE_2_PAIRED",
                                         "FINDING"].asImmutable()
    static final List<String> OPERATORS = ["IN", "NOT_IN", "STARTS_WITH_ANY", "NOT_STARTS_WITH_ANY", "GT", "LT", "GT_ZERO",
                                           "WITHIN_HOURS", "BLANK", "NOT_BLANK"].asImmutable()
    /** Operators that read a list of values from the condition (comma-joined in conditionValues, so none may hold a comma). */
    private static final List<String> LIST_OPERATORS = ["IN", "NOT_IN", "STARTS_WITH_ANY", "NOT_STARTS_WITH_ANY"].asImmutable()
    private static final List<String> NUMBER_OPERATORS = ["GT", "LT", "WITHIN_HOURS"].asImmutable()
    static final List<String> PRESENCE = ["ANY", "KEPT", "EXCLUDED", "ABSENT"].asImmutable()
    static final List<String> KEY_SCOPES = ["FULL", "FIRST_FIELD"].asImmutable()
    static final List<String> QUANTIFIERS = ["ALL", "ANY"].asImmutable()
    static final int MAX_DEPTH = 3
    /** DAR-BE-448: the root systems a cause's fix is made in, as a check's (AuditCheckAuthoringSupport.FIX_WHERE). */
    static final List<String> FIX_WHERE = darpan.audit.AuditCheckAuthoringSupport.FIX_WHERE

    /** The run's tree in order, and what a node may name: the conclusion catalog and the condition vocabulary. */
    static Map<String, Object> get(def ec, String savedRunId) {
        def scope = scopeFor(ec, savedRunId)
        if (scope == null) return null
        String compareScopeId = scope.compareScopeId as String
        List rules = TenantScopedFinder.findTenantScoped(ec, RULE).condition("compareScopeId", compareScopeId)
                .orderBy("sequenceNum").useCache(false).list()
        List conditions = TenantScopedFinder.findTenantScoped(ec, CONDITION).condition("compareScopeId", compareScopeId)
                .orderBy(["sequenceNum", "conditionSeq"]).useCache(false).list()
        List<Map<String, Object>> nodes = rules.collect { r ->
            [key        : "${r.sequenceNum}".toString(), parent: r.parentSequenceNum != null ? "${r.parentSequenceNum}".toString() : null,
             conclusion : r.conclusionEnumId, label: labelOf(ec, r.conclusionEnumId as String), bucket: r.appliesToBucket,
             question   : r.questionText, fix: r.fixActionTemplate,
             // DAR-BE-198: read back so a save can keep them (the editor does not send them).
             outcome    : r.outcome ?: null, engine: r.engine ?: null, suggestedFilterJson: r.suggestedFilterJson ?: null,
             // DAR-BE-444 (d): the check that reports this node's rows (EXPECTED "not mine" nodes); read back so a save keeps it.
             owner      : r.ownerCheckCode ?: null,
             // DAR-BE-448: what a finding it explains shows in place of the check's; read back so a save keeps them.
             fixedWhen  : r.passesWhenTemplate ?: null, fixWhere: r.fixWhereEnumId ?: null, fixOwner: r.fixOwner ?: null,
             headline   : r.headlineTemplate ?: null,
             // DAR-BE-427: read back so a save keeps it.
             carry      : r.carryNextRun ?: null,
             conditions : conditions.findAll { it.sequenceNum == r.sequenceNum }.collect { c ->
                 [subject : c.subject, presence: c.presence ?: "ANY", keyScope: c.keyScope ?: "FULL", quantifier: c.quantifier ?: "ALL",
                  field   : c.fieldExpression, operator: c.operator,
                  values  : ((c.conditionValues ?: "") as String).split(",").collect { it.trim() }.findAll { it },
                  checkLabel: c.checkLabel] as Map<String, Object>
             }] as Map<String, Object>
        }
        List<Map> lookups = []
        try {
            lookups = ConclusionLookupSupport.parse(scope.conclusionLookupsJson)
        } catch (IllegalArgumentException e) {
            ec.message.addMessage("This run's lookups cannot be read: ${e.message}".toString(), "warning")
        }
        return [savedRunId: savedRunId, scopeMode: (scope.scopeMode ?: "COMPARE") as String, conclusions: nodes, lookups: lookups,
                // DAR-BE-198 (b): EXPECTED when the run's Unexplained rows are expected; null when they count.
                unexplainedOutcome: (scope.unexplainedOutcome ?: null) as String,
                catalog   : ConclusionCatalogSupport.catalog(ec),
                buckets   : BUCKETS, operators: OPERATORS, presence: PRESENCE, keyScopes: KEY_SCOPES, quantifiers: QUANTIFIERS] as Map<String, Object>
    }

    /**
     * Replaces the run's tree. conclusions: [{key, parent (an earlier node's key or blank), conclusion (a DarpanConclusion
     * id), bucket (roots), question, fix (DAR-BE-120: what to do when this is the cause), conditions: [{subject FILE_1|FILE_2, presence, keyScope, quantifier, field, operator,
     * values, checkLabel}]}]. An empty list clears it. DAR-BE-174: lookups, when given, replace the run's
     * ([{name, subject, idField, systemEnumId, sourceConfigId, keyField, many?, parameters?}], see ConclusionLookupSupport;
     * an empty list clears them); absent keeps them.
     */
    static Map<String, Object> save(def ec, String savedRunId, List submitted, List lookups = null, String unexplainedOutcome = null) {
        if (!TenantAccessSupport.requireActiveTenantWriteAccess(ec, "Your active tenant only has view access for runs.")) return null
        return saveTree(ec, savedRunId, submitted, lookups, unexplainedOutcome)
    }

    /**
     * DAR-OPS-034 (A8). The tree written by the server itself, with no person: darpan.agent.pipeline.TreeFold's fold (held to
     * TreeFoldGate's invariant) and its next-run revert. The active tenant's run only, as every save; in-JVM callers only, never
     * the body of a remote service. Lookups and the run's Unexplained outcome are kept.
     */
    static Map<String, Object> saveAsServer(def ec, String savedRunId, List submitted) {
        return saveTree(ec, savedRunId, submitted, null, null)
    }

    private static Map<String, Object> saveTree(def ec, String savedRunId, List submitted, List lookups, String unexplainedOutcome) {
        def scope = scopeFor(ec, savedRunId)
        if (scope == null) return null
        String lookupsJson = lookups == null ? null : lookupsJsonOf(ec, lookups)
        if (ec.message.hasError()) return null
        // DAR-BE-198 (prod gorjana R1): conclusions absent keeps the tree, so lookups can be set alone; before, an absent list
        // read as empty and cleared every rule. An empty list still clears it.
        // DAR-BE-198 (b): EXPECTED (the run's Unexplained rows are expected) or COUNTS (they count); absent keeps it.
        String unexplained = normalize(unexplainedOutcome)?.toUpperCase()
        if (unexplained && !(unexplained in [RunConclusionSupport.OUTCOME_EXPECTED, "COUNTS"])) {
            ec.message.addError("Unexplained is EXPECTED or COUNTS, not '${unexplained}'.")
            return null
        }
        if (unexplained) {
            scope.set("unexplainedOutcome", unexplained == "COUNTS" ? null : unexplained)
            scope.update()
        }
        if (submitted == null) {
            if (lookups != null) {
                scope.set("conclusionLookupsJson", lookupsJson)
                scope.update()
            }
            return get(ec, savedRunId)
        }
        // DAR-BE-198: what a node does not name (outcome, engine, suggested filter) it keeps from the rule it was read as: same
        // key (the rule's sequenceNum, as get reads it) and same conclusion.
        Map<String, Object> priorByKey = TenantScopedFinder.findTenantScoped(ec, RULE).condition("compareScopeId", scope.compareScopeId)
                .useCache(false).list().collectEntries { [("${it.sequenceNum}".toString()): it] }
        // DAR-BE-168: an older scope has no scopeMode (COMPARE); `?.` would hand conditionsOf a null boolean.
        boolean evaluate = "EVALUATE".equalsIgnoreCase(scope.scopeMode as String)
        Map converted = toRows((List) submitted, evaluate, priorByKey) { String conclusion ->
            def e = ConclusionCatalogSupport.visibleConclusion(ec, conclusion)
            e == null ? null : ((e.description ?: conclusion) as String)
        }
        ((List<String>) converted.errors).each { ec.message.addError(it) }
        if (ec.message.hasError()) return null
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) converted.rows
        // DAR-BE-444 (d): an owner is one of this tenant's checks (TenantScopedFinder keeps another tenant's out).
        Set<String> owners = nodes.collect { it.ownerCheckCode as String }.findAll { it } as Set<String>
        if (owners) {
            Set<String> known = TenantScopedFinder.findTenantScoped(ec, "darpan.audit.AuditCheck")
                    .condition("checkCode", EntityCondition.IN, owners).useCache(false).list()*.checkCode as Set<String>
            (owners - known).sort().each { ec.message.addError("'${it}' is not one of this tenant's audit checks.".toString()) }
            if (ec.message.hasError()) return null
        }

        String compareScopeId = scope.compareScopeId as String
        String tenantId = scope.companyUserGroupId as String
        def now = ec.user.nowTimestamp
        if (lookups != null) {
            scope.set("conclusionLookupsJson", lookupsJson)
            scope.update()
        }
        TenantScopedFinder.findTenantScoped(ec, CONDITION).condition("compareScopeId", compareScopeId).useCache(false).list()*.delete()
        TenantScopedFinder.findTenantScoped(ec, RULE).condition("compareScopeId", compareScopeId).useCache(false).list()*.delete()
        nodes.each { Map<String, Object> node ->
            ec.entity.makeValue(RULE).setAll([compareScopeId: compareScopeId, sequenceNum: node.sequenceNum,
                    parentSequenceNum: node.parentSequenceNum, conclusionEnumId: node.conclusionEnumId,
                    appliesToBucket: node.appliesToBucket, questionText: node.questionText,
                    fixActionTemplate: node.fixActionTemplate, outcome: node.outcome, engine: node.engine,
                    suggestedFilterJson: node.suggestedFilterJson, ownerCheckCode: node.ownerCheckCode,
                    passesWhenTemplate: node.passesWhenTemplate, fixWhereEnumId: node.fixWhereEnumId, fixOwner: node.fixOwner,
                    headlineTemplate: node.headlineTemplate, carryNextRun: node.carryNextRun, companyUserGroupId: tenantId,
                    createdDate: now, lastUpdatedDate: now]).create()
            ((List<Map>) node.conditions).eachWithIndex { Map c, int j ->
                ec.entity.makeValue(CONDITION).setAll(c + [compareScopeId: compareScopeId, sequenceNum: node.sequenceNum,
                        conditionSeq: j + 1, companyUserGroupId: tenantId]).create()
            }
        }
        warnOfDroppedSharedCauses(ec, tenantId, savedRunId, priorByKey.values(), nodes)
        return get(ec, savedRunId)
    }

    /**
     * DAR-BE-444 (e). A cause this run expected and no longer does, while another check over the same two endpoints still
     * expects it (gorjana R1/R7, CONC_100715): the run now reports those records and the other expects them. Said as a warning,
     * not refused: refusing would leave no order in which both trees can drop a shared cause. `darpan audit settings` lists
     * the gap (causesOthersExpect) until the trees agree. Never fails the save.
     */
    private static void warnOfDroppedSharedCauses(def ec, String tenantId, String savedRunId, Collection prior, List<Map<String, Object>> nodes) {
        try {
            Set<String> before = prior.findAll { it.outcome == RunConclusionSupport.OUTCOME_EXPECTED }.collect { it.conclusionEnumId as String } as Set<String>
            Set<String> after = nodes.findAll { it.outcome == RunConclusionSupport.OUTCOME_EXPECTED }.collect { it.conclusionEnumId as String } as Set<String>
            Set<String> dropped = before - after
            if (!dropped) return
            List<Map> gaps = darpan.audit.AuditSettingsSupport.causeGapsOf(ec, tenantId).get(savedRunId) ?: []
            Map<String, List<String>> codesByRun = [:]
            TenantScopedFinder.findTenantScoped(ec, "darpan.audit.AuditCheck").useCache(false).list().each { def c ->
                if (c.savedRunId) codesByRun.computeIfAbsent(c.savedRunId as String) { [] } << (c.checkCode as String)
            }
            gaps.findAll { dropped.contains(it.conclusion as String) }.each { Map g ->
                def e = ConclusionCatalogSupport.visibleConclusion(ec, g.conclusion as String)
                String checks = ((List<String>) g.expectedOn).collectMany { codesByRun.get(it) ?: [it] }.unique().join(", ")
                ec.message.addMessage(("'${e?.description ?: g.conclusion}' is still expected on ${checks}, which reads the same records; " +
                        "this run now reports them. Change both trees, or keep it expected here.").toString(), "warning")
            }
        } catch (Exception ex) {
            logger.warn("Shared-cause check after saving run ${savedRunId} failed: ${ex.message}")
        }
    }

    /**
     * DAR-BE-159. Pure: submitted nodes to the rows the save stores, or the first refusal in words. Each row is
     * [sequenceNum (10, 20, ...), parentSequenceNum, conclusionEnumId, appliesToBucket, questionText, fixActionTemplate,
     * conditions: [subject, presence, keyScope, quantifier, fieldExpression, operator, conditionValues (comma-joined, null
     * when none), checkLabel]]. A node without a key is keyed by its position (1, 2, ...). labelOfConclusion answers a
     * visible DarpanConclusion's label, or null when the id is not one. Answers [rows, errors]; rows is null on an error.
     */
    static Map toRows(List submitted, boolean evaluate, Closure<String> labelOfConclusion) {
        return toRows(submitted, evaluate, [:], labelOfConclusion)
    }

    /**
     * DAR-BE-198 in toRows: priorByKey holds the rules as get read them (key = the rule's sequenceNum). A node that does not
     * name outcome, engine or suggestedFilterJson keeps its prior rule's (same key and same conclusion); one that names it
     * sets it (HIDE or EXPECTED, BRAIN, or blank). Each row then also carries outcome, engine and suggestedFilterJson.
     * DAR-BE-448: likewise fixedWhen, fixWhere (OMS, NETSUITE or SHOPIFY), fixOwner and headline, carried as
     * passesWhenTemplate, fixWhereEnumId, fixOwner and headlineTemplate.
     */
    static Map toRows(List submitted, boolean evaluate, Map priorByKey, Closure<String> labelOfConclusion) {
        List<String> errors = []
        Map<String, Integer> seqByKey = [:], depthByKey = [:]
        List<Map<String, Object>> nodes = []
        for (int i = 0; i < ((submitted ?: []) as List).size(); i++) {
            Object o = submitted[i]
            if (!(o instanceof Map)) { errors << "Conclusion ${i + 1} is not readable.".toString(); break }
            Map n = (Map) o
            String key = normalize(n.key) ?: "${i + 1}".toString()
            if (seqByKey.containsKey(key)) { errors << "Two conclusions share the key '${key}'.".toString(); break }
            String conclusion = normalize(n.conclusion)
            String label = conclusion ? labelOfConclusion.call(conclusion) : null
            if (label == null) { errors << "'${conclusion}' is not a conclusion.".toString(); break }
            String parent = normalize(n.parent)
            if (parent && !seqByKey.containsKey(parent)) { errors << "'${label}' names a parent that is not above it.".toString(); break }
            int depth = parent ? depthByKey.get(parent) + 1 : 1
            if (depth > MAX_DEPTH) { errors << "'${label}' is more than ${MAX_DEPTH} levels deep.".toString(); break }
            String bucket = normalize(n.bucket)?.toUpperCase()
            if (bucket && !(bucket in BUCKETS)) { errors << "'${label}' applies to ${BUCKETS.join(', ')} or any, not '${bucket}'.".toString(); break }
            if (bucket && parent) { errors << "Only a top-level conclusion says which rows it applies to ('${label}').".toString(); break }
            String question = normalize(n.question)
            if (question && question.length() > 255) { errors << "'${label}' has a question longer than 255 characters.".toString(); break }
            String fix = normalize(n.fix)
            if (fix && fix.length() > 1000) { errors << "'${label}' has a fix longer than 1000 characters.".toString(); break }
            List<Map<String, Object>> conditions = conditionsOf(errors, label, n.conditions, evaluate)
            if (conditions == null) break
            def prior = priorByKey?.get(key)
            if (prior != null && prior.conclusionEnumId != conclusion) prior = null
            String outcome = n.containsKey("outcome") ? normalize(n.outcome)?.toUpperCase() : (prior?.outcome as String)
            if (outcome && !(outcome in [RunConclusionSupport.OUTCOME_HIDE, RunConclusionSupport.OUTCOME_EXPECTED])) {
                errors << "'${label}' has outcome '${outcome}'; it is HIDE or EXPECTED, or blank.".toString(); break
            }
            String engine = n.containsKey("engine") ? normalize(n.engine)?.toUpperCase() : (prior?.engine as String)
            if (engine && engine != "BRAIN") { errors << "'${label}' has engine '${engine}'; it is BRAIN, or blank.".toString(); break }
            String suggestedFilterJson = n.containsKey("suggestedFilterJson") ? normalize(n.suggestedFilterJson) : (prior?.suggestedFilterJson as String)
            // DAR-BE-444 (d): only a "not mine" node names another check; a counted row named to another would be reported twice.
            String owner = n.containsKey("owner") ? normalize(n.owner) : (prior?.ownerCheckCode as String)
            if (owner && outcome != RunConclusionSupport.OUTCOME_EXPECTED) {
                errors << "'${label}' names the check that reports its rows, so its outcome is EXPECTED.".toString(); break
            }
            // DAR-BE-448: a finding this cause explains shows these in place of the check's.
            String fixedWhen = n.containsKey("fixedWhen") ? normalize(n.fixedWhen) : (prior?.passesWhenTemplate as String)
            if (fixedWhen && fixedWhen.length() > 1000) { errors << "'${label}' has a fixed-when line longer than 1000 characters.".toString(); break }
            String fixWhere = n.containsKey("fixWhere") ? normalize(n.fixWhere)?.toUpperCase() : (prior?.fixWhereEnumId as String)
            if (fixWhere && !(fixWhere in FIX_WHERE)) { errors << "'${label}': Fix where is one of ${FIX_WHERE.join(', ')}, or blank.".toString(); break }
            String fixOwner = n.containsKey("fixOwner") ? normalize(n.fixOwner) : (prior?.fixOwner as String)
            if (fixOwner && fixOwner.length() > 255) { errors << "'${label}' has a fix owner longer than 255 characters.".toString(); break }
            String headline = n.containsKey("headline") ? normalize(n.headline) : (prior?.headlineTemplate as String)
            if (headline && headline.length() > 255) { errors << "'${label}' has a headline longer than 255 characters.".toString(); break }
            // DAR-BE-427 (Aditi 2026-12-09): a held row is shown as expected, so only an EXPECTED node carries.
            String carry = n.containsKey("carry") ? carryValue(n.carry) : (prior?.carryNextRun as String)
            if (carry != null && !(carry in ["Y", "N"])) {
                errors << "'${label}' has carry '${n.carry}'; it is Y or N, or blank.".toString(); break
            }
            if (carry == "Y" && outcome != RunConclusionSupport.OUTCOME_EXPECTED) {
                errors << "'${label}' carries its rows to the next run, so its outcome is EXPECTED.".toString(); break
            }
            int seq = (nodes.size() + 1) * 10
            seqByKey.put(key, seq)
            depthByKey.put(key, depth)
            nodes << [sequenceNum: seq, parentSequenceNum: parent ? seqByKey.get(parent) : null, conclusionEnumId: conclusion,
                      appliesToBucket: bucket, questionText: question, fixActionTemplate: fix, outcome: outcome ?: null,
                      engine: engine ?: null, suggestedFilterJson: suggestedFilterJson ?: null, ownerCheckCode: owner ?: null,
                      passesWhenTemplate: fixedWhen ?: null, fixWhereEnumId: fixWhere ?: null, fixOwner: fixOwner ?: null,
                      headlineTemplate: headline ?: null, carryNextRun: carry == "Y" ? "Y" : null,
                      conditions: conditions] as Map<String, Object>
        }
        return [rows: errors ? null : nodes, errors: errors]
    }

    private static List<Map<String, Object>> conditionsOf(List<String> errors, String label, Object raw, boolean evaluate) {
        List<Map<String, Object>> out = []
        for (Object o : ((raw ?: []) as List)) {
            Map c = o instanceof Map ? (Map) o : [:]
            String subject = (normalize(c.subject) ?: "FILE_1").toUpperCase()
            if (!(subject in ["FILE_1", "FILE_2"])) { errors << "'${label}': a condition reads FILE_1 or FILE_2.".toString(); return null }
            if (subject == "FILE_2" && evaluate) { errors << "'${label}': this run reads one system, so a condition reads FILE_1.".toString(); return null }
            String presence = (normalize(c.presence) ?: "ANY").toUpperCase()
            String keyScope = (normalize(c.keyScope) ?: "FULL").toUpperCase()
            String quantifier = (normalize(c.quantifier) ?: "ALL").toUpperCase()
            if (!(presence in PRESENCE) || !(keyScope in KEY_SCOPES) || !(quantifier in QUANTIFIERS)) {
                errors << "'${label}': a condition's presence, key scope or quantifier is not one the conclude step reads.".toString(); return null
            }
            String field = normalize(c.field)
            String operator = normalize(c.operator)?.toUpperCase()
            // DAR-BE-454: the evaluator's own grammar (dotted, with list filters), so a saved field always reads
            if (field && ConclusionConditionSupport.pathSegments(field) == null) { errors << "'${label}': '${field}' is not a record field.".toString(); return null }
            if (operator && !(operator in OPERATORS)) { errors << "'${label}': a condition is one of ${OPERATORS.join(', ')}, not '${operator}'.".toString(); return null }
            if (operator && !field) { errors << "'${label}': ${operator} needs a field.".toString(); return null }
            if (field && !operator) { errors << "'${label}': say what '${field}' must be.".toString(); return null }
            if (!field && presence == "ANY") { errors << "'${label}': a condition needs a field or a presence.".toString(); return null }
            List<String> values = ((c.values ?: []) as List).collect { normalize(it) }.findAll { it } as List<String>
            if (operator in LIST_OPERATORS && (!values || values.any { it.contains(",") || it.length() > 100 })) {
                String says = [IN: "is", NOT_IN: "is not", STARTS_WITH_ANY: "starts with", NOT_STARTS_WITH_ANY: "does not start with"][operator]
                String what = operator in ["IN", "NOT_IN"] ? "values" : "prefixes"
                errors << "'${label}': '${field}' ${says} needs ${what} without commas.".toString(); return null
            }
            if (operator in NUMBER_OPERATORS && !(values.size() == 1 && values[0] ==~ /-?[0-9]{1,15}(\.[0-9]{1,6})?/)) {
                String says = [GT: "is more than", LT: "is less than", WITHIN_HOURS: "within hours"][operator]
                errors << "'${label}': '${field}' ${says} needs one number.".toString(); return null
            }
            if (!(operator in LIST_OPERATORS || operator in NUMBER_OPERATORS) && values) { errors << "'${label}': ${operator ?: 'a presence check'} takes no values.".toString(); return null }
            String checkLabel = normalize(c.checkLabel)
            if (!checkLabel) { errors << "'${label}': every condition says what it checks.".toString(); return null }
            out << [subject: subject, presence: presence, keyScope: keyScope, quantifier: quantifier, fieldExpression: field,
                    operator: operator, conditionValues: values ? values.join(",") : null, checkLabel: checkLabel] as Map<String, Object>
        }
        if (!out) { errors << "'${label}' needs at least one condition.".toString(); return null }
        return out
    }

    /**
     * DAR-BE-174. The lookups as the scope stores them (null for none), or an error in words: a part missing, two of one
     * name, or a system whose connector cannot be asked by id (its extract takes no lookupKeys; it would read a window).
     */
    private static String lookupsJsonOf(def ec, List lookups) {
        List<Map> parsed
        try {
            parsed = ConclusionLookupSupport.parse(JsonOutput.toJson(lookups))
            parsed.each { ConclusionLookupSupport.requireSafeParameters(it) }
        } catch (IllegalArgumentException e) {
            ec.message.addError(e.message)
            return null
        }
        parsed*.name.countBy { it }.findAll { it.value > 1 }.each { ec.message.addError("Two lookups are named ${it.key}.") }
        parsed.each { Map l ->
            Map connector = SourceSystemConnectorSupport.resolveBySystemEnumId(ec, (String) l.systemEnumId)
            String service = normalize(connector?.extractServiceName)
            if (!service || !ec.service.getServiceDefinition(service)?.inParameterNameList?.contains("lookupKeys")) {
                ec.message.addError("Lookup ${l.name}: ${l.systemEnumId} cannot be asked by id.")
            }
        }
        return parsed ? JsonOutput.toJson(parsed) : null
    }

    private static def scopeFor(def ec, String savedRunId) {
        String id = normalize(savedRunId)
        def ruleSet = id ? TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSet").condition("ruleSetId", id).useCache(false).list().find() : null
        def scope = ruleSet ? TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetCompareScope").condition("ruleSetId", id)
                .useCache(false).list().find() : null
        if (scope == null) ec.message.addError("Run '${savedRunId}' was not found.")
        return scope
    }

    /** DAR-BE-427. A node's carry as Y or N (true/false accepted, case ignored); blank is null; anything else as given. */
    private static String carryValue(Object raw) {
        if (raw instanceof Boolean) return raw ? "Y" : "N"
        String v = normalize(raw)?.toUpperCase()
        return v in ["TRUE"] ? "Y" : v in ["FALSE"] ? "N" : v
    }

    private static String labelOf(def ec, String enumId) {
        def e = enumId ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).useCache(true).one() : null
        return (e?.description ?: enumId) as String
    }
}
