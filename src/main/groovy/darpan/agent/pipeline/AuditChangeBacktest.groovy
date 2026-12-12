package darpan.agent.pipeline

import darpan.audit.AuditAutomationSupport
import darpan.audit.AuditPeriods
import darpan.audit.AuditSettingsSupport
import darpan.datasource.DataDefinedExtract
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.DiffDocumentStreamSupport
import darpan.facade.reconciliation.RunConclusionStep
import darpan.facade.reconciliation.RunVerificationSupport
import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.automation.ExtractReplaySupport
import darpan.reconciliation.conclusion.ConclusionCatalogSupport
import darpan.reconciliation.conclusion.ConclusionKeySupport
import darpan.reconciliation.conclusion.RunConclusionAuthoringSupport
import darpan.reconciliation.conclusion.ConclusionTreeSupport
import darpan.reconciliation.conclusion.KnownCauseReader
import darpan.reconciliation.conclusion.RunConclusionSupport
import darpan.reconciliation.source.KeepArtifacts
import darpan.reconciliation.source.SourceFilterSupport
import groovy.json.JsonSlurper
import org.moqui.entity.EntityCondition

import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-159. What an agent's proposed change would do to the audit, before a person approves it: which open findings
 * would close and which records would newly raise one. Computed only from data already landed (a succeeded execution's
 * extract and result document, or the findings ledger itself): no system is read live and nothing is written, no
 * finding, execution, ledger row, pending mark or file.
 *
 * <p>Result: [supported, reason, basisExecutionId, closed, opened, unchanged, limits]. Open means AUDFS_OPEN (a finding is
 * only open or fixed). {@code closed}: findingIds of open findings the change would stop reporting; {@code opened}: recordKeys
 * it would newly report; {@code unchanged}: open findings in scope that stay. {@code limits} says what the numbers do not
 * cover: CLOSES_ONLY (the kind can only close), LATEST_WINDOW_ONLY (the basis is each automation's latest landed window),
 * OPENED_NOT_COMPUTED (some newly unmatched records may open findings that cannot be decided from landed data; reason says
 * so too, and closed still holds), WIDENING_NOT_COMPUTED (the change also loosens: what it would let back in is not read),
 * TODAYS_FINDINGS (CONCLUSION_ROWS where the tenant borrows causes, DAR-OPS-034 A6: a row the tree leaves Unexplained takes the
 * cause of a linked record's open finding as it stands today, in both passes). CONCLUSION_ROWS also counts, per code, the rows
 * each pass borrowed over every basis (borrowsBefore, borrowsAfter) and the rows the candidate's own nodes conclude and the
 * run would show (treeRowsAfter: one basis's, the largest; hidden rows left out as concludeRun leaves them), which the fold's
 * gate and its next-run cap read (DAR-OPS-034 A8, TreeFoldGate).</p>
 *
 * <p>Basis and period: the basis is, per automation of the run, its latest succeeded execution whose files are still on
 * disk. A basis may close only open findings whose period (in its audit's period kind) contains the basis window, first to
 * last day in the automation's zone; a finding of another period is unchanged.</p>
 *
 * <ul>
 *   <li>EXCLUSION_FILTER: refused like the extract would refuse it (SOURCE_TAKES_NO_FILTERS, FILTER_FIELD_NOT_OFFERED).
 *   The side's candidate filters run in memory over the basis extract; an open finding whose recordKey they now drop
 *   closes, unless the record still raises it. Two-sided runs: a dropped record the other side's landed extract holds
 *   becomes "missing" on the dropped side (MISSING_IN_FILE_1 when FILE_1 drops it), so a link counting that diff type
 *   reports it (opened, or kept), unless the run marks a cause expected (or its brain may): the new row's cause is not
 *   computed, so it cannot be decided (OPENED_NOT_COMPUTED), and an open finding for that record is left out of closed. A rule on a
 *   data-defined field no landed record carries is refused (FIELD_NOT_IN_LANDED_RECORDS). EVALUATE runs: CLOSES_ONLY.
 *   A landed extract whose side kept in Spark (DAR-BE-318, a .keep.json beside it) holds the records Keep set aside too; on
 *   either side only its kept records are read, as the run read them (Ruling 3b2b-11).</li>
 *   <li>STATEMENT_NARROWING: a link names diff types and rules only (DAR-BE-196), and a finding records neither, so it is
 *   refused (DIFF_TYPE_NOT_ON_FINDINGS).</li>
 *   <li>EXPECTED_CAUSES: from AuditFinding rows alone (CLOSES_ONLY); every open finding of a check on the run whose cause
 *   is newly expected closes, any period (no statement counts an expected cause).</li>
 *   <li>FIX_TEXT: display only.</li>
 *   <li>CONCLUSION_ROWS: the run's conclude path (RunConclusionSupport.concludeEach) over the basis result rows twice,
 *   saved rows then candidate rows (built by the save's own RunConclusionAuthoringSupport.toRows); a record whose
 *   conclusion changes closes where a statement stops counting it and opens where one starts. The candidate keeps each
 *   rule's saved outcome as save#RunConclusions does (DAR-BE-198), and a row whose cause is expected counts nowhere.</li>
 * </ul>
 */
class AuditChangeBacktest {

    static final String CLOSES_ONLY = "CLOSES_ONLY"
    static final String LATEST_WINDOW_ONLY = "LATEST_WINDOW_ONLY"
    static final String OPENED_NOT_COMPUTED = "OPENED_NOT_COMPUTED"
    static final String WIDENING_NOT_COMPUTED = "WIDENING_NOT_COMPUTED"
    /**
     * DAR-OPS-034 (A6): the tenant borrows causes, so both passes read the open findings of linked records as they are today,
     * not as they were when the basis ran.
     */
    static final String TODAYS_FINDINGS = "TODAYS_FINDINGS"
    /** Succeeded executions looked at per automation, newest first, for one whose files are still on disk. */
    static final int BASIS_LOOKBACK = 20
    private static final String WHY = "agent backtest: explicit companyUserGroupId condition applied"

    /** current: the lever state the planner merged into (AuditChangeLevers.current); read here when not given. */
    static Map run(def ec, String tenantId, String kind, Map target, Map merged, Map current = null) {
        // The planner pins the proposal's tenant; it must be the session's active tenant, whose rows every read here is.
        if (!tenantId || tenantId != TenantAccessSupport.currentActiveTenantUserGroupId(ec)) return unsupported("TENANT_MISMATCH")
        if (merged == null) return unsupported("NO_CHANGE")
        try {
            switch (kind) {
                case "EXCLUSION_FILTER": return exclusion(ec, tenantId, target, merged, current)
                case "STATEMENT_NARROWING": return unsupported("DIFF_TYPE_NOT_ON_FINDINGS")
                case "EXPECTED_CAUSES": return expectedCauses(ec, tenantId, merged, current ?: AuditChangeLevers.current(ec, kind, target))
                case "FIX_TEXT": return result(true, "DISPLAY_ONLY", null, [], [], 0, [])
                case "CONCLUSION_ROWS": return conclusionRows(ec, tenantId, target, merged)
                // A schedule or a new statement moves no landed finding.
                case "AUDIT_SETTINGS":
                case "ADD_STATEMENT":
                case "ADD_CHECK": return unsupported("NOT_APPLICABLE")
                // DAR-BE-242: new wording moves nothing; a statement switched on or off counts from its next run, not landed data.
                case "STATEMENT_EDIT": return statementOnOffChanged(ec, target, merged, current) ? unsupported("NOT_APPLICABLE")
                        : result(true, "DISPLAY_ONLY", null, [], [], 0, [])
                // DAR-BE-348: a level only ranks findings; it closes and opens none.
                case "REASON_PRIORITY": return result(true, "DISPLAY_ONLY", null, [], [], 0, [])
                default: return unsupported("UNKNOWN_KIND")
            }
        } catch (Exception e) {
            // A backtest never fails a plan (a truncated extract throws a checked JsonParseException): say why instead.
            return unsupported("BACKTEST_FAILED") + [detail: (normalize(e.message) ?: e.class.simpleName).take(255)]
        }
    }

    // ---------------------------------------------------------------- EXCLUSION_FILTER

    private static Map exclusion(def ec, String tenantId, Map target, Map merged, Map current) {
        String savedRunId = target.savedRunId as String
        String side = target.fileSide as String
        String other = side == ExtractReplaySupport.SIDE_1 ? ExtractReplaySupport.SIDE_2 : ExtractReplaySupport.SIDE_1
        def scope = scopeOf(ec, tenantId, savedRunId)
        Map sideFields = (Map) ((Map) ((Map) merged.run)?.sides)?.get(side)
        if (scope == null || sideFields == null) return unsupported("NO_RUN")
        boolean evaluate = "EVALUATE".equalsIgnoreCase(scope.scopeMode as String)

        // As the extract decides: a connector that declares no filter parameter never receives the rules.
        Map connector = RunVerificationSupport.resolveConnector(ec, sideFields)
        if (!normalize(connector?.filterParameterName)) return unsupported("SOURCE_TAKES_NO_FILTERS")
        List<Map> candidate = ((List<Map>) (((Map) merged.filters)?.get(side) ?: [])).withIndex().collect { Map f, int i ->
            [sequenceNum: i + 1, fieldExpression: f.fieldExpression, operator: f.operator, filterValues: f.filterValues] as Map<String, Object>
        }
        List<Map<String, Object>> rules = SourceFilterSupport.parseRules(SourceFilterSupport.toRecordFieldRules(candidate))
        Set<String> ruleFields = rules.collect { it.fieldExpression as String } as Set<String>
        boolean dataDefined = connector.extractServiceName == DataDefinedExtract.SERVICE_NAME && normalize(connector.dataSourceDefinitionId)
        if (dataDefined) {
            Set<String> offered = offeredFilterFields(ec, connector.dataSourceDefinitionId as String)
            if (offered == null) return unsupported("SOURCE_TAKES_NO_FILTERS")
            if (!offered.containsAll(ruleFields)) return unsupported("FILTER_FIELD_NOT_OFFERED")
        }
        Map key = RunConclusionStep.keySpecFor(ec, scope.compareScopeId as String, side)
        if (!key.keyReliable) return unsupported("KEY_NOT_REBUILDABLE")
        Map otherKey = evaluate ? null : RunConclusionStep.keySpecFor(ec, scope.compareScopeId as String, other)
        // A newly missing row's cause is not computed here: where the run marks a cause expected (or its brain may), the row
        // may be one no statement counts.
        boolean causesMayBeExpected = RunConclusionStep.brainKind(scope.conclusionBrain) || unexplainedExpected(scope) ||
                RunConclusionStep.scopeRules(ec, scope.compareScopeId as String).any { it.outcome == RunConclusionSupport.OUTCOME_EXPECTED }

        List<Map> bases = bases(ec, tenantId, savedRunId, evaluate ? [side] : [side, other])
        if (!bases) return unsupported("NO_LANDED_EXTRACT")
        // OC169: a side whose Keep set records aside but lost its rows file cannot tell kept from set aside (the conclude pass
        // claims nothing for it either); reading every record as kept would list closings with confidence.
        if (bases.any { Map b -> (evaluate ? [side] : [side, other]).any { String s -> keepRowsLost(fileOf(b, s)) } }) return unsupported("KEEP_ROWS_LOST")

        List<String> limits = [LATEST_WINDOW_ONLY]
        if (evaluate) limits.add(0, CLOSES_ONLY)
        Map state = current ?: AuditChangeLevers.current(ec, "EXCLUSION_FILTER", target)
        if (loosens(((Map) state?.filters)?.get(side) as List<Map>, candidate)) {
            limits << WIDENING_NOT_COMPUTED
        }
        List<String> checkIds = checkIdsOf(ec, tenantId, savedRunId)
        List<Map> links = linksOf(ec, tenantId, checkIds)
        // A record the other side holds turns "missing" on the side that drops it.
        String newType = side == ExtractReplaySupport.SIDE_1 ? "MISSING_IN_FILE_1" : "MISSING_IN_FILE_2"
        boolean undecided = false
        long recordsRead = 0
        Set<String> carried = new HashSet<String>()
        // Findings a new MISSING row may keep open on a link that also narrows by conclusion: never listed as closed.
        Set<String> maybeKept = new HashSet<String>()
        Map<String, Set<String>> droppedByBasis = [:]
        Set<String> reportedAfter = new HashSet<String>()
        bases.each { Map basis ->
            Set<String> dropped = new LinkedHashSet<String>()
            forEachKeptRecord(fileOf(basis, side)) { Map record ->
                recordsRead++
                if (dataDefined) ruleFields.each { String f -> if (record.containsKey(f)) carried.add(f) }
                if (SourceFilterSupport.evaluate(record, rules) == null) return
                String recordKey = ConclusionKeySupport.compareKey(record, (List<String>) key.keyFields, (String) key.idNormalizer)
                if (recordKey) dropped.add(recordKey)
            }
            droppedByBasis[basis.executionId as String] = dropped
            if (evaluate || !dropped) return
            // Keys the other side cannot be keyed by: any dropped record may still be held there.
            boolean otherKnown = otherKey.keyReliable as boolean
            Set<String> held = otherKnown ? new HashSet<String>() : dropped
            if (otherKnown) {
                forEachKeptRecord(fileOf(basis, other)) { Map record ->
                    String k = ConclusionKeySupport.compareKey(record, (List<String>) otherKey.keyFields, (String) otherKey.idNormalizer)
                    if (k && dropped.contains(k)) held.add(k)
                }
            } else {
                undecided = true
            }
            held.each { String k ->
                links.each { Map link ->
                    if (!AuditAutomationSupport.matchesDiffType(link.diffTypes as String, newType) ||
                            !AuditAutomationSupport.matches(link.ruleIds as String, null)) return
                    String id = findingId(link.checkId, link.statementId, k)
                    if (!otherKnown || causesMayBeExpected) { undecided = true; maybeKept.add(id); return }
                    reportedAfter.add(id)
                }
            }
        }
        // Not the extract's own check (checkFilterFields tests only the offered fields): a rule on a field no landed record
        // carries would drop nothing here, so the backtest would read as "closes nothing" for the wrong reason. An empty
        // basis carries nothing and drops nothing, which is a real answer.
        if (dataDefined && recordsRead > 0 && !carried.containsAll(ruleFields)) return unsupported("FIELD_NOT_IN_LANDED_RECORDS")
        if (undecided) limits << OPENED_NOT_COMPUTED

        List open = openFindings(ec, tenantId, checkIds, null)
        Map<String, String> periodKinds = periodKindsOf(ec, tenantId, open)
        Set<String> closedIds = closedBy(open, periodKinds, bases, droppedByBasis, reportedAfter + maybeKept)
        List<String> opened = recordKeysOf(reportedAfter - openInBasisPeriods(open, periodKinds, bases))
        return result(true, undecided ? OPENED_NOT_COMPUTED : null, basisId(bases), closedIds as List<String>, opened,
                open.size() - closedIds.size(), limits)
    }

    /**
     * True when the candidate lets back in something the current filters drop: a filter removed or its operator changed,
     * an EXCLUDE_IN that lists fewer values, or an include that lists more.
     */
    static boolean loosens(List<Map> current, List<Map> candidate) {
        Map<String, Map> byField = (candidate ?: []).collectEntries { [(it.fieldExpression as String): it] }
        return (current ?: []).any { Map was ->
            Map now = byField[was.fieldExpression as String]
            if (now == null) return true
            String op = ((was.operator ?: SourceFilterSupport.OPERATOR_EXCLUDE_IN) as String).toUpperCase(Locale.ROOT)
            if (((now.operator ?: SourceFilterSupport.OPERATOR_EXCLUDE_IN) as String).toUpperCase(Locale.ROOT) != op) return true
            Set<String> before = upper(was.filterValues), after = upper(now.filterValues)
            return op == SourceFilterSupport.OPERATOR_EXCLUDE_IN ? !after.containsAll(before) : !before.containsAll(after)
        }
    }

    /** The fields a data-defined source's filter step offers (DataSourceRunner.checkFilterFields), or null when it has none. */
    private static Set<String> offeredFilterFields(def ec, String definitionId) {
        def row = ec.entity.find(DataDefinedExtract.DEFINITION_ENTITY).condition("dataSourceDefinitionId", definitionId).useCache(false).one()
        if (row == null || row.statusId == "RETIRED") return null
        Object parsed = new JsonSlurper().parseText(row.definitionJson as String)
        Map step = ((parsed instanceof Map ? ((Map) parsed).steps : null) ?: []).find { it instanceof Map && it.kind == "filter" } as Map
        return step == null ? null : (((step.fields ?: []) as List).collect { it.toString() } as Set<String>)
    }

    // ---------------------------------------------------------------- EXPECTED_CAUSES

    private static Map expectedCauses(def ec, String tenantId, Map merged, Map current) {
        String savedRunId = ((Map) merged.check)?.savedRunId as String
        if (!savedRunId || current == null) return unsupported("NO_RUN")
        Set<String> added = listSet(((Map) merged.check).expectedCodes) - listSet(((Map) current.check).expectedCodes)
        List open = openFindings(ec, tenantId, checkIdsOf(ec, tenantId, savedRunId), null)
        Map<String, String> codeOfEnum = [:]
        List<String> closed = open.findAll { f ->
            String enumId = normalize(f.conclusionEnumId)
            enumId && (added.contains(enumId) || added.contains(enumCode(ec, enumId, codeOfEnum)))
        }*.findingId.collect { it as String }.sort()
        return result(true, null, null, closed, [], open.size() - closed.size(), [CLOSES_ONLY])
    }

    // ---------------------------------------------------------------- CONCLUSION_ROWS

    private static Map conclusionRows(def ec, String tenantId, Map target, Map merged) {
        String savedRunId = target.savedRunId as String
        def scope = scopeOf(ec, tenantId, savedRunId)
        if (scope == null) return unsupported("NO_RUN")
        String compareScopeId = scope.compareScopeId as String
        // The brain and lookups read systems live; the backtest reads nothing live.
        if (RunConclusionStep.brainKind(scope.conclusionBrain)) return unsupported("BRAIN_SCOPE")
        if (normalize(scope.conclusionLookupsJson) && normalize(scope.conclusionLookupsJson) != "[]") return unsupported("NEEDS_LIVE_LOOKUP")
        List<Map> saved = RunConclusionStep.scopeRules(ec, compareScopeId)
        boolean evaluate = "EVALUATE".equalsIgnoreCase(scope.scopeMode as String)
        List<Map> candidate = candidateRules(ec, compareScopeId, (List<Map>) (merged.conclusions ?: []), evaluate)
        if (candidate == null) return unsupported("INVALID_TREE")
        // A hidden row left the result document, so its new conclusion cannot be seen: unsupported, so the loop asks, never applies alone.
        if (hiddenRowsMayMove(saved, candidate)) return unsupported("HIDDEN_ROWS")

        List<String> sides = evaluate ? [ExtractReplaySupport.SIDE_1] : [ExtractReplaySupport.SIDE_1, ExtractReplaySupport.SIDE_2]
        List<Map> bases = bases(ec, tenantId, savedRunId, sides + [ExtractReplaySupport.RESULT])
        if (!bases) return unsupported("NO_LANDED_EXTRACT")

        List<String> checkIds = checkIdsOf(ec, tenantId, savedRunId)
        List<Map> links = linksOf(ec, tenantId, checkIds)
        Map<String, Set<String>> changedByBasis = [:]
        Set<String> savedReported = new HashSet<String>()
        Set<String> candidateReported = new HashSet<String>()
        // D11: each tree's own targeted buckets decide which Unexplained rows a link that takes any type owns.
        Set<String> savedTargets = AuditSettingsSupport.targetedBucketsFrom(saved)
        Set<String> candidateTargets = AuditSettingsSupport.targetedBucketsFrom(candidate)
        // DAR-OPS-034 (A8): per code, the rows each pass borrowed and the rows the candidate's own nodes concluded (TreeFoldGate).
        Map<String, Integer> borrowsBefore = new TreeMap<String, Integer>()
        Map<String, Integer> borrowsAfter = new TreeMap<String, Integer>()
        // Fix round 1, item 3: as the next run's check counts (one result's shown rows minus its borrowed ones), per basis, and
        // the largest of them, so whichever automation of the run runs next is held to a cap its own last result fits.
        Map<String, Integer> treeRowsAfter = new TreeMap<String, Integer>()
        // Fix round 2, item 2 (merged.borrowedSides, the fold only): the evidence of the rows the saved tree borrowed, per code,
        // so the fold's gate can ask whether each value it writes matches one. Never stored: TreeFold drops it from the record.
        boolean wantSides = merged.borrowedSides == true
        Map<String, List<Map>> borrowedSides = new TreeMap<String, List<Map>>()
        for (Map basis : bases) {
            Map<String, Integer> treeRows = new TreeMap<String, Integer>()
            // OC168: the conclude pass reads whatever rows the document holds; a cut-off or unreadable one is no answer.
            DiffDocumentStreamSupport.DiffRowScan scan = DiffDocumentStreamSupport.forEachRow(fileOf(basis, ExtractReplaySupport.RESULT)) { Map row -> }
            if (!scan.complete) return unsupported("RESULT_INCOMPLETE") + [detail: scan.problem()]
            Set<String> changed = new HashSet<String>()
            changedByBasis[basis.executionId as String] = changed
            // S03a asOf: conclude as the original run did, so a WITHIN_HOURS cause reads the hours that run saw.
            Map args = conclusionArgs(ec, compareScopeId, basis, evaluate) + [asOf: basis.ranAt]
            List<String> savedCodes = []
            List<Boolean> savedExpected = []
            boolean unexplained = unexplainedExpected(scope)
            RunConclusionSupport.concludeEach(args + [rules: saved, withSides: wantSides]) { Map row, Map conclusion ->
                if (conclusion.borrowedFrom) {
                    tally(borrowsBefore, conclusion.code as String)
                    if (wantSides) {
                        List<Map> kept = borrowedSides.computeIfAbsent(conclusion.code as String) { [] }
                        // asOf: the instant this pass concluded at, which a WITHIN_HOURS condition reads from.
                        if (kept.size() < MAX_BORROWED_SIDES) kept << (((Map) conclusion.sides ?: [:]) + [asOf: (basis.ranAt as Timestamp).time])
                    }
                }
                savedCodes << (conclusion.code as String)
                savedExpected << expectedOf(saved, conclusion, unexplained)
            }
            int i = 0
            RunConclusionSupport.concludeEach(args + [rules: candidate, markHidden: true]) { Map row, Map conclusion ->
                boolean beforeExpected = savedExpected[i]
                String before = savedCodes[i++]
                String after = conclusion.code as String
                if (conclusion.borrowedFrom) tally(borrowsAfter, after)
                tallyTreeRow(treeRows, conclusion)
                boolean afterExpected = expectedOf(candidate, conclusion, unexplained)
                String recordKey = (row.primaryId ?: row.id) as String
                if (!recordKey) return
                if (before != after) changed.add(recordKey)
                String type = (row.diffType ?: row.type) as String
                String ruleId = normalize(row.ruleId)
                links.each { Map link ->
                    String id = findingId(link.checkId, link.statementId, recordKey)
                    if (AuditAutomationSupport.countsRow(link, type, ruleId, beforeExpected, before, savedTargets)) savedReported.add(id)
                    if (AuditAutomationSupport.countsRow(link, type, ruleId, afterExpected, after, candidateTargets)) candidateReported.add(id)
                }
            }
            // OC168: the two passes are paired row by row, so each must have read the rows the scan counted.
            if (savedCodes.size() != scan.rows || i != scan.rows) return unsupported("RESULT_CHANGED")
            treeRows.each { String code, Integer n -> treeRowsAfter.put(code, Math.max(n, treeRowsAfter.get(code) ?: 0)) }
        }
        List open = openFindings(ec, tenantId, checkIds, null)
        Map<String, String> periodKinds = periodKindsOf(ec, tenantId, open)
        Set<String> closedIds = closedBy(open, periodKinds, bases, changedByBasis, candidateReported)
        List<String> opened = recordKeysOf(candidateReported - savedReported - openInBasisPeriods(open, periodKinds, bases))
        List<String> recaused = recausedBy(open, periodKinds, bases, changedByBasis, closedIds) as List<String>
        // DAR-OPS-034: a run in no audit has no findings, so the records whose cause changes are the count.
        List<String> recausedRecords = changedByBasis.values().flatten().collect { it as String }.unique().sort()
        List<String> limits = [LATEST_WINDOW_ONLY] + (KnownCauseReader.enabledFor(tenantId) ? [TODAYS_FINDINGS] : [])
        // DAR-OPS-034 (B6): the statements the run's checks count toward; none means a run in no audit (LoopApplyPolicy).
        List<String> statements = links.collect { it.statementId as String }.unique().sort()
        return result(true, null, basisId(bases), closedIds as List<String>, opened, open.size() - closedIds.size(), limits, recaused,
                recausedRecords) + [statements: statements, borrowsBefore: borrowsBefore, borrowsAfter: borrowsAfter, treeRowsAfter: treeRowsAfter] +
                (wantSides ? [borrowedSides: borrowedSides] : [:])
    }

    /** Borrowed rows' evidence kept per code for the fold's gate (merged.borrowedSides); a value matching none past it is refused. */
    static final int MAX_BORROWED_SIDES = 500

    private static void tally(Map<String, Integer> counts, String code) {
        if (code) counts.put(code, (counts.get(code) ?: 0) + 1)
    }

    /**
     * A row the tree concludes and the run shows, as concludeRun counts it less its borrowed rows: not borrowed, and not one
     * the pass hides (a HIDE code, or a partner row hidden with its repeats: concludeEach's markHidden names it hiddenAs).
     */
    static void tallyTreeRow(Map<String, Integer> counts, Map conclusion) {
        if (conclusion?.borrowedFrom || conclusion?.hiddenAs) return
        tally(counts, conclusion?.code as String)
    }

    /**
     * True when the candidate could move a row the saved tree hides: siblings win by sequence (ConclusionRuleLogicGenerator), so
     * only nodes after the last HIDE node are free to change. Everything up to and including it must stay as saved, and the
     * candidate may add no HIDE node after it, nor a node under one (outcome is blank-normalized in both trees by buildRules).
     */
    private static boolean hiddenRowsMayMove(List<Map> saved, List<Map> candidate) {
        int lastHide = (saved.findAll { it.outcome == RunConclusionSupport.OUTCOME_HIDE }.collect { it.sequenceNum as int } + [0]).max()
        Closure<List<Map>> upToHide = { List<Map> tree ->
            tree.findAll { (it.sequenceNum as int) <= lastHide }.collect { Map n ->
                n.subMap(["sequenceNum", "parentSequenceNum", "conclusionEnumId", "outcome", "appliesToBucket", "conditions"])
            }
        }
        // A child fires on a fact its parent holds, so a new node anywhere under a HIDE node can re-conclude a hidden row.
        Map<Integer, Map> bySeq = candidate.collectEntries { [(it.sequenceNum as int): it] }
        Closure<Boolean> underHide = { Map n ->
            Integer parent = n.parentSequenceNum as Integer
            while (parent != null) {
                Map p = bySeq[parent]
                if (p == null) return false
                if (p.outcome == RunConclusionSupport.OUTCOME_HIDE) return true
                parent = p.parentSequenceNum as Integer
            }
            return false
        }
        return upToHide(saved) != upToHide(candidate) ||
                candidate.any { (it.sequenceNum as int) > lastHide && (it.outcome == RunConclusionSupport.OUTCOME_HIDE || underHide(it)) }
    }

    /**
     * The candidate tree as save#RunConclusions stores it (its own toRows, with the saved rules as priors, so a node that
     * names no outcome keeps its rule's as the save keeps it, DAR-BE-198), then as the conclude step compiles it; null if refused.
     */
    private static List<Map> candidateRules(def ec, String compareScopeId, List<Map> nodes, boolean evaluate) {
        Map<String, Object> priorByKey = TenantScopedFinder.findTenantScoped(ec, RunConclusionAuthoringSupport.RULE)
                .condition("compareScopeId", compareScopeId).useCache(false).list().collectEntries { [("${it.sequenceNum}".toString()): it] }
        Map converted = RunConclusionAuthoringSupport.toRows(nodes, evaluate, priorByKey) { String conclusion ->
            def e = ConclusionCatalogSupport.visibleConclusion(ec, conclusion)
            e == null ? null : ((e.description ?: conclusion) as String)
        }
        if (converted.errors) return null
        List<Map> rows = (List<Map>) converted.rows
        List<Map> conditionRows = []
        rows.each { Map row ->
            ((List<Map>) row.conditions).eachWithIndex { Map c, int j -> conditionRows << (c + [sequenceNum: row.sequenceNum, conditionSeq: j + 1]) }
        }
        return RunConclusionStep.buildRules(rows, conditionRows, RunConclusionStep.labelsOf(ec, rows))
    }

    /** RunConclusionSupport arguments for one basis: its landed result document and extracts, keyed as the compare keyed them. */
    private static Map conclusionArgs(def ec, String compareScopeId, Map basis, boolean evaluate) {
        File diffFile = fileOf(basis, ExtractReplaySupport.RESULT)
        Map labels = RunConclusionStep.documentLabels(diffFile)
        boolean singleSided = evaluate || labels.file2Label == null
        Closure<Map> spec = { String side ->
            def source = ec.entity.find("darpan.reconciliation.ReconciliationAutomationSource").condition("companyUserGroupId", basis.tenantId)
                    .condition("automationId", basis.automationId).condition("fileSide", side).useCache(false).list().find()
            RunConclusionStep.sideSpec(ec, compareScopeId, side, source, [fileLocation: fileOf(basis, side).absolutePath])
        }
        return [diffFile: diffFile, file1Label: labels.file1Label, file2Label: labels.file2Label, singleSided: singleSided,
                file1: spec(ExtractReplaySupport.SIDE_1), file2: singleSided ? null : spec(ExtractReplaySupport.SIDE_2)]
    }

    /**
     * As the run writes conclusion.expected: an EXPECTED rule of the cause, or an expected step on its path; Unexplained only
     * when the run says its Unexplained rows are expected (DAR-BE-198 b, set on the run, not by a tree edit).
     */
    private static boolean expectedOf(List<Map> rules, Map conclusion, boolean unexplainedExpected) {
        String code = conclusion.code as String
        if (!code) return false
        if (code == ConclusionTreeSupport.UNEXPLAINED) return unexplainedExpected
        return rules.any { it.conclusionEnumId == code && it.outcome == RunConclusionSupport.OUTCOME_EXPECTED } ||
                ((List<Map>) (conclusion.path ?: [])).any { it?.expected == true }
    }

    // ---------------------------------------------------------------- shared reads

    /** DAR-BE-198 (b): the run marks its Unexplained rows expected. */
    private static boolean unexplainedExpected(def scope) {
        return normalize(scope?.unexplainedOutcome) == RunConclusionSupport.OUTCOME_EXPECTED
    }

    /**
     * Per automation of the run: its latest succeeded execution whose named files are all still on disk.
     * [automationId, executionId, tenantId, files, firstDay, lastDay] (the window's days in the automation's zone).
     */
    private static List<Map> bases(def ec, String tenantId, String savedRunId, List<String> needed) {
        List<Map> out = []
        AuditChangeLevers.automationRowsOf(ec, tenantId, savedRunId).each { automation ->
            String automationId = automation.automationId as String
            List executions = ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution")
                    .condition("companyUserGroupId", tenantId).condition("automationId", automationId)
                    .condition("statusEnumId", org.moqui.entity.EntityCondition.ComparisonOperator.IN, darpan.facade.reconciliation.RunObservability.FINISHED_STATUSES as List)
                    .orderBy(["-completedDate", "-automationExecutionId"]).limit(BASIS_LOOKBACK).useCache(false).list()
            for (def execution : executions) {
                Map files = ExtractReplaySupport.landedFilesOfSucceeded(ec, tenantId, execution.automationExecutionId as String)
                if (!needed.every { files.containsKey(it) }) continue
                ZoneId zone = darpan.reconciliation.automation.AutomationWindows.automationZone(ec, automation)
                // OC170: a replay concludes at the run's own time; with none it would conclude at now, and a WITHIN_HOURS
                // cause would answer differently on every run.
                Timestamp ranAt = (execution.completedDate ?: execution.startedDate) as Timestamp
                if (ranAt == null) continue
                Timestamp start = (Timestamp) (execution.childWindowStartDate ?: execution.windowStartDate)
                Timestamp end = (Timestamp) (execution.childWindowEndDate ?: execution.windowEndDate)
                // ranAt: when that run concluded (its end; else its start), the asOf its replay concludes at.
                out << [automationId: automationId, executionId: execution.automationExecutionId, tenantId: tenantId, files: files,
                        ranAt: ranAt,
                        firstDay: start ? start.toInstant().atZone(zone).toLocalDate() : null,
                        lastDay : end ? new Timestamp(end.time - 1).toInstant().atZone(zone).toLocalDate() : null]
                break
            }
        }
        return out
    }

    /** A basis closes a finding only when the finding's period holds the whole basis window. */
    private static boolean periodHolds(def finding, Map<String, String> periodKinds, Map basis) {
        LocalDate first = (LocalDate) basis.firstDay, last = (LocalDate) basis.lastDay
        if (first == null || last == null) return false
        List<LocalDate> bounds = AuditPeriods.periodBounds(finding.period as String, periodKinds[finding.statementId as String])
        return bounds != null && !first.isBefore(bounds[0]) && !last.isAfter(bounds[1])
    }

    /** statementId -> its audit's period kind (day, month, quarter), for the findings' statements. */
    private static Map<String, String> periodKindsOf(def ec, String tenantId, List findings) {
        List<String> statementIds = findings*.statementId.collect { it as String }.unique()
        if (!statementIds) return [:]
        List statements = ec.entity.find("darpan.audit.AuditStatement").condition("companyUserGroupId", tenantId)
                .condition("statementId", EntityCondition.IN, statementIds).useCache(false).list()
        Map<String, String> kindByAudit = [:]
        statements*.auditId.collect { it as String }.unique().each { String auditId ->
            def audit = TenantScopedFinder.findOneOwnedByTenant(ec, "darpan.audit.Audit", "auditId", auditId, tenantId, WHY)
            String periodEnumId = audit?.periodEnumId as String
            kindByAudit[auditId] = periodEnumId ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", periodEnumId)
                    .useCache(true).one()?.enumCode as String : null
        }
        return statements.collectEntries { [(it.statementId as String): kindByAudit[it.auditId as String]] }
    }

    /** The run's audit checks: those naming the run, and those its automations run. */
    private static List<String> checkIdsOf(def ec, String tenantId, String savedRunId) {
        List<String> automations = AuditChangeLevers.automationRowsOf(ec, tenantId, savedRunId)*.automationId.collect { it as String }
        EntityCondition byRun = ec.entity.conditionFactory.makeCondition("savedRunId", EntityCondition.EQUALS, savedRunId)
        EntityCondition either = automations ? ec.entity.conditionFactory.makeCondition([byRun,
                ec.entity.conditionFactory.makeCondition("automationId", EntityCondition.IN, automations)], EntityCondition.OR) : byRun
        return ec.entity.find("darpan.audit.AuditCheck").condition("companyUserGroupId", tenantId).condition(either)
                .useCache(false).list()*.checkId.collect { it as String }.unique()
    }

    /** The checks' links to their active statements. */
    private static List<Map> linksOf(def ec, String tenantId, List<String> checkIds) {
        if (!checkIds) return []
        List<Map> links = ec.entity.find("darpan.audit.AuditStatementCheck").condition("companyUserGroupId", tenantId)
                .condition("checkId", EntityCondition.IN, checkIds).useCache(false).list()*.getMap()
        Set<String> active = (links ? ec.entity.find("darpan.audit.AuditStatement").condition("companyUserGroupId", tenantId)
                .condition("statementId", EntityCondition.IN, links*.statementId).useCache(false).list()
                .findAll { (it.isActive ?: "Y") != "N" }*.statementId.collect { it as String } : []) as Set<String>
        return links.findAll { active.contains(it.statementId as String) }
    }

    private static List openFindings(def ec, String tenantId, List<String> checkIds, String statementId) {
        if (!checkIds) return []
        def find = ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", tenantId)
                .condition("checkId", EntityCondition.IN, checkIds).condition("stateEnumId", "AUDFS_OPEN")
        if (statementId) find.condition("statementId", statementId)
        return find.orderBy("findingId").useCache(false).list()
    }

    private static def scopeOf(def ec, String tenantId, String savedRunId) {
        if (!savedRunId) return null
        return ec.entity.find("darpan.rule.RuleSetCompareScope").condition("companyUserGroupId", tenantId)
                .condition("ruleSetId", savedRunId).useCache(false).list().find()
    }

    private static File fileOf(Map basis, String part) {
        return (File) ((Map) ((Map) basis.files)[part]).file
    }

    /**
     * DAR-BE-318 (Ruling 3b2b-11): the records of a landed extract its run kept. With a Keep artifact for it (the side kept in
     * Spark) the set-aside records are skipped; with none (DAR-BE-418: or one for another extract) every record, as before.
     */
    private static void forEachKeptRecord(File extract, Closure visit) {
        KeepArtifacts.forEachKeptRecord(extract, visit)
    }

    /**
     * The open findings a change closes: the basis no longer has its record as it was (movedByBasis: dropped by the filter, or
     * concluded differently), no link still reports it (stillReported), and the finding's period holds that basis window.
     */
    private static Set<String> closedBy(List open, Map<String, String> periodKinds, List<Map> bases, Map<String, Set<String>> movedByBasis,
                                        Set<String> stillReported) {
        Set<String> closed = new TreeSet<String>()
        bases.each { Map basis ->
            Set<String> moved = movedByBasis[basis.executionId as String]
            open.each { f ->
                if (moved.contains(f.recordKey as String) && !stillReported.contains(findingId(f.checkId, f.statementId, f.recordKey)) &&
                        periodHolds(f, periodKinds, basis)) closed.add(f.findingId as String)
            }
        }
        return closed
    }

    /** DAR-OPS-034: the open findings in a basis period whose record's cause changes and that the change does not close. */
    private static Set<String> recausedBy(List open, Map<String, String> periodKinds, List<Map> bases, Map<String, Set<String>> changedByBasis,
                                          Set<String> closed) {
        Set<String> recaused = new TreeSet<String>()
        bases.each { Map basis ->
            Set<String> changed = changedByBasis[basis.executionId as String]
            open.each { f ->
                if (changed.contains(f.recordKey as String) && !closed.contains(f.findingId as String) &&
                        periodHolds(f, periodKinds, basis)) recaused.add(f.findingId as String)
            }
        }
        return recaused
    }

    /**
     * OC171. The open findings that hide a record a change newly reports: those whose period holds a basis window. An open
     * finding of another period does not, since the basis would raise its own.
     */
    private static Set<String> openInBasisPeriods(List open, Map<String, String> periodKinds, List<Map> bases) {
        return open.findAll { f -> bases.any { Map b -> periodHolds(f, periodKinds, b) } }
                .collect { findingId(it.checkId, it.statementId, it.recordKey) } as Set<String>
    }

    /** OC169. A Spark Keep summary that set records aside, with its rows file gone (RunConclusionSupport reads it as rows lost). */
    private static boolean keepRowsLost(File extract) {
        Map keep = KeepArtifacts.forExtract(extract)
        return keep != null && ((keep.get("setAsideCount") ?: 0) as long) > 0 && !KeepArtifacts.rowsFile(extract).isFile()
    }

    /** A finding's identity within one period's ledger: check, statement, record. */
    private static String findingId(Object checkId, Object statementId, Object recordKey) {
        return "${checkId}|${statementId}|${recordKey}".toString()
    }

    private static List<String> recordKeysOf(Collection<String> ids) {
        return ids.collect { String id -> id.substring(id.indexOf('|', id.indexOf('|') + 1) + 1) }.unique().sort()
    }

    private static String enumCode(def ec, String enumId, Map<String, String> cache) {
        if (!cache.containsKey(enumId)) {
            cache[enumId] = ec.entity.find("moqui.basic.Enumeration").condition("enumId", enumId).useCache(true).one()?.enumCode as String
        }
        return cache[enumId]
    }

    private static Set<String> upper(Object values) {
        return SourceFilterSupport.splitValues(values).collect { it.toUpperCase(Locale.ROOT) } as Set<String>
    }


    private static Set<String> listSet(Object v) {
        return (((v ?: []) as List).collect { normalize(it) }.findAll { it }) as Set<String>
    }

    private static String basisId(List<Map> bases) {
        return bases*.executionId.collect { it as String }.join(",")
    }

    private static boolean statementOnOffChanged(def ec, Map target, Map merged, Map current) {
        Map was = current ?: AuditChangeLevers.current(ec, "STATEMENT_EDIT", target)
        Closure<Object> activeIn = { Map state -> ((List<Map>) (state?.statements ?: [])).find { Map st -> st.id == target.statementCode }?.active }
        return activeIn(was) != activeIn(merged)
    }

    private static Map unsupported(String reason) {
        return result(false, reason, null, [], [], 0, [])
    }

    private static Map result(boolean supported, String reason, String basisExecutionId, List<String> closed, List<String> opened,
                              int unchanged, List<String> limits, List<String> recaused = [],
                              List<String> recausedRecords = []) {
        return [supported: supported, reason: reason, basisExecutionId: basisExecutionId, closed: closed, opened: opened,
                unchanged: unchanged, limits: limits, recaused: recaused, recausedRecords: recausedRecords]
    }
}
