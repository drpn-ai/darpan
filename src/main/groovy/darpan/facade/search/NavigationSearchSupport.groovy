package darpan.facade.search

import darpan.facade.common.ConnectionBin
import darpan.common.DarpanEntityConstants
import darpan.facade.common.FacadeSupport
import darpan.facade.common.PaginationSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.reconciliation.OutputDescriptorSupport
import darpan.facade.reconciliation.ReconciliationOutputSupport
import darpan.facade.reconciliation.ReconciliationSavedRunSupport
import jsonschema.common.JsonSchemaConstants
import jsonschema.common.JsonSchemaUtil

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

class NavigationSearchSupport {

    static final String TYPE_SCHEMA = "schema"
    static final String TYPE_SFTP_SERVER = "sftp-server"
    static final String TYPE_NETSUITE_AUTH = "netsuite-auth"
    static final String TYPE_SAVED_RUN = "saved-run"
    static final String TYPE_RUN_RESULT = "run-result"
    static final List<String> DEFAULT_TYPES = [
            TYPE_RUN_RESULT,
            TYPE_SAVED_RUN,
            TYPE_SFTP_SERVER,
            TYPE_NETSUITE_AUTH,
            TYPE_SCHEMA,
    ]
    static final int MAX_PAGE_SIZE = 50
    /** The newest run rows a search reads for run-result targets, one header each (DAR-BE-385). */
    static final int RUN_RESULT_TARGET_ROWS = 200
    static final Set<String> INTENT_TOKENS = [
            "ask", "darpan", "open", "show", "view", "go", "to", "find", "search", "for", "the",
            "a", "an", "edit", "editing", "manage", "launch", "start", "data", "record", "records",
            "sftp", "server", "servers", "file", "files", "netsuite", "net", "suite", "auth",
            "authentication", "endpoint", "endpoints", "config", "configuration",
            "schema", "schemas", "run", "runs", "result", "results", "diff", "history", "saved"
    ] as Set<String>

    static Map<String, Object> search(def ec, Object rawQuery, Object rawTypes, Object rawPageIndex, Object rawPageSize) {
        int page = Math.max(0, rawPageIndex instanceof Number ? rawPageIndex.intValue() :
                (rawPageIndex?.toString()?.trim()?.isInteger() ? rawPageIndex.toString().trim().toInteger() : 0))
        int size = Math.max(1, Math.min(MAX_PAGE_SIZE, rawPageSize instanceof Number ? rawPageSize.intValue() :
                (rawPageSize?.toString()?.trim()?.isInteger() ? rawPageSize.toString().trim().toInteger() : 20)))
        String query = normalize(rawQuery)
        List<String> queryTokens = tokenize(query)

        Map<String, Object> emptyResult = [
                results   : [],
                pagination: PaginationSupport.pagination(page, size, 0),
        ]
        if (!query || queryTokens.isEmpty()) return emptyResult
        if (!TenantAccessSupport.currentActiveTenantUserGroupId(ec)) return emptyResult

        Set<String> selectedTypes = normalizeTypes(rawTypes)
        List<Map<String, Object>> candidates = []

        if (selectedTypes.contains(TYPE_SFTP_SERVER)) candidates.addAll(collectSftpServerTargets(ec))
        if (selectedTypes.contains(TYPE_NETSUITE_AUTH)) candidates.addAll(collectNetSuiteAuthTargets(ec))
        if (selectedTypes.contains(TYPE_SCHEMA)) candidates.addAll(collectSchemaTargets(ec))
        if (selectedTypes.contains(TYPE_SAVED_RUN)) candidates.addAll(collectSavedRunTargets(ec))
        if (selectedTypes.contains(TYPE_RUN_RESULT)) candidates.addAll(collectGeneratedOutputTargets(ec))

        List<Map<String, Object>> scoredResults = candidates.collectMany { Map<String, Object> candidate ->
            int score = scoreCandidate(candidate, query, queryTokens)
            if (score <= 0) return []
            Map<String, Object> result = new LinkedHashMap<>(candidate)
            result.score = score
            return [result]
        }.sort { Map<String, Object> left, Map<String, Object> right ->
            int scoreCompare = ((right.score ?: 0) as int) <=> ((left.score ?: 0) as int)
            if (scoreCompare != 0) return scoreCompare
            int typeCompare = typeOrder(left.type as String) <=> typeOrder(right.type as String)
            if (typeCompare != 0) return typeCompare
            String leftLabel = normalize(left.label) ?: ""
            String rightLabel = normalize(right.label) ?: ""
            int labelCompare = leftLabel <=> rightLabel
            if (labelCompare != 0) return labelCompare
            return (normalize(left.resultId) ?: "") <=> (normalize(right.resultId) ?: "")
        } as List<Map<String, Object>>

        int totalCount = scoredResults.size()
        int fromIndex = Math.min(page * size, totalCount)
        int toIndex = Math.min(fromIndex + size, totalCount)
        return [
                results   : scoredResults.subList(fromIndex, toIndex).collect { Map<String, Object> result ->
                    result.findAll { String key, Object value -> value != null && !key.startsWith("_") }
                },
                pagination: PaginationSupport.pagination(page, size, totalCount),
        ]
    }

    protected static List<Map<String, Object>> collectSftpServerTargets(def ec) {
        String activeTenantUserGroupId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!activeTenantUserGroupId) return []

        List rows = ec.entity.find(DarpanEntityConstants.SFTP_SERVER)
                .condition("companyUserGroupId", activeTenantUserGroupId)
                .orderBy("description,sftpServerId")
                .useCache(false)
                .list() ?: []
        rows = ConnectionBin.withoutBinned(rows)  // DAR-BE-420: a binned server is not a search target

        return rows.collect { item ->
            String id = normalize(item.sftpServerId)
            String label = normalize(item.description) ?: id
            target(
                    "data:sftp-server:${id}",
                    TYPE_SFTP_SERVER,
                    "Edit SFTP: ${label}",
                    [item.host, item.username ? "as ${item.username}" : null].findAll { it }.join(" ") ?: "Open the SFTP server editor.",
                    "settings-sftp-edit",
                    "/settings/sftp/edit/${encodePathSegment(id)}",
                    [sftpServerId: id],
                    [:],
                    id,
                    DarpanEntityConstants.SFTP_SERVER,
                    [
                            label,
                            id,
                            item.description,
                            item.host,
                            item.username,
                            "sftp",
                            "sftp server",
                            "file server",
                            "edit sftp",
                    ],
                    [
                            id,
                            item.description,
                            item.host,
                            item.username,
                    ]
            )
        }
    }

    protected static List<Map<String, Object>> collectNetSuiteAuthTargets(def ec) {
        String activeTenantUserGroupId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!activeTenantUserGroupId) return []

        List rows = ec.entity.find(DarpanEntityConstants.NS_AUTH_CONFIG)
                .condition("companyUserGroupId", activeTenantUserGroupId)
                .orderBy("description,nsAuthConfigId")
                .useCache(false)
                .list() ?: []
        rows = ConnectionBin.withoutBinned(rows)  // DAR-BE-420: a binned profile is not a search target

        return rows.collect { item ->
            String id = normalize(item.nsAuthConfigId)
            String label = normalize(item.description) ?: id
            String authType = normalize(item.authType) ?: "NONE"
            target(
                    "data:netsuite-auth:${id}",
                    TYPE_NETSUITE_AUTH,
                    "Edit NetSuite Auth: ${label}",
                    "${authType} auth${item.username ? " for ${item.username}" : ""}.",
                    "settings-netsuite-auth-edit",
                    "/settings/netsuite/auth/edit/${encodePathSegment(id)}",
                    [nsAuthConfigId: id],
                    [:],
                    id,
                    DarpanEntityConstants.NS_AUTH_CONFIG,
                    [
                            label,
                            id,
                            item.description,
                            authType,
                            item.username,
                            "netsuite",
                            "net suite",
                            "netsuite auth",
                            "authentication",
                            "edit netsuite auth",
                    ],
                    [
                            id,
                            item.description,
                            authType,
                            item.username,
                    ]
            )
        }
    }

    protected static List<Map<String, Object>> collectSchemaTargets(def ec) {
        String activeTenantUserGroupId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!activeTenantUserGroupId) return []

        JsonSchemaUtil.ensureJsonSchemaTable(ec)
        List rows = ec.entity.find(JsonSchemaConstants.JSON_SCHEMA_ENTITY_NAME)
                .condition("companyUserGroupId", activeTenantUserGroupId)
                .condition("statusId", "Active")
                .orderBy("schemaName,jsonSchemaId")
                .useCache(false)
                .list() ?: []

        return rows.collect { item ->
            String id = normalize(item.jsonSchemaId)
            String label = normalize(item.schemaName) ?: id
            String systemLabel = JsonSchemaUtil.resolveSystemLabel(ec, item.systemEnumId, null, true)
            target(
                    "data:schema:${id}",
                    TYPE_SCHEMA,
                    "Open Schema: ${label}",
                    normalize(item.description) ?: (systemLabel ? "${systemLabel} schema." : "Open the schema editor."),
                    "schemas-editor",
                    "/schemas/editor/${encodePathSegment(id)}",
                    [jsonSchemaId: id],
                    [:],
                    id,
                    JsonSchemaConstants.JSON_SCHEMA_ENTITY_NAME,
                    [
                            label,
                            id,
                            item.description,
                            item.systemEnumId,
                            systemLabel,
                            "schema",
                            "json schema",
                            "schema editor",
                            "open schema",
                    ],
                    [
                            id,
                            label,
                            item.description,
                            item.systemEnumId,
                            systemLabel,
                    ]
            )
        }
    }

    protected static List<Map<String, Object>> collectSavedRunTargets(def ec) {
        // OC193 (OC21): a legacy mapping is no longer a saved run, as list#SavedRuns has it; collectSavedRunRows keeps them for SFTP.
        return ReconciliationSavedRunSupport.collectSavedRunRows(ec)
                .findAll { Map<String, Object> row -> row.runType != ReconciliationSavedRunSupport.RUN_TYPE_MAPPING }
                .collect { Map<String, Object> row ->
            String id = normalize(row.savedRunId)
            String label = normalize(row.runName) ?: id
            List systemLabels = row.systemOptions instanceof Collection ? row.systemOptions.collect { it?.label } : []
            List systemCodes = row.systemOptions instanceof Collection ? row.systemOptions.collect { it?.enumCode ?: it?.enumId } : []
            target(
                    "data:saved-run:${id}",
                    TYPE_SAVED_RUN,
                    "Open Run: ${label}",
                    normalize(row.description) ?:
                            (normalize(row.compareScopeDescription) ?: "Open saved run history."),
                    "reconciliation-run-history",
                    "/reconciliation/run-history/${encodePathSegment(id)}",
                    [savedRunId: id],
                    [:],
                    id,
                    DarpanEntityConstants.RULE_SET,
                    [
                            label,
                            id,
                            row.description,
                            row.runType,
                            row.reconciliationMappingId,
                            row.ruleSetId,
                            row.compareScopeId,
                            row.compareScopeDescription,
                            systemLabels,
                            systemCodes,
                            "saved run",
                            "run history",
                            "reconciliation run",
                            "open run",
                    ].flatten(),
                    [
                            id,
                            label,
                            row.description,
                            row.runType,
                            row.reconciliationMappingId,
                            row.ruleSetId,
                            row.compareScopeId,
                            row.compareScopeDescription,
                            systemLabels,
                            systemCodes,
                    ].flatten()
            )
        }
    }

    /**
     * DAR-BE-385: run results come from the tenant's newest {@value #RUN_RESULT_TARGET_ROWS} run rows, as the run list pages
     * them, plus the legacy files in the tenant's own output folder. It used to walk every result file the list walked and
     * check each one's owner with global path queries, so a search cost what the list did. A result file no run row names
     * is no longer a target, as in the run list.
     */
    protected static List<Map<String, Object>> collectGeneratedOutputTargets(def ec) {
        String activeTenantUserGroupId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        if (!activeTenantUserGroupId) return []

        Set<String> seenFileNames = [] as Set<String>
        List<Map<String, Object>> ownRows = ReconciliationOutputSupport.newestRunRowOutputFiles(ec, RUN_RESULT_TARGET_ROWS)
                .findAll { Map<String, Object> outputFile -> seenFileNames.add(outputFile.fileName as String) }
        List<Map<String, Object>> legacyFiles = ReconciliationOutputSupport.ownLegacyOutputFiles(ec)
                .findAll { Map<String, Object> outputFile -> seenFileNames.add(outputFile.fileName as String) }
        List<Map<String, Object>> outputFiles = ownRows + legacyFiles
        if (!outputFiles) return []

        return outputFiles.collectMany { Map<String, Object> outputFile ->
                    File file = (File) outputFile.file
                    String outputFileName = normalize(outputFile.fileName)
                    if (file == null || !file.exists() || !file.isFile() || !outputFileName) return []
                    // A row came through the tenant-scoped finder: its file is the tenant's. A legacy file is checked (by its folder).
                    if (outputFile.runResult == null && !ReconciliationOutputSupport.canAccessGeneratedOutputFile(ec, file, outputFileName)) return []

                    // DAR-BE-148: a target needs only the document's metadata and summary, read from its head;
                    // parsing every result whole made one search read GBs.
                    Map outputDocument = OutputDescriptorSupport.readOutputDocumentHeader(file)

                    Map<String, Object> descriptor = OutputDescriptorSupport.buildGeneratedOutputDescriptor(
                            outputFileName,
                            outputDocument,
                            file.length(),
                            new Timestamp(file.lastModified())
                    )
                    if (outputFile.runResult?.reconciliationRunResultId) {
                        descriptor.reconciliationRunResultId = outputFile.runResult.reconciliationRunResultId
                    }
                    String descriptorCompany = normalize(descriptor.companyUserGroupId)
                    if (descriptorCompany && descriptorCompany != activeTenantUserGroupId) return []

                    String savedRunId = normalize(descriptor.savedRunId ?: descriptor.reconciliationMappingId ?: descriptor.ruleSetId)
                    String fileName = normalize(descriptor.fileName)
                    if (!savedRunId || !fileName) return []

                    String label = normalize(descriptor.savedRunName ?: descriptor.mappingName) ?: fileName
                    String diffText = descriptor.totalDifferences instanceof Number ? "${descriptor.totalDifferences} differences" : "Saved result"
                    String file1Label = normalize(descriptor.file1Label)
                    String file2Label = normalize(descriptor.file2Label)
                    List<String> systemLabelParts = [file1Label, file2Label].findAll { it } as List<String>
                    String description = systemLabelParts.size() == 2 ?
                            "${diffText} for ${systemLabelParts[0]} and ${systemLabelParts[1]}." :
                            (systemLabelParts ? "${diffText} for ${systemLabelParts[0]}." : "${diffText}.")

                    // DAR-BE-384: a result its run names opens at the run's short address, which reads the rest from the run.
                    String runResultId = normalize(descriptor.reconciliationRunResultId)
                    return [target(
                            "data:run-result:${savedRunId}:${fileName}",
                            TYPE_RUN_RESULT,
                            "Open Result: ${label}",
                            description,
                            runResultId ? "reconciliation-run-live" : "reconciliation-run-result",
                            runResultId ? "/runs/${encodePathSegment(savedRunId)}/${encodePathSegment(runResultId)}" :
                                    "/reconciliation/run-result/${encodePathSegment(savedRunId)}/${encodePathSegment(fileName)}",
                            runResultId ? [savedRunId: savedRunId, runResultId: runResultId] : [savedRunId: savedRunId, outputFileName: fileName],
                            runResultId ? [:] : [
                                    runName         : normalize(descriptor.savedRunName ?: descriptor.mappingName),
                                    file1SystemLabel: file1Label,
                                    file2SystemLabel: file2Label,
                            ].findAll { String key, Object value -> value },
                            fileName,
                            "generated-output",
                            [
                                    label,
                                    fileName,
                                    savedRunId,
                                    descriptor.savedRunName,
                                    descriptor.mappingName,
                                    descriptor.savedRunType,
                                    descriptor.reconciliationMappingId,
                                    descriptor.ruleSetId,
                                    descriptor.compareScopeId,
                                    descriptor.compareScopeDescription,
                                    descriptor.reconciliationType,
                                    file1Label,
                                    file2Label,
                                    "run result",
                                    "saved result",
                                    "diff result",
                                    "open result",
                            ],
                            [
                                    label,
                                    fileName,
                                    savedRunId,
                                    descriptor.savedRunName,
                                    descriptor.mappingName,
                                    descriptor.savedRunType,
                                    descriptor.reconciliationMappingId,
                                    descriptor.ruleSetId,
                                    descriptor.compareScopeId,
                                    descriptor.compareScopeDescription,
                                    descriptor.reconciliationType,
                                    file1Label,
                                    file2Label,
                            ]
                    )]
                } as List<Map<String, Object>>
    }

    protected static Map<String, Object> target(String resultId, String type, String label, String description,
            String routeName, String routePath, Map<String, Object> routeParams, Map<String, Object> routeQuery,
            String sourceId, String sourceType, List aliases, List contentValues) {
        return [
                resultId     : resultId,
                type         : type,
                label        : label,
                description  : description,
                routeName    : routeName,
                routePath    : routePath,
                routeParams  : routeParams ?: [:],
                routeQuery   : routeQuery ?: [:],
                sourceId     : sourceId,
                sourceType   : sourceType,
                _aliases     : compactStrings(aliases),
                _contentText : compactStrings(contentValues).join(" "),
        ]
    }

    protected static int scoreCandidate(Map<String, Object> candidate, String query, List<String> queryTokens) {
        String phrase = normalizeSearchText(query)
        String labelText = normalizeSearchText(candidate.label)
        String descriptionText = normalizeSearchText(candidate.description)
        String aliasText = normalizeSearchText(candidate._aliases)
        String contentText = normalizeSearchText(candidate._contentText)
        String searchableText = [labelText, descriptionText, aliasText, contentText].findAll { it }.join(" ")
        if (!searchableText) return 0

        List<String> contentTokens = queryTokens.findAll { String token -> !INTENT_TOKENS.contains(token) }
        if (contentTokens && !contentTokens.any { String token -> contentText.contains(token) || labelText.contains(token) || descriptionText.contains(token) }) {
            return 0
        }

        int score = 0
        if (phrase && labelText == phrase) score += 160
        if (phrase && labelText.contains(phrase)) score += 100
        if (phrase && descriptionText.contains(phrase)) score += 55
        if (phrase && aliasText.contains(phrase)) score += 35
        if (phrase && contentText.contains(phrase)) score += 45

        queryTokens.each { String token ->
            if (labelText.contains(token)) score += 30
            if (descriptionText.contains(token)) score += 16
            if (contentText.contains(token)) score += 14
            if (aliasText.contains(token)) score += 8
        }
        contentTokens.each { String token ->
            if (labelText.contains(token) || contentText.contains(token)) score += 20
        }

        return score
    }

    protected static Set<String> normalizeTypes(Object rawTypes) {
        Collection rawCollection
        if (rawTypes instanceof Collection) {
            rawCollection = (Collection) rawTypes
        } else {
            String rawString = normalize(rawTypes)
            rawCollection = rawString ? rawString.split(/\s*,\s*/).toList() : []
        }

        Set<String> selected = rawCollection.collect { Object rawType ->
            canonicalType(rawType)
        }.findAll { it } as Set<String>
        return selected ? selected : (DEFAULT_TYPES as Set<String>)
    }

    protected static String canonicalType(Object rawType) {
        String value = normalize(rawType)?.toLowerCase()?.replaceAll(/[_\s]+/, "-")
        switch (value) {
            case TYPE_SCHEMA:
            case "json-schema":
            case "schemas":
                return TYPE_SCHEMA
            case TYPE_SFTP_SERVER:
            case "sftp":
            case "sftp-config":
            case "sftp-servers":
                return TYPE_SFTP_SERVER
            case TYPE_NETSUITE_AUTH:
            case "ns-auth":
            case "netsuite-auth-config":
                return TYPE_NETSUITE_AUTH
            case TYPE_SAVED_RUN:
            case "run":
            case "saved-runs":
                return TYPE_SAVED_RUN
            case TYPE_RUN_RESULT:
            case "result":
            case "results":
            case "generated-output":
            case "generated-outputs":
                return TYPE_RUN_RESULT
            default:
                return null
        }
    }

    protected static List<String> tokenize(String value) {
        String normalized = normalizeSearchText(value)
        if (!normalized) return []
        return normalized.split(/\s+/).findAll { String token -> token.size() >= 2 }.unique()
    }

    protected static String normalizeSearchText(Object value) {
        if (value == null) return ""
        Collection values = value instanceof Collection ? (Collection) value : [value]
        return values.collectMany { Object item ->
            if (item instanceof Collection) return (Collection) item
            return [item]
        }.collect { Object item ->
            normalize(item)
        }.findAll { it }.join(" ")
                .toLowerCase()
                .replaceAll(/[^a-z0-9]+/, " ")
                .replaceAll(/\s+/, " ")
                .trim()
    }

    protected static List<String> compactStrings(Collection values) {
        Set<String> seen = [] as Set<String>
        List<String> normalized = []
        (values ?: []).flatten().each { Object value ->
            String text = normalize(value)
            if (!text) return
            String key = text.toLowerCase()
            if (seen.contains(key)) return
            seen.add(key)
            normalized.add(text)
        }
        return normalized
    }

    protected static String encodePathSegment(String value) {
        return URLEncoder.encode(value ?: "", StandardCharsets.UTF_8.toString()).replace("+", "%20")
    }

    protected static int typeOrder(String type) {
        int index = DEFAULT_TYPES.indexOf(type)
        return index >= 0 ? index : DEFAULT_TYPES.size()
    }

}
