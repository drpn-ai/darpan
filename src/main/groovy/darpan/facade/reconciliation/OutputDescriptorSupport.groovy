package darpan.facade.reconciliation

import darpan.common.DarpanEntityConstants
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.FacadeSupport
import darpan.facade.common.TenantScopedFinder
import darpan.reconciliation.core.RunCounts
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

import java.sql.Timestamp

import static darpan.common.ValueSupport.fileNameFromPath
import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeLong

/**
 * Descriptor building, output/artifact document parsing, date-range derivation, and CSV rendering
 * for reconciliation generated outputs. Extracted from {@link ReconciliationOutputSupport}
 * (MACH P1 decomposition) with zero behavior change — that class remains the facade orchestrator
 * (and keeps thin static delegates for external callers) and owns the status constants referenced
 * here; path/file resolution helpers live in {@link OutputPathSupport}.
 */
class OutputDescriptorSupport {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(OutputDescriptorSupport)

    static Map<String, Object> parseOutputDocument(File file) {
        if (file == null || !file.exists() || !file.isFile()) return [:]
        if (OutputPathSupport.sourceFormatForFile(file.name) != "json") return [:]
        try {
            return parseGeneratedOutputText(file.getText("UTF-8"))
        } catch (Exception ignored) {
            return [:]
        }
    }

    static Map<String, Object> parseGeneratedOutputText(String rawText) {
        if (!(rawText?.trim())) return [:]
        def parsed = new JsonSlurper().parseText(rawText)
        return parsed instanceof Map ? (Map<String, Object>) parsed : [:]
    }

    /** Source extract artifacts can be multi-GB, so only this bounded prefix may ever be read from them. */
    static final int ARTIFACT_HEADER_SCAN_CHARS = 64 * 1024

    /**
     * Bounded replacement for the retired full-artifact parse: reads at most
     * {@link #ARTIFACT_HEADER_SCAN_CHARS} from the artifact and extracts only a leading top-level
     * {@code metadata} object. Returns an empty map when the file is missing, not JSON, or the
     * metadata object is absent or unclosed within the scan window.
     */
    protected static Map<String, Object> readArtifactMetadataHeader(def ec, Object rawPath) {
        String safePath = DataManagerSupport.relativeStamp(ec, rawPath)
        if (!safePath || OutputPathSupport.sourceFormatForFile(safePath) != "json") return [:]

        File artifactFile = DataManagerSupport.resolveDataManagerFile(ec, safePath, false)
        if (artifactFile == null || !artifactFile.exists() || !artifactFile.isFile()) return [:]

        try {
            String metadataJson = extractJsonObjectForKey(readHead(artifactFile), '"metadata"')
            if (!metadataJson) return [:]
            def parsed = new JsonSlurper().parseText(metadataJson)
            return parsed instanceof Map ? (Map<String, Object>) parsed : [:]
        } catch (Exception ignored) {
            return [:]
        }
    }

    /**
     * DAR-BE-146/148: a result document's metadata and summary, all a list row, a search target or an
     * ownership fallback is built from, read from its bounded head. writeDiffDatasetOutput writes both
     * as header lines before "differences" (DiffDocumentStreamSupport); a document that does not have
     * both there is parsed whole, as before.
     */
    static Map<String, Object> readOutputDocumentHeader(File file) {
        if (file == null || !file.exists() || !file.isFile()) return [:]
        if (OutputPathSupport.sourceFormatForFile(file.name) != "json") return [:]
        try {
            String head = readHead(file)
            String metadataJson = extractJsonObjectForKey(head, '"metadata"')
            // Looked for past the metadata object, so a "summary" key inside metadata is never taken for it.
            String summaryJson = metadataJson ?
                    extractJsonObjectForKey(head.substring(head.indexOf(metadataJson) + metadataJson.length()), '"summary"') : null
            if (metadataJson && summaryJson) {
                JsonSlurper slurper = new JsonSlurper()
                return [metadata: slurper.parseText(metadataJson), summary: slurper.parseText(summaryJson)] as Map<String, Object>
            }
        } catch (Exception ignored) {
        }
        return parseOutputDocument(file)
    }

    /** At most {@link #ARTIFACT_HEADER_SCAN_CHARS} from the start of the file. */
    private static String readHead(File file) {
        char[] buffer = new char[ARTIFACT_HEADER_SCAN_CHARS]
        int read = 0
        file.withReader("UTF-8") { Reader reader ->
            while (read < buffer.length) {
                int count = reader.read(buffer, read, buffer.length - read)
                if (count < 0) break
                read += count
            }
        }
        return new String(buffer, 0, Math.max(read, 0))
    }

    /** Quote/escape-aware extraction of the {@code {...}} value following keyToken; null if absent or unclosed. */
    protected static String extractJsonObjectForKey(String head, String keyToken) {
        int keyIndex = head != null ? head.indexOf(keyToken) : -1
        if (keyIndex < 0) return null
        int cursor = keyIndex + keyToken.length()
        while (cursor < head.length() && (head[cursor] == ":" || head[cursor].trim().isEmpty())) cursor++
        if (cursor >= head.length() || head[cursor] != "{") return null

        boolean inString = false
        boolean escaped = false
        int depth = 0
        for (int i = cursor; i < head.length(); i++) {
            String c = head[i]
            if (escaped) { escaped = false; continue }
            if (c == "\\") { if (inString) escaped = true; continue }
            if (c == '"') { inString = !inString; continue }
            if (inString) continue
            if (c == "{") depth++
            else if (c == "}") { depth--; if (depth == 0) return head.substring(cursor, i + 1) }
        }
        return null
    }

    static Map<String, Object> buildGeneratedOutputSourceDetails(def ec, Object rawFileName, Map<String, Object> outputDocument) {
        def runResult = ReconciliationOutputSupport.resolveRunResultForArtifactPath(ec, rawFileName)
        if (runResult == null) return buildGeneratedOutputSourceDetailsFromArtifactFolder(ec, rawFileName, outputDocument)

        Map<String, Object> metadata = outputDocument?.metadata instanceof Map ? (Map<String, Object>) outputDocument.metadata : [:]
        return buildRunResultSourceDetails(ec, runResult, metadata)
    }

    /** Normalized result-file path for a run row, empty until WRITE_OUTPUT sets resultDataManagerPath. */
    static String resolveRunResultFileName(def ec, def runResult) {
        return DataManagerSupport.relativeStamp(ec, runResult?.resultDataManagerPath)
    }

    /**
     * Source details straight off a ReconciliationRunResult row, usable mid-run before any output
     * document exists. When metadata carries no labels the descriptor omits label entirely —
     * darpan-ui falls back to its per-side system labels, which beats baking in a "File 1"
     * placeholder here. File descriptors appear as extract stages populate the file paths on
     * the run row, which is what lets the live run view show files incrementally.
     */
    static Map<String, Object> buildRunResultSourceDetails(def ec, def runResult, Map<String, Object> metadata) {
        if (runResult == null) return null
        metadata = metadata ?: [:]
        def automationExecution = resolveAutomationExecutionForRunResult(ec, runResult)

        // Lazy chain: the run row's own window comes first because it is the only source that exists
        // for the whole life of the run -- the diff document is not written until WRITE_OUTPUT, and a
        // manually started run has no execution row at all. Artifact headers stay last, and
        // readArtifactMetadataHeader never reads past its bounded prefix.
        Map<String, Object> dateRange = firstDateRange(metadata) ?: dateRangeFromRunResult(runResult) ?:
                dateRangeFromExecution(ec, automationExecution) ?:
                firstDateRange(readArtifactMetadataHeader(ec, runResult.file1DataManagerPath)) ?:
                firstDateRange(readArtifactMetadataHeader(ec, runResult.file2DataManagerPath))

        // The zone is filled into whichever branch won. Artifact and diff-document metadata carry the
        // instants but have never carried the zone they were anchored in, and without it the screen
        // resolves the covered calendar day in the VIEWER's zone -- so two people read different days
        // for one run. Runs older than the column still answer nothing, which the UI reports as not
        // recorded rather than guessing.
        if (dateRange && !dateRange.timeZone) {
            String anchoredZone = normalize(runResult.windowTimeZone) ?:
                    automationWindowTimeZone(ec, normalize(automationExecution?.automationId))
            if (anchoredZone) dateRange = (dateRange + [timeZone: anchoredZone]) as Map<String, Object>
        }

        List<Map<String, Object>> files = [
                sourceFileDescriptor(ec, runResult, "file1", normalize(metadata.file1Label ?: metadata.json1Label)),
                sourceFileDescriptor(ec, runResult, "file2", normalize(metadata.file2Label ?: metadata.json2Label)),
        ].findAll { it != null } as List<Map<String, Object>>

        return assembleSourceDetails(metadata, dateRange, files)
    }

    protected static Map<String, Object> buildGeneratedOutputSourceDetailsFromArtifactFolder(def ec, Object rawFileName,
            Map<String, Object> outputDocument) {
        String resultPath = DataManagerSupport.relativeStamp(ec, rawFileName)
        if (!resultPath?.contains("/") || !OutputPathSupport.isGeneratedResultFile(resultPath)) return null

        String runFolderPath = OutputPathSupport.parentPath(resultPath)
        if (!runFolderPath) return null

        Map<String, Object> metadata = outputDocument?.metadata instanceof Map ? (Map<String, Object>) outputDocument.metadata : [:]
        List<Map<String, Object>> files = [
                sourceFileDescriptorFromRunFolder(ec, runFolderPath, "file1", normalize(metadata.file1Label ?: metadata.json1Label) ?: "File 1"),
                sourceFileDescriptorFromRunFolder(ec, runFolderPath, "file2", normalize(metadata.file2Label ?: metadata.json2Label) ?: "File 2"),
        ].findAll { it != null } as List<Map<String, Object>>

        // Same lazy/bounded constraint as the run-result path: header prefix only, never a full parse.
        Map<String, Object> dateRange = firstDateRange(metadata) ?: files.findResult { Map<String, Object> fileDescriptor ->
            firstDateRange(readArtifactMetadataHeader(ec, fileDescriptor.filePath))
        }

        return assembleSourceDetails(metadata, dateRange, files)
    }

    /** Null when there is nothing to describe; API mode when the window, the metadata or an api run folder says so. */
    private static Map<String, Object> assembleSourceDetails(Map<String, Object> metadata, Map<String, Object> dateRange,
            List<Map<String, Object>> files) {
        if (!files && !dateRange) return null

        boolean isApiMode = isApiSourceDetailsMode(metadata, dateRange) ||
                files.any { Map<String, Object> fileDescriptor -> (fileDescriptor.filePath as String)?.contains("-api/") }
        Map<String, Object> sourceDetails = [
                mode : isApiMode ? "API" : "FILES",
                files: files,
        ]
        if (dateRange) sourceDetails.dateRange = dateRange
        return sourceDetails
    }

    protected static boolean isApiSourceDetailsMode(Map<String, Object> metadata, Map<String, Object> dateRange) {
        String metadataMode = normalize(metadata?.inputMode ?: metadata?.sourceMode ?: metadata?.mode)?.toUpperCase()
        return dateRange != null || metadataMode?.contains("API") == true
    }

    protected static def resolveAutomationExecutionForRunResult(def ec, def runResult) {
        String resultId = normalize(runResult?.reconciliationRunResultId)
        List<String> resultPathCandidates = OutputPathSupport.dataManagerPathCandidates(ec, runResult?.resultDataManagerPath)
        def finder = ec?.entity?.find(DarpanEntityConstants.RECONCILIATION_AUTOMATION_EXECUTION)
        if (finder == null) return null

        if (resultId) {
            def execution = TenantScopedFinder.findTenantScoped(ec,
                    DarpanEntityConstants.RECONCILIATION_AUTOMATION_EXECUTION)
                    .condition("reconciliationRunResultId", resultId)
                    .useCache(false)
                    .one()
            if (execution != null) return execution
        }

        if (resultPathCandidates) {
            def execution = TenantScopedFinder.findTenantScoped(ec,
                    DarpanEntityConstants.RECONCILIATION_AUTOMATION_EXECUTION)
                    .condition("resultDataManagerPath", "in", resultPathCandidates)
                    .useCache(false)
                    .one()
            if (execution != null) return execution
        }
        return null
    }

    protected static Map<String, Object> sourceFileDescriptor(def ec, def runResult, String side, String label) {
        boolean file1 = side == "file1"
        String filePath = DataManagerSupport.relativeStamp(ec, file1 ? runResult?.file1DataManagerPath : runResult?.file2DataManagerPath)
        String fileName = normalize(file1 ? runResult?.file1Name : runResult?.file2Name) ?: fileNameFromPath(filePath)
        if (!filePath && !fileName) return null

        String sourceFormat = OutputPathSupport.sourceFormatForFile(fileName ?: filePath)
        return [
                side            : side,
                label           : label,
                fileName        : fileName ?: filePath,
                filePath        : filePath,
                downloadFileName: fileName ?: fileNameFromPath(filePath),
                sourceFormat    : sourceFormat,
                // DAR-BE-271: an extract is purged after 7 days while the run keeps its path, so offer the download only
                // while the file is still there.
                canDownload     : (filePath && sourceFormat && sourceFileExists(ec, filePath)) as Boolean,
        ].findAll { entry -> entry.value != null && entry.value != "" } as Map<String, Object>
    }

    private static boolean sourceFileExists(def ec, String dataManagerRelativePath) {
        try {
            File file = DataManagerSupport.resolveDataManagerFile(ec, dataManagerRelativePath, false)
            return file != null && file.isFile()
        } catch (Exception ignored) {
            return false
        }
    }

    protected static Map<String, Object> sourceFileDescriptorFromRunFolder(def ec, String runFolderPath, String side, String label) {
        File sourceFile = OutputPathSupport.resolveSourceArtifactFile(ec, runFolderPath, side)
        if (sourceFile == null) return null

        String filePath = DataManagerSupport.relativeDataManagerPath(ec, sourceFile)
        String sourceFormat = OutputPathSupport.sourceFormatForFile(sourceFile.name)
        return [
                side            : side,
                label           : label,
                fileName        : sourceFile.name,
                filePath        : filePath,
                downloadFileName: sourceFile.name,
                sourceFormat    : sourceFormat,
                canDownload     : (filePath && sourceFormat) as Boolean,
        ].findAll { entry -> entry.value != null && entry.value != "" } as Map<String, Object>
    }

    protected static Map<String, Object> firstDateRange(Map<String, Object> metadata) {
        if (!metadata) return null
        String start = normalize(
                metadata.windowStart ?:
                metadata.windowStartUtc ?:
                metadata.windowStartDate ?:
                metadata.childWindowStart ?:
                metadata.childWindowStartDate ?:
                isoFromEpochMillis(metadata.windowStartEpochMillis) ?:
                metadata.fromDate ?:
                metadata.dateFrom
        )
        String end = normalize(
                metadata.windowEnd ?:
                metadata.windowEndUtc ?:
                metadata.windowEndDate ?:
                metadata.childWindowEnd ?:
                metadata.childWindowEndDate ?:
                isoFromEpochMillis(metadata.windowEndEpochMillis) ?:
                metadata.toDate ?:
                metadata.dateTo
        )
        return start || end ? [start: start, end: end].findAll { entry -> entry.value } as Map<String, Object> : null
    }

    protected static String isoFromEpochMillis(Object value) {
        Long millis = normalizeLong(value)
        if (millis == null) return null
        try {
            return new Date(millis).toInstant().toString()
        } catch (Exception ignored) {
            return null
        }
    }

    /**
     * A window boundary as an unambiguous instant.
     *
     * normalize() is Timestamp.toString(), which renders in the JVM's default zone and marks it
     * nowhere -- so "2026-09-01 17:00:00.0" reached the browser and was read as the VIEWER's local
     * time, in a zone that had nothing to do with the run. An ISO instant carries its own offset
     * and cannot be misread.
     */
    protected static String isoInstant(Object value) {
        if (value instanceof Timestamp) return ((Timestamp) value).toInstant().toString()
        return normalize(value)
    }

    /**
     * The API window this run actually used, stamped onto the run row at beginRun. Runs created
     * before that column existed read null here and fall through to the older sources, so no
     * backfill is needed.
     */
    protected static Map<String, Object> dateRangeFromRunResult(def runResult) {
        if (runResult == null) return null
        String start = isoInstant(runResult.windowStartDate)
        String end = isoInstant(runResult.windowEndDate)
        // The zone the window was anchored in. Null on runs that predate the column, which the UI
        // reports as not recorded rather than guessing.
        String timeZone = normalize(runResult.windowTimeZone)
        return start || end
                ? [start: start, end: end, timeZone: timeZone].findAll { entry -> entry.value } as Map<String, Object>
                : null
    }

    protected static Map<String, Object> dateRangeFromExecution(def ec, def execution) {
        if (execution == null) return null
        String start = isoInstant(execution.childWindowStartDate ?: execution.windowStartDate)
        String end = isoInstant(execution.childWindowEndDate ?: execution.windowEndDate)
        // An execution row has no zone of its own; the automation that produced it does, and that is
        // the zone its windows were anchored in.
        String timeZone = automationWindowTimeZone(ec, normalize(execution.automationId))
        return start || end
                ? [start: start, end: end, timeZone: timeZone].findAll { entry -> entry.value } as Map<String, Object>
                : null
    }

    protected static String automationWindowTimeZone(def ec, String automationId) {
        if (ec == null || !automationId) return null
        try {
            // Tenant-gated rather than a bare disableAuthz: a zone is small, but it is still one
            // tenant's configuration, and the ratchet test exists to stop exactly this shortcut.
            def automation = TenantScopedFinder.findTenantScopedByIdQuiet(
                    ec, "darpan.reconciliation.ReconciliationAutomation", "automationId", automationId)
            return automation == null ? null : normalize(automation.windowTimeZone)
        } catch (Throwable ignored) {
            // Naming the zone is a nicety on a descriptor path; failing to read it must never take
            // the run result screen down with it.
            return null
        }
    }

    /**
     * A run's own result document as a descriptor, from its bounded header (metadata and summary,
     * {@link #readOutputDocumentHeader}), never the whole document: run#SavedRunDiff parsed every difference after every run
     * only to fill these fields. A document it cannot read carries no counts (run history then reads a missing total as 0),
     * so that is logged.
     */
    static Map<String, Object> describeGeneratedOutput(File outputFile, String fileName, Timestamp fallbackCreatedDate) {
        boolean present = outputFile != null && outputFile.exists()
        Map<String, Object> outputDocument = present ? readOutputDocumentHeader(outputFile) : [:]
        if (present && !outputDocument && OutputPathSupport.sourceFormatForFile(outputFile.name) == "json") {
            logger.warn("Could not read the metadata and summary of result document ${outputFile.name}; its descriptor has no counts")
        }
        return buildGeneratedOutputDescriptor(fileName, outputDocument, present ? outputFile.length() : 0L,
                present ? new Timestamp(outputFile.lastModified()) : fallbackCreatedDate)
    }

    static Map<String, Object> buildGeneratedOutputDescriptor(String fileName, Map<String, Object> diffDocument,
            long sizeBytes, Timestamp createdDate) {
        Map metadata = diffDocument?.metadata instanceof Map ? (Map) diffDocument.metadata : [:]
        Map summary = diffDocument?.summary instanceof Map ? (Map) diffDocument.summary : [:]
        String sourceFormat = OutputPathSupport.sourceFormatForFile(fileName)

        Map<String, Object> descriptor = [
                fileName                : fileName,
                sourceFormat            : sourceFormat,
                availableFormats        : OutputPathSupport.availableFormatsForSource(sourceFormat),
                preferredDownloadFormat : OutputPathSupport.availableFormatsForSource(sourceFormat).contains("csv") ? "csv" : sourceFormat,
                companyUserGroupId      : normalize(metadata.companyUserGroupId),
                savedRunId              : normalize(metadata.savedRunId ?: metadata.reconciliationMappingId ?: metadata.ruleSetId),
                savedRunName            : normalize(metadata.savedRunName ?: metadata.reconciliationMappingName ?: metadata.ruleSetName),
                savedRunType            : normalize(metadata.savedRunType ?: (normalize(metadata.ruleSetId) ? "ruleset" : (normalize(metadata.reconciliationMappingId) ? "mapping" : null))),
                reconciliationMappingId : normalize(metadata.reconciliationMappingId),
                mappingName             : normalize(metadata.reconciliationMappingName),
                ruleSetId               : normalize(metadata.ruleSetId),
                compareScopeId          : normalize(metadata.compareScopeId),
                compareScopeDescription : normalize(metadata.compareScopeDescription),
                reconciliationType      : normalize(metadata.reconciliation ?: metadata.reconciliationType),
                file1Label              : normalize(metadata.file1Label ?: metadata.json1Label),
                file2Label              : normalize(metadata.file2Label ?: metadata.json2Label),
                totalDifferences        : normalizeLong(firstPresent(summary.totalDifferences, summary.differenceCount)),
                onlyInFile1Count        : normalizeLong(firstPresent(summary.onlyInFile1Count, summary.onlyInJson1Count)),
                onlyInFile2Count        : normalizeLong(firstPresent(summary.onlyInFile2Count, summary.onlyInJson2Count)),
                createdDate             : createdDate,
                sizeBytes               : sizeBytes,
                statusEnumId            : ReconciliationOutputSupport.STATUS_SUCCEEDED,
                statusLabel             : ReconciliationOutputSupport.STATUS_LABELS[ReconciliationOutputSupport.STATUS_SUCCEEDED],
                resultAvailable         : true,
        ]
        // DAR-BE-404: the counts record the document's summary describes (the tile contract's counts), when it has one
        if (summary) descriptor.counts = RunCounts.ofStored(null, summary).toContract()
        return descriptor
    }

    static Map<String, Object> buildRunResultDescriptor(def ec, def runResult, File resultFile,
            Map<String, Object> outputDocument) {
        String fileName = DataManagerSupport.relativeStamp(ec, runResult?.resultDataManagerPath)
        boolean resultAvailable = fileName && resultFile?.exists() && resultFile.isFile()
        Map<String, Object> descriptor = resultAvailable ?
                buildGeneratedOutputDescriptor(fileName, outputDocument ?: [:], resultFile.length(), new Timestamp(resultFile.lastModified())) :
                [
                        fileName               : "",
                        sourceFormat           : "",
                        availableFormats       : [],
                        preferredDownloadFormat: null,
                        createdDate            : timestampValue(runResult?.createdDate ?: runResult?.startedDate ?: runResult?.lastUpdatedDate),
                        sizeBytes              : 0L,
                        resultAvailable        : false,
                ]

        String statusEnumId = normalize(runResult?.statusEnumId) ?: ReconciliationOutputSupport.STATUS_SUCCEEDED
        descriptor.reconciliationRunResultId = normalize(runResult?.reconciliationRunResultId)
        descriptor.companyUserGroupId = descriptor.companyUserGroupId ?: normalize(runResult?.companyUserGroupId)
        descriptor.savedRunId = descriptor.savedRunId ?: normalize(runResult?.savedRunId ?: runResult?.reconciliationMappingId ?: runResult?.ruleSetId)
        descriptor.savedRunType = descriptor.savedRunType ?: normalize(runResult?.savedRunType)
        descriptor.reconciliationMappingId = descriptor.reconciliationMappingId ?: normalize(runResult?.reconciliationMappingId)
        descriptor.ruleSetId = descriptor.ruleSetId ?: normalize(runResult?.ruleSetId)
        descriptor.compareScopeId = descriptor.compareScopeId ?: normalize(runResult?.compareScopeId)
        descriptor.reconciliationType = descriptor.reconciliationType ?: normalize(runResult?.reconciliationType)
        // DAR-BE-404 OC-4: the run's counts record, the same one the result page's tiles read (stored on the row, else
        // RunCounts' computed fallback from the row and the document's summary). A run with no counts yet (live, no
        // document) keeps them absent, never 0.
        Map summary = outputDocument?.summary instanceof Map ? (Map) outputDocument.summary : null
        if (runResult?.differenceCount != null || summary) {
            RunCounts record = RunCounts.ofStored((Map) runResult, summary)
            descriptor.counts = record.toContract()
            descriptor.totalDifferences = record.total
            descriptor.onlyInFile1Count = record.twoSided ? record.missingInFile2 : null
            descriptor.onlyInFile2Count = record.twoSided ? record.missingInFile1 : null
        } else {
            descriptor.totalDifferences = null
            descriptor.onlyInFile1Count = null
            descriptor.onlyInFile2Count = null
        }
        descriptor.createdDate = descriptor.createdDate ?: timestampValue(runResult?.createdDate ?: runResult?.startedDate ?: runResult?.lastUpdatedDate)
        descriptor.startedDate = timestampValue(runResult?.startedDate)
        descriptor.completedDate = timestampValue(runResult?.completedDate)
        descriptor.lastUpdatedDate = timestampValue(runResult?.lastUpdatedDate)
        descriptor.statusEnumId = statusEnumId
        descriptor.statusLabel = resolveStatusLabel(ec, statusEnumId)
        // Live-run fields maintained by RunObservability; null on legacy/terminal rows so the UI
        // can distinguish "no live detail" from a zero-progress run.
        descriptor.currentStage = normalize(runResult?.currentStage)
        Object progressPercent = runResult?.progressPercent
        descriptor.progressPercent = progressPercent != null ? (progressPercent as Integer) : null
        descriptor.resultAvailable = resultAvailable
        return descriptor
    }

    /** The first value that is there at all (OC57): a count of 0 is a count, never a missing one. */
    private static Object firstPresent(Object... values) {
        return values.find { it != null }
    }

    static boolean matchesGeneratedOutputDescriptor(Map<String, Object> descriptor, String savedRunId, String search) {
        String savedRunIdFilter = normalize(savedRunId)
        String descriptorSavedRunId = normalize(descriptor?.savedRunId ?: descriptor?.reconciliationMappingId ?: descriptor?.ruleSetId)
        if (savedRunIdFilter && descriptorSavedRunId != savedRunIdFilter) return false

        String normalizedSearch = normalize(search)?.toLowerCase()
        if (!normalizedSearch) return true

        return [
                descriptor?.fileName,
                descriptor?.savedRunId,
                descriptor?.savedRunName,
                descriptor?.savedRunType,
                descriptor?.reconciliationMappingId,
                descriptor?.mappingName,
                descriptor?.ruleSetId,
                descriptor?.compareScopeId,
                descriptor?.compareScopeDescription,
                descriptor?.file1Label,
                descriptor?.file2Label,
                descriptor?.reconciliationType,
                descriptor?.statusEnumId,
                descriptor?.statusLabel
        ].any { value ->
            String normalizedValue = normalize(value)?.toLowerCase()
            normalizedValue?.contains(normalizedSearch)
        }
    }

    protected static String resolveStatusLabel(def ec, String statusEnumId) {
        String normalizedStatusEnumId = normalize(statusEnumId)
        if (!normalizedStatusEnumId) return null

        try {
            def enumValue = ec?.entity?.find("moqui.basic.Enumeration")
                    ?.condition("enumId", normalizedStatusEnumId)
                    ?.useCache(true)
                    ?.one()
            if (enumValue) return FacadeSupport.enumLabel(enumValue)
        } catch (Exception ignored) {
        }

        return ReconciliationOutputSupport.STATUS_LABELS[normalizedStatusEnumId] ?: normalizedStatusEnumId
    }

    protected static long outputRowSortTime(Map<String, Object> outputFile) {
        File file = outputFile?.file instanceof File ? (File) outputFile.file : null
        if (file?.exists()) return file.lastModified()
        Timestamp timestamp = timestampValue(outputFile?.createdDate ?: outputFile?.runResult?.createdDate ?:
                outputFile?.runResult?.startedDate ?: outputFile?.runResult?.lastUpdatedDate)
        return timestamp?.time ?: 0L
    }

    /**
     * DAR-BE-413: the result's differences as CSV, written to {@code out} one row at a time (a document runs to GBs; it is
     * never parsed whole). The columns follow the first row. Returns what the read saw: a caller serves the CSV only when
     * the scan is complete, since a cut-off file would write a whole-looking, shorter CSV.
     */
    static DiffDocumentStreamSupport.DiffRowScan writeDifferencesCsv(File resultFile, Appendable out) {
        List<String> csvColumns = null
        DiffDocumentStreamSupport.DiffRowScan scan = DiffDocumentStreamSupport.forEachRow(resultFile) { Map difference ->
            if (csvColumns == null) {
                csvColumns = selectCsvColumns(difference)
                out.append(csvColumns.join(","))
            }
            out.append("\n").append(csvColumns.collect { String columnName ->
                Object rawValue = extractCsvValue(difference, columnName)
                if (columnName == "data" && rawValue != null && !(rawValue instanceof CharSequence)) {
                    rawValue = JsonOutput.toJson(rawValue)
                }
                csvEscape(rawValue?.toString() ?: "")
            }.join(","))
        }
        if (csvColumns == null) out.append(selectCsvColumns([:]).join(","))
        return scan
    }

    protected static List<String> selectCsvColumns(Map<String, Object> firstDifference) {
        if (firstDifference.containsKey("diffType") || firstDifference.containsKey("primaryId")) {
            return ReconciliationOutputSupport.RULESET_CSV_COLUMNS
        }
        return ReconciliationOutputSupport.LEGACY_CSV_COLUMNS
    }

    protected static Object extractCsvValue(Map<String, Object> difference, String columnName) {
        switch (columnName) {
            case "diffType":
                return difference.diffType ?: difference.type
            case "primaryId":
                return difference.primaryId ?: difference.id
            case "message":
                return difference.message ?: difference.note
            default:
                return difference[columnName]
        }
    }

    protected static Timestamp timestampValue(Object value) {
        if (value == null) return null
        if (value instanceof Timestamp) return (Timestamp) value
        if (value instanceof Date) return new Timestamp(value.time)
        try {
            return Timestamp.valueOf(value.toString())
        } catch (Exception ignored) {
            return null
        }
    }

    // CSV formula-injection guard: Excel / Google Sheets / Numbers execute cell content beginning with
    // =, +, -, @, tab, or CR as a formula (HYPERLINK, cmd|, etc.) when opening the CSV — even though it
    // is RFC-4180-valid text. Prefix such cells with a leading single quote so spreadsheet apps treat
    // them as text. This is the OWASP-recommended defense. We keep the outer "..." wrapping and the
    // "" double-quote escape; only the *content* gets the leading apostrophe.
    private static final Set<Character> CSV_FORMULA_TRIGGERS = ['='.charAt(0), '+'.charAt(0), '-'.charAt(0),
                                                                '@'.charAt(0), '\t'.charAt(0), '\r'.charAt(0)] as Set

    protected static String csvEscape(String rawValue) {
        String safeValue = rawValue ?: ""
        if (!safeValue.isEmpty() && CSV_FORMULA_TRIGGERS.contains(safeValue.charAt(0))) {
            safeValue = "'" + safeValue
        }
        return "\"${safeValue.replace("\"", "\"\"")}\""
    }
}
