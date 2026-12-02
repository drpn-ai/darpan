package darpan.query

import darpan.audit.AuditRecordFacts
import darpan.common.BoundedDecimal
import org.moqui.entity.EntityCondition
import org.moqui.entity.EntityListIterator
import org.moqui.jexl.script.ReadConditions

import java.sql.Timestamp

/**
 * DAR-BE-334. The "auditFindings" read source: one row per finding of an audit (through its statements), open ones
 * unless the input says includeClosed, with a fixed list of fields; the input's window is on firstFoundDate.
 * DAR-BE-449: plus a few fields from the finding's records (RECORD_FIELDS), read only for a row whose where on its own
 * fields passed, so a query can list, say, each backordered SKU at each store.
 */
class AuditFindingQuerySource {
    static final List<String> FINDING_FIELDS = ["statement", "check", "recordKey", "period", "state", "headline", "firstFoundDate",
                                                "lastSeenDate", "timesSeen", "expectedAmount", "actualAmount", "differenceAmount",
                                                "currencyUomId", "conclusion", "closedStamp"].asImmutable()
    /**
     * DAR-BE-449. From the finding's records (AuditFindingRecord, as its page shows them: AuditRecordFacts), the first
     * record that has each: its order's name, the item's SKU, its location (HotWax facility or NetSuite line location) and
     * that location's name, and the NetSuite order's backordered items ([{sku, quantity}], NetSuite's LINE_ITEMS).
     */
    static final List<String> RECORD_FIELDS = ["orderName", "sku", "location", "locationName", "backorderedItems"].asImmutable()
    static final List<String> FIELDS = (FINDING_FIELDS + RECORD_FIELDS).asImmutable()
    private static final List<String> FACT_FIELDS = ["orderName", "sku", "location", "locationName"].asImmutable()

    /** RECORD_FIELDS from a finding's AuditFindingRecord rows in stored order; a field no record has is null. Pure. */
    static Map<String, Object> recordFields(List<Map> recordRows) {
        Map<String, Object> out = new LinkedHashMap<>()
        RECORD_FIELDS.each { out.put(it, null) }
        recordRows.each { Map r ->
            Map data = AuditRecordFacts.recordData(r.recordData)
            if (!data) return
            Map facts = AuditRecordFacts.recordFacts(data, r.recordType as String)
            FACT_FIELDS.each { String f -> if (out.get(f) == null && facts.get(f) != null) out.put(f, facts.get(f)) }
            if (out.backorderedItems == null && data.get("backorderedItems") instanceof List) {
                out.backorderedItems = ((List) data.get("backorderedItems")).findAll { it instanceof Map && it.sku?.toString()?.trim() }
                        .collect { Map item -> [sku: item.sku.toString().trim(), quantity: item.quantity != null ? BoundedDecimal.of(item.quantity.toString()) : null] }
            }
        }
        return out
    }

    /**
     * A finding's row whose record fields are read on the first ask for one, once (a where on the finding's own fields
     * drops rows first). Compiled statically: in a Map, a dynamic bare name (this field, even the outer RECORD_FIELDS) is a
     * get() of that key, which would call this get() again.
     */
    @groovy.transform.CompileStatic
    static class FindingRow extends LinkedHashMap<String, Object> {
        private Closure<Map> loader

        FindingRow(Map base, Closure<Map> loader) {
            super(base)
            this.@loader = loader
        }

        @Override
        Object get(Object key) {
            Closure<Map> load = this.@loader
            if (load != null && AuditFindingQuerySource.RECORD_FIELDS.contains(key)) {
                this.@loader = null
                super.putAll(load.call())
            }
            return super.get(key)
        }
    }

    static Map<String, Object> read(def ec, Map params) {
        Map input = (Map) params.input
        int maxRows = (params.maxRows ?: 20_000) as int
        Timestamp runDate = (params.runDate ?: ec.user.nowTimestamp) as Timestamp
        return QuerySourceScope.withTenant(ec, params) { String tenantId ->
            String auditId = input.auditId as String
            def audit = auditId ? ec.entity.find("darpan.audit.Audit").condition("auditId", auditId).useCache(false).one() : null
            if (audit == null || audit.companyUserGroupId != tenantId) {
                return QuerySourceScope.error("READ_NOT_ALLOWED", "Audit ${auditId} is not one of this tenant's.")
            }
            String unknown = QueryRows.namedFields(input).find { String f -> !FIELDS.contains(f) }
            if (unknown) return QuerySourceScope.error("READ_ERROR", "${unknown} is not a finding field; a finding has ${FIELDS.join(', ')}.")

            Map<String, String> statementText = [:]
            ec.entity.find("darpan.audit.AuditStatement").condition("auditId", auditId).condition("companyUserGroupId", tenantId)
                    .useCache(false).list().each { statementText.put(it.statementId as String, it.statementText as String) }
            if (statementText.isEmpty()) return [rows: [], rowCount: 0L] as Map<String, Object>
            Map<String, String> checkLabel = [:]
            Map<String, String> conclusionText = [:]

            // OC155: one order (a query's own orderBy still wins, applied after): a scheduled query's rows keep their order
            def find = ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", tenantId)
                    .condition("statementId", EntityCondition.IN, statementText.keySet()).orderBy(["statementId", "recordKey", "findingId"])
                    .useCache(false)
            if (!input.includeClosed) find.condition("closedStamp", null)
            Map windowCondition = input.window ? ReadConditions.windowCondition([field: "firstFoundDate", lastDays: ((Map) input.window).lastDays],
                    runDate, params.timeZone as String) : null
            EntityListIterator findings = find.iterator()
            try {
                Iterator<Map> rows = [hasNext: { -> findings.hasNext() }, next: { ->
                    def f = findings.next()
                    String checkId = f.checkId as String
                    if (!checkLabel.containsKey(checkId)) {
                        checkLabel.put(checkId, ec.entity.find("darpan.audit.AuditCheck").condition("checkId", checkId).useCache(false).one()?.label as String)
                    }
                    String conclusionId = f.conclusionEnumId as String
                    if (conclusionId && !conclusionText.containsKey(conclusionId)) {
                        conclusionText.put(conclusionId, ec.entity.find("moqui.basic.Enumeration").condition("enumId", conclusionId).useCache(true).one()?.description as String)
                    }
                    String findingId = f.findingId as String
                    return new FindingRow([statement: statementText[f.statementId as String], check: checkLabel[checkId], recordKey: f.recordKey,
                            period: f.period, state: f.stateEnumId, headline: f.headline,
                            firstFoundDate: f.firstFoundDate?.toString(), lastSeenDate: f.lastSeenDate?.toString(), timesSeen: f.timesSeen,
                            expectedAmount: f.expectedAmount, actualAmount: f.actualAmount, differenceAmount: f.differenceAmount,
                            currencyUomId: f.currencyUomId, conclusion: conclusionId ? conclusionText[conclusionId] : null,
                            closedStamp: (f.closedStamp as Timestamp)?.toInstant()?.toString()], { ->
                        // the finding's own key with its tenant (not a full primary key, so Moqui keeps the tenant condition)
                        recordFields(ec.entity.find("darpan.audit.AuditFindingRecord").condition("findingId", findingId)
                                .condition("companyUserGroupId", tenantId).orderBy("recordSeqId").useCache(false).list()*.getMap())
                    })
                }] as Iterator<Map>
                return QueryRows.collect(rows, input, windowCondition, maxRows)
            } finally {
                findings.close()
            }
        }
    }
}
