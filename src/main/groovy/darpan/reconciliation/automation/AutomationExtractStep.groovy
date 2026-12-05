package darpan.reconciliation.automation

import darpan.audit.AuditRecheckSupport
import darpan.dataset.KeptCopySupport
import darpan.facade.common.DataManagerSupport
import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.ReconciliationApiWindowSupport
import darpan.facade.reconciliation.ReconciliationSavedRunSupport
import darpan.facade.reconciliation.RunConclusionStep
import darpan.facade.reconciliation.RunObservability
import darpan.reconciliation.source.KeepPlanSupport
import darpan.reconciliation.source.KeepStepSupport
import java.sql.Timestamp
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.readField
import static darpan.reconciliation.automation.AutomationRuntimeSupport.loadAutomationSourceFilters
import static darpan.reconciliation.automation.AutomationRuntimeSupport.nowTimestamp
import static darpan.reconciliation.automation.AutomationRuntimeSupport.safeMetadataJson
import static darpan.reconciliation.automation.AutomationSourceConfig.resolveSourceExtractorMetadata

/**
 * DAR-BE-400a. The scheduled run path's extract step: which service reads a side, with what parameters (window, filters,
 * read fields, Keep plan), offered to the kept copy before the live call, and the Keep plan a replayed side reads with.
 * Moved unchanged from AutomationExecutionSupport, whose orchestrator calls it per side; RunPathParityGateTest reads it as part
 * of the scheduled path (SCHEDULED_PATHS).
 */
class AutomationExtractStep {
    private static final Logger logger = LoggerFactory.getLogger(AutomationExtractStep)

    /**
     * A connector row can name a service from a component that is not in this image - database-darpan
     * is absent from every production Dockerfile today. Moqui's own failure for that case is
     * "Unknown service", which reads as a bug rather than a missing install. Say what is actually
     * wrong so an operator knows the fix is a deployment change, not a code change.
     */
    static void requireExtractorServiceInstalled(def ec, String serviceName) {
        if (ec.service.isServiceDefined(serviceName)) return
        if (serviceName?.startsWith("reconciliation.DatabaseExtractionServices.")) {
            throw new IllegalStateException("The database source component is not installed on this " +
                    "deployment, so database sources cannot run here.")
        }
        throw new IllegalStateException("Extractor service '${serviceName}' is registered but not " +
                "installed on this deployment.")
    }

    static Map<String, Object> callConfiguredSourceExtractor(def ec, def automation, def source,
            Map<String, Object> window, Map<String, Object> params) {
        Map<String, Object> target = extractTarget(ec, source, params)
        Map<String, Object> metadata = (Map<String, Object>) target.metadata
        String serviceName = (String) target.serviceName
        if (!serviceName) {
            String systemEnumId = normalize(readField(source, "systemEnumId")) ?: "unknown system"
            String fileSide = normalize(readField(source, "fileSide")) ?: "source"
            throw new IllegalStateException("No source connector is registered for ${systemEnumId} ${fileSide} (no SourceSystemConnector row resolved an extract service).")
        }
        // Security (HIGH gap 6, defense-in-depth 2026-06-30): the save-time allowlist
        // (AutomationFacadeSupport) gates new writes, but this sink invokes the persisted serviceName
        // verbatim via a sync service call with authz disabled on EVERY scheduled run. Re-check
        // the allowlist here so pre-existing rows or any future write path that bypasses the save check
        // cannot drive arbitrary authz-disabled service execution from stored metadata. These three are
        // exactly the values the legitimate save path produces, so no real source is rejected.
        if (!SourceSystemConnectorSupport.allowedServiceNames(ec).contains(serviceName)) {
            throw new IllegalStateException("API source extractor service '${serviceName}' is not in the allowed service list.")
        }
        // Defense-in-depth naming guard: even a registry-registered name must match a recognized
        // extractor/execute shape before this authz-relaxed sink invokes it (blocks a hostile/
        // misconfigured connector row from pointing dispatch at an arbitrary internal service).
        if (!SourceSystemConnectorSupport.isAllowedExtractorServiceShape(serviceName)) {
            throw new IllegalStateException("API source extractor service '${serviceName}' does not match an allowed extractor service name pattern.")
        }
        requireExtractorServiceInstalled(ec, serviceName)

        Map<String, Object> serviceParams = [:]
        if (metadata.parameters instanceof Map) serviceParams.putAll((Map<String, Object>) metadata.parameters)
        serviceParams.remove(AutomationExecutionSupport.READ_BY_OTHER_SIDE_KEYS)   // DAR-BE-192: the run's own choice, not the extract's
        serviceParams.automationId = normalize(readField(automation, "automationId"))
        // Every extract service declares this ("Automation execution id used to choose the default
        // data-manager output folder"); it is what keeps one run's extract file off another run's path.
        serviceParams.automationExecutionId = normalize(params?.automationExecutionId)
        if (params?.sideOutputLocation) serviceParams.outputLocation = params.sideOutputLocation
        serviceParams.companyUserGroupId = normalize(readField(automation, "companyUserGroupId"))
        serviceParams.fileSide = normalize(readField(source, "fileSide"))
        serviceParams.systemEnumId = normalize(readField(source, "systemEnumId"))
        serviceParams.sourceTypeEnumId = normalize(readField(source, "sourceTypeEnumId"))
        // DAR-BE-116 / DAR-BE-122: an audit reads HotWax OMS (rate-limited) from its checks' last complete read
        // (AuditRecentReadSupport).
        Object recentStart = window?.auditRecentReadStartDate
        // DAR-BE-455: an audit window's own start (its period start, or the first day picked), before either start below
        // replaces it: the change mark (an open-order snapshot) is taken over the whole window, whatever the read reads.
        Object auditWindowStart = window?.auditId != null ? window.childWindowStartDate : null
        if (recentStart != null && darpan.audit.AuditRecentReadSupport.sourceReadsRecentOnly(ec, source)) {
            window = new LinkedHashMap<String, Object>(window) + [childWindowStartDate: recentStart] as Map<String, Object>
        } else if (window?.auditOtherSideStartDate != null) {
            // The other side of an OMS-paired check: a little earlier than OMS, so a twin dated just before is read.
            window = new LinkedHashMap<String, Object>(window) + [childWindowStartDate: window.auditOtherSideStartDate] as Map<String, Object>
        }
        serviceParams.windowStartDate = window.childWindowStartDate
        serviceParams.windowEndDate = window.childWindowEndDate
        // DAR-BE-129: live progress, as the interactive path has always sent it (RunExtractSupport): the run's row and
        // this side's extract stage, to an extractor that reports them. Before, an automation's extract showed no
        // count until it finished (an audit month's 20-40 minute OMS reads read as stuck).
        if (params?.reconciliationRunResultId &&
                ec.service.getServiceDefinition(serviceName)?.inParameterNameList?.contains("reconciliationRunResultId")) {
            serviceParams.reconciliationRunResultId = params.reconciliationRunResultId
            serviceParams.progressStageCode = serviceParams.fileSide == AutomationExecutionSupport.FILE_SIDE_1 ?
                    RunObservability.STAGE_EXTRACT_FILE1 : RunObservability.STAGE_EXTRACT_FILE2
        }

        // Date-parameter names + the Shopify preserve-window flag are now data-driven: look the connector
        // up by the service being invoked (what the pre-registry switch keyed on). A source-level override
        // still wins; fall back to fromDate/toDate when no connector matches.
        // DAR-BE-176: data-defined endpoints share one extract service, so the source's own endpoint decides first.
        Map<String, Object> connectorForService = (Map<String, Object>) target.connector
        applyWindowParameters(serviceParams, automation, source, connectorForService, window)
        if (connectorForService?.preserveWindowInstants) serviceParams.preserveWindowInstants = true

        // DAR-BE-318 (plan 3b-2b, Task 14), DAR-BE-338: the side's Keep plan, from the automation's own filter rows.
        // The read gets the rows only when Keep runs there (sideKeepOf); a Spark side's Keep runs at the compare's ingest.
        Map sideKeep = sideKeepOf(ec, automation, source, connectorForService, serviceName, new LinkedHashMap<String, Object>(serviceParams),
                params?.get(KEEP_IN_SPARK) == true)
        applyExcludeFilterParameter(serviceParams, connectorForService, (List<Map<String, Object>>) sideKeep.readFilters)
        applyStatusParameter(serviceParams, connectorForService, source)
        applyWindowFieldParameter(serviceParams, connectorForService)
        // DAR-BE-239: the fields this side's rules read. Before, a scheduled run sent none, its HotWax read never asked
        // for paymentRefNums, and the transaction rule passed every order.
        List<String> readFields = ReconciliationSavedRunSupport.extractReadFields(ec, serviceName,
                readField(automation, "compareScopeId"), serviceParams.fileSide)
        // DAR-BE-318 (Ruling 3b2b-4): a Spark side's read keeps the fields its Keep reads, which the read no longer filters on.
        if (KeepStepSupport.applies(sideKeep)) {
            List<String> keepFields = ((Collection<String>) sideKeep.fields ?: []) as List<String>
            if (keepFields && declaresParameter(ec, serviceName, ReconciliationSavedRunSupport.READ_FIELDS_PARAMETER)) {
                readFields = ((readFields ?: []) + keepFields).unique()
            }
            if (keepFields && declaresParameter(ec, serviceName, KeepPlanSupport.KEEP_FIELDS_PARAMETER)) {
                serviceParams.put(KeepPlanSupport.KEEP_FIELDS_PARAMETER, new ArrayList<String>(keepFields))
            }
        }
        // DAR-BE-368: plus the fields the source's own parameters ask for (HotWax orderItems, so an audit finding shows the
        // order's lines), kept beside the rules' fields, not overwritten by them. Only a service that declares readFields
        // reads them (extractReadFields): Moqui drops the parameter for any other.
        readFields = withAskedReadFields(serviceParams.get(ReconciliationSavedRunSupport.READ_FIELDS_PARAMETER), readFields)
        if (readFields) serviceParams.put(ReconciliationSavedRunSupport.READ_FIELDS_PARAMETER, readFields)
        // DAR-BE-119: a read by key (an audit re-checking its older open findings), sent only to an extractor that
        // declares it: any other would ignore the keys and read the whole window.
        // DAR-BE-123: verifying findings reads only their records, by this side's own first key field.
        List verifyKeys = window?.auditVerifyKeys instanceof List ? AuditRecheckSupport.firstKeys((List) window.auditVerifyKeys).toList() : null
        if (params?.lookupKeys || verifyKeys) {
            if (!ec.service.getServiceDefinition(serviceName)?.inParameterNameList?.contains("lookupKeys")) {
                throw new IllegalStateException("${serviceName} cannot read by key")
            }
            serviceParams.lookupKeys = params?.lookupKeys ?: verifyKeys
            serviceParams.lookupKeyField = AuditRecheckSupport.firstKeyField(ec,
                    normalize(readField(automation, "compareScopeId")), normalize(readField(source, "fileSide")))
            if (!serviceParams.lookupKeyField) throw new IllegalStateException("${readField(source, 'fileSide')} has no key to read by")
            // DAR-BE-156: a re-check keeps the window too, where the extractor can (NetSuite); one reading by primary key
            // (the OMS orderId) needs none.
            if (params?.lookupWithinWindow && ec.service.getServiceDefinition(serviceName)?.inParameterNameList?.contains("lookupWithinWindow")) {
                serviceParams.lookupWithinWindow = true
            }
        }
        // DAR-BE-356: an audit's read of the window's records that changed since its recent read started, sent only to an
        // extractor that declares it: any other would read the whole window instead.
        if (params?.changedSince != null) {
            if (!declaresParameter(ec, serviceName, "changedSince")) throw new IllegalStateException("${serviceName} cannot read changed records")
            serviceParams.changedSince = params.changedSince
        }
        // DAR-BE-455: the change marks, sent only to an extract that declares them.
        applyChangeMarkParameters(serviceParams, auditWindowStart, params, { String name -> declaresParameter(ec, serviceName, name) })
        // DAR-BE-318 plan 3a: the window from the tenant's kept copy when the copy covers it; otherwise the live read below.
        Map served = KeptCopySupport.sliceIfServed(ec, KeptCopySupport.side(connectorForService, serviceParams, [
                tenantId   : serviceParams.companyUserGroupId, windowStart: serviceParams.windowStartDate,
                windowEnd  : serviceParams.windowEndDate,
                outputRunId: serviceParams.automationExecutionId ?: serviceParams.automationId,
                // DAR-BE-318 (plan 3b-2b): an effective-SPARK side's plan, so the slice leaves Keep to Spark and a projecting
                // source keeps the fields Spark's Keep reads (KeptCopySupport.callProjection); any other side slices as today.
                sideKeep   : KeepPlanSupport.SPARK == sideKeep.placement ? sideKeep : null]))
        if (served.served) {
            return KeptCopySupport.extractResult(served) + [readWindowFrom: serviceParams.windowStartDate,
                                                            readWindowThru: serviceParams.windowEndDate]
        }
        logger.info("${serviceParams.fileSide} reads live, not from a kept copy: ${served.reason}")

        def call = ec.service.sync().name(serviceName).parameters(serviceParams)
        if (call?.metaClass?.respondsTo(call, "disableAuthz")) call = call.disableAuthz()
        // Counted first: only an error this call adds is its failure (a side's login can leave one of its own).
        int errorsBefore = ((ec.message.getErrors() ?: []) as List).size()
        // A caller's own live extractor (params.liveExtractor, a Closure(serviceName, serviceParams)), for tests, as
        // RunExtractSupport.extractApiSource takes its serviceCaller; absent in production, which calls the service.
        Closure liveExtractor = params?.liveExtractor instanceof Closure ? (Closure) params.liveExtractor : null
        // OC158 (S14): when this side BEGAN reading, before the fetch. The ID index decides by it whether a connection drop came
        // after the read; the extract file's modified time is when the write ended, so a fetch straddling a drop read as later.
        Timestamp readStartedAt = nowTimestamp(ec)
        Map<String, Object> result = ((liveExtractor != null ? liveExtractor.call(serviceName, serviceParams) : call.call()) ?: [:]) as Map<String, Object>
        List<String> errors = (result.errors instanceof Collection ? (Collection) result.errors : [])
                .collect { Object error -> normalize(error) }
                .findAll { String error -> error } as List<String>
        // DAR-BE-130: a service that throws is caught by Moqui, which leaves the error on the message facade and
        // answers an empty map; taken as it came, that empty map closed the run as "no data".
        List added = ((ec.message.getErrors() ?: []) as List).drop(errorsBefore)
        if (added) {
            errors += added.collect { normalize(it) }.findAll { it } as List<String>
            ec.message.clearErrors()
        }
        if (errors) throw new IllegalStateException(errors.join("; "))
        // DAR-BE-374: what this run read feeds the ID index, in the background
        darpan.idindex.IdIndexRunHook.afterLiveRead(ec, normalize(serviceParams.companyUserGroupId), normalize(connectorForService?.systemEnumId),
                normalize(serviceParams[normalize(connectorForService?.configParameterName) ?: "sourceConfigId"]),
                normalize(result.fileLocation ?: result.dataManagerPath), readStartedAt)
        // DAR-BE-320 phase 1b: the window THIS side read (HotWax reads from its last covered day, the other side a
        // little earlier), recorded on the audit's source read.
        result = new LinkedHashMap<String, Object>(result)
        if (!result.containsKey("readWindowFrom")) result.readWindowFrom = serviceParams.windowStartDate
        if (!result.containsKey("readWindowThru")) result.readWindowThru = serviceParams.windowEndDate
        result.put(SIDE_KEEP, sideKeep)
        return result
    }

    /**
     * DAR-BE-318 (plan 3b-2b, Task 14). The key a side's extract result carries its Keep plan under, so the compare
     * (keepBySide), the read by the other side's keys (keptValues) and the side's recorded count take the same plan the
     * read was sent.
     */
    static final String SIDE_KEEP = "sideKeep"

    /**
     * DAR-BE-318 (plan 3b-2b, Task 14). The dispatch parameter by which a caller says its compare takes keepBySide, so a
     * Spark side's read may leave Keep to Spark. The run loop sets it on every run, an evaluate run's included (Task 16b: both
     * compares take keepBySide); the sync pulse sets it as SyncPulseReader decides, then runs the side's Keep over its own
     * extract; any other caller keeps every side's filters at the read.
     */
    static final String KEEP_IN_SPARK = "keepInSpark"

    /**
     * The extract a source dispatches to, resolved as callConfiguredSourceExtractor dispatches it (without its checks):
     * [metadata, serviceName, connector]. DAR-BE-176: a data-defined endpoint's connector names the extract to run, whatever
     * an older snapshot says, so cutting an endpoint over to its data definition (and back) is the connector row alone: no
     * stored automation is rewritten, so no migration. The connector is the source endpoint's own row when it names that
     * extract, else the row registered for the extract.
     */
    static Map<String, Object> extractTarget(def ec, def source, Map params) {
        Map<String, Object> metadata = resolveSourceExtractorMetadata(ec, source,
                params?.sourceExtractorConfigDefaults instanceof Map ? (Map<String, Object>) params.sourceExtractorConfigDefaults : [:])
        String serviceName = normalize(metadata.extractServiceName ?: metadata.serviceName)
        String endpoint = normalize(readField(source, "systemEnumId"))
        Map<String, Object> bySystem = endpoint ? SourceSystemConnectorSupport.resolve(ec, endpoint) : null
        if (normalize(bySystem?.dataSourceDefinitionId) && normalize(bySystem?.extractServiceName)) {
            serviceName = normalize(bySystem.extractServiceName)
        }
        Map<String, Object> connector = !serviceName ? null : bySystem?.extractServiceName == serviceName ? bySystem :
                SourceSystemConnectorSupport.resolveByExtractServiceName(ec, serviceName)
        return [metadata: metadata, serviceName: serviceName, connector: connector]
    }

    /**
     * DAR-BE-318 (plan 3b-2b, Task 14), DAR-BE-338. One automation side's Keep plan (KeepPlanSupport's shape), from the
     * automation's OWN filter rows (ReconciliationAutomationSourceFilter), read for the automation's tenant only: an automation
     * runs on its own filter copy, so a filter edit on its run reaches it only through sync#Automation. Its keys and record root
     * are the compare scope's, as the compare ingests them.
     * <ul>
     * <li>NONE (no filter parameter: uploads, databases): no rows are read, nothing is filtered, as today.</li>
     * <li>READ (a data-defined endpoint, Ruling 3b2b-16): the read gets the rows and filters, as today.</li>
     * <li>SPARK: the read gets no rows; Spark runs the connector's built-ins and the rows at the compare's ingest.</li>
     * </ul>
     * Where a SPARK side's Keep runs is KeepPlanSupport.effectiveSideKeep's one decision, the same as the interactive run's: it
     * keeps today's read (KeepPlanSupport.todaysRead) until its extract stops filtering (Ruling 3b2b-23), when the caller's compare
     * takes no keepBySide (keepInSpark false, KEEP_IN_SPARK), and when it is not keyed on top-level records.
     * A side whose data is a replayed file (landed, sideKeepOfResult) its read already filtered keeps today's read
     * (KeepPlanSupport.landedFilteredAtRead, asked by effectiveSideKeep).
     */
    static Map sideKeepOf(def ec, def automation, def source, Map connector, String serviceName, Map extractOptions,
                          boolean keepInSpark, File landed = null) {
        String placement = KeepPlanSupport.placement(connector)
        // NONE reads no filter rows: the gate hands back its empty plan as for any NONE side
        if (placement == KeepPlanSupport.NONE) return KeepPlanSupport.effectiveSideKeep(ec, [], connector, extractOptions, null, null, [], keepInSpark)
        String fileSide = normalize(readField(source, "fileSide"))
        List<Map<String, Object>> rows = loadAutomationSourceFilters(ec, normalize(readField(automation, "automationId")),
                fileSide, normalize(readField(automation, "companyUserGroupId")))
        // the side's keys and record root are the compare scope's, as the compare ingests the side (RuleSetCompareScopeAdapter)
        // and as the audit re-check and the sync pulse read them: Keep must decide on what is ingested (DAR-BE-338 review I1)
        Map shape = placement == KeepPlanSupport.SPARK ? sideKeyShape(ec, automation, fileSide) : [recordRoot: null, keyFields: []]
        return KeepPlanSupport.effectiveSideKeep(ec, rows, connector, extractOptions,
                serviceName ? ec.service.getServiceDefinition(serviceName) : null,
                (String) shape.recordRoot, (List<String>) shape.keyFields, keepInSpark, landed, fileSide)
    }

    /**
     * A side's record root and key field expressions: the compare scope's (RunConclusionStep.keySpec, as RunConclusionStep.keySpecFor
     * reads it), with its rows read for the AUTOMATION's tenant by an explicit condition, since a scheduled run has no signed-in
     * user to pin the tenant.
     */
    private static Map sideKeyShape(def ec, def automation, String fileSide) {
        String compareScopeId = normalize(readField(automation, "compareScopeId"))
        String tenantId = normalize(readField(automation, "companyUserGroupId"))
        if (!compareScopeId || !tenantId || !fileSide) return [recordRoot: null, keyFields: []]
        String why = "automation path reads its compare scope's key spec; explicit companyUserGroupId condition applied"
        List keyRows = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.rule.RuleSetCompareSourceKeyField", why)
                .condition("compareScopeId", compareScopeId).condition("fileSide", fileSide)
                .condition("companyUserGroupId", tenantId).orderBy("sequenceNum").useCache(false).list() ?: []
        // list(), not one(): one() on the full PK would drop the tenant pin.
        def sourceRow = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.rule.RuleSetCompareSource", why)
                .condition("compareScopeId", compareScopeId).condition("fileSide", fileSide)
                .condition("companyUserGroupId", tenantId).useCache(false).list()?.find()
        return [recordRoot: normalize(readField(sourceRow, "recordRootExpression")),
                keyFields : (List<String>) RunConclusionStep.keySpec(keyRows.collect { normalize(readField(it, "fieldExpression")) },
                        normalize(readField(sourceRow, "primaryIdExpression")), null, null).keyFields]
    }

    /**
     * The Keep plan a side's extract result carries (SIDE_KEEP), or, for a result that carries none (a retry replaying an
     * earlier attempt's file), the plan the side's extract would be sent now. DAR-BE-318 (Task 16e, review 16b-I1): a replayed
     * file its read already filtered (KeepPlanSupport.landedFilteredAtRead) keeps today's read, as the interactive retry's landed side
     * does (runSavedRunDiff): Spark Keep over it would write a zero-count .keep.json that the conclude pass reads as "not
     * found", and a side Spark cannot keep would fail although its data is filtered.
     */
    static Map sideKeepOfResult(def ec, def automation, def source, Map result, Map params, boolean keepInSpark = true) {
        if (result?.get(SIDE_KEEP) instanceof Map) return (Map) result.get(SIDE_KEEP)
        if (source == null) return null
        Map<String, Object> target = extractTarget(ec, source, params)
        Map<String, Object> options = ((Map) target.metadata)?.parameters instanceof Map ?
                new LinkedHashMap<String, Object>((Map) ((Map) target.metadata).parameters) : [:]
        // a replay's landed file, through the one resolver ExtractReplaySupport.replayResults used when it checked the file is on
        // disk (DAR-BE-409: any stamped shape); null for any other result
        String landedAt = normalize(result?.get("replayedFromExecutionId")) == null ? null :
                normalize(result.get("fileLocation") ?: result.get("dataManagerPath"))
        File landed = landedAt ? DataManagerSupport.landedFile(ec, landedAt)?.file as File : null
        return sideKeepOf(ec, automation, source, (Map) target.connector, (String) target.serviceName, options, keepInSpark, landed)
    }

    /**
     * DAR-BE-320. AuditRecentReadSupport.readsByChange for the one side of an audit's one-sided check: its endpoint's connector
     * row, whether the extract it dispatches to declares changedSince, and its first compare key as a record field (what the
     * re-check reads open findings by). A key that cannot be resolved is no candidate: the side reads the whole window.
     */
    static boolean sourceReadsByChange(def ec, def automation, def source, Map params) {
        String systemEnumId = normalize(readField(source, "systemEnumId"))
        try {
            boolean declares = declaresParameter(ec, normalize(extractTarget(ec, source, params)?.serviceName), "changedSince")
            if (!declares) return false
            Map connector = systemEnumId ? SourceSystemConnectorSupport.resolveBySystemEnumId(ec, systemEnumId) : null
            String keyField = AuditRecheckSupport.firstKeyField(ec, normalize(readField(automation, "compareScopeId")),
                    normalize(readField(source, "fileSide")))
            return darpan.audit.AuditRecentReadSupport.readsByChange(true, systemEnumId, connector, declares, keyField)
        } catch (Exception e) {
            logger.warn("${readField(source, 'fileSide')} (${systemEnumId}) reads the whole window: ${e.message}")
            return false
        }
    }

    /**
     * DAR-BE-320. A source's fields that steer what its extract reads (an automation source names its query in
     * safeMetadataJson, a run's compare source in sourceConfigId): two checks share a read only when all of them agree.
     */
    private static final List<String> SHARED_READ_SOURCE_FIELDS = ["systemEnumId", "sourceConfigId", "safeMetadataJson",
            "extractParametersJson", "systemMessageRemoteId", "databaseSourceQueryId",
            "apiRequestTemplateJson", "extractStatusIds"].asImmutable()

    /**
     * DAR-BE-430. The share key's source parts, SHARED_READ_SOURCE_FIELDS in order, with safeMetadataJson by its
     * parameters alone, keys sorted: the extract service it may also name is resolved into the key already (extractTarget),
     * so two sources of one query share however their metadata was written (gorjana R12's lacked extractServiceName).
     * Text that is not a JSON object keys as itself.
     */
    static List<Object> sharedReadSourceParts(def source) {
        return SHARED_READ_SOURCE_FIELDS.collect { String name ->
            Object value = declaredField(source, name)
            return name == "safeMetadataJson" ? metadataParametersKey(value) : value
        }
    }

    /**
     * DAR-BE-430 regression (GORJANA 2026-12-01). A side's filters as a share-key part: checks share a read only when they
     * also read with the same filters. The extract applies them (or the result carries their Keep plan), so a check that
     * took another's read was filtered the other's way: R12 (lineState IN CLOSED) took R10's read of the same query and
     * called ~40,000 open lines closed. Each rule as field|operator|values (values sorted), the rules sorted, so numbering
     * and order do not split a share. Pure.
     */
    static String sharedReadFilterKey(List<Map> rules) {
        return (rules ?: []).collect { Map rule ->
            String values = (normalize(rule.get("filterValues")) ?: "").tokenize(",").collect { it.trim() }.findAll { it }.sort().join(",")
            "${normalize(rule.get("fieldExpression")) ?: ""}|${normalize(rule.get("operator")) ?: ""}|${values}".toString()
        }.sort().join(";")
    }

    /** DAR-BE-430 regression: this automation's own filters for the source's side, as sharedReadFilterKey keys them. */
    static String sharedReadFilterPart(def ec, def automation, def source) {
        return sharedReadFilterKey(loadAutomationSourceFilters(ec, normalize(readField(automation, "automationId")),
                normalize(readField(source, "fileSide")), normalize(readField(automation, "companyUserGroupId"))))
    }

    private static Object metadataParametersKey(Object raw) {
        String text = raw?.toString()?.trim()
        if (!text) return null
        try {
            Object parsed = new groovy.json.JsonSlurper().parseText(text)
            if (parsed instanceof Map) return groovy.json.JsonOutput.toJson(new TreeMap((Map) (((Map) parsed).get("parameters") ?: [:])))
        } catch (Exception notJson) {
            // not JSON: keyed as written
            logger.debug("Shared read key: a source's safeMetadataJson is not a JSON object ({}); keyed by its text", notJson.message)
        }
        return text
    }

    /** A field of a source row or map, null when its entity does not declare it (EntityValue.get throws then). */
    static Object declaredField(def source, String name) {
        if (source == null) return null
        // an EntityValue is a Map too: ask it first
        if (source instanceof org.moqui.entity.EntityValue) return ((org.moqui.entity.EntityValue) source).isField(name) ? source.get(name) : null
        return readField(source, name)
    }

    /** DAR-BE-455. Take (or reuse) today's change mark for this read's audit window and answer it as changeMark. */
    static final String TAKE_CHANGE_MARK = "takeChangeMark"
    /** DAR-BE-455. The audit window's first instant (its own start, never the recent start): the change mark's fromDate. */
    static final String CHANGE_MARK_FROM_DATE = "changeMarkFromDate"
    /** DAR-BE-455. The basis reads' change marks, comma-joined: with changedSince, what changed is told from them. */
    static final String CHANGE_MARK_SINCE = "changeMarkSince"
    /** DAR-BE-455. The out-parameter an extract answers its change mark in. */
    static final String CHANGE_MARK = "changeMark"

    /**
     * DAR-BE-455. An audit window's read (auditWindowStart: the window's own start; null off an audit) asks an extract that
     * declares takeChangeMark for one, with changeMarkFromDate the window's own start: on every read of the window but a
     * read by key (lookupKeys), whatever the recent start, so a morning that reads its whole window still takes one for the
     * next. changeMarkSince rides along when the caller sends it (params) and the extract declares it. declares(name):
     * whether the extract declares the in-parameter. Pure.
     */
    static void applyChangeMarkParameters(Map<String, Object> serviceParams, Object auditWindowStart, Map params, Closure declares) {
        if (auditWindowStart != null && !serviceParams.lookupKeys && declares.call(TAKE_CHANGE_MARK)) {
            serviceParams.put(TAKE_CHANGE_MARK, true)
            serviceParams.put(CHANGE_MARK_FROM_DATE, auditWindowStart)
        }
        String since = normalize(params?.get(CHANGE_MARK_SINCE))
        if (since && declares.call(CHANGE_MARK_SINCE)) serviceParams.put(CHANGE_MARK_SINCE, since)
    }

    /** Whether serviceName's definition declares the in-parameter (ServiceDefinition.inParameterNameList). */
    static boolean declaresParameter(def ec, String serviceName, String parameterName) {
        if (!serviceName || !parameterName) return false
        return ec.service.getServiceDefinition(serviceName)?.inParameterNameList?.contains(parameterName) ? true : false
    }

    /**
     * Date-parameter names are data-driven: a source-level override wins, then the connector, then
     * fromDate/toDate. Every extract is sent its window: the one connector that could read by status with
     * no window (REST OMS_TRANSFER_ORDERS) was retired with HotWax REST (DAR-BE-052).
     */
    protected static Map<String, Object> applyWindowParameters(Map<String, Object> serviceParams,
                                                               def automation, def source,
                                                               Map<String, Object> connector,
                                                               Map<String, Object> window) {
        String dateFromParameterName = normalize(readField(source, "dateFromParameterName")) ?:
                (normalize(connector?.dateFromParameterName) ?: "fromDate")
        String dateToParameterName = normalize(readField(source, "dateToParameterName")) ?:
                (normalize(connector?.dateToParameterName) ?: "toDate")
        // DAR-BE-057, the scheduled half. A DATE-granular source is sent the calendar day rather than
        // the instant, read in the automation's own windowTimeZone — the zone its window was built in.
        // The interactive path does the same thing in RunExtractSupport.buildExtractParams; both are
        // one branch because the divergence between these two dispatchers is already documented debt
        // and this is not the place to widen it.
        if (connector?.windowDateOnly == true) {
            Object zone = AutomationWindows.automationZone(null, automation).id   // S99-020: no zone = the tenant's
            serviceParams[dateFromParameterName] = ReconciliationApiWindowSupport
                    .calendarDateIn((java.sql.Timestamp) window.childWindowStartDate, zone)
            serviceParams[dateToParameterName] = ReconciliationApiWindowSupport
                    .calendarDateIn((java.sql.Timestamp) window.childWindowEndDate, zone)
            return serviceParams
        }
        serviceParams[dateFromParameterName] = window.childWindowStartDate
        serviceParams[dateToParameterName] = window.childWindowEndDate
        return serviceParams
    }

    /** Registry-driven: only a connector that declares a filter parameter receives exclusion rules. */
    protected static Map<String, Object> applyExcludeFilterParameter(Map<String, Object> serviceParams,
                                                                     Map<String, Object> connector,
                                                                     List<Map<String, Object>> excludeFilters) {
        String filterParameterName = normalize(connector?.get("filterParameterName"))
        if (filterParameterName && excludeFilters) serviceParams.put(filterParameterName, excludeFilters)
        return serviceParams
    }

    /** Registry-driven, same shape as applyExcludeFilterParameter: only a connector that declares a
     *  status parameter ever receives one. */
    protected static Map<String, Object> applyStatusParameter(Map<String, Object> serviceParams,
                                                              Map<String, Object> connector,
                                                              def source) {
        String statusParameterName = normalize(connector?.get("statusParameterName"))
        if (!statusParameterName) return serviceParams

        List<String> statusIds = (normalize(readField(source, "extractStatusIds")) ?: "")
                .tokenize(",")
                .collect { String value -> normalize(value) }
                .findAll { String value -> value } as List<String>
        if (statusIds) serviceParams.put(statusParameterName, statusIds)
        return serviceParams
    }

    /** Config over code: the connector names the record date field its extract window filters on.
     *  Blank leaves the parameter unset so the extractor keeps its own default (orderDate), which is
     *  what every pre-existing connector row does. */
    protected static Map<String, Object> applyWindowFieldParameter(Map<String, Object> serviceParams,
                                                                   Map<String, Object> connector) {
        String windowFieldName = normalize(connector?.get("windowFieldName"))
        if (windowFieldName) serviceParams.windowFieldName = windowFieldName
        return serviceParams
    }

    /**
     * DAR-BE-368. The read fields a source's own parameters ask for (asked) first, then the rules' (readFields), each once.
     * No rules' fields (null: the service does not declare readFields, or the side has no scope) leaves asked as it is.
     */
    static List<String> withAskedReadFields(Object asked, List<String> readFields) {
        if (!(asked instanceof Collection) || readFields == null) return readFields
        return (((Collection) asked).collect { normalize(it) }.findAll { it } + readFields).unique() as List<String>
    }
}
