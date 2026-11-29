package darpan.facade.settings

import darpan.facade.common.TenantAccessSupport
import darpan.facade.reconciliation.AutomationSourceOptionsSupport
import darpan.reconciliation.automation.SftpAutomationSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ArtifactExecutionInfo
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-420 (OC-420): an SFTP server, which could not be deleted before, now goes to the bin like every connection.
 * Owner only; never while another tenant still has access to it; a binned server cannot be run, picked, saved or binned
 * again, lists only under Show archived and in the CLI's masked bin list, and only its owner restores it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class SftpServerBinSmokeTests {
    private static final String OWNER = "KREWE"
    private static final String STRANGER = "SFTP_BIN_STRANGER"
    private static final String TEST_USER_ID = "TEST_CUSTOMER_USER"
    private static final Timestamp TEST_FROM_DATE = Timestamp.valueOf("2026-04-23 00:00:00")
    private static final String SERVER = "darpan.reconciliation.SftpServer"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "sftp-server-bin")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        ReconciliationSmokeTestSupport.seedSftpServerFixtures(ec)   // the scope enums
        seedTenant(STRANGER)
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void resetState() {
        ec.message.clearErrors()
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, OWNER)
    }

    @Test
    void theOwnerBinsAServerAndRestoreBringsItBack() {
        seedServer("BIN_SFTP_OWN")

        Map<String, Object> result = call("delete", "BIN_SFTP_OWN")

        assertTrue(result.ok as boolean, "${result.errors}")
        assertTrue(result.binned as boolean)
        assertEquals("BIN_SFTP_OWN", result.deletedSftpServerId)
        def binned = find("BIN_SFTP_OWN")
        assertEquals("Y", binned.isArchived, "binned, not deleted")
        assertNotNull(binned.archivedDate)
        assertEquals("krewe-user", binned.username, "kept whole for a restore")

        Map<String, Object> restored = call("restore", "BIN_SFTP_OWN")

        assertTrue(restored.ok as boolean, "${restored.errors}")
        assertTrue(restored.restored as boolean)
        assertEquals("N", find("BIN_SFTP_OWN").isArchived)
        assertNull(find("BIN_SFTP_OWN").archivedDate, "retention can never take a restored server")
    }

    @Test
    void aBinnedServerIsGoneFromEveryRunPickerAndSave() {
        seedServer("BIN_SFTP_GONE")
        assertTrue(call("delete", "BIN_SFTP_GONE").ok as boolean)

        assertEquals(["SFTP server 'BIN_SFTP_GONE' was not found."], call("delete", "BIN_SFTP_GONE").errors,
                "binning again would push its window out")
        ec.message.clearErrors()

        // Run gate: an automation run answers as for a missing server.
        IllegalArgumentException run = assertThrows(IllegalArgumentException) {
            SftpAutomationSupport.loadSftpServerForRun(ec, "BIN_SFTP_GONE", [runTenantUserGroupId: OWNER], "File 1 source")
        }
        assertEquals("SFTP Server BIN_SFTP_GONE not found for File 1 source", run.message)
        // Picker.
        assertFalse(AutomationSourceOptionsSupport.listSftpServerOptions(ec)*.sftpServerId.contains("BIN_SFTP_GONE"))
        // Save: Restore is the only way back.
        Map<String, Object> saved = (Map<String, Object>) ec.service.sync().name("facade.SettingsFacadeServices.save#SftpServer")
                .parameters([sftpServerId: "BIN_SFTP_GONE", host: "krewe.sftp.test", username: "krewe-user", password: "pw-" + "new"])
                .disableAuthz().call()
        assertEquals(["SFTP server 'BIN_SFTP_GONE' was not found."], saved.errors)
        assertEquals("Y", find("BIN_SFTP_GONE").isArchived)
        ec.message.clearErrors()

        // Lists: only under Show archived, and in the CLI's masked bin list.
        assertFalse(list(false).servers*.sftpServerId.contains("BIN_SFTP_GONE"))
        assertEquals("Y", (list(true).servers.find { it.sftpServerId == "BIN_SFTP_GONE" } as Map)?.isArchived)
        Map entry = ((List<Map>) ec.service.sync().name("facade.SettingsFacadeServices.list#BinnedConnections")
                .disableAuthz().call().connections).find { it.connectionId == "BIN_SFTP_GONE" } as Map
        assertEquals([connectionType: "SFTP_SERVER", name: "BIN_SFTP_GONE", restoreMethod: "facade.SettingsFacadeServices.restore#SftpServer"],
                entry.subMap(["connectionType", "name", "restoreMethod"]))
        assertEquals(["archivedDate", "connectionId", "connectionType", "name", "restoreMethod"], (entry.keySet() as List).sort())
    }

    @Test
    void aServerAnotherTenantCanStillUseStays() {
        seedServer("BIN_SFTP_SHARED", "DARPAN_SFTP_TENANT_GROUP")
        upsert("darpan.reconciliation.SftpServerTenantAccess", [sftpServerId: "BIN_SFTP_SHARED", tenantUserGroupId: STRANGER], [:])

        Map<String, Object> result = call("delete", "BIN_SFTP_SHARED")

        assertEquals(["SFTP server 'BIN_SFTP_SHARED' is shared with other tenants, so it stays while they can use it."], result.errors)
        assertNull(find("BIN_SFTP_SHARED").isArchived)
    }

    @Test
    void aStrangerCanNeitherBinNorRestoreNorTellAForeignServerFromAMissingOne() {
        seedServer("BIN_SFTP_FOREIGN")
        seedServer("BIN_SFTP_FOREIGN_BINNED")
        assertTrue(call("delete", "BIN_SFTP_FOREIGN_BINNED").ok as boolean)
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, STRANGER)

        assertEquals(["SFTP server 'BIN_SFTP_FOREIGN' was not found."], call("delete", "BIN_SFTP_FOREIGN").errors)
        ec.message.clearErrors()
        assertEquals(["SFTP server 'BIN_SFTP_NEVER' was not found."], call("delete", "BIN_SFTP_NEVER").errors)
        ec.message.clearErrors()
        assertEquals(["SFTP server 'BIN_SFTP_FOREIGN_BINNED' was not found in the bin."], call("restore", "BIN_SFTP_FOREIGN_BINNED").errors)
        ec.message.clearErrors()
        assertEquals(["SFTP server 'BIN_SFTP_NEVER' was not found in the bin."], call("restore", "BIN_SFTP_NEVER").errors)
        ec.message.clearErrors()
        assertFalse(((List<Map>) ec.service.sync().name("facade.SettingsFacadeServices.list#BinnedConnections")
                .disableAuthz().call().connections)*.connectionId.contains("BIN_SFTP_FOREIGN_BINNED"), "only the owner sees its bin")

        assertNull(find("BIN_SFTP_FOREIGN").isArchived)
        assertEquals("Y", find("BIN_SFTP_FOREIGN_BINNED").isArchived)
    }

    private Map<String, Object> call(String verb, String sftpServerId) {
        return (Map<String, Object>) ec.service.sync().name("facade.SettingsFacadeServices.${verb}#SftpServer".toString())
                .parameters([sftpServerId: sftpServerId]).disableAuthz().call()
    }

    private Map<String, Object> list(boolean includeArchived) {
        return (Map<String, Object>) ec.service.sync().name("facade.SettingsFacadeServices.list#SftpServers")
                .parameters([includeArchived: includeArchived, pageSize: 200]).disableAuthz().call()
    }

    private def find(String sftpServerId) {
        return ec.entity.find(SERVER).condition("sftpServerId", sftpServerId).disableAuthz().useCache(false).one()
    }

    private void seedServer(String id, String scopeEnumId = "DARPAN_SFTP_TENANT") {
        upsert(SERVER, [sftpServerId: id], [description: id, companyUserGroupId: OWNER, createdByUserId: TEST_USER_ID,
                scopeEnumId: scopeEnumId, host: "krewe.sftp.test", port: 22, username: "krewe-user", password: "pw-" + "krewe"])
    }

    private void seedTenant(String tenantId) {
        upsert("moqui.security.UserGroup", [userGroupId: tenantId],
                [description: tenantId, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
        upsert("moqui.security.UserGroupMember", [userGroupId: tenantId, userId: TEST_USER_ID, fromDate: TEST_FROM_DATE], [:])
        upsert(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME, [tenantUserGroupId: tenantId,
                userId: TEST_USER_ID, permissionUserGroupId: TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID,
                fromDate: TEST_FROM_DATE], [:])
    }

    private void upsert(String entityName, Map<String, Object> pkFields, Map<String, Object> fields) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        ArtifactExecutionInfo aei = ec.artifactExecution.push("seedSftpBinFixtures", ArtifactExecutionInfo.AT_OTHER,
                ArtifactExecutionInfo.AUTHZA_ALL, false)
        ec.artifactExecution.setAnonymousAuthorizedAll()
        try {
            if (ec.entity.find(entityName).condition(pkFields).disableAuthz().useCache(false).one() != null) return
            ReconciliationSmokeTestSupport.insertEntityDirect(ec, entityName, pkFields + fields)
        } finally {
            ec.artifactExecution.pop(aei)
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
