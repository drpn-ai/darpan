package darpan.reconciliation.conclusion

import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder

import static darpan.common.ValueSupport.normalize

/**
 * DAR-UI-064. Which conclusion codes a tenant may see and name. A code is a DarpanConclusion Enumeration: shared when it
 * came with a release (no TenantConclusion row), or one tenant's own when made in the app (a TenantConclusion row names
 * the tenant). Another tenant's code is neither listed nor accepted, so its label never reaches anyone else.
 */
class ConclusionCatalogSupport {

    static final String ENUM_TYPE = "DarpanConclusion"
    static final String OWNER = "darpan.rule.TenantConclusion"
    static final int MAX_LABEL = 100

    /** DAR-OPS-034 (A5): what a tenant says a code is. CAUSE is the default and has no row; the other two do. */
    static final String KIND_ENTITY = "darpan.rule.TenantConclusionKind"
    static final String CAUSE = "CAUSE"
    static final String GENERIC = "GENERIC"
    static final String HANDOFF = "HANDOFF"
    static final Set<String> KINDS = [CAUSE, GENERIC, HANDOFF] as Set<String>

    /** The active tenant's catalog: shared codes plus its own, by label. */
    static List<Map<String, Object>> catalog(def ec) {
        Map<String, String> ownerById = owners(ec)
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        Map<String, String> kinds = kindsByCode(ec, tenantId)
        return ec.entity.find("moqui.basic.Enumeration").condition("enumTypeId", ENUM_TYPE).orderBy("description")
                .useCache(false).list()
                .findAll { visibleTo(ownerById, it.enumId as String, tenantId) }
                .collect { [id: it.enumId, label: it.description ?: it.enumId, own: ownerById.containsKey(it.enumId as String),
                            kind: kinds.get(it.enumId as String) ?: CAUSE] as Map<String, Object> }
    }

    /**
     * The tenant's marked codes, GENERIC or HANDOFF by enumId; a code with no entry is a CAUSE. Reads only that tenant's
     * rows: the active-company filter applies and the tenant is named too (the filter is skipped when authz is disabled).
     */
    static Map<String, String> kindsByCode(def ec, String tenantId) {
        if (!tenantId) return [:]
        return ec.entity.find(KIND_ENTITY).condition("companyUserGroupId", tenantId).useCache(false).list()
                .collectEntries { [(it.enumId as String): it.causeKind as String] } as Map<String, String>
    }

    /**
     * Marks a code the active tenant may name as CAUSE, GENERIC or HANDOFF. CAUSE removes the row. Marking a shared code
     * changes only this tenant's reading of it. Answers {id, label, own, kind}.
     */
    static Map<String, Object> setKind(def ec, String enumId, Object kindValue) {
        if (!TenantAccessSupport.requireActiveTenantWriteAccess(ec, "Your active tenant only has view access for runs.")) return null
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        String kind = normalize(kindValue)?.toUpperCase()
        if (!KINDS.contains(kind)) { ec.message.addError("A conclusion's kind is CAUSE, GENERIC or HANDOFF."); return null }
        def code = visibleConclusion(ec, enumId)
        if (code == null) { ec.message.addError("Conclusion '${normalize(enumId) ?: ''}' was not found."); return null }
        String id = code.enumId as String
        def row = ec.entity.find(KIND_ENTITY).condition("companyUserGroupId", tenantId).condition("enumId", id).useCache(false).one()
        if (kind == CAUSE) {
            if (row != null) row.delete()
        } else if (row == null) {
            ec.entity.makeValue(KIND_ENTITY).setAll([companyUserGroupId: tenantId, enumId: id, causeKind: kind]).create()
        } else if (row.causeKind != kind) {
            row.set("causeKind", kind)
            row.update()
        }
        return [id: id, label: code.description ?: id, own: isOwn(ec, id, tenantId), kind: kind] as Map<String, Object>
    }

    private static boolean isOwn(def ec, String enumId, String tenantId) {
        def owner = TenantScopedFinder.findGlobalUnscoped(ec, OWNER, "conclusion ownership: is this code the tenant's own")
                .condition("enumId", enumId).useCache(false).one()
        return owner != null && owner.companyUserGroupId == tenantId
    }

    /** The code's Enumeration when the active tenant may name it; null otherwise (missing, not a conclusion, or another tenant's). */
    static def visibleConclusion(def ec, String enumId) {
        String id = normalize(enumId)
        def e = id ? ec.entity.find("moqui.basic.Enumeration").condition("enumId", id).useCache(true).one() : null
        if (e == null || e.enumTypeId != ENUM_TYPE) return null
        def owner = TenantScopedFinder.findGlobalUnscoped(ec, OWNER, "conclusion ownership: is this code another tenant's")
                .condition("enumId", id).useCache(false).one()
        return owner == null || owner.companyUserGroupId == TenantAccessSupport.currentActiveTenantUserGroupId(ec) ? e : null
    }

    /** Makes a code of the active tenant's own; refuses a label its catalog already has. Answers {id, label, own}. */
    static Map<String, Object> create(def ec, Object labelValue) {
        if (!TenantAccessSupport.requireActiveTenantWriteAccess(ec, "Your active tenant only has view access for runs.")) return null
        String tenantId = TenantAccessSupport.currentActiveTenantUserGroupId(ec)
        String label = normalize(labelValue)
        if (!label) { ec.message.addError("Name the conclusion."); return null }
        if (label.length() > MAX_LABEL) { ec.message.addError("A conclusion's name is at most ${MAX_LABEL} characters."); return null }
        Map<String, Object> same = catalog(ec).find { (it.label as String).equalsIgnoreCase(label) }
        if (same) { ec.message.addError("'${label}' is already a conclusion; pick it."); return null }
        String enumId = "CONC_" + ec.entity.sequencedIdPrimary(OWNER, null, null)
        def now = ec.user.nowTimestamp
        ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: enumId, enumTypeId: ENUM_TYPE, enumCode: enumId,
                description: label]).create()
        ec.entity.makeValue(OWNER).setAll([enumId: enumId, companyUserGroupId: tenantId,
                createdByUserId: TenantAccessSupport.currentUserId(ec), createdDate: now]).create()
        return [id: enumId, label: label, own: true, kind: CAUSE] as Map<String, Object>
    }

    private static Map<String, String> owners(def ec) {
        // Every owner row, not only this tenant's: a code another tenant owns must be recognised so it can be HIDDEN.
        return TenantScopedFinder.findGlobalUnscoped(ec, OWNER, "conclusion ownership: hide other tenants' codes")
                .useCache(false).list().collectEntries { [(it.enumId as String): it.companyUserGroupId as String] }
    }

    private static boolean visibleTo(Map<String, String> ownerById, String enumId, String tenantId) {
        String owner = ownerById.get(enumId)
        return owner == null || owner == tenantId
    }
}
