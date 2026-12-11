package darpan.audit

import darpan.facade.common.TenantScopedFinder
import darpan.facade.reconciliation.RunConclusionStep
import darpan.facade.reconciliation.RunVerificationSupport
import darpan.reconciliation.conclusion.ConclusionKeySupport
import darpan.reconciliation.conclusion.ExcludedRecordsSidecar
import darpan.reconciliation.conclusion.JsonRecordStream
import groovy.json.JsonOutput
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.readField

/**
 * DAR-BE-119. An open finding older than the run's read is read again BY KEY and appended to each side's extract and
 * sidecar before the compare, so it closes or is concluded again from today's facts. DAR-BE-156: each side reads only
 * the keys it does not already hold, within the check's own window (what a full read would see, restricted to the keys),
 * oldest finding first, every key in batches of MAX_KEYS; a re-check that cannot finish is reported on both sides' reads
 * (recheckFailure), so the check is partial and says why, never a log line under a check that reads "ran".
 */
class AuditRecheckSupport {

    private static final Logger logger = LoggerFactory.getLogger(AuditRecheckSupport.class)

    /** At most this many keys one read by key asks for; a re-check reads every missing key, this many at a time. */
    static final int MAX_KEYS = 1000

    /**
     * sides: [[source, result, readRecent]] for FILE_1 and FILE_2 (readRecent, DAR-BE-320: see readsRecent). readByKey(source,
     * keys) runs the side's extractor by key. onStart is called once, before anything is read, when there are older findings
     * to re-check (the run's RECHECK step opens there).
     * DAR-BE-427: heldKeys, the keys the automation's last complete run held (HeldKeyCarry), are read again on ANY automation,
     * not only an audit check's, each side by readHeldByKey(source, keys): by key, outside the run's window, live. They are
     * read only once the open findings' read finished, so a failure of either leaves the carry as it was.
     * Answers what it read ([keys: side -> count, records: side -> count, failure, heldKeys]), or null when there was nothing
     * to re-check.
     */
    static Map appendOpenFindings(def ec, def automation, List<Map> checks, Map window, List<Map> sides, Closure readByKey,
                                  Closure onStart = null, Closure readChanged = null, List<String> heldKeys = null,
                                  Closure readHeldByKey = null) {
        List<String> held = readHeldByKey == null ? [] : (heldKeys ?: []).collect { normalize(it) }.findAll { it }.unique()
        boolean audit = checks && window?.auditRecentReadStartDate != null && window?.auditPeriod
        if (!audit && !held) return null
        List<Map> live = sides.findAll { it.source != null }
        if (!live || live.any { !it.result?.fileLocation }) return null
        audit = audit && live.any { readsRecent(ec, it) }
        if (!audit && !held) return null
        String tenantId = normalize(readField(automation, "companyUserGroupId"))
        List<String> ordered = audit ? oldestFirstKeys(openFindings(ec, tenantId, checks*.checkId, window.auditPeriod as String)) : []
        Set<String> open = ordered as Set<String>
        List<String> heldOnly = held.findAll { !open.contains(it) }
        // DAR-BE-356: with readChanged, the recent-only sides' records that changed since the recent read started are
        // asked too, so there is something to do even with no open finding.
        Closure changedReader = audit ? readChanged : null
        if (!open && !heldOnly && changedReader == null) return null
        onStart?.call()
        String scopeId = normalize(readField(automation, "compareScopeId"))
        List<Map> plan
        try {
            plan = live.collect { Map side ->
                String fileSide = normalize(readField(side.source, "fileSide"))
                [side: side, fileSide: fileSide, keyField: firstKeyField(ec, scopeId, fileSide),
                 file: RunVerificationSupport.resolveLocationFile(ec, side.result.fileLocation as String),
                 recentOnly: readsRecent(ec, side)]
            }
        } catch (Exception e) {
            String reason = "Older findings were not re-checked: ${e.message}".toString()
            ((Map) live[0].result).recheckFailure = reason
            logger.warn("Audit re-check (${window.auditPeriod}) failed: ${e.message}")
            return [keys: [:], records: [:], failure: reason]
        }
        Map changed = changedReader == null ? [keys: []] : readChangedFiles(plan, { Map side ->
            Map out = (Map) changedReader.call(side.source)
            out == null ? null : RunVerificationSupport.resolveLocationFile(ec, normalize(out.fileLocation))
        })
        Set<String> heldSet = heldOnly as Set<String>
        List<String> changedKeys = changed.failure ? [] : ((List<String>) changed.keys).findAll { !open.contains(it) && !heldSet.contains(it) }
        // Nothing to read by key: no side is asked, so a side with no plain key never fails a check that had nothing to do.
        Map outcome = !(ordered || changedKeys) ? [keys: [:], records: [:], millis: 0L] :
                readAndAppend(plan, ordered + changedKeys) { Map side, List<String> keys ->
                    Map out = (Map) readByKey.call(side.source, keys)
                    RunVerificationSupport.resolveLocationFile(ec, normalize(out?.fileLocation))
                }
        // DAR-BE-427: the held keys, by key outside the window, once the open findings' read finished
        if (heldOnly && !outcome.failure) {
            outcome = mergeOutcomes(outcome, readAndAppend(plan, heldOnly, { Map side, List<String> keys ->
                Map out = (Map) readHeldByKey.call(side.source, keys)
                RunVerificationSupport.resolveLocationFile(ec, normalize(out?.fileLocation))
            }, "Held keys were not read again"))
        }
        outcome.heldKeys = heldOnly.size()
        // DAR-BE-356: a side's changed records join its extract only once every read by key finished, as readAndAppend's
        // own records do, so an older order is never judged with one side only.
        if (!outcome.failure && !changed.failure) appendChangedFiles(plan, (Map<String, Integer>) outcome.records)
        outcome.changedKeys = changedKeys.size()
        if (changed.failure && !outcome.failure) outcome.failure = changed.failure
        if (outcome.failure) logger.warn("Audit re-check (${window?.auditPeriod}) failed after ${outcome.keys}: ${outcome.failure}")
        else logger.info("Audit re-check (${window?.auditPeriod}): ${open.size()} open finding key(s), ${heldOnly.size()} held key(s), ${changedKeys.size()} changed " +
                "record key(s); read again by key ${outcome.keys}, records added ${outcome.records}, in ${outcome.millis} ms")
        return outcome
    }

    /**
     * DAR-BE-320. Whether a side was read from the recent start: an OMS source (AuditRecentReadSupport.readsRecentOnly), or
     * one the run read so because its changed read answered (readRecent, AuditRecentReadSupport.readByChangeFirst).
     */
    static boolean readsRecent(def ec, Map side) {
        return side?.readRecent == true || AuditRecentReadSupport.sourceReadsRecentOnly(ec, side?.source)
    }

    /**
     * DAR-BE-356. For each recent-only side of `plan`, readChanged(side) answers the file of the window's records that
     * changed since its recent read started (null, or a refusal (CHANGED_READ_REFUSED): the side's extractor cannot say). The keys of those its extract lacks are
     * answered, so every other side reads them by key as it reads an open finding's: an older order a recent read never held
     * is compared on both sides, never as missing from the side read by date. The side keeps the file (changedFile) and
     * counts those keys as held (held), so readAndAppend does not ask it for them again. Nothing is appended here. A side
     * that fails sets recheckFailure (the check is partial, and says why).
     */
    static Map readChangedFiles(List<Map> plan, Closure readChanged) {
        LinkedHashSet<String> keys = new LinkedHashSet<String>()
        for (Map p : plan) {
            if (!p.recentOnly || !p.keyField || p.file == null) continue
            try {
                File f = (File) readChanged.call(p.side)
                if (f == null) continue
                LinkedHashSet<String> fileKeys = new LinkedHashSet<String>()
                JsonRecordStream.forEachRecord(f, "records") { Map r -> String v = normalize(r.get(p.keyField)); if (v) fileKeys.add(v) }
                Set<String> lacking = missingKeys((File) p.file, (String) p.keyField, fileKeys)
                p.changedFile = f
                p.held = lacking
                keys.addAll(fileKeys.findAll { lacking.contains(it) })
            } catch (Exception e) {
                // DAR-BE-308 T4: an extractor that refuses a read by change cannot say what changed, as one that never
                // declared changedSince: the side is left as it is, and the check is not partial for it.
                if (AuditRecentReadSupport.refused(e)) continue
                String reason = "Records changed since the last read were not re-read: ${e.message}".toString()
                ((Map) ((Map) p.side).result).recheckFailure = reason
                return [keys: [], failure: reason]
            }
        }
        return [keys: keys as List<String>]
    }

    /** DAR-BE-356. Appends each side's changed records (readChangedFiles) its extract lacks, counted on its result and in records. */
    static void appendChangedFiles(List<Map> plan, Map<String, Integer> records) {
        plan.findAll { it.changedFile != null }.each { Map p ->
            Set<String> held = (Set<String>) (p.held ?: [] as Set<String>)
            Set<String> already = new HashSet<String>()
            JsonRecordStream.forEachRecord((File) p.changedFile, "records") { Map r ->
                String v = normalize(r.get(p.keyField)); if (v && !held.contains(v)) already.add(v)
            }
            int added = append((File) p.file, (File) p.changedFile, (String) p.keyField, already)
            Map result = (Map) ((Map) p.side).result
            result.recordCount = ((result.recordCount ?: 0) as int) + added
            records.put((String) p.fileSide, (records.get(p.fileSide) ?: 0) + added)
        }
    }

    /**
     * plan: one [side: [source, result], fileSide, keyField, file] per side. Each side is asked only for the keys of `ordered`
     * its extract lacks (readSide(side, keys) answers the file it wrote), MAX_KEYS at a time; only when every read finished
     * is anything appended, so a failed side never leaves the other's records to be judged alone. A failure is set on the
     * failing side's result as recheckFailure and answered as failure.
     */
    static Map readAndAppend(List<Map> plan, List<String> ordered, Closure readSide, String failureNote = "Older findings were not re-checked") {
        Set<String> open = ordered as Set<String>
        Map<String, Integer> keysRead = [:], recordsAdded = [:]
        long started = System.currentTimeMillis()
        Map failing = plan[0]
        try {
            plan.each { Map p ->
                failing = p
                if (!p.keyField || p.file == null) throw new IllegalStateException("its ${p.fileSide} key cannot be read")
                // A side that already holds a key has today's record for it: only the keys it lacks are asked of it.
                // DAR-BE-356: keys the side holds in its changed records (held) are not asked of it either.
                Set<String> lacking = missingKeys((File) p.file, (String) p.keyField, open) - ((Set<String>) (p.held ?: [] as Set<String>))
                p.read = batches(ordered, lacking).collect { List<String> keys ->
                    File f = (File) readSide.call(p.side, keys)
                    if (f == null) throw new IllegalStateException("the ${p.fileSide} read by key wrote no file")
                    keysRead.put((String) p.fileSide, (keysRead.get(p.fileSide) ?: 0) + keys.size())
                    f
                }
            }
            plan.each { Map p ->
                Map result = (Map) ((Map) p.side).result
                ((List<File>) p.read).each { File f ->
                    int added = append((File) p.file, f, (String) p.keyField, [] as Set<String>)
                    result.recordCount = ((result.recordCount ?: 0) as int) + added
                    recordsAdded.put((String) p.fileSide, (recordsAdded.get(p.fileSide) ?: 0) + added)
                }
            }
            return [keys: keysRead, records: recordsAdded, millis: System.currentTimeMillis() - started]
        } catch (Exception e) {
            String reason = "${failureNote}: ${e.message}".toString()
            ((Map) ((Map) failing.side).result).recheckFailure = reason
            return [keys: keysRead, records: recordsAdded, millis: System.currentTimeMillis() - started, failure: reason]
        }
    }

    /** DAR-BE-427. Two reads' outcomes as one: keys and records summed per side, millis summed, the first failure kept. */
    static Map mergeOutcomes(Map a, Map b) {
        Closure<Map> sum = { Map x, Map y ->
            Map<String, Integer> out = new LinkedHashMap<>((Map<String, Integer>) (x ?: [:]))
            ((Map<String, Integer>) (y ?: [:])).each { String k, Integer v -> out.put(k, (out.get(k) ?: 0) + (v ?: 0)) }
            out
        }
        Map merged = [keys: sum((Map) a?.keys, (Map) b?.keys), records: sum((Map) a?.records, (Map) b?.records),
                      millis: ((a?.millis ?: 0L) as long) + ((b?.millis ?: 0L) as long)]
        Object failure = a?.failure ?: b?.failure
        if (failure) merged.failure = failure
        return merged
    }

    /**
     * DAR-BE-156. The RECHECK step's metrics: the systems read again (root codes, as the run page names them), the keys
     * asked of each side and the records each added; recordCount is the records added in all.
     */
    static Map stepMetrics(Map outcome, Map<String, String> systemBySide) {
        Map<String, Integer> keys = (Map<String, Integer>) (outcome?.keys ?: [:])
        Map<String, Integer> records = (Map<String, Integer>) (outcome?.records ?: [:])
        List<String> systems = keys.findAll { side, n -> n > 0 }.collect { side, n -> systemBySide[side] }.findAll { it }.unique()
        Map metrics = [recordCount: (records.values().sum() ?: 0) as Integer,
                       metricsJson: JsonOutput.toJson([recheckedSystems: systems, keys: keys, records: records, millis: outcome?.millis])]
        if (outcome?.failure) metrics.errorMessage = outcome.failure
        return metrics
    }

    /** DAR-BE-156. The findings' first keys, oldest firstFoundDate first (then by key), each once. */
    static List<String> oldestFirstKeys(List<Map> findings) {
        return (findings ?: []).sort(false) { Map a, Map b ->
            (a.firstFoundDate as java.util.Date) <=> (b.firstFoundDate as java.util.Date) ?: (a.recordKey as String) <=> (b.recordKey as String)
        }.collect { ConclusionKeySupport.firstField(it.recordKey as String) }.findAll { it }.unique()
    }

    /** DAR-BE-156. Of `ordered`, the keys `missing` names, in order, MAX_KEYS a batch: every one is read, none dropped. */
    static List<List<String>> batches(List<String> ordered, Set<String> missing) {
        return (ordered ?: []).findAll { missing.contains(it) }.collate(MAX_KEYS)
    }

    /** The first field of each compare key (FIRST_FIELD keyScope's own split). */
    static Set<String> firstKeys(Collection<String> recordKeys) {
        return (recordKeys ?: []).collect { ConclusionKeySupport.firstField(it) }.findAll { it } as Set<String>
    }

    /** Of `wanted`, the keys no record of `extract` holds in keyField. Streams the file. */
    static Set<String> missingKeys(File extract, String keyField, Set<String> wanted) {
        Set<String> present = new HashSet<>()
        JsonRecordStream.forEachRecord(extract, "records") { Map r ->
            String v = normalize(r.get(keyField))
            if (v && wanted.contains(v)) present.add(v)
        }
        ExcludedRecordsSidecar.forEachRecord(extract) { Map r ->
            String v = normalize(r.get(keyField))
            if (v && wanted.contains(v)) present.add(v)
        }
        return (wanted - present) as Set<String>
    }

    /**
     * Appends byKey's records to extract (its other fields kept) and byKey's sidecar to extract's, leaving out the keys
     * extract already holds (`already`: read on this side by the recent read, asked again only for the other side).
     */
    static int append(File extract, File byKey, String keyField, Set<String> already) {
        File merged = new File(extract.parentFile, "${extract.name}.recheck")
        int added = 0
        merged.withWriter("UTF-8") { Writer w ->
            w.write("{\"records\":[")
            boolean first = true
            Closure write = { Map r -> if (!first) w.write(","); w.write(JsonOutput.toJson(r)); first = false }
            Map head = JsonRecordStream.forEachRecord(extract, "records", write)
            JsonRecordStream.forEachRecord(byKey, "records") { Map r ->
                if (already.contains(normalize(r.get(keyField)))) return
                write(r); added++
            }
            w.write("]")
            // Every other top-level field is kept, a truncated flag too: appending records never makes a cut read whole.
            head.findAll { k, v -> k != "records" }.each { k, v -> w.write(",${JsonOutput.toJson(k)}:${JsonOutput.toJson(v)}") }
            w.write("}")
        }
        if (!merged.renameTo(extract)) { extract.delete(); merged.renameTo(extract) }
        mergeSidecars(extract, byKey, keyField, already)
        return added
    }

    private static void mergeSidecars(File extract, File byKey, String keyField, Set<String> already) {
        Map collector = ExcludedRecordsSidecar.newCollector()
        int fromByKey = 0
        Closure keep = { Map r ->
            List<String> by = (r.remove("_excludedBy")?.toString() ?: ":").split(":", 2) as List<String>
            ExcludedRecordsSidecar.collect(collector, r, [sequenceNum: by[0], fieldExpression: by.size() > 1 ? by[1] : null])
        }
        ExcludedRecordsSidecar.forEachRecord(byKey) { Map r ->
            if (already.contains(normalize(r.get(keyField)))) return
            keep(r); fromByKey++
        }
        if (fromByKey == 0) { ExcludedRecordsSidecar.discard(collector); return }
        ExcludedRecordsSidecar.forEachRecord(extract, keep)
        ExcludedRecordsSidecar.write(new File(extract.parentFile, ExcludedRecordsSidecar.fileNameFor(extract.name)), collector, extract.name)
    }

    private static List<Map> openFindings(def ec, String tenantId, List checkIds, String period) {
        return TenantScopedFinder.findTenantScoped(ec, "darpan.audit.AuditFinding")
                .condition("companyUserGroupId", tenantId).condition("checkId", EntityCondition.IN, checkIds)
                .condition("period", period).condition("stateEnumId", "AUDFS_OPEN")
                .selectFields(["recordKey", "firstFoundDate"]).useCache(false).list()
                .collect { [recordKey: it.recordKey as String, firstFoundDate: it.firstFoundDate] }
    }

    /** The side's first compare key field as a record field, as the compare keys it. */
    static String firstKeyField(def ec, String compareScopeId, String fileSide) {
        Map key = RunConclusionStep.keySpecFor(ec, compareScopeId, fileSide)
        if (!key.keyReliable || key.idNormalizer) return null
        return ConclusionKeySupport.plainField(((List<String>) key.keyFields)[0])
    }
}
