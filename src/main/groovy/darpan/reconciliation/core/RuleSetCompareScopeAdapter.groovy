package darpan.reconciliation.core

import darpan.common.DarpanEntityConstants
import darpan.facade.common.TenantScopedFinder
import org.apache.spark.sql.Column
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.Row
import org.apache.spark.sql.SparkSession
import org.apache.spark.storage.StorageLevel
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static org.apache.spark.sql.functions.col
import static org.apache.spark.sql.functions.lower
import static org.apache.spark.sql.functions.lit
import static org.apache.spark.sql.functions.trim
import static org.apache.spark.sql.functions.when

class RuleSetCompareScopeAdapter {
    private static final Logger logger = LoggerFactory.getLogger(RuleSetCompareScopeAdapter.class)
    private static final List<String> FILE_SIDES = ["FILE_1", "FILE_2"].asImmutable()
    private static final Map<String, String> SIDE_PREFIX_BY_SIDE = [FILE_1: "file1", FILE_2: "file2"].asImmutable()

    /** A scope that diffs two sources. Every scope that existed before DAR-BE-049 is one of these. */
    static final String SCOPE_MODE_COMPARE = "COMPARE"
    /** A scope that evaluates ONE source, whose emitted rows ARE its findings (DAR-BE-049). */
    static final String SCOPE_MODE_EVALUATE = "EVALUATE"
    private static final List<String> SCOPE_MODES = [SCOPE_MODE_COMPARE, SCOPE_MODE_EVALUATE].asImmutable()
    private static final Map<String, String> SIDE_FALLBACK_LABEL_BY_SIDE = [FILE_1: "File 1", FILE_2: "File 2"].asImmutable()
    private static final Set<String> SUPPORTED_FILE_TYPES = ["CSV", "JSON"] as Set
    /** DAR-BE-337: how the repeated-key warning ends, so RunConclusionSupport.applyHidden can withdraw it once a rule hid
     *  every repeated-key row. */
    static final String DUPLICATE_KEY_WARNING_TAIL = "every record under them is reported as a duplicate finding and left out of the compare."

    /**
     * OC15 (Aditi, F-E3): one warning per side whose ingest left records out for a null or blank single-field key
     * (ingestFile's keylessCount), so a record with no key is reported instead of vanishing from every bucket.
     */
    static List<String> keylessWarnings(Map<String, Object> ingestBySide, Map<String, String> labelBySide, String compareScopeLabel) {
        List<String> warnings = []
        (ingestBySide ?: [:]).each { String fileSide, Object ingest ->
            long keyless = (((Map) ingest)?.get("keylessCount") ?: 0L) as long
            if (keyless > 0L) warnings.add(CompareDatasetSupport.keylessRecordWarning(
                    "Compare scope '${compareScopeLabel}' ${fileSide} (${labelBySide?.get(fileSide) ?: fileSide})", keyless))
        }
        return warnings
    }

    /** The repeated-key warning, built in one place so it always ends with DUPLICATE_KEY_WARNING_TAIL (I4). */
    static String duplicateKeyWarning(Object sideRef, long count) {
        return "${sideRef} has ${count} key(s) on more than one record; ${DUPLICATE_KEY_WARNING_TAIL}".toString()
    }
    private static final int MAX_COMPOSITE_KEY_FIELDS = 5

    /**
     * How many sides this scope legally has, given its mode (DAR-BE-049).
     *
     * The engine was two-sided by construction: FILE_SIDES was a constant and a scope missing either
     * side threw. That is correct for a comparison and wrong for an exception check — "which rows fail
     * a predicate" has ONE source, and its findings are its rows. So the mode decides the side count
     * rather than a constant doing it.
     *
     * Pure and package-visible so the arithmetic is pinned by a fast unit test rather than only by a
     * booted smoke test; see RuleSetCompareScopeModeTests.
     */
    static List<String> resolveActiveSides(String scopeMode, Collection<String> presentSides, String compareScopeLabel) {
        // A stored null MUST mean COMPARE. Every scope configured before this field existed has no
        // value, and defaulting the other way would silently convert every live reconciliation into a
        // one-sided evaluate the moment the column was added.
        String mode = ReconciliationServices.normalize(scopeMode)?.toUpperCase() ?: SCOPE_MODE_COMPARE
        if (!(mode in SCOPE_MODES)) {
            // Deliberately NOT falling back to COMPARE: a typo'd mode would then run a different
            // reconciliation than the one configured and report success.
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' has unsupported " +
                    "scopeMode ${scopeMode}. Supported values: ${SCOPE_MODES.join(', ')}")
        }
        Set<String> present = ((presentSides ?: []) as Collection<String>)
                .findAll { it }.collect { it.trim().toUpperCase() }.toSet()

        if (mode == SCOPE_MODE_EVALUATE) {
            if (!present.contains("FILE_1")) {
                throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' is ${SCOPE_MODE_EVALUATE} " +
                        "and must define a FILE_1 source; the single-source plumbing is keyed on FILE_1")
            }
            if (present.contains("FILE_2")) {
                throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' is ${SCOPE_MODE_EVALUATE}, " +
                        "which takes one source, but a FILE_2 source is defined. Use ${SCOPE_MODE_COMPARE} to diff two sources.")
            }
            return ["FILE_1"].asImmutable()
        }
        if (FILE_SIDES.any { String fileSide -> !present.contains(fileSide) }) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' must define both FILE_1 and FILE_2 sources")
        }
        return FILE_SIDES
    }

    static Map<String, Object> prepareRuleSetCompareScope(ExecutionContext ec) {
        Map<String, Object> context = (Map<String, Object>) ec.contextStack

        String ruleSetId = ReconciliationServices.normalize(context.get("ruleSetId"))
        String compareScopeId = ReconciliationServices.normalize(context.get("compareScopeId"))
        Boolean hasHeader = (Boolean) context.get("hasHeader")
        // Security (HIGH gaps 3,5): any caller-supplied sparkMaster is ignored; embeddedSparkSession reads the server's.
        String sparkAppName = ReconciliationServices.normalize(context.get("sparkAppName")) ?: "RuleSetCompareScopePreparation"

        List<String> processingWarnings = ((List<String>) context.get("processingWarnings") ?: []) as List<String>
        List<String> validationErrors = ((List<String>) context.get("validationErrors") ?: []) as List<String>
        Map<String, Object> sideInputBySide = sideInputsFrom(context)

        if (!ruleSetId) throw new IllegalArgumentException("ruleSetId is required")
        if (!compareScopeId) throw new IllegalArgumentException("compareScopeId is required")
        // FILE_1 is required in EVERY mode, so it is still checked here — before the scope is loaded,
        // which is the cheapest place to fail. FILE_2 cannot be checked yet: whether it is required at
        // all depends on the scope's scopeMode, which is not known until the scope row is read. That
        // check is planSides' per-active-side loop (DAR-BE-049).
        if (!sideInputBySide.FILE_1.fileLocation) throw new IllegalArgumentException("file1Location is required")

        Map<String, Object> loaded = loadCompareScope(ec, ruleSetId, compareScopeId)
        def compareScope = loaded.compareScope
        String compareScopeLabel = (String) loaded.label
        Map<String, Object> sourceBySide = (Map<String, Object>) loaded.sourceBySide
        List<String> activeSides = resolveActiveSides(
                ReconciliationServices.normalize(compareScope.scopeMode), sourceBySide.keySet(), compareScopeLabel)
        boolean singleSided = activeSides.size() == 1

        Map<String, Object> sidePlanBySide = planSides(ec, activeSides, sideInputBySide, sourceBySide, compareScopeLabel, processingWarnings)
        Map<String, Object> file1Plan = (Map<String, Object>) sidePlanBySide.FILE_1
        // Null on an EVALUATE scope. Every read of it below is guarded rather than branched, so the
        // COMPARE path executes exactly the statements it did before this change.
        Map<String, Object> file2Plan = (Map<String, Object>) sidePlanBySide.FILE_2
        Map<String, Object> file1Config = (Map<String, Object>) file1Plan.config
        Map<String, Object> file2Config = (Map<String, Object>) file2Plan?.config
        List<Map<String, Object>> file1IdSpecs = (List<Map<String, Object>>) file1Plan.idSpecs
        List<Map<String, Object>> file2IdSpecs = (List<Map<String, Object>>) file2Plan?.idSpecs
        // Defense in depth: the facade-level create#RuleSetRun/save#RuleSetRun guard already rejects
        // mismatched cross-side composite key-field counts at request time, but this adapter is the
        // single choke point every extraction path (including ones that predate or bypass that facade
        // guard) funnels through before ingest — re-check here so a stored scope with skewed counts
        // fails loudly instead of silently mis-composing compare_id joins.
        // Single-sided by definition has no cross-side key count to match; the guard below would
        // otherwise compare the one side against null and report skew that does not exist.
        if (!singleSided) assertMatchingIdSpecCounts(file1IdSpecs, file2IdSpecs)

        logger.info("Preparing compare scope extraction: ruleSet={} compareScope={} objectType={} mode={} file1Type={} file2Type={}",
                ruleSetId, compareScopeId, compareScope.objectType,
                singleSided ? SCOPE_MODE_EVALUATE : SCOPE_MODE_COMPARE, file1Plan.fileType, file2Plan?.fileType)

        // The JVM's one embedded session: server-side master only (never a caller's), UI off, shuffle partitions set at runtime.
        SparkSession spark = ReconciliationServices.embeddedSparkSession(ec, sparkAppName)

        // DAR-BE-318 (plan 3b-2b, Task 11): each side's Keep (KeepPlanSupport.effectiveSideKeep), keyed FILE_1/FILE_2. It runs at ingest,
        // before the id restriction, keys out and duplicate split below, so those see kept records only. A side with no entry,
        // or whose Keep is not Spark's, is ingested as before. Live runs pass none until Tasks 13 and 14.
        Map keepBySide = (Map) context.get("keepBySide")
        // The Keep step's persisted frames: the caller's to release, and released here if the compare fails before returning.
        List<Dataset> keepPersisted = []
        Map<String, Object> ingestBySide = [:]
        try {
            ingestSides(ec, spark, activeSides, sidePlanBySide, hasHeader != null ? hasHeader : true, validationErrors, keepBySide,
                    compareScopeId, keepPersisted, ingestBySide)
            Map<String, String> labelBySide = activeSides.collectEntries { String side -> [(side): (String) ((Map) sidePlanBySide[side]).label] }
            processingWarnings.addAll(keylessWarnings(ingestBySide, labelBySide, compareScopeLabel))
            // What each Keep side set aside, keyed file1/file2, read before anything below narrows the frames. A compare id held
            // by a kept and a set-aside record (review M8) is in both: the kept record takes part in the compare, and the id is
            // still named here, as the extractor's side file names every record it set aside.
            Map keep = keepOutputs(activeSides, ingestBySide)
            Map<String, Set<String>> setAsideBySide = (Map<String, Set<String>>) keep.setAsideBySide
            Map<String, Map> keepSummaryBySide = (Map<String, Map>) keep.keepSummaryBySide
            // DAR-UI-048: a flowchart child asks only about its parent's branch, and reports what it asked about.
            String includeIdsLocation = ReconciliationServices.normalize(context.get("file1IncludeIdsLocation"))
            if (includeIdsLocation) {
                Map<String, Object> restricted = restrictSideToIdFile(ingestBySide, "FILE_1", includeIdsLocation)
                ingestBySide = (Map<String, Object>) restricted.ingestBySide
                String keyWarning = keyMismatchWarning(singleSided, restricted, compareScopeLabel)
                if (keyWarning) processingWarnings.add(keyWarning)
            }
            String keysOutLocation = ReconciliationServices.normalize(context.get("file1KeysOutLocation"))
            if (keysOutLocation) writeSideIds(ingestBySide, "FILE_1", keysOutLocation)
            // DAR-BE-091. The other side's keys too, so an audit run's examined records cover both systems: a finding whose
            // record now exists only on FILE_2 was looked at, and may close.
            String file2KeysOutLocation = ReconciliationServices.normalize(context.get("file2KeysOutLocation"))
            if (file2KeysOutLocation && !singleSided) writeSideIds(ingestBySide, "FILE_2", file2KeysOutLocation)
            // DAR-BE-439: a side that adds up its repeated keys does so first, so a key it sums is compared as one record.
            ingestBySide = sumRepeatedKeySides(ingestBySide,
                    activeSides.collectEntries { String side -> [(side): ((Map) ((Map) sidePlanBySide[side]).config).duplicateKeyHandling] },
                    activeSides.collectEntries { String side -> [(side): "Compare scope '${compareScopeLabel}' ${side} (${labelBySide[side]})".toString()] },
                    processingWarnings)
            // DAR-BE-165: every repeated key on either side is reported as findings (DAR-BE-063's FINDING, now the only
            // behaviour) and leaves the compare on BOTH sides. It used to fail a ruled run outright, so a month-wide run
            // with one order twice in HotWax showed nothing, and to collapse silently into a match on a base-diff run.
            // An evaluate run never joins on compare_id, so its repeated ids are its findings and pass through untouched.
            Map<String, Object> duplicateSplit = singleSided ? [ingestBySide: ingestBySide, duplicateDataBySide: [:], duplicateKeyCountBySide: [:], persistedFrames: []] :
                    splitDuplicateKeys(ingestBySide, labelBySide)
            ingestBySide = (Map<String, Object>) duplicateSplit.ingestBySide
            ((Map<String, Long>) duplicateSplit.duplicateKeyCountBySide).each { String fileSide, Long count ->
                if (count > 0) processingWarnings.add(duplicateKeyWarning(
                        "Compare scope '${compareScopeLabel}' ${fileSide} (${((Map) sidePlanBySide[fileSide]).label})", count))
            }
            Map<String, Object> ingest1 = (Map<String, Object>) ingestBySide.FILE_1
            Map<String, Object> ingest2 = (Map<String, Object>) ingestBySide.FILE_2

            // Audit 2026-06-11 #16: the legacy reconcileUnifiedFiles path persists its id frames, but the
            // RuleSet path returned un-cached Datasets that the XML orchestration then re-reads and
            // re-parses across many independent Spark actions (two anti-joins, two missing-diff joins, the
            // matched-id join, the matched-pair join, plus counts). Persist the four ingested frames to
            // disk once so those actions reuse them. They are returned in `persistedSources` so the
            // outermost owner (reconcileGenericFiles) can unpersist them in a finally — no block leak.
            Dataset file1IdDf = ((Dataset) ingest1.idDf)?.persist(StorageLevel.DISK_ONLY())
            Dataset file2IdDf = ((Dataset) ingest2?.idDf)?.persist(StorageLevel.DISK_ONLY())
            Dataset file1DataDf = ((Dataset) ingest1.dataDf)?.persist(StorageLevel.DISK_ONLY())
            Dataset file2DataDf = ((Dataset) ingest2?.dataDf)?.persist(StorageLevel.DISK_ONLY())
            Dataset file1DuplicateDataDf = ((Dataset) ((Map) duplicateSplit.duplicateDataBySide).FILE_1)?.persist(StorageLevel.DISK_ONLY())
            Dataset file2DuplicateDataDf = ((Dataset) ((Map) duplicateSplit.duplicateDataBySide).FILE_2)?.persist(StorageLevel.DISK_ONLY())

            Map<String, Object> prepared = [
                    ruleSetId        : ruleSetId,
                    compareScopeId   : compareScopeId,
                    compareScopeDescription: compareScopeLabel,
                    objectType       : ReconciliationServices.normalize(compareScope.objectType),
                    scopeMode        : singleSided ? SCOPE_MODE_EVALUATE : SCOPE_MODE_COMPARE,
                    file1Type        : file1Plan.fileType,
                    file2Type        : file2Plan?.fileType,
                    file1SystemEnumId: file1Config.systemEnumId,
                    file2SystemEnumId: file2Config?.systemEnumId,
                    file1SchemaFileName: file1Config.schemaFileName,
                    file2SchemaFileName: file2Config?.schemaFileName,
                    file1IdExpression: file1IdSpecs.collect { it.idExpr }.join(' + '),
                    file2IdExpression: file2IdSpecs ? file2IdSpecs.collect { it.idExpr }.join(' + ') : null,
                    file1IdNormalizer: file1IdSpecs.collect { it.idNormalizer }.findAll { it }.join(', ') ?: null,
                    file2IdNormalizer: file2IdSpecs ? (file2IdSpecs.collect { it.idNormalizer }.findAll { it }.join(', ') ?: null) : null,
                    file1Label       : file1Plan.label,
                    file2Label       : file2Plan?.label,
                    file1IdDf        : file1IdDf,
                    file2IdDf        : file2IdDf,
                    file1DataDf      : file1DataDf,
                    file2DataDf      : file2DataDf,
                    file1DuplicateDataDf: file1DuplicateDataDf,
                    file2DuplicateDataDf: file2DuplicateDataDf,
                    persistedSources : ([file1IdDf, file2IdDf, file1DataDf, file2DataDf, file1DuplicateDataDf, file2DuplicateDataDf] +
                            ((List) duplicateSplit.persistedFrames) + keepPersisted).findAll { it != null },
                    validationErrors : validationErrors,
                    processingWarnings: processingWarnings
            ]
            // Set only when a side kept in Spark, so a compare without Keep returns exactly what it did before.
            if (keepSummaryBySide) {
                prepared.setAsideBySide = setAsideBySide
                prepared.keepSummaryBySide = keepSummaryBySide
            }
            return prepared
        } catch (Throwable failure) {
            keepPersisted.each { Dataset frame -> frame.unpersist() }
            throw failure
        }
    }

    /** The caller's per-side inputs (the file1- and file2-prefixed context fields), FILE_1 and FILE_2 alike; the scope decides which are used. */
    private static Map<String, Object> sideInputsFrom(Map<String, Object> context) {
        return FILE_SIDES.collectEntries { String fileSide ->
            String prefix = SIDE_PREFIX_BY_SIDE[fileSide]
            [(fileSide): [
                    fileLocation  : ReconciliationServices.normalize(context.get("${prefix}Location")),
                    fileName      : ReconciliationServices.normalize(context.get("${prefix}Name")),
                    fileTypeEnumId: ReconciliationServices.normalize(context.get("${prefix}FileTypeEnumId")),
                    schemaFileName: ReconciliationServices.normalize(context.get("${prefix}SchemaFileName")),
                    fileLabel     : ReconciliationServices.normalize(context.get("${prefix}Label"))
            ]]
        } as Map<String, Object>
    }

    /** The compare scope, read through its tenant-gated RuleSet, with its display label and its sources keyed by side. */
    private static Map<String, Object> loadCompareScope(ExecutionContext ec, String ruleSetId, String compareScopeId) {
        // RuleSetCompareScope has no companyUserGroupId — gate via parent RuleSet (directly-owned).
        // findTenantScopedChildren gates the RuleSet and returns a pre-scoped finder for its compare scopes.
        def compareScopeBaseFinder = TenantScopedFinder.findTenantScopedChildren(
                ec, DarpanEntityConstants.RULE_SET_COMPARE_SCOPE,
                "darpan.rule.RuleSet", "ruleSetId", ruleSetId, "ruleSetId")
        if (compareScopeBaseFinder == null) {
            throw new IllegalArgumentException("RuleSet ${ruleSetId} was not found or is not accessible in your active tenant")
        }
        def compareScope = compareScopeBaseFinder.condition("compareScopeId", compareScopeId).useCache(false).one()
        if (!compareScope) {
            throw new IllegalArgumentException("Compare scope ${compareScopeId} was not found")
        }
        String scopeRuleSetId = ReconciliationServices.normalize(compareScope.ruleSetId)
        String compareScopeLabel = ReconciliationServices.compareScopeDisplayName(compareScope.compareScopeId, compareScope.description)
        if (scopeRuleSetId != ruleSetId) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' belongs to RuleSet ${scopeRuleSetId}, not ${ruleSetId}")
        }

        List sources = compareScope.findRelated("sources", null, ["fileSide"], false, false) ?: []
        if (!sources) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' has no source definitions")
        }
        Map<String, Object> sourceBySide = sources.collectEntries { source ->
            [(ReconciliationServices.normalize(source.fileSide)?.toUpperCase()): source]
        }
        String unsupportedFileSide = sourceBySide.keySet().find { String fileSide -> !(fileSide in FILE_SIDES) }
        if (unsupportedFileSide) {
            def source = sources.find { source -> ReconciliationServices.normalize(source.fileSide)?.toUpperCase() == unsupportedFileSide }
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' has unsupported fileSide ${source?.fileSide}. Supported values: FILE_1, FILE_2")
        }
        return [compareScope: compareScope, label: compareScopeLabel, sourceBySide: sourceBySide] as Map<String, Object>
    }

    /** Each active side's plan: config (scope source over caller input), resolved file type, id specs and label. */
    private static Map<String, Object> planSides(ExecutionContext ec, List<String> activeSides, Map<String, Object> sideInputBySide,
                                                 Map<String, Object> sourceBySide, String compareScopeLabel, List<String> processingWarnings) {
        // file2Location cannot be declared required on the service any more (an EVALUATE scope has no
        // second side and a declarative requirement cannot be conditional), so it is enforced here,
        // per ACTIVE side, where the count is finally known.
        activeSides.each { String fileSide ->
            if (!((Map<String, Object>) sideInputBySide[fileSide])?.get("fileLocation")) {
                throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' needs a " +
                        "${SIDE_PREFIX_BY_SIDE[fileSide]}Location for its ${fileSide} source")
            }
        }

        Map<String, Object> sideConfigBySide = activeSides.collectEntries { String fileSide ->
            Map<String, Object> sideInput = (Map<String, Object>) sideInputBySide[fileSide]
            def source = sourceBySide[fileSide]
            [(fileSide): [
                    fileSide            : ReconciliationServices.normalize(source.fileSide)?.toUpperCase(),
                    systemEnumId        : ReconciliationServices.normalize(source.systemEnumId),
                    fileTypeEnumId      : sideInput.fileTypeEnumId ?: ReconciliationServices.normalize(source.fileTypeEnumId),
                    schemaFileName      : sideInput.schemaFileName ?: ReconciliationServices.normalize(source.schemaFileName),
                    recordRootExpression: ReconciliationServices.normalize(source.recordRootExpression),
                    primaryIdExpression : ReconciliationServices.normalize(source.primaryIdExpression),
                    idValueNormalizer   : ReconciliationServices.normalize(source.idValueNormalizer),
                    duplicateKeyHandling: ReconciliationServices.normalize(source.duplicateKeyHandling),
                    keyFields           : source.findRelated("keyFields", null, ["sequenceNum"], false, false) ?: []
            ]]
        }
        List<String> fileTypeEnumIds = sideConfigBySide.values()
                .collect { Map<String, Object> sideConfig -> ReconciliationServices.normalize(sideConfig.fileTypeEnumId) }
                .findAll { String enumId -> enumId }
                .unique()
        Map<String, Object> fileTypeEnumById = fileTypeEnumIds ?
                TenantScopedFinder.findGlobalUnscoped(ec, "moqui.basic.Enumeration",
                        "framework reference data: enumeration batch lookup for file type labels")
                        .condition("enumId", "in", fileTypeEnumIds)
                        .useCache(true)
                        .list()
                        .collectEntries { enumValue -> [(ReconciliationServices.normalize(enumValue.enumId)): enumValue] } :
                [:]
        Map<String, Object> sidePlanBySide = activeSides.collectEntries { String fileSide ->
            Map<String, Object> sideInput = (Map<String, Object>) sideInputBySide[fileSide]
            Map<String, Object> sideConfig = (Map<String, Object>) sideConfigBySide[fileSide]
            String safeName = (String) sideInput.fileName ?:
                    safeNameFromLocation((String) sideInput.fileLocation, SIDE_PREFIX_BY_SIDE[fileSide])
            String fileType = ReconciliationServices.normalize(fileTypeEnumById[sideConfig.fileTypeEnumId]?.enumCode) ?:
                    detectFileTypeFromName(safeName)
            if (!fileType) {
                processingWarnings.add("File type auto-detected as CSV for ${safeName} because compare scope '${compareScopeLabel}' has no ${fileSide} fileTypeEnumId")
                fileType = "CSV"
            }

            fileType = fileType.toUpperCase()
            validateSupportedFileType(compareScopeLabel, fileSide, fileType)
            [(fileSide): [
                    config      : sideConfig,
                    fileLocation: sideInput.fileLocation,
                    fileType    : fileType,
                    idSpecs     : buildCompareSourceIdSpecs(compareScopeLabel, fileSide, fileType, sideConfig, processingWarnings),
                    label       : sideInput.fileLabel ?: ReconciliationServices.resolveEnumLabel(ec, (String) sideConfig.systemEnumId, SIDE_FALLBACK_LABEL_BY_SIDE[fileSide])
            ]]
        }
        return sidePlanBySide
    }

    /**
     * Ingests every active side into ingestBySide. A side's Keep frames go into keepPersisted as they are made, so the caller
     * releases them even when a later side fails. DAR-BE-031: a missing ID field is reported in plain words.
     */
    private static void ingestSides(ExecutionContext ec, SparkSession spark, List<String> activeSides, Map<String, Object> sidePlanBySide,
                                    boolean hasHeader, List<String> validationErrors, Map keepBySide, String compareScopeId,
                                    List<Dataset> keepPersisted, Map<String, Object> ingestBySide) {
        activeSides.each { String fileSide ->
            Map<String, Object> plan = (Map<String, Object>) sidePlanBySide[fileSide]
            Map<String, Object> config = (Map<String, Object>) plan.config
            Map ingest
            try {
                ingest = ReconciliationServices.ingestFile(
                        ec, spark, (String) plan.fileLocation, (String) plan.fileType, (List) plan.idSpecs,
                        hasHeader, (String) plan.label, validationErrors,
                        (String) config.schemaFileName, (Map) keepBySide?.get(fileSide))
            } catch (Exception e) {
                // DAR-BE-031: the ID field is not in this tenant's records; say so, not as a Spark struct error.
                String plain = CompareFieldErrors.plainMessage(e, (String) plan.label)
                // No cause attached: Moqui adds every cause's message as an error of its own, which would put the raw
                // Spark text back in front of the person. The server log keeps it.
                if (plain) { logger.warn("Compare scope {} {}: {}", compareScopeId, fileSide, e.toString()); throw new IllegalArgumentException(plain) }
                throw e
            }
            keepPersisted.addAll((List<Dataset>) ingest.persisted ?: [])
            ingestBySide.put(fileSide, ingest)
        }
    }

    /** DAR-BE-318. What each Keep side set aside (its compare ids) and its summary, keyed file1/file2; empty without Keep. */
    private static Map keepOutputs(List<String> activeSides, Map<String, Object> ingestBySide) {
        Map<String, Set<String>> setAsideBySide = [:]
        Map<String, Map> keepSummaryBySide = [:]
        activeSides.each { String fileSide ->
            Map ingest = (Map) ingestBySide[fileSide]
            if (ingest.keepSummary == null) return
            keepSummaryBySide.put(SIDE_PREFIX_BY_SIDE[fileSide], (Map) ingest.keepSummary)
            setAsideBySide.put(SIDE_PREFIX_BY_SIDE[fileSide], compareIdSet((Dataset) ingest.asideIdDf))
        }
        return [setAsideBySide: setAsideBySide, keepSummaryBySide: keepSummaryBySide]
    }

    /** DAR-BE-318. The distinct compare ids of an id frame. */
    private static Set<String> compareIdSet(Dataset idDf) {
        Set<String> ids = new TreeSet<String>()
        if (idDf == null) return ids
        Iterator<Row> it = idDf.select("compare_id").distinct().toLocalIterator()
        while (it.hasNext()) {
            Object value = it.next().get(0)
            if (value != null) ids.add(value.toString())
        }
        return ids
    }

    /**
     * DAR-UI-048. A flowchart child question asks only about its parent's branch. The keys arrive as a
     * file of compare_ids and are semi-joined here, before duplicate splitting, so a key outside the
     * branch can neither be a finding nor a duplicate. keptNone reports a key file that matched nothing,
     * which almost always means the two questions build their key differently.
     */
    static Map<String, Object> restrictSideToIdFile(Map<String, Object> ingestBySide, String fileSide, String idFileLocation) {
        Map ingest = (Map) ingestBySide?.get(fileSide)
        if (ingest?.dataDf == null) return [ingestBySide: ingestBySide, idCount: 0L, keptNone: false]
        Dataset dataDf = (Dataset) ingest.dataDf
        Dataset ids = dataDf.sparkSession().read().textFile(idFileLocation).toDF("compare_id")
                .filter("length(trim(compare_id)) > 0").distinct()
        long idCount = ids.count()
        Map copy = new LinkedHashMap(ingest)
        copy.dataDf = CompareDatasetSupport.keepCompareIds(dataDf, ids)
        copy.idDf = CompareDatasetSupport.keepCompareIds((Dataset) ingest.idDf, ids)
        Map<String, Object> out = new LinkedHashMap<String, Object>(ingestBySide)
        out.put(fileSide, copy)
        boolean keptNone = idCount > 0 && ((Dataset) copy.idDf).isEmpty()
        // OC139: with no exact match, do the keys match once case and outer whitespace are folded? Then the two questions
        // build their key differently (e.g. one folds case), which a one-source child must also hear about.
        boolean matchesWhenFolded = keptNone && !ids.select(lower(trim(col("compare_id"))).alias("folded"))
                .join(dataDf.select(lower(trim(col("compare_id"))).alias("folded")), "folded").isEmpty()
        return [ingestBySide: out, idCount: idCount, keptNone: keptNone, matchesWhenFolded: matchesWhenFolded]
    }

    /**
     * DAR-UI-048 (final review I5) / OC139. A two-source question's FILE_1 is the whole window, so "kept none of the
     * handed-down keys" always points at a key problem. A one-source question's FILE_1 holds just its failures, so
     * matching none of them is normally the correct all-pass answer; it warns only when the keys DO match once case and
     * outer whitespace are folded (branch "ABC", finding "abc"), which is the key problem, not an all-pass.
     */
    static String keyMismatchWarning(boolean singleSided, Map restricted, String compareScopeLabel) {
        if (restricted?.keptNone != true) return null
        if (singleSided && restricted?.matchesWhenFolded != true) return null
        return ("Compare scope '${compareScopeLabel}': none of the ${restricted.idCount} keys handed down from " +
                "the previous question matched a record on FILE_1. The two questions probably build their key " +
                "differently.").toString()
    }

    /** DAR-UI-048. Every distinct compare_id on one side, one per line and sorted (as QuestionKeyFiles.write): the records a question asked about. */
    static long writeSideIds(Map<String, Object> ingestBySide, String fileSide, String location) {
        Map ingest = (Map) ingestBySide?.get(fileSide)
        File target = new File(location)
        target.parentFile?.mkdirs()
        long written = 0
        target.withWriter("UTF-8") { Writer w ->
            if (ingest?.idDf != null) {
                Iterator<Row> it = ((Dataset) ingest.idDf).select("compare_id").distinct().orderBy("compare_id").toLocalIterator()
                while (it.hasNext()) {
                    Object v = it.next().get(0)
                    if (v != null && v.toString().trim()) { w.write(v.toString()); w.write("\n"); written++ }
                }
            }
        }
        return written
    }

    /**
     * DAR-BE-439. Each side whose duplicateKeyHandling is SUM:<fields> adds up its records under a repeated key
     * (CompareDatasetSupport.sumRepeatedKeys); its key frame is unchanged, as summing keeps every key. A field the side
     * does not hold sums nothing: one warning names it, and the side's repeated keys go on to the split as duplicates.
     */
    static Map<String, Object> sumRepeatedKeySides(Map<String, Object> ingestBySide, Map<String, Object> handlingBySide,
                                                   Map<String, String> sideRefBySide, List<String> warnings) {
        return (ingestBySide ?: [:]).collectEntries { String fileSide, Object raw ->
            List<String> fields = RepeatedKeyHandling.sumFields(handlingBySide?.get(fileSide))
            Dataset dataDf = (Dataset) ((Map) raw)?.dataDf
            if (!fields || dataDf == null) return [(fileSide): raw]
            Map<String, Object> summed = CompareDatasetSupport.sumRepeatedKeys(dataDf, fields)
            List<String> missing = (List<String>) summed.missingFields
            if (missing) {
                warnings.add("${sideRefBySide?.get(fileSide) ?: fileSide} has no field ${missing.join(', ')} to add up; its repeated keys are reported as duplicates.".toString())
                return [(fileSide): raw]
            }
            Map ingest = new LinkedHashMap((Map) raw)
            ingest.dataDf = summed.dataDf
            [(fileSide): ingest]
        } as Map<String, Object>
    }

    /** OC14: the row type of a side's record whose key repeats only on the other side, named for the record's own side. */
    static String pairedRowType(String fileSide) {
        return "DUPLICATE_IN_${fileSide}_PAIRED".toString()
    }

    /**
     * DAR-BE-063 / DAR-BE-165 / OC14. The union of every side's repeated keys leaves EVERY side's data and id frames, so
     * no repeated key is matched or reported missing. Each side's duplicate frame holds every one of its records under
     * such a key: its own repeats (row type from the caller) and its partner records, whose key repeats only on the
     * other side (row type pairedRowType, note naming that side by labelBySide, else its code). So per side,
     * input = kept + duplicate frame. With no key repeated anywhere, the input map itself.
     */
    static Map<String, Object> splitDuplicateKeys(Map<String, Object> ingestBySide, Map<String, String> labelBySide = [:]) {
        Map<String, Dataset> duplicateIdsBySide = [:]
        Map<String, Long> countBySide = [:]
        (ingestBySide ?: [:]).each { String fileSide, Object raw ->
            Dataset dataDf = (Dataset) ((Map) raw)?.dataDf
            if (dataDf == null) return
            Dataset ids = CompareDatasetSupport.duplicateCompareIds(dataDf).persist(StorageLevel.MEMORY_AND_DISK())
            long count = ids.count()
            if (count == 0L) {
                ids.unpersist()
                return
            }
            duplicateIdsBySide.put(fileSide, ids)
            countBySide.put(fileSide, count)
        }
        if (duplicateIdsBySide.isEmpty()) {
            return [ingestBySide: ingestBySide, duplicateDataBySide: [:], duplicateKeyCountBySide: [:], persistedFrames: []]
        }
        Dataset allDuplicateIds = duplicateIdsBySide.values().inject(null) { Dataset acc, Dataset ids ->
            CompareDatasetSupport.unionDatasets(acc, ids)
        }.distinct()
        Map<String, Dataset> duplicateDataBySide = [:]
        ingestBySide.each { String fileSide, Object raw ->
            Dataset dataDf = (Dataset) ((Map) raw)?.dataDf
            if (dataDf == null) return
            String otherSides = ingestBySide.keySet().findAll { it != fileSide }.collect { labelBySide?.get(it) ?: it }.join(", ")
            Column partnerType = lit(pairedRowType(fileSide))
            Column partnerNote = lit("Paired with a key repeated in ${otherSides}".toString())
            Dataset underRepeatedKeys = CompareDatasetSupport.keepCompareIds(dataDf, allDuplicateIds)
            Dataset ownIds = duplicateIdsBySide.get(fileSide)
            Dataset tagged
            if (ownIds == null) {
                tagged = underRepeatedKeys.withColumn(CompareDatasetSupport.DUPLICATE_ROW_TYPE_COLUMN, partnerType)
                        .withColumn(CompareDatasetSupport.DUPLICATE_ROW_NOTE_COLUMN, partnerNote)
            } else {
                Column partner = col("own_repeat").isNull()
                tagged = underRepeatedKeys.join(ownIds.withColumn("own_repeat", lit(true)), "compare_id", "left")
                        .withColumn(CompareDatasetSupport.DUPLICATE_ROW_TYPE_COLUMN, when(partner, partnerType))
                        .withColumn(CompareDatasetSupport.DUPLICATE_ROW_NOTE_COLUMN, when(partner, partnerNote))
                        .drop("own_repeat")
            }
            duplicateDataBySide.put(fileSide, tagged)
        }
        Map<String, Object> filtered = ingestBySide.collectEntries { String fileSide, Object raw ->
            Map ingest = new LinkedHashMap((Map) raw)
            ingest.dataDf = CompareDatasetSupport.excludeCompareIds((Dataset) ingest.dataDf, allDuplicateIds)
            ingest.idDf = CompareDatasetSupport.excludeCompareIds((Dataset) ingest.idDf, allDuplicateIds)
            [(fileSide): ingest]
        } as Map<String, Object>
        // Review I3: the persisted id frames go back to the caller, whose persistedSources the outermost
        // owner unpersists — a frame nobody returns stays cached for the JVM's life.
        return [ingestBySide: filtered, duplicateDataBySide: duplicateDataBySide, duplicateKeyCountBySide: countBySide,
                persistedFrames: new ArrayList<Dataset>(duplicateIdsBySide.values())]
    }

    // Defense in depth: mirrors the facade-level cross-side count guard (create#RuleSetRun /
    // save#RuleSetRun). A composed compare_id with N segments on one side can never join an
    // M-segment side, so every extraction path must fail loudly here rather than let Spark
    // silently mis-join or mis-compose the compare_id columns. Package-visible: RuleSetCompareSourceCompositeKeyTests.
    static void assertMatchingIdSpecCounts(List file1IdSpecs, List file2IdSpecs) {
        if (file1IdSpecs.size() != file2IdSpecs.size()) {
            throw new IllegalArgumentException("Compare scope sides must use the same number of primary-key fields; file1 has ${file1IdSpecs.size()}, file2 has ${file2IdSpecs.size()}")
        }
    }

    /** One id spec per key field, in sequenceNum order. Package-visible: RuleSetCompareSourceCompositeKeyTests. */
    static List<Map<String, Object>> buildCompareSourceIdSpecs(String compareScopeLabel, String fileSide, String fileType,
                                                                Map<String, Object> sourceConfig, List<String> processingWarnings) {
        List<Map> keyFields = ((List) sourceConfig.keyFields ?: []) as List<Map>
        if (!keyFields) {
            return [buildLegacyCompareSourceIdSpec(compareScopeLabel, fileSide, fileType, sourceConfig, processingWarnings)]
        }

        if (keyFields.size() > MAX_COMPOSITE_KEY_FIELDS) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' ${fileSide} defines ${keyFields.size()} key fields; the maximum is ${MAX_COMPOSITE_KEY_FIELDS}")
        }

        String recordRootExpression = (String) sourceConfig.recordRootExpression
        return keyFields
                .sort { (it.sequenceNum as Integer) }
                .collect { Map keyField ->
                    buildCompositeKeyFieldIdSpec(compareScopeLabel, fileSide, fileType,
                            ReconciliationServices.normalize(keyField.fieldExpression), recordRootExpression, processingWarnings)
                }
    }

    private static Map<String, Object> buildLegacyCompareSourceIdSpec(String compareScopeLabel, String fileSide, String fileType,
                                                                Map<String, Object> sourceConfig, List<String> processingWarnings) {
        String rawPrimaryIdExpression = ReconciliationServices.normalize(sourceConfig.primaryIdExpression)
        if (!rawPrimaryIdExpression) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' ${fileSide} is missing primaryIdExpression")
        }

        Map<String, Object> primarySplit = ReconciliationServices.splitIdExpression(rawPrimaryIdExpression)
        String inlineNormalizer = ReconciliationServices.resolveIdNormalizer((String) primarySplit.normalizer)
        String configuredNormalizer = ReconciliationServices.resolveIdNormalizer((String) sourceConfig.idValueNormalizer)
        String finalNormalizer = configuredNormalizer ?: inlineNormalizer
        if (configuredNormalizer && inlineNormalizer && configuredNormalizer != inlineNormalizer) {
            processingWarnings.add("Compare scope '${compareScopeLabel}' ${fileSide} normalizer ${configuredNormalizer} overrides inline normalizer ${inlineNormalizer}")
        }

        String baseExpression = ReconciliationServices.normalize(primarySplit.idExpr)
        if ("JSON".equals(fileType)) {
            baseExpression = combineJsonRootAndPrimaryExpression((String) sourceConfig.recordRootExpression, baseExpression)
        } else if ("CSV".equals(fileType) && ReconciliationServices.normalize(sourceConfig.recordRootExpression)) {
            processingWarnings.add("Compare scope '${compareScopeLabel}' ${fileSide} ignores recordRootExpression for CSV input")
        }

        if (!baseExpression) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' ${fileSide} resolved an empty primary ID expression")
        }

        String expressionWithNormalizer = finalNormalizer ? "${baseExpression}|${finalNormalizer}" : baseExpression
        return ReconciliationServices.parseIdSpec(expressionWithNormalizer, "CSV".equals(fileType))
    }

    private static Map<String, Object> buildCompositeKeyFieldIdSpec(String compareScopeLabel, String fileSide, String fileType,
                                                                String rawExpression, String recordRootExpression,
                                                                List<String> processingWarnings) {
        if (!rawExpression) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' ${fileSide} has a composite key field with an empty expression")
        }

        Map<String, Object> split = ReconciliationServices.splitIdExpression(rawExpression)
        String normalizer = ReconciliationServices.resolveIdNormalizer((String) split.normalizer)
        String baseExpression = ReconciliationServices.normalize(split.idExpr)
        if ("JSON".equals(fileType)) {
            baseExpression = combineJsonRootAndPrimaryExpression(recordRootExpression, baseExpression)
        } else if ("CSV".equals(fileType) && ReconciliationServices.normalize(recordRootExpression)) {
            processingWarnings.add("Compare scope '${compareScopeLabel}' ${fileSide} ignores recordRootExpression for CSV input")
        }

        if (!baseExpression) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' ${fileSide} resolved an empty composite key field expression")
        }

        String expressionWithNormalizer = normalizer ? "${baseExpression}|${normalizer}" : baseExpression
        return ReconciliationServices.parseIdSpec(expressionWithNormalizer, "CSV".equals(fileType))
    }

    static String combineJsonRootAndPrimaryExpression(String recordRootExpression, String primaryIdExpression) {
        String normalizedPrimary = normalizeJsonPrimaryExpression(primaryIdExpression)
        String normalizedRoot = normalizeJsonRecordRootExpression(recordRootExpression)
        if (!normalizedRoot) {
            return primaryIdExpression
        }
        if (!normalizedPrimary) {
            return normalizedRoot
        }

        String rootRelative = normalizedRoot.replaceFirst(/^\$\./, "").replaceFirst(/^\$/, "")
        if (rootRelative && (normalizedPrimary == rootRelative ||
                normalizedPrimary.startsWith(rootRelative + ".") ||
                normalizedPrimary.startsWith(rootRelative + "[*]"))) {
            return normalizedPrimary.startsWith("[") ? '$' + normalizedPrimary : '$.' + normalizedPrimary
        }

        return normalizedRoot.endsWith(".") ? normalizedRoot + normalizedPrimary : normalizedRoot + "." + normalizedPrimary
    }

    private static String normalizeJsonRecordRootExpression(String expression) {
        String raw = ReconciliationServices.normalize(expression)
        if (!raw) return null

        String normalized = raw.replaceAll(/\[(\d+)\]/, "[*]").replace(".[*]", "[*]")
        if (!normalized.endsWith("]")) normalized = normalized + "[*]"
        if (normalized.startsWith('$')) return normalized
        if (normalized.startsWith('[')) return '$' + normalized
        if (normalized.startsWith('.')) return '$' + normalized
        return '$.' + normalized
    }

    private static String normalizeJsonPrimaryExpression(String expression) {
        String raw = ReconciliationServices.normalize(expression)
        if (!raw) return null

        String normalized = raw.replaceAll(/\[(\d+)\]/, "[*]").replace(".[*]", "[*]")
        normalized = normalized.replaceFirst(/^\$\[\*\]\.?/, "")
        normalized = normalized.replaceFirst(/^\$\./, "")
        normalized = normalized.replaceFirst(/^\$/, "")
        if (normalized.startsWith(".")) normalized = normalized.substring(1)
        return normalized
    }

    private static void validateSupportedFileType(String compareScopeLabel, String fileSide, String fileType) {
        if (!(fileType in SUPPORTED_FILE_TYPES)) {
            throw new IllegalArgumentException("Compare scope '${compareScopeLabel}' ${fileSide} resolved unsupported file type ${fileType}. Supported values: CSV, JSON")
        }
    }

    private static String detectFileTypeFromName(String fileName) {
        String lower = fileName?.toLowerCase()
        if (lower?.endsWith(".csv")) return "CSV"
        if (lower?.endsWith(".json")) return "JSON"
        return null
    }

    private static String safeNameFromLocation(String location, String fallback) {
        String loc = ReconciliationServices.normalize(location) ?: ""
        List parts = loc.tokenize("/\\")
        return parts ? parts[-1] : (fallback ?: "file")
    }
}
