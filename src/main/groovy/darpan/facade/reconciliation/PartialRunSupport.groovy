package darpan.facade.reconciliation

/**
 * DAR-BE-415 (Aditi 2026-12-09: "unchecked records is a error and should be reported"). Whether a run, or one of its steps,
 * finished with records left unchecked, and so ends AUT_STAT_PARTIAL rather than SUCCESS.
 *
 * <p>Decided only from what DAR-BE-447 (4) and DAR-BE-156 already note for the audit: a verify pass's gaps on the compare
 * result (VerificationGaps.KEY, uncheckedBySide) and a side's re-check failure (its result's recheckFailure). The audit reads
 * the same two as AUDSR_PARTIAL, so a run never reads PARTIAL beside a check that ran clean, or the reverse
 * (PartialRunStatusTests guards it). Skips Aditi ruled are not partial (a key of several fields, DRP-149; an audit's 5% gate,
 * DAR-BE-351; a pass switched off) note nothing, so they stay SUCCESS.</p>
 *
 * <p>The client's card never says why (errors and warnings go to Darpan's alerts room only); it reads "not cleanly". The
 * alerts room gets {@link #alertLine}.</p>
 */
class PartialRunSupport {

    /** The order a status wins in when several meet: the first present is the run's. */
    static final List<String> ROLLUP_ORDER = [RunObservability.STATUS_FAILED, RunObservability.STATUS_CANCELLED,
                                              RunObservability.STATUS_PARTIAL, RunObservability.STATUS_SUCCESS,
                                              RunObservability.STATUS_NO_DATA].asImmutable()

    private static final List<String> SIDES = ["FILE_1", "FILE_2", "ANY"].asImmutable()

    /** Whether the run left records unchecked: a verify pass's gap on the compare result, or a side whose re-check failed. */
    static boolean isPartial(Map compareResult, Map file1Result = null, Map file2Result = null) {
        return !reasons(compareResult, file1Result, file2Result).isEmpty()
    }

    /** Every reason the run left records unchecked, each once, in side order (FILE_1, FILE_2, then every side), re-checks last. */
    static List<String> reasons(Map compareResult, Map file1Result = null, Map file2Result = null) {
        LinkedHashSet<String> out = new LinkedHashSet<String>()
        Object gaps = compareResult?.get(VerificationGaps.KEY)
        if (gaps instanceof Map) SIDES.each { String side -> (((Map) gaps).get(side) ?: []).each { if (it) out.add(it.toString()) } }
        [file1Result, file2Result].each { Map side ->
            String failure = side?.get("recheckFailure")?.toString()?.trim()
            if (failure) out.add(failure)
        }
        return out as List<String>
    }

    /** The status a run that ended `status` takes: a SUCCESS that left records unchecked is PARTIAL; any other stands. */
    static String finishedStatus(String status, boolean partial) {
        return status == RunObservability.STATUS_SUCCESS && partial ? RunObservability.STATUS_PARTIAL : status
    }

    /** The first of ROLLUP_ORDER among statuses; null when none is one of them. */
    static String rollup(Collection<String> statuses) {
        return ROLLUP_ORDER.find { statuses?.contains(it) }
    }

    /**
     * A verify pass's step: PARTIAL when it left records unchecked, or failed and the run went on (Aditi: a contained step
     * failure reads PARTIAL; FAILED is for a step that stopped the run). Its failure noted a gap, so the run is PARTIAL too.
     */
    static String passStatus(boolean leftUnchecked, boolean failed) {
        return leftUnchecked || failed ? RunObservability.STATUS_PARTIAL : RunObservability.STATUS_SUCCESS
    }

    /** The re-check step (DAR-BE-156): a re-check that could not read the older findings leaves them unchecked; the run goes on. */
    static String recheckStatus(boolean failed) {
        return failed ? RunObservability.STATUS_PARTIAL : RunObservability.STATUS_SUCCESS
    }

    /** The alerts room's error line for a partial run (one per run, beside its warnings), or null when nothing was left unchecked. */
    static String alertLine(String tenantLabel, String runName, List<String> reasons) {
        List<String> why = (reasons ?: []).findAll { it?.trim() }.collect { it.trim() }
        if (!why) return null
        return "Error · ${tenantLabel} · ${runName}: records were left unchecked. ${why.join(' ')}".toString()
    }
}
