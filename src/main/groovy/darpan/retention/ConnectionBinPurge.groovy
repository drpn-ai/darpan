package darpan.retention

import darpan.facade.common.ConnectionBin
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import groovy.transform.CompileDynamic
import org.moqui.entity.EntityCondition
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-420 phase 2 (OC-420): retention's CONNECTION_BIN table. A connection binned longer ago than the window
 * ({@code darpan.retention.connectionBin.days}, default 14) is purged for good, one connection per transaction:
 * <ol>
 *   <li>its connector's last word before it goes (Shopify writes its tombstone, OC245, so a later shop/redact still finds
 *       the evidence);</li>
 *   <li>its kept data, in its owner and in every tenant ever granted it, revoked grants too (drop#ConnectionKeptData: the
 *       ID index rows and cursors, then the kept copies and their folders);</li>
 *   <li>its endpoint settings, its grants and its connector's own child rows;</li>
 *   <li>the row.</li>
 * </ol>
 *
 * <p><strong>Only what the bin wrote.</strong> A row is taken only when {@code isArchived = 'Y'} and its
 * {@code archivedDate} is before the cutoff. archivedDate is new and only {@link ConnectionBin#binRow} writes it, so no
 * row that existed before the bin, and no restored row (a restore clears it), can ever be selected. The row is read again
 * under a lock before anything goes, so a connection restored since the selection stays.</p>
 *
 * <p><strong>Never half-gone.</strong> A connection whose kept copy is refreshing (drop#ConnectionKeptData refuses) or
 * whose purge fails in any other way rolls back whole and is counted as skipped: the next night retries it.</p>
 *
 * <p>The sweep runs as the scheduler: the job runner calls run#Retention with authz disabled and no user. Its service
 * calls need a user only to pass their authenticate check, so it logs in anonymous for them (undone after), with the
 * tenant being dropped as the system tenant; every read and delete of its own is a {@code findGlobalUnscoped} with an
 * explicit tenant condition. Up to {@code batch} connections per connector per tenant
 * per night; the rest go the next night.</p>
 */
@CompileDynamic
class ConnectionBinPurge {
    private static final Logger logger = LoggerFactory.getLogger(ConnectionBinPurge.class)
    private static final String REASON = "retention CONNECTION_BIN (DAR-BE-420): the swept tenant's binned connections, explicit companyUserGroupId condition"
    private static final String GRANT_REASON = "retention CONNECTION_BIN (DAR-BE-420): every tenant ever granted the purged connection, revoked grants included"
    static final String ENDPOINT_ACCESS = "darpan.reconciliation.SourceConfigEndpointAccess"
    static final String CONFIG_TENANT_ACCESS = "darpan.auth.ConfigTenantAccess"
    static final String DATASETS_DROPPED = "darpan.dataset.Dataset"
    static final String SKIPPED = "skipped"
    static final String DROP_SERVICE = "dataset.DatasetServices.drop#ConnectionKeptData"

    /** One tenant: [_rows: connections purged (or, dry, that would be), <connector entity>: its share, Dataset: copies dropped, skipped: n]. */
    static Map sweep(def ec, String tenantId, Timestamp cutoff, boolean dryRun, int batch) {
        Map counts = [_rows: 0L, (DATASETS_DROPPED): 0L, (SKIPPED): 0L]
        String tenant = normalize(tenantId)
        if (!tenant || cutoff == null) return counts
        ConnectionBin.CONNECTIONS.each { Map<String, Object> c ->
            String entity = c.entity as String
            if (!ec.entity.isEntityDefined(entity)) return   // a connector repo this deployment does not carry
            counts[entity] = 0L
            expiredIds(ec, c, tenant, cutoff, batch).each { String id ->
                if (dryRun) {
                    counts[entity] = (counts[entity] as long) + 1L
                    counts._rows = (counts._rows as long) + 1L
                    return
                }
                Map one = purgeOne(ec, c, id, tenant, cutoff)
                if (one.purged) {
                    counts[entity] = (counts[entity] as long) + 1L
                    counts._rows = (counts._rows as long) + 1L
                    counts[DATASETS_DROPPED] = (counts[DATASETS_DROPPED] as long) + (one.datasets as long)
                } else if (one.skipped) {
                    counts[SKIPPED] = (counts[SKIPPED] as long) + 1L
                }
            }
        }
        return counts
    }

    /** The tenant's connections of this connector binned before the cutoff (a null archivedDate never matches). */
    static List<String> expiredIds(def ec, Map<String, Object> c, String tenant, Timestamp cutoff, int batch) {
        String pk = c.pk as String
        return TenantScopedFinder.findGlobalUnscoped(ec, c.entity as String, REASON)
                .condition("companyUserGroupId", tenant).condition(ConnectionBin.ARCHIVED_FIELD, "Y")
                .condition(ConnectionBin.ARCHIVED_DATE_FIELD, EntityCondition.LESS_THAN, cutoff)
                .selectField(pk).orderBy(pk).limit(batch).useCache(false).list()
                .collect { normalize(it.get(pk)) }.findAll { it } as List<String>
    }

    /** Purges one connection in its own transaction: [purged: true, datasets: n], [skipped: true] or [:] (restored meanwhile). */
    static Map purgeOne(def ec, Map<String, Object> c, String id, String tenant, Timestamp cutoff) {
        String entity = c.entity as String
        String pk = c.pk as String
        Map out = [:]
        boolean anonymous = ec.user.loginAnonymousIfNoUser()
        try {
            TenantAccessSupport.runRequireNew(ec, 300, "Retention CONNECTION_BIN purge of ${entity} ${id} for ${tenant}".toString()) {
                def row = TenantScopedFinder.findGlobalUnscoped(ec, entity, REASON).condition(pk, id).condition("companyUserGroupId", tenant)
                        .forUpdate(true).useCache(false).one()
                Timestamp binnedAt = row == null ? null : (row.get(ConnectionBin.ARCHIVED_DATE_FIELD) as Timestamp)
                if (!ConnectionBin.isBinned(row) || binnedAt == null || !binnedAt.before(cutoff)) return   // restored since the selection
                String beforePurge = c.beforePurgeService as String
                if (beforePurge && ec.service.isServiceDefined(beforePurge)) {
                    TenantAccessSupport.withSystemTenant(tenant) { -> ec.service.sync().name(beforePurge).parameters([(pk): id]).call() }
                    failOnError(ec)
                }
                String configType = c.configType as String
                if (configType) {
                    List<String> systems = ConnectionBin.systemsOf(ec, entity, (c.extraSystems ?: []) as List<String>)
                    long datasets = 0L
                    tenantsOf(ec, configType, id, tenant).each { String t ->
                        Map dropped = (Map) TenantAccessSupport.withSystemTenant(t) { ->
                            ec.service.sync().name(DROP_SERVICE).parameters([companyUserGroupId: t, sourceConfigIds: [id], systemEnumIds: systems]).call()
                        }
                        failOnError(ec)   // a copy mid-refresh refuses: roll back, retry next night
                        datasets += ((dropped?.datasetsDropped ?: 0) as long)
                    }
                    out.datasets = datasets
                    TenantScopedFinder.findGlobalUnscoped(ec, ENDPOINT_ACCESS, REASON).condition("configTypeEnumId", configType)
                            .condition("configId", id).deleteAll()   // the connection's own settings (type + id name it)
                    TenantScopedFinder.findGlobalUnscoped(ec, CONFIG_TENANT_ACCESS, GRANT_REASON).condition("configTypeEnumId", configType)
                            .condition("configId", id).deleteAll()
                }
                ((c.children ?: []) as List<Map>).each { Map child ->
                    TenantScopedFinder.findGlobalUnscoped(ec, child.entity as String, REASON).condition(child.fk as String, id).deleteAll()
                }
                TenantScopedFinder.findGlobalUnscoped(ec, entity, REASON).condition(pk, id).condition("companyUserGroupId", tenant).deleteAll()
                out.purged = true
                if (out.datasets == null) out.datasets = 0L
            }
        } catch (Exception e) {
            logger.warn("Retention CONNECTION_BIN: {} {} of tenant {} kept tonight, retried next night: {}", entity, id, tenant, e.message)
            ec.message.clearErrors()
            out = [skipped: true]
        } finally {
            if (anonymous) ec.user.logoutAnonymousOnly()
        }
        if (out.purged) logger.info("Retention CONNECTION_BIN: purged {} {} of tenant {} ({} kept copies)", entity, id, tenant, out.datasets)
        return out
    }

    /** The owner and every tenant ever granted the connection (a revoked grant too: its copies read through it are still the connection's). */
    static Set<String> tenantsOf(def ec, String configType, String id, String owner) {
        Set<String> tenants = new LinkedHashSet<String>([owner])
        TenantScopedFinder.findGlobalUnscoped(ec, CONFIG_TENANT_ACCESS, GRANT_REASON).condition("configTypeEnumId", configType)
                .condition("configId", id).useCache(false).list().each { tenants.add(normalize(it.tenantUserGroupId)) }
        tenants.remove(null)
        return tenants
    }

    private static void failOnError(def ec) {
        if (ec.message.hasError()) throw new IllegalStateException(ec.message.errorsString)
    }
}
