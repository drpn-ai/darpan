package darpan.agent.pipeline

import darpan.common.DarpanEntityConstants
import darpan.common.ThrowableSupport
import darpan.common.TransactionDetachSupport
import darpan.config.TenantConfigVersionSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.conclusion.ConclusionCatalogSupport
import darpan.reconciliation.conclusion.RunConclusionAuthoringSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

/**
 * DAR-OPS-034 (A8). The fold: once a run has borrowed one cause more than 3 times, the in-run triage drafts the tree that
 * concludes those rows itself and hands it here (audit.TreeFoldServices.apply#TreeFold, in-JVM only, in no CLI allowlist).
 * It applies with no yes when TreeFoldGate's invariant holds on the run's last result (no row's answer changes), and is
 * recorded as an AuditChangeProposal of kind CONCLUSION_ROWS with evidence origin FOLD and its prediction, so a person reverts
 * it like any change (`darpan change revert <id>`). The next run checks it (checkAfterConclude): over
 * min(50, max(2 × folded, folded + 5)) rows of the code and it is reverted at once, and Darpan's alerts room hears it once.
 *
 * <p>Every read and write is the active tenant's, with an explicit companyUserGroupId condition. The fold and its next-run
 * revert are the server's own writes (RunConclusionAuthoringSupport.saveAsServer): no person approves them, which is the point;
 * the gate and the next-run cap are what hold them.</p>
 */
class TreeFold {
    private static final Logger logger = LoggerFactory.getLogger(TreeFold)

    static final String SERVICE = "audit.TreeFoldServices.apply#TreeFold"
    static final String ORIGIN = "FOLD"
    static final String KIND = "CONCLUSION_ROWS"
    static final String APPLIED = "APPLIED"
    static final String REFUSED = "REFUSED"
    static final String HELD = "HELD"
    static final String REVERTED = "REVERTED"
    static final String REJECTED = "REJECTED"
    /** How a fold's change record (and its next-run revert) starts its evidence, for list#AuditChangeProposals' origin FOLD. */
    static final String EVIDENCE_LIKE = '{"origin":"FOLD"%'
    private static final String ENTITY = AuditChangePlanner.ENTITY
    private static final String STEP = "darpan.reconciliation.ReconciliationRunStep"
    private static final String CONCLUDE = "CONCLUDE"
    private static final String WHY = "tree fold: tenant compared on the row"
    private static final int CHECK_TIMEOUT_SECONDS = 600
    private static final int IN_BATCH = 500
    private static final long DAY_MILLIS = 86_400_000L
    /** Config versions are shown to the tenant, so their reason names no fold (Aditi 2026-12-08: no borrow wording). */
    private static final String VERSION_REASON = "Automatic change to the run's conclusions"

    // ---------------------------------------------------------------- apply

    /**
     * The fold of code into savedRunId's tree, conclusions being the whole candidate tree (get#RunConclusions nodes).
     * [status APPLIED | REFUSED (recorded, not tried again for retryAfterDays) | HELD (waits, nothing recorded), refusal, why,
     * proposalId, prediction]. Null with an error when folds are off, or the tenant, run or code is not the active tenant's.
     */
    static Map apply(def ec, String tenantId, String savedRunId, String code, List conclusions) {
        TreeFoldGate.Settings settings = TreeFoldGate.current()
        if (!settings.enabled) { ec.message.addError("Folds are off on this instance (${TreeFoldGate.ENABLED}).".toString()); return null }
        String tenant = normalize(tenantId)
        if (!tenant || tenant != TenantAccessSupport.currentActiveTenantUserGroupId(ec)) {
            ec.message.addError("A fold runs as its tenant: ${tenantId} is not the active tenant.".toString()); return null
        }
        String cause = normalize(code)
        if (!cause || ConclusionCatalogSupport.visibleConclusion(ec, cause) == null) {
            ec.message.addError("'${code}' is not a conclusion.".toString()); return null
        }
        if (!(conclusions instanceof List) || !conclusions || conclusions.any { !(it instanceof Map) }) {
            ec.message.addError("Send the run's whole tree with the fold in it."); return null
        }
        Map live = RunConclusionAuthoringSupport.get(ec, savedRunId)
        if (live == null || ec.message.hasError()) return null
        Map target = [savedRunId: savedRunId]
        Map facts = [savedRunId: savedRunId, code: cause, now: System.currentTimeMillis()]
        facts.putAll(counts(ec, tenant, savedRunId, cause, settings))
        TreeFoldGate.Refusal held = TreeFoldGate.held(facts, settings)
        if (held != null) return out(HELD, held, null)

        List<Map> before = (List<Map>) live.conclusions
        List<Map> after = (List<Map>) AuditChangeLevers.copy(conclusions)
        Map backtest = backtestOf(ec, tenant, target, before, after)
        facts.putAll([before: before, after: after, backtest: backtest, knownFixes: knownFixes(ec, tenant, cause)])
        TreeFoldGate.Refusal broken = TreeFoldGate.broken(facts)
        if (broken != null) {
            def row = record(ec, tenant, savedRunId, cause, before, after, backtest, REJECTED, broken.stored(),
                    [borrowCount: facts.borrowCount, refusal: broken.code, refusedAt: facts.now])
            return out(REFUSED, broken, row.proposalId as String)
        }

        // Under the tenant lock: today's folds and the last refusal again, and the tree still the one the backtest read.
        lockTenant(ec, tenant)
        facts.putAll(counts(ec, tenant, savedRunId, cause, settings))
        held = TreeFoldGate.held(facts, settings)
        if (held != null) return out(HELD, held, null)
        if (shapes(RunConclusionAuthoringSupport.get(ec, savedRunId)?.conclusions as List<Map>) != shapes(before)) {
            return out(HELD, new TreeFoldGate.Refusal("TREE_CHANGED", "the run's tree changed while the fold was checked", true), null)
        }

        Map versions = saveTree(ec, tenant, savedRunId, after) { List<Map> written ->
            // The gate's HIDE rule on what was written: everything up to the last HIDE node is as it was.
            prefixKept(before, written) ? null : "the save changed a node at or ahead of a HIDE node"
        }
        if (versions == null) return null
        int folded = TreeFoldGate.folded(backtest, cause)
        Map prediction = [folded: folded, cap: TreeFoldGate.nextRunCap(folded)]
        def row = record(ec, tenant, savedRunId, cause, before, (List<Map>) versions.written, backtest, APPLIED, null,
                [borrowCount: facts.borrowCount, prediction: prediction])
        row.setAll([approvedByUserId: ec.user.userId, approvedDate: ec.user.nowTimestamp, beforeVersionId: versions.beforeVersionId,
                    appliedVersionId: versions.appliedVersionId])
        row.update()
        return [status: APPLIED, proposalId: row.proposalId, prediction: prediction]
    }

    /**
     * The facts the gate reads from storage: the code's borrows summed over the run's stored conclude steps (borrowCounts is
     * exact past the capped trail); today's folds (UTC day) for the run and the tenant, a fold counting on the day it was
     * applied and on the day it was reverted; and when a fold of the code on the run was last refused or reverted (fix round 1:
     * a fold the next run reverted is not folded in again for retryAfterDays, from its revert).
     */
    static Map counts(def ec, String tenantId, String savedRunId, String code, TreeFoldGate.Settings settings) {
        long now = System.currentTimeMillis()
        long dayStart = now - Math.floorMod(now, DAY_MILLIS)
        // Every write to a fold row moves its lastUpdatedStamp (applied, checked, reverted, refused), so this reads them all.
        Timestamp since = new Timestamp(Math.min(dayStart, now - (settings.retryAfterDays + 1L) * DAY_MILLIS))
        List<Map> rows = foldRows(ec, tenantId, [APPLIED, REVERTED, REJECTED]) { it.condition("lastUpdatedStamp", ">=", since) }
        List<Map> today = rows.findAll { Map f ->
            f.row.status != REJECTED && (((f.row.approvedDate as Timestamp)?.time ?: 0L) >= dayStart || (revertedAt(f) ?: 0L) >= dayStart)
        }
        List<Long> refused = rows.findAll { it.savedRunId == savedRunId && it.evidence.code == code }.collect { Map f ->
            f.row.status == REJECTED ? (f.evidence.refusedAt as Long) : revertedAt(f)
        }.findAll { it != null }
        return [borrowCount: borrowCount(ec, tenantId, savedRunId, code),
                foldsTodayRun: today.count { it.savedRunId == savedRunId } as int, foldsTodayTenant: today.size(),
                lastRefusedAt: refused ? refused.max() : null]
    }

    /** When a fold went REVERTED: its next-run check's time, else (a person's revert) when its row last changed; null if not. */
    private static Long revertedAt(Map f) {
        if (f.row.status != REVERTED) return null
        Map next = f.evidence.nextRun instanceof Map ? (Map) f.evidence.nextRun : null
        if (next?.reverted == true && next.at != null) return next.at as Long
        return (f.row.lastUpdatedStamp as Timestamp)?.time
    }

    /**
     * The fixes the tenant wrote for the code, on any of its runs' trees (a folded node may copy one verbatim). The tenant is
     * named on the read.
     */
    static List<String> knownFixes(def ec, String tenantId, String code) {
        return ec.entity.find(RunConclusionAuthoringSupport.RULE).condition("companyUserGroupId", tenantId).condition("conclusionEnumId", code)
                .selectField("fixActionTemplate").useCache(false).list()*.fixActionTemplate
                .collect { normalize(it) }.findAll { it }.unique() as List<String>
    }

    /** The code's borrows over every stored CONCLUDE step of the run's results (their metricsJson borrowCounts). */
    static int borrowCount(def ec, String tenantId, String savedRunId, String code) {
        List<String> resultIds = ec.entity.find(DarpanEntityConstants.RECONCILIATION_RUN_RESULT).condition("companyUserGroupId", tenantId)
                .condition("savedRunId", savedRunId).selectField("reconciliationRunResultId").useCache(false).list()
                *.reconciliationRunResultId.collect { it as String }
        int total = 0
        resultIds.collate(IN_BATCH).each { List<String> batch ->
            ec.entity.find(STEP).condition("companyUserGroupId", tenantId).condition("stageCode", CONCLUDE)
                    .condition("reconciliationRunResultId", "in", batch).selectField("metricsJson").useCache(false).list().each { step ->
                Map metrics = parse(step.metricsJson)
                Object n = metrics?.borrowCounts instanceof Map ? ((Map) metrics.borrowCounts).get(code) : null
                if (n instanceof Number) total += ((Number) n).intValue()
            }
        }
        return total
    }

    // ---------------------------------------------------------------- the next run

    /**
     * After a run's CONCLUDE (RunConclusionStep): each applied fold of the run not checked yet, applied before this conclude
     * started, is held to its prediction. Rows the tree concluded with the code (shown minus borrowed) over the cap revert it at
     * once and tell the alerts room in one line; within it, the check is noted and the fold stays. Never throws.
     *
     * <p>The tenant is the active one. A scheduled run signs in no one, and the automation runner publishes the run's tenant
     * around the whole run (AutomationExecutionSupport.executeAutomation: TenantAccessSupport.withSystemTenant), so the step
     * and this check read it as the active tenant. runTenantId is the tenant the step read the run's scope as (its owner):
     * with no active tenant the check runs as it, never silently not at all; an active tenant that is not it checks nothing.</p>
     */
    static void checkAfterConclude(def ec, String runResultId, Map result, long concludeStartedAt, String runTenantId = null) {
        try {
            if (!runResultId || result == null) return
            String active = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
            String runTenant = normalize(runTenantId)
            if (active && runTenant && active != runTenant) {
                logger.warn("Fold check after conclude of {} skipped: the run is {}'s, not the active tenant's", runResultId, runTenant)
                return
            }
            String tenantId = active ?: runTenant
            if (!tenantId) { logger.warn("Fold check after conclude of {} skipped: no tenant", runResultId); return }
            if (active) checkRun(ec, tenantId, runResultId, result, concludeStartedAt)
            else TenantAccessSupport.withSystemTenant(tenantId) { -> checkRun(ec, tenantId, runResultId, result, concludeStartedAt) }
        } catch (Throwable t) {
            logger.warn("Fold check after conclude of {} failed: {}", runResultId, ThrowableSupport.rootMessage(t) ?: t.class.simpleName)
        }
    }

    private static void checkRun(def ec, String tenantId, String runResultId, Map result, long concludeStartedAt) {
        def runResult = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                "reconciliationRunResultId", runResultId, tenantId, WHY)
        String savedRunId = normalize(runResult?.savedRunId)
        if (!savedRunId) return
        Timestamp started = new Timestamp(concludeStartedAt)
        List<String> due = foldRows(ec, tenantId, [APPLIED]) { it.condition("approvedDate", "<", started).orderBy(["approvedDate", "proposalId"]) }
                .findAll { it.savedRunId == savedRunId && it.evidence.nextRun == null }
                .collect { it.row.proposalId as String }
        // Fix round 2, item 1: one fold whose check fails never stops the others, and each alert goes out as it is known.
        due.each { String proposalId ->
            try {
                String alert = checkOne(ec, tenantId, proposalId, runResultId, result)
                if (alert) ErrorChatSupport.postAlertText(ec, alert)
            } catch (Throwable t) {
                ec.message.clearErrors()
                logger.warn("Fold check of {} after conclude of {} failed: {}", proposalId, runResultId,
                        ThrowableSupport.rootMessage(t) ?: t.class.simpleName)
            }
        }
    }

    /**
     * One fold against this run's counts, in its own transaction under the tenant lock (as apply takes it): over the cap, the
     * tree goes back, the revert is recorded, and the fold row goes REVERTED with its check, all in that one transaction, so
     * none is kept without the others. When the revert fails it all rolls back, and a second transaction notes the check on the
     * fold (still APPLIED) with why. The alert line when it was over its cap, else null.
     */
    private static String checkOne(def ec, String tenantId, String proposalId, String runResultId, Map result) {
        Map done
        try {
            done = ownTransaction(ec, "Fold check: nothing is kept") { ->
                checkLocked(ec, tenantId, proposalId, runResultId, result, null)
            }
        } catch (Throwable t) {
            String failed = ThrowableSupport.rootMessage(t) ?: t.class.simpleName
            ec.message.clearErrors()
            done = ownTransaction(ec, "Fold check note: nothing is kept") { ->
                checkLocked(ec, tenantId, proposalId, runResultId, result, failed)
            }
        } finally {
            ec.message.clearErrors()
        }
        if (done.ran != true) {
            // Fix round 2, item 3: never inside the caller's transaction. The fold stays APPLIED and unchecked: the next run checks it.
            logger.warn("Fold check of {} after conclude of {} skipped, left for the next run: {}", proposalId, runResultId, done.why)
            return null
        }
        return done.result as String
    }

    /**
     * The work in a transaction of its own, on this thread: the caller's is suspended and resumed after. Not Moqui's
     * runRequireNew, which runs its closure on another thread, where the tenant a scheduled run publishes
     * (TenantAccessSupport.withSystemTenant, a ThreadLocal) is not set and every tenant read finds nothing. When the caller's
     * transaction cannot be suspended the work does not run ([ran: false, why]): a revert that throws must never mark the
     * conclude step's transaction rollback-only.
     */
    private static Map ownTransaction(def ec, String rollbackMessage, Closure work) {
        return TransactionDetachSupport.runDetachedOrSkip(ec) { ->
            ec.transaction.runUseOrBegin(CHECK_TIMEOUT_SECONDS, rollbackMessage, work)
        }
    }

    /** checkOne's transaction; revertFailed: why an earlier attempt's revert rolled back (the check is noted, nothing reverted). */
    private static String checkLocked(def ec, String tenantId, String proposalId, String runResultId, Map result, String revertFailed) {
        lockTenant(ec, tenantId)
        // list(), not one(): one() drops a tenant condition beside the full PK.
        def row = ec.entity.find(ENTITY).condition("companyUserGroupId", tenantId).condition("proposalId", proposalId)
                .forUpdate(true).useCache(false).list().find()
        Map evidence = parse(row?.evidenceJson)
        if (row == null || row.status != APPLIED || evidence.nextRun != null) return null
        String code = evidence.code as String
        int folded = ((Map) (evidence.prediction ?: [:])).folded as Integer ?: 0
        int cap = TreeFoldGate.nextRunCap(folded)
        int rows = countOf(result.counts, code) - countOf(result.borrowCounts, code)
        Map check = [runResultId: runResultId, rows: rows, cap: cap, at: System.currentTimeMillis(), reverted: false]
        if (!TreeFoldGate.overCap(folded, rows)) {
            row.set("evidenceJson", JsonOutput.toJson(evidence + [nextRun: check]))
            row.update()
            return null
        }
        String savedRunId = parse(row.targetJson).savedRunId as String
        String counts = "${rows} rows of ${code} on run ${savedRunId} (${tenantId}), result ${runResultId}; cap ${cap}, folded ${folded}"
        String failed = revertFailed ?: revertBlocked(ec, row)
        if (failed == null) {
            check.reverted = true
            revertNow(ec, tenantId, row, code, check)   // throws when the save refuses: this whole transaction rolls back
            row.setAll([status: REVERTED, evidenceJson: JsonOutput.toJson(evidence + [nextRun: check])])
            row.update()
            return "Fold ${proposalId} reverted: ${counts}.".toString()
        }
        check.notReverted = failed
        row.set("evidenceJson", JsonOutput.toJson(evidence + [nextRun: check]))
        row.update()
        return "Fold ${proposalId} is over its cap and NOT reverted (${failed}): ${counts}. Revert it: darpan change revert ${proposalId}".toString()
    }

    /** Why the fold may not be put back by the server (R55, as a person's revert checks it), or null. Writes nothing. */
    private static String revertBlocked(def ec, def fold) {
        List<Map> live = (List<Map>) RunConclusionAuthoringSupport.get(ec, parse(fold.targetJson).savedRunId as String)?.conclusions
        ec.message.clearErrors()
        if (live == null) return "the run was not found"
        // A later change to the tree would be undone too, so it is left to a person.
        if (shapes(live) != shapes((List<Map>) parse(fold.afterJson).tree)) return "the run's tree changed after the fold"
        return null
    }

    /**
     * Puts the run's tree back as it was before the fold, in the caller's transaction: a config version before and after, and
     * an APPLIED revert (origin FOLD) of the fold, as a person's revert leaves it. Throws when the save refuses.
     */
    private static void revertNow(def ec, String tenantId, def fold, String code, Map check) {
        Map target = parse(fold.targetJson)
        String savedRunId = target.savedRunId as String
        Map before = parse(fold.beforeJson)
        Map after = parse(fold.afterJson)
        List<Map> live = (List<Map>) RunConclusionAuthoringSupport.get(ec, savedRunId)?.conclusions
        Map lever = AuditChangeLevers.leverOf(KIND, before, after)
        Map versions = saveTree(ec, tenantId, savedRunId, (List<Map>) lever.tree) { List<Map> written ->
            shapes(written) == shapes((List<Map>) before.conclusions) ? null : "the tree read back is not the one before the fold"
        }
        if (versions == null) throw new IllegalStateException(ec.message.errorsString?.trim() ?: "the save refused it")
        def revert = ec.entity.makeValue(ENTITY)
        revert.setAll([proposalId: TenantScopedFinder.mintId(ec, ENTITY, "proposalId"), companyUserGroupId: tenantId, kind: KIND,
                       targetJson: fold.targetJson, beforeJson: JsonOutput.toJson([kind: KIND, target: target, savedRunId: savedRunId,
                                                                                    conclusions: live]),
                       afterJson: JsonOutput.toJson(lever), reasonText: "Revert of proposal ${fold.proposalId}".toString(),
                       provenanceStatus: "PASS", blockedIds: "[]", status: APPLIED, proposedForUserId: ec.user.userId,
                       approvedByUserId: ec.user.userId, approvedDate: ec.user.nowTimestamp, revertOfProposalId: fold.proposalId,
                       beforeVersionId: versions.beforeVersionId, appliedVersionId: versions.appliedVersionId,
                       evidenceJson: JsonOutput.toJson([origin: ORIGIN, code: code, nextRun: check])])
        revert.create()
    }

    // ---------------------------------------------------------------- shared

    /**
     * Writes the tree as the server, between two config versions; written(tree read back) answers why it is wrong, or null.
     * [beforeVersionId, appliedVersionId, written], or null with an error on ec.message.
     */
    private static Map saveTree(def ec, String tenantId, String savedRunId, List<Map> tree, Closure<String> wrong) {
        Map v1 = TenantConfigVersionSupport.snapshot(ec, tenantId, VERSION_REASON, AuditChangePlanner.CHANGE_SOURCE, ec.user.userId as String)
        if (v1 == null || ec.message.hasError()) return null
        Map saved = RunConclusionAuthoringSupport.saveAsServer(ec, savedRunId, tree)
        if (saved == null || ec.message.hasError()) return null
        List<Map> written = (List<Map>) saved.conclusions
        String why = wrong.call(written)
        if (why) { ec.message.addError("The fold was not kept: ${why}.".toString()); return null }
        Map v2 = TenantConfigVersionSupport.snapshot(ec, tenantId, VERSION_REASON, AuditChangePlanner.CHANGE_SOURCE, ec.user.userId as String)
        if (v2 == null || ec.message.hasError()) return null
        return [beforeVersionId: ((Map) v1.version)?.id, appliedVersionId: ((Map) v2.version)?.id, written: written]
    }

    /**
     * The candidate tree's backtest as a planned CONCLUSION_ROWS change (AuditChangePlanner.backtest), with the borrowed rows'
     * evidence (borrowedSides) the gate's UNUSED_VALUE check reads; never throws.
     */
    static Map backtestOf(def ec, String tenantId, Map target, List<Map> before, List<Map> after) {
        List<String> prior = ec.message.hasError() ? new ArrayList<String>(ec.message.errors) : []
        ec.message.clearErrors()
        Map current = [kind: KIND, target: target, savedRunId: target.savedRunId, conclusions: before]
        try {
            // borrowedSides: the borrowed rows' evidence, for the gate's UNUSED_VALUE check; never recorded (record() drops it).
            Map tested = (Map) AuditChangePlanner.backtest.call(ec, tenantId, KIND, target, current + [conclusions: after, borrowedSides: true], current)
            if (ec.message.hasError()) return [supported: false, reason: "BACKTEST_FAILED", detail: (ec.message.errors[0] as String)?.take(255)]
            return tested ?: [supported: false, reason: "NO_BACKTEST"]
        } catch (Exception e) {
            return [supported: false, reason: "BACKTEST_FAILED", detail: (ThrowableSupport.rootMessage(e) ?: e.class.simpleName)?.take(255)]
        } finally {
            ec.message.clearErrors()
            prior.each { ec.message.addError(it) }
        }
    }

    /**
     * The change record: an AuditChangeProposal of kind CONCLUSION_ROWS, the whole tree after it, origin FOLD. evidenceJson
     * starts with its origin (EVIDENCE_LIKE reads it so; TreeFoldSmokeTests.foldEvidenceStartsWithOrigin pins it).
     */
    private static def record(def ec, String tenantId, String savedRunId, String code, List<Map> before, List<Map> after, Map backtest,
                              String status, String statusMessage, Map evidence) {
        Map target = [savedRunId: savedRunId]
        def row = ec.entity.makeValue(ENTITY)
        row.setAll([proposalId: TenantScopedFinder.mintId(ec, ENTITY, "proposalId"), companyUserGroupId: tenantId, kind: KIND,
                    targetJson: JsonOutput.toJson(target),
                    beforeJson: JsonOutput.toJson([kind: KIND, target: target, savedRunId: savedRunId, conclusions: before]),
                    afterJson: JsonOutput.toJson([tree: after]),
                    backtestJson: JsonOutput.toJson(backtest?.findAll { it.key != "borrowedSides" }),
                    // Final review A (Aditi 2026-12-08, "the user does not care that it is borrowed"): the reason a tenant reads
                    // names the code, the run and the rows; the borrow count stays in evidenceJson.
                    reasonText: "Fold of ${code} into run ${savedRunId}'s tree (${TreeFoldGate.folded(backtest, code)} rows)".toString(),
                    status: status, statusMessage: statusMessage?.take(1023), proposedForUserId: ec.user.userId,
                    evidenceJson: JsonOutput.toJson([origin: ORIGIN, code: code] + evidence)])
        row.create()
        return row
    }

    /** The tenant's fold rows (origin FOLD, not a revert) of the given statuses: [row, evidence, savedRunId]. */
    private static List<Map> foldRows(def ec, String tenantId, List<String> statuses, Closure narrow) {
        def find = ec.entity.find(ENTITY).condition("companyUserGroupId", tenantId).condition("kind", KIND).condition("status", "in", statuses)
        narrow.call(find)
        return find.useCache(false).list().collect { row ->
            [row: row, evidence: parse(row.evidenceJson), savedRunId: parse(row.targetJson).savedRunId]
        }.findAll { it.evidence.origin == ORIGIN && it.row.revertOfProposalId == null }
    }

    /** The tenant's row, locked: folds and their checks in one tenant are counted and written one after the other. */
    private static void lockTenant(def ec, String tenantId) {
        ec.entity.find("moqui.security.UserGroup").condition("userGroupId", tenantId).forUpdate(true).useCache(false).one()
    }

    /** Everything up to the last HIDE node of before, as written. */
    private static boolean prefixKept(List<Map> before, List<Map> written) {
        int lastHide = before.findLastIndexOf { normalize(it.outcome)?.toUpperCase() == TreeFoldGate.HIDE }
        if (lastHide < 0) return true
        if (written.size() <= lastHide) return false
        List<Map> was = shapes(before), now = shapes(written)
        return (0..lastHide).every { int i -> now[i] == was[i] }
    }

    private static List<Map> shapes(List<Map> tree) {
        return TreeFoldGate.placed(tree ?: [])
    }

    private static int countOf(Object counts, String code) {
        return counts instanceof Map ? ((((Map) counts).get(code) ?: 0) as int) : 0
    }

    private static Map out(String status, TreeFoldGate.Refusal refusal, String proposalId) {
        return [status: status, refusal: refusal.code, why: refusal.why, proposalId: proposalId]
    }

    private static Map parse(Object json) {
        if (!json) return [:]
        Object v = new JsonSlurper().parseText(json as String)
        return v instanceof Map ? (Map) v : [:]
    }
}
