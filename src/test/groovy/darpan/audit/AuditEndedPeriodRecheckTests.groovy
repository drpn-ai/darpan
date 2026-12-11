package darpan.audit

import darpan.reconciliation.core.ReconciliationServices
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull

/**
 * DAR-BE-476. An audit that re-checks its ended periods adds, to each morning, keyed re-checks of every open finding of a
 * period before the morning's own (Malbon, DAR-CLIENT-017: November's findings, last seen 2026-12-01, still showed fixed
 * orders as outstanding). These are the pure halves: which findings, in what batches, and which window names the run.
 * No Moqui boot.
 */
class AuditEndedPeriodRecheckTests {

    private static Map f(String id, String check, String key, String period) {
        [findingId: id, checkId: check, recordKey: key, period: period]
    }

    private static String k(String... fields) { fields.join(ReconciliationServices.COMPOSITE_KEY_DELIMITER) }

    @Test
    void onlyPeriodsBeforeTheMorningsAreReChecked() {
        List<Map> batches = AuditAutomationSupport.endedPeriodBatches([f("F-1", "C", "1", "2026-11"), f("F-2", "C", "2", "2026-12"),
                f("F-3", "C", "3", "2026-10")], ["2026-12"] as Set, 100)
        assertEquals([[period: "2026-10", recordKeys: ["3"]], [period: "2026-11", recordKeys: ["1"]]], batches,
                "oldest first; the morning's own period is its window's, never a keyed re-check")
    }

    // How far back (recheckPeriodsBack): only the most recent ended periods; null or below 1, every one since go-live.
    @Test
    void howFarBackKeepsOnlyTheMostRecentEndedPeriods() {
        List<Map> open = [f("F-1", "C", "1", "2026-09"), f("F-2", "C", "2", "2026-10"), f("F-3", "C", "3", "2026-11"),
                          f("F-4", "C", "4", "2026-12")]
        assertEquals([[period: "2026-11", recordKeys: ["3"]]],
                AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 100, 1), "1: last month only")
        assertEquals(["2026-10", "2026-11"], AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 100, 2)*.period)
        assertEquals(["2026-09", "2026-10", "2026-11"], AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 100, null)*.period)
        assertEquals(["2026-09", "2026-10", "2026-11"], AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 100, 0)*.period)
        assertEquals(["2026-09", "2026-10", "2026-11"], AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 100, 12)*.period,
                "more than there are: all of them")
    }

    // Counted in periods with open findings: a month with nothing open costs nothing and does not use up the count.
    @Test
    void aMonthWithNothingOpenDoesNotUseUpHowFarBack() {
        List<Map> open = [f("F-1", "C", "1", "2026-09"), f("F-3", "C", "3", "2026-11")]
        assertEquals(["2026-09", "2026-11"], AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 100, 2)*.period)
    }

    // The 1st of a month: its morning reads the period just ended (report day = the day before), so that period is the
    // morning's own and only the ones before it are keyed.
    @Test
    void aMorningThatStillReadsLastMonthLeavesItToTheMorning() {
        List<Map> batches = AuditAutomationSupport.endedPeriodBatches([f("F-1", "C", "1", "2026-11"), f("F-2", "C", "2", "2026-10")],
                ["2026-11"] as Set, 100)
        assertEquals([[period: "2026-10", recordKeys: ["2"]]], batches)
    }

    // A past period's findings are batched as "Re-check all" batches them (DRP-236): an order's lines ride together, at most
    // max orders a batch, each key once even when two checks of the automation found it.
    @Test
    void aPeriodsFindingsAreBatchedByOrder() {
        List<Map> open = [f("F-1", "R4", k("100", "01"), "2026-11"), f("F-2", "R4", k("100", "02"), "2026-11"),
                          f("F-3", "R8", k("100", "01"), "2026-11"), f("F-4", "R4", k("101", "01"), "2026-11"),
                          f("F-5", "R4", k("102", "01"), "2026-11")]
        List<Map> batches = AuditAutomationSupport.endedPeriodBatches(open, ["2026-12"] as Set, 2)
        assertEquals([[period: "2026-11", recordKeys: [k("100", "01"), k("100", "02"), k("101", "01")]],
                      [period: "2026-11", recordKeys: [k("102", "01")]]], batches)
    }

    @Test
    void nothingOpenBeforeOrNoMorningWindowMeansNoReChecks() {
        assertEquals([], AuditAutomationSupport.endedPeriodBatches([f("F-1", "C", "1", "2026-12")], ["2026-12"] as Set, 100))
        assertEquals([], AuditAutomationSupport.endedPeriodBatches([], ["2026-12"] as Set, 100))
        assertEquals([], AuditAutomationSupport.endedPeriodBatches([f("F-1", "C", "1", "2026-11")], [] as Set, 100),
                "a morning with no window of its own (before go-live) adds none")
        assertEquals([], AuditAutomationSupport.endedPeriodBatches([f("F-1", "C", "1", null)], ["2026-12"] as Set, 100))
    }

    // The run update's stamp and the after-audit claim are the morning's: a keyed re-check of November after December's
    // window must not name the run "2026-11 / 2026-11-30".
    @Test
    void theRunIsNamedByItsLastWindowThatIsNotAKeyedReCheck() {
        Map december = [auditPeriod: "2026-12", auditReportDate: "2026-12-10"]
        Map november = [auditPeriod: "2026-11", auditReportDate: "2026-11-30", auditVerifyKeys: ["1"]]
        assertEquals(december, AuditAutomationSupport.namingWindow([december, november, november]))
        assertEquals(december, AuditAutomationSupport.namingWindow([december]))
    }

    @Test
    void aVerifysOwnRunIsStillNamedByItsWindow() {
        Map november = [auditPeriod: "2026-11", auditReportDate: "2026-11-30", auditVerifyKeys: ["1"]]
        assertEquals(november, AuditAutomationSupport.namingWindow([november]), "Re-check all: every window is keyed")
        assertNull(AuditAutomationSupport.namingWindow([]))
        assertNull(AuditAutomationSupport.namingWindow(null))
    }
}
