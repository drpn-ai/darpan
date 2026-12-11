package darpan.datasource

import darpan.audit.AuditRecentReadSupport
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.RunObservability
import darpan.reconciliation.automation.SourceSystemConnectorSupport
import darpan.reconciliation.conclusion.ExcludedRecordsSidecar
import darpan.reconciliation.source.SourceFilterSupport
import groovy.json.JsonOutput

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * DAR-BE-176. The body of extract#DataDefinedSource: every data-defined endpoint's extract, for any system. The
 * endpoint is the caller's systemEnumId; its SourceSystemConnector row names the definition, the config entity, and
 * the names its config id, window and filters arrive under, so this class takes them as the row says and names no
 * system itself.
 *
 * Gate (as every coded extract): the config id is present, the config is the tenant's own or shared with it, the
 * endpoint is enabled for it, and it is not inactive. Then the definition runs (DataSourceRunner over GraphQlTransport, or RestJsonTransport for REST_JSON)
 * by the run's lookup keys or its window, its records streamed into a work file that is moved into place only when the
 * whole read succeeded; excluded records go to the sidecar beside it, and each drop step's sidecar to
 * `<file>.<suffix>.json` ({manifest, truncated, sourceFileName}). Outputs are the extract contract's: fileName,
 * fileLocation, recordCount, dataAvailable, warnings, errors, requestMetadata.
 */
class DataDefinedExtract {

    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(DataDefinedExtract)
    static final String SERVICE_NAME = "reconciliation.DataDefinedExtractionServices.extract#DataDefinedSource"
    static final String DEFINITION_ENTITY = "darpan.datasource.DataSourceDefinition"
    static final long PROGRESS_MIN_INTERVAL_MS = 2000L

    /** How a run reaches the endpoint: the generic GraphQL transport. Replaced only by tests, to answer without a server. */
    private static final Closure DEFAULT_TRANSPORT_FACTORY = { Map definition, Map connectionRecord -> new GraphQlTransport(definition, connectionRecord) }
    private static final Closure DEFAULT_REST_TRANSPORT_FACTORY = { Map definition, Map connectionRecord -> new RestJsonTransport(definition, connectionRecord) }
    static Closure transportFactory = DEFAULT_TRANSPORT_FACTORY
    /** DAR-BE-234: the same for a REST_JSON definition. */
    static Closure restTransportFactory = DEFAULT_REST_TRANSPORT_FACTORY

    /** DAR-OPS-026: restores both transport factories. Test-only. */
    static void resetForTests() {
        transportFactory = DEFAULT_TRANSPORT_FACTORY
        restTransportFactory = DEFAULT_REST_TRANSPORT_FACTORY
    }

    /** The transport for a prepared run, by its definition's protocol. */
    private static Object transportFor(Map prepared) {
        Closure factory = ((Map) prepared.definitionRow)?.protocol == "REST_JSON" ? restTransportFactory : transportFactory
        return factory.call((Map) prepared.definition, (Map) prepared.connectionRecord)
    }

    static void run(def ec, Map context) {
        context.put("warnings", [])
        context.put("errors", [])
        context.put("dataAvailable", false)
        context.put("recordCount", 0)
        Map prepared = prepare(ec, context)
        if (prepared.errors) { context.put("errors", prepared.errors); return }

        Map connector = (Map) prepared.connector
        Map definitionRow = (Map) prepared.definitionRow
        Map definition = (Map) prepared.definition
        String configId = (String) prepared.configId
        if (context.get("returnRecords") == true) { runInMemory(context, prepared); return }
        Map change = readChanges(ec, context, prepared)
        if (change.errors) { context.put("errors", change.errors); return }
        if (change.changeMark) context.put("changeMark", change.changeMark)
        List<String> changeWarnings = (List<String>) (change.warnings ?: [])
        String timestamp = DataManagerSupport.formatRunTimestamp(ec)
        String outputBaseLocation = context.get("outputLocation") ?: DataManagerSupport.resolveReconciliationRunLocation(
                ec, context.get("automationExecutionId") ?: configId, timestamp)
        File outputDirectory = DataManagerSupport.resolveDirectoryFile(ec, outputBaseLocation, true)
        File workFile = outputDirectory != null ? File.createTempFile("data-defined-extract-", ".partial", outputDirectory)
                : File.createTempFile("data-defined-extract-", ".partial")
        DataSourceRunner runner = null
        try {
            // OC184: built inside the try, so a connection that cannot be built (no host, no credentials) is a read failure:
            // the work file goes, and the errors/dataAvailable contract holds.
            runner = new DataSourceRunner(definition, transportFor(prepared))
            Map result
            int written = 0
            workFile.withWriter("UTF-8") { Writer w ->
                w.write('{"records":[')
                result = runner.run((Map) prepared.request, { List<Map> batch ->
                    batch.each { Map r ->
                        if (written++ > 0) w.write(",")
                        w.write(JsonOutput.toJson(r))
                    }
                }, progressListener(ec, context))
                Map metadata = requestMetadata(connector, definitionRow, definition, prepared, result, written)
                context.put("requestMetadata", metadata)
                w.write('],"metadata":')
                w.write(JsonOutput.toJson(metadata))
                w.write("}")
            }
            context.put("recordCount", written)
            context.put("dataAvailable", true)
            context.put("warnings", changeWarnings + warningsOf(definition, (Map) result.counts))
            String fileName = safeFileName(context.get("fileName"),
                    ((Map) prepared.request).mode == "all" ? "${(connector.systemEnumId as String).toLowerCase()}.json".toString() :
                    "${(connector.systemEnumId as String).toLowerCase()}-${prepared.fromMillis ?: 'keys'}-${prepared.thruMillis ?: 'keys'}.json")
            String fileLocation = DataManagerSupport.childLocation(outputBaseLocation, fileName)
            DataManagerSupport.moveIntoLocation(ec, workFile, fileLocation)
            context.put("fileName", fileName)
            context.put("fileLocation", fileLocation)
            try {
                ExcludedRecordsSidecar.writeBeside(ec, runner.excludedCollector, outputBaseLocation, fileName, outputDirectory)
            } catch (Exception sidecarError) {
                context.put("warnings", ((List) context.get("warnings")) + ["Excluded-records sidecar not written: ${sidecarError.message}".toString()])
            }
            writeDropSidecars(ec, context, (List<Map>) (result.sidecars ?: []), outputBaseLocation, fileName, outputDirectory)
        } catch (Exception e) {
            String code = e instanceof DataSourceCallException ? "[${((DataSourceCallException) e).code}] " : ""
            context.put("errors", ["${connector.systemEnumId} read failed: ${code}${e.message ?: e.getClass().simpleName}".toString()])
            context.put("dataAvailable", false)
            context.put("recordCount", 0)
            context.put("fileName", null)
            context.put("fileLocation", null)
        } finally {
            if (workFile.exists()) workFile.delete()
            // The excluded-records spill holds customer records: gone whether the sidecar was written or not.
            if (runner != null) ExcludedRecordsSidecar.discard(runner.excludedCollector)
        }
    }

    /**
     * DAR-BE-159. The in-memory read for a caller that wants the records, not a file (the agent's inspect#AgentRecord): the
     * records the definition projects come back in context.records and nothing is written. Held to
     * IN_MEMORY_MAX_RECORDS, so it is for a read by keys, never a window. The caller's contract is unchanged without
     * returnRecords.
     */
    static final int IN_MEMORY_MAX_RECORDS = 200

    private static void runInMemory(Map context, Map prepared) {
        Map definition = (Map) prepared.definition
        Map request = (Map) prepared.request
        if (request.mode != "ids") { context.put("errors", ["An in-memory read is by lookup keys only."]); return }
        DataSourceRunner runner = null
        List<Map> collected = []
        try {
            runner = new DataSourceRunner(definition, transportFor(prepared))
            Map result = runner.run(request, { List<Map> batch ->
                if (collected.size() + batch.size() > IN_MEMORY_MAX_RECORDS) {
                    throw new DataSourceCallException("TOO_MANY_RECORDS", "An in-memory read holds at most ${IN_MEMORY_MAX_RECORDS} records.".toString())
                }
                collected.addAll(batch)
            }, null)
            context.put("records", collected)
            context.put("recordCount", collected.size())
            context.put("dataAvailable", true)
            context.put("warnings", warningsOf(definition, (Map) result.counts))
        } catch (Exception e) {
            // Upstream error text can carry record data, and this path hands its errors to the agent: code only.
            String code = e instanceof DataSourceCallException ? ((DataSourceCallException) e).code : "ERROR"
            logger.warn("In-memory data-defined read failed [{}] ({})", code, e.getClass().simpleName)
            logger.debug("In-memory data-defined read failure detail", e)
            context.put("errors", ["read failed: ${code}".toString()])
            context.put("records", [])
        } finally {
            // The excluded-records spill holds customer records: gone whether or not anything read it.
            if (runner != null) ExcludedRecordsSidecar.discard(runner.excludedCollector)
        }
    }

    /**
     * Each drop step's sidecar beside the extract, as `<file without .json>.<suffix>.json`. Advisory, as the coded sidecars
     * are: the extract has already succeeded, so a failure is a warning. A drop that left nothing out writes nothing.
     */
    private static void writeDropSidecars(def ec, Map context, List<Map> sidecars, String outputBaseLocation, String fileName,
                                          File outputDirectory) {
        sidecars.findAll { it.entries }.each { Map sc ->
            File work = null
            try {
                String name = fileName.replaceAll(/(?i)\.json$/, "") + ".${sc.suffix}.json"
                work = outputDirectory != null ? File.createTempFile("data-defined-sidecar-", ".partial", outputDirectory)
                        : File.createTempFile("data-defined-sidecar-", ".partial")
                work.setText(JsonOutput.toJson([manifest: sc.entries, truncated: sc.truncated == true, sourceFileName: fileName]), "UTF-8")
                DataManagerSupport.moveIntoLocation(ec, work, DataManagerSupport.childLocation(outputBaseLocation, name))
            } catch (Exception e) {
                context.put("warnings", ((List) context.get("warnings")) + ["The ${sc.suffix} sidecar was not written: ${e.message}".toString()])
            } finally {
                if (work != null && work.exists()) work.delete()
            }
        }
    }

    /**
     * DAR-BE-035. Puts a connection-fields service's answer ({fields: {field: value}}) over the config record a read signs
     * with. Only the config's own fields, each a non-blank value; any other answer changes nothing and is a read failure,
     * so a read never falls back to a stored sign-in the system has already retired. Pure: unit-tested without Moqui.
     */
    static List<String> overlayConnectionFields(Map record, Object answer, String service) {
        Object fields = answer instanceof Map ? ((Map) answer).get("fields") : null
        if (!(fields instanceof Map) || ((Map) fields).isEmpty()) {
            return ["${service} answered no connection fields.".toString()]
        }
        List<String> errors = []
        ((Map) fields).each { Object k, Object v ->
            String name = k?.toString()
            if (!record.containsKey(name)) errors << "${service} answered ${name}, which the connection does not have.".toString()
            else if (!v?.toString()?.trim()) errors << "${service} answered a blank ${name}.".toString()
        }
        if (errors) return errors
        ((Map) fields).each { Object k, Object v -> record.put(k.toString(), v) }
        return []
    }

    /** Everything checked before any call: [errors] or the connector, definition, config record and run request. */
    private static Map prepare(def ec, Map context) {
        String systemEnumId = context.get("systemEnumId")?.toString()?.trim()
        if (!systemEnumId) return [errors: ["A data-defined extract needs the systemEnumId it reads."]]
        Map connector = SourceSystemConnectorSupport.resolve(ec, systemEnumId)
        String definitionId = connector?.dataSourceDefinitionId as String
        if (connector == null || !definitionId || connector.extractServiceName != SERVICE_NAME) {
            return [errors: ["${systemEnumId} is not a data-defined endpoint.".toString()]]
        }
        def row = ec.entity.find(DEFINITION_ENTITY).condition("dataSourceDefinitionId", definitionId).useCache(false).one()
        if (row == null || row.statusId == "RETIRED") return [errors: ["The definition ${definitionId} is missing or retired.".toString()]]
        // DAR-BE-458: a destination is where a delivery posts; it has nothing to read
        if (row.protocol == DataSourceDefinitionSupport.DESTINATION) return [errors: ["The definition ${definitionId} is a destination: it is posted to, never read.".toString()]]

        String configEntity = connector.configEntityName as String
        Map type = SharedConfigAccessSupport.CONFIG_TYPE_REGISTRY.find { k, v -> v.entityName == configEntity }?.with { [id: it.key] + it.value }
        if (type == null) return [errors: ["${systemEnumId} names a config entity Darpan does not know.".toString()]]
        String configParam = (connector.configParameterName ?: type.pkField) as String
        String configId = (context.get(configParam) ?: context.get("sourceConfigId"))?.toString()?.trim()
        if (!configId) return [errors: ["${systemEnumId} needs ${configParam}.".toString()]]
        def config = TenantScopedFinder.findGlobalUnscoped(ec, configEntity,
                "config named by explicit PK for a data-defined extract; owner-or-shared checked next (DAR-BE-005)")
                .condition((String) type.pkField, configId).useCache(false).one()
        String tenant = context.get("companyUserGroupId")?.toString()?.trim()
        boolean usable = tenant ? SharedConfigAccessSupport.canTenantUseConfig(ec, (String) type.id, config, tenant)
                : SharedConfigAccessSupport.canActiveTenantUseConfig(ec, (String) type.id, config)
        if (!usable) return [errors: ["${type.label} ${configId} not found.".toString()]]
        if (!darpan.reconciliation.automation.SourceEndpointAccessSupport.isEndpointEnabled(ec, (String) type.id, configId, systemEnumId)) {
            return [errors: ["${type.label} ${configId} is not enabled for ${systemEnumId}.".toString()]]
        }
        def configDefinition = ec.entity.getEntityDefinition(configEntity)
        if (configDefinition.isField("isActive") && "N".equalsIgnoreCase(config.get("isActive")?.toString())) {
            return [errors: ["${type.label} ${configId} is inactive.".toString()]]
        }

        Map definition
        try {
            definition = DataSourceDefinitionSupport.parse((String) row.protocol, (String) row.definitionJson,
                    configDefinition.getAllFieldNames())
        } catch (IllegalArgumentException e) {
            return [errors: ["The definition ${definitionId} cannot run: ${e.message}".toString()]]
        }

        String windowFieldProblem = windowFieldProblem(systemEnumId, definition, context.get("windowFieldName"))
        if (windowFieldProblem) return [errors: [windowFieldProblem]]
        // DAR-BE-308 T4: a read by change this definition cannot serve is refused before any call, never answered as a
        // narrower read; the caller (AuditRecentReadSupport.readByChangeFirst) then reads the whole window.
        boolean byChange = context.get("changedSince")?.toString()?.trim() as boolean
        String changeReaderKey = ((Map) definition.changeRead)?.reader as String
        if (byChange) {
            String refusal = changeReadRefusal(definitionId, changeReaderKey, context.get("lookupKeys"))
            if (refusal) return [errors: [refusal]]
        }

        List<String> errors = []
        Map request
        Long fromMillis = null, thruMillis = null
        Object keys = context.get("lookupKeys")
        List<String> optionErrors = optionMismatch(definition, connector.extractOptionsJson as String)
        if (optionErrors) return [errors: optionErrors]
        Map options = ((List<Map>) (definition.options ?: [])).collectEntries { Map o -> [(o.name): context.get(o.name as String)] }
                .findAll { k, v -> v != null }
        Object keep = context.get("keepRecordFields")
        List keepList = keep instanceof Collection ? new ArrayList((Collection) keep) : null
        List<Map<String, Object>> filters
        try {
            Object rawFilters = connector.filterParameterName ? context.get(connector.filterParameterName) : null
            filters = SourceFilterSupport.parseRules(rawFilters instanceof Collection ? rawFilters : null)
        } catch (IllegalArgumentException e) {
            return [errors: [e.message]]
        }
        String mode = modeFor(definition, keys instanceof Collection && !((Collection) keys).isEmpty(),
                context.get((connector.dateFromParameterName ?: "windowStart") as String) != null)
        if (byChange && mode != "window") return [errors: ["A read by change of ${definitionId} needs its window.".toString()]]
        if (mode == "all") {
            // A whole read: no window, no keys (the coded whole-catalogue reads ignore both too; requestMetadata says so).
            request = [mode: "all", filters: filters, keep: keepList, options: options]
        } else if (mode == "ids") {
            request = [mode: "ids", keys: new ArrayList((Collection) keys), keyField: context.get("lookupKeyField"), filters: filters, keep: keepList, options: options]
        } else {
            fromMillis = windowMillis(context.get((connector.dateFromParameterName ?: "windowStart") as String), "The window start", errors)
            thruMillis = windowMillis(context.get((connector.dateToParameterName ?: "windowEnd") as String), "The window end", errors)
            if (errors) return [errors: errors]
            if (thruMillis <= fromMillis) return [errors: ["The window ends before it starts."]]
            // A read by change reads the window's changed keys; the reader names them at run time (run()).
            request = [mode: byChange ? "changed" : "window", from: fromMillis, thru: thruMillis, filters: filters, keep: keepList, options: options]
        }
        Map record = [:]
        configDefinition.getAllFieldNames().each { String f -> record.put(f, config.get(f)) }
        String fieldsService = connector.connectionFieldsServiceName as String
        if (fieldsService) {
            // DAR-BE-035: an expiring sign-in is refreshed by the system's own component; the read signs with its answer.
            Map answer = ec.service.sync().name(fieldsService).parameters([configId: configId]).disableAuthz().call() as Map
            if (ec.message.hasError()) {
                List<String> why = new ArrayList<>(ec.message.getErrors())
                ec.message.clearErrors()
                return [errors: ["${fieldsService} gave no connection fields for ${configId}: ${why.join('; ')}".toString()]]
            }
            List<String> overlayErrors = overlayConnectionFields(record, answer, fieldsService)
            if (overlayErrors) return [errors: overlayErrors]
        }
        return [connector: connector, definitionRow: [id: definitionId, version: row.definitionVersion, protocol: row.protocol],
                definition: definition, configId: configId, connectionRecord: record, request: request,
                fromMillis: fromMillis, thruMillis: thruMillis, changeReaderKey: changeReaderKey]
    }

    /**
     * DAR-BE-318 (3b1-4, 3b1-8). A dataset refresh names the field it windows on. A data-defined read windows on its
     * definition's own bind.window.field and nothing else, so any other name is refused in words rather than ignored (the
     * read would window on the definition's field and the copy would miss every change to older records). Blank or absent is
     * today's read, unchanged. Null when the field is acceptable.
     */
    static String windowFieldProblem(String systemEnumId, Map definition, Object requested) {
        String wanted = requested?.toString()?.trim()
        if (!wanted) return null
        Map bind = (Map) (((Map) ((List) definition.steps)[0]).bind ?: [:])
        String own = bind.window instanceof Map ? ((Map) bind.window).field?.toString() : null
        if (own == wanted) return null
        if (own) return "${systemEnumId} windows on ${own} only, not '${wanted}'.".toString()
        return "${systemEnumId} reads with no window, so it takes no window field ('${wanted}').".toString()
    }

    /**
     * The definition's options must be the connector's extractOptionsJson (the switches a caller is offered): same names,
     * each a boolean. Words for a mismatch, else none.
     */
    static List<String> optionMismatch(Map definition, String extractOptionsJson) {
        Map<String, String> declared = ((List<Map>) (definition.options ?: [])).collectEntries { [(it.name.toString()): it.type?.toString()] }
        Map<String, String> offered = [:]
        if (extractOptionsJson?.trim()) {
            Object parsed
            try { parsed = new groovy.json.JsonSlurper().parseText(extractOptionsJson) } catch (Exception ignored) { parsed = null }
            if (!(parsed instanceof List)) return ["The connector's extractOptionsJson is not a list of options."]
            ((List) parsed).each { if (it instanceof Map && ((Map) it).name) offered.put(((Map) it).name.toString(), ((Map) it).type?.toString()) }
        }
        if (declared.keySet() != offered.keySet() || offered.values().any { it?.toLowerCase() != "boolean" } ) {
            return ["The definition's options ${declared.keySet().sort()} are not the connector's ${offered.keySet().sort()} (each a boolean).".toString()]
        }
        return []
    }

    /**
     * DAR-BE-308 T4. Why a read by change is refused, or null: the definition names no change reader (it cannot say what
     * changed), or the call also names keys (the coded reads refuse both at once too). The CHANGED_READ_REFUSED start is
     * what the audit reads as "read the whole window instead".
     */
    static String changeReadRefusal(String definitionId, String readerKey, Object lookupKeys) {
        if (lookupKeys instanceof Collection && !((Collection) lookupKeys).isEmpty()) {
            return "A read of ${definitionId} is by key or by change, not both.".toString()
        }
        if (!readerKey) {
            return "${AuditRecentReadSupport.CHANGED_READ_REFUSED}: ${definitionId} cannot say which records changed; read its whole window.".toString()
        }
        if (ChangeReaders.forKey(readerKey) == null) {
            return "${AuditRecentReadSupport.CHANGED_READ_REFUSED}: no change reader ${readerKey} is loaded; read the whole window.".toString()
        }
        return null
    }

    /**
     * DAR-BE-308 T4. The change reader's half, before the read: for a read by change, the keys it names become the request's
     * (an empty list reads nothing and writes an empty file); for takeChangeMark, today's mark. A definition without a reader,
     * or a reader not loaded, takes no mark and reads as before (the next read of the window reads it whole). Answers
     * [errors, warnings, changeMark].
     */
    static Map readChanges(def ec, Map context, Map prepared) {
        Map request = (Map) prepared.request
        boolean byChange = request.mode == "changed"
        boolean take = context.get("takeChangeMark") == true || context.get("takeChangeMark")?.toString()?.trim()?.toLowerCase() in ["true", "y"]
        ChangeReader reader = ChangeReaders.forKey((String) prepared.changeReaderKey)
        if (!byChange && (!take || reader == null)) return [errors: [], warnings: [], changeMark: null]
        if (reader == null) {
            return [errors: ["${AuditRecentReadSupport.CHANGED_READ_REFUSED}: no change reader ${prepared.changeReaderKey} is loaded; read the whole window.".toString()],
                    warnings: [], changeMark: null]
        }
        Map answer
        try {
            answer = reader.read(ec, context, (Map) prepared.connectionRecord, (String) prepared.configId) ?: [:]
        } catch (Exception e) {
            return [errors: ["The change reader ${prepared.changeReaderKey} failed: ${e.message ?: e.getClass().simpleName}".toString()], warnings: [], changeMark: null]
        }
        if (answer.errors) return [errors: new ArrayList((Collection) answer.errors), warnings: [], changeMark: null]
        if (byChange) {
            if (!(answer.changedKeys instanceof Collection)) {
                return [errors: ["The change reader ${prepared.changeReaderKey} named no changed keys.".toString()], warnings: [], changeMark: null]
            }
            request.put("keys", new ArrayList((Collection) answer.changedKeys))
        }
        return [errors: [], warnings: new ArrayList((Collection) (answer.warnings ?: [])), changeMark: answer.changeMark]
    }

    /**
     * How a run reads, from what the first step allows: by ids when keys are given and it reads by ids; by window when it
     * reads by window (the window check then asks for one); else whole when it reads with bind.all; else by ids.
     */
    static String modeFor(Map definition, boolean hasKeys, boolean hasWindow) {
        Map bind = (Map) (((Map) ((List) definition.steps)[0]).bind ?: [:])
        if (hasKeys && bind.ids) return "ids"
        if (bind.window) return "window"
        if (bind.all) return "all"
        return "ids"
    }

    private static Map requestMetadata(Map connector, Map definitionRow, Map definition, Map prepared, Map result, int written) {
        Map request = (Map) prepared.request
        List<Map<String, Object>> rules = (List<Map<String, Object>>) (request.filters ?: [])
        Map filters = [:]
        if (rules) {
            filters.configuredExclusions = ((SourceFilterSupport.RejectionTally) result.rejections).configuredExclusions(rules)
        }
        Map metadata = [
                transport              : definitionRow.protocol,
                sourceType             : "DATA_DEFINED",
                dataSourceDefinitionId : definitionRow.id,
                definitionVersion      : definitionRow.version,
                systemEnumId           : connector.systemEnumId,
                sourceConfigId         : prepared.configId,
                windowStartEpochMillis : prepared.fromMillis,
                windowEndEpochMillis   : prepared.thruMillis,
                lookupKeyCount         : request.mode == "ids" ? ((List) request.keys).size() : null,
                changedKeyCount        : request.mode == "changed" ? ((List) request.keys).size() : null,
                extractedRecordCount   : written,
                pagination             : [strategy: "DATA_DEFINED", rootRecords: result.rootRecords, batches: result.batches,
                                          pages: result.pages, pageSizes: result.pageSizes],
                filters                : filters,
        ]
        // The definition's fixed values, then its counts, under their own names (the coded extract's keys).
        metadata.putAll((Map) (result.metadata ?: [:]))
        metadata.putAll((Map) (result.counts ?: [:]))
        return metadata
    }

    private static List<String> warningsOf(Map definition, Map counts) {
        return ((List<Map>) (definition.warnings ?: [])).findAll { ((counts?.get(it.count) ?: 0) as long) > 0 }
                .collect { Map w -> w.text.toString().replace("{n}", counts.get(w.count).toString()) }
    }

    private static Closure progressListener(def ec, Map context) {
        String runId = context.get("reconciliationRunResultId")?.toString()?.trim()
        if (!runId) return null
        String stage = context.get("progressStageCode")?.toString()?.trim() ?: RunObservability.STAGE_EXTRACT_FILE2
        Integer expected = null
        try { expected = context.get("expectedRecordCount") != null ? (context.get("expectedRecordCount") as Integer) : null } catch (Exception ignored) { }
        long last = 0L
        return { Object count ->
            long now = System.currentTimeMillis()
            if (now - last < PROGRESS_MIN_INTERVAL_MS) return
            last = now
            RunObservability.heartbeatStageProgress(ec, runId, stage, count, expected != null && expected > 0 ? expected : null)
        }
    }

    private static Long windowMillis(Object raw, String label, List<String> errors) {
        if (raw instanceof Number) return ((Number) raw).longValue()
        if (raw instanceof Date) return ((Date) raw).time
        if (raw instanceof Instant) return ((Instant) raw).toEpochMilli()
        if (raw instanceof OffsetDateTime) return ((OffsetDateTime) raw).toInstant().toEpochMilli()
        if (raw instanceof LocalDateTime) return ((LocalDateTime) raw).toInstant(ZoneOffset.UTC).toEpochMilli()
        if (raw instanceof LocalDate) return ((LocalDate) raw).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        String s = raw?.toString()?.trim()
        if (!s) { errors << "${label} is required.".toString(); return null }
        if (s ==~ /-?\d+/) return Long.parseLong(s)
        List<Closure<Long>> parsers = [
                { String v -> Instant.parse(v).toEpochMilli() },
                { String v -> OffsetDateTime.parse(v).toInstant().toEpochMilli() },
                // "yyyy-MM-dd HH:mm:ss[.f]" as UTC, like the ISO form: Timestamp.valueOf read it in the JVM's zone.
                { String v -> LocalDateTime.parse(v.replaceFirst(' ', 'T')).toInstant(ZoneOffset.UTC).toEpochMilli() },
                { String v -> LocalDateTime.parse(v).toInstant(ZoneOffset.UTC).toEpochMilli() },
                { String v -> LocalDate.parse(v).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() },
        ]
        for (Closure<Long> p : parsers) { try { return p.call(s) } catch (Exception ignored) { } }
        errors << "${label} must be a timestamp, an ISO-8601 value or epoch milliseconds.".toString()
        return null
    }

    private static String safeFileName(Object raw, String fallback) {
        String name = raw?.toString()?.trim()
        name = name ? name.tokenize("/\\").last() : fallback
        name = name.replaceAll(/[^A-Za-z0-9._-]/, "_").replaceAll(/^\.+/, "")
        if (!name) name = fallback
        return name.toLowerCase().endsWith(".json") ? name : "${name}.json"
    }
}
