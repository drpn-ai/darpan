package darpan.facade.reconciliation

import darpan.common.DarpanEntityConstants
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.automation.SourceEndpointAccessSupport
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import darpan.reconciliation.core.CompareIdExpressionSupport
import darpan.reconciliation.core.JsonIdPathSupport
import darpan.reconciliation.core.RuleSetCompareScopeAdapter
import darpan.reconciliation.source.SourceFilterSupport
import darpan.facade.common.FacadeSupport
import darpan.facade.common.PaginationSupport
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.conclusion.ConclusionLookupSupport
import groovy.json.JsonSlurper
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import reconciliation.rule.FieldComparisonRuleLogicGenerator


import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.boundedInt
import static darpan.common.ValueSupport.normalizeInt
import static darpan.common.ValueSupport.normalizeLower
import static darpan.common.ValueSupport.normalizeUpper

class ReconciliationSavedRunSupport {
    protected static final Logger logger = LoggerFactory.getLogger(ReconciliationSavedRunSupport.class)

    /**
     * Run a long-lived saved-run body OUTSIDE any caller transaction. The JSON-RPC/screen request
     * path can wrap the whole service call in the request's JTA transaction, whose default 60s
     * timeout is far shorter than a real extract; when Bitronix marks that transaction
     * rollback-only mid-run, every later entity touch fails and the run's completed work rolls
     * back invisibly (UAT 2026-07-27: every run died exactly at the EXTRACT_FILE2 boundary with
     * the run + step rows erased). Suspending first lets the run own its transactional life —
     * observability writes commit live in their own short transactions — and the caller's
     * transaction is ALWAYS resumed for the response path. Mirrors the suspend/resume pattern in
     * the TransactionFacade javadoc. A failed suspend is non-fatal: the work still runs, at worst
     * inside the caller's transaction exactly as before this guard existed.
     */
    static Object runDetachedFromCallerTransaction(def ec, Closure<?> work) {
        return darpan.common.TransactionDetachSupport.runDetachedFromCallerTransaction(ec, work)
    }

    /**
     * DAR-BE-060. Whether a run is retired.
     *
     * <p>Absent reads as ENABLED, which is the only safe default: every RuleSet written before
     * the column existed has a null here, and treating null as disabled would silently switch
     * off every run in the system on deploy.</p>
     */
    static boolean isRunEnabled(def ruleSet) {
        if (ruleSet == null) return false
        String flag = normalize(readFieldValue(ruleSet, "isActive"))
        return flag == null || !flag.equalsIgnoreCase("N")
    }

    private static boolean asBoolean(Object value, boolean fallback) {
        if (value == null) return fallback
        if (value instanceof Boolean) return (Boolean) value
        String text = value.toString().trim()
        if (!text) return fallback
        return text.equalsIgnoreCase("true") || text.equalsIgnoreCase("Y")
    }

    /**
     * DAR-BE-061. Whether a run is in the bin. Absent reads as NOT archived — nothing that
     * predates the field arrives already binned.
     */
    static boolean isRunArchived(def ruleSet) {
        if (ruleSet == null) return false
        return "Y".equalsIgnoreCase(normalize(readFieldValue(ruleSet, "isArchived")) ?: "N")
    }

    /**
     * The gate, applied at BOTH execution entry points rather than at one.
     *
     * <p>A manual run and a scheduled automation reach the pipeline by different routes
     * (an automation is a second pipeline implementation, not a scheduler), so a single check
     * would leave the other path running. A disabled run that still fires nightly is worse than
     * no disable at all, because the operator believes it is off.</p>
     *
     * <p>Archived and disabled both stop a run, and they say DIFFERENT things when they do, so the
     * operator who deleted a run is not sent looking for a disable switch. The app has no restore or
     * enable control for a saved run (DAR-BE-257), so both name who can undo it: a Darpan admin.</p>
     *
     * @return true when the run may proceed; adds the operator-facing error and returns false otherwise
     */
    static boolean requireRunEnabled(def ec, def ruleSet, String runLabel) {
        if (isRunArchived(ruleSet)) {
            ec?.message?.addError("Run '${runLabel}' is archived. Ask a Darpan admin to restore it.")
            return false
        }
        if (isRunEnabled(ruleSet)) return true
        ec?.message?.addError("Run '${runLabel}' is disabled. Ask a Darpan admin to enable it.")
        return false
    }

    private static String readFieldValue(def record, String field) {
        if (record == null) return null
        // A Map answers null for an absent key; an EntityValue RAISES on an undeclared field, and
        // this helper is called with both.
        try {
            return record instanceof Map ? (record.get(field)?.toString()) : (record."${field}"?.toString())
        } catch (Exception ignored) {
            return null
        }
    }

    static final String RUN_TYPE_MAPPING = "mapping"
    static final String RUN_TYPE_RULESET = "ruleset"
    static final String FILE_SIDE_1 = "FILE_1"
    static final String FILE_SIDE_2 = "FILE_2"
    static final String DEFAULT_FILE_TYPE_ENUM_ID = "DftCsv"
    static final String SOURCE_TYPE_API = "AUT_SRC_API"
    static final String SOURCE_TYPE_DB = "AUT_SRC_DB"
    static final String SYSTEM_SHOPIFY = "SHOPIFY"
    static final String SYSTEM_HOTWAX_OMS = "OMS"
    static final String SYSTEM_NETSUITE = "NETSUITE"
    static final String SYSTEM_SAPI = "SAPI"
    /** The connector every database side (AUT_SRC_DB) reads through: its config is a DatabaseSourceQuery. */
    static final String SYSTEM_DATABASE = "DATABASE"
    static final String SOURCE_CONFIG_TYPE_SHOPIFY_AUTH = "SHOPIFY_AUTH"
    static final String SOURCE_CONFIG_TYPE_NETSUITE_AUTH = "NETSUITE_AUTH"
    /** DAR-BE-040 fix 3: HotWax returns over GraphQL, pending and settled alike. */
    static final String SYSTEM_HOTWAX_OMS_RETURNS_GQL = "OMS_RETURNS_GQL"
    // DAR-BE-018 task 9: Shopify side of the returns-presence gate in runSavedRunDiff.groovy. Own
    // system id — the registry resolvers take the first enabled match on systemEnumId, so sharing
    // one would silently shadow a shipped row.
    static final String SYSTEM_SHOPIFY_RETURN_REFS = "SHOPIFY_RETURN_REFS"
    static final String SHOPIFY_ORDERS_REMOTE_ID = "SHOPIFY_REMOTE"
    static final String SHOPIFY_ORDERS_ENDPOINT_LABEL = "Orders"
    static final String SHOPIFY_GRAPHQL_EXECUTE_SERVICE = "facade.ShopifyFacadeServices.execute#ShopifyGraphql"
    static final String SHOPIFY_ORDERS_EXTRACT_SERVICE = "reconciliation.ShopifyOrderExtractionServices.extract#ShopifyOrders"

    static List<Map<String, Object>> normalizeRuleEntries(Object rawRules) {
        if (!(rawRules instanceof Collection)) return []

        List<Map<String, Object>> normalized = []
        int sequenceNum = 10
        rawRules.each { Object rawRule ->
            if (!(rawRule instanceof Map)) return

            Map rule = (Map) rawRule
            String ruleId = normalize(rule.ruleId)
            String ruleText = normalize(rule.ruleText)
            String ruleName = normalize(rule.ruleName)
            String ruleLogic = normalize(rule.ruleLogic)
            String ruleType = normalize(rule.ruleType)
            String expression = normalize(rule.expression)
            String enabled = normalizeUpper(rule.enabled) == "N" ? "N" : "Y"
            String severity = normalize(rule.severity)
            Integer providedSequenceNum = toSequenceNum(rule.sequenceNum)

            if (!ruleText && !ruleLogic) return

            normalized.add([
                    ruleId     : ruleId,
                    ruleText   : ruleText,
                    ruleName   : ruleName,
                    ruleLogic  : ruleLogic,
                    ruleType   : ruleType,
                    expression : expression,
                    enabled    : enabled,
                    severity   : severity,
                    sequenceNum: providedSequenceNum ?: sequenceNum,
            ])
            sequenceNum += 10
        }

        return normalized
    }

    // Audit 2026-06-11 #1 (durable fix): for FIELD_COMPARISON rules, regenerate ruleLogic SERVER-SIDE
    // from the structured expression + the run's (raw, UI-equivalent) primary-ID expressions, replacing
    // whatever the client sent. The output is byte-identical to the UI generator (locked by
    // FieldComparisonRuleLogicGeneratorTests), so behaviour is unchanged — but a client cannot smuggle
    // arbitrary DRL/MVEL through ruleLogic for these rules; only escaped field segments/operator/severity
    // from the expression survive. Non-FIELD_COMPARISON rules (and any malformed expression) are left
    // as-is and remain gated by RuleLogicValidator at save#Rule.
    static List<Map<String, Object>> regenerateFieldComparisonRuleLogic(List ruleEntries,
            Object file1PrimaryIdExpression, Object file2PrimaryIdExpression) {
        if (!ruleEntries) return ruleEntries as List<Map<String, Object>>
        String p1 = normalize(file1PrimaryIdExpression)
        String p2 = normalize(file2PrimaryIdExpression)
        List<Map<String, Object>> result = []
        ruleEntries.eachWithIndex { Object rawEntry, int idx ->
            if (!(rawEntry instanceof Map)) { result.add((Map<String, Object>) rawEntry); return }
            Map<String, Object> entry = new LinkedHashMap<String, Object>((Map) rawEntry)
            if (normalize(entry.ruleType) == FieldComparisonRuleLogicGenerator.FIELD_COMPARISON_TYPE && normalize(entry.expression)) {
                String regenerated = FieldComparisonRuleLogicGenerator.generate(
                        (String) normalize(entry.expression), p1, p2,
                        (String) normalize(entry.ruleId), (String) normalize(entry.severity), idx)
                if (regenerated) entry.ruleLogic = regenerated
            }
            result.add(entry)
        }
        return result
    }

    static Integer toSequenceNum(Object rawValue) {
        return normalizeInt(rawValue, null)
    }

    /**
     * DAR-BE-115. A connector (API/DB) source keeps no record root of its own once saved (save#RuleSetRun nulls
     * it), so the root is folded into the id: "records" + "tranId" -> "$.records[*].tranId", the form runs made
     * in the app store. An id that is already absolute, or no root, is returned unchanged; a "|normalizer"
     * suffix rides along.
     */
    static String foldConnectorRecordRoot(Object recordRootExpression, Object idExpression) {
        String expr = normalize(idExpression)
        String root = normalize(recordRootExpression)
        if (!expr || !root || expr.startsWith('$')) return expr
        Map split = darpan.reconciliation.core.CompareIdExpressionSupport.splitIdExpression(expr)
        String folded = darpan.reconciliation.core.RuleSetCompareScopeAdapter.combineJsonRootAndPrimaryExpression(root, (String) split.idExpr)
        return split.normalizer ? "${folded}|${split.normalizer}".toString() : folded
    }

    /**
     * DAR-BE-142. Repairs the stored rows DAR-BE-115's save fix cannot reach: a connector source (API/DB) with no record
     * root whose keys are bare ("omsOrderId") compares the {metadata, records} envelope. Each bare key of the run's
     * connector sources, single (primaryIdExpression) or composite (RuleSetCompareSourceKeyField), takes the root
     * folded in. Absolute keys, file sources and sources that still carry a root are left alone, as are rules and
     * filters. Tenant rows only. Answers [{side, field, from, to}]; dryRun writes nothing.
     */
    static List<Map<String, Object>> repairConnectorRecordKeys(def ec, String tenantId, String savedRunId, Object recordRoot,
                                                               boolean dryRun) {
        String root = normalize(recordRoot) ?: "records"
        String why = "repair#ConnectorRecordKeys: explicit companyUserGroupId condition applied"
        Closure rows = { String entityName ->
            darpan.facade.common.TenantScopedFinder.findGlobalUnscoped(ec, entityName, why).condition("companyUserGroupId", tenantId).useCache(false)
        }
        if (!tenantId || !savedRunId || rows("darpan.rule.RuleSet").condition("ruleSetId", savedRunId).list().isEmpty()) {
            ec.message.addError("Run ${savedRunId} was not found.")
            return []
        }
        List<Map<String, Object>> changes = []
        rows("darpan.rule.RuleSetCompareScope").condition("ruleSetId", savedRunId).list().each { scope ->
            rows("darpan.rule.RuleSetCompareSource").condition("compareScopeId", scope.get("compareScopeId")).list().each { source ->
                if (!(normalize(source.get("sourceTypeEnumId")) in [SOURCE_TYPE_API, SOURCE_TYPE_DB]) || normalize(source.get("recordRootExpression"))) return
                String side = source.get("fileSide") as String
                String primary = normalize(source.get("primaryIdExpression"))
                String folded = foldConnectorRecordRoot(root, primary)
                if (primary && folded != primary) {
                    changes << [side: side, field: "primaryIdExpression", from: primary, to: folded]
                    if (!dryRun) { source.set("primaryIdExpression", folded); source.set("lastUpdatedDate", ec.user.nowTimestamp); source.update() }
                }
                rows("darpan.rule.RuleSetCompareSourceKeyField").condition("compareScopeId", scope.get("compareScopeId"))
                        .condition("fileSide", side).orderBy("sequenceNum").list().each { key ->
                    String expression = normalize(key.get("fieldExpression"))
                    String keyFolded = foldConnectorRecordRoot(root, expression)
                    if (!expression || keyFolded == expression) return
                    changes << [side: side, field: "keyField ${key.get('sequenceNum')}".toString(), from: expression, to: keyFolded]
                    if (!dryRun) { key.set("fieldExpression", keyFolded); key.set("lastUpdatedDate", ec.user.nowTimestamp); key.update() }
                }
            }
        }
        return changes
    }

    static String normalizeJsonPrimaryIdExpression(Object rawExpression) {
        String normalized = normalize(rawExpression)
        if (!normalized) return null

        int suffixIndex = normalized.indexOf("|")
        String baseExpression = suffixIndex >= 0 ? normalize(normalized.substring(0, suffixIndex)) : normalized
        String suffix = suffixIndex >= 0 ? normalize(normalized.substring(suffixIndex + 1)) : null

        String normalizedBase = JsonIdPathSupport.normalizeMappingJsonIdExpression(baseExpression) ?: baseExpression
        return suffix ? "${normalizedBase}|${suffix}" : normalizedBase
    }

    static String compareScopeDisplayName(Object compareScopeId, Object compareScopeDescription) {
        String description = normalize(compareScopeDescription)
        if (description) return description
        return normalize(compareScopeId)
    }

    /**
     * DAR-BE-421 (Aditi 2026-12-09). The saved runs an automation may be built on: rule-set runs only. An automation still on
     * a mapping (until MAPPING_TO_RULESET moves it) also gets its own mapping, so its edit page keeps showing its run.
     */
    static List<Map<String, Object>> automationSavedRunOptions(def ec, Object automationId) {
        String ownMappingId = null
        if (normalize(automationId)) {
            def automation = TenantScopedFinder.findTenantScopedByIdQuiet(ec, "darpan.reconciliation.ReconciliationAutomation",
                    "automationId", normalize(automationId))
            if (normalize(automation?.savedRunType)?.toLowerCase(Locale.ROOT) == RUN_TYPE_MAPPING) {
                ownMappingId = normalize(automation.reconciliationMappingId) ?: normalize(automation.savedRunId)
            }
        }
        return collectSavedRunRows(ec).findAll { Map<String, Object> row ->
            row.runType != RUN_TYPE_MAPPING || (ownMappingId && normalize(row.savedRunId) == ownMappingId)
        }
    }

    static List<Map<String, Object>> collectSavedRunRows(def ec) {
        List<Map<String, Object>> rows = []
        rows.addAll(collectMappingRows(ec))
        rows.addAll(collectRuleSetRows(ec))

        return rows.sort { Map<String, Object> left, Map<String, Object> right ->
            String leftName = normalize(left.runName) ?: normalize(left.savedRunId) ?: ""
            String rightName = normalize(right.runName) ?: normalize(right.savedRunId) ?: ""
            int nameCompare = leftName <=> rightName
            if (nameCompare != 0) return nameCompare
            return (normalize(left.savedRunId) ?: "") <=> (normalize(right.savedRunId) ?: "")
        }
    }

    static Map<String, Object> findSavedRunById(def ec, Object rawSavedRunId) {
        String savedRunId = normalize(rawSavedRunId)
        if (!savedRunId) return null

        def mapping = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RECONCILIATION_MAPPING)
                .condition("reconciliationMappingId", savedRunId)
                .useCache(false)
                .one()
        if (mapping) return buildMappingSavedRunRow(ec, mapping)

        return (Map<String, Object>) resolveRuleSetRun(ec, savedRunId).savedRun
    }

    static Map<String, Object> listSavedRuns(def ec, Object query, Object pageIndex, Object pageSize,
            Object includeArchived = null) {
        int page = boundedInt(pageIndex, 0, 0, Integer.MAX_VALUE)
        int size = boundedInt(pageSize, 20, 1, 200)
        String search = normalizeLower(query)

        // DAR-OPS-029 OC21 (Aditi 2026-11-28): a legacy mapping is no longer a saved run, so the Saved runs page lists none.
        // collectSavedRunRows keeps them for an SFTP automation, which still picks a mapping (SftpAutomationSupport).
        List<Map<String, Object>> rows = collectSavedRunRows(ec).findAll { Map<String, Object> row -> row.runType != RUN_TYPE_MAPPING }
        // DAR-BE-061. Archived runs are OUT by default — that absence is the whole point of the
        // trash can. Opt in with includeArchived to build the Show archived view, which is the
        // only way back and therefore has to exist wherever this filter is applied.
        //
        // Filtered here rather than in the finder so the archived rows are still BUILT: the count
        // below, and the Show archived view, both need them.
        if (!asBoolean(includeArchived, false)) {
            rows = rows.findAll { Map<String, Object> row -> row.isArchived != true }
        }
        // DAR-UI-050. A rule a lifecycle made for one of its stages is part of that lifecycle, not a run of its own.
        rows = rows.findAll { Map<String, Object> row -> !row.ownerReconciliationId }
        if (search) rows = rows.findAll { Map<String, Object> row -> savedRunMatches(row, search) }

        Map<String, Object> pagination = PaginationSupport.pagination(page, size, rows.size())
        List<Map<String, Object>> pagedRows = PaginationSupport.pageRows(rows, page, size)
        Set<String> availableSavedRunIds = rows.collect { it.savedRunId as String }.findAll { it } as Set<String>

        Map<String, Object> envelope = FacadeSupport.envelope(ec)
        return envelope + [
                savedRuns        : pagedRows,
                pinnedSavedRunIds: ReconciliationDashboardPreferenceSupport.listPinnedReconciliationMappingIds(ec, availableSavedRunIds),
                pagination       : pagination,
        ]
    }

    static List<Map<String, Object>> collectMappingRows(def ec) {
        def mappingFinder = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RECONCILIATION_MAPPING)
                .orderBy("mappingName,reconciliationMappingId")
                .useCache(false)
        List<Map<String, Object>> rows = []

        (mappingFinder.list() ?: []).each { mapping ->
            List mappingMembers = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_MAPPING_MEMBER,
                            "transitively-owned mapping members; parent mapping already tenant-gated by findTenantScoped above")
                    .condition("reconciliationMappingId", mapping.reconciliationMappingId)
                    .useCache(false)
                    .list() ?: []
            Map<String, Object> row = buildMappingSavedRunRow(ec, mapping, mappingMembers)
            if (row) rows.add(row)
        }

        return rows
    }

    protected static Map<String, Object> buildMappingSavedRunRow(def ec, def mapping, List mappingMembers = null) {
        if (!mapping || !TenantAccessSupport.canAccessTenantRecord(ec, mapping)) return null

        List members = mappingMembers
        if (members == null) {
            members = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_MAPPING_MEMBER,
                            "transitively-owned mapping members; parent mapping access verified by canAccessTenantRecord caller")
                    .condition("reconciliationMappingId", mapping.reconciliationMappingId)
                    .useCache(false)
                    .list() ?: []
        }

        List<String> mappingReadinessIssues = ReconciliationMappingSupport.collectReadinessIssues(ec, members)
        if (!mappingReadinessIssues.isEmpty()) return null

        List<Map<String, Object>> systemOptions = members.collect { member ->
            def systemEnum = FacadeSupport.findEnum(ec,member.systemEnumId)
            def fileTypeEnum = FacadeSupport.findEnum(ec,member.fileTypeEnumId)
            [
                    enumId           : normalize(member.systemEnumId),
                    enumCode         : normalize(systemEnum?.enumCode),
                    description      : normalize(systemEnum?.description),
                    label            : resolveEnumLabel(ec, member.systemEnumId, member.systemEnumId as String),
                    sequenceNum      : systemEnum?.sequenceNum ?: Integer.MAX_VALUE,
                    fileTypeEnumId   : normalize(member.fileTypeEnumId),
                    fileTypeLabel    : fileTypeEnum ? FacadeSupport.enumLabel(fileTypeEnum) : null,
                    idFieldExpression: normalize(member.idFieldExpression ?: member.systemFieldName),
                    schemaFileName   : normalize(member.schemaFileName),
            ]
        }.sort { Map<String, Object> left, Map<String, Object> right ->
            (left.sequenceNum <=> right.sequenceNum) ?:
                    ((left.label ?: "") <=> (right.label ?: "")) ?:
                    ((left.enumId ?: "") <=> (right.enumId ?: ""))
        }

        List<String> systemIds = systemOptions.collect { it.enumId as String }.findAll { it }.unique()
        return [
                savedRunId              : mapping.reconciliationMappingId,
                runName                 : mapping.mappingName,
                description             : mapping.description,
                companyUserGroupId      : mapping.companyUserGroupId,
                companyLabel            : TenantAccessSupport.resolveTenantLabelForUserGroupId(ec, mapping.companyUserGroupId),
                runType                 : RUN_TYPE_MAPPING,
                // Legacy mapping runs carry no isActive column, so they read as enabled. Disabling
                // them is a separate change; claiming a flag that does not exist would be worse.
                isActive                : true,
                isArchived              : false,
                reconciliationMappingId : mapping.reconciliationMappingId,
                ruleSetId               : null,
                compareScopeId          : null,
                // A mapping run is two-sided by construction - RunsSettingsWorkflowPage refuses any
                // mapping that does not have exactly two members - so it is never EVALUATE.
                scopeMode               : RuleSetCompareScopeAdapter.SCOPE_MODE_COMPARE,
                requiresSystemSelection : systemIds.size() != 2,
                defaultFile1SystemEnumId: systemIds.size() >= 2 ? systemIds[0] : null,
                defaultFile2SystemEnumId: systemIds.size() >= 2 ? systemIds[1] : null,
                systemOptions           : systemOptions.collect { Map<String, Object> option ->
                    option.findAll { String key, Object value -> key != "sequenceNum" }
                },
        ]
    }

    private static List<Map<String, Object>> collectRuleSetRows(def ec) {
        def ruleSetFinder = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RULE_SET)
                .orderBy("ruleSetName,ruleSetId")
                .useCache(false)
        List<Map<String, Object>> rows = []

        (ruleSetFinder.list() ?: []).each { ruleSet ->
            if (!TenantAccessSupport.canAccessTenantRecord(ec, ruleSet)) return
            Map<String, Object> resolved = resolveRuleSetRun(ec, ruleSet.ruleSetId)
            if (resolved.savedRun) rows.add((Map<String, Object>) resolved.savedRun)
        }

        return rows
    }

    static Map<String, Object> resolveRuleSetRun(def ec, Object rawSavedRunId) {
        String savedRunId = normalize(rawSavedRunId)
        if (!savedRunId) return [savedRun: null, error: null]

        def ruleSet = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RULE_SET)
                .condition("ruleSetId", savedRunId)
                .useCache(false)
                .one()
        // one() on the full PK drops the tenant pin above, so the owner check on the row is the real
        // gate. DAR-BE-135: another tenant's run answers exactly as a missing one does.
        if (!TenantAccessSupport.canAccessTenantRecord(ec, ruleSet)) return [savedRun: null, error: null]

        // RuleSetCompareScope is transitively-owned via ruleSetId; gate via findTenantScopedChildren.
        def compareScopeFinder = TenantScopedFinder.findTenantScopedChildren(
                ec, DarpanEntityConstants.RULE_SET_COMPARE_SCOPE,
                DarpanEntityConstants.RULE_SET, "ruleSetId", savedRunId, "ruleSetId")
        List compareScopes = compareScopeFinder ?
                compareScopeFinder.orderBy("compareScopeId").useCache(false).list() ?: [] : []
        if (compareScopes.size() != 1) {
            return [savedRun: null, error: "RuleSet ${savedRunId} defines ${compareScopes.size()} compare scopes; saved RuleSet runs currently require exactly one compare scope."]
        }

        def compareScope = compareScopes[0]
        String compareScopeLabel = compareScopeDisplayName(compareScope.compareScopeId, compareScope.description)
        // RuleSetCompareSource belongs to its scope, which belongs to the RuleSet (compareScopeId → RuleSetCompareScope →
        // RuleSet). Both rows also carry a denormalized companyUserGroupId stamp, but the gate here is the RuleSet's:
        // canAccessTenantRecord above refused any other tenant's run, and the scope was read as that RuleSet's child.
        // So the sources are read by the already-validated compareScopeId.
        def sourceFinder = TenantScopedFinder.findGlobalUnscoped(
                ec, "darpan.rule.RuleSetCompareSource",
                "transitively tenant-owned; compareScopeId pre-gated via the active-tenant RuleSet above")
                .condition("compareScopeId", compareScope.compareScopeId)
        List sources = sourceFinder.useCache(false).list() ?: []
        if (!sources) {
            return [savedRun: null, error: "RuleSet ${savedRunId} compare scope '${compareScopeLabel}' defines no file-side sources."]
        }

        Map<String, Object> sourceBySide = [:]
        for (def source in sources) {
            String fileSide = normalizeUpper(source.fileSide)
            if (!(fileSide in [FILE_SIDE_1, FILE_SIDE_2])) {
                return [savedRun: null, error: "RuleSet ${savedRunId} compare scope '${compareScopeLabel}' has unsupported fileSide ${source.fileSide}."]
            }
            if (sourceBySide.containsKey(fileSide)) {
                return [savedRun: null, error: "RuleSet ${savedRunId} compare scope '${compareScopeLabel}' defines ${fileSide} more than once."]
            }
            sourceBySide[fileSide] = source
        }
        // HOW MANY SIDES A SCOPE LEGALLY HAS IS THE SCOPE'S OWN RULE, and it already exists as a pure,
        // unit-tested static (DAR-BE-049). Reusing it rather than re-asserting "exactly two" here is the
        // point: a second copy of the rule is how the adapter and this resolver would come to disagree
        // about whether an EVALUATE scope is valid, and only one of them gates the Run button.
        try {
            RuleSetCompareScopeAdapter.resolveActiveSides(
                    normalize(compareScope.scopeMode), sourceBySide.keySet(), compareScopeLabel)
        } catch (IllegalArgumentException e) {
            return [savedRun: null, error: "RuleSet ${savedRunId} ${e.message}"]
        }

        List<Map<String, Object>> systemOptions = buildRuleSetSystemOptions(ec, sourceBySide)
        return [
                savedRun  : buildRuleSetSavedRunRow(ec, ruleSet, compareScope, sourceBySide, systemOptions),
                ruleSet   : ruleSet,
                compareScope: compareScope,
                sourceBySide : sourceBySide,
                systemOptions: systemOptions,
                error       : null,
        ]
    }

    private static Map<String, Object> buildRuleSetSavedRunRow(def ec, def ruleSet, def compareScope,
            Map<String, Object> sourceBySide, List<Map<String, Object>> systemOptions = null) {
        List<Map<String, Object>> resolvedSystemOptions = systemOptions ?: buildRuleSetSystemOptions(ec, sourceBySide)
        return [
                savedRunId              : ruleSet.ruleSetId,
                runName                 : normalize(ruleSet.ruleSetName) ?: normalize(ruleSet.ruleSetId),
                description             : normalize(ruleSet.description),
                companyUserGroupId      : normalize(ruleSet.companyUserGroupId),
                companyLabel            : TenantAccessSupport.resolveTenantLabelForUserGroupId(ec, ruleSet.companyUserGroupId),
                runType                 : RUN_TYPE_RULESET,
                // DAR-BE-060. Carried on the row rather than gated inside the resolver: a disabled
                // run must still be readable and editable, or it could never be turned back on.
                isActive                : isRunEnabled(ruleSet),
                isArchived              : isRunArchived(ruleSet),
                ownerReconciliationId   : normalize(readFieldValue(ruleSet, "ownerReconciliationId")),
                reconciliationMappingId : null,
                ruleSetId               : ruleSet.ruleSetId,
                compareScopeId          : compareScope.compareScopeId,
                compareScopeDescription : compareScopeDisplayName(compareScope.compareScopeId, compareScope.description),
                // COMPARE or EVALUATE, defaulted the same way RuleSetCompareScopeAdapter defaults it
                // so a legacy row with a null column reads as COMPARE on the wire rather than as
                // "unknown". darpan-ui reads this to tell a single-sided run from a two-sided one
                // whose FILE_2 has gone missing - the two are indistinguishable by source count.
                scopeMode               : normalize(compareScope.scopeMode) ?: RuleSetCompareScopeAdapter.SCOPE_MODE_COMPARE,
                requiresSystemSelection : false,
                defaultFile1SystemEnumId: canonicalSystemEnumId(sourceBySide[FILE_SIDE_1]?.systemEnumId),
                defaultFile2SystemEnumId: canonicalSystemEnumId(sourceBySide[FILE_SIDE_2]?.systemEnumId),
                systemOptions           : resolvedSystemOptions,
                rules                   : collectRuleRows(ec, ruleSet.ruleSetId),
                // Wire-shape exclusion filters (values as a List) for both sides, sourced from
                // whatever RuleSetCompareSourceFilter rows currently exist — this Map builder is the
                // one shared response path for create#RuleSetRun, save#RuleSetRun, list#SavedRuns, and
                // resolveRuleSetRun/findSavedRunById, so wiring it here covers every "load" surface.
                file1ExcludeFilters     : buildExcludeFilterResponse(ec, sourceBySide[FILE_SIDE_1]),
                file2ExcludeFilters     : buildExcludeFilterResponse(ec, sourceBySide[FILE_SIDE_2]),
        ]
    }

    /**
     * Top-level record fields the rule set reads on one side, for the extract projection.
     *
     * A rule's path is accepted ONLY when it is provably relative to a single record: either it
     * carries no "[*]" wildcard at all, or it begins with the SAME "&lt;recordArray&gt;[*]" prefix the
     * side's own {@code primaryIdExpression} uses (e.g. "records[*]" from "$.records[*].orderId") —
     * mirroring {@link reconciliation.rule.FieldComparisonRuleLogicGenerator#fieldPathRelativeToPrimary}.
     * Anything else returns null for the WHOLE side. {@code topLevelRecordField} alone is NOT this
     * gate: it strips up to the FIRST "[*]" unconditionally and returns whatever follows, so it cannot
     * tell a genuinely nested per-record wildcard (e.g. {@code $.shipGroups[*].facilityId}, or the
     * file-2 {@code $[*].orderItems[*].sku} convention) apart from a safe "$.records[*].field" path —
     * both shapes make it return a plausible-but-wrong field name instead of null. This method gates
     * on the primary-ID prefix FIRST and only delegates to {@code topLevelRecordField} to name the
     * field once a path has already been proven safe.
     *
     * Null means "do not project this side" — a rule silently evaluating against a field the
     * projection dropped would report false differences, which is a far worse outcome than
     * transferring full records. The conservative answer is per-side: a nested path on file 2 must
     * not disable projection on file 1. A row that carries a path for neither side — an
     * unparsed/opaque expression, e.g. a bare-condition {@code ruleLogic} with no structured
     * file1FieldPath/file2FieldPath — can't be verified safe either, so it disables projection too.
     * A row that carries a path for only the OTHER side makes no claim about this one and is skipped.
     * An unrecognized {@code fileSide} returns null rather than silently defaulting to file 1.
     */
    static List<String> ruleKeepFieldsForSide(List<Map<String, Object>> ruleRows, String fileSide, Object primaryIdExpression) {
        String side = normalize(fileSide)
        boolean isFile1 = "FILE_1".equalsIgnoreCase(side)
        boolean isFile2 = "FILE_2".equalsIgnoreCase(side)
        if (!isFile1 && !isFile2) return null

        String pathKey = isFile2 ? "file2FieldPath" : "file1FieldPath"
        String otherPathKey = isFile2 ? "file1FieldPath" : "file2FieldPath"
        String recordArrayPrefix = ruleFieldPathRecordArrayPrefix(primaryIdExpression)

        Set<String> fields = new LinkedHashSet<String>()
        for (Map<String, Object> row : (ruleRows ?: [])) {
            String rawPath = normalize(row?.get(pathKey))
            if (!rawPath) {
                if (normalize(row?.get(otherPathKey))) continue
                return null
            }
            if (!isRuleFieldPathSafeForProjection(rawPath, recordArrayPrefix)) return null
            String fieldName = topLevelRecordField(rawPath)
            if (!fieldName) return null
            fields.add(fieldName)
        }
        return new ArrayList<String>(fields)
    }

    /**
     * The "&lt;recordArray&gt;[*]" prefix a side's primaryIdExpression establishes (e.g. "records[*]"
     * from "$.records[*].orderId"), normalized the same way {@code topLevelRecordField} normalizes
     * internally so the comparison in {@link #isRuleFieldPathSafeForProjection} is apples to apples.
     * Null when the expression is blank or carries no wildcard — every wildcarded rule path is then
     * rejected for that side, since there is nothing to check it against.
     */
    private static String ruleFieldPathRecordArrayPrefix(Object primaryIdExpression) {
        String normalized = normalizedSparkPathForRuleGate(normalize(primaryIdExpression))
        if (!normalized) return null
        int starIndex = normalized.indexOf("[*]")
        return starIndex >= 0 ? normalized.substring(0, starIndex + 3) : null
    }

    /** True when a rule field path is provably relative to a single record — see {@link #ruleKeepFieldsForSide}. */
    private static boolean isRuleFieldPathSafeForProjection(String rawPath, String recordArrayPrefix) {
        String normalized = normalizedSparkPathForRuleGate(rawPath)
        if (normalized == null) return false
        if (!normalized.contains("[*]")) return true
        if (!recordArrayPrefix) return false
        return normalized.startsWith(recordArrayPrefix + ".")
    }

    /**
     * Mirrors the normalization {@code topLevelRecordField} applies internally (strip a trailing
     * |NORMALIZER, expand to full JSONPath form, then strip the "$."/"$[*]." root).
     */
    private static String normalizedSparkPathForRuleGate(String rawExpression) {
        if (!rawExpression) return null
        try {
            String idExpr = (String) CompareIdExpressionSupport.splitIdExpression(rawExpression).idExpr
            if (!idExpr) return null
            return CompareIdExpressionSupport.normalizeSparkPath(CompareIdExpressionSupport.normalizeJsonIdExpr(idExpr))
        } catch (Exception ignored) {
            return null
        }
    }

    /**
     * Fields the extract file must keep for one compare source: the connector's base
     * identity/display fields, every join-key field configured for the side, and every top-level
     * field the rule set's rules read on that side. Returns null (no projection — full records)
     * when any rule's path on this side cannot be reduced to a top-level record field — see
     * {@link #ruleKeepFieldsForSide}. A rule that carries no structured field path on either side
     * (a raw-DRL rule, or a presence-only rule) falls into that same case and disables projection
     * for both sides. Rule sets whose rules all resolve to top-level fields on this side (the
     * common shape) still get the size win.
     */
    static List<String> resolveExtractKeepFields(def ec, Object source, Object baseFieldsCsv) {
        String compareScopeId = normalize(source?.compareScopeId)
        String fileSide = normalize(source?.fileSide)
        if (!compareScopeId || !fileSide) return null

        // Tenant-gated reads: a scope outside the active tenant yields null → no projection
        // (full records), never a cross-tenant read.
        def scope = TenantScopedFinder.findTenantScopedByIdQuiet(
                ec, "darpan.rule.RuleSetCompareScope", "compareScopeId", compareScopeId)
        if (scope == null) return null
        String ruleSetId = normalize(scope.ruleSetId)
        List<String> ruleKeepFields = []
        if (ruleSetId) {
            List<Map<String, Object>> ruleRows = collectRuleRows(ec, ruleSetId)
            if (ruleRows) {
                ruleKeepFields = ruleKeepFieldsForSide(ruleRows, fileSide, source?.primaryIdExpression)
                // Null means at least one rule reads a path projection cannot preserve.
                if (ruleKeepFields == null) return null
            }
        }

        Set<String> keepFields = new LinkedHashSet<String>()
        normalize(baseFieldsCsv)?.tokenize(",")?.each { Object field ->
            String name = normalize(field)
            if (name) keepFields.add(name)
        }

        List keyFieldRows = TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetCompareSourceKeyField")
                .condition("compareScopeId", compareScopeId).condition("fileSide", fileSide)
                .orderBy("sequenceNum").useCache(false).list() ?: []
        keyFieldRows.each { Object row ->
            String fieldName = topLevelRecordField(normalize(row.fieldExpression))
            if (fieldName) keepFields.add(fieldName)
        }
        if (!keyFieldRows) {
            String fieldName = topLevelRecordField(normalize(source?.primaryIdExpression))
            if (fieldName) keepFields.add(fieldName)
        }
        keepFields.addAll(ruleKeepFields)
        keepFields.addAll(conclusionReadFieldsForSide(ec, compareScopeId, fileSide))
        return keepFields ? new ArrayList<String>(keepFields) : null
    }

    /**
     * DAR-BE-097: the top-level fields this side's conclusion conditions read. Projected away (or never asked for), a
     * condition sees a blank: a NOT_BLANK / IN / WITHIN_HOURS never fires and a BLANK fires on every record. DAR-BE-192:
     * not a brain row's: its guard is never compiled into the tree and names a field no record has (an extract that
     * checks its fields refused it, gorjana R7). The caller has already tenant-gated the scope.
     */
    private static List<String> conclusionReadFieldsForSide(def ec, Object compareScopeId, Object fileSide) {
        String scopeId = normalize(compareScopeId)
        String side = normalize(fileSide)?.toUpperCase()
        if (!scopeId || !(side in ["FILE_1", "FILE_2"])) return []
        Set<String> brainRows = TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetConclusionRule")
                .condition("compareScopeId", scopeId).condition("engine", "BRAIN").useCache(false).list()
                .collect { String.valueOf(it.sequenceNum) } as Set<String>
        Set<String> lookupNames = conclusionLookupNames(ec, scopeId)
        Set<String> fields = new LinkedHashSet<String>()
        TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetConclusionCondition")
                .condition("compareScopeId", scopeId).condition("subject", side).useCache(false).list().each { Object row ->
            if (brainRows.contains(String.valueOf(row.sequenceNum))) return
            String fieldName = topLevelRecordField(normalize(row.fieldExpression))
            // DAR-BE-453: soByShopifyId.tranId reads the looked-up record; the side's read has no soByShopifyId to keep.
            if (fieldName && !lookupNames.contains(fieldName)) fields.add(fieldName)
        }
        return new ArrayList<String>(fields)
    }

    /** The names a scope's conclusion lookups attach their records under; none when it has none, or none that parse. */
    private static Set<String> conclusionLookupNames(def ec, String scopeId) {
        def scope = TenantScopedFinder.findTenantScopedByIdQuiet(ec, "darpan.rule.RuleSetCompareScope", "compareScopeId", scopeId)
        String json = normalize(scope?.conclusionLookupsJson)
        if (!json) return [] as Set<String>
        try {
            return ConclusionLookupSupport.parse(json).collect { normalize(it.name) }.findAll { it } as Set<String>
        } catch (IllegalArgumentException | groovy.json.JsonException ignored) {
            // the run's conclusion step refuses a malformed lookup list in words; the read keeps every name meanwhile
            return [] as Set<String>
        }
    }

    /**
     * Stored exclusion rows for one compare source, ordered by sequenceNum, with {@code
     * fieldExpression} exactly as the operator configured it (a JSONPath from the rules board).
     * Returns an empty list when the source has no rows, which is what keeps pre-feature rule sets
     * extracting exactly as they did before this feature. RuleSetCompareSourceFilter carries its own
     * denormalized companyUserGroupId (same shape as RuleSetCompareSourceKeyField above), so it is
     * read the same way — directly tenant-scoped, not via the transitively-owned findGlobalUnscoped
     * pattern used for RuleSetCompareSource itself.
     *
     * This is the LOAD shape (round-tripped back onto the board). Anything handing rules to a getter
     * wants {@link #resolveExtractExcludeFilters} instead.
     */
    static List<Map<String, Object>> readExcludeFilterRows(def ec, Object source) {
        String compareScopeId = normalize(source?.compareScopeId)
        String fileSide = normalize(source?.fileSide)
        if (!compareScopeId || !fileSide) return []

        List filterRows = TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetCompareSourceFilter")
                .condition("compareScopeId", compareScopeId).condition("fileSide", fileSide)
                .orderBy("sequenceNum").useCache(false).list() ?: []
        return filterRows.collect { Object row ->
            [
                    sequenceNum    : row.sequenceNum,
                    fieldExpression: normalize(row.fieldExpression),
                    operator       : normalize(row.operator),
                    filterValues   : normalize(row.filterValues),
            ] as Map<String, Object>
        }
    }

    /**
     * The same rules in GETTER shape: {@code fieldExpression} reduced from the stored JSONPath to the
     * top-level record key SourceFilterSupport.evaluate actually tests. Without this step the
     * board's {@code $.records[*].salesChannelEnumId} never matches a raw record key and every
     * configured exclusion is a silent no-op. Mirrors what resolveExtractKeepFields already does for
     * the sibling key-field expressions a hundred lines above.
     */
    static List<Map<String, Object>> resolveExtractExcludeFilters(def ec, Object source) {
        return SourceFilterSupport.toRecordFieldRules(readExcludeFilterRows(ec, source))
    }

    /**
     * Validate a submitted exclusion-filter payload and flatten each rule's value list into the
     * comma-separated form the entity stores. Throws rather than dropping a bad rule: a filter the
     * operator configured but Darpan silently ignored is the confusion this feature removes. The
     * stored shape produced here is finally run through SourceFilterSupport.parseRules — the single
     * source of truth for rule validity — so a save can never persist rows the getter would later
     * reject mid-run.
     */
    static List<Map<String, Object>> validateExcludeFilterPayload(Object rawFilters, String sourceLabel) {
        if (rawFilters == null) return []
        if (!(rawFilters instanceof Collection)) {
            throw new IllegalArgumentException("${sourceLabel} filters must be a list.".toString())
        }
        Collection rawList = (Collection) rawFilters
        if (rawList.size() > SourceFilterSupport.MAX_RULES_PER_SOURCE) {
            throw new IllegalArgumentException(
                    "${sourceLabel} defines ${rawList.size()} filters; the maximum is ${SourceFilterSupport.MAX_RULES_PER_SOURCE}.".toString())
        }
        List<Map<String, Object>> rows = []
        int position = 0
        for (Object raw : rawList) {
            position++
            if (!(raw instanceof Map)) {
                throw new IllegalArgumentException("${sourceLabel} filter ${position} is not a rule.".toString())
            }
            Map row = (Map) raw
            String fieldExpression = normalize(row.get("fieldExpression"))
            if (!fieldExpression) {
                throw new IllegalArgumentException("${sourceLabel} filter ${position} needs a field.".toString())
            }
            // Reject at SAVE what the getter would have to reject mid-run: the stored expression is
            // reduced to a top-level record key at dispatch (SourceFilterSupport.toRecordFieldRules),
            // and one that reduces to nothing could only ever match nothing.
            if (!topLevelRecordField(fieldExpression)) {
                throw new IllegalArgumentException(
                        "${sourceLabel} filter ${position} names field '${fieldExpression}', which does not resolve to a record field.".toString())
            }
            // Locale.ROOT, not the default locale: on a tr_TR JVM "exclude_in" upper-cases to
            // "EXCLUDE_İN" and the parseRules gate below rejects a rule the operator entered
            // correctly. Same fix already applied in SourceFilterSupport.parseRules.
            String operator = (normalize(row.get("operator")) ?: SourceFilterSupport.OPERATOR_EXCLUDE_IN).toUpperCase(Locale.ROOT)
            List<String> values = SourceFilterSupport.splitValues(
                    row.containsKey("values") ? row.get("values") : row.get("filterValues"))
            if (!values) {
                throw new IllegalArgumentException(
                        "${sourceLabel} filter ${position} needs at least one value.".toString())
            }
            if (values.size() > SourceFilterSupport.MAX_VALUES_PER_RULE) {
                throw new IllegalArgumentException(
                        "${sourceLabel} filter ${position} lists ${values.size()} values; the maximum is ${SourceFilterSupport.MAX_VALUES_PER_RULE}.".toString())
            }
            if (values.any { String value -> value.contains(",") }) {
                throw new IllegalArgumentException(
                        "${sourceLabel} filter ${position} contains a comma inside a value, which is not supported.".toString())
            }
            rows.add([fieldExpression: fieldExpression, operator: operator, filterValues: values.join(",")] as Map<String, Object>)
        }
        // parseRules is the single source of truth for rule validity — run the stored shape through
        // it now so a save can never persist rows the getter would later reject mid-run.
        SourceFilterSupport.parseRules(rows)
        return rows
    }

    /**
     * Loaded rules in wire shape: values as a List, not the stored comma-separated string, and
     * {@code fieldExpression} left as the STORED expression. The board matches this against the field
     * pill's own path, so reducing it to a bare record key here would orphan the mark.
     */
    static List<Map<String, Object>> buildExcludeFilterResponse(def ec, def source) {
        return readExcludeFilterRows(ec, source).collect { Map<String, Object> row ->
            [
                    sequenceNum    : row.sequenceNum,
                    fieldExpression: row.fieldExpression,
                    operator       : row.operator,
                    values         : SourceFilterSupport.splitValues(row.filterValues),
            ] as Map<String, Object>
        }
    }

    /**
     * Derives the top-level record field a JSONPath-style compare expression reads, e.g.
     * {@code $.records[*].externalId} → {@code externalId}, {@code $.records[*].items[*].sku} →
     * {@code items} (keeping the whole nested field), plain {@code id} → {@code id}.
     * Returns null when no safe field name can be derived (caller then skips that expression).
     *
     * Delegates to {@link CompareIdExpressionSupport#topLevelRecordField} — the implementation moved
     * there so the scheduled-automation dispatch path can share it without depending on this facade
     * package. This name stays as the facade-side entry point its existing callers and tests use.
     */
    static String topLevelRecordField(Object expression) {
        return CompareIdExpressionSupport.topLevelRecordField(expression)
    }

    /** DAR-BE-239: the extract parameter both run paths send the fields a side's rules read in. */
    static final String READ_FIELDS_PARAMETER = "readFields"

    /**
     * DAR-BE-239. The top-level record fields this side's enabled rules read, for an extract that selects a field only
     * when asked (OMS_GQL: paymentRefNums). Not a projection, so unlike {@link #ruleKeepFieldsForSide} nothing here can
     * drop a field: a path that names no field, or a rule for the other side only, is skipped.
     */
    static List<String> ruleReadFieldsForSide(List<Map<String, Object>> ruleRows, Object fileSide) {
        String side = normalize(fileSide)?.toUpperCase()
        if (!(side in ["FILE_1", "FILE_2"])) return []
        String pathKey = side == "FILE_2" ? "file2FieldPath" : "file1FieldPath"
        return (ruleRows ?: []).findAll { normalize(it?.get("enabled"))?.toUpperCase() != "N" }
                .collect { topLevelRecordField(it.get(pathKey)) }.findAll { it }.unique() as List<String>
    }

    /**
     * The readFields to send an extract service, or null when it does not declare the parameter or no rule or conclusion
     * condition reads a field on this side. Both run paths call this, so a scheduled run reads what an interactive one does (before DAR-BE-239 the
     * scheduled path sent no fields and its transaction rule compared against nothing).
     */
    static List<String> extractReadFields(def ec, String extractServiceName, Object compareScopeId, Object fileSide) {
        if (!extractServiceName || !ec?.service?.getServiceDefinition(extractServiceName)?.inParameterNameList
                ?.contains(READ_FIELDS_PARAMETER)) return null
        String scopeId = normalize(compareScopeId)
        if (!scopeId) return null
        // Tenant-gated: a scope outside the active tenant reads as none, never another tenant's rules.
        def scope = TenantScopedFinder.findTenantScopedByIdQuiet(ec, "darpan.rule.RuleSetCompareScope", "compareScopeId", scopeId)
        if (scope == null) return null
        // DAR-CLIENT-006: and the fields its conclusion tree reads (Steve Madden's sync grace: HotWax lastUpdatedTxStamp,
        // asked for by nothing else on a read that excludes stores and channels).
        List<String> fields = (ruleReadFieldsForSide(collectRuleRows(ec, scope.ruleSetId), fileSide) +
                conclusionReadFieldsForSide(ec, scopeId, fileSide)).unique()
        return fields ?: null
    }

    static List<Map<String, Object>> collectRuleRows(def ec, Object rawRuleSetId) {
        String ruleSetId = normalize(rawRuleSetId)
        if (!ruleSetId) return []

        // Rule has no companyUserGroupId — gate transitively via parent RuleSet (directly-owned).
        def ruleFinder = TenantScopedFinder.findTenantScopedChildren(
                ec, "darpan.rule.Rule", "darpan.rule.RuleSet", "ruleSetId", ruleSetId, "ruleSetId")
        List rules = ruleFinder ? ruleFinder.orderBy("sequenceNum,ruleId").useCache(false).list() ?: [] : []

        return rules.collect { rule ->
            Map<String, Object> expressionData = parseRuleExpression(rule.expression)
            [
                    ruleId        : normalize(rule.ruleId),
                    sequenceNum   : rule.sequenceNum,
                    ruleText      : normalize(rule.ruleText),
                    ruleName      : normalize(rule.ruleName),
                    ruleLogic     : normalize(rule.ruleLogic),
                    ruleType      : normalize(rule.ruleType),
                    expression    : normalize(rule.expression),
                    enabled       : normalize(rule.enabled),
                    severity      : normalize(rule.severity),
                    file1FieldPath: normalize(expressionData.file1FieldPath),
                    file2FieldPath: normalize(expressionData.file2FieldPath),
                    operator      : normalize(expressionData.operator),
                    preActions    : normalizePreActions(expressionData.preActions ?: expressionData.preAction),
            ].findAll { String key, Object value -> value != null }
        } as List<Map<String, Object>>
    }

    static List<Map<String, String>> normalizePreActions(Object rawPreActions) {
        if (rawPreActions == null) return null

        Collection values = rawPreActions instanceof Collection ? (Collection) rawPreActions : [rawPreActions]
        List<Map<String, String>> normalized = values.collectMany { Object rawValue ->
            if (rawValue instanceof Map) {
                String action = normalizePreAction(((Map) rawValue).action ?: ((Map) rawValue).preAction)
                String fieldSide = normalizePreActionFieldSide(((Map) rawValue).fieldSide ?: ((Map) rawValue).field ?: ((Map) rawValue).side)
                return action && fieldSide ? [[fieldSide: fieldSide, action: action]] : []
            }

            String action = normalizePreAction(rawValue)
            return action ? [[fieldSide: "file1", action: action], [fieldSide: "file2", action: action]] : []
        } as List<Map<String, String>>

        Set<String> seen = [] as Set
        normalized = normalized.findAll { Map<String, String> entry ->
            String key = "${entry.fieldSide}:${entry.action}"
            if (seen.contains(key)) return false
            seen.add(key)
            return true
        }

        return normalized ? normalized : null
    }

    static String normalizePreAction(Object rawPreAction) {
        String value = normalizeUpper(rawPreAction)
        if (value in ["STRING_TO_INTEGER", "TO_INT", "TO_INTEGER"]) return "STRING_TO_INT"
        if (value == "TO_NUMBER") return "STRING_TO_NUMBER"
        return value in ["STRING_TO_INT", "STRING_TO_NUMBER"] ? value : null
    }

    static String normalizePreActionFieldSide(Object rawFieldSide) {
        String value = normalizeLower(rawFieldSide)
        if (value in ["file1", "file_1", "left"]) return "file1"
        if (value in ["file2", "file_2", "right"]) return "file2"
        return null
    }

    static Map<String, Object> parseRuleExpression(Object rawExpression) {
        String expression = normalize(rawExpression)
        if (!expression) return [:]

        try {
            Object parsed = new JsonSlurper().parseText(expression)
            return parsed instanceof Map ? (Map<String, Object>) parsed : [:]
        } catch (Exception e) {
            logger.warn("Failed to parse rule expression JSON", e)
            return [:]
        }
    }

    /**
     * OC241: the ownership gate for every extracted side a saved run or an automation stores. An API side is checked
     * through its own system's connector; a database side names a DatabaseSourceQuery whatever system it is labelled
     * with, so it is checked through the DATABASE connector (the active tenant's own row, else refused as missing).
     */
    static Map<String, Object> resolveSourceConfig(def ec, String sourceLabel, Object rawSourceTypeEnumId,
            Object rawSystemEnumId, Object rawSourceConfigId, Object rawSourceConfigType) {
        boolean database = normalize(rawSourceTypeEnumId) == SOURCE_TYPE_DB
        return resolveApiSourceConfig(ec, sourceLabel, database ? SYSTEM_DATABASE : rawSystemEnumId, rawSourceConfigId,
                rawSourceConfigType)
    }

    static Map<String, Object> resolveApiSourceConfig(def ec, String sourceLabel, Object rawSystemEnumId,
            Object rawSourceConfigId, Object rawSourceConfigType) {
        String systemEnumId = canonicalSystemEnumId(rawSystemEnumId)
        String sourceConfigId = normalize(rawSourceConfigId)
        String sourceConfigType = normalize(rawSourceConfigType)

        // Resolved once and reused below for dispatch, instead of a second call to
        // expectedSourceConfigType(ec, systemEnumId) — same registry row, same result.
        Map<String, Object> connector = SourceSystemConnectorSupport.resolve(ec, systemEnumId)
        String expectedType = connector?.expectedSourceConfigType
        if (expectedType && !sourceConfigId) {
            ec.message.addError("${sourceLabel} API source requires sourceConfigId for ${systemEnumId}.")
            return [sourceConfigId: null, sourceConfigType: null]
        }
        if (!sourceConfigId) return [sourceConfigId: null, sourceConfigType: null]

        if (expectedType && sourceConfigType && sourceConfigType != expectedType) {
            ec.message.addError("${sourceLabel} sourceConfigType '${sourceConfigType}' is not valid for ${systemEnumId}.")
            return [sourceConfigId: sourceConfigId, sourceConfigType: sourceConfigType]
        }
        sourceConfigType = sourceConfigType ?: expectedType

        // Registry-driven dispatch: which validator applies (and therefore which endpoint gate
        // fires) is decided by the connector row's OWN configEntityName, not a per-systemEnumId
        // switch. This is what lets a new endpoint sharing an existing config entity — OMS_RETURNS,
        // OMS_TRANSFER_ORDERS, OMS_RECON_ORDERS, SHOPIFY_RETURN_REFS, ... — reach the same gate its
        // base system already had, with no new case needed here. Each validator receives the run's
        // REAL systemEnumId (not a hardcoded constant) so requireEndpointEnabledForSide checks the
        // endpoint the run actually names, never a fixed parent.
        String configTypeEnumId = SourceEndpointAccessSupport.configTypeForEntityName(connector?.configEntityName as String)
        if (configTypeEnumId == SharedConfigAccessSupport.CONFIG_TYPE_SHOPIFY_AUTH) {
            validateShopifyAuthConfig(ec, sourceLabel, sourceConfigId, systemEnumId)
        } else if (configTypeEnumId == SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS) {
            validateHotWaxOmsConfig(ec, sourceLabel, sourceConfigId, systemEnumId)
        } else if (systemEnumId == SYSTEM_NETSUITE) {
            // NetSuite's connector row carries no configEntityName by design (no automation
            // extractor — see SourceSystemConnectorSeedData.xml) so it can never resolve through the
            // registry branches above; dispatch stays a direct, unchanged call.
            validateNetSuiteAuthConfig(ec, sourceLabel, sourceConfigId)
        } else if (configTypeEnumId) {
            // OC212: any other shareable config type (a data-defined system on NsAuthConfig) passes the same
            // owner-or-shared, active, enabled gate; it had no validator at all
            validateSharedConfig(ec, sourceLabel, sourceConfigId, configTypeEnumId, systemEnumId)
        } else if (connector?.configEntityName) {
            // OC212: a config row no tenant shares (a SuiteQL or database query) must be the tenant's own, as its
            // extractor checks at read time; an entity with no tenant field is refused (fail closed)
            validateTenantOwnedConfig(ec, sourceLabel, sourceConfigId, connector.configEntityName as String)
        }
        // else: a system whose connector names no config (e.g. SAPI, or no connector row at all): no validator.

        return [sourceConfigId: sourceConfigId, sourceConfigType: sourceConfigType]
    }

    static String expectedSourceConfigType(def ec, Object rawSystemEnumId) {
        // Config over code: the expected source-config type now comes from the SourceSystemConnector
        // registry (the same source of truth the automation path reads), not a hardcoded switch.
        return SourceSystemConnectorSupport.resolve(ec, rawSystemEnumId)?.expectedSourceConfigType
    }

    /**
     * Shared by both saved-run guards so the two cannot drift. Absent access row means enabled — do
     * not "optimise" this into a finder condition.
     */
    static void requireEndpointEnabledForSide(def ec, String configTypeEnumId, String configId,
                                              String systemEnumId) {
        if (!SourceEndpointAccessSupport.isEndpointEnabled(ec, configTypeEnumId, configId, systemEnumId)) {
            ec.message.addError("Source config ${configId} is not enabled for ${systemEnumId}.".toString())
        }
    }

    protected static void validateShopifyAuthConfig(def ec, String sourceLabel, String sourceConfigId,
                                                     String systemEnumId = SYSTEM_SHOPIFY) {
        // DAR-BE-005 seam B: a config reachable in the settings list must also be referenceable.
        // findGlobalUnscoped loads by explicit PK; canActiveTenantUseConfig gates it immediately —
        // owner OR peer-group member. With zero grants this is exactly the old tenant-only behavior.
        def config = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.SHOPIFY_AUTH_CONFIG,
                        "source config resolved by explicit PK; SharedConfigAccessSupport gates " +
                        "owner-or-shared access on the next line (DAR-BE-005)")
                .condition("shopifyAuthConfigId", sourceConfigId)
                .useCache(false)
                .one()
        // Deliberately ONE message for both "no such row" and "row exists but this tenant has no
        // standing over it" (not owner, not a peer). This is not a downgrade — it's required.
        // findTenantScoped (pre-DAR-BE-005) pre-filtered by tenant at the QUERY level, so a
        // foreign-owned row was simply invisible and this exact text was the only message a
        // zero-grant caller could ever see; splitting it into a more specific "is not available"
        // message would both break that byte-identical behavior AND reopen a cross-tenant
        // existence oracle (sourceConfigId is caller-supplied via saved runs and rule sets, so a
        // caller with no standing must not be able to learn whether an id exists ANYWHERE by which
        // message comes back — see SharedConfigGrantSupport.resolveAndAuthorize, d272fd7, for the
        // same ruling applied to the grant/revoke path).
        if (config == null || !SharedConfigAccessSupport.canActiveTenantUseConfig(ec,
                SharedConfigAccessSupport.CONFIG_TYPE_SHOPIFY_AUTH, config)) {
            ec.message.addError("${sourceLabel} Shopify auth config '${sourceConfigId}' was not found.")
            return
        }
        if (normalize(config.isActive) == "N") {
            ec.message.addError("${sourceLabel} Shopify auth config '${sourceConfigId}' is inactive.")
        }
        requireEndpointEnabledForSide(ec, SharedConfigAccessSupport.CONFIG_TYPE_SHOPIFY_AUTH, sourceConfigId,
                systemEnumId)
    }

    protected static void validateHotWaxOmsConfig(def ec, String sourceLabel, String sourceConfigId,
                                                   String systemEnumId = SYSTEM_HOTWAX_OMS) {
        // DAR-BE-005 seam B: a config reachable in the settings list must also be referenceable.
        // findGlobalUnscoped loads by explicit PK; canActiveTenantUseConfig gates it immediately —
        // owner OR peer-group member. With zero grants this is exactly the old tenant-only behavior.
        def config = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.HOT_WAX_OMS_REST_SOURCE_CONFIG,
                        "source config resolved by explicit PK; SharedConfigAccessSupport gates " +
                        "owner-or-shared access on the next line (DAR-BE-005)")
                .condition("omsRestSourceConfigId", sourceConfigId)
                .useCache(false)
                .one()
        // Deliberately ONE message for both "no such row" and "row exists but this tenant has no
        // standing over it" (not owner, not a peer). This is not a downgrade — it's required.
        // findTenantScoped (pre-DAR-BE-005) pre-filtered by tenant at the QUERY level, so a
        // foreign-owned row was simply invisible and this exact text was the only message a
        // zero-grant caller could ever see; splitting it into a more specific "is not available"
        // message would both break that byte-identical behavior AND reopen a cross-tenant
        // existence oracle (sourceConfigId is caller-supplied via saved runs and rule sets, so a
        // caller with no standing must not be able to learn whether an id exists ANYWHERE by which
        // message comes back — see SharedConfigGrantSupport.resolveAndAuthorize, d272fd7, for the
        // same ruling applied to the grant/revoke path).
        if (config == null || !SharedConfigAccessSupport.canActiveTenantUseConfig(ec,
                SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS, config)) {
            ec.message.addError("${sourceLabel} HotWax source config '${sourceConfigId}' was not found.")
            return
        }
        if (normalize(config.isActive) == "N") {
            ec.message.addError("${sourceLabel} HotWax source config '${sourceConfigId}' is inactive.")
        }
        requireEndpointEnabledForSide(ec, SharedConfigAccessSupport.CONFIG_TYPE_HOTWAX_OMS, sourceConfigId,
                systemEnumId)
    }

    /** OC212: a registered shareable config by its registry row: one message for missing and not-yours (no existence oracle). */
    protected static void validateSharedConfig(def ec, String sourceLabel, String sourceConfigId, String configTypeEnumId,
                                               String systemEnumId) {
        Map<String, String> type = SharedConfigAccessSupport.configType(configTypeEnumId)
        def config = TenantScopedFinder.findGlobalUnscoped(ec, type.entityName,
                        "source config resolved by explicit PK; SharedConfigAccessSupport gates owner-or-shared access " +
                        "on the next line (DAR-BE-005, OC212)")
                .condition(type.pkField, sourceConfigId).useCache(false).one()
        if (config == null || !SharedConfigAccessSupport.canActiveTenantUseConfig(ec, configTypeEnumId, config)) {
            ec.message.addError("${sourceLabel} ${type.label} '${sourceConfigId}' was not found.")
            return
        }
        if (normalize(config.isActive) == "N") ec.message.addError("${sourceLabel} ${type.label} '${sourceConfigId}' is inactive.")
        requireEndpointEnabledForSide(ec, configTypeEnumId, sourceConfigId, systemEnumId)
    }

    /** OC212: a config row only its own tenant uses (no sharing): the active tenant's, or refused as missing. */
    protected static void validateTenantOwnedConfig(def ec, String sourceLabel, String sourceConfigId, String entityName) {
        String notFound = "${sourceLabel} source config '${sourceConfigId}' was not found.".toString()
        def definition = ec.entity.getEntityDefinition(entityName)
        List<String> pk = definition?.getPkFieldNames() as List<String>
        if (pk?.size() != 1 || !definition.isField("companyUserGroupId")) {
            ec.message.addError(notFound)
            return
        }
        def config = TenantScopedFinder.findGlobalUnscoped(ec, entityName,
                        "source config resolved by explicit PK; its companyUserGroupId is checked against the active " +
                        "tenant on the next line (OC212)")
                .condition(pk[0], sourceConfigId).useCache(false).one()
        if (!TenantAccessSupport.canAccessTenantRecord(ec, config)) {
            ec.message.addError(notFound)
            return
        }
        if (definition.isField("isActive") && normalize(config.isActive) == "N") {
            ec.message.addError("${sourceLabel} source config '${sourceConfigId}' is inactive.")
        }
    }

    protected static void validateNetSuiteAuthConfig(def ec, String sourceLabel, String sourceConfigId) {
        // DAR-BE-005 seam B: a config reachable in the settings list must also be referenceable.
        // findGlobalUnscoped loads by explicit PK; canActiveTenantUseConfig gates it immediately —
        // owner OR peer-group member. With zero grants this is exactly the old tenant-only behavior.
        def config = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.NS_AUTH_CONFIG,
                        "source config resolved by explicit PK; SharedConfigAccessSupport gates " +
                        "owner-or-shared access on the next line (DAR-BE-005)")
                .condition("nsAuthConfigId", sourceConfigId)
                .useCache(false)
                .one()
        // Deliberately ONE message for both "no such row" and "row exists but this tenant has no
        // standing over it" (not owner, not a peer). This is not a downgrade — it's required.
        // findTenantScoped (pre-DAR-BE-005) pre-filtered by tenant at the QUERY level, so a
        // foreign-owned row was simply invisible and this exact text was the only message a
        // zero-grant caller could ever see; splitting it into a more specific "is not available"
        // message would both break that byte-identical behavior AND reopen a cross-tenant
        // existence oracle (sourceConfigId is caller-supplied via saved runs and rule sets, so a
        // caller with no standing must not be able to learn whether an id exists ANYWHERE by which
        // message comes back — see SharedConfigGrantSupport.resolveAndAuthorize, d272fd7, for the
        // same ruling applied to the grant/revoke path).
        if (config == null || !SharedConfigAccessSupport.canActiveTenantUseConfig(ec,
                SharedConfigAccessSupport.CONFIG_TYPE_NS_AUTH, config)) {
            ec.message.addError("${sourceLabel} NetSuite auth config '${sourceConfigId}' was not found.")
            return
        }
        if (normalize(config.isActive) == "N") {
            ec.message.addError("${sourceLabel} NetSuite auth config '${sourceConfigId}' is inactive.")
        }
    }

    static List<Map<String, Object>> buildRuleSetSystemOptions(def ec, Map<String, Object> sourceBySide) {
        [FILE_SIDE_1, FILE_SIDE_2].collect { String fileSide ->
            def source = sourceBySide[fileSide]
            if (!source) return null

            String systemEnumId = canonicalSystemEnumId(source.systemEnumId)
            def systemEnum = FacadeSupport.findEnum(ec,systemEnumId)
            def fileTypeEnum = FacadeSupport.findEnum(ec,source.fileTypeEnumId)
            def sourceTypeEnum = FacadeSupport.findEnum(ec, source.sourceTypeEnumId)
            def systemMessageRemote = source.systemMessageRemoteId ? TenantScopedFinder.findGlobalUnscoped(
                    ec, "moqui.service.message.SystemMessageRemote",
                    "framework global remote config — not tenant-owned")
                    .condition("systemMessageRemoteId", source.systemMessageRemoteId)
                    .useCache(false)
                    .one() : null
            // The connector registry's OWN endpoint label for THIS run's system, preferred ahead of the
            // shared SystemMessageRemote row's description. remoteId is deliberately shared across a
            // system family (SHOPIFY_RETURN_REFS reuses SHOPIFY's SHOPIFY_REMOTE; OMS_RETURNS,
            // OMS_RECON_ORDERS and OMS_TRANSFER_ORDERS all reuse OMS's HOTWAX_ORDERS_API — see
            // SourceSystemConnectorSeedData.xml), so the ONE global SystemMessageRemote row that id
            // resolves to cannot itself distinguish which sibling endpoint a run actually uses; its
            // description is whatever the FIRST endpoint to touch ensureVirtualApiOrdersRemote set it
            // to (in practice the canonical parent's label, e.g. "Admin GraphQL Orders"), and every
            // other endpoint sharing that remoteId inherited that same wrong label. The registry has no
            // such collision — SourceSystemConnector is keyed by the run's own systemEnumId — so resolve
            // there first. Falls through to the old chain when no connector row is registered for this
            // systemEnumId (kept for any bespoke SystemMessageRemote outside the registry).
            def systemConnector = source.systemMessageRemoteId ? SourceSystemConnectorSupport.resolve(ec, systemEnumId) : null
            return [
                    fileSide          : fileSide,
                    enumId            : systemEnumId,
                    enumCode          : normalize(systemEnum?.enumCode),
                    description       : normalize(systemEnum?.description),
                    label             : resolveEnumLabel(ec, systemEnumId, source.systemEnumId as String),
                    // The system FAMILY this run's source belongs to — "Shopify" for
                    // SHOPIFY_RETURN_REFS, "HotWax" for OMS_RETURNS — read off the enum's own
                    // parentEnumId, which is what the create wizard's two-step picker groups by.
                    // `label` above names the ENDPOINT once endpoint-level enums exist, so a
                    // surface that means to name the system (the manager page's System card) has
                    // no other way to get it. Absent for the parent enums themselves (SHOPIFY,
                    // OMS), whose own label already is the system name.
                    systemParentEnumId: normalize(systemEnum?.parentEnumId),
                    systemParentLabel : resolveEnumLabel(ec, normalize(systemEnum?.parentEnumId), null),
                    fileTypeEnumId    : normalize(source.fileTypeEnumId),
                    fileTypeLabel     : fileTypeEnum ? FacadeSupport.enumLabel(fileTypeEnum) : null,
                    idFieldExpression : normalize(source.primaryIdExpression),
                    idFieldExpressions: resolveKeyFieldExpressions(source),
                    schemaFileName    : normalize(source.schemaFileName),
                    sourceTypeEnumId  : normalize(source.sourceTypeEnumId),
                    sourceTypeLabel   : sourceTypeEnum ? FacadeSupport.enumLabel(sourceTypeEnum) : null,
                    systemMessageRemoteId   : normalize(source.systemMessageRemoteId),
                    systemMessageRemoteLabel: normalize(systemConnector?.endpointLabel) ?:
                            normalize(systemMessageRemote?.description) ?:
                            virtualSystemRemoteLabel(systemEnumId, source.systemMessageRemoteId, source.sourceConfigType) ?:
                            normalize(systemMessageRemote?.systemMessageRemoteId),
                    sourceConfigId          : normalize(source.sourceConfigId),
                    sourceConfigType        : normalize(source.sourceConfigType),
                    // DAR-UI-064: the side's own choices, so a run's settings can show what it reads.
                    duplicateKeyHandling    : normalize(source instanceof Map ? ((Map) source).get("duplicateKeyHandling") : source?.duplicateKeyHandling),
                    extractParametersJson   : normalize(darpan.reconciliation.automation.SourceExtractOptionsSupport.storedOn(source)),
            ]
        }.findAll { it != null } as List<Map<String, Object>>
    }

    // Composite-key sides store their ordered key fields as RuleSetCompareSourceKeyField rows (via the
    // `keyFields` relationship on RuleSetCompareSource) rather than in primaryIdExpression, which is
    // left null for those sides. This surfaces the ordered field list either way so the saved-run load
    // path (list#SavedRuns) can hand the UI an editable composite draft.
    private static List<String> resolveKeyFieldExpressions(def source) {
        // The real load path passes a RuleSetCompareSource EntityValue (which supports the keyFields
        // relationship); some unit tests stub `source` as a plain Map, which has no findRelated — only
        // traverse the relationship for genuine entities, and read scalars via Map.get for both shapes.
        List keyFields = (source instanceof org.moqui.entity.EntityValue)
                ? (source.findRelated("keyFields", null, ["sequenceNum"], false, false) ?: [])
                : []
        if (keyFields) return keyFields.collect { normalize(it.get("fieldExpression")) }.findAll { it }
        String single = normalize(source.get("primaryIdExpression"))
        return single ? [single] : []
    }

    static String resolveEnumLabel(def ec, Object enumId, String fallback = null) {
        String normalized = normalize(enumId)
        if (!normalized) return fallback
        def enumValue = FacadeSupport.findEnum(ec, normalized)
        return enumValue ? FacadeSupport.enumLabel(enumValue) : (fallback ?: normalized)
    }

    private static String virtualSystemRemoteLabel(Object systemEnumId, Object systemMessageRemoteId, Object sourceConfigType) {
        if (isVirtualShopifyOrdersRemote(systemEnumId, systemMessageRemoteId, sourceConfigType)) {
            return SHOPIFY_ORDERS_ENDPOINT_LABEL
        }
        return null
    }

    static boolean isVirtualApiOrdersRemote(Object systemEnumId, Object systemMessageRemoteId, Object sourceConfigType) {
        return isVirtualShopifyOrdersRemote(systemEnumId, systemMessageRemoteId, sourceConfigType)
    }

    static boolean isVirtualShopifyOrdersRemote(Object systemEnumId, Object systemMessageRemoteId, Object sourceConfigType) {
        if (canonicalSystemEnumId(systemEnumId) != SYSTEM_SHOPIFY) return false
        if (normalize(systemMessageRemoteId) != SHOPIFY_ORDERS_REMOTE_ID) return false
        String normalizedSourceConfigType = normalize(sourceConfigType)
        return !normalizedSourceConfigType || normalizedSourceConfigType == SOURCE_CONFIG_TYPE_SHOPIFY_AUTH
    }

    // One registry-driven virtual-remote builder replacing the per-system ensureVirtual{HotWax,Shopify}
    // builders: the SystemMessageRemote's id / label / sendUrl / sendServiceName come from the resolved
    // SourceSystemConnector row (config over code). The isVirtual* guards keep the current activation
    // rules (canonical system + known remoteId + matching/blank sourceConfigType).
    static def ensureVirtualApiOrdersRemote(def ec, Object systemEnumId, Object systemMessageRemoteId, Object sourceConfigType) {
        if (!isVirtualApiOrdersRemote(systemEnumId, systemMessageRemoteId, sourceConfigType)) return null
        Map<String, Object> connector = SourceSystemConnectorSupport.resolve(ec, canonicalSystemEnumId(systemEnumId))
        String remoteId = normalize(connector?.remoteId)
        if (!remoteId) return null

        def existing = TenantScopedFinder.findGlobalUnscoped(ec, "moqui.service.message.SystemMessageRemote",
                        "virtual framework remote config — not tenant-owned")
                .condition("systemMessageRemoteId", remoteId)
                .useCache(false)
                .one()
        if (existing) return existing

        ec.service.sync()
                .name("store#moqui.service.message.SystemMessageRemote")
                .parameters([
                        systemMessageRemoteId: remoteId,
                        description          : connector.endpointLabel,
                        sendUrl              : connector.sendUrlTemplate,
                        sendServiceName      : connector.remoteSendServiceName,
                ])
                .disableAuthz()
                .call()
        return TenantScopedFinder.findGlobalUnscoped(ec, "moqui.service.message.SystemMessageRemote",
                        "virtual framework remote config — not tenant-owned")
                .condition("systemMessageRemoteId", remoteId)
                .useCache(false)
                .one()
    }

    /**
     * Non-cached enum lookup used by XML service callers that need fresh reads
     * (e.g. after upgrade-data inserts in tests). FacadeSupport.findEnum is cached.
     */
    static def findEnum(def ec, Object enumId) {
        String normalized = normalize(enumId)
        if (!normalized) return null
        return TenantScopedFinder.findGlobalUnscoped(ec, "moqui.basic.Enumeration",
                        "framework enum reference data — not tenant-owned")
                .condition("enumId", normalized)
                .useCache(false)
                .one()
    }

    static String canonicalSystemEnumId(Object systemEnumId) {
        String normalized = normalize(systemEnumId)
        if (!normalized) return null

        String lookupKey = normalized.replaceAll(/[\s_-]/, "").toUpperCase()
        switch (lookupKey) {
            case "DARSYSOMS":
            case "HOTWAX":
            case "OMS":
                return SYSTEM_HOTWAX_OMS
            case "DARSYSSHOPIFY":
            case "SHOPIFY":
                return SYSTEM_SHOPIFY
            case "DARSYSNETSUITE":
            case "NETSUITE":
                return SYSTEM_NETSUITE
            case "DARSYSSAPI":
            case "SAPI":
                return SYSTEM_SAPI
            default:
                return normalized
        }
    }

    /**
     * DAR-OPS-029 OC18 (DAR-BE-362, errors-warnings-to-alerts-room-only). A verify check that did not finish leaves the run
     * this warning: its processingWarnings reach the completion message a client's room is sent, so it names the check and
     * never the error.
     */
    static String checkIncompleteWarning(String checkLabel) {
        return "${checkLabel} did not finish; this run's results may be incomplete.".toString()
    }

    /** The alerts-room text for a check that did not finish: tenant, run, run result and the raw errors, capped. Null with no errors. */
    static String checkFailureAlertText(Map run, String checkLabel, List rawErrors) {
        List<String> errors = (rawErrors ?: []).collect { normalize(it) }.findAll { it } as List<String>
        if (!errors) return null
        String detail = errors.join("; ")
        if (detail.length() > ErrorChatSupport.ERROR_MAX_CHARS) detail = detail.substring(0, ErrorChatSupport.ERROR_MAX_CHARS)
        String where = [normalize(run?.companyUserGroupId), normalize(run?.runName),
                        normalize(run?.reconciliationRunResultId) ? "run ${normalize(run.reconciliationRunResultId)}" : null]
                .findAll { it }.join(" · ")
        return "${checkLabel} did not finish${where ? ' · ' + where : ''}: ${detail}".toString()
    }

    /** Sends a check's raw errors to Darpan's alerts room, never a client's. Never throws (postAlertText does not). */
    static void alertCheckFailure(def ec, Map run, String checkLabel, List rawErrors) {
        String text = checkFailureAlertText(run, checkLabel, rawErrors)
        if (text) ErrorChatSupport.postAlertText(ec, text)
    }

    /**
     * DAR-OPS-029 OC19 (DAR-BE-390/393, parity with AutomationExecutionSupport's closeAsNoData). Whether a manual run closes
     * as NO_DATA, and why. Before the compare (compareResult null): a side (an evaluate: its one side) that read 0 records. After
     * it: a side whose Spark Keep kept 0 (keepSummaryBySide). Null when the run compares on. Otherwise [finding, file1, file2]:
     * the AutomationNoDataJudge finding (null for a quiet day, ONE_SIDE_EMPTY / KEPT_NOTHING for a run error) and each side as
     * the judge reads it (readCount = what was read, recordCount = what was kept). A manual run has no prior run to excuse a
     * first kept-nothing day, so priorKept is null. An unknown count (null) is never an empty side.
     */
    static Map<String, Object> manualNoDataClose(String label1, String label2, Map file1Result, Map file2Result, Map compareResult,
                                                 boolean evaluateMode) {
        Map keep = compareResult?.keepSummaryBySide instanceof Map ? (Map) compareResult.keepSummaryBySide : null
        Closure<Map> judged = { Map result, String sideKey ->
            if (result == null) return null
            Map side = new LinkedHashMap(result)
            if (side.readCount == null) side.readCount = result.recordCount
            Object kept = keep?.get(sideKey) instanceof Map ? ((Map) keep.get(sideKey)).get("keptCount") : null
            if (kept instanceof Number) side.recordCount = ((Number) kept).intValue()
            return side
        }
        Map side1 = judged(file1Result, "file1")
        Map side2 = evaluateMode ? null : judged(file2Result, "file2")
        Closure<Boolean> empty = { Map side, Map raw, String sideKey ->
            if (side == null) return false
            if (compareResult == null) return raw?.recordCount != null && (raw.recordCount as Integer) == 0
            return keep?.get(sideKey) instanceof Map && (side.recordCount as Integer) == 0
        }
        boolean close = empty(side1, file1Result, "file1") || (!evaluateMode && empty(side2, file2Result, "file2"))
        if (!close) return null
        Map<String, String> finding = darpan.reconciliation.automation.AutomationNoDataJudge.closeFinding(
                false, label1, label2, side1, side2, compareResult, evaluateMode, null)
        return [finding: finding, file1: side1, file2: side2]
    }

    private static final List<String> SAVED_RUN_SEARCH_FIELDS = ["savedRunId", "runName", "description", "companyUserGroupId",
            "companyLabel", "runType", "reconciliationMappingId", "ruleSetId", "compareScopeId", "compareScopeDescription"].asImmutable()

    protected static boolean savedRunMatches(Map<String, Object> row, String search) {
        return rowMatches(row, SAVED_RUN_SEARCH_FIELDS, search)
    }

    /**
     * DAR-OPS-029 S99-064: a list row matches a (lowercased) search when one of its named fields, or one of its system
     * options' labels or enum codes, contains it. The saved-run and mapping lists share it.
     */
    static boolean rowMatches(Map<String, Object> row, List<String> fields, String search) {
        List<Object> values = fields.collect { String field -> row.get(field) }
        if (row.systemOptions instanceof Collection) {
            ((Collection) row.systemOptions).each { Object option -> values << option?.label; values << option?.enumCode }
        }
        return values.any { Object value -> value?.toString()?.toLowerCase()?.contains(search) }
    }
}
