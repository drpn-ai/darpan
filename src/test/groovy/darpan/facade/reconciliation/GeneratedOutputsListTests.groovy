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

    /** Global reads (authz disabled, no tenant condition) of the tables that say who owns a path or a run folder. */
    int globalOwnerQueries() {
        return OWNER_ENTITIES.sum { String name ->
            entity.issuedFor(name).count { it.authzDisabled && !it.conditions.containsKey("companyUserGroupId") }
        } as int
    }

    Map list(String savedRunId = null, int page = 0, int size = 50) {
        return ReconciliationOutputSupport.listGeneratedOutputs(ec(), savedRunId, null, "", page, size)
    }

    /** The walk: what the list showed before DAR-BE-385 step 2, and what a search and delete#SavedRun still read. */
    Map walk(String savedRunId = null) {
        return ReconciliationOutputSupport.listGeneratedOutputsByWalk(ec(), savedRunId, null, 0, 50)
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
    void theWalkListsWhatItDid() {
        myRuns()
        otherRuns(2)

        Map listed = walk()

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

        Map listed = walk()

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

        walk()

        assertTrue(!accessChecks.contains("RS_G_1_result.json") && !accessChecks.contains("RS_G_3_result.json"),
                "a file my own run row names is mine; checked: ${accessChecks}")
    }

    @Test
    void globalOwnerQueriesDoNotGrowWithOtherTenantsRunsOrMine() {
        myRuns()
        otherRuns(1)
        walk()
        int fewRuns = globalOwnerQueries()

        runResults.clear(); ruleSets.clear(); root.eachFile { it.deleteDir() }
        myRuns()
        (6..9).each { int day -> runRow("RRR_G${day}", "RS_G", ME, resultFile("RS_G", day, "RS_G_${day}_result.json"), day) }
        otherRuns(6)
        walk()
        int manyRuns = globalOwnerQueries()

        assertEquals(fewRuns, manyRuns, "global owner queries grew with the number of runs: ${fewRuns} -> ${manyRuns}")
    }

    @Test
    void oneRunsWalkReadsOnlyThatRunsFolder() {
        myRuns()
        otherRuns(1)

        Map listed = walk("RS_G")

        assertEquals(["RRR_G_LIVE", "RS_G_3_result.json", "RS_G_orphan_result.json", "RS_G_1_result.json"], names(listed))
    }

    // ---- step 2: the list pages run rows in the database ------------------------------------------------------------

    /** My finished runs on days 1..n, each with its result file, its row started the day its file was written. */
    void myFinishedRuns(int n) {
        ruleSet("RS_G", ME)
        (1..n).each { int day -> runRow("RRR_G${day}", "RS_G", ME, resultFile("RS_G", day, "RS_G_${day}_result.json"), day) }
    }

    @Test
    void theListIsNewestFirst() {
        myFinishedRuns(4)

        assertEquals(["RS_G_4_result.json", "RS_G_3_result.json", "RS_G_2_result.json", "RS_G_1_result.json"], names(list()))
    }

    @Test
    void aRunThatLandsBetweenTwoPagesSkipsNoRow() {
        myFinishedRuns(5)
        List<String> first = names(list(null, 0, 2))

        runRow("RRR_G_NEW", "RS_G", ME, resultFile("RS_G", 6, "RS_G_6_result.json"), 6)
        List<String> second = names(list(null, 1, 2))

        assertEquals(["RS_G_5_result.json", "RS_G_4_result.json"], first)
        // The new run moves every row down one: the second page starts with the first page's last, and none is skipped.
        assertEquals(["RS_G_4_result.json", "RS_G_3_result.json"], second)
    }

    @Test
    void runsThatStartedTogetherKeepOneOrder() {
        ruleSet("RS_G", ME)
        ["RRR_G_B", "RRR_G_A", "RRR_G_C"].each { String id -> runRow(id, "RS_G", ME, null, 2, ReconciliationOutputSupport.STATUS_FAILED) }

        assertEquals(["RRR_G_C", "RRR_G_B", "RRR_G_A"], names(list()))
        assertEquals(["RRR_G_C"], names(list(null, 0, 1)))
        assertEquals(["RRR_G_B"], names(list(null, 1, 1)))
    }

    @Test
    void anotherTenantsRunsNeverListEvenUnderTheSameRunId() {
        myFinishedRuns(2)
        runRow("RRR_K_SAME", "RS_G", OTHER, resultFile("RS_G", 3, "RS_G_krewe_result.json"), 3)
        runRow("RRR_K_LIVE", "RS_G", OTHER, null, 4, ReconciliationOutputSupport.STATUS_RUNNING)

        Map mine = list()
        Map oneRun = list("RS_G")

        assertEquals(["RS_G_2_result.json", "RS_G_1_result.json"], names(mine))
        assertEquals(["RS_G_2_result.json", "RS_G_1_result.json"], names(oneRun))
        assertEquals(2, mine.pagination.totalCount)
    }

    @Test
    void noActiveTenantListsNothing() {
        myFinishedRuns(2)
        def noTenant = ec()
        noTenant.user = new Expando(userId: null, getPreference: { String key -> null })

        Map listed = ReconciliationOutputSupport.listGeneratedOutputs(noTenant, null, null, "", 0, 50)

        assertEquals([], listed.generatedOutputs)
        assertEquals(0, listed.pagination.totalCount)
    }

    @Test
    void aPageBeyondTheEndIsEmptyEvenAtTheLargestIndex() {
        myFinishedRuns(2)

        Map past = ReconciliationOutputSupport.listGeneratedOutputs(ec(), null, null, "", Integer.MAX_VALUE, 200)

        assertEquals([], past.generatedOutputs)
        assertEquals(2, past.pagination.totalCount)
    }

    @Test
    void theListShowsWhatTheFiltersSay() {
        myFinishedRuns(1)
        ruleSet("RS_OTHER_RUN", ME)
        runRow("RRR_OTHER_RUN", "RS_OTHER_RUN", ME, resultFile("RS_OTHER_RUN", 2, "RS_OTHER_RUN_result.json"), 2)
        Map mapped = runRow("RRR_MAPPED", null, ME, resultFile("MAP_1", 3, "MAP_1_result.json"), 3)
        mapped.ruleSetId = null; mapped.reconciliationMappingId = "MAP_1"
        Map removed = runRow("RRR_REMOVED", "RS_G", ME, "reconciliation-runs/RS_G/20251201-000000000/RS_G_old_result.json", 1)
        removed.resultRemovedDate = Timestamp.valueOf("2026-01-02 00:00:00")
        runRow("RRR_FAILED", "RS_G", ME, null, 4, ReconciliationOutputSupport.STATUS_FAILED)
        runRow("RRR_LIVE", "RS_G", ME, null, 5, ReconciliationOutputSupport.STATUS_RUNNING)
        runRow("RRR_NO_DATA", "RS_G", ME, null, 6, ReconciliationOutputSupport.STATUS_NO_DATA)

        assertEquals(["RRR_LIVE", "RRR_FAILED", "RS_G_1_result.json"], names(list("RS_G")))
        assertEquals(["MAP_1_result.json"], names(list("MAP_1")))
        assertEquals(["RRR_LIVE", "RRR_FAILED", "MAP_1_result.json", "RS_OTHER_RUN_result.json", "RS_G_1_result.json"], names(list()))
    }

    @Test
    void aHeaderIsReadOnlyForThePagesRowsAndNoFileIsWalked() {
        myFinishedRuns(3)
        otherRuns(2)
        resultFile("RS_G", 9, "RS_G_orphan_result.json")
        watchReads()

        Map listed = list(null, 0, 1)

        assertEquals(["RS_G_3_result.json"], names(listed))
        assertEquals(["RS_G_3_result.json"], headerReads)
        assertEquals([], accessChecks, "the database list checks no file's owner")
        assertEquals(0, globalOwnerQueries(), "the database list reads no other tenant's rows")
    }

    @Test
    void theListMatchesTheWalkWhereNoResultIsRemovedOrUnnamed() {
        myFinishedRuns(3)
        runRow("RRR_G_FAILED", "RS_G", ME, null, 4, ReconciliationOutputSupport.STATUS_FAILED)
        otherRuns(1)
        new File(root, "reconciliation-runs/RS_K1/20260102-000000000/RS_K1_orphan_result.json").delete()

        Map fromRows = list()
        Map fromWalk = walk()

        assertEquals(fromWalk.generatedOutputs, fromRows.generatedOutputs)
        assertEquals(fromWalk.pagination, fromRows.pagination)
    }

    @Test
    void aSearchStillWalksTheFiles() {
        myRuns()

        Map found = ReconciliationOutputSupport.listGeneratedOutputs(ec(), null, null, "orphan", 0, 50)

        assertEquals(["RS_G_orphan_result.json"], names(found))
    }

    @Test
    void thePurgeMarksEveryTenantsRowsOfTheFilesItDeleted() {
        myFinishedRuns(2)
        otherRuns(1)
        Map recent = runRow("RRR_G9", "RS_G", ME, resultFile("RS_G", 9, "RS_G_9_result.json"), 9)
        def purgeEc = ec()

        Map purged = ReconciliationOutputSupport.purgeGeneratedOutputFiles(purgeEc, 3,
                "runtime://datamanager/reconciliation-runs", true)

        Map<String, Object> marked = runResults.collectEntries { [(it.reconciliationRunResultId): it.resultRemovedDate] }
        assertEquals(purgeEc.user.nowTimestamp, marked.RRR_G1)
        assertEquals(purgeEc.user.nowTimestamp, marked.RRR_G2)
        assertEquals(purgeEc.user.nowTimestamp, marked.RRR_K1)
        assertEquals(null, recent.resultRemovedDate, "a result the purge kept stays listed")
        assertTrue(purged.statusMessage.toString().contains("RunRowsMarkedRemoved=3"), purged.statusMessage.toString())
        assertEquals(["RS_G_9_result.json"], names(list()))
    }

    @Test
    void aSingleDeleteMarksOnlyItsTenantsRow() {
        myFinishedRuns(2)
        Map theirs = runRow("RRR_K_SAME_FILE", "RS_G", OTHER, "reconciliation-runs/RS_G/20260101-000000000/RS_G_1_result.json", 1)

        Map deleted = ReconciliationOutputSupport.deleteGeneratedOutputFile(ec(),
                "reconciliation-runs/RS_G/20260101-000000000/RS_G_1_result.json")

        assertTrue(deleted.deleted as boolean)
        assertEquals(Timestamp.valueOf("2026-01-10 00:00:00"), runResults.find { it.reconciliationRunResultId == "RRR_G1" }.resultRemovedDate)
        assertEquals(null, theirs.resultRemovedDate, "another tenant's row is never marked by my delete")
        assertEquals(["RS_G_2_result.json"], names(list()))
    }

    @Test
    void deletingASavedRunFindsTheFilesNoRowNames() {
        myRuns()
        otherRuns(1)

        List<String> files = ReconciliationOutputSupport.savedRunResultFileNames(ec(), "RS_G").collect { it.tokenize("/").last() }

        assertEquals(["RS_G_1_result.json", "RS_G_3_result.json", "RS_G_orphan_result.json"], files.sort())
    }

    /**
     * DRP-246: the tenant's legacy flat outputs (one output folder, no run folder) go with a saved run only when their own
     * header names that run. Every one of them was listed, so deleting any run deleted all of the tenant's legacy results.
     */
    @Test
    void deletingASavedRunTakesOnlyTheLegacyOutputsThatNameIt() {
        myRuns()
        File legacyDir = legacyOutputDir()
        legacyDir.mkdirs()
        new File(legacyDir, "rs-g-legacy-result.json").text = '{"metadata":{"savedRunId":"RS_G"},"summary":{},"differences":[]}'
        new File(legacyDir, "another-run-legacy-result.json").text = '{"metadata":{"savedRunId":"RS_OTHER"},"summary":{},"differences":[]}'
        new File(legacyDir, "no-header-legacy-result.json").text = '{"differences":[]}'

        List<String> files = ReconciliationOutputSupport.savedRunResultFileNames(ec(), "RS_G").collect { it.tokenize("/").last() }

        assertEquals(["RS_G_1_result.json", "RS_G_3_result.json", "RS_G_orphan_result.json", "rs-g-legacy-result.json"], files.sort(),
                "another run's legacy output, or one that names no run, is not this run's to delete")
        assertEquals(3, ReconciliationOutputSupport.listGeneratedOutputFiles(ec()).count { it.file?.parentFile == legacyDir },
                "the tenant-wide list still shows every legacy output")
    }

    /** The active tenant's legacy flat output folder (TenantAccessSupport.resolveGenericOutputLocation), under the temp root. */
    File legacyOutputDir() {
        def ec = ec()
        return ec.resource.getLocationReference(TenantAccessSupport.resolveGenericOutputLocation(ec)).getFile() as File
    }

    /** ec.resource over a temp data-manager root: runtime://datamanager and every location under it. */
    static class DataManagerResource {
        // the legacy flat outputs' temp root, under the data-manager root so the test owns it
        Map<String, Object> properties = ["reconciliation.temp.location": "runtime://datamanager/tmp/reconciliation/generic"]
        final File root

        DataManagerResource(File root) { this.root = root }

        Object getLocationReference(String location) {
            String base = "runtime://datamanager"
            if (location == base) return new Expando(getFile: { -> root }, getExists: { -> root.exists() })
            if (location?.startsWith(base + "/")) {
                File file = new File(root, location.substring(base.length() + 1))
                return new Expando(getFile: { -> file }, getExists: { -> file.exists() })
            }
            return null
        }
    }
}
