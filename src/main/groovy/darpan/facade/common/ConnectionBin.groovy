package darpan.facade.common

import darpan.audit.AuditSchedule
import darpan.reconciliation.streak.AutomationStreakSupport
import org.moqui.entity.EntityCondition
import org.moqui.entity.EntityValue

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-420 (OC-420, cleared by Aditi 2026-11-29 17:33): the connection bin, written once for every connector (Shopify,
 * HotWax OMS, NetSuite, database, SFTP).
 *
 * <p>Deleting a connection puts it in the bin ({@code isArchived = 'Y'} plus {@code archivedDate}): it leaves every list,
 * picker and run gate (the shared gates in {@link SharedConfigAccessSupport} ask {@link #isBinned}), its kept data stays,
 * and the automations that read it are paused. Restore within the window clears both fields; the automations stay paused,
 * so a restore never fires a run. After the window, retention (CONNECTION_BIN) purges it; it selects only rows with an
 * archivedDate, which only {@link #binRow} writes.</p>
 *
 * <p>Refusals the bin adds (Aditi 17:35): a connection that feeds an audit is never binned, because an audit's automations
 * run on the audit's schedule and cannot be paused one by one (DAR-BE-199). Each connector keeps its own delete refusals
 * (owner only, never shared in, never with active grants, in use) before it calls {@link #binConnection}.</p>
 */
class ConnectionBin {
    static final String ARCHIVED_FIELD = "isArchived"
    static final String ARCHIVED_DATE_FIELD = "archivedDate"
    /** P2: the one way back from the bin is Restore. */
    static final String RESTORE_FIRST_MESSAGE = "Restore the connection from Show archived first."
    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String COMPARE_SOURCE = "darpan.rule.RuleSetCompareSource"
    private static final String COMPARE_SCOPE = "darpan.rule.RuleSetCompareScope"
    private static final String AUTOMATION_SOURCE = "darpan.reconciliation.ReconciliationAutomationSource"
    private static final String WHY = "connection bin (DAR-BE-420): the owner tenant's rows, explicit companyUserGroupId condition"

    /**
     * The connectors whose entity has the bin columns: type, entity, primary key, the field that names a connection, the
     * service that restores one ({@link #listBinned}); and for retention's purge (darpan.retention.ConnectionBinPurge) its
     * shared-config type (its endpoint settings, grants and kept data), the systems its kept data is recorded under beyond
     * its connector rows, its own child rows, and a service its connector runs before it goes. Each connector adds its own.
     */
    static final List<Map<String, Object>> CONNECTIONS = [
            [type: "NETSUITE_AUTH", entity: "darpan.reconciliation.NsAuthConfig", pk: "nsAuthConfigId", name: "description",
             restoreMethod: "facade.SettingsFacadeServices.restore#NsAuthConfig",
             configType: "SCFG_NS_AUTH", extraSystems: ["NETSUITE"]],
            // No kept copies (extract files only) and no shared-config grants; its tenant-group access rows go with it.
            [type: "SFTP_SERVER", entity: "darpan.reconciliation.SftpServer", pk: "sftpServerId", name: "description",
             restoreMethod: "facade.SettingsFacadeServices.restore#SftpServer",
             children: [[entity: "darpan.reconciliation.SftpServerTenantAccess", fk: "sftpServerId"]]],
            // OC245: the tombstone is written at purge, so a later shop/redact still finds the evidence.
            [type: "SHOPIFY_STORE", entity: "darpan.shopify.ShopifyAuthConfig", pk: "shopifyAuthConfigId", name: "description",
             restoreMethod: "facade.ShopifyFacadeServices.restore#ShopifyAuthConfig",
             configType: "SCFG_SHOPIFY_AUTH", extraSystems: ["SHOPIFY", "SHOPIFY_ORDER_LINE_UNITS", "SHOPIFY_RETURN_REFS"],
             beforePurgeService: "privacy.ShopifyPrivacyRequestServices.record#DeletedConnection"],
            [type: "HOTWAX_OMS", entity: "darpan.hotwax.HotWaxOmsRestSourceConfig", pk: "omsRestSourceConfigId", name: "description",
             restoreMethod: "facade.HotWaxOmsFacadeServices.restore#HotWaxOmsRestSourceConfig",
             configType: "SCFG_HOTWAX_OMS", extraSystems: ["OMS_GQL", "OMS_ORDER_ITEMS_GQL", "OMS_PRODUCTS_GQL", "OMS_RETURNS_GQL"]],
            // Not a shared config, and its delete refuses while a query uses it: a binned database connection has no query,
            // so no kept data (keyed by query ids) and no reader. database-darpan is not on the published API yet.
            [type: "DATABASE", entity: "darpan.database.DatabaseSourceConfig", pk: "databaseSourceConfigId", name: "description",
             restoreMethod: "facade.DatabaseFacadeServices.restore#DatabaseSourceConfig"],
    ].collect { it.asImmutable() }.asImmutable()

    /** Every field a {@link #listBinned} entry carries: ids, name, date, type. Never a credential or a credential's name. */
    static final List<String> LISTED_FIELDS = ["connectionType", "connectionId", "name", "archivedDate", "restoreMethod"].asImmutable()

    /** True when the row is in the bin. A row whose entity has no isArchived field, or a map without it, is not. */
    static boolean isBinned(def row) {
        return "Y" == normalize(read(row, ARCHIVED_FIELD))
    }

    /**
     * The systems a connection entity serves: every SourceSystemConnector row that names it (enabled or not, since an
     * automation may still read a disabled one), plus {@code extra} for a system whose connector names no entity (NETSUITE).
     */
    static List<String> systemsOf(def ec, String entityName, Collection<String> extra = []) {
        Set<String> systems = new TreeSet<String>((extra ?: []).collect { normalize(it) }.findAll { it })
        ec.entity.find("darpan.reconciliation.SourceSystemConnector").condition("configEntityName", entityName)
                .useCache(true).list().each { String id = normalize(it.systemEnumId); if (id) systems.add(id) }
        return systems as List<String>
    }

    /**
     * The tenant's binned connections across every connector installed here, newest first: what a CLI user needs to
     * find one and restore it (P3, Coordinator 19:48). Each entry is built field by field from {@link #LISTED_FIELDS},
     * and the query selects only the key, name and date, so no credential is read, let alone returned.
     */
    static List<Map<String, Object>> listBinned(def ec, String tenantId) {
        String tenant = normalize(tenantId)
        if (!tenant) return []
        List<Map<String, Object>> entries = []
        CONNECTIONS.each { Map<String, Object> c ->
            if (!ec.entity.isEntityDefined(c.entity)) return   // a connector repo this deployment does not carry
            TenantScopedFinder.findGlobalUnscoped(ec, c.entity, WHY)
                    .condition("companyUserGroupId", tenant).condition(ARCHIVED_FIELD, "Y")
                    .selectField(c.pk).selectField(c.name).selectField(ARCHIVED_DATE_FIELD)
                    .useCache(false).list().each { row ->
                entries << ([connectionType: c.type, connectionId: normalize(row.get(c.pk)), name: row.get(c.name) as String,
                             archivedDate: row.get(ARCHIVED_DATE_FIELD), restoreMethod: c.restoreMethod] as Map<String, Object>)
            }
        }
        return entries.sort { a, b -> (b.archivedDate <=> a.archivedDate) ?: (a.connectionId <=> b.connectionId) }
    }

    /**
     * How many days a deleted connection stays in this tenant's bin before retention's CONNECTION_BIN purge takes it: the
     * tenant's own period, else the instance's (default 14). Null when the tenant keeps binned connections forever.
     */
    static Integer windowDays(def ec, String tenantId) {
        String tenant = normalize(tenantId)
        if (!tenant) return null
        return darpan.retention.RetentionSupport.periods(ec, tenant)[darpan.retention.RetentionSupport.CONNECTION_BIN]?.periodDays as Integer
    }

    /** {@code rows} without the binned ones, unless {@code includeArchived}. */
    static List withoutBinned(List rows, boolean includeArchived = false) {
        return includeArchived ? (rows ?: []) : (rows ?: []).findAll { !isBinned(it) }
    }

    // An EntityValue is a Map, but get() of a field its entity does not define throws.
    private static Object read(def row, String field) {
        if (row instanceof EntityValue) return ((EntityValue) row).isField(field) ? row.get(field) : null
        return row instanceof Map ? ((Map) row).get(field) : null
    }

    /**
     * Bins (or, with {@code binned} false, restores) one connection row, pinned to its owner tenant: the update matches no
     * row of another tenant. Returns whether a row changed.
     */
    static boolean binRow(def ec, String entityName, String pkField, Object id, String ownerTenantId, boolean binned = true) {
        String pk = normalize(id)
        String tenant = normalize(ownerTenantId)
        if (!pk || !tenant) return false
        Map<String, Object> fields = [(ARCHIVED_FIELD): binned ? "Y" : "N", (ARCHIVED_DATE_FIELD): binned ? ec.user.nowTimestamp : null]
        return TenantScopedFinder.findGlobalUnscoped(ec, entityName, WHY)
                .condition(pkField, pk).condition("companyUserGroupId", tenant)
                .updateAll(fields) > 0
    }

    /**
     * The tenant's live (not archived) automations that read these connections: through a rule-set run's compare source
     * (sourceConfigId on one of {@code systemEnumIds}), or, with {@code automationSourceField} (sftpServerId,
     * databaseSourceQueryId), through an automation source. Sorted by id.
     */
    static List automationsReading(def ec, String tenantId, Collection<String> configIds, Collection<String> systemEnumIds,
                                   String automationSourceField = null) {
        String tenant = normalize(tenantId)
        List<String> ids = (configIds ?: []).collect { normalize(it) }.findAll { it }.unique()
        if (!tenant || !ids) return []
        Set<String> automationIds = new TreeSet<String>()
        List<String> systems = (systemEnumIds ?: []).collect { normalize(it) }.findAll { it }
        if (systems) {
            List scopeIds = TenantScopedFinder.findGlobalUnscoped(ec, COMPARE_SOURCE, WHY)
                    .condition("companyUserGroupId", tenant).condition("sourceConfigId", EntityCondition.IN, ids)
                    .condition("systemEnumId", EntityCondition.IN, systems).useCache(false).list()*.compareScopeId.unique()
            List ruleSetIds = scopeIds ? TenantScopedFinder.findGlobalUnscoped(ec, COMPARE_SCOPE, WHY)
                    .condition("companyUserGroupId", tenant).condition("compareScopeId", EntityCondition.IN, scopeIds)
                    .useCache(false).list()*.ruleSetId.unique() : []
            if (ruleSetIds) {
                TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                        .condition("companyUserGroupId", tenant).condition("savedRunId", EntityCondition.IN, ruleSetIds)
                        .useCache(false).list().each { addId(automationIds, it.automationId) }
            }
        }
        if (automationSourceField) {
            TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION_SOURCE, WHY)
                    .condition("companyUserGroupId", tenant).condition(automationSourceField, EntityCondition.IN, ids)
                    .useCache(false).list().each { addId(automationIds, it.automationId) }
        }
        if (!automationIds) return []
        return TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                .condition("companyUserGroupId", tenant).condition("automationId", EntityCondition.IN, automationIds as List)
                .orderBy("automationId").useCache(false).list()
                .findAll { normalize(it.isArchived) != "Y" }
    }

    // A TreeSet refuses null; a row without an id adds nothing.
    private static void addId(Set<String> ids, Object id) {
        String normalized = normalize(id)
        if (normalized) ids.add(normalized)
    }

    /** Aditi 17:35: "This connection feeds audit <name>; take it out of the audit first", every audit named; null when none. */
    static String auditRefusal(def ec, String tenantId, List automations) {
        List<String> names = (automations ?: []).collect { automation ->
            AuditSchedule.auditOfAutomation(ec, tenantId, normalize(automation.automationId))?.auditName as String
        }.findAll { it }.unique().sort()
        if (!names) return null
        if (names.size() == 1) return "This connection feeds audit ${names[0]}; take it out of the audit first.".toString()
        return "This connection feeds audits ${names[0..-2].join(', ')} and ${names[-1]}; take it out of those audits first.".toString()
    }

    /**
     * Bins a connection the caller has already cleared through its own refusals: refused (error on ec.message, false) when it
     * feeds an audit; otherwise pauses every live automation that reads it (as pause#Automation does: isActive N, the streak
     * paused) and bins the row. Returns the paused automation ids, or null when refused.
     */
    static List<String> binConnection(def ec, String entityName, String pkField, String configId, String ownerTenantId,
                                      Collection<String> systemEnumIds, String automationSourceField = null,
                                      Collection<String> readIds = null) {
        List automations = automationsReading(ec, ownerTenantId, readIds ?: [configId], systemEnumIds, automationSourceField)
        String refusal = auditRefusal(ec, ownerTenantId, automations)
        if (refusal) {
            ec.message.addError(refusal)
            return null
        }
        List<String> paused = []
        automations.findAll { normalize(it.isActive) != "N" }.each { automation ->
            String automationId = normalize(automation.automationId)
            TenantScopedFinder.findGlobalUnscoped(ec, AUTOMATION, WHY)
                    .condition("automationId", automationId).condition("companyUserGroupId", normalize(ownerTenantId))
                    .updateAll([isActive: "N", lastUpdatedDate: ec.user.nowTimestamp])
            AutomationStreakSupport.pause(ec, automationId)
            paused << automationId
        }
        binRow(ec, entityName, pkField, configId, ownerTenantId, true)
        return paused
    }
}
