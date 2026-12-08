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
 * links it to (Shopify 19066945929310 -> HotWax 166712: the records that hold the value, the row's own record among them),
 * and the open audit findings that name one of those records in the same system (AuditFindingRecord) and carry a cause.
 * Three batched reads per pass (index, finding records, findings), all the active tenant's (the filter and an explicit
 * companyUserGroupId condition name the same tenant); nothing is read from a client system.
 *
 * Off unless conclusions.borrow.enabled is on and the tenant is in conclusions.borrow.tenants: each tenant's catch-all
 * causes are marked GENERIC first (ConclusionCatalogSupport.setKind), or borrowing would only rename Unexplained.
 *
 * The findings of the run's own audit checks are left out: a row would otherwise borrow back the cause its own finding took
 * from it the day before, and keep it after the record it came from was fixed. So is a finding whose own cause was borrowed
 * (AuditFinding.conclusionBorrowed): two checks would otherwise lend one cause back and forth after its source closed.
 *
 * Every row the pass reads is looked up, not only those the tree leaves at ROOT: which rows those are is known only inside
 * the session, so knowing it first would conclude every row twice. The reads are batched and bounded per value instead.
 */
class KnownCauseReader {

    static final String ENABLED = "conclusions.borrow.enabled"
    static final String TENANTS = "conclusions.borrow.tenants"
    static final String FINDING = "darpan.audit.AuditFinding"
    static final String FINDING_RECORD = "darpan.audit.AuditFindingRecord"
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
    static Map<String, List<Map>> forRun(def ec, String tenantId, Collection<String> rowKeys, String compareScopeId,
                                         Map<String, ? extends Collection<String>> presentSides = null,
                                         Map<String, String> connectionBySide = null) {
        if (!rowKeys || !enabledFor(tenantId)) return [:]
        return read(ec, tenantId, rowKeys, compareScopeId, IdIndexSearch.MAX_ROWS_PER_VALUE, presentSides, connectionBySide)
    }

    /** RunConclusionSupport.concludeEach's default (the change backtest): the thread's ec and its active tenant. */
    static Map<String, List<Map>> forActiveTenant(Collection<String> rowKeys, String compareScopeId,
                                                  Map<String, ? extends Collection<String>> presentSides = null) {
        if (!rowKeys) return [:]
        return ThreadExecutionContexts.withThreadExecutionContext { def ec ->
            ec == null ? [:] : forRun(ec, TenantAccessSupport.currentActiveTenantUserGroupId(ec), rowKeys, compareScopeId, presentSides)
        } as Map<String, List<Map>>
    }

    /**
     * rowKey -> its KnownCause facts (ConclusionTreeSupport.knownCause), newest finding ranked highest. Only the active
     * tenant's rows are read: a tenant that is not the active one reads nothing. compareScopeId: the run's scope, whose audit
     * checks' findings are left out.
     */
    static Map<String, List<Map>> read(def ec, String tenantId, Collection<String> rowKeys, String compareScopeId,
                                       int maxRowsPerValue = IdIndexSearch.MAX_ROWS_PER_VALUE,
                                       Map<String, ? extends Collection<String>> presentSides = null,
                                       Map<String, String> connectionBySide = null) {
        if (!tenantId || !rowKeys || tenantId != TenantAccessSupport.currentActiveTenantUserGroupId(ec)) return [:]
        // A row's key, and a compound key's first field (the order of an order + line key), as the index normalises them.
        Map<String, Set<String>> valuesByRow = rowKeys.collectEntries { String key ->
            [(key): ([key, ConclusionKeySupport.firstField(key)].findAll { it }.collect { IdNormalizer.normalize(it as String) }.findAll { it } as Set<String>)]
        } as Map<String, Set<String>>
        Map<String, List<Map>> linksByValue = indexLinks(ec, tenantId, valuesByRow.values().flatten() as Set<String>, maxRowsPerValue)
        // The row's own record on each side it is on (the scope's system for that side, its key, the side's connection when
        // the run knows it): linked with no index row.
        Map<String, String> systemBySide = presentSides ? sideSystems(ec, tenantId, compareScopeId) : [:]
        Map<String, Set<Map>> linksByRow = rowKeys.collectEntries { String key ->
            Set<Map> links = new LinkedHashSet<Map>()
            valuesByRow.get(key).each { String v -> links.addAll(linksByValue.get(v) ?: []) }
            (presentSides?.get(key) ?: []).each { String side ->
                String system = systemBySide.get(side)
                if (!system) return
                [key, ConclusionKeySupport.firstField(key)].findAll { it }.each { String k ->
                    links.add([systemCode: system, connectionId: connectionBySide?.get(side) ?: null, recordKey: k])
                }
            }
            [(key): links]
        } as Map<String, Set<Map>>
        if (!linksByRow.values().any { it }) return [:]
        Map<String, List<Map>> recordsByKey = findingRecords(ec, tenantId,
                linksByRow.values().flatten().collect { it.recordKey as String } as Set<String>)
        Map<String, Set<String>> findingIdsByRow = linksByRow.collectEntries { String key, Set<Map> links ->
            Set<String> ids = new LinkedHashSet<String>()
            links.each { Map link ->
                linkedRecords(link, recordsByKey.get(IdNormalizer.normalize(link.recordKey as String)) ?: []).each { ids.add(it.findingId as String) }
            }
            [(key): ids]
        } as Map<String, Set<String>>
        Set<String> ownChecks = checksOfRun(ec, tenantId, compareScopeId)
        List<Map> findings = openFindings(ec, tenantId, findingIdsByRow.values().flatten() as Set<String>).findAll { !ownChecks.contains(it.checkId) }
        if (!findings) return [:]
        Map<String, String> kinds = ConclusionCatalogSupport.kindsByCode(ec, tenantId)
        Map<String, String> labels = [:]
        Closure<String> labelFor = { String code ->
            labels.computeIfAbsent(code) { (FacadeSupport.findEnum(ec, code)?.description as String) ?: code }
        }
        return assemble(findingIdsByRow, findings, kinds, labelFor)
    }

    /**
     * Pure. The tenant's finding records (AuditFindingRecord: root systemEnumId, sourceConfigId, recordId, internalId) that are
     * the link's record (systemCode, connectionId, recordKey). A link may leave a row Unexplained, never name another record:
     * - the same key in the same system: a NetSuite record whose key equals a HotWax order's is another record;
     * - each distinct sourceConfigId on the key is one origin, and "no connection" is one more (a record from before
     *   DAR-BE-284, or one named inside another system's record, could be any store's: #1001 in two stores is two orders);
     * - a link that names its connection takes that connection's records only, never a record that names none;
     * - a link with no connection (an upload, a replay) takes the records only when the key has one origin.
     */
    static List<Map> linkedRecords(Map link, List<Map> candidates) {
        String key = IdNormalizer.normalize(link?.recordKey as String)
        if (!key) return []
        List<Map> same = (candidates ?: []).findAll { Map r ->
            r.systemEnumId == link.systemCode &&
                    (IdNormalizer.normalize(r.recordId as String) == key || IdNormalizer.normalize(r.internalId as String) == key)
        }
        String connection = (link.connectionId as String) ?: null
        if (connection) return same.findAll { it.sourceConfigId == connection }
        Set<String> origins = same.collect { (it.sourceConfigId as String) ?: null } as Set<String>
        return origins.size() == 1 ? same : []
    }

    /**
     * Pure. Per row, its linked findings (findingIdsByRow) that are open and carry a cause, each once, newest lastSeenDate
     * first and then the higher finding id; rank counts down from the row's total so the first is highest. A finding with no
     * cause, or Unexplained, gives none.
     */
    static Map<String, List<Map>> assemble(Map<String, Collection<String>> findingIdsByRow, List<Map> findings, Map<String, String> kinds,
                                           Closure<String> labelFor) {
        Map<String, Map> byId = findings.findAll { it.conclusionEnumId && it.conclusionEnumId != ConclusionTreeSupport.UNEXPLAINED }
                .collectEntries { [(it.findingId as String): it] }
        Map<String, List<Map>> out = [:]
        findingIdsByRow.each { String rowKey, Collection<String> ids ->
            List<Map> mine = (ids ?: []).collect { byId.get(it) }.findAll { it != null }.unique { it.findingId }
            if (!mine) return
            // Newer finding first; equal times: the higher finding id (its number, then the id itself), so one set of findings
            // always gives one order and one winner (ruling 3, 2026-12-08).
            List<Map> ordered = mine.sort(false) { Map a, Map b ->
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

    /** Index rows one batch of values may read before the batch is read value by value instead (a few records hold a value). */
    static final int ROWS_PER_VALUE_IN_BATCH = 4

    /**
     * Normalised value -> the records that hold it ([systemCode, connectionId, recordKey]), from the tenant's ID index, bounded
     * per value as IdIndexSearch bounds it: a value more than maxRowsPerValue rows share is a hub (a store id indexed by
     * mistake) and links nothing. A batch reads at most ROWS_PER_VALUE_IN_BATCH rows per value; a batch that fills that
     * (a hub among its values) is read again value by value, each at most maxRowsPerValue + 1 rows.
     */
    private static Map<String, List<Map>> indexLinks(def ec, String tenantId, Set<String> values, int maxRowsPerValue) {
        Closure<List> rowsOf = { Collection<String> vs, int limit ->
            TenantScopedFinder.findTenantScoped(ec, IdIndexer.ENTITY).condition("companyUserGroupId", tenantId)
                    .condition("idNorm", EntityCondition.IN, new ArrayList<String>(vs)).selectFields(["idNorm", "systemCode", "connectionId", "recordKey"])
                    .orderBy(IdIndexSearch.DB_ORDER).limit(limit).useCache(false).list()
        }
        Map<String, List<Map>> out = [:]
        values.toList().collate(BATCH).each { List<String> batch ->
            int batchLimit = batch.size() * ROWS_PER_VALUE_IN_BATCH
            List rows = rowsOf(batch, batchLimit + 1)
            Map<String, List> byValue = rows.size() <= batchLimit ? rows.groupBy { it.idNorm as String } :
                    batch.collectEntries { String v -> [(v): rowsOf([v], maxRowsPerValue + 1)] }
            byValue.each { String v, List held ->
                if (!held || held.size() > maxRowsPerValue) return
                out.put(v, held.collect { [systemCode: it.systemCode as String, connectionId: it.connectionId as String, recordKey: it.recordKey as String] })
            }
        }
        return out
    }

    /** Normalised record key -> the tenant's finding records (AuditFindingRecord) whose recordId or internalId is that key. */
    private static Map<String, List<Map>> findingRecords(def ec, String tenantId, Set<String> recordKeys) {
        Map<String, List<Map>> out = [:]
        def ecf = ec.entity.conditionFactory
        recordKeys.toList().collate(BATCH).each { List<String> batch ->
            TenantScopedFinder.findTenantScoped(ec, FINDING_RECORD).condition("companyUserGroupId", tenantId)
                    .condition(ecf.makeCondition([ecf.makeCondition("recordId", EntityCondition.IN, batch),
                                                  ecf.makeCondition("internalId", EntityCondition.IN, batch)], EntityCondition.OR))
                    .selectFields(["findingId", "systemEnumId", "sourceConfigId", "recordId", "internalId"]).useCache(false).list()
                    .each { row ->
                        Map record = [findingId: row.findingId as String, systemEnumId: row.systemEnumId as String,
                                      sourceConfigId: row.sourceConfigId as String, recordId: row.recordId as String, internalId: row.internalId as String]
                        ([row.recordId, row.internalId].collect { IdNormalizer.normalize(it) }.findAll { it } as Set<String>).each { String k ->
                            out.computeIfAbsent(k) { [] }.add(record)
                        }
                    }
        }
        return out
    }

    /**
     * The tenant's open findings among these ids that carry a cause of their own: a finding whose cause was itself borrowed
     * (conclusionBorrowed Y) lends nothing, so a cause never outlives its source by two checks borrowing it back and forth.
     * Filtered here, not in SQL, where a not-equal condition would also drop the null of every finding not borrowed.
     */
    private static List<Map> openFindings(def ec, String tenantId, Set<String> findingIds) {
        List<Map> out = []
        findingIds.toList().collate(BATCH).each { List<String> batch ->
            TenantScopedFinder.findTenantScoped(ec, FINDING).condition("companyUserGroupId", tenantId).condition("stateEnumId", OPEN)
                    .condition("findingId", EntityCondition.IN, batch).condition("conclusionEnumId", EntityCondition.NOT_EQUAL, null)
                    .selectFields(["findingId", "checkId", "conclusionEnumId", "lastSeenDate", "conclusionBorrowed"]).useCache(false).list()
                    .findAll { it.conclusionBorrowed != "Y" }
                    .each { out.add([findingId: it.findingId as String, checkId: it.checkId as String,
                                     conclusionEnumId: it.conclusionEnumId, lastSeenDate: it.lastSeenDate]) }
        }
        return out
    }

    /**
     * FILE_1 / FILE_2 -> the ROOT system (OMS, SHOPIFY, NETSUITE) the scope reads on that side: its RuleSetCompareSource's
     * system, through parentEnumId when it is an endpoint (OMS_GQL -> OMS), as AuditFindingRecord stores it.
     */
    private static Map<String, String> sideSystems(def ec, String tenantId, String compareScopeId) {
        if (!compareScopeId) return [:]
        // The source rows carry no tenant: they are read under their scope, which must be the active tenant's (read() checked
        // that tenantId is the active tenant), and the scope row is checked against tenantId as well.
        def scope = TenantScopedFinder.findTenantScoped(ec, "darpan.rule.RuleSetCompareScope").condition("companyUserGroupId", tenantId)
                .condition("compareScopeId", compareScopeId).useCache(false).list().find()
        if (scope == null) return [:]
        def sources = TenantScopedFinder.findTenantScopedChildren(ec, "darpan.rule.RuleSetCompareSource", "darpan.rule.RuleSetCompareScope",
                "compareScopeId", compareScopeId, "compareScopeId")
        if (sources == null) return [:]
        return sources.selectFields(["fileSide", "systemEnumId"]).useCache(false).list()
                .collectEntries { row ->
                    def system = FacadeSupport.findEnum(ec, row.systemEnumId as String)
                    [(row.fileSide as String): ((system?.parentEnumId ?: row.systemEnumId) as String)]
                } as Map<String, String>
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
