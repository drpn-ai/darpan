package darpan.facade.reconciliation

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.readOptionalString

/**
 * DAR-BE-400 (S18 DUP, "compare/extract params"): the COMPARE stage's call, as both run paths send it. runSavedRunDiff and
 * AutomationExecutionSupport each built the reconcile/evaluate#RuleSetCompareScope parameters on their own, and the copies
 * drifted (a side's location and type fallbacks on one path only). The shared part is built here once: the rule set, the
 * scope and each side's read. What only one path has (the flowchart's include-ids, an audit window's examined keys, the
 * side labels, Keep, the Spark app name) comes in as extras.
 */
class RunCompareStep {
    static final String COMPARE_SERVICE = "reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope"
    static final String EVALUATE_SERVICE = "reconciliation.ReconciliationCoreServices.evaluate#RuleSetCompareScope"

    /**
     * The compare's parameters, nulls dropped. A null file2Result is an evaluate: FILE_1 alone. A side's location is its
     * read's file (else its data-manager path); its file type and schema are the read's, else its source row's when that row defines them
     * (a saved run's source and a scheduled run's are different shapes; an entity value throws on a field it lacks).
     */
    static Map<String, Object> params(Object ruleSetId, Object compareScopeId, Map file1Result, def file1Source,
            Map file2Result, def file2Source, Map extras) {
        Map<String, Object> out = [ruleSetId: normalize(ruleSetId), compareScopeId: normalize(compareScopeId)] as Map<String, Object>
        putSide(out, "file1", file1Result, file1Source)
        if (file2Result != null) putSide(out, "file2", file2Result, file2Source)
        if (extras) out.putAll(extras)
        return out.findAll { it.value != null } as Map<String, Object>
    }

    /** The service a run's compare calls: an evaluate when there is no second side. */
    static String serviceFor(Map file2Result) { return file2Result == null ? EVALUATE_SERVICE : COMPARE_SERVICE }

    private static void putSide(Map<String, Object> out, String side, Map result, def source) {
        out.put("${side}Location".toString(), result?.fileLocation ?: result?.dataManagerPath)
        out.put("${side}Name".toString(), result?.fileName)
        out.put("${side}FileTypeEnumId".toString(), result?.fileTypeEnumId ?: readOptionalString(source, "fileTypeEnumId"))
        out.put("${side}SchemaFileName".toString(), result?.schemaFileName ?: readOptionalString(source, "schemaFileName"))
    }
}
