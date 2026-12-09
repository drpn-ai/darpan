package darpan.migration

import darpan.common.DarpanEntityConstants
import darpan.reconciliation.support.FakeEntityFacade
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-385: RUN_RESULT_REMOVED_FILES marks the run rows whose result file the purge or a delete already removed. */
class RunResultRemovedFilesTests {
    static final Timestamp NOW = Timestamp.valueOf("2026-12-09 12:00:00")

    @TempDir
    File root

    List<Map> rows = []

    Map row(String id, String tenant, String status, String path, boolean fileThere) {
        if (path && fileThere) {
            File file = new File(root, path)
            file.parentFile.mkdirs()
            file.text = "{}"
        }
        String runFolder = path?.startsWith("reconciliation-runs/") ? path.tokenize("/")[1] : null
        Map r = [reconciliationRunResultId: id, companyUserGroupId: tenant, statusEnumId: status, resultDataManagerPath: path,
                 savedRunId: runFolder]
        rows.add(r)
        return r
    }

    def ec() {
        return new Expando(
                resource: new Expando(properties: [:], getLocationReference: { String location ->
                    location == "runtime://datamanager" ? new Expando(getFile: { -> root }) : null
                }),
                user: new Expando(userId: "_NA_", nowTimestamp: NOW),
                entity: new FakeEntityFacade(tables: [(DarpanEntityConstants.RECONCILIATION_RUN_RESULT): rows]))
    }

    void fixture() {
        row("GONE_G", "GORJANA", "AUT_STAT_SUCCESS", "reconciliation-runs/RS_G/20261101-000000000/RS_G_result.json", false)
        row("GONE_K", "KREWE", "AUT_STAT_FAILED", "reconciliation-runs/RS_K/20261101-000000000/RS_K_result.json", false)
        row("HERE", "GORJANA", "AUT_STAT_SUCCESS", "reconciliation-runs/RS_G/20261208-000000000/RS_G_result.json", true)
        row("LIVE", "GORJANA", "AUT_STAT_RUNNING", "reconciliation-runs/RS_G/20261209-000000000/RS_G_result.json", false)
        row("BARE", "GORJANA", "AUT_STAT_SUCCESS", "legacy_result.json", false)
        row("NO_PATH", "GORJANA", "AUT_STAT_FAILED", null, false)
        Map already = row("ALREADY", "GORJANA", "AUT_STAT_SUCCESS", "reconciliation-runs/RS_G/20261001-000000000/RS_G_result.json", false)
        already.resultRemovedDate = Timestamp.valueOf("2026-12-01 00:00:00")
    }

    void file(String path) {
        File f = new File(root, path)
        f.parentFile.mkdirs()
        f.text = "{}"
    }

    Map<String, Object> marks() { rows.collectEntries { [(it.reconciliationRunResultId): it.resultRemovedDate] } }

    @Test
    void theDryRunCountsPerTenantAndMarksNothing() {
        fixture()

        Map result = RunResultRemovedFiles.run(ec(), true)

        assertEquals(2, result.wouldMark)
        assertEquals(0L, result.marked)
        assertEquals([1, 1, 1], [result.present, result.live, result.bare])
        assertTrue(result.messages.any { it.contains("GORJANA: 1") } && result.messages.any { it.contains("KREWE: 1") }, "${result.messages}")
        assertEquals([GONE_G: null, GONE_K: null, HERE: null, LIVE: null, BARE: null, NO_PATH: null,
                      ALREADY: Timestamp.valueOf("2026-12-01 00:00:00")], marks())
    }

    @Test
    void theRunMarksOnlyRowsWhoseFileIsGone() {
        fixture()

        Map result = RunResultRemovedFiles.run(ec(), false)

        assertEquals(2L, result.marked)
        Map<String, Object> m = marks()
        assertEquals(NOW, m.GONE_G)
        assertEquals(NOW, m.GONE_K)
        assertNull(m.HERE, "a row whose file is there stays listed")
        assertNull(m.LIVE, "a live row's file may not be written yet")
        assertNull(m.BARE, "a bare legacy name's folder depends on the tenant: left alone")
        assertNull(m.NO_PATH)
        assertEquals(Timestamp.valueOf("2026-12-01 00:00:00"), m.ALREADY, "a row already marked keeps its date")
    }

    @Test
    void aSecondRunMarksNothing() {
        fixture()
        RunResultRemovedFiles.run(ec(), false)

        Map again = RunResultRemovedFiles.run(ec(), false)

        assertEquals(0L, again.marked)
        assertEquals(0, again.wouldMark)
        assertNotNull(marks().GONE_G)
    }

    @Test
    void theReportCountsResultFilesNoRunRowNamesByTheirFoldersOwner() {
        fixture()
        file("reconciliation-runs/RS_G/20261102-000000000/RS_G_result.json")        // GORJANA's run, but no row names it
        file("reconciliation-runs/RS_GONE/20261102-000000000/RS_GONE_result.json")  // no run row for this run at all
        file("reconciliation-runs/RS_G/20261102-000000000/orders.csv")              // an input, not a result
        file("reconciliation-runs/RS_G/20261001-000000000/RS_G_result.json")        // its row is already marked removed: named

        Map result = RunResultRemovedFiles.run(ec(), true)

        assertEquals(2, result.orphans, "${result.messages}")
        assertEquals(["(no run row for this run)": 1, GORJANA: 1], result.orphansPerOwner)
        assertTrue(result.messages.any { it.startsWith("Result files no run row names: 2") }, "${result.messages}")
        assertEquals(2, result.wouldMark, "the walk counts and marks nothing")
        Map ran = RunResultRemovedFiles.run(ec(), false)
        assertEquals(2, ran.orphans, "a real run counts the same files and deletes none")
        assertEquals(2, marks().values().count { it == NOW }, "and marks only the rows whose file is gone")
    }

    @Test
    void theReportSaysWhenTheTenantListIndexCannotBeChecked() {
        fixture()

        Map result = RunResultRemovedFiles.run(ec(), true)

        assertTrue(result.messages.any { it.startsWith("Index RECRES_TENANT_CREATED (companyUserGroupId, createdDate): could not check") },
                "${result.messages}")
        assertEquals(2, result.wouldMark, "the run goes on without it")
    }
}
