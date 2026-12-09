package darpan.facade.reconciliation

import groovy.json.JsonOutput
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import darpan.common.SecretRedactor
import darpan.facade.common.DarpanMdcSupport
import java.sql.Timestamp
import java.util.concurrent.ConcurrentHashMap

/**
 * Single instrumentation seam for reconciliation run observability. Foundation increment:
 * status lifecycle + per-stage timeline + structured logging. The watchdog/cancel (Phase 3),
 * UI (Phase 4), and alerting (Phase 5) build on these constants and write methods.
 */
class RunObservability {

    private static final Logger logger = LoggerFactory.getLogger(RunObservability.class)

    static final String RUN_RESULT_ENTITY = "darpan.reconciliation.ReconciliationRunResult"
    static final String RUN_STEP_ENTITY   = "darpan.reconciliation.ReconciliationRunStep"
    static final String AUTOMATION_EXECUTION_ENTITY = "darpan.reconciliation.ReconciliationAutomationExecution"

    /** DAR-BE-328: an extract's page heartbeats touch the run's automation execution at most this often. */
    static final long EXECUTION_TOUCH_EVERY_MS = 60_000L
    /** Seam for tests. */
    static final Closure<Long> DEFAULT_EXECUTION_TOUCH_CLOCK = { -> System.currentTimeMillis() }
    static Closure<Long> executionTouchClock = DEFAULT_EXECUTION_TOUCH_CLOCK
    private static final ConcurrentHashMap<String, Long> EXECUTION_TOUCHED_AT = new ConcurrentHashMap<String, Long>()

    /** DAR-OPS-026: restores the touch clock and forgets when each execution was last touched. Test-only. */
    static void resetForTests() {
        executionTouchClock = DEFAULT_EXECUTION_TOUCH_CLOCK
        EXECUTION_TOUCHED_AT.clear()
    }

    static final String STATUS_PENDING  = "AUT_STAT_PENDING"
    static final String STATUS_RUNNING  = "AUT_STAT_RUNNING"
    static final String STATUS_SUCCESS  = "AUT_STAT_SUCCESS"
    static final String STATUS_FAILED   = "AUT_STAT_FAILED"
    static final String STATUS_NO_DATA  = "AUT_STAT_NO_DATA"
    static final String STATUS_SKIP_DUP = "AUT_STAT_SKIP_DUP"
    static final String STATUS_CANCELLED = "AUT_STAT_CANCELLED"
    /** DAR-UI-048: a flowchart question that never ran because one above it did not finish. */
    static final String STATUS_NOT_RUN = "AUT_STAT_NOT_RUN"
    /** DAR-BE-415: finished, but a verify pass or a re-check left records unchecked (PartialRunSupport). */
    static final String STATUS_PARTIAL = "AUT_STAT_PARTIAL"

    static final String CANCEL_REASON = "Run cancelled by an operator."

    static final Set<String> ACTIVE_STATUSES   = [STATUS_PENDING, STATUS_RUNNING].toSet()
    static final Set<String> TERMINAL_STATUSES = [STATUS_SUCCESS, STATUS_FAILED, STATUS_NO_DATA, STATUS_SKIP_DUP, STATUS_CANCELLED, STATUS_NOT_RUN,
                                                  STATUS_PARTIAL].toSet()
    /**
     * DAR-BE-415: a run or step that ran to its end with its reads whole: SUCCESS, or PARTIAL (only judgements were left open).
     * What a reader of "the last finished run" takes (durations, last success, replay, kept counts, query after run).
     */
    static final Set<String> FINISHED_STATUSES = [STATUS_SUCCESS, STATUS_PARTIAL].toSet().asImmutable()

    static final String STAGE_RESOLVE       = "RESOLVE"
    static final String STAGE_EXTRACT_FILE1 = "EXTRACT_FILE1"
    static final String STAGE_EXTRACT_FILE2 = "EXTRACT_FILE2"
    /** DAR-BE-156: an audit run reads its older open findings again by key on each side, after the extracts and before
     *  the compare that judges them. Only a window with older findings opens it. */
    static final String STAGE_RECHECK       = "RECHECK"
    static final String STAGE_COMPARE       = "COMPARE"
    /** Finalizes the run: the verified artifact plus the persisted ReconciliationRunResult row.
     *  Sits AFTER verification -- COMPARE materializes the Spark output it needs (the diffs stream
     *  straight from the Dataset and are never all in memory), the verification passes correct it,
     *  and only then are the results the operator downloads settled. */
    static final String STAGE_WRITE_OUTPUT  = "WRITE_OUTPUT"
    /** RETIRED as a stage a run can enter: the three verification passes below each own a code now.
     *  Kept, with the sequence the first of them uses, so rows recorded before the split still sort
     *  into their original slot and still resolve to a label instead of a raw code. */
    static final String STAGE_VERIFY        = "VERIFY"
    /** Point-lookup recheck of missing-in-side diffs against lookup-capable sources. */
    static final String STAGE_VERIFY_MISSING  = "VERIFY_MISSING"
    /** Exchange-pair verification: sweeps one system's exchanges and pair-looks-up the other. */
    static final String STAGE_VERIFY_EXCHANGE = "VERIFY_EXCHANGE"
    /** Return-presence grading of both missing directions (window edges, cancelled-order refunds). */
    static final String STAGE_VERIFY_RETURNS  = "VERIFY_RETURNS"
    /** DAR-UI-044: names every VERIFIED finding by the scope's conclusion rules. Only runs with rules
     *  open it; RunConclusionStep is the shared seam both orchestrators call. */
    static final String STAGE_CONCLUDE      = "CONCLUDE"
    static final String STAGE_NOTIFY        = "NOTIFY"

    /** One code per verification pass, numbered in execution order. They shared a single VERIFY code
     *  until a run that performed two of them rendered two byte-identical timeline rows; the systems
     *  each pass rechecked still ride along in its own metricsJson. */
    static final Map<String, Integer> STAGE_SEQUENCE = [
            (STAGE_RESOLVE)         : 1,
            (STAGE_EXTRACT_FILE1)   : 2,
            (STAGE_EXTRACT_FILE2)   : 3,
            // DAR-BE-156. darpan-ui's RUN_STAGE_SEQUENCE holds the same order by POSITION: change both together.
            (STAGE_RECHECK)         : 4,
            (STAGE_COMPARE)         : 5,
            (STAGE_VERIFY)          : 6,
            // DAR-BE-346: the free returns grading before the paid missing-diff lookup, so the lookup's
            // share gate counts only rows grading could not explain.
            (STAGE_VERIFY_RETURNS)  : 6,
            (STAGE_VERIFY_MISSING)  : 7,
            (STAGE_VERIFY_EXCHANGE) : 8,
            (STAGE_CONCLUDE)        : 9,
            (STAGE_WRITE_OUTPUT)    : 10,
            (STAGE_NOTIFY)          : 11,
    ]

    static boolean isTerminalStatus(String status) { TERMINAL_STATUSES.contains(status) }
    static int stageSequenceOf(String stageCode) { (STAGE_SEQUENCE[stageCode] ?: 0) as int }

    /** errorMessage columns are text-medium (VARCHAR 255): longer text is cut there; the full text goes to errorDetail. */
    static final int ERROR_MESSAGE_MAX = 255

    static String capErrorMessage(String text) {
        return text != null && text.length() > ERROR_MESSAGE_MAX ? text.substring(0, ERROR_MESSAGE_MAX) : text
    }

    /** Create-or-adopt the run row in RUNNING with startedDate + currentStage=RESOLVE. Returns runId. */
    static String beginRun(def ec, Map<String, Object> ctx) {
        String runId = norm(ctx.get("reconciliationRunResultId"))
        Timestamp now = nowSafe(ec)
        try {
            ec.transaction.runUseOrBegin(30, "Error starting reconciliation run", {
                def run = runId ? ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId).useCache(false).one() : null
                if (run == null) {
                    run = ec.entity.makeValue(RUN_RESULT_ENTITY)
                    if (runId) run.set("reconciliationRunResultId", runId)
                    ["savedRunId", "savedRunType", "reconciliationRunId", "reconciliationMappingId",
                     "reconciliationExecutionId", "parentRunResultId",
                     "ruleSetId", "compareScopeId", "companyUserGroupId", "createdByUserId",
                     "windowStartDate", "windowEndDate", "windowTimeZone",
                     "file1Name", "file2Name", "reconciliationType"].each { String k ->
                        if (ctx.get(k) != null) run.set(k, ctx.get(k))
                    }
                    run.set("statusEnumId", STATUS_RUNNING)
                    run.set("startedDate", now)
                    run.set("currentStage", STAGE_RESOLVE)
                    run.set("lastHeartbeatDate", now)
                    run.set("createdDate", now)
                    run.set("lastUpdatedDate", now)
                    if (!runId) run.setSequencedIdPrimary()
                    run.create()
                    runId = norm(run.get("reconciliationRunResultId"))
                } else {
                    run.set("statusEnumId", STATUS_RUNNING)
                    if (run.get("startedDate") == null) run.set("startedDate", now)
                    run.set("currentStage", STAGE_RESOLVE)
                    run.set("lastHeartbeatDate", now)
                    run.set("lastUpdatedDate", now)
                    run.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.beginRun best-effort failure (runId=${runId}): ${t.message}")
        }
        if (runId) {
            DarpanMdcSupport.stampRun(runId, norm(ctx.get("savedRunId")))
            DarpanMdcSupport.stampStage(STAGE_RESOLVE)
        }
        logger.info("recon run begin savedRunId={} runId={}", norm(ctx.get("savedRunId")), runId)
        return runId
    }

    /**
     * DAR-UI-048. A flowchart question that never runs (its parent failed, was cancelled, or handed it
     * nothing) still gets a row, written terminal in one step so the stuck-run reaper never sees it
     * PENDING. No steps, no notification: nothing ran.
     */
    static String recordTerminalRun(def ec, Map<String, Object> ctx, String statusEnumId, String rawReason) {
        // OC215 (security): the run progress API hands these columns to the tenant; an exception's secrets are masked here.
        String reason = SecretRedactor.redact(rawReason)
        Timestamp now = nowSafe(ec)
        String runId = null
        ec.transaction.runUseOrBegin(30, "Error recording a flowchart question that did not run", {
            def run = ec.entity.makeValue(RUN_RESULT_ENTITY)
            ["savedRunId", "savedRunType", "reconciliationRunId", "reconciliationExecutionId", "parentRunResultId",
             "ruleSetId", "companyUserGroupId", "createdByUserId", "windowStartDate", "windowEndDate",
             "windowTimeZone"].each { String k -> if (ctx.get(k) != null) run.set(k, ctx.get(k)) }
            run.set("statusEnumId", statusEnumId)
            run.set("errorMessage", capErrorMessage(reason))
            if (reason != null && reason.length() > ERROR_MESSAGE_MAX) run.set("errorDetail", reason)
            run.set("startedDate", now)
            run.set("completedDate", now)
            run.set("createdDate", now)
            run.set("lastUpdatedDate", now)
            run.setSequencedIdPrimary()
            run.create()
            runId = norm(run.get("reconciliationRunResultId"))
        })
        return runId
    }

    /** DAR-UI-048. The counts on a question's arrows, written after the walker splits its keys. */
    static void recordCounts(def ec, String runResultId, long yesCount, long noCount, long unaskedCount) {
        if (!runResultId) return
        ec.transaction.runUseOrBegin(30, "Error recording flowchart counts", {
            def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runResultId).useCache(false).one()
            if (run == null) return
            run.set("yesCount", yesCount)
            run.set("noCount", noCount)
            run.set("unaskedCount", unaskedCount)
            run.set("lastUpdatedDate", nowSafe(ec))
            run.update()
        })
    }

    /** DAR-UI-048. The four fields the walker reads back after a question's pipeline returns. */
    static Map readRunRow(def ec, String runResultId) {
        if (!runResultId) return null
        def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runResultId).useCache(false).one()
        if (run == null) return null
        return [statusEnumId         : run.get("statusEnumId"),
                resultDataManagerPath: run.get("resultDataManagerPath"),
                differenceCount      : run.get("differenceCount"),
                errorMessage         : run.get("errorMessage")]
    }

    /** Create a step row in RUNNING, advance the run's currentStage, stamp MDC stage. Returns the step value. */
    static Object beginStep(def ec, String runId, Map<String, Object> ctx, String stageCode) {
        Timestamp now = nowSafe(ec)
        def step = null
        try {
            ec.transaction.runUseOrBegin(30, "Error starting reconciliation step", {
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId).useCache(false).one()
                step = ec.entity.makeValue(RUN_STEP_ENTITY)
                step.set("reconciliationRunResultId", runId)
                // DAR-BE-076: the step is under the active-tenant entity filter, so an unstamped step is
                // invisible to its own heartbeat (heartbeatStageProgress) on a facade thread. Some callers
                // pass no tenant in ctx; the run row they are recording always carries one.
                Object stepTenant = ctx?.get("companyUserGroupId") ?: run?.get("companyUserGroupId")
                if (stepTenant != null) step.set("companyUserGroupId", stepTenant)
                step.set("stageCode", stageCode)
                step.set("stageSequence", stageSequenceOf(stageCode))
                step.set("statusEnumId", STATUS_RUNNING)
                step.set("startedDate", now)
                step.set("heartbeatDate", now)
                step.set("createdDate", now)
                step.set("lastUpdatedDate", now)
                step.setSequencedIdPrimary()
                step.create()
                if (run != null) {
                    run.set("currentStage", stageCode)
                    // progressPercent mirrors the current stage's advisory progress; the prior
                    // stage's value must not survive the transition or the UI pairs it with the
                    // new stage label.
                    run.set("progressPercent", null)
                    run.set("lastHeartbeatDate", now)
                    run.set("lastUpdatedDate", now)
                    run.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.beginStep best-effort failure (runId=${runId}, stage=${stageCode}): ${t.message}")
        }
        DarpanMdcSupport.stampStage(stageCode)
        logger.info("recon stage begin stage={} runId={}", stageCode, runId)
        return step
    }

    /**
     * Stamp one side's extracted artifact (name + data-manager path) onto the run row as soon as
     * that extract stage finishes. The full run row is only persisted after WRITE_OUTPUT, so
     * without this a live viewer sees no compared files until the whole run is done — and for
     * API-sourced runs the row starts with no file name at all. Best-effort: never fails a run.
     */
    static void recordSourceArtifact(def ec, Object runId, String side, Object fileName, Object dataManagerPath) {
        String runIdValue = norm(runId)
        String fileNameValue = norm(fileName)
        String pathValue = norm(dataManagerPath)
        if (!runIdValue || (!fileNameValue && !pathValue)) return
        boolean file1 = side == "file1"
        try {
            ec.transaction.runUseOrBegin(30, "Error recording reconciliation source artifact", {
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runIdValue).useCache(false).one()
                if (run == null) return
                if (fileNameValue) run.set(file1 ? "file1Name" : "file2Name", fileNameValue)
                if (pathValue) run.set(file1 ? "file1DataManagerPath" : "file2DataManagerPath", pathValue)
                run.set("lastUpdatedDate", nowSafe(ec))
                run.update()
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.recordSourceArtifact best-effort failure (runId=${runIdValue}, side=${side}): ${t.message}")
        }
    }

    /**
     * Advisory extract progress from a source extractor: finds the RUNNING step for the stage and
     * heartbeats the processed count onto it. The count is the progress — a percent is reported only
     * when the caller knows an expected total, which is the case for the second extract of a run
     * (it can divide against the first side's finished count) but never for the first, where nothing
     * has completed yet. Never throws — progress must never fail a run.
     */
    static void heartbeatStageProgress(def ec, Object runId, String stageCode, Object processedCount, Object expectedCount) {
        // Cancel check first, and deliberately outside the swallow-everything block below: a
        // multi-minute paged extract is where a cancel most needs to take effect, and this tick
        // is the only place the run loop is reachable mid-stage.
        checkpointCancel(ec, runId)
        try {
            String runIdValue = norm(runId)
            if (!runIdValue) return
            Integer processed = processedCount as Integer
            if (processed == null) return
            def step = ec.entity.find(RUN_STEP_ENTITY)
                    .condition("reconciliationRunResultId", runIdValue)
                    .condition("stageCode", norm(stageCode))
                    .condition("statusEnumId", STATUS_RUNNING)
                    .useCache(false).one()
            if (step == null) return
            Map<String, Object> progress = [recordCount: processed] as Map<String, Object>
            Integer expected = expectedCount as Integer
            if (expected != null && expected > 0) {
                progress.put("progressPercent", Math.min(99, (int) Math.floor(processed * 100.0d / expected)))
            }
            heartbeat(ec, step, progress)
            touchAutomationExecution(ec, runIdValue, step.get("companyUserGroupId"))
        } catch (Exception e) {
            logger.warn("RunObservability.heartbeatStageProgress best-effort failure (runId=${norm(runId)}, stage=${stageCode}): ${e.message}")
        }
    }

    /** Heartbeats are written at most this often: one every couple of seconds is what the run page can show. */
    static final long PROGRESS_MIN_INTERVAL_MS = 2000L

    /**
     * DAR-OPS-029 S99-074: the one extract page heartbeat (the HotWax and NetSuite extracts shared copies of it).
     * Live progress (advisory): with a run id, heartbeat the running record count onto this stage's
     * RUNNING extract step as pages are consumed. The count IS the progress — an expected total is
     * optional and only adds a percent, which the first extract of a run can never have because
     * nothing has finished yet to divide against.
     *
     * Throttled on elapsed time rather than on percent change: percent-throttling needed the total,
     * and a count has no natural "changed enough" threshold when page sizes vary by an order of
     * magnitude across sources (a 50-record OMS page vs a Shopify bulk page). Writing faster than the
     * UI polls buys nothing, so one heartbeat every couple of seconds is the useful ceiling — that
     * also bounds the write volume on a 99k-order window to a few hundred updates instead of ~2000.
     * The stage code is threaded in because the same extractor runs as file1 or file2 depending on
     * the saved run's source order; it used to be hardcoded to file2, so every run with OMS on the
     * first side silently looked up a step that was not RUNNING yet and reported nothing.
     * Never fails the extraction.
     *
     * @return the page listener, or null when there is no run id to report against.
     */
    static Closure throttledProgressListener(def ec, Object reconciliationRunResultId, Object progressStageCode,
                                             Object expectedRecordCount) {
        String progressRunId = reconciliationRunResultId?.toString()?.trim()
        String progressStage = progressStageCode?.toString()?.trim() ?: RunObservability.STAGE_EXTRACT_FILE2
        Integer progressExpectedTotal = null
        try {
            progressExpectedTotal = expectedRecordCount != null ? (expectedRecordCount as Integer) : null
        } catch (Exception ignored) {
        }
        if (!progressRunId) return null

        Integer expectedTotal = progressExpectedTotal != null && progressExpectedTotal > 0 ? progressExpectedTotal : null
        long lastReportedAtMs = 0L
        return { Object cumulativeRawCount ->
            long nowMs = System.currentTimeMillis()
            if (nowMs - lastReportedAtMs < PROGRESS_MIN_INTERVAL_MS) return
            lastReportedAtMs = nowMs
            RunObservability.heartbeatStageProgress(ec, progressRunId, progressStage, cumulativeRawCount, expectedTotal)
        }
    }

    /**
     * DAR-BE-328. An automation's execution row is otherwise written only at phase boundaries, and StuckRunReaper fails it
     * once its lastUpdatedStamp is older than reaperStaleMinutes. A phase slowed on purpose (a peak period's HotWax share,
     * NetSuite one at a time) can outlast that while its pages still move, so each page heartbeat also touches the RUNNING
     * execution that owns the run (ReconciliationAutomationExecution.reconciliationRunResultId), at most once a minute per
     * run. A run with no execution (an interactive run) finds none. Never throws.
     */
    static void touchAutomationExecution(def ec, String runId, Object tenantId) {
        String tenant = norm(tenantId)
        if (!runId || !tenant) return
        try {
            long nowMs = executionTouchClock.call()
            Long last = EXECUTION_TOUCHED_AT.get(runId)
            if (last != null && nowMs >= last && nowMs - last < EXECUTION_TOUCH_EVERY_MS) return
            EXECUTION_TOUCHED_AT.put(runId, nowMs)
            if (EXECUTION_TOUCHED_AT.size() > 1000) {
                EXECUTION_TOUCHED_AT.entrySet().removeIf { Map.Entry<String, Long> e -> nowMs - e.value > 10L * EXECUTION_TOUCH_EVERY_MS }
            }
            Timestamp now = nowSafe(ec)
            ec.transaction.runUseOrBegin(30, "Error touching reconciliation automation execution", {
                List executions = ec.entity.find(AUTOMATION_EXECUTION_ENTITY)
                        .condition("reconciliationRunResultId", runId)
                        .condition("companyUserGroupId", tenant)
                        .condition("statusEnumId", STATUS_RUNNING)
                        .useCache(false).list()
                for (def execution : executions) {
                    // update() bumps lastUpdatedStamp, which is what the reaper reads.
                    execution.set("lastUpdatedDate", now)
                    execution.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.touchAutomationExecution best-effort failure (runId=${runId}): ${t.message}")
        }
    }

    /** Bump heartbeat + optional progress on the step (and mirror onto the run for cheap live display). */
    static void heartbeat(def ec, Object step, Map<String, Object> progress) {
        if (step == null) return
        Timestamp now = nowSafe(ec)
        try {
            ec.transaction.runUseOrBegin(30, "Error heartbeating reconciliation step", {
                step.set("heartbeatDate", now)
                if (progress?.get("recordCount") != null) step.set("recordCount", progress.get("recordCount"))
                step.set("lastUpdatedDate", now)
                step.update()
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", norm(step.get("reconciliationRunResultId"))).useCache(false).one()
                if (run != null) {
                    run.set("lastHeartbeatDate", now)
                    if (progress?.get("progressPercent") != null) run.set("progressPercent", progress.get("progressPercent"))
                    run.set("lastUpdatedDate", now)
                    run.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.heartbeat best-effort failure: ${t.message}")
        }
    }

    /**
     * DAR-BE-443. What a read's step keeps of its extract's requestMetadata: how many requests it sent and pages it read, the
     * source system's total and slowest request time, its retries, where it was answered from, and for a copied shared read
     * the execution whose read it is (its time was that read's). The query text and endpoint stay on the extract file.
     */
    static final List<String> READ_TIMING_KEYS = ["pageCount", "requestsSent", "totalRequestMs", "slowestRequestMs", "pageRetries",
                                                  "answeredFrom", "sharedReadFrom"].asImmutable()

    static Map<String, Object> readTiming(Object requestMetadata) {
        if (!(requestMetadata instanceof Map)) return [:]
        Map metadata = (Map) requestMetadata
        return READ_TIMING_KEYS.findAll { metadata.get(it) != null }.collectEntries { [(it): metadata.get(it)] } as Map<String, Object>
    }

    /** Close a step with a terminal status + optional record count; logs the stage duration. */
    static void endStep(def ec, Object step, String statusEnumId, Map<String, Object> metrics) {
        if (step == null) return
        Timestamp now = nowSafe(ec)
        try {
            ec.transaction.runUseOrBegin(30, "Error ending reconciliation step", {
                // DAR-BE-350. A read's last page count (heartbeats write it through their own copy of the row, so read it
                // fresh) is kept before recordCount takes the connector's count: the next run's estimate is in pages.
                // DAR-BE-443. Beside it, the read's own request timing (READ_TIMING_KEYS of the extract's requestMetadata).
                if (metrics?.get("metricsJson") == null) {
                    Map<String, Object> kept = [:]
                    if (step.get("reconciliationRunStepId") != null) {
                        def fresh = ec.entity.find(RUN_STEP_ENTITY).condition("reconciliationRunStepId", step.get("reconciliationRunStepId"))
                                .useCache(false).one()
                        if (fresh?.get("heartbeatDate") != null && fresh.get("recordCount") != null) kept.readCount = fresh.get("recordCount")
                    }
                    kept.putAll(readTiming(metrics?.get("requestMetadata")))
                    if (kept) step.set("metricsJson", JsonOutput.toJson(kept))
                }
                step.set("statusEnumId", statusEnumId)
                step.set("completedDate", now)
                if (metrics?.get("recordCount") != null) step.set("recordCount", metrics.get("recordCount"))
                if (metrics?.get("errorMessage") != null) {
                    // OC215 (security): every step's error text is masked, whichever caller wrote it (verify checks, notify).
                    step.set("errorMessage", capErrorMessage(SecretRedactor.redact(metrics.get("errorMessage").toString())))
                }
                if (metrics?.get("metricsJson") != null) step.set("metricsJson", metrics.get("metricsJson"))
                step.set("lastUpdatedDate", now)
                step.update()
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.endStep best-effort failure: ${t.message}")
        }
        try {
            Object started = step.get("startedDate")
            long durationMs = (started instanceof Timestamp) ? (now.time - ((Timestamp) started).time) : -1L
            logger.info("recon stage end stage={} status={} rows={} durationMs={}",
                    step.get("stageCode"), statusEnumId, step.get("recordCount"), durationMs)
        } catch (Throwable t) {
            logger.warn("RunObservability.endStep best-effort duration logging failure: ${t.message}")
        }
    }

    /** Terminal SUCCESS/NO_DATA. Sets completedDate, progress=100, clears MDC. */
    static void completeRun(def ec, String runId, String terminalStatusEnumId, Map<String, Object> summary) {
        Timestamp now = nowSafe(ec)
        try {
            ec.transaction.runUseOrBegin(30, "Error completing reconciliation run", {
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId).useCache(false).one()
                if (run != null) {
                    run.set("statusEnumId", terminalStatusEnumId)
                    run.set("completedDate", now)
                    run.set("progressPercent", 100)
                    run.set("lastHeartbeatDate", now)
                    run.set("lastUpdatedDate", now)
                    run.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.completeRun best-effort failure (runId=${runId}): ${t.message}")
        }
        logger.info("recon run complete status={} runId={}", terminalStatusEnumId, runId)
        DarpanMdcSupport.clearRun()
    }

    /** Terminal FAILED with a reason; closes the open step if provided; clears MDC. */
    static void failRun(def ec, String runId, Object openStepOrNull, String stageCode, String rawReason) {
        // OC215 (security): errorMessage / errorDetail reach the tenant through the run progress API; masked for every caller.
        String reason = SecretRedactor.redact(rawReason)
        Timestamp now = nowSafe(ec)
        String shortReason = capErrorMessage(reason)
        try {
            if (openStepOrNull != null && !isTerminalStatus(norm(openStepOrNull.get("statusEnumId")))) {
                endStep(ec, openStepOrNull, STATUS_FAILED, [errorMessage: shortReason])
            }
            ec.transaction.runUseOrBegin(30, "Error failing reconciliation run", {
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId).useCache(false).one()
                if (run != null) {
                    run.set("statusEnumId", STATUS_FAILED)
                    if (stageCode != null) run.set("currentStage", stageCode)
                    run.set("errorMessage", shortReason)
                    if (reason != null) run.set("errorDetail", reason)
                    run.set("completedDate", now)
                    run.set("lastUpdatedDate", now)
                    run.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.failRun best-effort failure (runId=${runId}): ${t.message}")
        }
        logger.warn("recon run failed stage={} runId={} reason={}", stageCode, runId, shortReason)
        DarpanMdcSupport.clearRun()
    }

    /**
     * Ask a running reconciliation to stop. Cancellation is cooperative: this only stamps the
     * request, and the run ends itself at its next checkpoint (a stage boundary, or an extract
     * progress tick during a long paged extract). Returns false when the run is already terminal.
     */
    static boolean requestCancel(def ec, String runId, Object requestedByUserId) {
        Timestamp now = nowSafe(ec)
        boolean requested = false
        try {
            ec.transaction.runUseOrBegin(30, "Error requesting reconciliation run cancel", {
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId).useCache(false).one()
                if (run == null || isTerminalStatus(norm(run.get("statusEnumId")))) return
                run.set("cancelRequestedDate", now)
                run.set("cancelRequestedByUserId", norm(requestedByUserId))
                run.set("lastUpdatedDate", now)
                run.update()
                requested = true
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.requestCancel failure (runId=${runId}): ${t.message}")
        }
        if (requested) logger.info("recon run cancel requested runId={} byUserId={}", runId, norm(requestedByUserId))
        return requested
    }

    static boolean isCancelRequested(def ec, Object runId) {
        String runIdValue = norm(runId)
        if (!runIdValue) return false
        try {
            def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runIdValue).useCache(false).one()
            return run?.get("cancelRequestedDate") != null
        } catch (Throwable t) {
            // A failed read must not stop a healthy run; the next checkpoint tries again.
            logger.warn("RunObservability.isCancelRequested read failure (runId=${runIdValue}): ${t.message}")
            return false
        }
    }

    /** Throw out of the run loop when a cancel has been requested. No-op otherwise. */
    static void checkpointCancel(def ec, Object runId) {
        if (isCancelRequested(ec, runId)) throw new RunCancelledException(norm(runId))
    }

    /** Terminal CANCELLED; closes the open step so the timeline shows where the run stopped. */
    static void cancelRun(def ec, String runId, Object openStepOrNull, String stageCode) {
        Timestamp now = nowSafe(ec)
        try {
            if (openStepOrNull != null && !isTerminalStatus(norm(openStepOrNull.get("statusEnumId")))) {
                endStep(ec, openStepOrNull, STATUS_CANCELLED, [errorMessage: CANCEL_REASON])
            }
            ec.transaction.runUseOrBegin(30, "Error cancelling reconciliation run", {
                def run = ec.entity.find(RUN_RESULT_ENTITY).condition("reconciliationRunResultId", runId).useCache(false).one()
                if (run != null) {
                    run.set("statusEnumId", STATUS_CANCELLED)
                    if (stageCode != null) run.set("currentStage", stageCode)
                    run.set("errorMessage", CANCEL_REASON)
                    run.set("completedDate", now)
                    run.set("lastUpdatedDate", now)
                    run.update()
                }
            })
        } catch (Throwable t) {
            logger.warn("RunObservability.cancelRun best-effort failure (runId=${runId}): ${t.message}")
        }
        logger.info("recon run cancelled stage={} runId={}", stageCode, runId)
        DarpanMdcSupport.clearRun()
    }

    /** Raised by a cancel checkpoint to unwind the run loop. */
    static class RunCancelledException extends RuntimeException {
        final String reconciliationRunResultId
        RunCancelledException(String runId) {
            super(CANCEL_REASON)
            this.reconciliationRunResultId = runId
        }
    }

    private static String norm(Object v) { v?.toString()?.trim() ?: null }

    /** Best-effort clock read: falls back to wall-clock time if ec.user is unavailable/throws. */
    private static Timestamp nowSafe(def ec) {
        try {
            return (Timestamp) ec.user.nowTimestamp
        } catch (Throwable t) {
            logger.warn("RunObservability.nowSafe falling back to system clock: ${t.message}")
            return new Timestamp(System.currentTimeMillis())
        }
    }
}
