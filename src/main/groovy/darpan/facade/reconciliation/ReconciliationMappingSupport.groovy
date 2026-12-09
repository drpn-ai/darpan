package darpan.facade.reconciliation

import darpan.facade.common.FacadeSupport
import darpan.facade.common.PaginationSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import jsonschema.common.JsonSchemaUtil

import static darpan.common.ValueSupport.boundedInt
import static darpan.reconciliation.core.JsonIdPathSupport.extractJsonPropertyName
import static darpan.reconciliation.core.JsonIdPathSupport.isResolvableJsonIdExpression
import static darpan.reconciliation.core.JsonIdPathSupport.normalizeBaseIdFieldExpression
import static darpan.reconciliation.core.JsonIdPathSupport.normalizeEditableFieldPath
import static darpan.reconciliation.core.JsonIdPathSupport.normalizeMappingJsonIdExpression
import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeLower

class ReconciliationMappingSupport {

    static List<Map<String, Object>> buildEditableMappingMembers(def ec, List mappingMembers) {
        List members = mappingMembers ?: []

        // Pre-fetch all distinct schemas in a single pass so members that share the same
        // schema name don't each trigger a separate DB round-trip.
        Set<String> schemaNames = members.collect { normalize(it?.schemaFileName) }.findAll { it } as LinkedHashSet
        Map<String, Object> schemaByName = schemaNames.collectEntries { String name ->
            [name, resolveSavedSchemaRecord(ec, name, false)]
        }

        return members.collect { member ->
            String schemaName = normalize(member?.schemaFileName)
            def schema = schemaName ? schemaByName[schemaName] : null
            if (schema != null) {
                TenantAccessSupport.requireTenantRecordAccess(
                        ec,
                        schema,
                        "Schema '${schemaName}' was not found.")
            }

            [
                    mappingMemberId: member?.mappingMemberId,
                    systemEnumId   : member?.systemEnumId,
                    systemLabel    : JsonSchemaUtil.resolveSystemLabel(ec, member?.systemEnumId, member?.systemEnumId as String, true),
                    jsonSchemaId   : schema?.jsonSchemaId,
                    schemaName     : schema?.schemaName ?: schemaName,
                    fieldPath      : normalizeEditableFieldPath(member?.idFieldExpression ?: member?.systemFieldName),
            ]
        }
    }

    /** {@code tenantUserGroupId}: judge as that tenant (DAR-BE-421 MAPPING_TO_RULESET, which runs as no tenant); blank: the active tenant. */
    static List<String> collectReadinessIssues(def ec, List mappingMembers, String tenantUserGroupId = null) {
        List members = mappingMembers ?: []
        if (members.isEmpty()) return ["The mapping does not contain any system members."]
        return members.collectMany { member -> collectMemberIssues(ec, member, tenantUserGroupId) }.unique()
    }

    static Map<String, Object> listMappings(def ec, Object query, Object pageIndex, Object pageSize) {
        int page = boundedInt(pageIndex, 0, 0, Integer.MAX_VALUE)
        int size = boundedInt(pageSize, 20, 1, 200)
        String search = normalizeLower(query)

        List<Map<String, Object>> allRows = ReconciliationSavedRunSupport.collectMappingRows(ec).collect { Map<String, Object> savedRunRow ->
            [
                    reconciliationMappingId : savedRunRow.reconciliationMappingId,
                    mappingName             : savedRunRow.runName,
                    description             : savedRunRow.description,
                    companyUserGroupId      : savedRunRow.companyUserGroupId,
                    companyLabel            : savedRunRow.companyLabel,
                    requiresSystemSelection : savedRunRow.requiresSystemSelection,
                    defaultFile1SystemEnumId: savedRunRow.defaultFile1SystemEnumId,
                    defaultFile2SystemEnumId: savedRunRow.defaultFile2SystemEnumId,
                    systemOptions           : savedRunRow.systemOptions,
            ]
        }
        Set<String> availableMappingIds = allRows.collect { it.reconciliationMappingId as String }.findAll { it } as Set<String>

        List<Map<String, Object>> rows = search ?
                allRows.findAll { Map<String, Object> row -> mappingRowMatches(row, search) } :
                allRows
        Map<String, Object> pagination = PaginationSupport.pagination(page, size, rows.size())

        Map<String, Object> envelope = FacadeSupport.envelope(ec)
        return envelope + [
                mappings                        : PaginationSupport.pageRows(rows, page, size),
                pinnedReconciliationMappingIds : ReconciliationDashboardPreferenceSupport.listPinnedReconciliationMappingIds(ec, availableMappingIds),
                pagination                      : pagination,
        ]
    }

    static List<String> collectMemberIssues(def ec, Object member, String tenantUserGroupId = null) {
        String systemLabel = resolveSystemLabel(ec, normalize(member?.systemEnumId))
        String schemaFileName = normalize(member?.schemaFileName)
        String idFieldExpression = normalize(member?.idFieldExpression ?: member?.systemFieldName)

        List<String> issues = []
        if (!idFieldExpression) {
            issues.add("${systemLabel} is missing an id field expression.")
        }

        if (!schemaFileName) {
            issues.add("${systemLabel} is missing a saved schema.")
            return issues
        }

        def schema = tenantUserGroupId ? TenantScopedFinder.findGlobalUnscoped(ec, "darpan.reconciliation.JsonSchema",
                "DAR-BE-421 MAPPING_TO_RULESET readiness: the schema of the automation's own tenant, named explicitly")
                .condition([companyUserGroupId: tenantUserGroupId, schemaName: schemaFileName]).useCache(false).one() :
                resolveSavedSchemaRecord(ec, schemaFileName, false)
        if (tenantUserGroupId ? schema == null : !TenantAccessSupport.canAccessTenantRecord(ec, schema)) {
            issues.add("${systemLabel} schema '${schemaFileName}' is not saved in Darpan.")
            return issues
        }

        String schemaText = normalize(schema?.schemaText)
        if (!schemaText) {
            issues.add("${systemLabel} schema '${schemaFileName}' does not contain schema text.")
            return issues
        }

        String propertyName = extractJsonPropertyName(idFieldExpression)
        if (!propertyName || !isResolvableJsonIdExpression(idFieldExpression, schemaText)) {
            issues.add("${systemLabel} id field '${normalizeMappingJsonIdExpression(idFieldExpression) ?: normalizeBaseIdFieldExpression(idFieldExpression)}' is not present in schema '${schemaFileName}'.")
        }

        return issues
    }

    protected static def resolveSavedSchemaRecord(def ec, Object rawSchemaFileName, boolean useCache = false) {
        String schemaFileName = normalize(rawSchemaFileName)
        if (!schemaFileName) return null
        return JsonSchemaUtil.resolveSchemaRecord(ec, null, schemaFileName, schemaFileName, useCache)
    }

    protected static String resolveFileTypeCode(def ec, String enumId) {
        if (!enumId) return null
        return normalize(FacadeSupport.findEnum(ec, enumId)?.enumCode)
    }

    protected static String resolveSystemLabel(def ec, String enumId) {
        if (!enumId) return "A configured system"
        return FacadeSupport.enumLabel(FacadeSupport.findEnum(ec, enumId) ?: [enumId: enumId])
    }

    private static final List<String> MAPPING_SEARCH_FIELDS =
            ["reconciliationMappingId", "mappingName", "description", "companyUserGroupId", "companyLabel"].asImmutable()

    protected static boolean mappingRowMatches(Map<String, Object> row, String search) {
        return ReconciliationSavedRunSupport.rowMatches(row, MAPPING_SEARCH_FIELDS, search)
    }
}
