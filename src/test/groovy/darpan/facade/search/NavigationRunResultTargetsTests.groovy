package darpan.facade.search

import darpan.common.DarpanEntityConstants
import darpan.facade.common.TenantAccessSupport
import darpan.facade.reconciliation.GeneratedOutputsListTests
import darpan.facade.reconciliation.OutputDescriptorSupport
import darpan.facade.reconciliation.ReconciliationOutputSupport
import darpan.reconciliation.support.FakeEntityFacade
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-385 follow-up: the command palette's run-result targets walked every result file the list walked, and checked
 * each one's owner with global path queries. They now come from the tenant's newest run rows, as the list does, plus the
 * tenant's own legacy output folder (OC193: old mapping results stay searchable).
 */
class NavigationRunResultTargetsTests {
    static final String ME = "GORJANA"
    static final String OTHER = "KREWE"
    static final List<String> OWNER_ENTITIES = [DarpanEntityConstants.RECONCILIATION_RUN_RESULT,
                                                DarpanEntityConstants.RULE_SET, DarpanEntityConstants.RECONCILIATION_MAPPING]

    @TempDir
    File root

    List<Map> runResults = []
    List<Map> ruleSets = []
    List<String> headerReads = []
    List<String> accessChecks = []
    FakeEntityFacade entity

    @AfterEach
    void restoreSeams() {
        GroovySystem.metaClassRegistry.removeMetaClass(OutputDescriptorSupport)
        GroovySystem.metaClassRegistry.removeMetaClass(ReconciliationOutputSupport)
    }

    // ---- fixture ----------------------------------------------------------------------------------------------------

    static String header(String tenant, String run, String name, int differences) {
        return '{\n"metadata":{"companyUserGroupId":"' + tenant + '","savedRunId":"' + run + '","savedRunName":"' + name +
                '","file1Label":"Shopify","file2Label":"HotWax"},\n"summary":{"totalDifferences":' + differences + '},\n"differences":[]\n}'
    }

    /** A result file under reconciliation-runs/<run>/<stamp>/ with a stamped header; returns its data-manager path. */
    String resultFile(String run, int seq, String tenant, String name = "${run}_${seq}_result.json") {
        String path = "reconciliation-runs/${run}/20260101-${String.format('%09d', seq)}/${name}".toString()
        File file = new File(root, path)
        file.parentFile.mkdirs()
        file.text = header(tenant, run, "${tenant} orders", seq)
        return path
    }

    Map runRow(String id, String run, String tenant, String path, int seq) {
        Map row = [reconciliationRunResultId: id, savedRunId: run, ruleSetId: run, companyUserGroupId: tenant,
                   statusEnumId: ReconciliationOutputSupport.STATUS_SUCCEEDED, resultDataManagerPath: path,
                   createdDate: new Timestamp(Timestamp.valueOf("2026-01-01 00:00:00").time + seq * 60_000L)]
        runResults.add(row)
        return row
    }

    /** A legacy flat-layout result in my own output folder, which no run row names. */
    void myLegacyFile() {
        File dir = new File(root, "tmp/tenant/${ME}/output")
        dir.mkdirs()
        new File(dir, "legacy_order_result.json").text = header(ME, "OldMap", "Old Map", 7)
    }

    def ec() {
        entity = new FakeEntityFacade(tables: [
                (DarpanEntityConstants.RECONCILIATION_RUN_RESULT): runResults,
                (DarpanEntityConstants.RULE_SET)                 : ruleSets,
                "moqui.security.UserGroupAndMember"              : [[userId: "me", userGroupId: ME,
                                                                     groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]],
                "moqui.security.UserGroupMember"                 : [],
        ])
        def resource = new GeneratedOutputsListTests.DataManagerResource(root)
        resource.properties["reconciliation.temp.location"] = "runtime://datamanager/tmp"
        return new Expando(
                resource: resource,
                user: new Expando(userId: "me", nowTimestamp: Timestamp.valueOf("2026-01-10 00:00:00"),
                        getPreference: { String key -> key == TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY ? ME : null }),
                entity: entity)
    }

    void watchReads() {
        def headerRead = OutputDescriptorSupport.metaClass.getStaticMetaMethod("readOutputDocumentHeader", [File] as Class[])
        OutputDescriptorSupport.metaClass.static.readOutputDocumentHeader = { File file ->
            headerReads.add(file.name)
            return headerRead.invoke(null, file)
        }
        def access = ReconciliationOutputSupport.metaClass.getStaticMetaMethod("canAccessGeneratedOutputFile",
                [Object, File, Object] as Class[])
        ReconciliationOutputSupport.metaClass.static.canAccessGeneratedOutputFile = { Object ec, File file, Object name ->
            accessChecks.add(file.name)
            return access.invoke(null, ec, file, name)
        }
    }

    int globalOwnerQueries() {
        return OWNER_ENTITIES.sum { String name ->
            entity.issuedFor(name).count { it.authzDisabled && !it.conditions.containsKey("companyUserGroupId") }
        } as int
    }

    List<Map> targets(String query = "result") {
        return (List<Map>) NavigationSearchSupport.search(ec(), query, ["run-result"], 0, 50).results
    }

    static List<List> shape(List<Map> found) {
        return found.collect { [it.resultId, it.routeName, it.routePath, it.label, it.description] }.sort { it[0] }
    }

    /** Mine: two runs with results and a legacy file. Another tenant's run under its own id and under my run's id. */
    void fixture() {
        ruleSets.add([ruleSetId: "RS_G", companyUserGroupId: ME])
        ruleSets.add([ruleSetId: "RS_K", companyUserGroupId: OTHER])
        runRow("RRR_G1", "RS_G", ME, resultFile("RS_G", 1, ME), 1)
        runRow("RRR_G3", "RS_G", ME, resultFile("RS_G", 3, ME), 3)
        runRow("RRR_K1", "RS_K", OTHER, resultFile("RS_K", 1, OTHER), 1)
        runRow("RRR_K_IN_MINE", "RS_G", OTHER, resultFile("RS_G", 5, OTHER, "RS_G_theirs_result.json"), 5)
        myLegacyFile()
    }

    // ---- tests ------------------------------------------------------------------------------------------------------

    @Test
    void theTargetsStayTheSameWhereEveryResultHasItsRow() {
        fixture()

        assertEquals([
                ["data:run-result:OldMap:legacy_order_result.json", "reconciliation-run-result",
                 "/reconciliation/run-result/OldMap/legacy_order_result.json", "Open Result: Old Map", "7 differences for Shopify and HotWax."],
                ["data:run-result:RS_G:reconciliation-runs/RS_G/20260101-000000001/RS_G_1_result.json", "reconciliation-run-live",
                 "/runs/RS_G/RRR_G1", "Open Result: GORJANA orders", "1 differences for Shopify and HotWax."],
                ["data:run-result:RS_G:reconciliation-runs/RS_G/20260101-000000003/RS_G_3_result.json", "reconciliation-run-live",
                 "/runs/RS_G/RRR_G3", "Open Result: GORJANA orders", "3 differences for Shopify and HotWax."],
        ], shape(targets()))
    }

    @Test
    void aSearchIssuesNoGlobalOwnerQueryAndChecksOnlyTheLegacyFile() {
        fixture()
        resultFile("RS_G", 2, ME, "RS_G_orphan_result.json")
        (1..5).each { int i -> runRow("RRR_K${i}0", "RS_K${i}", OTHER, resultFile("RS_K${i}", 1, OTHER), 1) }
        watchReads()

        targets()

        assertEquals(0, globalOwnerQueries(), "every row is the tenant's own: no global path or folder-owner read")
        assertEquals(["legacy_order_result.json"], accessChecks, "only the legacy file is checked, by its folder")
    }

    @Test
    void aResultFileNoRunRowNamesIsNoLongerATarget() {
        fixture()
        resultFile("RS_G", 2, ME, "RS_G_orphan_result.json")

        assertFalse(targets().any { it.resultId.toString().contains("RS_G_orphan_result.json") }, "as in the run list")
    }

    @Test
    void aRemovedResultIsNoTarget() {
        fixture()
        runResults.find { it.reconciliationRunResultId == "RRR_G1" }.resultRemovedDate = Timestamp.valueOf("2026-01-05 00:00:00")

        assertEquals(["/reconciliation/run-result/OldMap/legacy_order_result.json", "/runs/RS_G/RRR_G3"], shape(targets()).collect { it[2] })
    }

    @Test
    void onlyTheNewest200RowsAreReadAndOnlyTheirHeaders() {
        (1..205).each { int i -> runRow("RRR_${i}", "RS_G", ME, resultFile("RS_G", i, ME), i) }
        watchReads()

        List<Map> found = (List<Map>) NavigationSearchSupport.search(ec(), "result", ["run-result"], 0, 50).results
        Map pagination = (Map) NavigationSearchSupport.search(ec(), "result", ["run-result"], 0, 50).pagination

        assertEquals(400, headerReads.size(), "200 headers a search, two searches")
        assertEquals(200, pagination.totalCount)
        assertFalse(headerReads.contains("RS_G_5_result.json"), "the oldest rows are past the cap")
        assertTrue(headerReads.contains("RS_G_205_result.json"))
        assertEquals(50, found.size())
    }
}
