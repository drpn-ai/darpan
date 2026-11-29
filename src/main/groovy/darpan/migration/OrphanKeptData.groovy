package darpan.migration

import darpan.facade.common.TenantScopedFinder
import groovy.transform.CompileDynamic
import org.moqui.impl.entity.EntityFacadeImpl
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-420 D19 (OC-420): drops the kept data that connection deletes before the bin left behind. Until the bin, a
 * deleted HotWax, NetSuite or database connection (and a Shopify store deleted before OC232) took its row and left its
 * kept copies and ID index rows on disk and in the tables for good: nothing reads them, and no retention reaches them.
 *
 * <p><strong>What counts as orphaned.</strong> A group of kept data is one tenant's copies and index rows for one
 * connection id on one system. Its connection is the row, in the entity that system's connector names
 * (SourceSystemConnector.configEntityName), whose primary key is that id, in any tenant: a peer's copy names its owner's
 * connection. The group is orphaned only when that entity is defined and holds no such row. A binned connection still has
 * its row, so its data is left to retention's CONNECTION_BIN purge; a system whose connector names no entity (or an entity
 * this deployment does not carry) is never judged, only listed.</p>
 *
 * <p><strong>How it drops.</strong> Through drop#ConnectionKeptData, the one way kept data goes (ID index rows and cursors,
 * then the copies and their folders), one group per call, for that system only. A copy that is refreshing refuses: the
 * group is skipped and listed, and a later run takes it. The dry run lists every group with its copies and index rows.
 * Idempotent: a second run finds nothing.</p>
 */
@CompileDynamic
class OrphanKeptData {
    private static final Logger logger = LoggerFactory.getLogger(OrphanKeptData.class)
    private static final String REASON = "migration ORPHAN_KEPT_DATA (DAR-BE-420): every tenant's kept data, each group dropped with its own tenant condition"
    static final String DROP_SERVICE = "dataset.DatasetServices.drop#ConnectionKeptData"

    static Map run(def ec, boolean dryRun) {
        List<String> messages = []
        Map<String, String> entityBySystem = [:]
        TenantScopedFinder.findGlobalUnscoped(ec, "darpan.reconciliation.SourceSystemConnector", REASON).useCache(false).list().each {
            String system = normalize(it.systemEnumId), entity = normalize(it.configEntityName)
            if (system && entity) entityBySystem[system] = entity
        }

        Map<String, Map> groups = new TreeMap<String, Map>()
        TenantScopedFinder.findGlobalUnscoped(ec, "darpan.dataset.Dataset", REASON)
                .selectField("companyUserGroupId").selectField("systemEnumId").selectField("sourceConfigId").useCache(false).list().each {
            Map g = group(groups, it.companyUserGroupId, it.systemEnumId, it.sourceConfigId)
            if (g != null) g.copies = (g.copies as long) + 1L
        }
        TenantScopedFinder.findGlobalUnscoped(ec, "darpan.idindex.RecordIdIndex", REASON)
                .selectField("companyUserGroupId").selectField("systemEnumId").selectField("connectionId").distinct(true).useCache(false).list().each {
            group(groups, it.companyUserGroupId, it.systemEnumId, it.connectionId)
        }

        int dropped = 0, skipped = 0, unjudged = 0
        long copiesDropped = 0L, indexRowsDropped = 0L
        boolean anonymous = ec.user.loginAnonymousIfNoUser()   // drop#ConnectionKeptData authenticates; a migration may run with no user
        try {
            groups.values().each { Map g ->
                String entity = entityBySystem[g.system as String]
                if (!entity || !ec.entity.isEntityDefined(entity)) {
                    unjudged++
                    messages << "Kept: ${g.tenant} ${g.system} ${g.connection} (the system's connector names no connection entity here)".toString()
                    return
                }
                String pk = ((EntityFacadeImpl) ec.entity).getEntityDefinition(entity).getPkFieldNames().first()
                if (TenantScopedFinder.findGlobalUnscoped(ec, entity, REASON).condition(pk, g.connection).useCache(false).count() > 0) return
                long indexRows = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.idindex.RecordIdIndex", REASON)
                        .condition([companyUserGroupId: g.tenant, systemEnumId: g.system, connectionId: g.connection]).useCache(false).count()
                String what = "${g.tenant} ${g.system} ${g.connection} (${entity} gone): ${g.copies} kept ${g.copies == 1L ? 'copy' : 'copies'}, ${indexRows} ID index rows".toString()
                if (dryRun) {
                    dropped++
                    copiesDropped += g.copies as long
                    indexRowsDropped += indexRows
                    messages << "Would drop ${what}".toString()
                    return
                }
                Map out = (Map) ec.service.sync().name(DROP_SERVICE).parameters([companyUserGroupId: g.tenant,
                        sourceConfigIds: [g.connection], systemEnumIds: [g.system]]).requireNewTransaction(true).call()
                if (ec.message.hasError()) {
                    skipped++
                    messages << "Skipped ${what}: ${ec.message.errorsString}".toString()
                    ec.message.clearErrors()
                    return
                }
                dropped++
                copiesDropped += ((out?.datasetsDropped ?: 0) as long)
                indexRowsDropped += ((out?.indexRowsDropped ?: 0L) as long)
                messages << "Dropped ${what}".toString()
            }
        } finally {
            if (anonymous) ec.user.logoutAnonymousOnly()
        }
        String summary = "${dryRun ? 'Would drop' : 'Dropped'} the kept data of ${dropped} orphaned connection group(s): ${copiesDropped} kept copies, " +
                "${indexRowsDropped} ID index rows${skipped ? "; ${skipped} skipped (a copy refreshing; run again)" : ''}" +
                "${unjudged ? "; ${unjudged} kept (no connection entity to judge by)" : ''}."
        messages.add(0, summary.toString())
        logger.info("ORPHAN_KEPT_DATA {}: {}", dryRun ? "dry run" : "run", summary)
        return [dropped: dropped, skipped: skipped, unjudged: unjudged, copiesDropped: copiesDropped, indexRowsDropped: indexRowsDropped,
                messages: messages]
    }

    private static Map group(Map<String, Map> groups, Object tenant, Object system, Object connection) {
        String t = normalize(tenant), s = normalize(system), c = normalize(connection)
        if (!t || !s || !c) return null
        return groups.computeIfAbsent("${t}|${s}|${c}".toString()) { [tenant: t, system: s, connection: c, copies: 0L] }
    }
}
