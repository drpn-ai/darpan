package darpan.audit

import darpan.reconciliation.support.SharedMoqui
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-089 — the findings ledger's writers, record#CheckFindings and close#ResolvedFindings, against real
 * entities. Each test uses its own record keys, so the class-wide database never couples two tests.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditLedgerServicesSmokeTests {

    private static final String SVC = "audit.AuditLedgerServices"
    private static final String GORJANA = "GORJANA"
    private static final String KREWE = "KREWE"
    private static final String CHECK = "TLED_CHECK"        // tests R4 and R9
    private static final String CHECK_R4 = "TLED_CHECK0"
    private static final String KREWE_CHECK = "TLED_CHECK_K"

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-ledger")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml")
        [GORJANA, KREWE].each { insert("moqui.security.UserGroup", [userGroupId: it, description: it]) }
        insert("darpan.audit.Audit", [auditId: "TLED_AUDIT", companyUserGroupId: GORJANA, auditCode: "month-close", auditName: "Month close", periodEnumId: "AUDP_MONTH"])
        insert("darpan.audit.Audit", [auditId: "TLED_AUDIT2", companyUserGroupId: GORJANA, auditCode: "daily-ops", auditName: "Daily ops", periodEnumId: "AUDP_DAY"])
        insert("darpan.audit.Audit", [auditId: "TLED_K_AUDIT", companyUserGroupId: KREWE, auditCode: "month-close", auditName: "Month close", periodEnumId: "AUDP_MONTH"])
        ["R1", "R4", "R9"].each { String code ->
            insert("darpan.audit.AuditStatement", [statementId: "TLED_${code}".toString(), companyUserGroupId: GORJANA, auditId: "TLED_AUDIT",
                    statementCode: code, categoryEnumId: "AUDC_REFUNDS_CREDITS", weightEnumId: "AUDSW_DERIVED", statementText: "${code} text".toString()])
        }
        // The second audit has its own R4: codes are unique within an audit, not across the tenant.
        insert("darpan.audit.AuditStatement", [statementId: "TLED_R4_OPS", companyUserGroupId: GORJANA, auditId: "TLED_AUDIT2",
                statementCode: "R4", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", statementText: "ops R4"])
        insert("darpan.audit.AuditCheck", [checkId: "TLED_CHECK_DUP", companyUserGroupId: GORJANA, checkCode: "both-r4", label: "both R4s"])
        [["TLED_CHECK_DUP", "TLED_R4"], ["TLED_CHECK_DUP", "TLED_R4_OPS"]].each { List<String> link ->
            insert("darpan.audit.AuditStatementCheck", [checkId: link[0], statementId: link[1], companyUserGroupId: GORJANA])
        }
        insert("darpan.audit.AuditStatement", [statementId: "TLED_K_R4", companyUserGroupId: KREWE, auditId: "TLED_K_AUDIT",
                statementCode: "R4", categoryEnumId: "AUDC_REFUNDS_CREDITS", weightEnumId: "AUDSW_FIRM", statementText: "krewe R4"])
        insert("darpan.audit.AuditCheck", [checkId: CHECK, companyUserGroupId: GORJANA, checkCode: "returns-vs-credit-memos",
                label: "OMS returns against NetSuite credit memos"])
        insert("darpan.audit.AuditCheck", [checkId: CHECK_R4, companyUserGroupId: GORJANA, checkCode: "r4-only", label: "R4 only"])
        insert("darpan.audit.AuditCheck", [checkId: KREWE_CHECK, companyUserGroupId: KREWE, checkCode: "krewe", label: "krewe"])
        [[CHECK, "TLED_R4"], [CHECK, "TLED_R9"], [CHECK_R4, "TLED_R4"]].each { List<String> link ->
            insert("darpan.audit.AuditStatementCheck", [checkId: link[0], statementId: link[1], companyUserGroupId: GORJANA])
        }
        insert("darpan.audit.AuditStatementCheck", [checkId: KREWE_CHECK, statementId: "TLED_K_R4", companyUserGroupId: KREWE])
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    @Test
    void aFindingIsFoundStaysOpenIsFixedAndReopensKeepingItsId() {
        Map day1 = record(CHECK, "2026-10-07", [finding("R4", "LIFE-1")])
        assertEquals(1, day1.foundCount)
        String id = (day1.findingIds as List)[0]
        assertTrue(id.startsWith("F-"), "the stored id is the JSON id: ${id}")
        Map f = row(id)
        assertEquals("AUDFS_OPEN", f.stateEnumId, "open the morning it is found: there is no pending state")
        assertEquals(Date.valueOf("2026-10-07"), f.firstFoundDate)
        assertEquals(1L, f.timesSeen as Long)

        Map day2 = record(CHECK, "2026-10-08", [finding("R4", "LIFE-1")])
        assertEquals([1, 0], [day2.stillOpenCount, day2.foundCount])
        f = row(id)
        assertEquals("AUDFS_OPEN", f.stateEnumId)
        assertEquals([Date.valueOf("2026-10-08"), 2L], [f.lastSeenDate, f.timesSeen as Long])

        record(CHECK, "2026-10-09", [])
        Map closed = close(CHECK, "2026-10-09", "AUDCS_RAN", ["LIFE-1"])
        assertEquals([id], closed.closedFindingIds)
        f = row(id)
        assertEquals(["AUDFS_FIXED", "AUDAT_CHECK", CHECK], [f.stateEnumId, f.closedByTypeEnumId, f.closedById])
        assertTrue(f.closedStamp != null)

        Map day4 = record(CHECK, "2026-10-10", [finding("R4", "LIFE-1")])
        assertEquals([id], day4.findingIds, "reported again: the same finding, not a new one")
        assertEquals(1, day4.reopenedCount)
        f = row(id)
        assertEquals("AUDFS_OPEN", f.stateEnumId)
        assertEquals(Date.valueOf("2026-10-07"), f.firstFoundDate, "reopening keeps the first-found day")
        assertEquals(3L, f.timesSeen as Long)
        assertNull(f.closedStamp)
        assertNull(f.closedById)

        List events = events(id)
        assertEquals(["AUDFE_FOUND", "AUDFE_STILL_OPEN", "AUDFE_FIXED", "AUDFE_REOPENED"], events*.eventTypeEnumId)
        assertEquals(["2026-10-07", "2026-10-08", "2026-10-09", "2026-10-10"].collect { Date.valueOf(it) }, events*.eventDate)
        assertEquals([GORJANA] as Set, events*.companyUserGroupId as Set)
        assertEquals([CHECK] as Set, events*.byId as Set)
    }

    @Test
    void aPartialOrSkippedCheckClosesNothing() {
        String id = (record(CHECK, "2026-10-07", [finding("R4", "PART-1")]).findingIds as List)[0]
        ["AUDCS_PARTIAL", "AUDCS_NOT_RUN"].each { String status ->
            Map out = close(CHECK, "2026-10-08", status, ["PART-1"])
            assertEquals(0, out.closedCount, status)
            assertTrue((out.skippedReason as String)?.contains(status), "says why nothing closed: ${out.skippedReason}")
        }
        assertEquals("AUDFS_OPEN", row(id).stateEnumId)
        assertEquals(["AUDFE_FOUND"], events(id)*.eventTypeEnumId)
    }

    @Test
    void aRecordTheCheckDidNotLookAtStaysOpen() {
        String id = (record(CHECK_R4, "2026-10-07", [finding("R4", "UNSEEN-1")]).findingIds as List)[0]
        assertEquals(0, close(CHECK_R4, "2026-10-08", "AUDCS_RAN", ["SOMETHING-ELSE"]).closedCount)
        assertEquals("AUDFS_OPEN", row(id).stateEnumId)
    }

    @Test
    void aSecondRunTheSameMorningRefreshesTheEvidenceAndWritesNoEvent() {
        String id = (record(CHECK, "2026-10-07", [finding("R4", "RERUN-1")]).findingIds as List)[0]
        Map again = finding("R4", "RERUN-1") + [headline: "Refreshed headline",
                records: [[systemEnumId: "NETSUITE_SUITEQL", recordType: "creditMemo", recordId: "CM-2"]]]
        Map out = record(CHECK, "2026-10-07", [again])
        assertEquals([1, 0, 0], [out.refreshedCount, out.foundCount, out.stillOpenCount])
        Map f = row(id)
        assertEquals(["Refreshed headline", 1L], [f.headline, f.timesSeen as Long])
        assertEquals(["AUDFE_FOUND"], events(id)*.eventTypeEnumId)
        assertEquals(["CM-2"], records(id)*.recordId, "the latest read replaces the records")
    }

    /**
     * DAR-BE-118 (Aditi 2026-10-23, "i dont see the enhanced comments"): a later run the same morning that looked at the
     * record and did not report it closes the finding, and when the run named why (a conclusion the statement does not
     * count, e.g. a lost warranty credited in NetSuite) the closed finding says so.
     */
    @Test
    void aLaterRunTheSameMorningClosesWhatItNoLongerReportsAndSaysWhy() {
        insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Conclusion"])
        insert("moqui.basic.Enumeration", [enumId: "CONC_TEST_EXPLAINED", enumTypeId: "DarpanConclusion",
                                           description: "Lost warranty, credited in NetSuite"])
        List sameIds = record(CHECK, "2026-10-07", [finding("R4", "SAME-1"), finding("R4", "SAME-2")]).findingIds as List
        String id = sameIds[0]
        Map out = ec.service.sync().name("${SVC}.close#ResolvedFindings").parameters([companyUserGroupId: GORJANA, checkId: CHECK,
                reportDate: Date.valueOf("2026-10-07"), checkStamp: Timestamp.valueOf("2026-10-07 18:30:00"), checkStatusEnumId: "AUDCS_RAN",
                examinedRecordKeys: ["SAME-1", "SAME-2"], reportedFindingIds: [sameIds[1]],
                explanations: ["SAME-1": [conclusionEnumId: "CONC_TEST_EXPLAINED", diagnosisText: "Lost warranty, credited in NetSuite",
                                          headline: "Return SAME-1: Lost warranty, credited in NetSuite"]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals([id], out.closedFindingIds, "SAME-2 was reported again by this run, so it stays")
        Map f = row(id)
        assertEquals(["AUDFS_FIXED", "CONC_TEST_EXPLAINED", "Lost warranty, credited in NetSuite", "Return SAME-1: Lost warranty, credited in NetSuite"],
                [f.stateEnumId, f.conclusionEnumId, f.diagnosisText, f.headline])

        // Closed before its cause was known (no reason saved): a later run that names the cause fills it in, nothing else.
        String bare = (record(CHECK, "2026-10-08", [finding("R4", "SAME-3")]).findingIds as List)[0]
        close(CHECK, "2026-10-09", "AUDCS_RAN", ["SAME-3"])
        Timestamp closedAt = row(bare).closedStamp as Timestamp
        ec.service.sync().name("${SVC}.close#ResolvedFindings").parameters([companyUserGroupId: GORJANA, checkId: CHECK,
                reportDate: Date.valueOf("2026-10-10"), checkStamp: Timestamp.valueOf("2026-10-10 06:12:00"), checkStatusEnumId: "AUDCS_RAN",
                examinedRecordKeys: ["SAME-3"], reportedFindingIds: [],
                explanations: ["SAME-3": [conclusionEnumId: "CONC_TEST_EXPLAINED", diagnosisText: "Lost warranty, credited in NetSuite"]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(["AUDFS_FIXED", "CONC_TEST_EXPLAINED", closedAt], [row(bare).stateEnumId, row(bare).conclusionEnumId, row(bare).closedStamp])
    }

    /**
     * DAR-BE-294 (gorjana R10 read every NetSuite line, 2026-11-17): a run explains ~110k examined lines as expected. Naming
     * every explained key in one query broke the close (H2: "Invalid value 107431 for parameter index"), so nothing closed.
     */
    @Test
    void aRunThatExplainsAHundredThousandRecordsStillClosesAndExplains() {
        insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Conclusion"])
        insert("moqui.basic.Enumeration", [enumId: "CONC_TEST_NOT_OPEN", enumTypeId: "DarpanConclusion", description: "Not open in NetSuite"])
        String open = (record(CHECK, "2026-11-09", [finding("R4", "BIG-OPEN")]).findingIds as List)[0]
        String bare = (record(CHECK, "2026-11-09", [finding("R4", "BIG-BARE")]).findingIds as List)[0]
        close(CHECK, "2026-11-10", "AUDCS_RAN", ["BIG-BARE"])
        Map why = [conclusionEnumId: "CONC_TEST_NOT_OPEN", diagnosisText: "Not open in NetSuite"]
        Map explanations = (1..120000).collectEntries { ["LINE-${it}".toString(), why] }
        explanations["BIG-OPEN"] = why
        explanations["BIG-BARE"] = why
        Map out = ec.service.sync().name("${SVC}.close#ResolvedFindings").parameters([companyUserGroupId: GORJANA, checkId: CHECK,
                reportDate: Date.valueOf("2026-11-17"), checkStamp: Timestamp.valueOf("2026-11-17 09:30:00"), checkStatusEnumId: "AUDCS_RAN",
                examinedRecordKeys: explanations.keySet() as List, reportedFindingIds: [], explanations: explanations]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals([open], out.closedFindingIds)
        assertEquals(["AUDFS_FIXED", "CONC_TEST_NOT_OPEN"], [row(open).stateEnumId, row(open).conclusionEnumId])
        assertEquals("CONC_TEST_NOT_OPEN", row(bare).conclusionEnumId, "closed earlier with no reason: takes this run's")
    }

    @Test
    void recordsStoreTheRootSystemAndTheEvidenceIsKept() {
        Map f = finding("R4", "EVID-1") + [expectedAmount: "160.23", actualAmount: "160.22", currencyUomId: "USD",
                expectedSource: "Shopify refund transactions", actualSource: "NetSuite credit memo total",
                ruleText: "Credit memo total equals the refund given, to the cent.",
                records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "return", recordId: "M258615", recordStatus: "Completed"],
                          [systemEnumId: "NETSUITE_SUITEQL", recordType: "creditMemo", recordId: "CM-88213", internalId: 51000002L, recordStatus: "Open"]],
                checks: [[label: "NetSuite has a credit memo for the return", passed: true, value: "CM-88213"],
                         [label: "Memo total equals the refund", passed: false, value: "160.22 vs 160.23"]]]
        String id = (record(CHECK, "2026-10-07", [f]).findingIds as List)[0]
        Map stored = row(id)
        assertEquals(new BigDecimal("-0.01"), (stored.differenceAmount as BigDecimal).stripTrailingZeros(), "actual - expected")
        assertEquals(["OMS", "NETSUITE"], records(id)*.systemEnumId, "root systems, never the endpoints")
        assertEquals(["01", "02"], records(id)*.recordSeqId)
        assertEquals("51000002", records(id)[1].internalId)
        List checks = ec.entity.find("darpan.audit.AuditFindingCondition").condition("findingId", id)
                .orderBy("sequenceNum").useCache(false).list()
        assertEquals(["Y", "N"], checks*.passed)
        assertEquals("160.22 vs 160.23", checks[1].checkValue)
    }

    // DAR-BE-254 (RAILS 2026-11-12: the ship-group check moved R8 -> R10 and every order showed under both). A check moved to
    // another statement takes its open finding with it; a copy already opened there closes the one left behind.
    @Test
    void aCheckMovedToAnotherStatementTakesItsOpenFindingWithIt() {
        insert("darpan.audit.AuditCheck", [checkId: "TLED_MOVE", companyUserGroupId: GORJANA, checkCode: "moves", label: "moves"])
        insert("darpan.audit.AuditStatementCheck", [checkId: "TLED_MOVE", statementId: "TLED_R1", companyUserGroupId: GORJANA])
        String moved = (record("TLED_MOVE", "2026-10-07", [finding("R1", "MOVE-1")]).findingIds as List)[0]
        String leftBehind = (record("TLED_MOVE", "2026-10-07", [finding("R1", "MOVE-2")]).findingIds as List)[0]
        // MOVE-2 already has a copy under R4, as prod had (opened after the move, before this change): made while the
        // check still tested both statements, then the check leaves R1.
        insert("darpan.audit.AuditStatementCheck", [checkId: "TLED_MOVE", statementId: "TLED_R4", companyUserGroupId: GORJANA])
        String copy = (record("TLED_MOVE", "2026-10-08", [finding("R4", "MOVE-2")]).findingIds as List)[0]
        assertTrue(copy != leftBehind, "set-up: the copy under R4 is its own finding")
        ec.entity.find("darpan.audit.AuditStatementCheck").condition("checkId", "TLED_MOVE").condition("statementId", "TLED_R1")
                .disableAuthz().deleteAll()

        Map out = record("TLED_MOVE", "2026-10-09", [finding("R4", "MOVE-1"), finding("R4", "MOVE-2")])

        assertEquals([moved, copy], out.findingIds, "MOVE-1 keeps its finding, now under R4; MOVE-2 keeps the R4 copy")
        assertEquals(0, out.foundCount, "nothing is opened twice")
        assertEquals("TLED_R4", row(moved).statementId)
        assertEquals("AUDFS_OPEN", row(moved).stateEnumId)
        assertEquals(Date.valueOf("2026-10-07"), row(moved).firstFoundDate, "its history moves with it")
        assertEquals("AUDFS_FIXED", row(leftBehind).stateEnumId, "the copy left under R1 closes")
        assertEquals("Moved to R4 with its check; reported there.", row(leftBehind).diagnosisText)
        assertEquals(1L, ec.entity.find("darpan.audit.AuditFinding").condition("recordKey", "MOVE-2")
                .condition("stateEnumId", "AUDFS_OPEN").count(), "one open finding per problem")
    }

    // DRP-171: one morning's findings are read once, in batches, and kept current as they are written. New findings are inserted,
    // a known one has its evidence replaced, a record reported twice in one call is one finding, and a rerun the same morning
    // writes no event.
    @Test
    void oneMorningsWritesReadEachFindingOnceAndARerunCountsNothingTwice() {
        Map before = finding("R4", "BATCH-OLD") + [records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "return", recordId: "OLD-A"],
                                                            [systemEnumId: "NETSUITE", recordType: "creditMemo", recordId: "CM-OLD"]]]
        String old = (record(CHECK, "2026-10-14", [before]).findingIds as List)[0]

        Map now = finding("R4", "BATCH-OLD") + [headline: "Read again", records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "return", recordId: "OLD-B"]],
                                                checks: [[label: "one", passed: true, value: "1"], [label: "two", passed: false, value: "2"]]]
        List morning = [finding("R4", "BATCH-1"), now, finding("R9", "BATCH-2"), finding("R4", "BATCH-1") + [headline: "BATCH-1 again"]]
        Map out = record(CHECK, "2026-10-15", morning)

        List ids = out.findingIds as List
        assertEquals([2, 1, 1, 0], [out.foundCount, out.stillOpenCount, out.refreshedCount, out.reopenedCount + out.backdatedCount],
                "two found, the old one still open, and the second BATCH-1 refreshes the first")
        assertEquals(ids[0], ids[3], "a record reported twice in one call is one finding")
        assertEquals(old, ids[1])
        assertEquals(["OLD-B"], records(old)*.recordId, "the old read's records are replaced")
        assertEquals(["one", "two"], ec.entity.find("darpan.audit.AuditFindingCondition").condition("findingId", old)
                .orderBy("sequenceNum").useCache(false).list()*.label)
        assertEquals(["Read again", "BATCH-1 again"], [row(old).headline, row(ids[0] as String).headline])
        assertEquals([["BATCH-1"], ["BATCH-2"]], [records(ids[0] as String)*.recordId, records(ids[2] as String)*.recordId])
        long eventsAfterMorning = ec.entity.find("darpan.audit.AuditFindingEvent").condition("findingId", EntityCondition.IN, ids.toUnique()).count()
        assertEquals(3L + 1L, eventsAfterMorning, "found x2, stillOpen x1, plus the old one's found on the 14th")

        Map rerun = record(CHECK, "2026-10-15", morning)
        assertEquals(ids, rerun.findingIds)
        assertEquals(eventsAfterMorning, ec.entity.find("darpan.audit.AuditFindingEvent").condition("findingId", EntityCondition.IN, ids.toUnique()).count(),
                "a rerun the same morning never double-counts")
        assertEquals(["OLD-B"], records(old)*.recordId)
    }

    // DRP-171: a known finding's records and evidence checks are left as they are when the latest read says the same, and
    // replaced when any part differs, down to one record's data or one check's value.
    @Test
    void aKnownFindingsEvidenceIsReplacedWhenAnyPartOfItChanges() {
        Closure<Map> read = { String data, String value ->
            finding("R4", "EVID-CHG-1") + [records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "return", recordId: "R-1", recordStatus: "Done",
                                                  recordData: [amount: data]]],
                                       checks: [[label: "amount", passed: false, value: value]]]
        }
        String id = (record(CHECK, "2026-10-16", [read("10.00", "10 vs 9")]).findingIds as List)[0]

        record(CHECK, "2026-10-17", [read("10.00", "10 vs 9")])
        assertEquals(['{"amount":"10.00"}'], records(id)*.recordData, "the same read: the same rows")

        record(CHECK, "2026-10-18", [read("11.00", "10 vs 9")])
        assertEquals(['{"amount":"11.00"}'], records(id)*.recordData, "only the record's data changed: replaced")

        record(CHECK, "2026-10-19", [read("11.00", "11 vs 9")])
        assertEquals(["11 vs 9"], ec.entity.find("darpan.audit.AuditFindingCondition").condition("findingId", id)
                .useCache(false).list()*.checkValue, "only a check's value changed: replaced")
        assertEquals(['{"amount":"11.00"}'], records(id)*.recordData)
        assertEquals(["AUDFE_FOUND", "AUDFE_STILL_OPEN", "AUDFE_STILL_OPEN", "AUDFE_STILL_OPEN"], events(id)*.eventTypeEnumId)
    }

    @Test
    void oneRecordBreakingTwoStatementsIsTwoFindings() {
        Map out = record(CHECK, "2026-10-07", [finding("R4", "TWO-1"), finding("R9", "TWO-1")])
        assertEquals(2, out.foundCount)
        assertEquals(2, (out.findingIds as List).toSet().size())
    }

    @Test
    void aStatementTheCheckDoesNotTestIsRefusedAndNothingIsWritten() {
        Map out = recordExpectingError(CHECK, [finding("R4", "REFUSE-1"), finding("R1", "REFUSE-1")])
        assertTrue(out.error.contains("does not test statement R1"), out.error as String)
        assertEquals(0L, countByKey("REFUSE-1"), "validation runs before any write")
    }

    @Test
    void aCheckWhoseStatementsShareACodeIsRefused() {
        Map out = recordExpectingError("TLED_CHECK_DUP", [finding("R4", "DUP-1")])
        assertTrue(out.error.contains("tests two statements coded R4"), out.error as String)
        assertEquals(0L, countByKey("DUP-1"))
    }

    @Test
    void anUnknownSystemIsRefusedAndNothingIsWritten() {
        Map bad = finding("R4", "REFUSE-2") + [records: [[systemEnumId: "NOT_A_SYSTEM", recordType: "return", recordId: "x"]]]
        Map out = recordExpectingError(CHECK, [bad])
        assertTrue(out.error.contains("Unknown system NOT_A_SYSTEM"), out.error as String)
        assertEquals(0L, countByKey("REFUSE-2"))
    }

    @Test
    void anotherTenantsCheckIsRefusedByBothWriters() {
        ec.service.sync().name("${SVC}.record#CheckFindings").parameters([companyUserGroupId: KREWE, checkId: CHECK,
                reportDate: Date.valueOf("2026-10-07"), findings: [finding("R4", "FOREIGN-1")]]).call()
        assertTrue(ec.message.hasError(), "KREWE must not write findings under GORJANA's check")
        assertTrue(ec.message.errorsString.contains("does not belong to tenant KREWE"), ec.message.errorsString)
        ec.message.clearErrors()
        assertEquals(0L, countByKey("FOREIGN-1"))

        // Its own key (the class's rule): GORJANA's open finding FOREIGN-2 survives KREWE's close.
        record(CHECK, "2026-10-07", [finding("R4", "FOREIGN-2")])
        String foreignId = ec.entity.find("darpan.audit.AuditFinding").condition("recordKey", "FOREIGN-2").useCache(false).one().findingId
        ec.service.sync().name("${SVC}.close#ResolvedFindings").parameters([companyUserGroupId: KREWE, checkId: CHECK,
                reportDate: Date.valueOf("2026-10-08"), checkStatusEnumId: "AUDCS_RAN", examinedRecordKeys: ["FOREIGN-2"]]).call()
        assertTrue(ec.message.hasError(), "KREWE must not close GORJANA's findings")
        assertTrue(ec.message.errorsString.contains("does not belong"), ec.message.errorsString)
        ec.message.clearErrors()
        assertEquals("AUDFS_OPEN", row(foreignId).stateEnumId, "GORJANA's finding is still open")
    }

    @Test
    void aJudgedFindingKeepsTheRulesThatJudgedItAndAFindingWithoutThemHasNone() {
        Map lineage = [claimRuleSetId: "RS_MUST", claimRuleId: "RULE_CLAIM", causeRuleSetId: "RS_EXPLAINS", causeRuleId: "RULE_CAUSE"]
        Map out = record(CHECK, "2026-10-07", [finding("R4", "LINE-1") + lineage, finding("R9", "LINE-2")])
        List ids = out.findingIds as List
        Map judged = row(ids[0] as String)
        assertEquals(lineage, lineage.keySet().collectEntries { [(it): judged[it]] })
        Map plain = row(ids[1] as String)
        lineage.keySet().each { assertNull(plain[it], "a caller passing no lineage leaves ${it} blank") }
        assertEquals(["Finding LINE-1", "Finding LINE-2"], [judged.headline, plain.headline])
    }

    /** DAR-OPS-034 review item 4: a borrowed cause is marked on the finding, and a later sighting concluded by its tree clears it. */
    @Test
    void aBorrowedCauseIsMarkedAndASightingWithoutItClearsTheMark() {
        String id = (record(CHECK, "2026-10-07", [finding("R4", "LINE-B") + [conclusionBorrowed: "Y"]]).findingIds as List)[0] as String
        assertEquals("Y", row(id).conclusionBorrowed)
        record(CHECK, "2026-10-08", [finding("R4", "LINE-B")])
        assertNull(row(id).conclusionBorrowed, "each sighting says again whether its cause was borrowed")
        record(CHECK, "2026-10-09", [finding("R4", "LINE-B") + [conclusionBorrowed: "yes"]])
        assertNull(row(id).conclusionBorrowed, "only Y marks it")
    }

    // -----------------------------------------------------------------------------------------

    private static Map finding(String statementCode, String recordKey) {
        return [statementCode: statementCode, recordKey: recordKey, headline: "Finding ${recordKey}".toString(),
                records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "return", recordId: recordKey]],
                checks: [[label: "a check", passed: false, value: "x"]]]
    }

    private Map record(String checkId, String day, List findings) {
        Map out = ec.service.sync().name("${SVC}.record#CheckFindings").parameters([companyUserGroupId: GORJANA, checkId: checkId,
                reportDate: Date.valueOf(day), checkStamp: Timestamp.valueOf("${day} 06:10:00"), findings: findings]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return out
    }

    private Map recordExpectingError(String checkId, List findings) {
        ec.service.sync().name("${SVC}.record#CheckFindings").parameters([companyUserGroupId: GORJANA, checkId: checkId,
                reportDate: Date.valueOf("2026-10-07"), findings: findings]).call()
        assertTrue(ec.message.hasError(), "expected the call to be refused")
        String error = ec.message.errorsString
        ec.message.clearErrors()
        return [error: error]
    }

    private Map close(String checkId, String day, String status, List<String> examined) {
        Map out = ec.service.sync().name("${SVC}.close#ResolvedFindings").parameters([companyUserGroupId: GORJANA, checkId: checkId,
                reportDate: Date.valueOf(day), checkStamp: Timestamp.valueOf("${day} 06:12:00"), checkStatusEnumId: status,
                examinedRecordKeys: examined]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return out
    }

    private Map row(String findingId) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("findingId", findingId).useCache(false).one().getMap()
    }

    private List events(String findingId) {
        return ec.entity.find("darpan.audit.AuditFindingEvent").condition("findingId", findingId)
                .orderBy("eventStamp").useCache(false).list()
    }

    private List records(String findingId) {
        return ec.entity.find("darpan.audit.AuditFindingRecord").condition("findingId", findingId)
                .orderBy("recordSeqId").useCache(false).list()
    }

    private long countByKey(String recordKey) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("recordKey", recordKey).count()
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
    }
}
