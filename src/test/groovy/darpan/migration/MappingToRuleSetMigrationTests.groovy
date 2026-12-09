package darpan.migration

import darpan.config.DarpanSettings
import darpan.facade.common.TenantAccessSupport
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.core.ReconciliationServices
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-421 Release A (Aditi 2026-12-09): MAPPING_TO_RULESET moves every automation still on a mapping onto a one-scope,
 * no-rule RuleSet, per (mapping, file-1 system, file-2 system), and keeps reconciliationMappingId for the operator-only
 * rollback. An automation whose mapping fails readiness is paused, stays on its mapping and gets one alerts-room line (Q3).
 * Mappings no automation uses are only listed: MAPPING_RETIRE_DROP drops them later (Q2). Every read and write names the
 * automation's own tenant. Not @SharedMoqui: the parity case starts Spark.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MappingToRuleSetMigrationTests {
    private static final String SERVICE = "migration.MigrationServices.migrate#MappingAutomationsToRuleSets"
    private static final String ROLLBACK = "migration.MigrationServices.rollback#MappingAutomationsToRuleSets"
    private static final String KREWE = "KREWE"
    private static final String OTHER = "MAPMIG_OTHER"
    private static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"
    private static final String AUTOMATION_SOURCE = "darpan.reconciliation.ReconciliationAutomationSource"
    private static final List<String> RULE_SET_ROWS = ["darpan.rule.RuleSetCompareSource", "darpan.rule.RuleSetCompareScope", "darpan.rule.RuleSet"]

    private ExecutionContext ec
    private final List<String> alerts = []

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "mapping-to-ruleset")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedSchemaBackedCsvMappingFixtures(ec)
        asSystem(ec) {
            upsert(ec, "moqui.security.UserGroup", [userGroupId: OTHER, description: "Other Co",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
            // The other tenant's schemas carry the same names as KREWE's: only an explicit tenant condition tells them apart.
            ["test-oms-order-id.schema.json": "OMS", "test-shopify-order-id.schema.json": "SHOPIFY"].each { String name, String system ->
                upsert(ec, "darpan.reconciliation.JsonSchema", [jsonSchemaId: "MAPMIG_OTHER_${system}".toString(), schemaName: name,
                        systemEnumId: system, companyUserGroupId: OTHER, schemaText: '{"type":"object","properties":{"ref":{"type":"string"}}}'])
            }
            mapping("MAPMIG_OTHER_MAP", "Other order map", OTHER, [OMS: "test-oms-order-id.schema.json", SHOPIFY: "test-shopify-order-id.schema.json"], "ref")
            // KREWE: a mapping whose Shopify member names no saved schema (cannot run today), and one no automation uses.
            mapping("MAPMIG_BROKEN_MAP", "Broken map", KREWE, [OMS: "test-oms-order-id.schema.json", SHOPIFY: null], "order_id")
            mapping("MAPMIG_UNUSED_MAP", "Unused map", KREWE, [OMS: "test-oms-order-id.schema.json", SHOPIFY: "test-shopify-order-id.schema.json"], "order_id")
            // JSON: the OMS orders array against Shopify's GraphQL edges, the Shopify gid cut to its tail.
            mapping("MAPMIG_JSON_MAP", "JSON order map", KREWE, [OMS: "test-oms-orders.schema.json", SHOPIFY: "test-shopify-orders.schema.json"], null, "DftJson",
                    [OMS: '$.orders[*].order_id', SHOPIFY: '$.data.orders.edges[*].node.id|SHOPIFY_GID_TAIL'])
            // Ready by the schema, but neither run can parse it: a blank in a dotted property, an unknown normalizer.
            upsert(ec, "darpan.reconciliation.JsonSchema", [jsonSchemaId: "MAPMIG_BLANK_PROP", schemaName: "mapmig-blank.schema.json", systemEnumId: "OMS",
                    companyUserGroupId: KREWE, schemaText: '{"type":"object","properties":{"orders":{"type":"array","items":{"type":"object","properties":{"order id":{"type":"string"}}}}}}'])
            mapping("MAPMIG_BLANK_MAP", "Blank property map", KREWE, [OMS: "mapmig-blank.schema.json", SHOPIFY: "test-shopify-orders.schema.json"], null, "DftJson",
                    [OMS: '$.orders[*].order id', SHOPIFY: '$.data.orders.edges[*].node.id'])
            mapping("MAPMIG_FOO_MAP", "Unknown normalizer map", KREWE, [OMS: "test-oms-orders.schema.json", SHOPIFY: "test-shopify-orders.schema.json"], null, "DftJson",
                    [OMS: '$.orders[*].order_id|FOO', SHOPIFY: '$.data.orders.edges[*].node.id'])
        }
    }

    @AfterAll
    void cleanup() {
        DarpanSettings.resetForTests()
        ErrorChatSupport.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void seed() {
        ec.message.clearErrors()
        alerts.clear()
        DarpanSettings.resetForTests()
        DarpanSettings.rowLoader = { -> [(ErrorChatSupport.WEBHOOK_SETTING): [settingValue: "https://chat.googleapis.com/v1/spaces/ALERTS/messages"]] as Map<String, Map> }
        ErrorChatSupport.postHook = { String url, Map payload -> alerts << (payload.text as String); return [ok: true, statusCode: 200] }
        asSystem(ec) {
            ec.entity.find(AUTOMATION_SOURCE).condition("automationId", "like", "MAPMIG_%").deleteAll()
            ec.entity.find(AUTOMATION).condition("automationId", "like", "MAPMIG_%").deleteAll()
            RULE_SET_ROWS.each { ec.entity.find(it).condition("companyUserGroupId", "in", [KREWE, OTHER]).deleteAll() }
            automation("MAPMIG_A", KREWE, "OrderIdSchemaMap", "Y")
            automation("MAPMIG_B", KREWE, "OrderIdSchemaMap", "N")
            automation("MAPMIG_BROKEN", KREWE, "MAPMIG_BROKEN_MAP", "Y")
            automation("MAPMIG_FOREIGN", KREWE, "MAPMIG_OTHER_MAP", "Y")
            automation("MAPMIG_OTHER_A", OTHER, "MAPMIG_OTHER_MAP", "Y")
            upsert(ec, AUTOMATION, [automationId: "MAPMIG_RS", automationName: "Rule-set automation", companyUserGroupId: KREWE,
                    inputModeEnumId: "AUT_IN_SFTP_FILES", savedRunId: "RS_ELSEWHERE", savedRunType: "ruleset",
                    scheduleExpr: "0 0 6 * * ?", windowTimeZone: "UTC", isActive: "Y"])
        }
    }

    @AfterEach
    void restoreSeams() {
        DarpanSettings.resetForTests()
        ErrorChatSupport.resetForTests()
    }

    @Test
    void theDryRunListsEveryMoveEveryPauseAndEveryUnusedMappingAndWritesNothing() {
        Map result = migrate(true, null)

        List<Map> plan = (List<Map>) result.plan
        assertEquals(["MAPMIG_A:move", "MAPMIG_B:move", "MAPMIG_BROKEN:pause", "MAPMIG_FOREIGN:pause", "MAPMIG_OTHER_A:move"],
                plan.findAll { it.automationId }.collect { "${it.automationId}:${it.action}".toString() }.sort())
        assertEquals([KREWE], plan.findAll { it.action == "unused" && it.reconciliationMappingId == "MAPMIG_UNUSED_MAP" }*.tenant)
        Map moveA = plan.find { it.automationId == "MAPMIG_A" }
        assertEquals(["OrderIdSchemaMap", "OMS", "SHOPIFY", KREWE],
                [moveA.reconciliationMappingId, moveA.file1SystemEnumId, moveA.file2SystemEnumId, moveA.tenant])
        assertTrue(((List) plan.find { it.automationId == "MAPMIG_BROKEN" }.issues).any { it.toString().contains("missing a saved schema") })
        assertTrue(((List<String>) result.messages).any { it.contains("Would pause MAPMIG_BROKEN") }, result.messages.toString())
        assertFalse(plan.any { it.automationId == "MAPMIG_RS" }, "an automation already on a rule set is not listed")

        assertEquals(0L, ruleSetCount(), "a dry run builds no rule set")
        assertEquals(["mapping", "mapping", "mapping", "mapping", "mapping"],
                ["MAPMIG_A", "MAPMIG_B", "MAPMIG_BROKEN", "MAPMIG_FOREIGN", "MAPMIG_OTHER_A"].collect { automationRow(it).savedRunType })
        assertEquals("Y", automationRow("MAPMIG_BROKEN").isActive, "a dry run pauses nothing")
        assertEquals([], alerts, "a dry run posts nothing")
    }

    @Test
    void applyMovesEachAutomationOntoOneSharedRuleSetAndTheRuleSetRunCountsMatchTheMappingRun() {
        Map result = migrate(false, KREWE)
        assertEquals(2, result.rowsUpdated, "MAPMIG_A and MAPMIG_B move; the two failing ones are paused, not moved")

        def a = automationRow("MAPMIG_A")
        def b = automationRow("MAPMIG_B")
        assertEquals(["ruleset", "ruleset"], [a.savedRunType, b.savedRunType])
        assertNotNull(a.ruleSetId)
        assertEquals([a.ruleSetId, a.ruleSetId, a.compareScopeId], [a.savedRunId, b.ruleSetId, b.compareScopeId], "one rule set per mapping and pair")
        assertEquals("N", b.isActive, "a paused automation moves and stays paused")

        def ruleSet = asSystem(ec) { ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", a.ruleSetId).one() }
        assertEquals([KREWE, "Order ID"], [ruleSet.companyUserGroupId, ruleSet.ruleSetName])
        assertEquals(0L, asSystem(ec) { ec.entity.find("darpan.rule.Rule").condition("ruleSetId", a.ruleSetId).count() }, "no rules")
        List sources = asSystem(ec) { ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", a.compareScopeId).orderBy("fileSide").list() }
        assertEquals([["FILE_1", "OMS", "order_id", "test-oms-order-id.schema.json", KREWE], ["FILE_2", "SHOPIFY", "order_id", "test-shopify-order-id.schema.json", KREWE]],
                sources.collect { [it.fileSide, it.systemEnumId, it.primaryIdExpression, it.schemaFileName, it.companyUserGroupId] })

        // Parity: the same pair through the mapping run and the new rule-set run gives the same counts.
        String file1 = stage("oms.csv", "order_id\nA100\nA200\nA300\nA300\nA500\n")
        String file2 = stage("shopify.csv", "order_id\nA200\nA300\nA400\nA500\n")
        Map mappingRun = ec.service.sync().name("reconciliation.ReconciliationCoreServices.reconcile#FilesByMapping").parameters([
                reconciliationMappingId: "OrderIdSchemaMap", file1Location: file1, file2Location: file2, file1Name: "oms.csv", file2Name: "shopify.csv",
                file1SystemEnumId: "OMS", file2SystemEnumId: "SHOPIFY", file1FileTypeEnumId: "DftCsv", file2FileTypeEnumId: "DftCsv",
                hasHeader: true, outputLocation: "runtime://tmp/mapmig/out", sparkAppName: "MappingToRuleSetParity"]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Map ruleSetRun = ec.service.sync().name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope").parameters([
                ruleSetId: a.ruleSetId, compareScopeId: a.compareScopeId, file1Location: file1, file2Location: file2,
                file1Name: "oms.csv", file2Name: "shopify.csv", file1FileTypeEnumId: "DftCsv", file2FileTypeEnumId: "DftCsv",
                hasHeader: true, sparkAppName: "MappingToRuleSetParity"]).call()
        try {
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertEquals([mappingRun.differenceCount, mappingRun.onlyInFile1Count, mappingRun.onlyInFile2Count].collect { it as long },
                    [ruleSetRun.differenceCount, ruleSetRun.missingInFile2Count, ruleSetRun.missingInFile1Count].collect { it as long },
                    "differences, only in OMS, only in Shopify")
            assertEquals(1L, ruleSetRun.missingInFile2Count as long, "A100 is only in OMS")
            assertEquals(1L, ruleSetRun.missingInFile1Count as long, "A400 is only in Shopify")
        } finally {
            ReconciliationServices.unpersistDatasets((ruleSetRun?.persistedSources ?: []) as List)
        }
    }

    @Test
    void aJsonMappingMovesAndTheRuleSetRunCountsMatchTheMappingRun() {
        asSystem(ec) { automation("MAPMIG_JSON", KREWE, "MAPMIG_JSON_MAP", "Y", "DftJson") }
        migrate(false, KREWE)

        def moved = automationRow("MAPMIG_JSON")
        assertEquals("ruleset", moved.savedRunType)
        List sources = asSystem(ec) { ec.entity.find("darpan.rule.RuleSetCompareSource").condition("compareScopeId", moved.compareScopeId).orderBy("fileSide").list() }
        assertEquals([["OMS", '$.orders[*].order_id', null, "DftJson"], ["SHOPIFY", '$.data.orders.edges[*].node.id', "SHOPIFY_GID_TAIL", "DftJson"]],
                sources.collect { [it.systemEnumId, it.primaryIdExpression, it.idValueNormalizer, it.fileTypeEnumId] }, "the inline normalizer becomes the source's")

        String file1 = stage("oms.json", '{"orders":[{"order_id":"1100"},{"order_id":"1200"},{"order_id":"1300"},{"order_id":"1300"},{"order_id":"1500"}]}')
        String file2 = stage("shopify.json", '{"data":{"orders":{"edges":[' + ["1200", "1300", "1400", "1500"].collect {
            '{"node":{"id":"gid://shopify/Order/' + it + '"}}' }.join(",") + ']}}}')
        Map mappingRun = ec.service.sync().name("reconciliation.ReconciliationCoreServices.reconcile#FilesByMapping").parameters([
                reconciliationMappingId: "MAPMIG_JSON_MAP", file1Location: file1, file2Location: file2, file1Name: "oms.json", file2Name: "shopify.json",
                file1SystemEnumId: "OMS", file2SystemEnumId: "SHOPIFY", file1FileTypeEnumId: "DftJson", file2FileTypeEnumId: "DftJson",
                hasHeader: true, outputLocation: "runtime://tmp/mapmig/out", sparkAppName: "MappingToRuleSetJsonParity"]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Map ruleSetRun = ec.service.sync().name("reconciliation.ReconciliationCoreServices.reconcile#RuleSetCompareScope").parameters([
                ruleSetId: moved.ruleSetId, compareScopeId: moved.compareScopeId, file1Location: file1, file2Location: file2,
                file1Name: "oms.json", file2Name: "shopify.json", file1FileTypeEnumId: "DftJson", file2FileTypeEnumId: "DftJson",
                hasHeader: true, sparkAppName: "MappingToRuleSetJsonParity"]).call()
        try {
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertEquals([mappingRun.differenceCount, mappingRun.onlyInFile1Count, mappingRun.onlyInFile2Count].collect { it as long },
                    [ruleSetRun.differenceCount, ruleSetRun.missingInFile2Count, ruleSetRun.missingInFile1Count].collect { it as long },
                    "differences, only in OMS, only in Shopify")
            assertEquals([1L, 1L], [ruleSetRun.missingInFile2Count as long, ruleSetRun.missingInFile1Count as long], "1100 only in OMS, 1400 only in Shopify (the gid cut to its digits)")
            assertTrue((ruleSetRun.duplicateDifferenceCount as long) > 0, "1300 twice on OMS is a duplicate finding")
        } finally {
            ReconciliationServices.unpersistDatasets((ruleSetRun?.persistedSources ?: []) as List)
        }
    }

    @Test
    void aJsonMappingThatCannotTranslateIsPausedWithOneAlertsLineNeverMoved() {
        asSystem(ec) {
            automation("MAPMIG_BLANK", KREWE, "MAPMIG_BLANK_MAP", "Y", "DftJson")
            automation("MAPMIG_FOO", KREWE, "MAPMIG_FOO_MAP", "Y", "DftJson")
        }
        Map dry = migrate(true, KREWE)
        ["MAPMIG_BLANK", "MAPMIG_FOO"].each { String id ->
            Map entry = ((List<Map>) dry.plan).find { it.automationId == id }
            assertEquals("pause", entry?.action, id)
            assertTrue(((List) entry.issues).any { it.toString().contains("does not translate") }, entry.issues.toString())
        }

        migrate(false, KREWE)
        ["MAPMIG_BLANK", "MAPMIG_FOO"].each { String id ->
            def row = automationRow(id)
            assertEquals(["N", "mapping", null], [row.isActive, row.savedRunType, row.ruleSetId], id)
            assertEquals(1, alerts.count { it.contains(id) }, "one alerts line for ${id}: ${alerts}")
        }
        assertEquals("ruleset", automationRow("MAPMIG_A").savedRunType, "one automation that cannot translate does not stop the others")
    }

    @Test
    void anAutomationWhoseMappingFailsReadinessIsPausedLeftOnItsMappingAndGetsOneAlertsLine() {
        Map result = migrate(false, KREWE)
        assertFalse(ec.message.hasError(), ec.message.errorsString)

        ["MAPMIG_BROKEN", "MAPMIG_FOREIGN"].each { String id ->
            def row = automationRow(id)
            assertEquals(["N", "mapping", null], [row.isActive, row.savedRunType, row.ruleSetId], id)
        }
        assertEquals(2, alerts.size(), "one alerts line per paused automation: ${alerts}")
        assertEquals(1, alerts.count { it.contains("MAPMIG_BROKEN") && it.contains("KREWE") })
        assertEquals(1, alerts.count { it.contains("MAPMIG_FOREIGN") })
        assertTrue(((List<String>) result.messages).any { it.contains("Paused MAPMIG_BROKEN") }, result.messages.toString())
    }

    /** Q5 (Aditi 2026-12-09, "one tenant a day"): a live run naming no tenant moves the next tenant only and names the rest. */
    @Test
    void aRunNamingNoTenantMovesOnlyTheNextTenantAndNamesTheRest() {
        Map first = migrate(false, null)
        assertEquals(["ruleset", "mapping"], [automationRow("MAPMIG_A").savedRunType, automationRow("MAPMIG_OTHER_A").savedRunType],
                "the other tenant waits for the next run")
        assertTrue(((List<String>) first.messages).any { it.contains("Tenant ${KREWE} this run") && it.contains("next: ${OTHER}") },
                first.messages.toString())

        Map second = migrate(false, null)
        assertEquals(1, second.rowsUpdated)
        assertEquals("ruleset", automationRow("MAPMIG_OTHER_A").savedRunType)

        Map third = migrate(false, null)
        assertEquals(0, third.rowsUpdated, "KREWE's paused automations are left as they are; nothing is left to move")
        assertTrue(((List<String>) third.messages).any { it.contains("No tenant has an automation left to move or pause") },
                third.messages.toString())
    }

    @Test
    void aSecondRunChangesNothingAndPostsNothing() {
        migrate(false, KREWE)
        long ruleSets = ruleSetCount()
        Map<String, Object> before = snapshot()
        int alertsAfterFirst = alerts.size()

        Map second = migrate(false, KREWE)
        assertEquals(0, second.rowsUpdated)
        assertEquals(ruleSets, ruleSetCount(), "no second rule set")
        assertEquals(before, snapshot(), "no automation changes")
        assertEquals(alertsAfterFirst, alerts.size(), "an automation already paused gets no second line")
        assertTrue(((List<Map>) migrate(true, KREWE).plan).findAll { it.automationId }.every { it.action == "paused" },
                "after the run only the paused ones are left, listed as paused")
    }

    @Test
    void theMovedAutomationKeepsItsMappingIdAndTheRollbackPutsItBackOnItsMapping() {
        migrate(false, KREWE)
        def moved = automationRow("MAPMIG_A")
        assertEquals(["ruleset", "OrderIdSchemaMap"], [moved.savedRunType, moved.reconciliationMappingId], "the mapping id is kept for rollback")
        String ruleSetId = moved.ruleSetId

        Map rolledBack = ec.service.sync().name(ROLLBACK).parameters([tenantUserGroupId: KREWE]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(2, rolledBack.rowsUpdated)
        def back = automationRow("MAPMIG_A")
        assertEquals(["mapping", "OrderIdSchemaMap", "OrderIdSchemaMap", null, null],
                [back.savedRunType, back.savedRunId, back.reconciliationMappingId, back.ruleSetId, back.compareScopeId])
        assertEquals("ruleset", automationRow("MAPMIG_RS").savedRunType, "an automation that was never on a mapping is not touched")

        migrate(false, KREWE)
        assertEquals(ruleSetId, automationRow("MAPMIG_A").ruleSetId, "moving again reuses the rule set the first move built")
        assertEquals(1L, ruleSetCount(), "one rule set for KREWE's one mapping and pair")
    }

    @Test
    void oneTenantsMigrationNeverTouchesAnothers() {
        migrate(false, KREWE)
        def other = automationRow("MAPMIG_OTHER_A")
        assertEquals(["mapping", "Y", null], [other.savedRunType, other.isActive, other.ruleSetId], "the other tenant is not moved")
        assertEquals(0L, asSystem(ec) { ec.entity.find("darpan.rule.RuleSet").condition("companyUserGroupId", OTHER).count() })
        assertNull(automationRow("MAPMIG_FOREIGN").ruleSetId, "a KREWE automation naming the other tenant's mapping is never built from it")

        Map otherRun = migrate(false, OTHER)
        assertEquals(1, otherRun.rowsUpdated)
        other = automationRow("MAPMIG_OTHER_A")
        assertEquals("ruleset", other.savedRunType)
        def otherRuleSet = asSystem(ec) { ec.entity.find("darpan.rule.RuleSet").condition("ruleSetId", other.ruleSetId).one() }
        assertEquals(OTHER, otherRuleSet.companyUserGroupId)
        def otherSource = asSystem(ec) { ec.entity.find("darpan.rule.RuleSetCompareSource").condition([compareScopeId: other.compareScopeId, fileSide: "FILE_1"]).one() }
        assertEquals(["ref", OTHER], [otherSource.primaryIdExpression, otherSource.companyUserGroupId], "built from the other tenant's own mapping")
        assertTrue(automationRow("MAPMIG_A").ruleSetId != other.ruleSetId)

        ec.service.sync().name(ROLLBACK).parameters([tenantUserGroupId: OTHER]).call()
        assertEquals("ruleset", automationRow("MAPMIG_A").savedRunType, "the other tenant's rollback leaves KREWE moved")
        assertEquals("mapping", automationRow("MAPMIG_OTHER_A").savedRunType)
    }

    private Map migrate(boolean dryRun, String tenantUserGroupId) {
        Map params = [dryRun: dryRun]
        if (tenantUserGroupId) params.tenantUserGroupId = tenantUserGroupId
        Map result = ec.service.sync().name(SERVICE).parameters(params).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return result
    }

    private void mapping(String id, String name, String tenant, Map<String, String> schemaBySystem, String idField,
            String fileType = "DftCsv", Map<String, String> idFieldBySystem = [:]) {
        upsert(ec, "darpan.mapping.ReconciliationMapping", [reconciliationMappingId: id, mappingName: name, companyUserGroupId: tenant])
        schemaBySystem.each { String system, String schema ->
            upsert(ec, "darpan.mapping.ReconciliationMappingMember", [mappingMemberId: "${id}_${system}".toString(), reconciliationMappingId: id,
                    systemEnumId: system, fileTypeEnumId: fileType, schemaFileName: schema, idFieldExpression: idFieldBySystem[system] ?: idField])
        }
    }

    private void automation(String id, String tenant, String mappingId, String active, String fileType = "DftCsv") {
        upsert(ec, AUTOMATION, [automationId: id, automationName: "${id} sync".toString(), companyUserGroupId: tenant,
                inputModeEnumId: "AUT_IN_SFTP_FILES", savedRunId: mappingId, savedRunType: "mapping", reconciliationMappingId: mappingId,
                scheduleExpr: "0 0 6 * * ?", windowTimeZone: "UTC", isActive: active])
        [FILE_1: "OMS", FILE_2: "SHOPIFY"].each { String side, String system ->
            upsert(ec, AUTOMATION_SOURCE, [automationId: id, fileSide: side, companyUserGroupId: tenant, sourceTypeEnumId: "AUT_SRC_SFTP",
                    systemEnumId: system, fileTypeEnumId: fileType, remotePathTemplate: "/in/${system}.csv".toString()])
        }
    }

    private def automationRow(String id) {
        return asSystem(ec) { ec.entity.find(AUTOMATION).condition("automationId", id).useCache(false).one() }
    }

    private long ruleSetCount() {
        return asSystem(ec) { ec.entity.find("darpan.rule.RuleSet").condition("companyUserGroupId", "in", [KREWE, OTHER]).count() }
    }

    private Map<String, Object> snapshot() {
        return asSystem(ec) {
            ec.entity.find(AUTOMATION).condition("automationId", "like", "MAPMIG_%").useCache(false).list().collectEntries {
                [(it.automationId): [it.savedRunType, it.savedRunId, it.ruleSetId, it.compareScopeId, it.reconciliationMappingId, it.isActive, it.lastUpdatedDate]]
            }
        } as Map<String, Object>
    }

    private String stage(String name, String text) {
        String location = "runtime://tmp/mapmig/${name}".toString()
        ec.resource.getLocationReference(location).putText(text)
        return location
    }
}
