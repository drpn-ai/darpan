package darpan.retention

import darpan.config.DarpanSettings
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-420 phase 2 (OC-420): retention's CONNECTION_BIN purge, run as the nightly job runs it (its own thread, nobody
 * signed in). A connection binned longer ago than the window goes for good with its kept data (in its owner and a former
 * peer), its endpoint settings, its grants and its connector's child rows. A recently binned one, one with no archivedDate
 * (never written by the bin), a live one and another tenant's stay; a kept copy that is refreshing keeps its connection for
 * the next night; a dry run deletes nothing.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class ConnectionBinPurgeSmokeTests {
    private static final String A = "PURGE_A"
    private static final String B = "PURGE_B"
    private static final long DAY = 86_400_000L
    private static final String NS = "darpan.reconciliation.NsAuthConfig"
    private static final String SFTP = "darpan.reconciliation.SftpServer"
    private static final List<String> NS_IDS = ["PB_OLD", "PB_RECENT", "PB_NODATE", "PB_LIVE", "PB_B_OLD", "PB_LOCK"]

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "connection-bin-purge")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml",
                "component://darpan/data/DatasetSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        ReconciliationSmokeTestSupport.seedSftpServerFixtures(ec)
        asSystem {
            [A, B].each { String t ->
                upsert("moqui.security.UserGroup", [userGroupId: t, description: t, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
            }
            upsert("moqui.basic.EnumerationType", [enumTypeId: "DarpanSharedConfigType", description: "shared config types"])
            upsert("moqui.basic.Enumeration", [enumId: "SCFG_NS_AUTH", description: "NetSuite auth config", enumTypeId: "DarpanSharedConfigType"])
        }
    }

    @AfterAll
    void cleanup() {
        clearSetting()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void seed() {
        clearSetting()
        asSystem {
            ["darpan.idindex.RecordIdIndex", "darpan.idindex.RecordIdIndexCursor", "darpan.idindex.RecordIdIndexDrop", "darpan.dataset.DatasetRead",
             "darpan.dataset.Dataset"].each { ec.entity.find(it).condition("companyUserGroupId", "in", [A, B]).deleteAll() }
            ec.entity.find("darpan.auth.ConfigTenantAccess").condition("configId", "in", NS_IDS).deleteAll()
            ec.entity.find("darpan.reconciliation.SourceConfigEndpointAccess").condition("configId", "in", NS_IDS).deleteAll()
            ec.entity.find("darpan.reconciliation.SftpServerTenantAccess").condition("sftpServerId", "PB_SFTP").deleteAll()
            ec.entity.find(SFTP).condition("sftpServerId", "PB_SFTP").deleteAll()
            ec.entity.find(NS).condition("nsAuthConfigId", "in", NS_IDS).deleteAll()

            Timestamp longAgo = ago(20), lately = ago(3)
            ns("PB_OLD", A, longAgo)
            ns("PB_RECENT", A, lately)
            ns("PB_NODATE", A, null)                       // isArchived Y but no archivedDate: the bin never wrote it
            upsert(NS, [nsAuthConfigId: "PB_LIVE", companyUserGroupId: A, description: "live"])
            ns("PB_B_OLD", B, longAgo)
            keptCopy(A, "PB_DS_A", "PB_OLD", "NETSUITE")
            keptCopy(B, "PB_DS_B", "PB_OLD", "NETSUITE")    // a former peer's copy read through it
            keptCopy(A, "PB_DS_SHOP", "PB_OLD", "SHOPIFY")  // another system's connection with the same id: not this one's
            keptCopy(A, "PB_DS_LIVE", "PB_LIVE", "NETSUITE")
            upsert("darpan.auth.ConfigTenantAccess", [configTypeEnumId: "SCFG_NS_AUTH", configId: "PB_OLD", tenantUserGroupId: B,
                    fromDate: ago(200), thruDate: ago(100), grantedByUserId: "TEST_CUSTOMER_USER"])
            upsert("darpan.reconciliation.SourceConfigEndpointAccess", [configTypeEnumId: "SCFG_NS_AUTH", configId: "PB_OLD",
                    systemEnumId: "NETSUITE", companyUserGroupId: A, isEnabled: "N"])
            upsert(SFTP, [sftpServerId: "PB_SFTP", companyUserGroupId: A, description: "binned sftp", scopeEnumId: "DARPAN_SFTP_TENANT_GROUP",
                    host: "purge.sftp.test", username: "purge", isArchived: "Y", archivedDate: longAgo])
            upsert("darpan.reconciliation.SftpServerTenantAccess", [sftpServerId: "PB_SFTP", tenantUserGroupId: B])
        }
        ec.message.clearErrors()
    }

    @Test
    void aDryRunCountsWhatThePurgeWouldTakeAndDeletesNothing() {
        Map bin = table(run("dryRun#Retention", [tenantUserGroupId: A]))
        assertEquals([RetentionSupport.DRY_RUN, 14, 2L], [bin.status, bin.periodDays, bin.rows], "PB_OLD and PB_SFTP, at the 14-day default")
        assertEquals(1L, bin.dependentRows[NS])
        assertEquals(1L, bin.dependentRows[SFTP])
        assertTrue(exists(NS, "nsAuthConfigId", "PB_OLD") && exists(SFTP, "sftpServerId", "PB_SFTP"), "nothing deleted")
        assertTrue(dataset(A, "PB_DS_A") && dataset(B, "PB_DS_B"))
    }

    @Test
    void aConnectionPastTheWindowGoesWithItsKeptDataSettingsGrantsAndChildren() {
        Map bin = table(run("run#Retention", [tenantUserGroupId: A]))

        assertEquals([RetentionSupport.DELETED, 2L], [bin.status, bin.rows])
        assertEquals(2L, bin.dependentRows["darpan.dataset.Dataset"], "the owner's copy and the former peer's")
        assertFalse(exists(NS, "nsAuthConfigId", "PB_OLD"))
        assertFalse(dataset(A, "PB_DS_A"), "the owner's kept copy goes")
        assertFalse(dataset(B, "PB_DS_B"), "a former peer's kept copy read through it goes too")
        assertEquals(0L, count("darpan.idindex.RecordIdIndex", [connectionId: "PB_OLD", systemEnumId: "NETSUITE"]), "its ID index rows go")
        assertEquals(0L, count("darpan.reconciliation.SourceConfigEndpointAccess", [configId: "PB_OLD"]), "its endpoint settings go")
        assertEquals(0L, count("darpan.auth.ConfigTenantAccess", [configId: "PB_OLD"]), "its grants go")
        assertFalse(exists(SFTP, "sftpServerId", "PB_SFTP"))
        assertEquals(0L, count("darpan.reconciliation.SftpServerTenantAccess", [sftpServerId: "PB_SFTP"]), "an SFTP server's tenant access goes with it")

        assertTrue(dataset(A, "PB_DS_SHOP"), "another system's copy under the same id stays")
        assertTrue(dataset(A, "PB_DS_LIVE"), "a live connection's copy stays")
        ["PB_RECENT", "PB_NODATE", "PB_LIVE", "PB_B_OLD"].each { assertTrue(exists(NS, "nsAuthConfigId", it), "${it} stays") }
    }

    @Test
    void aRowTheBinNeverDatedIsNeverPurgedAtAnyWindowAndAnotherTenantsWaitsForItsOwnSweep() {
        setSetting("darpan.retention.connectionBin.days", "1")
        assertEquals(3L, table(run("run#Retention", [tenantUserGroupId: A])).rows, "PB_OLD, PB_RECENT and PB_SFTP at one day")
        assertTrue(exists(NS, "nsAuthConfigId", "PB_NODATE"), "no archivedDate: never")
        assertTrue(exists(NS, "nsAuthConfigId", "PB_B_OLD"), "another tenant's row is not this sweep's")

        assertEquals(1L, table(run("run#Retention", [tenantUserGroupId: B])).rows)
        assertFalse(exists(NS, "nsAuthConfigId", "PB_B_OLD"))
    }

    @Test
    void aConnectionWhoseKeptCopyIsRefreshingStaysForTheNextNight() {
        asSystem {
            ns("PB_LOCK", A, ago(20))
            keptCopy(A, "PB_DS_LOCK", "PB_LOCK", "NETSUITE", new Timestamp(System.currentTimeMillis() - 60_000L))
        }
        Map bin = table(run("run#Retention", [tenantUserGroupId: A]))

        assertEquals(1L, bin.dependentRows[ConnectionBinPurge.SKIPPED], "the refusal is a skip, not a failed run")
        assertTrue(exists(NS, "nsAuthConfigId", "PB_LOCK"), "kept whole: retried next night")
        assertTrue(dataset(A, "PB_DS_LOCK"))
        assertFalse(exists(NS, "nsAuthConfigId", "PB_OLD"), "the others still go")
    }

    // ------------------------------------------------------------------ fixture

    private void ns(String id, String tenant, Timestamp archivedDate) {
        upsert(NS, [nsAuthConfigId: id, companyUserGroupId: tenant, description: id, isArchived: "Y", archivedDate: archivedDate])
    }

    private void keptCopy(String t, String datasetId, String connection, String system, Timestamp refreshingSince = null) {
        Timestamp now = new Timestamp(System.currentTimeMillis())
        upsert("darpan.dataset.Dataset", [datasetId: datasetId, companyUserGroupId: t, systemEnumId: system, sourceConfigId: connection,
                optionsHash: "h-${datasetId}".toString(), statusId: "DST_ACTIVE", readRuleEnumId: "DRR_CHANGED_SINCE", idField: "id",
                stampField: "updatedAt", windowField: "createdAt", refreshingSince: refreshingSince])
        upsert("darpan.idindex.RecordIdIndex", [rowKey: "rk-${datasetId}".toString(), companyUserGroupId: t, idNorm: "1001", idRaw: "1001",
                systemCode: system, systemEnumId: system, connectionId: connection, recordKind: "ORDER", recordKey: "1001", fieldPath: "id",
                role: "OWN", lastSeenAt: now])
    }

    private static Timestamp ago(int days) { new Timestamp(System.currentTimeMillis() - days * DAY) }

    // ------------------------------------------------------------------ helpers

    /** Runs the service the way the scheduled job does: its own thread, nobody signed in. */
    private Map run(String verbNoun, Map params) {
        Map holder = [:]
        Thread worker = new Thread({
            ExecutionContext tec = Moqui.getExecutionContextFactory().getExecutionContext()
            try {
                assertNull(tec.user.userId, "the job runs as no one")
                holder.result = tec.service.sync().name("retention.RetentionServices.${verbNoun}".toString()).parameters(new LinkedHashMap(params))
                        .disableAuthz().call()
                holder.errors = new ArrayList<String>(tec.message.errors)
            } catch (Throwable t) {
                holder.failure = t
            } finally {
                tec.destroy()
            }
        } as Runnable, "retention-job")
        worker.start()
        worker.join()
        if (holder.failure) throw (Throwable) holder.failure
        assertTrue((holder.errors as List).isEmpty(), "${verbNoun}: ${holder.errors}")
        return holder.result as Map
    }

    private static Map table(Map out) { (out.tables as List<Map>).find { it.table == RetentionSupport.CONNECTION_BIN } }

    private boolean exists(String entity, String pk, String id) {
        asSystem { ec.entity.find(entity).condition(pk, id).useCache(false).count() > 0 }
    }

    private boolean dataset(String tenant, String datasetId) {
        asSystem { ec.entity.find("darpan.dataset.Dataset").condition([companyUserGroupId: tenant, datasetId: datasetId]).useCache(false).count() > 0 }
    }

    private long count(String entity, Map conditions) {
        asSystem { ec.entity.find(entity).condition(conditions).useCache(false).count() }
    }

    private void setSetting(String key, String value) {
        asSystem { ec.entity.makeValue("darpan.config.DarpanSetting").setAll([settingKey: key, settingValue: value]).createOrUpdate() }
        DarpanSettings.expire()
    }

    private void clearSetting() {
        asSystem { ec.entity.find("darpan.config.DarpanSetting").condition("settingKey", "darpan.retention.connectionBin.days").deleteAll() }
        DarpanSettings.expire()
    }

    private void upsert(String entity, Map fields) { ec.entity.makeValue(entity).setAll(fields).createOrUpdate() }

    private <T> T asSystem(Closure<T> work) {
        boolean was = ec.artifactExecution.disableAuthz()
        try { return work.call() } finally { if (!was) ec.artifactExecution.enableAuthz() }
    }
}
