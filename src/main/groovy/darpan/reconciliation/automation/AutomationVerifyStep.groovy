package darpan.reconciliation.automation

import darpan.audit.AuditAutomationSupport
import darpan.config.DarpanSettings
import darpan.facade.reconciliation.RunVerificationSupport

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.readField

/**
 * DAR-BE-400a. The scheduled run path's verification step: the kill switch and the three verification passes, each over the
 * seam the interactive path calls too (RunVerificationSupport), with this path's handles (the run owner's tenant, the audited
 * dispatch seam, the extractor's config defaults). Moved unchanged from AutomationExecutionSupport, which calls it after the
 * compare; RunPathParityGateTest reads it as part of the scheduled path (SCHEDULED_PATHS).
 */
class AutomationVerifyStep {

    /**
     * Read live, not cached in a static, so the kill switch can be flipped without a restart.
     *
     * <p>NAMED for the missing-diff pass, but since 2026-08-27 it gates ALL THREE verification
     * passes on this path (missing-diff, exchange-pair, return-presence). One switch, because the
     * question an operator actually asks is "is this instance verifying its scheduled runs?" — a
     * per-pass switch would recreate, as configuration, the very split this work removed. Renaming
     * it would silently disarm the kill switch on any deployment already setting the old name.</p>
     *
     * <p>No per-automation allow-list. The canary one existed only to roll this out while the
     * default was off, and it deletes with the flip by design. Keeping it would have left a
     * supported way to run most automations unverified while the switch still read "on" — which is
     * exactly the silent disagreement between the two run paths that flipping the default ends.</p>
     */
    static boolean isMissingDiffVerificationEnabled() {
        return DarpanSettings.booleanValue(AutomationExecutionSupport.VERIFY_MISSING_DIFFS_PROPERTY)
    }

    /**
     * Recheck rows the compare reported missing against each side's primary datastore, the same pass
     * {@code runSavedRunDiff.groovy} has always run and this path never has.
     *
     * <p>Shares {@link RunVerificationSupport} with the interactive path rather than copying its
     * closures, so the two entry points cannot drift again — this file and runSavedRunDiff are
     * already kept in sync by hand-written "mirrors" comments, and a fourth such point would
     * guarantee a repeat of the 100616 divergence.</p>
     *
     * <p>Returns whether the pass actually ran. Best-effort throughout: a lookup failure degrades to
     * a processing warning and never fails a run that has already produced a complete compare.</p>
     */
    protected static boolean verifyMissingDiffsIfEnabled(def ec, def automation, def file1Source, def file2Source,
                                                         Map<String, Object> reconcileResult,
                                                         String runResultId, Map stepCtx,
                                                         Map<String, Object> executionParams = null,
                                                         Map file1Result = null, Map file2Result = null,
                                                         Map window = null, List<Map> auditChecks = null) {
        // ONE implementation, called identically by runSavedRunDiff.groovy. What is left here is the
        // scheduled path's own vocabulary -- its kill switch, its tenant anchor, its dispatch seam,
        // and the config defaults its extractor resolved -- and nothing about how the pass decides,
        // runs, folds counts, or reports. Copying that block was what let a triggered run and a
        // manual run of the same window publish different numbers for a whole release.
        return RunVerificationSupport.runMissingDiffPass([
                ec                 : ec,
                runResultId        : runResultId,
                stepCtx            : stepCtx,
                enabled            : isMissingDiffVerificationEnabled(),
                serviceResult      : reconcileResult,
                diffFile           : { AutomationExecutionSupport.resolveDiffFile(ec, reconcileResult) },
                file1Source        : file1Source,
                file2Source        : file2Source,
                file1Label         : normalize(reconcileResult?.file1Label),
                file2Label         : normalize(reconcileResult?.file2Label),
                // DAR-BE-351: the share gate is an audit window's alone; every other run looks up every missing row.
                auditRun           : window?.auditReportDate != null,
                // DAR-BE-447 (9): the edge-slack rows the audit's ledger will leave unjudged are not the gate's to count.
                sideUnjudgedIds    : { File diff -> AuditAutomationSupport.unjudgedBySide(ec, automation, auditChecks, window, diff, file1Source, file2Source) },
                // DAR-BE-320: each side's extract count (the share gate) and the scope (the lookup's id kind).
                file1RecordCount   : file1Result?.recordCount instanceof Number ? file1Result.recordCount : null,
                file2RecordCount   : file2Result?.recordCount instanceof Number ? file2Result.recordCount : null,
                compareScopeId     : normalize(readField(automation, "compareScopeId")),
                // The RUN OWNER's tenant, never the session's: the scheduler authenticates as
                // anonymous _NA_, which belongs to no tenant, so a session-derived value would
                // resolve the wrong source config (the 2026-07-31 scheduled-automation failure).
                runOwnerUserGroupId: normalize(readField(automation, "companyUserGroupId")),
                // Routed through the single audited dispatch seam rather than opening its own
                // disableAuthz site (DisableAuthzRatchetTest pins the count exactly).
                dispatcher         : AutomationExecutionSupport.internalDispatcher(ec),
                // The SAME defaults the extractor resolved for this execution. An API source keeps no
                // config id of its own (see RunVerificationSupport.resolveSourceConfigId), so without
                // these the lookup resolves nothing on exactly the OMS/Shopify runs it exists for.
                runConfigDefaults  : runConfigDefaultsOf(executionParams),
        ])
    }

    /**
     * The return-presence pass on the scheduled path — the grace/window-edge gate, cancellation-refund
     * suppression and superseded-sibling suppression that an OMS_RETURNS/SHOPIFY_RETURN_REFS run needs.
     *
     * <p>Interactive-only until 2026-08-27. A scheduled returns run therefore published raw compare
     * counts where an interactive rerun of the same window published corrected ones — the same class
     * of split as the missing-diff pass, on the runs where it matters most.</p>
     *
     * <p>Every resolution decision lives in RunVerificationSupport's prepareReturnPresencePass,
     * shared with {@code runSavedRunDiff.groovy}, so the two entry points cannot drift apart again;
     * since DAR-OPS-029 S99-044 its step, settle and count fold are there too (runReturnPresencePass).
     * What stays here is the kill switch and this path's handles. Returns whether the pass actually ran. Best-effort throughout: nothing here may
     * fail a run that has already produced a complete compare.</p>
     */
    protected static boolean verifyReturnPresenceIfEnabled(def ec, def automation, def file1Source, def file2Source,
                                                           Map file1Result, Map file2Result,
                                                           Map<String, Object> reconcileResult,
                                                           String runResultId, Map stepCtx,
                                                           Map<String, Object> window = null,
                                                           Map<String, Object> executionParams = null) {
        if (!isMissingDiffVerificationEnabled()) return false
        String file1Label = normalize(reconcileResult?.file1Label) ?: "file1"
        String file2Label = normalize(reconcileResult?.file2Label) ?: "file2"
        // DAR-OPS-029 S99-044: the pass, its STAGE_VERIFY_RETURNS step, the settle and the count fold are RunVerificationSupport's,
        // called identically by runSavedRunDiff. The RUN OWNER's tenant, never the session's (the scheduler authenticates as _NA_).
        return RunVerificationSupport.runReturnPresencePass([
                ec                 : ec,
                runResultId        : runResultId,
                stepCtx            : stepCtx,
                serviceResult      : reconcileResult,
                alertRun           : AutomationExecutionSupport.checkAlertRun(automation, runResultId),
                diffFile           : { AutomationExecutionSupport.resolveDiffFile(ec, reconcileResult) },
                sides              : [[source: file1Source, extractResult: file1Result, label: file1Label],
                                      [source: file2Source, extractResult: file2Result, label: file2Label]],
                file1Label         : file1Label,
                file2Label         : file2Label,
                windowStartMillis  : windowEdgeMillis(window, "Start"),
                runOwnerUserGroupId: normalize(readField(automation, "companyUserGroupId")),
                dispatcher         : AutomationExecutionSupport.internalDispatcher(ec),
                runConfigDefaults  : runConfigDefaultsOf(executionParams),
        ])
    }

    /**
     * The exchange-pair pass on the scheduled path: Shopify exchange orders that never reached OMS.
     *
     * <p>Same shape as {@link #verifyReturnPresenceIfEnabled}, over
     * {@code RunVerificationSupport.runExchangePairPass}. This pass APPENDS rows the compare never
     * found, so its fold moves counts up rather than down.</p>
     */
    protected static boolean verifyExchangePairsIfEnabled(def ec, def automation, def file1Source, def file2Source,
                                                          Map file1Result, Map file2Result,
                                                          Map<String, Object> reconcileResult,
                                                          String runResultId, Map stepCtx,
                                                          Map<String, Object> window = null,
                                                          Map<String, Object> executionParams = null) {
        if (!isMissingDiffVerificationEnabled()) return false
        String file1Label = normalize(reconcileResult?.file1Label) ?: "file1"
        String file2Label = normalize(reconcileResult?.file2Label) ?: "file2"
        // DAR-OPS-029 S99-044: the pass, its STAGE_VERIFY_EXCHANGE step, the settle and the fold are RunVerificationSupport's.
        return RunVerificationSupport.runExchangePairPass([
                ec                 : ec,
                runResultId        : runResultId,
                stepCtx            : stepCtx,
                serviceResult      : reconcileResult,
                alertRun           : AutomationExecutionSupport.checkAlertRun(automation, runResultId),
                diffFile           : { AutomationExecutionSupport.resolveDiffFile(ec, reconcileResult) },
                sides              : [[source: file1Source, extractResult: file1Result, label: file1Label, fileSide: AutomationExecutionSupport.FILE_SIDE_1],
                                      [source: file2Source, extractResult: file2Result, label: file2Label, fileSide: AutomationExecutionSupport.FILE_SIDE_2]],
                windowStartMillis  : windowEdgeMillis(window, "Start"),
                windowEndMillis    : windowEdgeMillis(window, "End"),
                runOwnerUserGroupId: normalize(readField(automation, "companyUserGroupId")),
                dispatcher         : AutomationExecutionSupport.internalDispatcher(ec),
                runConfigDefaults  : runConfigDefaultsOf(executionParams),
        ])
    }

    /**
     * The run's reporting-window start or end ("Start"/"End") as epoch millis: the child window's, else the whole window's. Null
     * means this run has no window, which degrades the passes to grace-only behaviour, as for a saved run with no window.
     */
    private static Long windowEdgeMillis(Map<String, Object> window, String edge) {
        Object at = window?.get("childWindow${edge}Date".toString()) ?: window?.get("window${edge}Date".toString())
        if (at instanceof java.util.Date) return ((java.util.Date) at).time
        if (at instanceof Number) return ((Number) at).longValue()
        return null
    }

    /** The config defaults the extractor resolved for this execution, which an API source's lookups need (no id of its own). */
    private static Map<String, Object> runConfigDefaultsOf(Map executionParams) {
        return executionParams?.get("sourceExtractorConfigDefaults") instanceof Map ?
                (Map<String, Object>) executionParams.get("sourceExtractorConfigDefaults") : null
    }
}
