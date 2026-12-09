package darpan.reconciliation.automation

import darpan.audit.AuditRecheckSupport
import darpan.common.DarpanEntityConstants
import darpan.facade.common.TenantScopedFinder
import darpan.facade.common.DataManagerSupport
import darpan.facade.reconciliation.RunVerificationSupport
import darpan.ops.ErrorChatSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import darpan.facade.reconciliation.RunObservability
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-427. A cause that carries (RuleSetConclusionRule.carryNextRun Y, outcome EXPECTED) holds its rows' keys for the
 * automation's next run. Aditi 2026-12-09: the held rows show as expected (not hidden, not a finding); the fulfillment
 * sync buffer and the "in flight" graces carry alike; a held key is always read again live; a key held ALERT_AT runs in a
 * row is a line to Darpan's alerts room only.
 *
 * Stored only beside the run's result (`<result>.held.json`): no entity, no ledger row, no pending state (DAR-BE-206).
 * The next run reads its automation's latest COMPLETE run's sidecar, reads those keys again by key on both sides
 * (AuditRecheckSupport's read, outside the run's window), and judges them with that day's facts. A key leaves only when a
 * complete run examined it and did not hold it again ("nothing left unchecked", Aditi 2026-12-02).
 */
class HeldKeyCarry {

    private static final Logger logger = LoggerFactory.getLogger(HeldKeyCarry)

    static final String SUFFIX = ".held.json"
    /** Held this many runs in a row: the grace is not ending, so Darpan's alerts room hears of it (once). */
    static final int ALERT_AT = 3
    /** The latest complete runs looked at for a sidecar (a verify between them keeps none). */
    static final int PRIOR_RUNS_LOOKED_AT = 10
    /** Keys named in one alerts line; the rest are counted. */
    static final int ALERT_KEYS_NAMED = 20

    private static final String WHY = "DAR-BE-427: a run reads its automation's last complete run's held keys, its tenant named explicitly"

    /** The held sidecar of a run's result file. */
    static File sidecarFor(File result) {
        return result == null ? null : new File(result.parentFile, result.name + SUFFIX)
    }

    /** The held keys ([key, code, times]) a sidecar names, or null when there is none (a run that kept no carry). */
    static List<Map> read(File sidecar) {
        if (sidecar == null || !sidecar.isFile()) return null
        Object parsed = new JsonSlurper().parse(sidecar, "UTF-8")
        List entries = parsed instanceof Map && ((Map) parsed).get("held") instanceof List ? (List) ((Map) parsed).get("held") : []
        return entries.findAll { it instanceof Map && normalize(((Map) it).key) }.collect { Map e ->
            [key: normalize(e.key), code: normalize(e.code), times: ((e.times ?: 1) as Integer)] as Map
        }
    }

    static void write(File sidecar, List<Map> held) {
        sidecar.parentFile?.mkdirs()
        sidecar.setText(JsonOutput.toJson([held: held ?: []]), "UTF-8")
    }

    /**
     * Pure. The carry after this run: every key held now (its run count one more than before, or 1), then every earlier key
     * this run did not judge: one no side held (not examined), or all of them when the held keys' read failed (readFailed: a
     * partial run keeps the carry, counts unchanged). An earlier key examined and not held again leaves. alerts: the keys
     * this run brought to ALERT_AT. Answers [held, alerts], earlier keys first.
     */
    static Map next(List<Map> prior, List<Map> heldNow, Set<String> examined, boolean readFailed) {
        Map<String, Map> now = new LinkedHashMap<>()
        (heldNow ?: []).each { Map h -> String k = normalize(h.key); if (k) now.putIfAbsent(k, h) }
        Map<String, Map> out = new LinkedHashMap<>()
        (prior ?: []).each { Map p ->
            String k = normalize(p.key)
            if (!k || out.containsKey(k)) return
            int times = ((p.times ?: 1) as int)
            if (now.containsKey(k)) out.put(k, [key: k, code: normalize(now.get(k).code), times: times + 1])
            else if (readFailed || !(examined ?: [] as Set).contains(k)) out.put(k, [key: k, code: normalize(p.code), times: times])
        }
        now.each { String k, Map h -> if (!out.containsKey(k)) out.put(k, [key: k, code: normalize(h.code), times: 1]) }
        List<Map> alerts = out.values().findAll { now.containsKey(it.key as String) && (it.times as int) == ALERT_AT } as List<Map>
        return [held: new ArrayList<Map>(out.values()), alerts: alerts]
    }

    /** Of keys, those either side's extract holds ([file, keyField] per side): what this run's compare looked at. */
    static Set<String> examined(List<Map> sides, Collection<String> keys) {
        Set<String> wanted = (keys ?: []).collect { normalize(it) }.findAll { it } as Set<String>
        Set<String> seen = new LinkedHashSet<>()
        if (!wanted) return seen
        (sides ?: []).each { Map s ->
            if (!s?.keyField || !(s.file instanceof File) || !((File) s.file).isFile()) return
            seen.addAll(wanted - AuditRecheckSupport.missingKeys((File) s.file, (String) s.keyField, wanted))
        }
        return seen
    }

    /**
     * The extract parameters of a held key's read: by key, outside the run's window (the next day's window may not reach the
     * order, and a key never found is never judged). A read by key is never served from a kept copy (KeptCopySupport.BY_KEYS).
     */
    static Map byKeyParams(Map windowParams, List<String> keys, String location) {
        return new LinkedHashMap<String, Object>(windowParams ?: [:]) +
                [lookupKeys: keys, lookupWithinWindow: false, sideOutputLocation: location] as Map<String, Object>
    }

    /** One line to Darpan's alerts room naming every key this run held ALERT_AT runs in a row; nothing to say posts nothing. */
    static boolean alert(def ec, String tenantId, String automationId, List<Map> alerts) {
        if (!alerts) return false
        List<String> named = alerts.take(ALERT_KEYS_NAMED).collect { "${it.key} (${it.code})".toString() }
        String more = alerts.size() > ALERT_KEYS_NAMED ? " and ${alerts.size() - ALERT_KEYS_NAMED} more".toString() : ""
        String text = "Held ${ALERT_AT} runs in a row: ${tenantId} automation ${automationId}, ${alerts.size()} key(s) still inside " +
                "their grace: ${named.join(', ')}${more}. A grace that does not end means its clock is not doing its job (DAR-BE-427)."
        return ErrorChatSupport.postAlertText(ec, text.toString())
    }

    /**
     * A complete run's carry, written beside its result (resultPath, as the run records it): what it held now, and every key
     * of the last carry it did not judge (next). A key brought to ALERT_AT is one line to Darpan's alerts room. sides:
     * [source, result] per side, their extracts as compared (held keys appended). Answers next's [held, alerts].
     */
    static Map record(def ec, def automation, List<Map> prior, List<Map> heldNow, List<Map> sides, boolean readFailed, String resultPath) {
        File result = normalize(resultPath) ? DataManagerSupport.resolveDataManagerFile(ec, resultPath, false) : null
        if (result == null) throw new IllegalStateException("the run's result ${resultPath} is not in the data manager")
        String scopeId = normalize(automation?.get("compareScopeId"))
        List<Map> files = (sides ?: []).findAll { it.source != null && normalize(((Map) it.result)?.fileLocation) }.collect { Map side ->
            [file    : RunVerificationSupport.resolveLocationFile(ec, normalize(((Map) side.result).fileLocation)),
             keyField: AuditRecheckSupport.firstKeyField(ec, scopeId, normalize(side.source.get("fileSide")))]
        }
        Map out = next(prior, heldNow, examined(files, (prior ?: [])*.key as List<String>), readFailed)
        write(sidecarFor(result), (List<Map>) out.held)
        if (out.held || prior) {
            logger.info("Held keys for automation {}: {} held ({} before), {} at {} runs", automation?.get("automationId"),
                    ((List) out.held).size(), (prior ?: []).size(), ((List) out.alerts).size(), ALERT_AT)
        }
        alert(ec, normalize(automation?.get("companyUserGroupId")), normalize(automation?.get("automationId")), (List<Map>) out.alerts)
        return out
    }

    /**
     * The held keys of the automation's latest complete run that kept a carry, its own tenant named explicitly (a scheduled
     * run has no active tenant to scope by): never another tenant's run, a failed run, or this run; a PARTIAL run counts
     * (DAR-BE-415). [] when there is none.
     */
    static List<Map> priorHeld(def ec, def automation, Object executionId) {
        String tenantId = normalize(automation?.get("companyUserGroupId"))
        String automationId = normalize(automation?.get("automationId"))
        if (!tenantId || !automationId) return []
        def find = TenantScopedFinder.findGlobalUnscoped(ec, DarpanEntityConstants.RECONCILIATION_AUTOMATION_EXECUTION, WHY)
                .condition("companyUserGroupId", tenantId).condition("automationId", automationId)
                // DAR-BE-415 (Aditi 2026-12-09): a PARTIAL run's carry is read too: it kept every key it could not judge
                // (readFailed) and added the keys it held, so skipping it would leave those never read again
                .condition("statusEnumId", EntityCondition.ComparisonOperator.IN, RunObservability.FINISHED_STATUSES as List)
        if (normalize(executionId)) find = find.condition("automationExecutionId", EntityCondition.ComparisonOperator.NOT_EQUAL, normalize(executionId))
        List rows = find.selectFields(["automationExecutionId", "resultDataManagerPath", "createdDate"])
                .orderBy(["-createdDate", "-automationExecutionId"]).limit(PRIOR_RUNS_LOOKED_AT).useCache(false).list()
        for (def row : rows) {
            String path = normalize(row.resultDataManagerPath)
            File result = path ? DataManagerSupport.resolveDataManagerFile(ec, path, false) : null
            try {
                List<Map> held = read(sidecarFor(result))
                if (held != null) return held
            } catch (Exception e) {
                // an unreadable sidecar is a run whose carry is lost: said, and the next older one is read
                logger.warn("Held keys of run {} unreadable: {}", row.automationExecutionId, e.message)
            }
        }
        return []
    }
}
