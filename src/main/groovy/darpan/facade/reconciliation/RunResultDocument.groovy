package darpan.facade.reconciliation

import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.core.ReconciliationServices
import org.apache.spark.sql.Dataset

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-400 OC-B (Aditi 2026-11-29): the run's result document, one writer for both run paths. runSavedRunDiff and
 * AutomationExecutionSupport each wrote it with their own metadata, and the copies drifted: a scheduled run's document had
 * no savedRunName (so Cmd+K labelled it with its file name and could not find it by the run's name), a manual one had no
 * objectType, and only one dropped empty keys. The metadata is now one base, empty keys dropped, plus each path's extras
 * as given (a scheduled run's automation and window; an upload's DAR-BE-400b keys).
 */
class RunResultDocument {

    /** Writes the document beside the run's other artifacts; returns writeDiffDatasetOutput's diffLocation and diffFileName. */
    static Map<String, Object> write(def ec, Object diffDf, String location, String runToken, Map base, Map extras, Map summary,
            List validationErrors, List processingWarnings) {
        Map<String, Object> metadata = [timestamp: ReconciliationServices.formatMetadataTimestamp(ec.user.nowTimestamp)] as Map<String, Object>
        (base ?: [:]).each { k, v -> if (v != null && !(v instanceof CharSequence && !normalize(v))) metadata.put(k as String, v) }
        if (extras) metadata.putAll(extras)
        return ReconciliationServices.writeDiffDatasetOutput(ec, (Dataset) diffDf, location,
                DataManagerSupport.runArtifactFileName(runToken, "result", "result.json"), "${runToken}-diff.json".toString(), metadata,
                summary, (List) (validationErrors ?: []), (List) (processingWarnings ?: []))
    }

    /**
     * A rule-set saved run's name, as the Run button shows it (its rule set's name, else its id), read as the run's own tenant:
     * a scheduled run has no active tenant, so the owner is compared in Groovy (TenantScopedFinder.findOneOwnedByTenant; Moqui
     * drops a tenant condition beside a full primary key). Null for an id another tenant owns or none has.
     */
    static String savedRunName(def ec, Object ruleSetId, Object tenantId) {
        def ruleSet = TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.RULE_SET, "ruleSetId", ruleSetId, tenantId,
                "DAR-BE-400 OC-B: a scheduled run's document names its saved run, read as the automation's own tenant")
        return ruleSet == null ? null : (normalize(ruleSet.ruleSetName) ?: normalize(ruleSet.ruleSetId))
    }
}
