package darpan.facade.reconciliation

import darpan.common.DarpanEntityConstants
import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.FakeEntityFacade
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-385: list#GeneratedOutputs was prod's p99 (10-20 s on RAILS, polled every 30 s per tab). Every listed file ran
 * up to three global scans of the run-result table on unindexed text-long path columns, and the walk listed every
 * tenant's files to deny them one by one. These pin what the list returns and how much it reads to return it.
 */
class GeneratedOutputsListTests {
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

    @AfterEach
    void restoreSeams() {
        GroovySystem.metaClassRegistry.removeMetaClass(OutputDescriptorSupport)
        GroovySystem.metaClassRegistry.removeMetaClass(ReconciliationOutputSupport)
    }

    // ---- fixture ----------------------------------------------------------------------------------------------------

    /** A result file under reconciliation-runs/<run>/<stamp>/, its header stamped for {@code stampedFor} (or none). */
    String resultFile(String run, int day, String name, String stampedFor = null) {
        String path = "reconciliation-runs/${run}/2026010${day}-000000000/${name}".toString()
        File file = new File(root, path)
        file.parentFile.mkdirs()
        String metadata = stampedFor ? '{"savedRunId":"' + run + '","companyUserGroupId":"' + stampedFor + '"}' : '{"savedRunId":"' + run + '"}'
        file.text = '{\n"metadata":' + metadata + ',\n"summary":{"totalDifferences":' + day + '},\n"differences":[]\n}'
        file.lastModified = Timestamp.valueOf("2026-01-0${day} 00:00:00").time
        return path
    }

    Map runRow(String id, String run, String tenant, String path, int day, String status = ReconciliationOutputSupport.STATUS_SUCCEEDED) {
        Map row = [reconciliationRunResultId: id, savedRunId: run, ruleSetId: run, companyUserGroupId: tenant,
                   statusEnumId: status, resultDataManagerPath: path,
                   createdDate: Timestamp.valueOf("2026-01-0${day} 00:00:00")]
        runResults.add(row)
        return row
    }

    void ruleSet(String id, String tenant) { ruleSets.add([ruleSetId: id, companyUserGroupId: tenant]) }

    FakeEntityFacade entity

    def ec() {
        entity = new FakeEntityFacade(tables: [
                (DarpanEntityConstants.RECONCILIATION_RUN_RESULT): runResults,
                (DarpanEntityConstants.RULE_SET)                 : ruleSets,
                "moqui.security.UserGroupAndMember"              : [[userId: "me", userGroupId: ME,
                                                                     groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]],
                "moqui.security.UserGroupMember"                 : [],
        ])
        return new Expando(
                resource: new DataManagerResource(root),
                user: new Expando(userId: "me", nowTimestamp: Timestamp.valueOf("2026-01-10 00:00:00"),
                        getPreference: { String key -> key == TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY ? ME : null }),
                entity: entity)
    }

    /** Records every header read and every per-file ownership check, then answers as before. */
    void watchReads() {
        def header = OutputDescriptorSupport.metaClass.getStaticMetaMethod("readOutputDocumentHeader", [File] as Class[])
        OutputDescriptorSupport.metaClass.static.readOutputDocumentHeader = { File file ->
            headerReads.add(file.name)
            return header.invoke(null, file)
        }
        def access = ReconciliationOutputSupport.metaClass.getStaticMetaMethod("canAccessGeneratedOutputFile",
                [Object, File, Object] as Class[])
        ReconciliationOutputSupport.metaClass.static.canAccessGeneratedOutputFile = { Object ec, File file, Object name ->
            accessChecks.add(file.name)
            return access.invoke(null, ec, file, name)
        }
    }

    /** Global (authz-disabled) reads of the tables that say who owns a path or a run folder. */
    int globalOwnerQueries() {
        return OWNER_ENTITIES.sum { String name -> entity.issuedFor(name).count { it.authzDisabled } } as int
    }

    Map list(String savedRunId = null, int page = 0, int size = 50) {
        return ReconciliationOutputSupport.listGeneratedOutputs(ec(), savedRunId, null, "", page, size)
    }

    static List<String> names(Map listed) {
        return ((List<Map>) listed.generatedOutputs).collect { Map row -> row.fileName ? row.fileName.toString().tokenize("/").last() : row.reconciliationRunResultId }
    }

    /** Mine: two finished runs, a live one, a result file no row names in my run's folder, and one in an unowned folder stamped for me. */
    void myRuns() {
        ruleSet("RS_G", ME)
        runRow("RRR_G1", "RS_G", ME, resultFile("RS_G", 1, "RS_G_1_result.json"), 1)
        runRow("RRR_G3", "RS_G", ME, resultFile("RS_G", 3, "RS_G_3_result.json"), 3)
        runRow("RRR_G_LIVE", "RS_G", ME, null, 5, ReconciliationOutputSupport.STATUS_RUNNING)
        resultFile("RS_G", 2, "RS_G_orphan_result.json")
        resultFile("RS_NONE", 4, "RS_NONE_mine_result.json", ME)
    }

    /** Another tenant's {@code n} runs, each with a result and a result file no row names, plus an unowned file stamped for it. */
    void otherRuns(int n) {
        (1..n).each { int i ->
            String run = "RS_K${i}"
            ruleSet(run, OTHER)
            runRow("RRR_K${i}", run, OTHER, resultFile(run, 1, "${run}_result.json"), 1)
            resultFile(run, 2, "${run}_orphan_result.json")
        }
        resultFile("RS_NONE", 4, "RS_NONE_theirs_result.json", OTHER)
    }

    // ---- tests ------------------------------------------------------------------------------------------------------

    @Test
    void theListIsWhatItWas() {
        myRuns()
        otherRuns(2)

        Map listed = list()

        // Newest first: the live run by its start, the files by their time.
        assertEquals(["RRR_G_LIVE", "RS_NONE_mine_result.json", "RS_G_3_result.json", "RS_G_orphan_result.json", "RS_G_1_result.json"],
                names(listed))
        assertEquals(5, listed.pagination.totalCount)
    }

    @Test
    void anotherTenantsFilesAreNeverCheckedOrShown() {
        myRuns()
        otherRuns(2)
        watchReads()

        Map listed = list()

        List<String> theirs = ["RS_K1_result.json", "RS_K1_orphan_result.json", "RS_K2_result.json", "RS_K2_orphan_result.json"]
        assertTrue(names(listed).intersect(theirs).isEmpty(), "listed: ${names(listed)}")
        assertTrue(accessChecks.intersect(theirs).isEmpty(), "another tenant's files were checked one by one: ${accessChecks}")
        assertTrue(headerReads.intersect(theirs).isEmpty(), "another tenant's headers were read: ${headerReads}")
        assertTrue(!names(listed).contains("RS_NONE_theirs_result.json"))
    }

    @Test
    void myOwnRowsFilesNeedNoPerFileOwnershipCheck() {
        myRuns()
        watchReads()

        list()

        assertTrue(!accessChecks.contains("RS_G_1_result.json") && !accessChecks.contains("RS_G_3_result.json"),
                "a file my own run row names is mine; checked: ${accessChecks}")
    }

    @Test
    void globalOwnerQueriesDoNotGrowWithOtherTenantsRunsOrMine() {
        myRuns()
        otherRuns(1)
        list()
        int fewRuns = globalOwnerQueries()

        runResults.clear(); ruleSets.clear(); root.eachFile { it.deleteDir() }
        myRuns()
        (6..9).each { int day -> runRow("RRR_G${day}", "RS_G", ME, resultFile("RS_G", day, "RS_G_${day}_result.json"), day) }
        otherRuns(6)
        list()
        int manyRuns = globalOwnerQueries()

        assertEquals(fewRuns, manyRuns, "global owner queries grew with the number of runs: ${fewRuns} -> ${manyRuns}")
    }

    @Test
    void oneRunsHistoryWalksOnlyThatRunsFolder() {
        myRuns()
        otherRuns(1)

        Map listed = list("RS_G")

        assertEquals(["RRR_G_LIVE", "RS_G_3_result.json", "RS_G_orphan_result.json", "RS_G_1_result.json"], names(listed))
    }

    /** ec.resource over a temp data-manager root: runtime://datamanager and every location under it. */
    static class DataManagerResource {
        Map<String, Object> properties = [:]
        final File root

        DataManagerResource(File root) { this.root = root }

        Object getLocationReference(String location) {
            String base = "runtime://datamanager"
            if (location == base) return new Expando(getFile: { -> root })
            if (location?.startsWith(base + "/")) {
                File file = new File(root, location.substring(base.length() + 1))
                return new Expando(getFile: { -> file })
            }
            return null
        }
    }
}
