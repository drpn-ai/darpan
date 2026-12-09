package darpan.migration

import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.OutputPathSupport
import groovy.io.FileType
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
 *
 * <p>Both runs also report, and change nothing for, two facts the release needs and no one can read on prod by SQL: the
 * result files under reconciliation-runs/ that no run row names (the new list no longer shows them; a search and a saved
 * run's delete still find them), counted by the owner of their run folder; and whether the index the list pages by
 * ({@value #TENANT_LIST_INDEX}) is on the table. Moqui creates an entity's indexes only with its table.</p>
 */
@CompileDynamic
class RunResultRemovedFiles {
    private static final Logger logger = LoggerFactory.getLogger(RunResultRemovedFiles.class)
    private static final String REASON = "migration RUN_RESULT_REMOVED_FILES (DAR-BE-385): every tenant's run rows, each marked by its own id"
    static final List<String> LIVE_STATUSES = ["AUT_STAT_PENDING", "AUT_STAT_RUNNING"]
    static final String TENANT_LIST_INDEX = "RECRES_TENANT_CREATED"
    static final List<String> TENANT_LIST_INDEX_FIELDS = ["companyUserGroupId", "createdDate"].asImmutable()
    static final String NO_RUN_ROW = "(no run row for this run)"

    static Map run(def ec, boolean dryRun) {
        List<String> gone = []
        Map<String, Integer> gonePerTenant = new TreeMap<>()
        int present = 0, live = 0, bare = 0
        Set<String> named = new HashSet<>()
        Map<String, Set<String>> runFolderOwners = [:]
        // Marked rows too: a file a marked row names is not an orphan.
        TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT, REASON)
                .condition("resultDataManagerPath", EntityCondition.NOT_EQUAL, null)
                .selectField("reconciliationRunResultId").selectField("companyUserGroupId").selectField("savedRunId")
                .selectField("statusEnumId").selectField("resultDataManagerPath").selectField("resultRemovedDate")
                .useCache(false).list().each { row ->
            String relative = DataManagerSupport.relativeStamp(ec, row.resultDataManagerPath)
            if (relative) named.add(relative)
            String runFolder = normalize(row.savedRunId)
            if (runFolder) runFolderOwners.computeIfAbsent(runFolder) { new TreeSet<String>() }.add(normalize(row.companyUserGroupId) ?: "(no tenant)")
            if (row.resultRemovedDate != null) return
            if (normalize(row.statusEnumId) in LIVE_STATUSES) { live++; return }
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
        Map<String, Integer> orphansPerOwner = resultFilesNoRowNames(ec, named, runFolderOwners)
        int orphans = (orphansPerOwner.values().sum() ?: 0) as int
        messages.add("Result files no run row names: ${orphans} (the run list no longer shows them; a search and the saved run's delete still find them)".toString())
        orphansPerOwner.each { String owner, Integer n -> messages.add("  ${owner}: ${n}".toString()) }
        messages.add(tenantListIndexReport(ec))
        messages.each { logger.info("RUN_RESULT_REMOVED_FILES{}: {}", dryRun ? " (dry run)" : "", it) }
        return [marked: dryRun ? 0L : marked, wouldMark: gone.size(), present: present, live: live, bare: bare,
                orphans: orphans, orphansPerOwner: orphansPerOwner, messages: messages]
    }

    /** Result files under reconciliation-runs/ that no run row names, counted by the tenant(s) whose rows own their run folder. */
    private static Map<String, Integer> resultFilesNoRowNames(def ec, Set<String> named, Map<String, Set<String>> runFolderOwners) {
        Map<String, Integer> perOwner = new TreeMap<>()
        File runsRoot = DataManagerSupport.resolveDataManagerFile(ec, DataManagerSupport.RECONCILIATION_RUNS_PATH, false)
        if (runsRoot == null || !runsRoot.isDirectory()) return perOwner
        (runsRoot.listFiles() ?: [] as File[]).findAll { File dir -> dir.isDirectory() }.each { File runFolder ->
            runFolder.eachFileRecurse(FileType.FILES) { File file ->
                if (!OutputPathSupport.isGeneratedResultFile(file.name)) return
                String relative = DataManagerSupport.relativeDataManagerPath(ec, file)
                if (!relative || named.contains(relative)) return
                String owner = runFolderOwners[runFolder.name]?.join(" + ") ?: NO_RUN_ROW
                perOwner[owner] = (perOwner[owner] ?: 0) + 1
            }
        }
        return perOwner
    }

    /** Whether the index list#GeneratedOutputs pages by is on the table: Moqui adds a missing column at startup, never an index. */
    static String tenantListIndexReport(def ec) {
        String label = "Index ${TENANT_LIST_INDEX} (${TENANT_LIST_INDEX_FIELDS.join(', ')})"
        try {
            def ed = ec.entity.getEntityDefinition(DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
            Boolean there = ec.entity.getEntityDbMeta().indexExists(ed, TENANT_LIST_INDEX, TENANT_LIST_INDEX_FIELDS)
            if (there == null) return "${label}: could not check (see the log)".toString()
            return there ? "${label}: present".toString() :
                    "${label}: MISSING. The run list pages by these columns; create the index before relying on it".toString()
        } catch (Exception e) {
            return "${label}: could not check (${e.class.simpleName}: ${e.message})".toString()
        }
    }
}
