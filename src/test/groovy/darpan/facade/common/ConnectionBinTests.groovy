package darpan.facade.common

import darpan.reconciliation.support.FakeEntityFacade
import darpan.reconciliation.support.FakeTenantEc
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-420 (OC-420): the connection bin's one rule set, on the NetSuite account entity (the others share it). */
class ConnectionBinTests {
    private static final String NS = "darpan.reconciliation.NsAuthConfig"
    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String SFTP = "darpan.reconciliation.SftpServer"
    private static final String SHOPIFY = "darpan.shopify.ShopifyAuthConfig"
    private static final String HOTWAX = "darpan.hotwax.HotWaxOmsRestSourceConfig"
    private static final String DATABASE = "darpan.database.DatabaseSourceConfig"
    private static final List<String> NS_SYSTEMS = ["NETSUITE"]

    @AfterEach
    void forgetTenantOverrides() { TenantAccessSupport.resetForTests() }

    @Test
    void onlyAYFlagIsBinned() {
        assertTrue(ConnectionBin.isBinned([isArchived: "Y"]))
        assertFalse(ConnectionBin.isBinned([isArchived: "N"]))
        assertFalse(ConnectionBin.isBinned([isArchived: null]))
        assertFalse(ConnectionBin.isBinned([nsAuthConfigId: "NS1"]), "a row without the field (an entity not yet migrated) is not binned")
        assertFalse(ConnectionBin.isBinned(null))
    }

    @Test
    void aBinnedConnectionIsUsableByNobodyAndListsOnlyOnRequest() {
        FakeEntityFacade entity = new FakeEntityFacade()
        entity.table(NS, [[nsAuthConfigId: "NS1", companyUserGroupId: "KREWE", description: "Live"] as Map,
                          [nsAuthConfigId: "NS2", companyUserGroupId: "KREWE", description: "Binned", isArchived: "Y"] as Map])
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)
        String type = SharedConfigAccessSupport.CONFIG_TYPE_NS_AUTH

        assertTrue(SharedConfigAccessSupport.canActiveTenantUseConfig(ec, type, entity.rows(NS)[0]))
        assertFalse(SharedConfigAccessSupport.canActiveTenantUseConfig(ec, type, entity.rows(NS)[1]), "not even its owner may use it")
        assertEquals(["NS1"], SharedConfigAccessSupport.listAccessibleConfigRows(ec, type)*.nsAuthConfigId)
        assertEquals(["NS2", "NS1"], SharedConfigAccessSupport.listAccessibleConfigRows(ec, type, true)*.nsAuthConfigId)
    }

    @Test
    void binAndRestoreArePinnedToTheOwnerTenant() {
        FakeEntityFacade entity = new FakeEntityFacade()
        entity.table(NS, [[nsAuthConfigId: "NS9", companyUserGroupId: "GORJANA"] as Map])
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertFalse(ConnectionBin.binRow(ec, NS, "nsAuthConfigId", "NS9", "KREWE"), "another tenant's row is never binned")
        assertNull(entity.rows(NS)[0].isArchived)

        assertTrue(ConnectionBin.binRow(ec, NS, "nsAuthConfigId", "NS9", "GORJANA"))
        assertEquals("Y", entity.rows(NS)[0].isArchived)
        assertTrue(entity.rows(NS)[0].archivedDate != null)

        assertTrue(ConnectionBin.binRow(ec, NS, "nsAuthConfigId", "NS9", "GORJANA", false))
        assertEquals("N", entity.rows(NS)[0].isArchived)
        assertNull(entity.rows(NS)[0].archivedDate, "a restore clears the date, so retention can never take it")
    }

    @Test
    void binningPausesTheTenantsLiveAutomationsThatReadItAndRestoreLeavesThemPaused() {
        FakeEntityFacade entity = automationsOn(new FakeEntityFacade())
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        List<String> paused = ConnectionBin.binConnection(ec, NS, "nsAuthConfigId", "NS1", "KREWE", NS_SYSTEMS, "sftpServerId")

        assertEquals(["A_RULESET", "A_SOURCE"], paused, "through a compare source and through an automation source")
        Map<String, Object> active = entity.rows(AUTOMATION).collectEntries { [(it.automationId): it.isActive] }
        assertEquals([A_RULESET: "N", A_SOURCE: "N", A_ARCHIVED: "Y", A_OTHER_SYSTEM: "Y", B_SAME_ID: "Y"], active,
                "an archived automation, one on another system's same id and another tenant's are untouched")
        assertEquals("Y", entity.rows(NS)[0].isArchived)
        assertEquals([], ec.message.errors)

        ConnectionBin.binRow(ec, NS, "nsAuthConfigId", "NS1", "KREWE", false)
        assertEquals("N", entity.rows(AUTOMATION).find { it.automationId == "A_RULESET" }.isActive, "a restore never resumes")
    }

    @Test
    void aConnectionThatFeedsAnAuditIsNeverBinned() {
        FakeEntityFacade entity = automationsOn(new FakeEntityFacade())
        auditOver(entity, "AUD1", "Month close", "A_RULESET")
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertNull(ConnectionBin.binConnection(ec, NS, "nsAuthConfigId", "NS1", "KREWE", NS_SYSTEMS, "sftpServerId"))

        assertEquals(["This connection feeds audit Month close; take it out of the audit first."], ec.message.errors)
        assertNull(entity.rows(NS)[0].isArchived, "refused: not binned")
        assertEquals("Y", entity.rows(AUTOMATION).find { it.automationId == "A_SOURCE" }.isActive, "refused: nothing paused")
    }

    @Test
    void aConnectionThatFeedsTwoAuditsNamesBoth() {
        FakeEntityFacade entity = automationsOn(new FakeEntityFacade())
        auditOver(entity, "AUD1", "Month close", "A_RULESET")
        auditOver(entity, "AUD2", "Daily orders", "A_SOURCE")
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertNull(ConnectionBin.binConnection(ec, NS, "nsAuthConfigId", "NS1", "KREWE", NS_SYSTEMS, "sftpServerId"))
        assertEquals(["This connection feeds audits Daily orders and Month close; take it out of those audits first."], ec.message.errors)
    }

    @Test
    void binningAnSftpServerPausesTheAutomationsWhoseSourcesReadIt() {
        FakeEntityFacade entity = sftpAutomationsOn(new FakeEntityFacade())
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertEquals(["S_A"], ConnectionBin.binConnection(ec, SFTP, "sftpServerId", "SF1", "KREWE", [], "sftpServerId"))

        assertEquals([S_A: "N", S_OTHER_SERVER: "Y", SB_SAME_ID: "Y"], entity.rows(AUTOMATION).collectEntries { [(it.automationId): it.isActive] },
                "another server's automation and another tenant's on the same id are untouched")
        assertEquals("Y", entity.rows(SFTP)[0].isArchived)
    }

    @Test
    void anSftpServerThatFeedsAnAuditIsNeverBinned() {
        FakeEntityFacade entity = sftpAutomationsOn(new FakeEntityFacade())
        auditOver(entity, "AUD1", "Month close", "S_A")
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertNull(ConnectionBin.binConnection(ec, SFTP, "sftpServerId", "SF1", "KREWE", [], "sftpServerId"))

        assertEquals(["This connection feeds audit Month close; take it out of the audit first."], ec.message.errors)
        assertNull(entity.rows(SFTP)[0].isArchived)
        assertEquals("Y", entity.rows(AUTOMATION).find { it.automationId == "S_A" }.isActive, "refused: nothing paused")
    }

    @Test
    void anSftpServerThatFeedsTwoAuditsNamesBoth() {
        FakeEntityFacade entity = sftpAutomationsOn(new FakeEntityFacade())
        entity.rows("darpan.reconciliation.ReconciliationAutomationSource") <<
                ([automationId: "S_B", fileSide: "FILE_1", sftpServerId: "SF1", companyUserGroupId: "KREWE"] as Map)
        entity.rows(AUTOMATION) << ([automationId: "S_B", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map)
        auditOver(entity, "AUD1", "Month close", "S_A")
        auditOver(entity, "AUD2", "Daily orders", "S_B")
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertNull(ConnectionBin.binConnection(ec, SFTP, "sftpServerId", "SF1", "KREWE", [], "sftpServerId"))
        assertEquals(["This connection feeds audits Daily orders and Month close; take it out of those audits first."], ec.message.errors)
    }

    @Test
    void aShopifyStoreThatFeedsAnAuditIsNeverBinnedAndTwoAuditsAreBothNamed() {
        FakeEntityFacade entity = automationsOn(new FakeEntityFacade())
        entity.table(SHOPIFY, [[shopifyAuthConfigId: "NS1", companyUserGroupId: "KREWE", shopApiUrl: "https://s.myshopify.com", apiVersion: "2026-01"] as Map])
        auditOver(entity, "AUD1", "Month close", "A_OTHER_SYSTEM")   // read through a SHOPIFY compare source on the same id
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertNull(ConnectionBin.binConnection(ec, SHOPIFY, "shopifyAuthConfigId", "NS1", "KREWE", ["SHOPIFY"]))
        assertEquals(["This connection feeds audit Month close; take it out of the audit first."], ec.message.errors)
        assertNull(entity.rows(SHOPIFY)[0].isArchived)

        // A second automation reading the store through its own SHOPIFY compare source, in a second audit.
        entity.rows("darpan.rule.RuleSetCompareSource") << ([compareScopeId: "CS3", fileSide: "FILE_2", systemEnumId: "SHOPIFY",
                sourceConfigId: "NS1", companyUserGroupId: "KREWE"] as Map)
        entity.rows("darpan.rule.RuleSetCompareScope") << ([compareScopeId: "CS3", ruleSetId: "RS3", companyUserGroupId: "KREWE"] as Map)
        entity.rows(AUTOMATION) << ([automationId: "A_SHOP2", savedRunId: "RS3", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map)
        auditOver(entity, "AUD2", "Daily orders", "A_SHOP2")
        def again = FakeTenantEc.ec("U1", "KREWE", entity)   // a fresh request: the stub keeps its errors
        assertNull(ConnectionBin.binConnection(again, SHOPIFY, "shopifyAuthConfigId", "NS1", "KREWE", ["SHOPIFY"]))
        assertEquals(["This connection feeds audits Daily orders and Month close; take it out of those audits first."], again.message.errors)
    }

    @Test
    void binningAShopifyStorePausesOnlyTheAutomationsReadingItThroughAShopifySource() {
        FakeEntityFacade entity = automationsOn(new FakeEntityFacade())
        entity.table(SHOPIFY, [[shopifyAuthConfigId: "NS1", companyUserGroupId: "KREWE", shopApiUrl: "https://s.myshopify.com", apiVersion: "2026-01"] as Map])
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertEquals(["A_OTHER_SYSTEM"], ConnectionBin.binConnection(ec, SHOPIFY, "shopifyAuthConfigId", "NS1", "KREWE", ["SHOPIFY"]),
                "the SHOPIFY compare source on the same id; the NetSuite one and the SFTP source are another connection's")
        assertEquals("Y", entity.rows(SHOPIFY)[0].isArchived)
        assertNull(entity.rows(NS)[0].isArchived, "the NetSuite profile with the same id is another connection, untouched")
        assertEquals("Y", entity.rows(AUTOMATION).find { it.automationId == "A_RULESET" }.isActive)
    }

    @Test
    void aHotWaxConfigThatFeedsAnAuditIsNeverBinnedTwoAuditsAreNamedAndOtherwiseItPausesItsReaders() {
        FakeEntityFacade entity = automationsOn(new FakeEntityFacade())
        entity.rows("darpan.rule.RuleSetCompareSource") << ([compareScopeId: "CS4", fileSide: "FILE_2", systemEnumId: "OMS_GQL",
                sourceConfigId: "NS1", companyUserGroupId: "KREWE"] as Map)
        entity.rows("darpan.rule.RuleSetCompareScope") << ([compareScopeId: "CS4", ruleSetId: "RS4", companyUserGroupId: "KREWE"] as Map)
        entity.rows(AUTOMATION) << ([automationId: "A_OMS", savedRunId: "RS4", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map)
        entity.table(HOTWAX, [[omsRestSourceConfigId: "NS1", companyUserGroupId: "KREWE", baseUrl: "https://oms.example"] as Map])
        List<String> omsSystems = ["OMS_GQL", "OMS_ORDER_ITEMS_GQL"]

        auditOver(entity, "AUD1", "Month close", "A_OMS")
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)
        assertNull(ConnectionBin.binConnection(ec, HOTWAX, "omsRestSourceConfigId", "NS1", "KREWE", omsSystems))
        assertEquals(["This connection feeds audit Month close; take it out of the audit first."], ec.message.errors)

        entity.rows("darpan.rule.RuleSetCompareSource") << ([compareScopeId: "CS5", fileSide: "FILE_1", systemEnumId: "OMS_ORDER_ITEMS_GQL",
                sourceConfigId: "NS1", companyUserGroupId: "KREWE"] as Map)
        entity.rows("darpan.rule.RuleSetCompareScope") << ([compareScopeId: "CS5", ruleSetId: "RS5", companyUserGroupId: "KREWE"] as Map)
        entity.rows(AUTOMATION) << ([automationId: "A_OMS2", savedRunId: "RS5", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map)
        auditOver(entity, "AUD2", "Daily orders", "A_OMS2")
        def twice = FakeTenantEc.ec("U1", "KREWE", entity)
        assertNull(ConnectionBin.binConnection(twice, HOTWAX, "omsRestSourceConfigId", "NS1", "KREWE", omsSystems))
        assertEquals(["This connection feeds audits Daily orders and Month close; take it out of those audits first."], twice.message.errors)
        assertNull(entity.rows(HOTWAX)[0].isArchived, "refused: not binned")

        entity.table("darpan.audit.AuditCheck", [])   // out of every audit
        def free = FakeTenantEc.ec("U1", "KREWE", entity)
        assertEquals(["A_OMS", "A_OMS2"], ConnectionBin.binConnection(free, HOTWAX, "omsRestSourceConfigId", "NS1", "KREWE", omsSystems),
                "the automations reading it through an OMS compare source; the NetSuite and Shopify ones on the same id are other connections'")
        assertEquals("Y", entity.rows(HOTWAX)[0].isArchived)
    }

    /**
     * A database connection is binned only once no query uses it, so nothing reads it: its bin names no system, and an
     * automation reading a database QUERY whose id equals the connection's (per-entity sequences) is never paused.
     */
    @Test
    void binningADatabaseConnectionPausesNothingEvenWhenAQueryHasTheSameId() {
        FakeEntityFacade entity = new FakeEntityFacade()
        entity.table(DATABASE, [[databaseSourceConfigId: "D1", companyUserGroupId: "KREWE", host: "h", databaseName: "d", username: "u"] as Map])
        entity.table("darpan.rule.RuleSetCompareSource", [[compareScopeId: "CSD", fileSide: "FILE_1", systemEnumId: "DATABASE", sourceConfigId: "D1",
                companyUserGroupId: "KREWE"] as Map])
        entity.table("darpan.rule.RuleSetCompareScope", [[compareScopeId: "CSD", ruleSetId: "RSD", companyUserGroupId: "KREWE"] as Map])
        entity.table("darpan.reconciliation.ReconciliationAutomationSource", [[automationId: "A_DBQ", fileSide: "FILE_2", databaseSourceQueryId: "D1",
                companyUserGroupId: "KREWE"] as Map])
        entity.table(AUTOMATION, [[automationId: "A_DB", savedRunId: "RSD", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map,
                                  [automationId: "A_DBQ", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map])
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        assertEquals([], ConnectionBin.binConnection(ec, DATABASE, "databaseSourceConfigId", "D1", "KREWE", []))
        assertEquals(["Y", "Y"], entity.rows(AUTOMATION)*.isActive, "query D1's automations are another connection's")
        assertEquals("Y", entity.rows(DATABASE)[0].isArchived)
    }

    @Test
    void theBinnedListShowsOnlyTheTenantsBinnedConnectionsAndNoCredential() {
        FakeEntityFacade entity = new FakeEntityFacade()
        java.sql.Timestamp older = java.sql.Timestamp.valueOf("2026-11-20 10:00:00")
        java.sql.Timestamp newer = java.sql.Timestamp.valueOf("2026-11-28 10:00:00")
        Map<String, Object> secrets = [username: "svc-user", password: "pw-" + "x1", apiToken: "tok-" + "x2",
                                       privateKeyPem: "pem-" + "x3", clientId: "cid-x4", certId: "cert-x5", tokenUrl: "https://t.example/x6"]
        entity.table(NS, [
                ([nsAuthConfigId: "NS_LIVE", companyUserGroupId: "KREWE", description: "Live"] + secrets) as Map,
                ([nsAuthConfigId: "NS_OLD", companyUserGroupId: "KREWE", description: "Old", isArchived: "Y", archivedDate: older] + secrets) as Map,
                ([nsAuthConfigId: "NS_NEW", companyUserGroupId: "KREWE", description: "New", isArchived: "Y", archivedDate: newer] + secrets) as Map,
                ([nsAuthConfigId: "NS_THEIRS", companyUserGroupId: "GORJANA", description: "Theirs", isArchived: "Y", archivedDate: newer] + secrets) as Map,
        ])
        def ec = FakeTenantEc.ec("U1", "KREWE", entity)

        List<Map<String, Object>> binned = ConnectionBin.listBinned(ec, "KREWE")

        assertEquals(["NS_NEW", "NS_OLD"], binned*.connectionId, "own binned only, newest first")
        assertEquals([connectionType: "NETSUITE_AUTH", connectionId: "NS_NEW", name: "New", archivedDate: newer,
                      restoreMethod: "facade.SettingsFacadeServices.restore#NsAuthConfig"], binned[0])
        binned.each { Map<String, Object> e ->
            assertEquals(ConnectionBin.LISTED_FIELDS as Set, e.keySet(), "exactly the masked fields")
            assertFalse(e.values().any { v -> secrets.values().contains(v) }, "no credential value: ${e}")
        }
        assertEquals([], ConnectionBin.listBinned(ec, null))
    }

    @Test
    void theBinnedListNamesNoCredentialAndEveryRestoreIsOnTheCli() {
        ConnectionBin.LISTED_FIELDS.each { String f ->
            assertFalse((f =~ /(?i)password|token|secret|key|pem|cert|client|user/).find(), "a credential-like field: ${f}")
        }
        // A restore on the published API is on the CLI (database-darpan is not on that API yet).
        Set<String> published = java.nio.file.Files.readAllLines(darpan.reconciliation.support.ReconciliationSmokeTestSupport.resolveBackendRoot()
                .resolve("runtime/component/darpan/docs/api-contract/methods.txt")).collect { it.trim() } as Set
        ConnectionBin.CONNECTIONS.each { Map<String, Object> c ->
            if (published.contains(c.restoreMethod)) assertTrue(CliMethodAllowlist.ALLOWED.contains(c.restoreMethod), "the CLI can restore what it lists: ${c.restoreMethod}")
            assertFalse(((c.name as String) =~ /(?i)password|token|secret|key|pem|cert|client|user/).find(), "${c.type} names a connection by ${c.name}")
        }
        assertTrue(CliMethodAllowlist.ALLOWED.contains("facade.SettingsFacadeServices.list#BinnedConnections"))
    }

    /** NS1 (KREWE), read by: A_RULESET via a rule-set run's compare source, A_SOURCE via an automation source, plus three
     *  automations the bin must not touch. */
    private static FakeEntityFacade automationsOn(FakeEntityFacade entity) {
        entity.table(NS, [[nsAuthConfigId: "NS1", companyUserGroupId: "KREWE"] as Map])
        entity.table("darpan.rule.RuleSetCompareSource", [
                [compareScopeId: "CS1", fileSide: "FILE_1", systemEnumId: "NETSUITE", sourceConfigId: "NS1", companyUserGroupId: "KREWE"] as Map,
                [compareScopeId: "CS2", fileSide: "FILE_1", systemEnumId: "SHOPIFY", sourceConfigId: "NS1", companyUserGroupId: "KREWE"] as Map,
                [compareScopeId: "CSB", fileSide: "FILE_1", systemEnumId: "NETSUITE", sourceConfigId: "NS1", companyUserGroupId: "GORJANA"] as Map,
        ])
        entity.table("darpan.rule.RuleSetCompareScope", [
                [compareScopeId: "CS1", ruleSetId: "RS1", companyUserGroupId: "KREWE"] as Map,
                [compareScopeId: "CS2", ruleSetId: "RS2", companyUserGroupId: "KREWE"] as Map,
                [compareScopeId: "CSB", ruleSetId: "RSB", companyUserGroupId: "GORJANA"] as Map,
        ])
        entity.table("darpan.reconciliation.ReconciliationAutomationSource", [
                [automationId: "A_SOURCE", fileSide: "FILE_2", sftpServerId: "NS1", companyUserGroupId: "KREWE"] as Map,
        ])
        entity.table(AUTOMATION, [
                [automationId: "A_RULESET", savedRunId: "RS1", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map,
                [automationId: "A_SOURCE", savedRunId: "RSX", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map,
                [automationId: "A_ARCHIVED", savedRunId: "RS1", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "Y"] as Map,
                [automationId: "A_OTHER_SYSTEM", savedRunId: "RS2", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map,
                [automationId: "B_SAME_ID", savedRunId: "RSB", companyUserGroupId: "GORJANA", isActive: "Y", isArchived: "N"] as Map,
        ])
        return entity
    }

    /** SF1 (KREWE), read through an automation source by S_A; S_OTHER_SERVER reads SF2; GORJANA's SB_SAME_ID names SF1. */
    private static FakeEntityFacade sftpAutomationsOn(FakeEntityFacade entity) {
        entity.table(SFTP, [[sftpServerId: "SF1", companyUserGroupId: "KREWE", host: "h", username: "u"] as Map])
        entity.table("darpan.reconciliation.ReconciliationAutomationSource", [
                [automationId: "S_A", fileSide: "FILE_1", sftpServerId: "SF1", companyUserGroupId: "KREWE"] as Map,
                [automationId: "S_OTHER_SERVER", fileSide: "FILE_1", sftpServerId: "SF2", companyUserGroupId: "KREWE"] as Map,
                [automationId: "SB_SAME_ID", fileSide: "FILE_1", sftpServerId: "SF1", companyUserGroupId: "GORJANA"] as Map,
        ])
        entity.table(AUTOMATION, [
                [automationId: "S_A", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map,
                [automationId: "S_OTHER_SERVER", companyUserGroupId: "KREWE", isActive: "Y", isArchived: "N"] as Map,
                [automationId: "SB_SAME_ID", companyUserGroupId: "GORJANA", isActive: "Y", isArchived: "N"] as Map,
        ])
        return entity
    }

    private static void auditOver(FakeEntityFacade entity, String auditId, String auditName, String automationId) {
        String checkId = "${auditId}_C".toString()
        String statementId = "${auditId}_S".toString()
        (entity.rows("darpan.audit.AuditCheck") ?: entity.table("darpan.audit.AuditCheck").rows("darpan.audit.AuditCheck"))
                << ([checkId: checkId, automationId: automationId, companyUserGroupId: "KREWE"] as Map)
        (entity.rows("darpan.audit.AuditStatementCheck") ?: entity.table("darpan.audit.AuditStatementCheck").rows("darpan.audit.AuditStatementCheck"))
                << ([statementId: statementId, checkId: checkId, companyUserGroupId: "KREWE"] as Map)
        (entity.rows("darpan.audit.AuditStatement") ?: entity.table("darpan.audit.AuditStatement").rows("darpan.audit.AuditStatement"))
                << ([statementId: statementId, auditId: auditId, companyUserGroupId: "KREWE"] as Map)
        (entity.rows("darpan.audit.Audit") ?: entity.table("darpan.audit.Audit").rows("darpan.audit.Audit"))
                << ([auditId: auditId, auditCode: auditId, auditName: auditName, companyUserGroupId: "KREWE"] as Map)
    }
}
