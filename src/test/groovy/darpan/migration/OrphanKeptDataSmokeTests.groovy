package darpan.migration

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-420 D19: ORPHAN_KEPT_DATA drops the kept data of connections deleted before the bin, and nothing else. Kept: a
 * live connection's (its owner's and a peer's copy), a binned one's (retention's to purge), a system with no connection
 * entity to judge by. Dropped: a copy and an index-only group whose connection row is gone. A refreshing copy is skipped and
 * listed. The dry run lists and deletes nothing; a second run drops nothing more.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class OrphanKeptDataSmokeTests {
    private static final String A = "ORPHAN_A"
    private static final String B = "ORPHAN_B"
    private static final String SERVICE = "migration.MigrationServices.migrate#OrphanKeptData"
    private static final String NS = "darpan.reconciliation.NsAuthConfig"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "orphan-kept-data")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/DarpanSystemSourceSeedData.xml",
                "component://darpan/data/DatasetSeedData.xml", "component://darpan/data/SourceSystemConnectorSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem {
            [A, B].each { upsert("moqui.security.UserGroup", [userGroupId: it, description: it, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]) }
            upsert("moqui.basic.Enumeration", [enumId: "ORPHAN_TEST_SYS", description: "a system with no connector", enumTypeId: "DarpanSystemSource"])
        }
    }

    @AfterAll
    void cleanup() { ReconciliationSmokeTestSupport.cleanupMoqui(ec) }

    @BeforeEach
    void seed() {
        asSystem {
            ["darpan.idindex.RecordIdIndex", "darpan.idindex.RecordIdIndexCursor", "darpan.idindex.RecordIdIndexDrop", "darpan.dataset.DatasetRead",
             "darpan.dataset.Dataset"].each { ec.entity.find(it).condition("companyUserGroupId", "in", [A, B]).deleteAll() }
            ec.entity.find(NS).condition("nsAuthConfigId", "in", ["OK_NS", "BIN_NS"]).deleteAll()
            upsert(NS, [nsAuthConfigId: "OK_NS", companyUserGroupId: A, description: "live"])
            upsert(NS, [nsAuthConfigId: "BIN_NS", companyUserGroupId: A, description: "binned", isArchived: "Y",
                    archivedDate: new Timestamp(System.currentTimeMillis() - 86_400_000L)])
            keptCopy(A, "OD_OK", "OK_NS", "NETSUITE")
            keptCopy(B, "OD_OK_PEER", "OK_NS", "NETSUITE")      // a peer's copy names its owner's live connection
            keptCopy(A, "OD_BIN", "BIN_NS", "NETSUITE")
            keptCopy(A, "OD_GONE", "GONE_NS", "NETSUITE")
            keptCopy(A, "OD_LOCK", "GONE_LOCK", "NETSUITE", new Timestamp(System.currentTimeMillis() - 60_000L))
            keptCopy(A, "OD_UNKNOWN", "X1", "ORPHAN_TEST_SYS")
            index(A, "OD_IDX_ONLY", "GONE_IDX", "NETSUITE")      // ID index rows with no kept copy
        }
        ec.message.clearErrors()
    }

    @Test
    void theDryRunListsTheOrphansAndDeletesNothing() {
        Map out = call(true)
        List<String> messages = out.messages as List<String>
        ["GONE_NS", "GONE_LOCK", "GONE_IDX"].each { String c -> assertTrue(messages.any { it.startsWith("Would drop ${A} NETSUITE ${c} ".toString()) }, "${c}: ${messages}") }
        ["OK_NS", "BIN_NS"].each { String c -> assertFalse(messages.any { it.contains(" ${c} ".toString()) }, "${c} has its row: not listed") }
        assertTrue(messages.any { it.startsWith("Kept: ${A} ORPHAN_TEST_SYS X1".toString()) })
        ["OD_OK", "OD_BIN", "OD_GONE", "OD_LOCK", "OD_UNKNOWN"].each { assertTrue(dataset(A, it), "${it} still there") }
        assertEquals(1L, indexRows(A, "GONE_IDX"))
    }

    @Test
    void aRunDropsOnlyTheOrphansSkipsARefreshingCopyAndASecondRunDropsNothingMore() {
        Map out = call(false)
        List<String> messages = out.messages as List<String>

        assertFalse(dataset(A, "OD_GONE"), "a deleted connection's copy goes")
        assertEquals(0L, indexRows(A, "GONE_NS"), "with its index rows")
        assertEquals(0L, indexRows(A, "GONE_IDX"), "an index-only group goes too")
        assertTrue(dataset(A, "OD_OK") && dataset(B, "OD_OK_PEER"), "a live connection's copies stay, the peer's too")
        assertTrue(dataset(A, "OD_BIN"), "a binned connection is retention's to purge")
        assertTrue(dataset(A, "OD_UNKNOWN"), "a system with no connection entity is never judged")
        assertTrue(dataset(A, "OD_LOCK"), "a refreshing copy is skipped")
        assertTrue(messages.any { it.startsWith("Skipped ${A} NETSUITE GONE_LOCK ".toString()) }, "${messages}")
        assertFalse(ec.message.hasError(), "a skip is not a failed migration: ${ec.message.errorsString}")

        Map again = call(false)
        assertFalse((again.messages as List<String>).any { it.startsWith("Dropped ${A} ".toString()) }, "idempotent: nothing more to drop")
        assertTrue((messages).any { it.startsWith("Dropped ${A} NETSUITE GONE_NS ".toString()) }, "the first run listed what it dropped: ${messages}")
        assertTrue((again.messages as List<String>).any { it.startsWith("Skipped ${A} NETSUITE GONE_LOCK ".toString()) }, "the skipped one waits for a later run")
    }

    // ------------------------------------------------------------------ helpers

    private Map call(boolean dryRun) {
        Map out = (Map) ec.service.sync().name(SERVICE).parameters([dryRun: dryRun]).disableAuthz().call()
        assertTrue(out.ok as boolean, "${out.errors}")
        return out
    }

    private void keptCopy(String t, String datasetId, String connection, String system, Timestamp refreshingSince = null) {
        upsert("darpan.dataset.Dataset", [datasetId: datasetId, companyUserGroupId: t, systemEnumId: system, sourceConfigId: connection,
                optionsHash: "h-${datasetId}".toString(), statusId: "DST_ACTIVE", readRuleEnumId: "DRR_CHANGED_SINCE", idField: "id",
                stampField: "updatedAt", windowField: "createdAt", refreshingSince: refreshingSince])
        index(t, "rk-${datasetId}".toString(), connection, system)
    }

    private void index(String t, String rowKey, String connection, String system) {
        upsert("darpan.idindex.RecordIdIndex", [rowKey: rowKey, companyUserGroupId: t, idNorm: "1001", idRaw: "1001", systemCode: system,
                systemEnumId: system, connectionId: connection, recordKind: "ORDER", recordKey: "1001", fieldPath: "id", role: "OWN",
                lastSeenAt: new Timestamp(System.currentTimeMillis())])
    }

    private boolean dataset(String t, String datasetId) {
        asSystem { ec.entity.find("darpan.dataset.Dataset").condition([companyUserGroupId: t, datasetId: datasetId]).useCache(false).count() > 0 }
    }

    private long indexRows(String t, String connection) {
        asSystem { ec.entity.find("darpan.idindex.RecordIdIndex").condition([companyUserGroupId: t, connectionId: connection]).useCache(false).count() }
    }

    private void upsert(String entity, Map fields) { ec.entity.makeValue(entity).setAll(fields).createOrUpdate() }

    private <T> T asSystem(Closure<T> work) {
        boolean was = ec.artifactExecution.disableAuthz()
        try { return work.call() } finally { if (!was) ec.artifactExecution.enableAuthz() }
    }
}
