package darpan.migration

import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantScopedFinder
import groovy.transform.CompileDynamic
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-385 (Aditi 2026-12-09, option A): marks the run rows whose result file is already gone. The result purge and single
 * deletes removed files but kept their rows, path still set; the run list, which used to walk the files, left those rows out
 * because the file was not there. The list now pages run rows in the database and leaves out a row marked
 * {@code resultRemovedDate}, which the purge and the delete set from now on. This marks the rows from before.
 *
 * <p>A row is marked when it names a result path under the data manager and no file is there. Left alone: a row whose file is
 * there; a live row (pending or running: its file may not be written yet); a row whose path is a bare file name (the legacy
 * flat layout, whose folder depends on the tenant), counted in the report. The dry run counts per tenant and changes
 * nothing. Idempotent: a second run marks nothing.</p>
 */
@CompileDynamic
class RunResultRemovedFiles {
    private static final Logger logger = LoggerFactory.getLogger(RunResultRemovedFiles.class)
    private static final String REASON = "migration RUN_RESULT_REMOVED_FILES (DAR-BE-385): every tenant's run rows, each marked by its own id"
    static final List<String> LIVE_STATUSES = ["AUT_STAT_PENDING", "AUT_STAT_RUNNING"]

    static Map run(def ec, boolean dryRun) {
        List<String> gone = []
        Map<String, Integer> gonePerTenant = new TreeMap<>()
        int present = 0, live = 0, bare = 0
        TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT, REASON)
                .condition("resultRemovedDate", null)
                .condition("resultDataManagerPath", EntityCondition.NOT_EQUAL, null)
                .selectField("reconciliationRunResultId").selectField("companyUserGroupId")
                .selectField("statusEnumId").selectField("resultDataManagerPath")
                .useCache(false).list().each { row ->
            if (normalize(row.statusEnumId) in LIVE_STATUSES) { live++; return }
            String relative = DataManagerSupport.relativeStamp(ec, row.resultDataManagerPath)
            if (!relative?.contains("/")) { bare++; return }
            File file = DataManagerSupport.resolveDataManagerFile(ec, relative, false)
            if (file != null && file.exists() && file.isFile()) { present++; return }
            gone.add(row.reconciliationRunResultId as String)
            String tenant = normalize(row.companyUserGroupId) ?: "(no tenant)"
            gonePerTenant[tenant] = (gonePerTenant[tenant] ?: 0) + 1
        }

        long marked = 0L
        if (!dryRun && gone) {
            Timestamp now = ec.user.nowTimestamp as Timestamp
            gone.collate(500).each { List<String> batch ->
                marked += (TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT, REASON)
                        .condition("reconciliationRunResultId", "in", batch).condition("resultRemovedDate", null)
                        .updateAll([resultRemovedDate: now]) ?: 0) as long
            }
        }

        String verb = dryRun ? "Would mark" : "Marked"
        List<String> messages = ["${verb} ${dryRun ? gone.size() : marked} run row(s) removed: their result file is gone".toString()]
        gonePerTenant.each { String tenant, Integer n -> messages.add("  ${tenant}: ${n}".toString()) }
        messages.add("Left alone: ${present} with their file, ${live} live, ${bare} with a bare file name (legacy flat layout)".toString())
        messages.each { logger.info("RUN_RESULT_REMOVED_FILES{}: {}", dryRun ? " (dry run)" : "", it) }
        return [marked: dryRun ? 0L : marked, wouldMark: gone.size(), present: present, live: live, bare: bare, messages: messages]
    }
}
