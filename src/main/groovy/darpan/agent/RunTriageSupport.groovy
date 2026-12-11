package darpan.agent

import darpan.agent.pipeline.AuditChangePlanner
import darpan.agent.pipeline.TreeFold
import darpan.agent.pipeline.TreeFoldGate
import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.DiffDocumentStreamSupport
import darpan.reconciliation.conclusion.ConclusionCatalogSupport
import darpan.reconciliation.conclusion.ConclusionTreeSupport
import darpan.reconciliation.conclusion.RunConclusionAuthoringSupport
import darpan.reconciliation.conclusion.RunConclusionSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.security.MessageDigest

import static darpan.common.ValueSupport.normalize

/**
 * DAR-OPS-034 (A7): core's side of the in-run triage of Unexplained rows (spec section 6a, step 2). After a run's NOTIFY,
 * {@link #afterNotify} hands the run to darpan-agent's triage#RunUnexplained asynchronously, the way an audit run update
 * hands a play's read flags to review#AuditReads: the notice never waits, and with no darpan-agent nothing is sent.
 *
 * <p>The rest is the server code the triage runs before and after its one model request: the reads (the result's
 * Unexplained rows with their data hashes, the rows already triaged, the run's tree, the tenant's causes, look-alikes and the
 * rows that borrowed a code) and the writes (a RunTriage row, an AGENT proposal through AuditChangePlanner.create, the fold
 * handed to apply#TreeFold). Every read names the tenant. Runs where no one is signed in, as the run's tenant
 * (TenantAccessSupport.withSystemTenant around the service); a new transaction carries it (TenantAccessSupport.runRequireNew,
 * DAR-BE-470).</p>
 */
class RunTriageSupport {
    private static final Logger logger = LoggerFactory.getLogger(RunTriageSupport.class)

    /** Optional (darpan-agent). Core never imports it. */
    static final String SERVICE = "agent.AgentWriterServices.triage#RunUnexplained"
    static final String ENTITY = "darpan.agent.RunTriage"
    static final String FOLD = "FOLD"
    /** A row a triage has in flight: no other triage sends it. */
    static final String CLAIMED = "CLAIMED"
    /** A row a triage asked about and the model did not sort: retried after the rows never tried, oldest first. */
    static final String TRIED = "TRIED"
    /** A claim older than this was abandoned (a crashed worker): it may be claimed again. */
    static final long CLAIM_STALE_MS = 30L * 60L * 1000L
    /** Open runTriage proposals: a second one with the same change is not made. */
    static final List<String> OPEN_PROPOSAL = ["DRAFT", "PLANNED"].asImmutable()
    static final String FOLD_KEY_PREFIX = "FOLD:"
    static final int LOOKALIKES_PER_CODE = 2
    static final int MAX_LOOKALIKE_CODES = 20
    static final int BORROWED_PER_CODE = 5
    /** Codes of the tenant's trees the model may name, at most. */
    static final int MAX_CODES = 200
    private static final int IN_BATCH = 500
    private static final int TX_SECONDS = 300
    private static final String STEP = "darpan.reconciliation.ReconciliationRunStep"
    private static final String CONVERSATION = "darpan.agent.AgentConversation"
    private static final String WHY = "run triage: tenant compared on the row"
    /** What the conclude pass adds to a row, and a person's note: not what the compare compared. */
    static final Set<String> NOT_COMPARED = ["conclusion", "lookedUp", "firstKeyRecords", "firstKeyRecordsOmitted", "sideRecords",
                                           "ids", "acknowledgement"].asImmutable() as Set<String>
    /** A view the model reads: at most this many fields a record, this long a value, this many records a side. */
    static final int VIEW_FIELDS = 40
    static final int VIEW_CHARS = 120
    static final int VIEW_RECORDS = 3

    private static final Closure DEFAULT_DISPATCH = { def ec, Map params ->
        ec.service.async().name(SERVICE).parameters(params).call()
    }
    /** How the run is handed to the triage; tests record it instead. */
    static Closure dispatcher = DEFAULT_DISPATCH

    /** Tests: the hand-off back to the async call production uses. */
    static void resetForTests() { dispatcher = DEFAULT_DISPATCH }

    // ---------------------------------------------------------------- the hand-off

    /**
     * At NOTIFY's end, on both run paths: the run's Unexplained rows go to the optional triage (darpan-agent), async, so the
     * notice is already out and the run's outcome stands whatever the triage does. No tenant or run, or no darpan-agent:
     * nothing is sent. Never throws.
     */
    static void afterNotify(def ec, String tenantId, String runResultId) {
        if (!normalize(tenantId) || !normalize(runResultId)) return
        try {
            if (!ec.service.isServiceDefined(SERVICE)) return
            dispatcher.call(ec, [companyUserGroupId: normalize(tenantId), runResultId: normalize(runResultId)])
        } catch (Throwable t) {
            logger.warn("Run triage of {} not handed off: {}", runResultId, t.message ?: t.class.simpleName)
        }
    }

    // ---------------------------------------------------------------- pure

    /** Hex SHA-256 of the row's compared values (sorted keys), what the conclude pass added left out. Pure. */
    static String dataHash(Map row) {
        Map compared = new TreeMap()
        (row ?: [:]).each { Object k, Object v -> if (!(k?.toString() in NOT_COMPARED)) compared.put(k?.toString(), sorted(v)) }
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(JsonOutput.toJson(compared).getBytes("UTF-8"))
        return digest.collect { String.format("%02x", it) }.join("")
    }

    /**
     * One pass over a result document. Always: the Unexplained rows with a key, [recordKey, dataHash, bucket]. With viewKeys:
     * views of those rows (what the model reads), up to LOOKALIKES_PER_CODE concluded rows per code (not borrowed), and up to
     * BORROWED_PER_CODE rows per code among borrowedKeys with their buckets. Pure. Throws when the document is cut off.
     */
    static Map scan(File doc, Set<String> viewKeys, Set<String> borrowedKeys) {
        List<Map> unexplained = []
        Map<String, Map> views = [:]
        Map<String, List<Map>> lookalikes = new LinkedHashMap<>()
        Map<String, List<Map>> borrowed = new LinkedHashMap<>()
        Map<String, Set<String>> buckets = new LinkedHashMap<>()
        // DAR-OPS-037: a result row names no bucket; it is read as the conclude step reads it, from the row's diffType and the
        // document's side labels, and a one-system document (no second label) holds findings.
        Map labels = [:]
        Closure<String> bucketOf = { Map row ->
            if (!labels.file2) return "FINDING"
            return RunConclusionSupport.bucketOf(row, (String) labels.file1, (String) labels.file2)
        }
        DiffDocumentStreamSupport.DiffRowScan done = DiffDocumentStreamSupport.forEachRow(doc, { Map row ->
            String key = normalize(row.get("primaryId"))
            Map conclusion = row.get("conclusion") instanceof Map ? (Map) row.get("conclusion") : [:]
            String code = normalize(conclusion.code)
            if (!key || !code) return
            String bucket = bucketOf(row)
            if (code == ConclusionTreeSupport.UNEXPLAINED) {
                unexplained << [recordKey: key, dataHash: dataHash(row), bucket: bucket]
                if (viewKeys?.contains(key)) views.put(key, view(row))
                return
            }
            if (viewKeys == null) return
            if (borrowedKeys?.contains(key)) {
                List<Map> rows = borrowed.computeIfAbsent(code) { [] }
                if (rows.size() < BORROWED_PER_CODE) rows << [key: key, view: view(row)]
                buckets.computeIfAbsent(code) { new LinkedHashSet<String>() }.add(bucket)
                return
            }
            if (!lookalikes.containsKey(code) && lookalikes.size() >= MAX_LOOKALIKE_CODES) return
            List<Map> like = lookalikes.computeIfAbsent(code) { [] }
            if (like.size() < LOOKALIKES_PER_CODE) like << view(row)
        }, { DiffDocumentStreamSupport.DiffRowScan header ->
            labels.file1 = normalize(header.metadata?.file1Label)
            labels.file2 = normalize(header.metadata?.file2Label)
        })
        if (!done.headerFound || !done.closed) throw new IllegalStateException("the result document is cut off")
        Map out = [unexplained: unexplained]
        if (viewKeys != null) {
            out.views = views
            out.lookalikes = lookalikes
            out.borrowed = borrowed
            out.borrowedBuckets = buckets.collectEntries { [(it.key): it.value.toList()] }
        }
        return out
    }

    /**
     * The whole tree with one node of code added at its end (after every HIDE node, under none): its conditions read the
     * run's own fields as the model drafted them, labelled by their own field, operator and values; its fix copied (a node of
     * the code in the tree, else a fix the tenant wrote for it), else blank; its bucket the borrowed rows' one bucket, else
     * none; its outcome EXPECTED only when the run already expected the code. No engine, filter, owner or question. Exactly
     * what TreeFoldGate lets through. Pure; the tree given is not changed.
     */
    static List<Map> foldTree(List<Map> tree, String code, List<Map> conditions, List<String> buckets, List<String> fixes, String label) {
        List<Map> after = (List<Map>) new JsonSlurper().parseText(JsonOutput.toJson(tree ?: []))
        List<Map> ofCode = after.findAll { it.conclusion == code }
        String fix = ofCode.collect { normalize(it.fix) }.find { it } ?: (fixes ?: []).collect { normalize(it) }.find { it }
        String outcome = ofCode.any { normalize(it.outcome)?.toUpperCase() == TreeFoldGate.EXPECTED } ? TreeFoldGate.EXPECTED : null
        List<String> distinct = (buckets ?: []).collect { normalize(it) }.unique()
        int top = (after.collect { normalize(it.key) }.findAll { it?.isInteger() }.collect { it as int } + [0]).max()
        Map node = [key: "${top + 10}".toString(), parent: null, conclusion: code, label: label, bucket: distinct.size() == 1 ? distinct[0] : null,
                    question: null, fix: fix, outcome: outcome, engine: null, suggestedFilterJson: null, owner: null,
                    conditions: (conditions ?: []).collect { Map c ->
                        Map one = [subject: (normalize(c.subject) ?: "FILE_1").toUpperCase(), presence: "KEPT", keyScope: "FULL", quantifier: "ALL",
                                   field: normalize(c.field), operator: normalize(c.operator)?.toUpperCase(),
                                   values: ((c.values ?: []) as List).collect { normalize(it) }.findAll { it }]
                        one + [checkLabel: TreeFoldGate.checkLabelOf(one)]
                    }]
        after << node
        return after
    }

    /**
     * What the model reads of a row: its compared fields and records, sizes capped, every key and value through
     * AgentRedaction.redactTyped (a key that is not a strict token, a system's header among them, is "<populated>#n"; a value
     * that is not one is "<populated>"; invisible and bidi characters are stripped first), so nothing from a system's data can
     * carry an instruction or close the facts fence. Pure.
     */
    static Map view(Map row) {
        Map out = new LinkedHashMap()
        JsonSlurper slurper = new JsonSlurper()
        row.each { Object k, Object v ->
            String name = k?.toString()
            if (name in ["conclusion", "lookedUp", "acknowledgement", "firstKeyRecordsOmitted"]) return
            Object value = v
            if (value instanceof String && (((String) value).startsWith("{") || ((String) value).startsWith("["))) {
                try { value = slurper.parseText((String) value) } catch (Exception ignored) { }
            }
            out.put(name, value)
        }
        return (Map) slim(AgentRedaction.redactTyped(out), 0)
    }

    private static Object slim(Object v, int depth) {
        if (v instanceof Map) {
            Map out = new LinkedHashMap()
            ((Map) v).each { Object k, Object x -> if (out.size() < VIEW_FIELDS && depth < 4) out.put(k, slim(x, depth + 1)) }
            return out
        }
        if (v instanceof List) return ((List) v).take(VIEW_RECORDS).collect { slim(it, depth + 1) }
        if (v instanceof String && ((String) v).length() > VIEW_CHARS) return ((String) v).substring(0, VIEW_CHARS)
        return v
    }

    private static Object sorted(Object v) {
        if (v instanceof Map) return new TreeMap(((Map) v).collectEntries { k, x -> [(k?.toString()): sorted(x)] })
        if (v instanceof List) return ((List) v).collect { sorted(it) }
        return v
    }

    // ---------------------------------------------------------------- reads (the run's tenant named on each)

    /**
     * The run result's Unexplained rows, its saved run and its document, and the codes its conclude steps borrowed with how
     * many times ([savedRunId, runResultId, doc, rows [recordKey, dataHash, bucket], borrowCounts, borrowedKeys]). Null when
     * the result is not the tenant's, belongs to no saved run, or its document is gone.
     */
    static Map unexplained(def ec, String tenantId, String runResultId) {
        def result = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                "reconciliationRunResultId", runResultId, tenantId, WHY)
        String savedRunId = normalize(result?.savedRunId)
        if (result == null || !savedRunId || !normalize(result.resultDataManagerPath)) return null
        File doc = DataManagerSupport.resolveDataManagerFile(ec, result.resultDataManagerPath, false)
        if (doc == null || !doc.isFile()) return null
        Map<String, Integer> borrowCounts = new LinkedHashMap<>()
        Set<String> borrowedKeys = new LinkedHashSet<>()
        ec.entity.find(STEP).condition("companyUserGroupId", tenantId).condition("reconciliationRunResultId", runResultId)
                .condition("stageCode", "CONCLUDE").selectField("metricsJson").useCache(false).list().each { step ->
            Map metrics = parse(step.metricsJson)
            ((metrics?.borrowCounts ?: [:]) as Map).each { Object code, Object n ->
                if (n instanceof Number) borrowCounts.put(code as String, (borrowCounts.get(code as String) ?: 0) + ((Number) n).intValue())
            }
            ((metrics?.borrows ?: []) as List).each { Object b -> if (b instanceof Map && normalize(b.rowKey)) borrowedKeys.add(normalize(b.rowKey)) }
        }
        List<Map> rows = auditOnly((List<Map>) scan(doc, null, null).unexplained, auditUnexplainedKeys(ec, tenantId, savedRunId))
        return [savedRunId: savedRunId, runResultId: runResultId, doc: doc, rows: rows, borrowCounts: borrowCounts, borrowedKeys: borrowedKeys]
    }

    /**
     * DAR-OPS-034 (Aditi 2026-12-11, "i want to see it work in the audit"). The record keys of the audit's open findings with no
     * cause (none, or Unexplained) from the checks that run this saved run; null when no check of the tenant runs it. The
     * audit writes them before NOTIFY hands the run here (AutomationExecutionSupport: recordWindow, then notify), so an audit
     * run is triaged on what the audit judged, never on the rows it left unjudged (a recent OMS read's other-side rows).
     */
    static Set<String> auditUnexplainedKeys(def ec, String tenantId, String savedRunId) {
        List<String> checkIds = ec.entity.find("darpan.audit.AuditCheck").condition("companyUserGroupId", tenantId)
                .condition("savedRunId", savedRunId).selectField("checkId").useCache(false).list().collect { it.checkId as String }
        if (!checkIds) return null
        String unexplained = darpan.audit.AuditAutomationSupport.conclusionEnumId(ec, ConclusionTreeSupport.UNEXPLAINED)
        return ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", tenantId)
                .condition("checkId", "in", checkIds).condition("stateEnumId", "AUDFS_OPEN")
                .selectField("recordKey,conclusionEnumId").useCache(false).list()
                .findAll { !it.conclusionEnumId || (unexplained && it.conclusionEnumId == unexplained) }
                .collect { normalize(it.recordKey) }.findAll { it } as Set<String>
    }

    /** The rows whose key is one of the audit's Unexplained findings; every row when the run is no audit's (keys null). Pure. */
    static List<Map> auditOnly(List<Map> rows, Set<String> keys) {
        return keys == null ? rows : (rows ?: []).findAll { keys.contains(it.recordKey as String) }
    }

    /**
     * What this saved run's triage rows say of these keys: pair (recordKey NUL dataHash) to [sort, at], at the claim's time
     * in epoch millis (TRIED and CLAIMED rows), else null.
     */
    static Map<String, Map> triaged(def ec, String tenantId, String savedRunId, Collection<String> keys) {
        Map<String, Map> out = [:]
        (keys ?: []).collect { it as String }.unique().collate(IN_BATCH).each { List<String> batch ->
            List stamps = ec.entity.find(ENTITY).condition("companyUserGroupId", tenantId).condition("savedRunId", savedRunId)
                    .condition("recordKey", "in", batch).selectField("recordKey,dataHash,sort,claimedDate,proposalId").useCache(false).list()
            Set<String> rejected = rejectedProposals(ec, tenantId, stamps*.proposalId)
            stamps.each {
                out.put("${it.recordKey}\u0000${it.dataHash}".toString(),
                        [sort: retrySort(it.sort as String, it.proposalId as String, rejected), at: (it.claimedDate as java.sql.Timestamp)?.time])
            }
        }
        return out
    }

    /**
     * A row whose proposal a person rejected reads as TRIED: a turned-down answer is no answer, so the row is asked again after
     * the rows never tried (2026-12-11). A row in flight stays its claimer's; any other sort stands.
     */
    static String retrySort(String sort, String proposalId, Set<String> rejected) {
        return (sort != CLAIMED && proposalId && rejected?.contains(proposalId)) ? TRIED : sort
    }

    /** The tenant's REJECTED proposals among these ids. */
    static Set<String> rejectedProposals(def ec, String tenantId, Collection ids) {
        List<String> wanted = (ids ?: []).findAll { it }.collect { it as String }.unique()
        if (!wanted) return [] as Set<String>
        return ec.entity.find("darpan.agent.AuditChangeProposal").condition("companyUserGroupId", tenantId)
                .condition("proposalId", "in", wanted).condition("status", "REJECTED").selectField("proposalId").useCache(false).list()
                .collect { it.proposalId as String } as Set<String>
    }

    /**
     * What the model reads beyond the rows' keys: views of the picked rows, look-alikes, the rows that borrowed each fold code
     * (and their buckets), the run's tree, the causes the tenant's trees use (CAUSE kind only: a catch-all or a hand-off is no
     * reasoning to borrow) with one fix and one node's conditions each, and the fixes the tenant wrote for each fold code.
     */
    static Map detail(def ec, String tenantId, Map run, Collection<String> keys, Collection<String> foldCodes) {
        Map scanned = scan((File) run.doc, (keys ?: []) as Set<String>, (run.borrowedKeys ?: []) as Set<String>)
        List<Map> tree = (List<Map>) (RunConclusionAuthoringSupport.get(ec, run.savedRunId as String)?.conclusions ?: [])
        if (ec.message.hasError()) ec.message.clearErrors()
        Map borrowed = ((Map) scanned.borrowed).findAll { it.key in (foldCodes ?: []) }
        return [views: scanned.views, lookalikes: scanned.lookalikes, borrowed: borrowed,
                borrowedBuckets: ((Map) scanned.borrowedBuckets).findAll { it.key in (foldCodes ?: []) },
                tree: tree, codes: tenantCodes(ec, tenantId),
                fixes: (foldCodes ?: []).collectEntries { String code -> [(code): TreeFold.knownFixes(ec, tenantId, code)] }]
    }

    /** The causes the tenant's run trees use: [code, label, kind, fix, conditions (one node's)], CAUSE kind only. */
    static List<Map> tenantCodes(def ec, String tenantId) {
        List rules = ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("companyUserGroupId", tenantId)
                .orderBy(["compareScopeId", "sequenceNum"]).useCache(false).list()
        Map<String, String> kinds = ConclusionCatalogSupport.kindsByCode(ec, tenantId)
        Map<String, Map> byCode = new LinkedHashMap<>()
        rules.each { r ->
            String code = normalize(r.conclusionEnumId)
            if (!code || byCode.size() >= MAX_CODES) return
            if ((kinds.get(code) ?: ConclusionCatalogSupport.CAUSE) != ConclusionCatalogSupport.CAUSE) return
            Map seen = byCode.get(code)
            if (seen == null) {
                byCode.put(code, [code: code, label: labelOf(ec, code), kind: ConclusionCatalogSupport.CAUSE,
                                  fix: normalize(r.fixActionTemplate), scope: r.compareScopeId, seq: r.sequenceNum])
            } else if (!seen.fix && normalize(r.fixActionTemplate)) {
                seen.fix = normalize(r.fixActionTemplate)
            }
        }
        // One node's conditions per code: how the tenant already reasons about it.
        byCode.values().groupBy { it.scope }.each { Object scope, List<Map> codes ->
            List conditions = ec.entity.find(RunConclusionAuthoringSupport.CONDITION).condition("companyUserGroupId", tenantId)
                    .condition("compareScopeId", scope).useCache(false).list()
            codes.each { Map c ->
                c.conditions = conditions.findAll { it.sequenceNum == c.seq }.collect {
                    [subject: it.subject, presence: it.presence ?: "ANY", field: it.fieldExpression, operator: it.operator,
                     values: ((it.conditionValues ?: "") as String).split(",").collect { v -> v.trim() }.findAll { v -> v }]
                }
            }
        }
        return byCode.values().collect { it.findAll { it.key != "scope" && it.key != "seq" } }
    }

    // ---------------------------------------------------------------- writes (same thread, the run's tenant)

    /**
     * Claims rows for one triage, in the order given, until max are claimed: a row with no triage row is inserted as CLAIMED
     * (the unique (tenant, run, key, hash) index makes a second insert fail, and the row is the other triage's), a TRIED row
     * or an abandoned claim is taken under a row lock. Each claim commits on its own on this thread; no lock is held after.
     * Answers the rows claimed. A failure that is not a lost insert gives back the claims made so far (as never tried) and is
     * rethrown, so no row waits out an abandoned claim for it. A give-back that fails too is logged and never replaces that
     * failure (final review item 8). claimer and releaser are claimOne and release unless a test names others.
     */
    static List<Map> claim(def ec, String tenantId, Map run, List<Map> rows, int max,
                           Closure<Boolean> claimer = { Map r -> claimOne(ec, tenantId, run, r) },
                           Closure releaser = { List<Map> got -> release(ec, tenantId, run.savedRunId as String, got, false) }) {
        List<Map> out = []
        try {
            for (Map r : (rows ?: [])) {
                if (out.size() >= max) break
                if (claimer.call(r)) out << r
            }
        } catch (Exception e) {
            try {
                releaser.call(out)
            } catch (Throwable failed) {
                logger.warn("Run triage claims of {} were not given back after {}: {}", run?.savedRunId, e.class.simpleName,
                        failed.class.simpleName)
            }
            throw e
        }
        return out
    }

    private static boolean claimOne(def ec, String tenantId, Map run, Map r) {
        java.sql.Timestamp now = ec.user.nowTimestamp
        if (pairRow(ec, tenantId, run.savedRunId as String, r, false) == null) {
            try {
                ec.transaction.runUseOrBegin(TX_SECONDS, "Could not claim the run triage row") {
                    ec.entity.makeValue(ENTITY).setAll([runTriageId: TenantScopedFinder.mintId(ec, ENTITY, "runTriageId"), companyUserGroupId: tenantId,
                            savedRunId: run.savedRunId, runResultId: run.runResultId, recordKey: r.recordKey, dataHash: r.dataHash, sort: CLAIMED,
                            claimedDate: now, createdDate: now]).create()
                }
                return true
            } catch (Exception failed) {
                // Another triage inserted the pair first (unique index): its row decides below. No row: not a lost race.
                if (pairRow(ec, tenantId, run.savedRunId as String, r, false) == null) throw failed
                logger.debug("Run triage claim of {} lost the insert: {}", r.recordKey, failed.class.simpleName)
            }
        }
        boolean got = false
        ec.transaction.runUseOrBegin(TX_SECONDS, "Could not claim the run triage row") {
            def row = pairRow(ec, tenantId, run.savedRunId as String, r, true)
            boolean abandoned = row?.sort == CLAIMED && ((row.claimedDate as java.sql.Timestamp)?.time ?: 0L) < now.time - CLAIM_STALE_MS
            String sort = row == null ? null : retrySort(row.sort as String, row.proposalId as String,
                    rejectedProposals(ec, tenantId, [row.proposalId]))
            if (row != null && (sort == TRIED || abandoned)) {
                row.setAll([sort: CLAIMED, claimedDate: now, runResultId: run.runResultId, proposalId: null])
                row.update()
                got = true
            }
        }
        return got
    }

    /** The pair's row (tenant and run named), locked when asked. */
    private static def pairRow(def ec, String tenantId, String savedRunId, Map r, boolean lock) {
        return ec.entity.find(ENTITY).condition("companyUserGroupId", tenantId).condition("savedRunId", savedRunId)
                .condition("recordKey", r.recordKey).condition("dataHash", r.dataHash).forUpdate(lock).useCache(false).list().find()
    }

    /**
     * Claimed rows given back. asked: the model saw them and did not sort them, so they are TRIED (retried after the rows
     * never tried); not asked (over the budget, a failure before the request): the claim is removed, as if never tried.
     */
    static void release(def ec, String tenantId, String savedRunId, List<Map> rows, boolean asked) {
        (rows ?: []).each { Map r ->
            try {
                ec.transaction.runUseOrBegin(TX_SECONDS, "Could not release the run triage row") {
                    def row = pairRow(ec, tenantId, savedRunId, r, true)
                    if (row?.sort != CLAIMED) return
                    if (asked) { row.set("sort", TRIED); row.update() } else row.delete()
                }
            } catch (Exception e) {
                logger.warn("Run triage row {} was not released: {}", r.recordKey, e.class.simpleName)
            }
        }
    }

    /**
     * What the triage made of a row, on its claimed row (a fold, which claims nothing, is a new row), in a transaction of its
     * own on this thread. Answers the row's id.
     */
    static String store(def ec, String tenantId, Map fields) {
        String id = null
        ec.transaction.runUseOrBegin(TX_SECONDS, "Could not record the run triage") {
            Map values = fields.subMap(["savedRunId", "runResultId", "recordKey", "dataHash", "sort", "evidence", "proposalId"])
            def row = fields.sort == FOLD ? null : pairRow(ec, tenantId, fields.savedRunId as String, fields, true)
            if (row != null) {
                row.setAll(values)
                row.update()
            } else {
                row = ec.entity.makeValue(ENTITY)
                row.setAll(values)
                row.setAll([runTriageId: TenantScopedFinder.mintId(ec, ENTITY, "runTriageId"), companyUserGroupId: tenantId,
                            createdDate: ec.user.nowTimestamp])
                row.create()
            }
            id = row.runTriageId as String
        }
        return id
    }

    /**
     * An open (DRAFT or PLANNED) runTriage proposal of this run with the same row change (code and conditions), or null: a
     * second triage that reads the rows the same way links them to it instead of making another.
     */
    static String openProposal(def ec, String tenantId, String savedRunId, Map row) {
        // The run is in the query: the triage's proposals carry exactly this target (AuditChangePlanner writes it as given).
        def found = ec.entity.find(AuditChangePlanner.ENTITY).condition("companyUserGroupId", tenantId).condition("kind", "CONCLUSION_ROWS")
                .condition("status", "in", OPEN_PROPOSAL).condition("targetJson", JsonOutput.toJson([savedRunId: savedRunId]))
                .selectField("proposalId,afterJson,evidenceJson").useCache(false).list().find { p ->
            Map evidence = parse(p.evidenceJson), after = parse(p.afterJson)
            Object first = after?.rows instanceof List && after.rows ? ((List) after.rows)[0] : null
            return evidence?.runTriage == true && first instanceof Map &&
                    ((Map) first).conclusionCode == row.conclusionCode && ((Map) first).conditions == row.conditions
        }
        return found?.proposalId as String
    }

    /**
     * A CONCLUSION_ROWS proposal through the agent's draft-only create path (AuditChangePlanner.createDraft: provenance,
     * backtest, never the validating save), so its origin reads AGENT and it stays DRAFT for an editor whoever is signed in.
     * Its conversation is the run record it came from, as a run page's chat is (savedRunId, runResultId, recordKey), with no
     * person. [proposalId, status] or [error].
     */
    static Map propose(def ec, String tenantId, Map run, String recordKey, Map row, String reason, Map evidence) {
        Map out = null
        ec.message.pushErrors()
        try {
            ec.transaction.runUseOrBegin(TX_SECONDS, "Could not record the run triage's proposal") {
                String conversationId = TenantScopedFinder.mintId(ec, CONVERSATION, "conversationId")
                ec.entity.makeValue(CONVERSATION).setAll([conversationId: conversationId, companyUserGroupId: tenantId,
                        savedRunId: run.savedRunId, runResultId: run.runResultId, recordKey: recordKey, createdDate: ec.user.nowTimestamp]).create()
                Map made = AuditChangePlanner.createDraft(ec, conversationId, "CONCLUSION_ROWS", [savedRunId: run.savedRunId], [rows: [row]], reason, evidence)
                out = made == null ? [error: ec.message.errorsString?.trim() ?: "not created"] :
                        [proposalId: made.proposalId, status: made.status, provenanceStatus: made.provenanceStatus]
            }
        } catch (Exception e) {
            out = [error: e.message ?: e.class.simpleName]
        } finally {
            ec.message.clearErrors()
            ec.message.popErrors()
        }
        return out
    }

    /** The fold handed to apply#TreeFold (it decides): [status, refusal, why, proposalId, prediction], or [status ERROR, why]. */
    static Map applyFold(def ec, String tenantId, String savedRunId, String code, List tree) {
        ec.message.pushErrors()
        try {
            Map done = ec.service.sync().name(TreeFold.SERVICE).parameters([companyUserGroupId: tenantId, savedRunId: savedRunId, code: code,
                    conclusions: tree]).call() as Map
            if (ec.message.hasError()) return [status: "ERROR", why: ec.message.errorsString?.trim()]
            return [status: done?.status, refusal: done?.refusal, why: done?.why, proposalId: done?.proposalId, prediction: done?.prediction]
        } catch (Exception e) {
            return [status: "ERROR", why: e.message ?: e.class.simpleName]
        } finally {
            ec.message.clearErrors()
            ec.message.popErrors()
        }
    }

    private static Map parse(Object json) {
        if (!json) return null
        try {
            Object v = new JsonSlurper().parseText(json as String)
            return v instanceof Map ? (Map) v : null
        } catch (Exception ignored) {
            return null
        }
    }

    /** A code's label: its enumeration's description (product data, no tenant column), else the code. */
    private static String labelOf(def ec, String code) {
        return normalize(ec.entity.find("moqui.basic.Enumeration").condition("enumId", code).useCache(true).one()?.description) ?: code
    }
}
