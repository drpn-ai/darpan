package darpan.reconciliation.conclusion

import darpan.common.ThreadExecutionContexts
import darpan.config.DarpanSettings
import darpan.facade.common.FacadeSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import darpan.idindex.IdIndexSearch
import darpan.idindex.IdIndexer
import darpan.idindex.IdNormalizer
import org.moqui.entity.EntityCondition

/**
 * DAR-OPS-034 (A6). The KnownCause facts a conclude pass inserts beside its rows: for each row key, the records the ID index
 * links it to (Shopify 19066945929310 -> HotWax 166712: the records that hold the value), and the open audit findings of
 * those records that carry a cause. One batched index read and one batched findings read per pass, both the active tenant's
 * (the filter and an explicit companyUserGroupId condition name the same tenant); nothing is read from a client system.
 *
 * Off unless conclusions.borrow.enabled is on and the tenant is in conclusions.borrow.tenants: each tenant's catch-all
 * causes are marked GENERIC first (ConclusionCatalogSupport.setKind), or borrowing would only rename Unexplained.
 *
 * The findings of the run's own audit checks are left out: a row would otherwise borrow back the cause its own finding took
 * from it the day before, and keep it after the record it came from was fixed.
 */
class KnownCauseReader {

    static final String ENABLED = "conclusions.borrow.enabled"
    static final String TENANTS = "conclusions.borrow.tenants"
    static final String FINDING = "darpan.audit.AuditFinding"
    static final String OPEN = "AUDFS_OPEN"
    /** Values per IN condition. */
    static final int BATCH = 500

    /** Whether this tenant's passes insert KnownCause facts. */
    static boolean enabledFor(String tenantId) {
        if (!tenantId || !DarpanSettings.booleanValue(ENABLED)) return false
        String listed = DarpanSettings.stringValue(TENANTS)
        return (listed ?: "").split(",")*.trim().contains(tenantId)
    }

    /** The run's own pass (RunConclusionStep): its ec, its tenant and the compare scope it concludes. */
    static Map<String, List<Map>> forRun(def ec, String tenantId, Collection<String> rowKeys, String compareScopeId) {
        if (!rowKeys || !enabledFor(tenantId)) return [:]
        return read(ec, tenantId, rowKeys, compareScopeId)
    }

    /** RunConclusionSupport.concludeEach's default (the change backtest): the thread's ec and its active tenant. */
    static Map<String, List<Map>> forActiveTenant(Collection<String> rowKeys, String compareScopeId) {
        if (!rowKeys) return [:]
        return ThreadExecutionContexts.withThreadExecutionContext { def ec ->
            ec == null ? [:] : forRun(ec, TenantAccessSupport.currentActiveTenantUserGroupId(ec), rowKeys, compareScopeId)
        } as Map<String, List<Map>>
    }

    /**
     * rowKey -> its KnownCause facts (ConclusionTreeSupport.knownCause), newest finding ranked highest. Only the active
     * tenant's rows are read: a tenant that is not the active one reads nothing. compareScopeId: the run's scope, whose audit
     * checks' findings are left out.
     */
    static Map<String, List<Map>> read(def ec, String tenantId, Collection<String> rowKeys, String compareScopeId) {
        if (!tenantId || !rowKeys || tenantId != TenantAccessSupport.currentActiveTenantUserGroupId(ec)) return [:]
        // A row is its own record too; a compound key (order + line) also links through its first field, the order.
        Map<String, Set<String>> ownKeys = rowKeys.collectEntries { String key ->
            [(key): ([key, ConclusionKeySupport.firstField(key)].findAll { it } as Set<String>)]
        } as Map<String, Set<String>>
        Map<String, Set<String>> recordsByValue = linkedRecords(ec, tenantId,
                ownKeys.values().flatten().collect { IdNormalizer.normalize(it) }.findAll { it } as Set<String>)
        Map<String, Set<String>> linked = ownKeys.collectEntries { String key, Set<String> own ->
            Set<String> keys = new LinkedHashSet<String>(own)
            own.each { String k -> keys.addAll(recordsByValue.get(IdNormalizer.normalize(k)) ?: []) }
            [(key): keys]
        } as Map<String, Set<String>>
        Set<String> ownChecks = checksOfRun(ec, tenantId, compareScopeId)
        List<Map> findings = openFindings(ec, tenantId, linked.values().flatten() as Set<String>).findAll { !ownChecks.contains(it.checkId) }
        if (!findings) return [:]
        Map<String, String> kinds = ConclusionCatalogSupport.kindsByCode(ec, tenantId)
        Map<String, String> labels = [:]
        Closure<String> labelFor = { String code ->
            labels.computeIfAbsent(code) { (FacadeSupport.findEnum(ec, code)?.description as String) ?: code }
        }
        return assemble(linked, findings, kinds, labelFor)
    }

    /**
     * Pure. Per row, the findings on any record it links to (recordKey compared exactly, or as the index normalises it),
     * each finding once, newest lastSeenDate first and then the higher finding id; rank counts down from the row's total so
     * the first is highest. A finding with no cause, or Unexplained, gives none.
     */
    static Map<String, List<Map>> assemble(Map<String, Set<String>> linkedByRow, List<Map> findings, Map<String, String> kinds,
                                           Closure<String> labelFor) {
        Map<String, List<Map>> byRecord = [:]
        findings.findAll { it.conclusionEnumId && it.conclusionEnumId != ConclusionTreeSupport.UNEXPLAINED }.each { Map f ->
            byRecord.computeIfAbsent(IdNormalizer.normalize(f.recordKey) ?: "") { [] }.add(f)
        }
        Map<String, List<Map>> out = [:]
        linkedByRow.each { String rowKey, Set<String> keys ->
            Map<String, Map> mine = new LinkedHashMap<>()
            keys.each { String k -> (byRecord.get(IdNormalizer.normalize(k) ?: "") ?: []).each { mine.putIfAbsent(it.findingId as String, it) } }
            if (!mine) return
            // Newer finding first; equal times: the higher finding id (its number, then the id itself), so one set of findings
            // always gives one order and one winner (ruling 3, 2026-12-08).
            List<Map> ordered = mine.values().sort(false) { Map a, Map b ->
                int byDate = ((b.lastSeenDate as Date)?.time ?: 0L) <=> ((a.lastSeenDate as Date)?.time ?: 0L)
                byDate != 0 ? byDate : idOrder(b.findingId as String) <=> idOrder(a.findingId as String)
            }
            int n = ordered.size()
            out.put(rowKey, ordered.withIndex().collect { Map f, int i ->
                String code = f.conclusionEnumId as String
                ConclusionTreeSupport.knownCause(rowKey, code, kinds.get(code) ?: ConclusionCatalogSupport.CAUSE, n - i,
                        f.findingId as String, labelFor.call(code))
            })
        }
        return out
    }

    /** F-220008 after F-99999: the number, zero-padded, then the id itself. */
    private static String idOrder(String findingId) {
        String digits = (findingId ?: "").replaceAll(/\D/, "")
        return digits.padLeft(20, "0") + (findingId ?: "")
    }

    /**
     * Normalised value -> the record keys of every record that holds it, from the tenant's ID index. A value more than
     * IdIndexSearch.MAX_ROWS_PER_VALUE rows share is a hub (a store id indexed by mistake) and links nothing.
     */
    private static Map<String, Set<String>> linkedRecords(def ec, String tenantId, Set<String> values) {
        Map<String, Set<String>> out = [:]
        Map<String, Integer> rowsPerValue = [:]
        values.toList().collate(BATCH).each { List<String> batch ->
            TenantScopedFinder.findTenantScoped(ec, IdIndexer.ENTITY).condition("companyUserGroupId", tenantId)
                    .condition("idNorm", EntityCondition.IN, batch).selectFields(["idNorm", "recordKey"]).useCache(false).list()
                    .each { row ->
                        String v = row.idNorm as String
                        rowsPerValue.put(v, (rowsPerValue.get(v) ?: 0) + 1)
                        out.computeIfAbsent(v) { new LinkedHashSet<String>() }.add(row.recordKey as String)
                    }
        }
        return out.findAll { String v, Set<String> keys -> rowsPerValue.get(v) <= IdIndexSearch.MAX_ROWS_PER_VALUE }
    }

    /** The tenant's open findings on these record keys that carry a cause. */
    private static List<Map> openFindings(def ec, String tenantId, Set<String> recordKeys) {
        List<Map> out = []
        recordKeys.toList().collate(BATCH).each { List<String> batch ->
            TenantScopedFinder.findTenantScoped(ec, FINDING).condition("companyUserGroupId", tenantId).condition("stateEnumId", OPEN)
                    .condition("recordKey", EntityCondition.IN, batch).condition("conclusionEnumId", EntityCondition.NOT_EQUAL, null)
                    .selectFields(["findingId", "checkId", "recordKey", "conclusionEnumId", "lastSeenDate"]).useCache(false).list()
                    .each { out.add([findingId: it.findingId, checkId: it.checkId as String, recordKey: it.recordKey,
                                     conclusionEnumId: it.conclusionEnumId, lastSeenDate: it.lastSeenDate]) }
        }
        return out
    }

    /** The audit checks that read this scope's run: by its saved run, or by an automation of it. */
    private static Set<String> checksOfRun(def ec, String tenantId, String compareScopeId) {
        if (!compareScopeId) return [] as Set<String>
        String savedRunId = TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetCompareScope").condition("companyUserGroupId", tenantId)
                .condition("compareScopeId", compareScopeId).useCache(false).list().find()?.ruleSetId as String
        if (!savedRunId) return [] as Set<String>
        List<String> automations = TenantScopedFinder.findTenantScoped(ec, "darpan.reconciliation.ReconciliationAutomation")
                .condition("companyUserGroupId", tenantId).condition("savedRunId", savedRunId).selectField("automationId").useCache(false)
                .list()*.automationId.collect { it as String }
        def ecf = ec.entity.conditionFactory
        EntityCondition byRun = ecf.makeCondition("savedRunId", EntityCondition.EQUALS, savedRunId)
        EntityCondition either = automations ? ecf.makeCondition([byRun, ecf.makeCondition("automationId", EntityCondition.IN, automations)],
                EntityCondition.OR) : byRun
        return TenantScopedFinder.findTenantScoped(ec, "darpan.audit.AuditCheck").condition("companyUserGroupId", tenantId).condition(either)
                .selectField("checkId").useCache(false).list()*.checkId.collect { it as String } as Set<String>
    }
}
