package darpan.facade.reconciliation

import darpan.audit.AcknowledgementSupport
import darpan.audit.AuditDigestSupport
import darpan.audit.AuditReportAssembler
import darpan.reconciliation.core.RunCounts
import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.FacadeSupport
import darpan.facade.common.PaginationSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import groovy.io.FileType
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneId

import static darpan.common.ValueSupport.boundedInt
import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeLower

/**
 * Facade orchestrator for reconciliation generated outputs: list/get/delete/purge operations plus
 * the tenant/ownership gate cluster. Path/artifact/file resolution lives in
 * {@link OutputPathSupport}; descriptor building, document parsing, and CSV rendering live in
 * {@link OutputDescriptorSupport} (MACH P1 decomposition, zero behavior change). Thin static
 * delegates are kept at the bottom of this class for external callers of moved methods.
 */
class ReconciliationOutputSupport {
    // Audit #21 — bounds for server-side diff pagination (get#GeneratedOutputDifferences).
    static final int DEFAULT_DIFF_PAGE_SIZE = 50
    static final int MAX_DIFF_PAGE_SIZE = 500
    static final List<String> LEGACY_CSV_COLUMNS = ["type", "id", "presentIn", "missingIn", "note", "data"]
    static final List<String> RULESET_CSV_COLUMNS = ["diffType", "primaryId", "field", "file1Value", "file2Value", "presentIn", "missingIn", "ruleId", "severity", "message", "data"]
    static final String STATUS_PENDING = "AUT_STAT_PENDING"
    static final String STATUS_RUNNING = "AUT_STAT_RUNNING"
    static final String STATUS_SUCCEEDED = "AUT_STAT_SUCCESS"
    static final String STATUS_FAILED = "AUT_STAT_FAILED"
    static final String STATUS_NO_DATA = "AUT_STAT_NO_DATA"
    static final String STATUS_PARTIAL = RunObservability.STATUS_PARTIAL
    static final String STATUS_SKIPPED_DUPLICATE = "AUT_STAT_SKIP_DUP"
    protected static final Set<String> ACTIVE_STATUSES = [STATUS_PENDING, STATUS_RUNNING] as Set

    /**
     * DAR-OPS-029 S99-046: write a run's result row: its artifact fields (names, paths, counts, dates) and a status only when
     * the caller states one. runSavedRunDiff (which leaves status to RunObservability) and reconcileGenericFiles each kept
     * this find-or-make and field map. An id is found owner-checked on the row (findOneOwnedByTenant: a tenant condition beside
     * a full PK is dropped by one(), DAR-BE-077). A foreign or missing id fails closed (null; nothing read or written) unless
     * {@code makeWhenMissing}, which makes a fresh row instead: the saved-run path, whose id is beginRun's, so a miss means
     * that row's write failed. A made row is RUNNING unless the fields state a status (S99-022: never a default status).
     * Null when there is nothing to write (no result path, id or status).
     */
    static String persistRunResult(def ec, Map<String, Object> fields, boolean makeWhenMissing = false) {
        String resultPath = DataManagerSupport.normalizeRelativePath(fields?.resultDataManagerPath)
        String existingRunResultId = normalize(fields?.reconciliationRunResultId)
        String statusEnumIdValue = normalize(fields?.statusEnumId)
        if (!resultPath && !existingRunResultId && !statusEnumIdValue) return null

        return (String) ec.transaction.runUseOrBegin(30, "Error saving reconciliation run result", {
            def runResultValue = existingRunResultId ?
                    TenantScopedFinder.findOneOwnedByTenant(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                            "reconciliationRunResultId", existingRunResultId, TenantAccessSupport.currentActiveTenantUserGroupId(ec),
                            "run-result write by its own run's id: owner re-checked on the row") : null
            if (runResultValue == null && existingRunResultId && !makeWhenMissing) {
                logger.warn("persistRunResult: denied foreign or missing reconciliationRunResultId '{}'; fail closed", existingRunResultId)
                return null
            }
            boolean creating = runResultValue == null
            if (creating) runResultValue = ec.entity.makeValue(DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
            [
                    savedRunId             : normalize(fields.savedRunId),
                    savedRunType           : normalize(fields.savedRunType),
                    reconciliationRunId    : normalize(fields.reconciliationRunId),
                    reconciliationMappingId: normalize(fields.reconciliationMappingId),
                    ruleSetId              : normalize(fields.ruleSetId),
                    compareScopeId         : normalize(fields.compareScopeId),
                    companyUserGroupId     : normalize(fields.companyUserGroupId) ?: TenantAccessSupport.currentActiveTenantUserGroupId(ec),
                    createdByUserId        : TenantAccessSupport.currentUserId(ec),
                    file1Name              : normalize(fields.file1Name),
                    file1DataManagerPath   : DataManagerSupport.normalizeRelativePath(fields.file1DataManagerPath),
                    file2Name              : normalize(fields.file2Name),
                    file2DataManagerPath   : DataManagerSupport.normalizeRelativePath(fields.file2DataManagerPath),
                    resultDataManagerPath  : resultPath,
                    statusEnumId           : statusEnumIdValue,
                    reconciliationType     : normalize(fields.reconciliationType),
                    differenceCount        : fields.differenceCount,
                    onlyInFile1Count       : fields.onlyInFile1Count,
                    onlyInFile2Count       : fields.onlyInFile2Count,
                    // DAR-BE-404: the rest of the counts record (RunCounts.toRunRowFields)
                    ruleDifferenceCount      : fields.ruleDifferenceCount,
                    duplicateDifferenceCount : fields.duplicateDifferenceCount,
                    hiddenMissingInFile1Count: fields.hiddenMissingInFile1Count,
                    hiddenMissingInFile2Count: fields.hiddenMissingInFile2Count,
                    hiddenRuleCount          : fields.hiddenRuleCount,
                    hiddenDuplicateCount     : fields.hiddenDuplicateCount,
                    startedDate            : fields.startedDate,
                    completedDate          : fields.completedDate,
            ].each { entry -> if (entry.value != null) runResultValue.set(entry.key as String, entry.value) }
            if (creating) {
                if (!runResultValue.statusEnumId) runResultValue.statusEnumId = STATUS_RUNNING
                runResultValue.createdDate = fields.createdDate ?: ec.user.nowTimestamp
                runResultValue.lastUpdatedDate = ec.user.nowTimestamp
                runResultValue.setSequencedIdPrimary()
                runResultValue.create()
            } else {
                runResultValue.lastUpdatedDate = ec.user.nowTimestamp
                runResultValue.update()
            }
            return runResultValue.reconciliationRunResultId
        })
    }
    protected static final Map<String, String> STATUS_LABELS = [
            (STATUS_PENDING)          : "Pending execution",
            (STATUS_RUNNING)          : "Running",
            (STATUS_SUCCEEDED)        : "Succeeded",
            (STATUS_PARTIAL)          : "Partial",
            (STATUS_FAILED)           : "Failed",
            (STATUS_NO_DATA)          : "No input data available",
            (STATUS_SKIPPED_DUPLICATE): "Skipped duplicate",
    ]
    protected static final Logger logger = LoggerFactory.getLogger(ReconciliationOutputSupport.class)

    static boolean canAccessGeneratedOutputFile(def ec, File file, Object rawFileName) {
        String safePath = DataManagerSupport.relativeStamp(ec, rawFileName)
        if (!safePath) return false

        String activeTenantUserGroupId = normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        if (!activeTenantUserGroupId) return false

        // DAR-BE-280: a bare name (legacy flat layout) is the tenant's only if it sits in the tenant's own
        // output folder or one of the tenant's run rows names it; the data-manager root is shared.
        if (!safePath.contains("/")) return isOwnBareOutputFile(ec, file, safePath)

        String outputCompanyUserGroupId = resolveGeneratedOutputTenantUserGroupId(ec, file, safePath)
        return outputCompanyUserGroupId && outputCompanyUserGroupId == activeTenantUserGroupId
    }

    protected static boolean isOwnBareOutputFile(def ec, File file, String bareName) {
        File ownOutputDir = ec?.resource?.getLocationReference(TenantAccessSupport.resolveGenericOutputLocation(ec))?.getFile()
        if (file != null && ownOutputDir != null && file.canonicalFile.parentFile == ownOutputDir.canonicalFile) return true

        def finder = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
        return finder != null && finder.condition("resultDataManagerPath", bareName).useCache(false).count() > 0
    }

    static def resolveRunResultForArtifactPath(def ec, Object rawFileName) {
        List<String> pathCandidates = OutputPathSupport.dataManagerPathCandidates(ec, rawFileName)
        if (pathCandidates.isEmpty()) return null

        // Ownership resolver: must scan all tenants to determine who owns a given file path.
        // Callers (canAccessGeneratedOutputFile) compare the resolved owner against the active
        // tenant — if we scoped here we'd miss foreign run-results and fail open.
        // Guard: ec.entity.find() may return null in lightweight validation contexts (e.g.
        // isSafeReadableArtifactPath called with a stub that has no entity backing).
        for (String fieldName : ["resultDataManagerPath", "file1DataManagerPath", "file2DataManagerPath"]) {
            def finder = ec?.entity?.find(DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
            if (finder == null) continue
            // findGlobalUnscoped intent: global cross-tenant read for ownership; caller gates access.
            logger.debug("[tenant-scope] GLOBAL unscoped read of {} (fieldName={}): path-ownership resolver — caller enforces tenant access check after lookup",
                    DarpanEntityConstants.RECONCILIATION_RUN_RESULT, fieldName)
            def runResult = finder.disableAuthz()
                    .condition(fieldName, "in", pathCandidates)
                    .useCache(false)
                    .one()
            if (runResult != null) return runResult
        }
        return null
    }

    static String resolveGeneratedOutputTenantUserGroupId(def ec, File file, Object rawFileName) {
        String safePath = DataManagerSupport.relativeStamp(ec, rawFileName)
        if (!safePath) return null

        def runResult = resolveRunResultForArtifactPath(ec, safePath)
        String runResultTenantUserGroupId = normalize(runResult?.companyUserGroupId)
        if (runResultTenantUserGroupId) return runResultTenantUserGroupId

        // Audit 2026-06-11 #2/#20: before falling back to any tenant value parsed from the file itself
        // (which is attacker-influenceable if a file can be placed in the shared output tree), derive
        // ownership authoritatively from the entity that owns this run folder — the run id embedded in
        // the path keys a RuleSet / mapping / run-result, each carrying companyUserGroupId. The in-file
        // value below now triggers only for a genuinely orphaned file with no owning entity at all.
        String runFolderTenantUserGroupId = resolveTenantFromRunFolderEntity(ec, safePath)
        String stampedTenantUserGroupId = readStampedTenantUserGroupId(ec, file, safePath)
        if (runFolderTenantUserGroupId) {
            // DAR-BE-269: no run result names this file, so the folder's owner is whichever run holds that
            // id NOW. After an id is issued twice (a database restore while result folders survive), that is
            // another tenant's run. A file stamped for a different tenant has no owner: the stamp can only
            // deny, never grant, so a forged stamp still opens nothing.
            if (stampedTenantUserGroupId && stampedTenantUserGroupId != runFolderTenantUserGroupId) {
                logger.warn("[tenant-scope] result file {} is stamped for a tenant other than its run folder's owner; access denied", safePath)
                return null
            }
            return runFolderTenantUserGroupId
        }
        return stampedTenantUserGroupId
    }

    private static String readStampedTenantUserGroupId(def ec, File file, String safePath) {
        File tenantSourceFile = OutputPathSupport.isGeneratedResultFile(safePath) ? file : (OutputPathSupport.resolveSourceArtifactResultFile(ec, safePath) ?: file)
        Map<String, Object> outputDocument = OutputDescriptorSupport.readOutputDocumentHeader(tenantSourceFile)
        return normalize(outputDocument?.metadata instanceof Map ? outputDocument.metadata.companyUserGroupId : null)
    }

    // Audit 2026-06-11 #2/#20: the run folder under reconciliation-runs/ is named after the owning run
    // id (savedRunId / ruleSetId / mappingId). Resolve the tenant from that owning entity — an
    // authoritative DB value — rather than trusting file content. Returns null when no owning entity
    // is found (genuinely orphaned artifact), leaving the caller's last-resort fallback in charge.
    protected static String resolveTenantFromRunFolderEntity(def ec, String safePath) {
        String runToken = OutputPathSupport.extractRunFolderToken(safePath)
        if (!runToken || ec?.entity == null) return null

        // Ownership resolver — must scan all tenants to resolve the authoritative owner of a
        // run folder by its token. Callers use the returned value to gate access.
        List<Map<String, Object>> runResults = (TenantScopedFinder.findGlobalUnscoped(ec,
                DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                "ownership resolver — caller enforces tenant access check with the returned companyUserGroupId")
                .condition("savedRunId", runToken).useCache(false).list() ?: []) as List<Map<String, Object>>
        String fromRunResult = normalize(runResults.collect { normalize(it.companyUserGroupId) }.find { it })
        if (fromRunResult) return fromRunResult

        def ruleSet = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RULE_SET,
                "ownership resolver — caller enforces tenant access check with the returned companyUserGroupId")
                .condition("ruleSetId", runToken).useCache(false).one()
        String fromRuleSet = normalize(ruleSet?.companyUserGroupId)
        if (fromRuleSet) return fromRuleSet

        def mapping = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_MAPPING,
                "ownership resolver — caller enforces tenant access check with the returned companyUserGroupId")
                .condition("reconciliationMappingId", runToken).useCache(false).one()
        return normalize(mapping?.companyUserGroupId)
    }

    /**
     * With savedRunIdFilter (DAR-BE-146), the run rows are filtered in the query and only that run's
     * folder is walked, so one run's history no longer costs a walk of every run's files.
     */
    static List<Map<String, Object>> listGeneratedOutputFiles(def ec, String savedRunIdFilter = null) {
        List<Map<String, Object>> outputFiles = []
        Set<String> seenFileNames = [] as Set
        Set<String> seenRunResultIds = [] as Set

        // P0 #4 step 4a: route through TenantScopedFinder (default-deny when no active tenant).
        // Previously the companyUserGroupId condition was applied only when activeTenantUserGroupId
        // was non-null, causing a global fall-open for unauthenticated/no-tenant callers. The finder
        // applies an impossible sentinel condition when no tenant is active so the list is always
        // empty — never all rows (default-deny).
        def resultFinder = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
        if (resultFinder != null) {
            if (resultFinder.metaClass.respondsTo(resultFinder, "useCache", Boolean)) resultFinder.useCache(false)
            // The same id fields, in the same order, that a row's descriptor names its saved run by.
            if (savedRunIdFilter) {
                def conditions = ec.entity.conditionFactory
                resultFinder.condition(conditions.makeCondition(["savedRunId", "reconciliationMappingId", "ruleSetId"].collect { String field ->
                    conditions.makeCondition(field, EntityCondition.EQUALS, savedRunIdFilter)
                }, EntityCondition.OR))
            }
            (resultFinder.list() ?: []).each { runResult ->
                String fileName = DataManagerSupport.relativeStamp(ec, runResult.resultDataManagerPath)
                File file = fileName ? OutputPathSupport.resolveGeneratedOutputFile(ec, fileName) : null
                if (fileName && file?.exists() && file.isFile() && seenFileNames.add(fileName)) {
                    outputFiles.add([
                            file       : file,
                            fileName   : fileName,
                            runResult  : runResult,
                            createdDate: OutputDescriptorSupport.timestampValue(runResult.createdDate) ?: new Timestamp(file.lastModified()),
                    ])
                } else if (!fileName && shouldListRunResultWithoutFile(runResult) &&
                        seenRunResultIds.add(normalize(runResult.reconciliationRunResultId) ?: "${normalize(runResult.savedRunId)}:${normalize(runResult.createdDate)}")) {
                    outputFiles.add([
                            file       : null,
                            fileName   : "",
                            runResult  : runResult,
                            createdDate: OutputDescriptorSupport.timestampValue(runResult.createdDate ?: runResult.startedDate ?: runResult.lastUpdatedDate),
                    ])
                }
            }
        }

        File runsRoot = DataManagerSupport.resolveDirectoryFile(ec, DataManagerSupport.resolveReconciliationRunsLocation(ec), false)
        // A run's files sit under reconciliation-runs/<its id>/. An id that is not one plain folder name
        // names no folder there, so a request's savedRunId can never walk outside it.
        if (savedRunIdFilter) {
            runsRoot = savedRunIdFilter ==~ /[A-Za-z0-9_.\-]+/ && !(savedRunIdFilter in [".", ".."]) && runsRoot != null ?
                    new File(runsRoot, savedRunIdFilter) : null
        }
        List<File> runFolders = savedRunIdFilter ? (runsRoot?.isDirectory() ? [runsRoot] : []) :
                ((runsRoot?.isDirectory() ? runsRoot.listFiles() : null) ?: [] as File[]).findAll { File dir -> dir.isDirectory() } as List<File>
        runFoldersTheTenantMayOwn(ec, runFolders).each { File runFolder ->
            runFolder.eachFileRecurse(FileType.FILES) { File file ->
                if (OutputPathSupport.isGeneratedResultFile(file.name)) {
                    String fileName = DataManagerSupport.relativeDataManagerPath(ec, file)
                    if (fileName && seenFileNames.add(fileName)) {
                        outputFiles.add([
                                file       : file,
                                fileName   : fileName,
                                createdDate: new Timestamp(file.lastModified()),
                        ])
                    }
                }
            }
        }

        // DRP-246: for one run, a legacy flat output is its only when the file's own header names it (it has no run folder);
        // listing all of them sent every legacy result of the tenant to delete#SavedRun of any run.
        ownLegacyOutputFiles(ec).each { Map<String, Object> outputFile ->
            if (savedRunIdFilter && !OutputDescriptorSupport.matchesGeneratedOutputDescriptor(describeListedOutput(ec, outputFile), savedRunIdFilter, null)) return
            if (seenFileNames.add(outputFile.fileName as String)) outputFiles.add(outputFile)
        }

        return outputFiles
    }

    /** The legacy flat-layout outputs in the active tenant's own output folder, by bare name (OC193: still searchable). */
    static List<Map<String, Object>> ownLegacyOutputFiles(def ec) {
        File legacyOutputDir = ec?.resource?.getLocationReference(TenantAccessSupport.resolveGenericOutputLocation(ec))?.getFile()
        if (!legacyOutputDir?.exists()) return []
        return (legacyOutputDir.listFiles() ?: [] as File[])
                .findAll { File file -> file.isFile() && OutputPathSupport.isSupportedOutputFile(file.name) }
                .collect { File file -> [file: file, fileName: file.name, createdDate: new Timestamp(file.lastModified())] as Map<String, Object> }
    }

    /**
     * DAR-BE-385: the command palette's run results. The active tenant's newest {@code limit} run rows that are not marked
     * removed and whose result file is there, newest first, each with its file resolved (a stat, no read). No other tenant's
     * row is read, so no file needs an ownership check.
     */
    static List<Map<String, Object>> newestRunRowOutputFiles(def ec, int limit) {
        def finder = listedRunRowsFinder(ec, null)
        if (finder == null) return []
        return (finder.condition("resultDataManagerPath", EntityCondition.NOT_EQUAL, null)
                .orderBy("-createdDate").orderBy("-reconciliationRunResultId").limit(limit).list() ?: [])
                .collect { runRowOutput(ec, it) }
                .findAll { Map<String, Object> outputFile -> outputFile.file != null }
    }

    /**
     * DAR-BE-385: the run folders under reconciliation-runs/ whose files the active tenant could be shown. A folder is named
     * after the run that owns it, and a result file no row names belongs to that owner (resolveTenantFromRunFolderEntity), so
     * a folder another tenant owns holds nothing this list would show: the tenant's own files there come from its own rows.
     * Owners are read for all folders at once, three queries in all, by the same precedence as resolveTenantFromRunFolderEntity
     * (run rows by savedRunId, then RuleSet, then mapping). A folder is skipped only when no candidate owner is the active
     * tenant. A folder with no owner is kept, and its files are checked one by one as before (a stamp can only deny).
     */
    protected static List<File> runFoldersTheTenantMayOwn(def ec, List<File> runFolders) {
        String activeTenantUserGroupId = normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        if (!activeTenantUserGroupId || !runFolders) return []
        List<String> tokens = runFolders.collect { File dir -> dir.name }.unique()
        String reason = "run-folder owners for the generated-output list: a folder is walked only when the active tenant may own it"
        Map<String, Set<String>> runRowOwners = [:]
        Map<String, String> ruleSetOwners = [:]
        Map<String, String> mappingOwners = [:]
        tokens.collate(500).each { List<String> batch ->
            (TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT, reason)
                    .condition("savedRunId", "in", batch).selectField("savedRunId").selectField("companyUserGroupId")
                    .useCache(false).list() ?: []).each { row ->
                String tenant = normalize(row.companyUserGroupId)
                if (tenant) runRowOwners.computeIfAbsent(normalize(row.savedRunId)) { [] as Set<String> }.add(tenant)
            }
            (TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RULE_SET, reason)
                    .condition("ruleSetId", "in", batch).selectField("ruleSetId").selectField("companyUserGroupId")
                    .useCache(false).list() ?: []).each { row -> ruleSetOwners.put(normalize(row.ruleSetId), normalize(row.companyUserGroupId)) }
            (TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_MAPPING, reason)
                    .condition("reconciliationMappingId", "in", batch).selectField("reconciliationMappingId").selectField("companyUserGroupId")
                    .useCache(false).list() ?: []).each { row -> mappingOwners.put(normalize(row.reconciliationMappingId), normalize(row.companyUserGroupId)) }
        }
        return runFolders.findAll { File dir ->
            Set<String> fromRunRows = runRowOwners.get(dir.name)
            if (fromRunRows) return fromRunRows.contains(activeTenantUserGroupId)
            String owner = ruleSetOwners.get(dir.name) ?: mappingOwners.get(dir.name)
            return !owner || owner == activeTenantUserGroupId
        }
    }

    /** DAR-BE-385: the statuses a run row with no result file is listed in (a failed run made none; a live one has none yet). */
    static final List<String> LISTED_WITHOUT_FILE_STATUSES = [STATUS_PENDING, STATUS_RUNNING, STATUS_FAILED]

    /**
     * DAR-BE-385: the tenant's run rows, newest first, paged in the database; a result header is read only for a row the page
     * returns. A row is listed when it names a result file the purge or a delete has not removed (resultRemovedDate), or when it
     * has no file and is live or failed. The order is the row's start, then its id: neither ever changes, so a run that lands
     * between two page reads only moves rows down, never skips one. A search ({@code query}) still walks the files: its fields
     * come from the result headers ({@link #listGeneratedOutputsByWalk}).
     */
    static Map<String, Object> listGeneratedOutputs(def ec, Object savedRunId, Object reconciliationMappingId,
            Object query, Object pageIndex, Object pageSize) {
        int page = boundedInt(pageIndex, 0, 0, Integer.MAX_VALUE)
        int size = boundedInt(pageSize, 20, 1, 200)
        String savedRunIdFilter = normalize(savedRunId ?: reconciliationMappingId)
        String search = normalizeLower(query)
        if (search) return listGeneratedOutputsByWalk(ec, savedRunIdFilter, search, page, size)

        def countFinder = listedRunRowsFinder(ec, savedRunIdFilter)
        long total = countFinder != null ? (countFinder.count() as long) : 0L
        long offset = (long) page * size   // a page index near Integer.MAX_VALUE would overflow an int offset
        List<Map<String, Object>> pageRows = offset < total ? ((listedRunRowsFinder(ec, savedRunIdFilter)
                .orderBy("-createdDate").orderBy("-reconciliationRunResultId")
                .offset((int) offset).limit(size).list() ?: []) as List) : []

        Map<String, Object> envelope = FacadeSupport.envelope(ec)
        return envelope + [
                generatedOutputs: pageRows.collect { runResult -> describeListedOutput(ec, runRowOutput(ec, runResult)) },
                pagination      : PaginationSupport.pagination(page, size, (int) Math.min(total, (long) Integer.MAX_VALUE)),
        ]
    }

    /** The run rows the list shows, in the tenant scope (default-deny with no active tenant); null with no entity facade. */
    protected static def listedRunRowsFinder(def ec, String savedRunIdFilter) {
        def finder = TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT)
        if (finder == null) return null
        finder.useCache(false)
        def conditions = ec.entity.conditionFactory
        if (savedRunIdFilter) {
            finder.condition(conditions.makeCondition(["savedRunId", "reconciliationMappingId", "ruleSetId"].collect { String field ->
                conditions.makeCondition(field, EntityCondition.EQUALS, savedRunIdFilter)
            }, EntityCondition.OR))
        }
        finder.condition("resultRemovedDate", null)
        finder.condition(conditions.makeCondition([
                conditions.makeCondition("resultDataManagerPath", EntityCondition.NOT_EQUAL, null),
                conditions.makeCondition("statusEnumId", EntityCondition.IN, LISTED_WITHOUT_FILE_STATUSES),
        ], EntityCondition.OR))
        return finder
    }

    /** A page row as the descriptor builder takes it: its result file resolved (a stat), never read. */
    private static Map<String, Object> runRowOutput(def ec, def runResult) {
        String fileName = DataManagerSupport.relativeStamp(ec, runResult.resultDataManagerPath)
        File file = fileName ? OutputPathSupport.resolveGeneratedOutputFile(ec, fileName) : null
        boolean present = file != null && file.exists() && file.isFile()
        return [file: present ? file : null, fileName: present ? fileName : "", runResult: runResult] as Map<String, Object>
    }

    /**
     * Today's list by the walk (DAR-BE-146 / DAR-BE-385 step 1): every result file the tenant may see, from its rows and its run
     * folders, each walked file ownership-checked, newest first by file time. The search path, whose fields live in the headers.
     */
    protected static List<Map<String, Object>> listAccessibleOutputFiles(def ec, String savedRunIdFilter) {
        return (listGeneratedOutputFiles(ec, savedRunIdFilter) ?: [])
                .findAll { Map<String, Object> outputFile ->
                    // DAR-BE-385: a file the tenant's own run row names is the tenant's (the row came through the tenant
                    // scope), so only a walked file, which no own row names, runs the global ownership check.
                    outputFile.runResult != null ? canAccessRunResult(ec, outputFile.runResult) :
                            outputFile.file != null && canAccessGeneratedOutputFile(ec, (File) outputFile.file, outputFile.fileName)
                }
                .sort { Map left, Map right -> Long.compare(OutputDescriptorSupport.outputRowSortTime(right), OutputDescriptorSupport.outputRowSortTime(left)) }
    }

    protected static Map<String, Object> listGeneratedOutputsByWalk(def ec, String savedRunIdFilter, String search, int page, int size) {
        // DAR-BE-146: a result document runs to GBs, so it is read only to answer a search or for a row this page returns.
        List<Map<String, Object>> rows = listAccessibleOutputFiles(ec, savedRunIdFilter)
        if (search || savedRunIdFilter) {
            rows = rows.findAll { Map<String, Object> outputFile ->
                boolean runNamed = outputFile.runResult != null || OutputPathSupport.extractRunFolderToken(outputFile.fileName as String)
                (runNamed && !search) || OutputDescriptorSupport.matchesGeneratedOutputDescriptor(describeListedOutput(ec, outputFile), savedRunIdFilter, search)
            }
        }

        Map<String, Object> envelope = FacadeSupport.envelope(ec)
        return envelope + [
                generatedOutputs: PaginationSupport.pageRows(rows, page, size).collect { Map<String, Object> outputFile -> describeListedOutput(ec, outputFile) },
                pagination      : PaginationSupport.pagination(page, size, rows.size()),
        ]
    }

    /**
     * DAR-BE-385: every result file of one saved run the tenant may delete, by the walk: its rows' files and the files in its
     * run folder no row names (the database list leaves those out). delete#SavedRun deletes each through
     * delete#GeneratedOutputFile, which checks ownership again.
     */
    static List<String> savedRunResultFileNames(def ec, String savedRunId) {
        if (!normalize(savedRunId)) return []
        return listAccessibleOutputFiles(ec, normalize(savedRunId)).findAll { it.file != null }.collect { it.fileName as String }
    }

    /**
     * DAR-BE-385: marks the run rows that name these result files as removed (resultRemovedDate), so the list stops showing them.
     * The purge marks every tenant's rows ({@code tenantUserGroupId} null); a single delete marks the active tenant's. A row
     * already marked keeps its date. Returns the rows marked.
     */
    static long markResultsRemoved(def ec, Collection<String> fileNames, String tenantUserGroupId) {
        Set<String> candidates = [] as LinkedHashSet
        (fileNames ?: []).each { String name ->
            String relative = DataManagerSupport.relativeStamp(ec, name)
            if (!relative) return
            if (relative.contains("/")) candidates.addAll(OutputPathSupport.dataManagerPathCandidates(ec, relative))
            else candidates.add(relative)
        }
        if (!candidates) return 0L
        Timestamp now = ec.user.nowTimestamp as Timestamp
        Closure<Long> mark = { ->
            long marked = 0L
            (candidates as List<String>).collate(500).each { List<String> batch ->
                def finder = tenantUserGroupId ?
                        TenantScopedFinder.findTenantScoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT) :
                        TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                                "result purge: every tenant's run rows naming a deleted result file are marked removed")
                if (finder == null) return
                if (tenantUserGroupId) finder.condition("companyUserGroupId", tenantUserGroupId)
                marked += (finder.condition("resultDataManagerPath", "in", batch).condition("resultRemovedDate", null)
                        .updateAll([resultRemovedDate: now]) ?: 0) as long
            }
            return marked
        }
        // Both callers run outside a transaction (transaction="ignore"); the marks commit together.
        return (ec.transaction ? ec.transaction.runUseOrBegin(60, "Error marking removed run results", mark) : mark.call()) as long
    }

    /** A listed output's descriptor, built once per list: the only place the list reads a result document. */
    private static Map<String, Object> describeListedOutput(def ec, Map<String, Object> outputFile) {
        if (outputFile.descriptor == null) {
            File file = (File) outputFile.file
            outputFile.descriptor = outputFile.runResult ?
                    OutputDescriptorSupport.buildRunResultDescriptor(ec, outputFile.runResult, file,
                            file != null ? OutputDescriptorSupport.readOutputDocumentHeader(file) : [:]) :
                    OutputDescriptorSupport.describeGeneratedOutput(file, outputFile.fileName as String, null)
        }
        return (Map<String, Object>) outputFile.descriptor
    }

    /**
     * The file-name checks every generated-output read starts with: present, safe to read, and a
     * supported format. Adds the error and returns the source format ("" when unsupported).
     */
    private static String checkGeneratedOutputFileName(def ec, String fileNameValue) {
        if (!fileNameValue) ec.message.addError("fileName is required")
        if (!ec.message.hasError() && !OutputPathSupport.isSafeReadableArtifactPath(ec, fileNameValue)) {
            ec.message.addError("fileName is invalid")
        }

        String sourceFormat = OutputPathSupport.sourceFormatForFile(fileNameValue)
        if (!ec.message.hasError() && !sourceFormat) {
            ec.message.addError("Unsupported generated output '${fileNameValue}'.")
        }
        return sourceFormat
    }

    /** The generated output's file when it exists and the active tenant may read it; else adds the error and returns null. */
    private static File accessibleGeneratedOutputFile(def ec, String fileNameValue) {
        File generatedOutputFile = OutputPathSupport.resolveGeneratedOutputArtifactFile(ec, fileNameValue)
        if (generatedOutputFile == null || !generatedOutputFile.exists() || !generatedOutputFile.isFile()
                || !canAccessGeneratedOutputFile(ec, generatedOutputFile, fileNameValue)) {
            ec.message.addError("Generated output '${fileNameValue}' was not found.")
            return null
        }
        return generatedOutputFile
    }

    static Map<String, Object> getGeneratedOutput(def ec, Object fileName, Object format) {
        String fileNameValue = normalize(fileName)
        String requestedFormat = normalizeLower(format) ?: "json"
        Map<String, Object> outputFile = null

        String sourceFormat = checkGeneratedOutputFileName(ec, fileNameValue)

        boolean resultFileRequest = OutputPathSupport.isSafeOutputPath(fileNameValue)
        List<String> availableFormats = resultFileRequest ? OutputPathSupport.availableFormatsForSource(sourceFormat) : [sourceFormat]
        if (!ec.message.hasError() && !availableFormats.contains(requestedFormat)) {
            ec.message.addError("Format '${requestedFormat}' is not available for generated output '${fileNameValue}'.")
        }

        File generatedOutputFile = ec.message.hasError() ? null : accessibleGeneratedOutputFile(ec, fileNameValue)
        if (generatedOutputFile != null) {
            String contentText
            Map<String, Object> outputDocument
            if (resultFileRequest && sourceFormat == "json") {
                // DAR-BE-413: a result document is read a row at a time, never parsed whole; a cut-off one is refused, never
                // served as if complete. The body itself is still one string (the contract's contentText).
                DiffDocumentStreamSupport.DiffRowScan scan
                if (requestedFormat == "csv") {
                    StringBuilder csv = new StringBuilder()
                    scan = OutputDescriptorSupport.writeDifferencesCsv(generatedOutputFile, csv)
                    contentText = csv.toString()
                } else {
                    scan = DiffDocumentStreamSupport.forEachRow(generatedOutputFile) { Map row -> }
                    contentText = scan.complete ? generatedOutputFile.getText("UTF-8") : null
                }
                if (!scan.complete) ec.message.addError(unreadableResultMessage(fileNameValue, scan))
                outputDocument = [metadata: scan.metadata ?: [:]] as Map<String, Object>
            } else {
                // A source extract is served as stored; only its bounded head is read, for its metadata.
                contentText = generatedOutputFile.getText("UTF-8")
                outputDocument = sourceFormat == "json" ?
                        [metadata: OutputDescriptorSupport.readArtifactMetadataHeader(ec, fileNameValue)] as Map<String, Object> : [:]
            }

            if (!ec.message.hasError()) {
                String downloadSourceName = resultFileRequest ? fileNameValue : (OutputPathSupport.sourceArtifactDisplayName(ec, fileNameValue) ?: fileNameValue)
                outputFile = [
                        fileName        : fileNameValue,
                        downloadFileName: OutputPathSupport.deriveDownloadFileName(downloadSourceName, requestedFormat),
                        sourceFormat    : sourceFormat,
                        format          : requestedFormat,
                        contentType     : OutputPathSupport.contentTypeForFormat(requestedFormat),
                        contentText     : contentText,
                ]
                Map<String, Object> sourceDetails = OutputDescriptorSupport.buildGeneratedOutputSourceDetails(ec, fileNameValue, outputDocument)
                if (sourceDetails) outputFile.sourceDetails = sourceDetails
            }
        }

        Map<String, Object> envelope = FacadeSupport.envelope(ec)
        return envelope + [outputFile: outputFile]
    }

    /**
     * Audit 2026-06-11 #21 — return a BOUNDED page of a JSON diff document's {@code differences}
     * (plus whole-document facets, effective summary, metadata, and a download descriptor WITHOUT the
     * file body) so darpan-ui never has to load/parse/hold the entire diff file. Reuses the exact same
     * tenant access control as {@link #getGeneratedOutput}; differs only in that it reads the file
     * server-side, in one streamed pass (DAR-BE-413, {@link #readDifferencesPage}), and ships one page
     * instead of {@code contentText}.
     *
     * Filtering (active buckets / rule selector / record-id search) and the facet/summary math are a
     * faithful port of the run-result page; see {@link DiffDetailClassifier}.
     */
    static Map<String, Object> getGeneratedOutputDifferences(def ec, Object fileName, Object pageIndex,
                                                             Object pageSize, Object buckets, Object ruleFilterKey,
                                                             Object search, Object includeFacets,
                                                             Object conclusionCode = null, Object state = null,
                                                             Object expected = null) {
        String fileNameValue = normalize(fileName)
        Map<String, Object> result = null

        String sourceFormat = checkGeneratedOutputFileName(ec, fileNameValue)
        // Pagination only applies to the JSON diff *result* document, not raw source artifacts.
        boolean resultFileRequest = OutputPathSupport.isSafeOutputPath(fileNameValue)
        if (!ec.message.hasError() && (sourceFormat != "json" || !resultFileRequest)) {
            ec.message.addError("Generated output '${fileNameValue}' does not support difference pagination.")
        }

        File generatedOutputFile = ec.message.hasError() ? null : accessibleGeneratedOutputFile(ec, fileNameValue)
        if (generatedOutputFile != null) {
            boolean wantFacets = (includeFacets == null) ? true : (includeFacets as boolean)
            def artifactRunResult = resolveRunResultForArtifactPath(ec, fileNameValue)
            // DAR-BE-299: the rule picker names each rule; the run's rules are read tenant-scoped (a run that is
            // not the active tenant's, or whose rules are gone, yields none and the picker keeps the formula).
            List runRules = wantFacets && artifactRunResult?.savedRunId ?
                    ReconciliationSavedRunSupport.collectRuleRows(ec, artifactRunResult.savedRunId) : []

            // DAR-BE-450: the records a person acknowledged on this saved run, still before their remind day.
            Map<String, Map> acknowledged = acknowledgedRecords(ec, artifactRunResult?.savedRunId)
            Map<String, Object> read = readDifferencesPage(generatedOutputFile, parseBucketSelection(buckets),
                    normalize(ruleFilterKey) ?: DiffDetailClassifier.ALL_RULE_FILTER_KEY, normalize(search),
                    boundedInt(pageIndex, 0, 0, Integer.MAX_VALUE), boundedInt(pageSize, DEFAULT_DIFF_PAGE_SIZE, 1, MAX_DIFF_PAGE_SIZE),
                    wantFacets, normalize(conclusionCode), runRules, acknowledged.keySet(), normalize(state), normalize(expected))
            DiffDocumentStreamSupport.DiffRowScan scan = (DiffDocumentStreamSupport.DiffRowScan) read.scan
            if (!scan.complete) {
                ec.message.addError(unreadableResultMessage(fileNameValue, scan))
            } else {
                Map<String, Object> metadata = (Map<String, Object>) read.metadata
                Map<String, Object> outputFile = [
                        fileName        : fileNameValue,
                        downloadFileName: OutputPathSupport.deriveDownloadFileName(fileNameValue, "json"),
                        sourceFormat    : sourceFormat,
                        format          : "json",
                        contentType     : OutputPathSupport.contentTypeForFormat("json"),
                ]
                Map<String, Object> sourceDetails = OutputDescriptorSupport.buildGeneratedOutputSourceDetails(ec, fileNameValue,
                        [metadata: metadata] as Map<String, Object>)
                if (sourceDetails) outputFile.sourceDetails = sourceDetails

                // metadata.timestamp is a zone-less wall clock written in whatever zone the JVM that
                // ran the reconciliation happened to use (see ReconciliationServices
                // .formatMetadataTimestamp). darpan-ui re-parses it with `new Date(string)`, which
                // assumes the BROWSER's zone, then renders it in the tenant's display zone — two
                // stacked guesses that moved a 09:10 UTC run to "Aug 25, 4:40 PM" for an IST viewer
                // on an America/Los_Angeles tenant: a day early and 9h30m out.
                //
                // ReconciliationRunResult.createdDate is a real instant, so it needs no parsing
                // guess at all. Shipping it alongside the string also repairs every run ALREADY on
                // disk, which re-stamping the files going forward can never do. Tenant access was
                // enforced by canAccessGeneratedOutputFile above, so this read is already gated.
                Object runResultCreatedDate = OutputDescriptorSupport.timestampValue(artifactRunResult?.createdDate)
                String runResultId = normalize(artifactRunResult?.reconciliationRunResultId)
                if (runResultCreatedDate != null || runResultId) {
                    metadata = new LinkedHashMap<String, Object>(metadata)
                    if (runResultCreatedDate != null) metadata.put("createdDate", runResultCreatedDate)
                    // DAR-BE-384: the run this result belongs to, so the page can move an old long link to the run's short
                    // address without listing every output the tenant has.
                    if (runResultId) metadata.put("reconciliationRunResultId", runResultId)
                }

                // DAR-BE-404: the run's counts record, which the result page's tiles read as-is (a run stored before the record
                // reads RunCounts' computed fallback from its row and the document's own summary)
                Map<String, Object> counts = RunCounts.ofStored((Map) artifactRunResult, (Map) scan.summary).toContract()
                result = [metadata: metadata, summary: read.summary, counts: counts, outputFile: outputFile]
                result.putAll((Map) read.page)
                attachAcknowledgements(ec, (List<Map>) result.differences, acknowledged)
                // DAR-BE-450: the remind days the acknowledge popover offers, read with the facets as the pills are.
                if (wantFacets) result.put("remindDays", darpan.config.DarpanSettings.intValue('audit.acknowledge.remindDays'))
            }
        }

        Map<String, Object> envelope = FacadeSupport.envelope(ec)
        return envelope + (result ?: [:])
    }

    /**
     * DAR-BE-413: the run result page from ONE streamed pass over the result's rows, never the whole document in memory.
     * Returns the scan (check {@code scan.complete} before serving anything: a cut-off or unreadable file must never read
     * as a smaller result), the document's metadata, the effective summary and the page with its facets.
     */
    static Map<String, Object> readDifferencesPage(File resultFile, List<String> buckets, String ruleFilterKey, String search,
                                                   int pageIndex, int pageSize, boolean includeFacets, String conclusionCode,
                                                   List rules, Set<String> acknowledgedKeys = null, String state = null,
                                                   String expected = null) {
        DiffDetailClassifier.DifferencesPass pass = null
        DiffDocumentStreamSupport.DiffRowScan scan = DiffDocumentStreamSupport.forEachRow(resultFile, { Map row -> pass.accept(row) }) {
            DiffDocumentStreamSupport.DiffRowScan header ->
                Map metadata = header.metadata ?: [:]
                pass = new DiffDetailClassifier.DifferencesPass(DiffDetailClassifier.normalizeText(metadata.get("file1Label")) ?: "File 1",
                        DiffDetailClassifier.normalizeText(metadata.get("file2Label")) ?: "File 2",
                        buckets, ruleFilterKey, search, pageIndex, pageSize, includeFacets, conclusionCode)
                        .withAcknowledged(acknowledgedKeys, state)
                        .withExpected(expected)
        }
        if (!scan.complete) return [scan: scan] as Map<String, Object>
        return [scan    : scan, metadata: scan.metadata ?: [:], summary: pass.effectiveSummary(scan.summary),
                page    : pass.page(rules)] as Map<String, Object>
    }

    /**
     * DAR-BE-450. The active tenant's acknowledgements on one saved run that still hold (before their remind day, in the
     * tenant's zone), by record key. Read with an explicit tenant condition beside the EntityFilter, which is skipped when
     * authz is off. No tenant or no saved run: none.
     */
    static Map<String, Map> acknowledgedRecords(def ec, Object rawSavedRunId) {
        String savedRunId = normalize(rawSavedRunId)
        String tenantId = normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        if (!savedRunId || !tenantId) return [:]
        LocalDate today = LocalDate.now(AuditDigestSupport.tenantZone(ec, tenantId))
        Map<String, Map> held = new LinkedHashMap<>()
        ec.entity.find("darpan.reconciliation.RunRecordAcknowledgement")
                .condition("companyUserGroupId", tenantId)
                .condition("savedRunId", savedRunId)
                .useCache(false).list().each { def value ->
            Map ack = value.getMap()
            if (AcknowledgementSupport.effective(ack, today, null)) held.put((String) ack.recordKey, ack)
        }
        return held
    }

    /** DAR-BE-450. Each acknowledged row of the page carries its acknowledgement, as an audit row does (note, by, at, remindOn). */
    private static void attachAcknowledgements(def ec, List<Map> rows, Map<String, Map> acknowledged) {
        if (!rows || !acknowledged) return
        List<Map> acks = rows.findAll { it.acknowledged }.collect { acknowledged.get((String) it.recordId) }.findAll()
        if (!acks) return
        List userIds = acks*.acknowledgedByUserId.findAll().unique()
        Map<String, String> labels = [:]
        if (userIds) ec.entity.find("moqui.security.UserAccount").condition("userId", EntityCondition.IN, userIds)
                .selectField("userId,userFullName,username").useCache(false).list().each { def account ->
            labels.put((String) account.userId, (String) (account.userFullName ?: account.username))
        }
        ZoneId zone = AuditDigestSupport.tenantZone(ec, normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec)))
        rows.each { Map row ->
            Map ack = row.acknowledged ? acknowledged.get((String) row.recordId) : null
            if (ack == null) return
            Map summary = AcknowledgementSupport.summary(ack, 'acknowledged', labels)
            summary.at = AuditReportAssembler.isoDateTime(summary.at, zone)
            row.put('acknowledgement', summary)
        }
    }

    /** The error for a result file that cannot be read in full (DiffRowScan.problem() words): refused, never served short. */
    private static String unreadableResultMessage(String fileNameValue, DiffDocumentStreamSupport.DiffRowScan scan) {
        return "Generated output '${fileNameValue}' cannot be shown: ${scan.problem()}".toString()
    }

    /** Accept the buckets filter as a comma-separated string or a list; null/empty means "all buckets". */
    private static List<String> parseBucketSelection(Object buckets) {
        if (buckets == null) return null
        List<String> values = []
        if (buckets instanceof CharSequence) {
            buckets.toString().split(",").each { String token ->
                String trimmed = token?.trim()
                if (trimmed) values.add(trimmed)
            }
        } else if (buckets instanceof Iterable) {
            ((Iterable) buckets).each { Object token ->
                String trimmed = token?.toString()?.trim()
                if (trimmed) values.add(trimmed)
            }
        }
        return values.isEmpty() ? null : values
    }

    static Map<String, Object> deleteGeneratedOutputFile(def ec, Object filename) {
        String fileNameToDelete = normalize(filename)
        if (!fileNameToDelete) {
            throw new IllegalArgumentException("filename is required")
        }
        if (!OutputPathSupport.isSafeOutputPath(fileNameToDelete)) {
            throw new IllegalArgumentException("Invalid filename")
        }

        File targetFile = OutputPathSupport.resolveGeneratedOutputFile(ec, fileNameToDelete)
        if (targetFile == null || !targetFile.exists() || !targetFile.isFile()
                || !canAccessGeneratedOutputFile(ec, targetFile, fileNameToDelete)) {
            logger.warn("Delete requested for missing reconciliation output ${fileNameToDelete}")
            return [
                    deleted        : false,
                    deletedFileName: fileNameToDelete,
                    statusMessage  : "File not found: ${fileNameToDelete}",
            ]
        }

        boolean deletedOk = targetFile.delete()
        if (deletedOk) {
            logger.info("Deleted generated reconciliation output ${fileNameToDelete}")
            markResultsRemoved(ec, [fileNameToDelete], normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec)) ?: TenantScopedFinder.NO_ACTIVE_TENANT_SENTINEL)
        } else {
            logger.warn("Failed to delete generated reconciliation output ${fileNameToDelete}")
        }

        return [
                deleted        : deletedOk,
                deletedFileName: fileNameToDelete,
                statusMessage  : deletedOk ? "Deleted ${fileNameToDelete}" : "Unable to delete ${fileNameToDelete}",
        ]
    }

    /**
     * DAR-BE-271 (Aditi 2026-11-13: raw extracts kept 7 days, for every tenant; a new run always reads fresh data).
     * Deletes the raw source extracts and their sidecars (exchange manifest, excluded rows, abandoned .partial files)
     * older than the cutoff, and nothing else:
     * <ul>
     *   <li>only under the default reconciliation-runs location, never a custom output location;</li>
     *   <li>only inside an extract folder, {@code <runOrExecutionId>/<yyyyMMdd-HHmmssSSS>} with an optional
     *   {@code -FILE_1}/{@code -FILE_2} and {@code -recheck} suffix (ExtractReplaySupport's layout);</li>
     *   <li>never a generated result file ({@link OutputPathSupport#isGeneratedResultFile}, the files the 15-day
     *   purge#GeneratedOutputFiles owns), even though a saved run writes its result into the same folder.</li>
     * </ul>
     * The scan also descends one level into {@code file1-api}, {@code file2-api} (interactive extracts and copy slices)
     * and {@code lookups} (lookup captures), with the same age rule and the same result-file exclusion.
     * A folder left empty is removed. Database rows (RunResult, AutomationExecution, findings) are untouched; their
     * stored extract paths simply stop resolving, which the download descriptor and replay already report in words.
     */
    static Map<String, Object> purgeExtractFiles(def ec, Integer retentionDays) {
        String runsLocation = DataManagerSupport.resolveReconciliationRunsLocation(ec)
        File runsDir = runsLocation ? ec.resource.getLocationReference(runsLocation)?.getFile() : null
        long cutoffMillis = ec.user.nowTimestamp.getTime() - (retentionDays * 24L * 60L * 60L * 1000L)
        int scanned = 0, deleted = 0, retained = 0, foldersRemoved = 0, inUseFolders = 0
        List<Map> failed = []
        if (runsDir != null && runsDir.isDirectory()) {
            Set<String> inUse = filesActiveRunsRead(ec)
            runsDir.listFiles()?.findAll { it.isDirectory() }?.each { File runDir ->
                runDir.listFiles()?.findAll { it.isDirectory() && EXTRACT_FOLDER.matcher(it.name).matches() }?.each { File extractDir ->
                    // A folder an active run still reads stays whole, sidecars included (S19 QA): a retry checks its files at
                    // plan time, and a purge between that check and its read would take them away.
                    String folderPrefix = extractDir.canonicalPath + File.separator
                    if (inUse.any { it.startsWith(folderPrefix) }) {
                        inUseFolders++
                        return
                    }
                    // DAR-BE-318: interactive extracts and copy slices sit one level deeper, in <ts>/file1-api and file2-api.
                    List<File> scanDirs = [extractDir]
                    extractDir.listFiles()?.findAll { it.isDirectory() && API_EXTRACT_FOLDER.matcher(it.name).matches() }
                            ?.each { scanDirs.add(it) }
                    scanDirs.each { File scanDir ->
                        scanDir.listFiles()?.findAll { it.isFile() }?.each { File file ->
                            String shown = "${runDir.name}/${extractDir.name}/${scanDir == extractDir ? '' : scanDir.name + '/'}${file.name}".toString()
                            if (OutputPathSupport.isGeneratedResultFile(file.name)) return
                            scanned++
                            if (file.lastModified() > cutoffMillis) { retained++; return }
                            try {
                                if (file.delete()) deleted++
                                else failed.add([fileName: shown, errorMessage: "Delete returned false"])
                            } catch (Exception e) {
                                failed.add([fileName: shown, errorMessage: e.message ?: "Delete failed"])
                            }
                        }
                        if (scanDir != extractDir && !scanDir.listFiles() && scanDir.delete()) foldersRemoved++
                    }
                    if (!extractDir.listFiles() && extractDir.delete()) foldersRemoved++
                }
            }
        }
        String statusMessage = "Extract purge complete. Scanned=${scanned}, Deleted=${deleted}, Retained=${retained}, " +
                "FoldersRemoved=${foldersRemoved}, InUseFolders=${inUseFolders}, Failed=${failed.size()}"
        if (failed) logger.warn("Reconciliation extract purge completed with failures: ${statusMessage}")
        else logger.info("Reconciliation extract purge completed: ${statusMessage}")
        return [retentionDays: retentionDays, outputLocation: runsLocation, cutoffTimestamp: cutoffMillis, scannedCount: scanned,
                deletedCount: deleted, retainedCount: retained, foldersRemovedCount: foldersRemoved, inUseFolderCount: inUseFolders,
                failedFiles: failed, statusMessage: statusMessage]
    }

    /**
     * The extract files an active run still reads, as canonical paths: the file1/file2 paths stamped on every tenant's pending
     * or running run result and automation execution. A retry queued against an older execution is a pending execution
     * stamped with that execution's files (ExtractReplaySupport.replayResults).
     */
    private static Set<String> filesActiveRunsRead(def ec) {
        String dataManagerLocation = DataManagerSupport.resolveDataManagerLocation(ec)
        File root = DataManagerSupport.resolveDirectoryFile(ec, dataManagerLocation, false)
        Set<String> paths = [] as Set
        [DarpanEntityConstants.RECONCILIATION_RUN_RESULT, DarpanEntityConstants.RECONCILIATION_AUTOMATION_EXECUTION].each { String entityName ->
            List rows = TenantScopedFinder.findGlobalUnscoped(ec, entityName,
                    "extract purge: every tenant's active runs keep the extract files they read")
                    .condition("statusEnumId", "in", ACTIVE_STATUSES as List).useCache(false).list() ?: []
            rows.each { row ->
                ["file1DataManagerPath", "file2DataManagerPath"].each { String field ->
                    File file = (File) DataManagerSupport.landedFile(normalize(row.get(field)), dataManagerLocation, root)?.file
                    if (file != null) paths.add(file.canonicalPath)
                }
            }
        }
        return paths
    }

    /** The folders inside an extract folder that are purged like extracts (DAR-BE-318): interactive extracts and copy slices (file1-api, file2-api) and lookup captures (lookups). */
    static final java.util.regex.Pattern API_EXTRACT_FOLDER = ~/^(file[12]-api|lookups)$/

    /** ExtractReplaySupport's extract folders: a run timestamp, then optionally -FILE_1/-FILE_2, then optionally -recheck. */
    static final java.util.regex.Pattern EXTRACT_FOLDER = ~/^\d{8}-\d{9}(-FILE_[12])?(-recheck)?$/

    static Map<String, Object> purgeGeneratedOutputFiles(def ec, Integer retentionDays, String outputLocation,
            boolean usingDefaultOutputLocation) {
        def outputDirRef = ec.resource.getLocationReference(outputLocation)
        long cutoffMillis = ec.user.nowTimestamp.getTime() - (retentionDays * 24L * 60L * 60L * 1000L)
        int scanned = 0
        int deletedRows = 0
        int retained = 0
        List<Map> failed = []
        List<String> deletedFileNames = []

        def scanOutputFile = { String fileName, long lastModified, Closure<Boolean> deleteFile ->
            if (!fileName) return
            String lowerName = fileName.toLowerCase()
            if (usingDefaultOutputLocation) {
                if (!OutputPathSupport.isGeneratedResultFile(fileName)) return
            } else if (!(lowerName.endsWith(".csv") || lowerName.endsWith(".json"))) {
                return
            }

            scanned++
            if (lastModified > cutoffMillis) {
                retained++
                return
            }

            try {
                boolean deletedOk = deleteFile.call()
                if (deletedOk) {
                    deletedRows++
                } else {
                    failed.add([fileName: fileName, errorMessage: "Delete returned false"])
                }
            } catch (Exception e) {
                failed.add([fileName: fileName, errorMessage: e.message ?: "Delete failed"])
            }
        }
        def scanEntry = { entry ->
            if (!entry.isFile()) return

            scanOutputFile(entry.getFileName(), entry.getLastModified() ?: 0L) {
                def entryFile = entry.getFile()
                if (entryFile != null) return entryFile.delete()
                if (entry.metaClass.respondsTo(entry, "delete")) return entry.delete()
                return false
            }
        }
        def scanFile = { File file ->
            if (!file.isFile()) return
            scanOutputFile(file.name, file.lastModified()) { ->
                String relative = DataManagerSupport.relativeDataManagerPath(ec, file)
                boolean deletedOk = file.delete()
                if (deletedOk && relative) deletedFileNames.add(relative)
                return deletedOk
            }
        }

        if (outputDirRef != null && outputDirRef.getExists()) {
            File outputDirFile = outputDirRef.getFile()
            if (usingDefaultOutputLocation && outputDirFile?.exists()) {
                outputDirFile.eachFileRecurse(FileType.FILES) { File file ->
                    scanFile(file)
                }
            } else {
                def entries = outputDirRef.getDirectoryEntries() ?: []
                entries.each { entry -> scanEntry(entry) }
            }
        }

        // DAR-BE-385: the rows of the deleted results are marked removed, so the list (paged in the database) stops showing them.
        long markedRows = markResultsRemoved(ec, deletedFileNames, null)
        String statusMessage = "Purge complete. Scanned=${scanned}, Deleted=${deletedRows}, Retained=${retained}, Failed=${failed.size()}, RunRowsMarkedRemoved=${markedRows}"
        if (failed) {
            logger.warn("Reconciliation purge completed with failures: ${statusMessage}")
        } else {
            logger.info("Reconciliation purge completed: ${statusMessage}")
        }

        return [
                retentionDays : retentionDays,
                outputLocation: outputLocation,
                cutoffTimestamp: cutoffMillis,
                scannedCount  : scanned,
                deletedCount  : deletedRows,
                retainedCount : retained,
                failedFiles   : failed,
                statusMessage : statusMessage,
        ]
    }

    private static boolean isActiveRunResultStatus(Object rawStatusEnumId) {
        ACTIVE_STATUSES.contains(normalize(rawStatusEnumId))
    }

    protected static boolean shouldListRunResultWithoutFile(def runResult) {
        // FAILED rows are listed too: a failed run produces no file, and hiding it made failures
        // invisible in run history (the UI's optimistic Running card ghosted with no failure shown).
        String statusEnumId = normalize(runResult?.statusEnumId)
        return normalize(runResult?.reconciliationRunResultId) &&
                (isActiveRunResultStatus(statusEnumId) || STATUS_FAILED == statusEnumId)
    }

    protected static boolean canAccessRunResult(def ec, def runResult) {
        String activeTenantUserGroupId = normalize(TenantAccessSupport.currentActiveTenantUserGroupId(ec))
        if (!activeTenantUserGroupId) return false
        String resultTenantUserGroupId = normalize(runResult?.companyUserGroupId)
        return resultTenantUserGroupId && resultTenantUserGroupId == activeTenantUserGroupId
    }
}
