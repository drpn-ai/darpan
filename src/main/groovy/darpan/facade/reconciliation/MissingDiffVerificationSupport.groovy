package darpan.facade.reconciliation

import darpan.reconciliation.core.ReconciliationServices
import groovy.json.JsonSlurper

/**
 * Verification pass over a ruleset diff document: rows reported missing in a lookup-capable side
 * (connector declares a lookupServiceName) are rechecked against that side's primary datastore via
 * a point lookup; rows the lookup confirms present are bulk-export index-skew false positives and
 * are removed, with summary counts adjusted and an audit note appended to the artifact's
 * processingWarnings.
 *
 * Failure posture is strictly conservative: a failed or skipped lookup never reclassifies anything —
 * the document is left untouched and the caller gets a warning. A row is only removed when the
 * source of record itself confirmed the id exists.
 *
 * Streams the {@link darpan.reconciliation.core.ReconciliationServices#writeDiffDatasetOutput}
 * line-oriented format (one JSON row per line inside {@code "differences":[}) instead of parsing the
 * whole document — diff files reach GB scale (see the OutputDescriptorSupport OOM fix), so only one
 * row is ever held at a time. {@code MissingDiffVerificationSupportTests} locks the format coupling.
 */
class MissingDiffVerificationSupport {

    /** DAR-BE-320 (Aditi 2026-11-19): a lookup is a last resort, justified only when roughly 1-5% of the
     *  records need a follow-up. A side is looked up only when the rows reported missing in it are at
     *  most this percent of the records checked against it (the other side's records); above that the
     *  read or the pairing is wrong, and looking up would only spend the source API's budget on it.
     *  A connector may set its own gate (SourceSystemConnector.lookupMaxShare). */
    static final int DEFAULT_MAX_LOOKUP_SHARE = 5

    /** Opening phrase of this pass's audit sentence. Classified at the notification layer
     *  (TenantNotificationSupport.partitionAuditNotes) so a successful verification is reported as a
     *  note, not as a run issue. This pass's real warnings open with "Verification lookup for …". */
    static final String AUDIT_NOTE_PREFIX = "Verification pass: "

    /** DRP-200: above the gate the pass cannot tell why rows are missing, so it names both causes and
     *  picks neither (a daily returns run read NetSuite RMAs by modified date and HotWax returns by entry
     *  date; the old "bulk-export index gap" guess sent people to a read that had no gap). */
    private static String overShareCauses(String label) {
        return "Either the two reads cover different windows or date fields, or the read of ${label} misses records.".toString()
    }

    /** Joins a lookup result's errors for a warning, matching the failure branch's phrasing. */
    private static String lookupErrorsOf(Map lookupResult) {
        List errors = lookupResult?.errors instanceof List ? (List) lookupResult.errors : []
        return errors ? errors.join("; ") : ""
    }

    /** side (FILE_1 / FILE_2) -> positive number; any other key or value is left out. */
    private static Map<String, Long> positiveNumbersBySide(Object raw) {
        Map<String, Long> out = [:]
        ((raw instanceof Map ? (Map) raw : [:]) as Map).each { Object side, Object value ->
            String key = side?.toString()
            if (key in SIDES && value instanceof Number && ((Number) value).longValue() > 0L) out.put(key, ((Number) value).longValue())
        }
        return out
    }

    private static final List<String> SIDES = [DiffDocumentStreamSupport.FILE_1, DiffDocumentStreamSupport.FILE_2]

    // The document's line shapes, and the read and rewrite passes over them, live in
    // DiffDocumentStreamSupport, shared with the return-presence and conclude passes.

    /**
     * args:
     *   diffFile     : File — diff document in writeDiffDatasetOutput format (required)
     *   file1Label   : String, file2Label : String — side labels as written into the document, for the words only
     *   sideLookups  : Map side (FILE_1 / FILE_2) -> Closure(List<String> ids) returning
     *                  [ok, foundIds, missingIds, errors] (the lookup service contract)
     *   sideCheckedCounts : Map side -> how many records were checked against that side (the other side's record
     *                  count). A side without one is not looked up (fail closed).
     *   sideMaxShares : optional Map side -> percent gate, default {@link #DEFAULT_MAX_LOOKUP_SHARE}.
     *                  A side over ITS OWN gate contributes nothing and must never disable a sibling
     *                  side that is under its.
     *   sideUnjudgedIds : optional Map side -> ids of rows missing in that side that the audit's ledger leaves
     *                  unjudged (DAR-BE-447 (9): the edge-slack rows only the other system holds, dated before the
     *                  recent OMS read could have their twin). They are neither looked up nor counted: the side's
     *                  checked count drops by them too, as they were never checked against it.
     *   sideIdNormalizers : optional Map side -> the compare's id normalizer for that side. On a CASE_FOLD side the
     *                  diff holds lowercased ids, so the lookup's found and unresolved ids are folded before they are
     *                  matched (OC248): a source that answers in its own case ("ABC-1" for "abc-1") still settles the row.
     *   auditRun     : true for an audit's window (DAR-BE-351): only there does the gate skip a side. Any
     *                  other run looks up every row its read left missing and says the share as a note.
     *
     * R1 (OC96): a row's side is the compare's own (DiffDocumentStreamSupport.missingSide: its diffType first, a label only
     * when the two differ). A row nothing can settle is never looked up or removed, so two sides of one system are each
     * verified against their own lookup. The summary drops by the rows actually removed.
     *
     * returns [performed, rewritten, checkedCount, removedCount, confirmedMissingCount, unresolvedCount,
     *          removedMissingInFile1, removedMissingInFile2, warnings, auditNote, sideOutcomes (side -> outcome)]
     */
    /** An id a lookup answered, as the diff spells it: trimmed, and lowercased on a CASE_FOLD side (OC248). */
    private static String answeredId(Map<String, Object> sideInfo, Object id) {
        String value = id?.toString()?.trim()
        return value && sideInfo.caseFold == true ? value.toLowerCase(Locale.ROOT) : value
    }

    static Map<String, Object> verifyMissingDiffs(Map<String, Object> args) {
        File diffFile = (File) args.diffFile
        Map<String, Long> checkedCountBySide = positiveNumbersBySide(args.sideCheckedCounts)
        Map<String, Long> maxShareBySide = positiveNumbersBySide(args.sideMaxShares)
        Map<String, Set<String>> unjudgedIdsBySide = [:]
        ((Map) (args.sideUnjudgedIds ?: [:])).each { Object side, Object ids ->
            if (side?.toString() in SIDES && ids instanceof Collection && ids) {
                unjudgedIdsBySide.put(side.toString(), ((Collection) ids).collect { it?.toString() } as Set<String>)
            }
        }
        Map<String, Integer> unjudgedCountBySide = [:].withDefault { 0 }
        List<String> warnings = []
        // OC97b: a lookup's own words (exception text, service errors) go to Darpan's alerts room through the caller
        // (RunVerificationSupport), never into warnings, which reach the result document and the client's notification.
        List<String> failureDetails = []
        Map<String, Object> inert = [performed: false, rewritten: false, checkedCount: 0, removedCount: 0,
                confirmedMissingCount: 0, unresolvedCount: 0, removedMissingInFile1: 0, removedMissingInFile2: 0,
                lookupFailed: false, warnings: warnings, auditNote: null, failureDetails: failureDetails] as Map<String, Object>

        Map<String, Map<String, Object>> sides = new LinkedHashMap<>()
        ((Map) (args.sideLookups ?: [:])).each { Object side, Object lookup ->
            String key = side?.toString()
            if (key in SIDES && lookup instanceof Closure) {
                String label = (key == DiffDocumentStreamSupport.FILE_1 ? args.file1Label : args.file2Label)?.toString() ?: key
                boolean caseFold = "CASE_FOLD" == ((Map) (args.sideIdNormalizers ?: [:])).get(key)?.toString()
                sides.put(key, [label: label, lookup: lookup, caseFold: caseFold] as Map<String, Object>)
            }
        }
        if (!sides || diffFile == null || !diffFile.isFile()) return inert

        // Pass 1 — collect candidate ids per lookup-capable side, one row in memory at a time.
        JsonSlurper slurper = new JsonSlurper()
        Map<String, Set<String>> candidateIdsBySide = [:].withDefault { new LinkedHashSet<String>() }
        // DRP-149: a compare_id holds the delimiter only on a composite key (CompareDatasetSupport refuses it in a field)
        Set<String> compositeSides = new HashSet<>()
        DiffDocumentStreamSupport.DiffRowScan scan = DiffDocumentStreamSupport.forEachMissingRowBySide(diffFile, slurper) { Map row, String side ->
            String rowId = DiffDocumentStreamSupport.rowIdOf(row)
            if (!rowId || !side || !sides.containsKey(side)) return
            if (unjudgedIdsBySide.get(side)?.contains(rowId)) {
                unjudgedCountBySide.put(side, unjudgedCountBySide.get(side) + 1)
                return
            }
            candidateIdsBySide.get(side).add(rowId)
            if (rowId.contains(ReconciliationServices.COMPOSITE_KEY_DELIMITER)) compositeSides.add(side)
        }
        if (!scan.headerFound) {
            warnings.add("Verification pass skipped: diff document has no differences section.")
            return inert
        }
        if (!scan.complete) {
            warnings.add("Verification pass skipped: ${scan.problem()} Nothing was looked up.".toString())
            return inert
        }

        // Dispatch the point lookups. foundIds = verified present in the side that reported them
        // missing -> false positives to remove. Anything else (failure, over its gate) removes nothing.
        boolean performed = false
        boolean lookupFailed = false
        int checkedCount = 0
        int confirmedMissingCount = 0
        int unresolvedCount = 0
        Map<String, Set<String>> removeIdsBySide = [:]
        // DAR-BE-320 phase 1b: what happened on each side, for the audit's read report (AuditSourceRead.lookupJson).
        Map<String, Map<String, Object>> sideOutcomes = [:]
        List<String> auditSentences = []
        sides.each { String side, Map<String, Object> sideInfo ->
            Set<String> candidates = candidateIdsBySide.containsKey(side) ? candidateIdsBySide.get(side) : (Set<String>) null
            if (!candidates) return
            // `return` skips THIS side only — a side over its own gate must not suppress a sibling that
            // is under its, since the two sides are different systems with different completeness guarantees.
            Long checked = checkedCountBySide.get(side)
            // DAR-BE-447 (9): rows the ledger leaves unjudged were never checked against this side either.
            int unjudged = unjudgedCountBySide.get(side)
            if (checked != null && unjudged > 0) checked = Math.max(0L, checked - unjudged)
            long gate = maxShareBySide.containsKey(side) ? maxShareBySide.get(side) : (long) DEFAULT_MAX_LOOKUP_SHARE
            Map<String, Object> outcome = [candidates: candidates.size(), checkedAgainst: checked, maxSharePercent: gate,
                                           lookedUp: 0, found: 0] as Map<String, Object>
            if (unjudged > 0) outcome.unjudged = unjudged
            sideOutcomes.put(side, outcome)
            String label = sideInfo.label as String
            // DRP-149 (Aditi 2026-12-05: "Skip, no partial"): a lookup by one id cannot answer a key of several fields, and
            // finding the id alone proves nothing about the pair. Not looked up, not "unchecked": the read's answer stands.
            if (compositeSides.contains(side)) {
                outcome.skipped = "COMPOSITE_KEY"
                warnings.add("Verification pass skipped for ${label}: its records are keyed on more than one field, which a lookup by one id cannot answer; ${candidates.size()} missing difference(s) stay as the read reported them.".toString())
                return
            }
            if (checked == null) {
                outcome.skipped = "NO_COUNT"
                outcome.unchecked = candidates.size()
                warnings.add("Verification pass skipped for ${label}: the run did not say how many records were checked against it, so ${candidates.size()} missing difference(s) were not looked up.".toString())
                return
            }
            long maxShare = gate
            if (candidates.size() * 100L > maxShare * checked) {
                // DAR-BE-351 (Aditi): "The 5% rule is mainly for audits. Since they do large extracts". Any other run
                // clears its doubts by looking up, and still says the read left too much to look up.
                if (args.auditRun == true) {
                    outcome.skipped = "OVER_SHARE"
                    warnings.add("Verification pass skipped for ${label}: ${candidates.size()} of ${checked} records are reported missing there, above the ${maxShare}% a lookup is for, so nothing was looked up. ${overShareCauses(label)}".toString())
                    return
                }
                outcome.overShare = true
                auditSentences.add("${AUDIT_NOTE_PREFIX}${candidates.size()} of ${checked} records were reported missing in ${label}, above the ${maxShare}% a read should leave; all were looked up. ${overShareCauses(label)}".toString())
            }
            List<String> ids = new ArrayList<>(candidates)
            Map lookupResult
            try {
                // DAR-BE-447 (4): a lookup that throws or does not answer is asked once more.
                lookupResult = VerificationGaps.retryOnce { ((Closure) sideInfo.lookup).call(ids) }
            } catch (Exception e) {
                lookupResult = [ok: false, errors: [e.message ?: e.class.simpleName]]
            }
            performed = true
            checkedCount += ids.size()
            outcome.lookedUp = ids.size()
            if (!(lookupResult?.ok)) {
                lookupFailed = true
                List errors = lookupResult?.errors instanceof List ? (List) lookupResult.errors : []
                warnings.add("Verification lookup for ${label} failed; ${ids.size()} missing differences left as reported.".toString())
                if (errors) failureDetails.add("Verification lookup for ${label}: ${errors.join('; ')}".toString())
                outcome.failed = true
                outcome.unchecked = ids.size()
                return
            }
            Set<String> found = new LinkedHashSet<String>()
            (lookupResult.foundIds instanceof List ? (List) lookupResult.foundIds : []).each { Object id ->
                String value = answeredId(sideInfo, id)
                if (value) found.add(value)
            }
            // DAR-BE-036: a lookup may now answer for only SOME of the ids it was handed — one
            // chunk can fail while its siblings succeed. Ids it never reached are UNKNOWN, and folding
            // them into confirmedMissing would report a blind spot as evidence of absence, which is
            // precisely the failure the pending-return probe caught in August. A lookup that does not
            // report unresolvedIds strands nothing, so this stays inert for every other side.
            Set<String> unresolved = new LinkedHashSet<String>()
            (lookupResult.unresolvedIds instanceof List ? (List) lookupResult.unresolvedIds : []).each { Object id ->
                String value = answeredId(sideInfo, id)
                if (value && ids.contains(value)) unresolved.add(value)
            }
            // DAR-BE-447 (4): ids the lookup could not reach are asked once more; what it answers for now counts.
            if (unresolved) {
                Map again = null
                try {
                    again = (Map) ((Closure) sideInfo.lookup).call(new ArrayList<String>(unresolved))
                } catch (Exception e) {
                    again = null
                }
                if (again?.ok) {
                    Set<String> asked = new LinkedHashSet<String>(unresolved)
                    Set<String> stillUnresolved = new LinkedHashSet<String>()
                    (again.unresolvedIds instanceof List ? (List) again.unresolvedIds : []).each { Object id ->
                        String value = answeredId(sideInfo, id)
                        if (value && asked.contains(value)) stillUnresolved.add(value)
                    }
                    (again.foundIds instanceof List ? (List) again.foundIds : []).each { Object id ->
                        String value = answeredId(sideInfo, id)
                        if (value && asked.contains(value)) found.add(value)
                    }
                    lookupResult = again.errors ? again : lookupResult
                    unresolved = stillUnresolved
                }
            }
            Set<String> removable = ids.findAll { found.contains(it) } as Set<String>
            outcome.found = removable.size()
            unresolved.removeAll(removable)
            int confirmedMissingHere = ids.size() - removable.size() - unresolved.size()
            confirmedMissingCount += confirmedMissingHere
            unresolvedCount += unresolved.size()
            if (unresolved) outcome.unchecked = unresolved.size()
            if (unresolved) {
                warnings.add("Verification lookup for ${label} could not be checked for ${unresolved.size()} of ${ids.size()} missing difference(s); those are left as reported.".toString())
                String details = lookupErrorsOf(lookupResult)
                if (details) failureDetails.add("Verification lookup for ${label}: ${details}".toString())
            }
            if (removable) {
                removeIdsBySide.put(side, removable)
                auditSentences.add("${AUDIT_NOTE_PREFIX}${removable.size()} of ${ids.size()} 'missing in ${label}' difference(s) confirmed present in ${label} by point lookup and removed; ${confirmedMissingHere} confirmed missing${unresolved ? ", ${unresolved.size()} unchecked" : ""}.".toString())
            }
        }

        String auditNote = auditSentences ? auditSentences.join(" ") : null
        if (!removeIdsBySide) {
            return [performed: performed, rewritten: false, checkedCount: checkedCount, removedCount: 0,
                    confirmedMissingCount: confirmedMissingCount, unresolvedCount: unresolvedCount,
                    removedMissingInFile1: 0, removedMissingInFile2: 0,
                    lookupFailed: lookupFailed, warnings: warnings, auditNote: auditNote, sideOutcomes: sideOutcomes,
                    failureDetails: failureDetails] as Map<String, Object>
        }

        // Pass 2 — remove the confirmed rows by side; the summary drops by the rows actually removed.
        Map<String, Long> keptByBucket = [:]
        Map<String, Integer> dropped = DiffDocumentStreamSupport.removeMissingRowsBySide(diffFile, ".verify-tmp", removeIdsBySide, auditNote, keptByBucket)
        int removedMissingInFile1 = dropped.get(DiffDocumentStreamSupport.FILE_1) ?: 0
        int removedMissingInFile2 = dropped.get(DiffDocumentStreamSupport.FILE_2) ?: 0

        return [performed: true, rewritten: true, checkedCount: checkedCount, removedCount: removedMissingInFile1 + removedMissingInFile2,
                confirmedMissingCount: confirmedMissingCount, unresolvedCount: unresolvedCount,
                removedMissingInFile1: removedMissingInFile1,
                removedMissingInFile2: removedMissingInFile2, lookupFailed: lookupFailed,
                warnings: warnings, auditNote: auditNote, sideOutcomes: sideOutcomes, failureDetails: failureDetails,
                keptByBucket: keptByBucket] as Map<String, Object>
    }
}
