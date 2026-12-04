package darpan.audit

import darpan.reconciliation.automation.AutomationExecutionSupport
import darpan.reconciliation.automation.AutomationWindows
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterAll
import org.moqui.entity.EntityCondition
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.ZoneId

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-093 end to end: an R2 check ("every invoice carries the Etail id") from a tenant config pack (the fixture
 * data/test/AuditMorningsFixtureData.xml, DAR-BE-160), run by a real audit automation through the real executor, Spark
 * evaluate, conclusion step and ledger, on two mornings. Only the NetSuite read is stubbed, with a fixture per morning.
 *
 *   14 Oct  INV9000002 (no Etail id) and INV9000003 (blank Etail id) are found: open on their first morning
 *   15 Oct  INV9000002 now carries its Etail id: fixed. INV9000003 still has none: open
 *
 * R2's check reads ONE system, so this is also the scheduled path's single-sided (EVALUATE) run.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditMorningsSmokeTests {

    private static final String TENANT = "MORNINGS"
    private static final String AUTOMATION = "MORNINGS_AUTO_INVOICE_ETAIL"
    private static final String CHECK = "MORNINGS_CHK_INVOICE_ETAIL"
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "mornings-month-close-mornings")
        upsert("moqui.security.UserGroup", [userGroupId: TENANT], [userGroupId: TENANT, description: "mornings"])
        ReconciliationSmokeTestSupport.loadSeedData(ec,
                "component://darpan/data/MappingSeedData.xml",
                "component://darpan/data/AutomationSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml",
                "component://darpan/data/SourceSystemConnectorSeedData.xml",
                // DAR-BE-320: the NetSuite endpoint's own fields (its Keep line), as prod has them, for a source naming its query
                "component://netsuite-darpan/data/NetSuiteConnectorSeedData.xml",
                "component://darpan/data/ConclusionCatalogSeedData.xml",
                "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/test/AuditMorningsFixtureData.xml")
        // These mornings prove each check's mechanics, so every statement is on here whatever the fixture says.
        ec.entity.find("darpan.audit.AuditStatement").condition("auditId", "MORNINGS_MONTH_CLOSE").disableAuthz().useCache(false)
                .list().each { it.set("isActive", "Y"); it.update() }
        // The loader rolls a file back on a referential failure and still reports a count: prove the rows.
        assertEquals("MORNINGS_INVOICE_ETAIL_RS", find("darpan.audit.AuditCheck", [checkId: CHECK])?.savedRunId)
        assertEquals(TENANT, find("darpan.rule.RuleSetConclusionRule",
                [compareScopeId: "MORNINGS_INVOICE_ETAIL_SCOPE", sequenceNum: 10L])?.companyUserGroupId)

        // An audit automation is created per environment (DAR-BE-093 prod-owed); this is its shape: one NetSuite
        // source, the R2 rule set, the tenant's zone.
        Timestamp now = ec.user.nowTimestamp
        upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: AUTOMATION], [automationId: AUTOMATION,
                automationName: "Month close: invoices without an Etail id", companyUserGroupId: TENANT,
                inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE,
                savedRunId: "MORNINGS_INVOICE_ETAIL_RS", savedRunType: "ruleset", ruleSetId: "MORNINGS_INVOICE_ETAIL_RS",
                compareScopeId: "MORNINGS_INVOICE_ETAIL_SCOPE", relativeWindowTypeEnumId: AutomationWindows.WINDOW_PREVIOUS_DAY,
                relativeWindowCount: 1, windowTimeZone: "America/Los_Angeles", isActive: "Y", createdDate: now, lastUpdatedDate: now])
        upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTOMATION, fileSide: "FILE_1"], [
                automationId: AUTOMATION, fileSide: "FILE_1", companyUserGroupId: TENANT,
                sourceTypeEnumId: AutomationExecutionSupport.AUTOMATION_SOURCE_API, systemEnumId: "NETSUITE_SUITEQL",
                fileTypeEnumId: "DftJson", createdDate: now, lastUpdatedDate: now,
                // the query the source reads, as a saved automation names it: DAR-BE-320 asks its extract what it declares
                safeMetadataJson: '{"parameters":{"nsSuiteQlSourceQueryId":"NS_INVOICE_ETAIL"}}'])
        def check = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", CHECK).disableAuthz().useCache(false).one()
        check.set("automationId", AUTOMATION)
        check.update()
    }

    @AfterAll
    void cleanup() {
        AutomationExecutionSupport.resetExecutionHooks()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @Test
    void anInvoiceIsFoundOneMorningAndFixedTheNext() {
        morning("2026-10-14", fixture("component://darpan/data/test/mornings-invoices-morning-1.json"))
        assertEquals([[kind: "window", from: at("2026-10-01"), changedSince: null, keys: null]], stubReads,
                "the first morning reads the month to date")

        Map<String, Map> first = findingsByRecord()
        assertEquals(["INV9000002", "INV9000003"] as Set, first.keySet(), "the two invoices with no Etail id")
        first.values().each { Map f ->
            // DAR-BE-206: what bit was a new check showing long-stuck records as pending on its first morning.
            assertEquals(["MORNINGS_R2", "AUDFS_OPEN", Date.valueOf("2026-10-14")], [f.statementId, f.stateEnumId, f.firstFoundDate],
                    "${f.recordKey}: open the morning it is first found")
        }
        assertEquals("Invoice INV9000002 has no Etail id", first.INV9000002.headline)
        // DAR-UI-080: the finding keeps both records of its pair, the HotWax order beside the NetSuite invoice.
        assertEquals([["NETSUITE", "invoice", "INV9000002", "81000002", "Invoice : Open"], ["OMS", "order", "M2000002", null, null]],
                records(first.INV9000002.findingId),
                "the record a person searches by, NetSuite's own key, and its status in NetSuite's words")
        Map run1 = checkRun("2026-10-14")
        assertEquals(["AUDCS_RAN", "2026-10"], [run1.statusEnumId, run1.period])
        assertEquals([["NETSUITE", "AUDSR_COMPLETE", 3L]], reads(run1.checkRunId), "one system read, all three invoices")

        List<Map> second2 = fixture("component://darpan/data/test/mornings-invoices-morning-2.json")
        // DAR-BE-320 (design approved 2026-11-26): the morning reads what could have moved in the month since the 14th, the
        // day the first morning's read ran through, and nothing else: INV9000002's Etail id was entered (it is dated the 13th)
        // and INV9000004 is new. INV9000003, open and untouched, is not in that read, so it is read again by key.
        morning("2026-10-15", [], second2.findAll { it.tranId in ["INV9000002", "INV9000004"] }, second2)
        assertEquals([[kind: "changed", from: at("2026-10-01"), changedSince: at("2026-10-14"), keys: null],
                      [kind: "byKey", from: at("2026-10-01"), changedSince: null, keys: ["INV9000003"]]], stubReads,
                "one read of what changed, over the month; then the open finding it lacks, by key; never the month to date")

        Map<String, Map> second = findingsByRecord()
        assertEquals(["INV9000002", "INV9000003"] as Set, second.keySet(), "a fixed finding stays on the ledger")
        assertEquals("AUDFS_FIXED", second.INV9000002.stateEnumId, "seen with its Etail id, so it closes")
        assertEquals("AUDFS_OPEN", second.INV9000003.stateEnumId, "still reported, still open")
        assertEquals(Date.valueOf("2026-10-14"), second.INV9000003.firstFoundDate, "first found does not move")
        assertEquals(["AUDFE_FOUND", "AUDFE_FIXED"], events(second.INV9000002.findingId))
        assertEquals(["AUDFE_FOUND", "AUDFE_STILL_OPEN"], events(second.INV9000003.findingId))

        Map report = (Map) ec.service.sync().name("audit.AuditReportServices.assemble#AuditReport").parameters([
                companyUserGroupId: TENANT, auditId: "MORNINGS_MONTH_CLOSE", reportDate: Date.valueOf("2026-10-15")])
                .disableAuthz().call()?.document
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        Map r2 = (Map) ((Map) ((Map) ((Map) report.categories).orders).statements).R2
        List<Map> findings = (List<Map>) r2.findings
        Map open = findings.find { it.records?.NetSuite?.invoice?.getAt(0)?.id == "INV9000003" }
        assertEquals("open", open?.state, "the report reads the ledger: ${findings*.headline}")
        // its day too, since the source names its query and so reads through the NetSuite connector, as in prod (DAR-BE-320)
        assertEquals([[id: "INV9000003", internalId: "81000003", status: "Invoice : Open", orderDate: "2026-10-14"]], open.records.NetSuite.invoice)
        assertNull(findings.find { it.records?.NetSuite?.invoice?.getAt(0)?.id == "INV9000004" }, "an invoice with its Etail id is no finding")

        // DAR-BE-320, 16 Oct: what moved since the 15th. INV9000001 (dated the 13th) lost its Etail id, INV9000005 is new.
        // INV9000003 (open) did not move: read again by key. INV9000004 (no finding) did not move: never read, no event.
        Map inv1 = second2.find { it.tranId == "INV9000001" }, inv3 = second2.find { it.tranId == "INV9000003" }
        Map inv4 = second2.find { it.tranId == "INV9000004" }
        Map inv5 = inv4 + [tranId: "INV9000005", internalId: "81000005", etailOrderId: "7187000000005", orderId: "M2000005"]
        Map inv6 = inv4 + [tranId: "INV9000006", internalId: "81000006", etailOrderId: "7187000000006", orderId: "M2000006",
                           tranDate: "2026-10-16"]
        Map inv1Blank = inv1 + [etailOrderId: " "]
        morning("2026-10-16", [], [inv1Blank, inv5], [inv1Blank, inv3, inv4])
        assertEquals([[kind: "changed", from: at("2026-10-01"), changedSince: at("2026-10-15"), keys: null],
                      [kind: "byKey", from: at("2026-10-01"), changedSince: null, keys: ["INV9000003"]]], stubReads,
                "the re-check reads by key within the month, as a full read would, and not what the changed read holds")
        Map<String, Map> third = findingsByRecord()
        assertNull(third.INV9000004, "never read, never a finding")
        assertEquals(["AUDFS_OPEN", Date.valueOf("2026-10-16")], [third.INV9000001?.stateEnumId, third.INV9000001?.firstFoundDate],
                "an invoice dated before the read that changed since is judged, and found")
        assertEquals("AUDFS_OPEN", third.INV9000003.stateEnumId)
        assertEquals("AUDFE_STILL_OPEN", events(third.INV9000003.findingId as String).last(), "read again by key: examined, still reported")

        // 17 Oct: read from the 16th, and nothing changed. Both open findings are read again by key, oldest first:
        // INV9000003 now carries its Etail id and closes, INV9000001 is still open.
        morning("2026-10-17", [], [inv6], [inv1Blank, inv3 + [etailOrderId: "7187000000003"]])
        assertEquals([[kind: "changed", from: at("2026-10-01"), changedSince: at("2026-10-16"), keys: null],
                      [kind: "byKey", from: at("2026-10-01"), changedSince: null, keys: ["INV9000003", "INV9000001"]]], stubReads)
        Map<String, Map> fourth = findingsByRecord()
        assertEquals("AUDFS_FIXED", fourth.INV9000003.stateEnumId, "read again by key, so examined: it closes")
        assertEquals("AUDFS_OPEN", fourth.INV9000001.stateEnumId)
        assertEquals("AUDFE_STILL_OPEN", events(fourth.INV9000001.findingId as String).last(), "examined and still reported")
        Map run4 = checkRun("2026-10-17")
        assertEquals("AUDCS_RAN", run4.statusEnumId, "the re-check finished: the check ran, so it can close findings")
        assertEquals([["NETSUITE", "AUDSR_COMPLETE", 3L]], reads(run4.checkRunId as String), "one read, two read again by key")
    }

    /**
     * DAR-BE-320 (read economy; gorjana R10, R11 and R12 read one NetSuite query): checks of one morning that read the same
     * source over the same window from the same start share one read. The first check reads it; the second copies its file
     * and judges it with its own rules, and each re-reads only its own open findings by key. DAR-BE-443: a first morning (no
     * complete read yet) shares the whole-window read too (gorjana R10 and R11 on 2026-12-01: the same 439,621 NetSuite lines
     * read twice, 115 minutes each).
     */
    @Test
    void twoChecksOfOneMorningReadingTheSameSourceShareOneRead() {
        List<String> autos = SHARE_AUTOS
        List<String> checks = SHARE_CHECKS
        sharingChecks(autos, checks, "shared-read")
        List<Map> rows = fixture("component://darpan/data/test/mornings-invoices-morning-1.json")
        Timestamp before1 = new Timestamp(System.currentTimeMillis())
        mornings("2026-09-14", autos, rows, rows, rows)
        assertEquals(["window"], stubReads*.kind, "a first morning reads the whole window once for both checks")
        assertEquals(1, ec.entity.find("darpan.audit.AuditSharedRead").condition("companyUserGroupId", TENANT)
                .condition("statusEnumId", AuditSharedReadSupport.DONE).condition("completedDate", EntityCondition.GREATER_THAN_EQUAL_TO, before1)
                .disableAuthz().useCache(false).count(), "the first morning's whole-window read is shared")
        checks.each { String c ->
            assertTrue(ec.entity.find("darpan.audit.AuditFinding").condition("checkId", c).condition("recordKey", "INV9000003")
                    .disableAuthz().useCache(false).count() == 1, "${c}: judged from the first morning's shared read")
        }

        List<Map> rows2 = fixture("component://darpan/data/test/mornings-invoices-morning-2.json")
        Timestamp before = new Timestamp(System.currentTimeMillis())
        mornings("2026-09-15", autos, [], rows2.findAll { it.tranId in ["INV9000002", "INV9000004"] }, rows2)
        assertEquals([[kind: "changed", from: at("2026-09-01"), changedSince: at("2026-09-14"), keys: null],
                      [kind: "byKey", from: at("2026-09-01"), changedSince: null, keys: ["INV9000003"]],
                      [kind: "byKey", from: at("2026-09-01"), changedSince: null, keys: ["INV9000003"]]], stubReads,
                "one read of what changed for both checks; each re-reads its own open finding")
        List shared = ec.entity.find("darpan.audit.AuditSharedRead").condition("companyUserGroupId", TENANT)
                .condition("statusEnumId", AuditSharedReadSupport.DONE).condition("completedDate", EntityCondition.GREATER_THAN_EQUAL_TO, before)
                .disableAuthz().useCache(false).list()
        assertEquals(1, shared.size(), "one shared read for the morning")
        assertEquals(find("darpan.reconciliation.ReconciliationAutomationExecution", [automationId: autos[0]]) == null ? null :
                ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", autos[0])
                        .orderBy("-createdDate").disableAuthz().useCache(false).list()[0].automationExecutionId,
                shared[0].readerExecutionId, "read by the first check of the morning")
        checks.each { String c ->
            Map<String, Map> f = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", c).disableAuthz().useCache(false)
                    .list().collectEntries { [(it.recordKey): it.getMap()] }
            assertEquals(["AUDFS_FIXED", "AUDFS_OPEN"], [f.INV9000002?.stateEnumId, f.INV9000003?.stateEnumId],
                    "${c}: judged from the shared read (INV9000002 fixed) and its own re-check (INV9000003 still open)")
        }

        // DAR-BE-430 (gorjana R10, R11 and R12 on 2026-11-30: q100307 refused, three whole-month reads of ~360k lines): checks
        // of one morning refused the read by change share their whole-window read. The first reads it; the second copies it.
        Timestamp before3 = new Timestamp(System.currentTimeMillis())
        refuseChanged = true
        try {
            mornings("2026-09-16", autos, rows2)
        } finally {
            refuseChanged = false
        }
        assertEquals(1, stubReads.count { it.kind == "window" }, "one whole-window read for both checks: ${stubReads*.kind}")
        List sharedWindow = ec.entity.find("darpan.audit.AuditSharedRead").condition("companyUserGroupId", TENANT)
                .condition("statusEnumId", AuditSharedReadSupport.DONE).condition("completedDate", EntityCondition.GREATER_THAN_EQUAL_TO, before3)
                .disableAuthz().useCache(false).list()
        assertEquals(1, sharedWindow.size(), "the whole-window read is the one shared read of the morning")
        assertEquals(0, ec.entity.find("darpan.audit.AuditSharedRead").condition("companyUserGroupId", TENANT)
                .condition("statusEnumId", AuditSharedReadSupport.READING).disableAuthz().useCache(false).count(), "no row left READING")
        checks.each { String c ->
            Map<String, Map> f = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", c).disableAuthz().useCache(false)
                    .list().collectEntries { [(it.recordKey): it.getMap()] }
            assertEquals("AUDFS_FIXED", f.INV9000002?.stateEnumId, "${c}: judged from the shared whole-window read")
        }

        // DAR-BE-430 regression (gorjana 2026-12-01): R12 filters the shared query to closed lines and R10/R11 do not; it took
        // R10's read, its filter never ran, and ~40,000 open lines read as closed. A check with filters of its own reads apart.
        upsert("darpan.reconciliation.ReconciliationAutomationSourceFilter", [automationId: autos[1], fileSide: "FILE_1", sequenceNum: 1L],
                [automationId: autos[1], fileSide: "FILE_1", sequenceNum: 1L, companyUserGroupId: TENANT,
                 fieldExpression: "tranId", operator: "EXCLUDE_IN", filterValues: "NO_SUCH_INVOICE"])
        try {
            mornings("2026-09-17", autos, [], rows2.findAll { it.tranId in ["INV9000002", "INV9000004"] }, rows2)
            assertEquals(2, stubReads.count { it.kind == "changed" }, "each check reads with its own filters: ${stubReads*.kind}")
            refuseChanged = true
            try {
                mornings("2026-09-18", autos, rows2)
            } finally {
                refuseChanged = false
            }
            assertEquals(2, stubReads.count { it.kind == "window" }, "and each reads its own whole window: ${stubReads*.kind}")
        } finally {
            ec.entity.find("darpan.reconciliation.ReconciliationAutomationSourceFilter").condition("automationId", autos[1])
                    .disableAuthz().deleteAll()
        }
    }

    /**
     * DAR-BE-443 regression (UAT 2026-12-02, month-close 2026-11 re-check of gorjana R10, R11 and R12): a verify reads its
     * own findings' records by key, and the whole-window share took R10's 30 rows for R11 and R12, whose findings were never
     * re-checked. A read by key is never shared: each verify reads its own keys.
     */
    @Test
    void aVerifyReadsItsOwnKeysNeverAnotherChecksShare() {
        sharingChecks(VERIFY_AUTOS, VERIFY_CHECKS, "verify-read")
        List<Map> rows = fixture("component://darpan/data/test/mornings-invoices-morning-1.json")
        mornings("2026-09-19", VERIFY_AUTOS, rows)
        // The next day's re-check, as on UAT: no read of that window to copy, so the first verify reads live by key
        Timestamp before = new Timestamp(System.currentTimeMillis())
        mornings("2026-09-20", VERIFY_AUTOS, rows, rows, rows,
                [(VERIFY_AUTOS[0]): ["INV9000003", "INV9000001"], (VERIFY_AUTOS[1]): ["INV9000003"]])
        assertEquals([[kind: "byKey", keys: ["INV9000003", "INV9000001"]], [kind: "byKey", keys: ["INV9000003"]]],
                stubReads.collect { [kind: it.kind, keys: it.keys] }, "each verify reads its own keys")
        assertEquals(0, ec.entity.find("darpan.audit.AuditSharedRead").condition("companyUserGroupId", TENANT)
                .condition("startedDate", EntityCondition.GREATER_THAN_EQUAL_TO, before).disableAuthz().useCache(false).count(),
                "a read by key is never shared")
        VERIFY_CHECKS.each { String c ->
            def finding = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", c).condition("recordKey", "INV9000003")
                    .disableAuthz().useCache(false).one()
            assertNotNull(finding?.lastCheckedStamp, "${c}: its finding was re-checked")
            assertFalse(((Timestamp) finding.lastCheckedStamp).before(before), "${c}: its finding was re-checked: ${finding.lastCheckedStamp}")
        }
    }

    /**
     * DAR-BE-443 regression (UAT 2026-12-02): "Re-check all" of month-close 2026-11 on Dec 2 read the Dec 2 morning's window and
     * recorded under 2026-12, so no November finding moved. A verify reads and records its findings' own period.
     */
    @Test
    void aVerifyOfLastMonthsFindingRefreshesIt() {
        List<String> autos = ["MORNINGS_AUTO_PERIOD"]
        List<String> checks = ["MORNINGS_CHK_PERIOD"]
        sharingChecks(autos, checks, "verify-period")
        List<Map> rows = fixture("component://darpan/data/test/mornings-invoices-morning-1.json")
        mornings("2026-09-29", autos, rows)
        Timestamp before = new Timestamp(System.currentTimeMillis())
        mornings("2026-10-01", autos, rows, rows, rows, [(autos[0]): ["INV9000003"]], "2026-09")
        assertEquals([[kind: "byKey", from: at("2026-09-01"), keys: ["INV9000003"]]],
                stubReads.collect { [kind: it.kind, from: it.from, keys: it.keys] }, "September's finding is read over September")
        def finding = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checks[0]).condition("recordKey", "INV9000003")
                .disableAuthz().useCache(false).one()
        assertEquals("2026-09", finding?.period)
        assertFalse(finding.lastCheckedStamp == null || ((Timestamp) finding.lastCheckedStamp).before(before),
                "September's finding was re-checked: ${finding.lastCheckedStamp}")
        assertEquals(0, ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checks[0]).condition("period", "2026-10")
                .disableAuthz().useCache(false).count(), "nothing recorded under October")
    }

    /**
     * DAR-BE-443 regression (UAT 2026-12-02, gorjana R9): a play of November at 15:58 recorded its findings as seen that day;
     * the re-check a minute later reported the morning's day (the day before) and the ledger took it as an older morning, so
     * no finding's lastChecked moved. A verify, like a play, is asked for now and reports on its own day.
     */
    @Test
    void aVerifyAfterAPlayTheSameDayRefreshesItsFindings() {
        List<String> autos = ["MORNINGS_AUTO_PLAYVERIFY"]
        List<String> checks = ["MORNINGS_CHK_PLAYVERIFY"]
        sharingChecks(autos, checks, "play-verify")
        List<Map> rows = fixture("component://darpan/data/test/mornings-invoices-morning-1.json")
        mornings("2026-10-01", autos, rows, rows, rows, null, null,
                [auditWindowFromDate: Date.valueOf("2026-09-01"), auditWindowThruDate: Date.valueOf("2026-09-30"), auditFullRead: true])
        def played = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checks[0]).condition("recordKey", "INV9000003")
                .disableAuthz().useCache(false).one()
        assertEquals(["2026-09", Date.valueOf("2026-10-02")], [played?.period, played?.lastSeenDate], "the play records September, seen on its own day")
        Timestamp before = new Timestamp(System.currentTimeMillis())
        mornings("2026-10-01", autos, rows, rows, rows, [(autos[0]): ["INV9000003"]], "2026-09")
        def finding = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checks[0]).condition("recordKey", "INV9000003")
                .disableAuthz().useCache(false).one()
        assertFalse(finding.lastCheckedStamp == null || ((Timestamp) finding.lastCheckedStamp).before(before),
                "the re-check after the play refreshed it: ${finding.lastCheckedStamp}")
    }

    /**
     * DAR-BE-320 (review): a shared read is never stuck behind a reader that is gone. A row left READING by a run that no
     * longer runs is taken over at once, not waited out; a reader that was taken over cannot overwrite its successor's row;
     * a read that fails marks its row failed, so its waiters do not wait for it.
     */
    @Test
    void aSharedReadIsNeverStuckBehindAReaderThatIsGone() {
        String key = AuditSharedReadSupport.key(["MORNINGS", "dead-reader-test", System.nanoTime()])
        ec.artifactExecution.disableAuthz()
        try {
            ec.entity.makeValue("darpan.audit.AuditSharedRead").setAll([sharedReadKey: key, companyUserGroupId: TENANT,
                    statusEnumId: AuditSharedReadSupport.READING, readerExecutionId: "NO_SUCH_EXECUTION",
                    startedDate: new Timestamp(System.currentTimeMillis())]).create()
        } finally {
            ec.artifactExecution.enableAuthz()
        }
        File out = File.createTempFile("shared-dead-", ".json")
        out.deleteOnExit()
        out.text = JsonOutput.toJson([records: [[tranId: "INV1"]]])
        long started = System.currentTimeMillis()
        Map read = AuditSharedReadSupport.readOnce(ec, TENANT, key, "EXEC_NEW", { -> [fileLocation: out.absolutePath, recordCount: 1] },
                { String name -> new File(out.parentFile, "copy-" + name).absolutePath })
        assertFalse(read.shared as boolean, "the dead reader's row was taken over and read, not copied")
        assertTrue(System.currentTimeMillis() - started < AuditSharedReadSupport.pollMillis, "taken over at once, not waited out")
        Map row = find("darpan.audit.AuditSharedRead", [sharedReadKey: key]).getMap()
        assertEquals([AuditSharedReadSupport.DONE, "EXEC_NEW"], [row.statusEnumId, row.readerExecutionId])

        AuditSharedReadSupport.finish(ec, TENANT, key, "NO_SUCH_EXECUTION", [statusEnumId: AuditSharedReadSupport.FAILED, errorMessage: "late"])
        assertEquals(AuditSharedReadSupport.DONE, find("darpan.audit.AuditSharedRead", [sharedReadKey: key]).statusEnumId,
                "a reader that was taken over never overwrites the row")

        String failingKey = AuditSharedReadSupport.key(["MORNINGS", "failing-reader-test", System.nanoTime()])
        assertThrows(IllegalStateException) {
            AuditSharedReadSupport.readOnce(ec, TENANT, failingKey, "EXEC_FAIL", { -> throw new IllegalStateException("NetSuite 503") },
                    { String name -> name })
        }
        Map failed = find("darpan.audit.AuditSharedRead", [sharedReadKey: failingKey]).getMap()
        assertEquals([AuditSharedReadSupport.FAILED, "NetSuite 503"], [failed.statusEnumId, failed.errorMessage],
                "never left READING for its waiters")

        // DAR-BE-430 (prod 2026-11-30): a refusal's reason is longer than errorMessage's 255 on MySQL; the FAILED update
        // failed there and the row stayed READING. The reason is cut to the column, so the row is FAILED.
        String refusedKey = AuditSharedReadSupport.key(["MORNINGS", "refused-reader-test", System.nanoTime()])
        String reason = "${AuditRecentReadSupport.CHANGED_READ_REFUSED}: NetSuite query 100005 uses the RECORDS_MATCHING template, " +
                "which cannot be kept as a copy: its records depend on other transactions or have no window, and neither the " +
                "header nor the line stamp moves when those do. Only RECORDS and SALES_LINES queries can be kept"
        assertTrue(reason.length() > 255)
        assertThrows(IllegalArgumentException) {
            AuditSharedReadSupport.readOnce(ec, TENANT, refusedKey, "EXEC_REFUSED", { -> throw new IllegalArgumentException(reason) },
                    { String name -> name })
        }
        Map refused = find("darpan.audit.AuditSharedRead", [sharedReadKey: refusedKey]).getMap()
        assertEquals(AuditSharedReadSupport.FAILED, refused.statusEnumId)
        assertTrue((refused.errorMessage as String).length() <= 255, "fits MySQL's VARCHAR(255): ${(refused.errorMessage as String).length()}")
        assertTrue(AuditRecentReadSupport.refused(new IllegalStateException("The shared read this check waited on failed: ${refused.errorMessage}")),
                "a waiter still reads the cut reason as a refusal and reads its whole window")
    }

    @Test
    void aSingleSidedAutomationWithASecondSourceIsRefused() {
        String twoSided = "MORNINGS_AUTO_INVOICE_ETAIL_2"
        Timestamp now = ec.user.nowTimestamp
        Map automation = find("darpan.reconciliation.ReconciliationAutomation", [automationId: AUTOMATION]).getMap()
        upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: twoSided],
                automation.findAll { it.key != "lastUpdatedStamp" } + [automationId: twoSided])
        ["FILE_1", "FILE_2"].each { String side ->
            upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: twoSided, fileSide: side], [
                    automationId: twoSided, fileSide: side, companyUserGroupId: TENANT,
                    sourceTypeEnumId: AutomationExecutionSupport.AUTOMATION_SOURCE_API, systemEnumId: "NETSUITE_SUITEQL",
                    fileTypeEnumId: "DftJson", createdDate: now, lastUpdatedDate: now])
        }
        IllegalArgumentException refused = assertThrows(IllegalArgumentException) {
            AutomationExecutionSupport.executeAutomation(ec, [automationId: twoSided,
                    scheduledFireTime: Timestamp.from(LocalDateTime.parse("2026-10-14T06:00:00").atZone(LA).toInstant())])
        }
        assertTrue(refused.message.contains("EVALUATE scope, which takes one source"), refused.message)
    }

    /**
     * DAR-BE-094 / DAR-BE-095: one two-sided compare (exchange credit memos against the replacement orders that name
     * them), two field rules, two checks on ONE automation. Each statement takes only its own rule's mismatches.
     *   memo 81000101  replacement under another customer           -> R14
     *   memo 81000102  replacement is the return's original order   -> R13
     *   memo 81000103  neither side has an order id (two sentinels) -> nothing
     *   memo 81000104  its "replacement" is a 2023 order               -> R13 (the year-older rule)
     */
    @Test
    void oneCompareServesR14AndR13ThroughTheirOwnRules() {
        String auto = "MORNINGS_AUTO_MEMO_REPLACEMENT"
        Timestamp now = ec.user.nowTimestamp
        upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: auto], [automationId: auto,
                automationName: "Month close: exchange credits against replacements", companyUserGroupId: TENANT,
                inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE,
                savedRunId: "MORNINGS_MEMO_REPLACEMENT_RS", savedRunType: "ruleset", ruleSetId: "MORNINGS_MEMO_REPLACEMENT_RS",
                compareScopeId: "MORNINGS_MEMO_REPLACEMENT_SCOPE", relativeWindowTypeEnumId: AutomationWindows.WINDOW_PREVIOUS_DAY,
                relativeWindowCount: 1, windowTimeZone: "America/Los_Angeles", isActive: "Y", createdDate: now, lastUpdatedDate: now])
        ["FILE_1", "FILE_2"].each { String side ->
            upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: auto, fileSide: side], [
                    automationId: auto, fileSide: side, companyUserGroupId: TENANT,
                    sourceTypeEnumId: AutomationExecutionSupport.AUTOMATION_SOURCE_API, systemEnumId: "NETSUITE_SUITEQL",
                    fileTypeEnumId: "DftJson", createdDate: now, lastUpdatedDate: now])
        }
        ["MORNINGS_CHK_REPLACEMENT_CUSTOMER", "MORNINGS_CHK_REPLACEMENT_NOT_ORIGINAL"].each { String id ->
            def c = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", id).disableAuthz().useCache(false).one()
            c.set("automationId", auto); c.update()
        }
        AutomationExecutionSupport.resetExecutionHooks()
        AutomationExecutionSupport.setSourceExtractor { def ignoredEc, def ignoredAutomation, def source,
                Map<String, Object> ignoredWindow, Map<String, Object> ignoredParams ->
            boolean memos = source.get("fileSide") == "FILE_1"
            return [dataAvailable: true, fileTypeEnumId: "DftJson", recordCount: 4,
                    fileLocation: "component://darpan/data/test/mornings-${memos ? 'exchange-memos' : 'replacement-orders'}.json".toString(),
                    fileName: "${memos ? 'memos' : 'orders'}.json".toString()]
        }
        Timestamp fire = Timestamp.from(LocalDateTime.parse("2026-10-15T06:00:00").atZone(LA).toInstant())   // reports 10-14 (DAR-BE-438)
        Map result = AutomationExecutionSupport.executeAutomation(ec, [automationId: auto, scheduledFireTime: fire,
                sparkMaster: "local[1]", sparkAppName: "AuditMorningsSmokeTests"])
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(1, result.executedCount, "${result}")

        Closure<List<Map>> findingsOf = { String checkId ->
            ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checkId).disableAuthz().useCache(false).list()*.getMap()
        }
        List<Map> r14 = findingsOf("MORNINGS_CHK_REPLACEMENT_CUSTOMER")
        List<Map> r13 = findingsOf("MORNINGS_CHK_REPLACEMENT_NOT_ORIGINAL")
        // DAR-UI-081: the headline names the memo by the number a person searches NetSuite by, not its internal id.
        assertEquals([["MORNINGS_R14", "81000101", "Credit memo id CM9000101 and its replacement order are under different customers"]],
                r14.collect { [it.statementId, it.recordKey, it.headline] })
        assertEquals([["MORNINGS_R13", "81000102", "Credit memo id CM9000102 names an existing order as its replacement"],
                      ["MORNINGS_R13", "81000104", "Credit memo id CM9000104 names an existing order as its replacement"]],
                r13.sort { it.recordKey }.collect { [it.statementId, it.recordKey, it.headline] })
        // DAR-UI-080: a FIELD_MISMATCH row carries both sides' records (sideRecords), so the memo is named by its own number
        // with its internal id beside it, and the replacement chain it points at is listed with it. With no conclusion
        // rules there is no evidence state.
        assertEquals([["NETSUITE", "creditMemo", "CM9000101", "81000101", null], ["NETSUITE", "replacementOrder", "SO9000101", null, null],
                      ["OMS", "order", "GR1000101", null, null], ["OMS", "return", "M300101", null, null],
                      ["OMS", "order", "EXC-#GOR100101-1", "M1000101", null]], records(r14[0].findingId as String),
                "the memo and the replacement chain it names")
    }

    /**
     * R12 as Aditi set it: every warranty claim has a credit memo for the amount claimed. Four claims: one credited at
     * its amount (65 against 65.00: one amount), one credited above it, one credited a cent below, one with no memo;
     * plus a memo for a return that is no warranty claim, which no statement takes.
     */
    @Test
    void r12FindsAClaimWithNoMemoAndMemosNotAtTheClaimedAmount() {
        String auto = "MORNINGS_AUTO_WARRANTY_CLAIM"
        Timestamp now = ec.user.nowTimestamp
        upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: auto], [automationId: auto,
                automationName: "Month close: warranty claims against credit memos", companyUserGroupId: TENANT,
                inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE,
                savedRunId: "MORNINGS_WARRANTY_CLAIM_RS", savedRunType: "ruleset", ruleSetId: "MORNINGS_WARRANTY_CLAIM_RS",
                compareScopeId: "MORNINGS_WARRANTY_CLAIM_SCOPE", relativeWindowTypeEnumId: AutomationWindows.WINDOW_PREVIOUS_DAY,
                relativeWindowCount: 1, windowTimeZone: "America/Los_Angeles", isActive: "Y", createdDate: now, lastUpdatedDate: now])
        ["FILE_1", "FILE_2"].each { String side ->
            upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: auto, fileSide: side], [
                    automationId: auto, fileSide: side, companyUserGroupId: TENANT,
                    sourceTypeEnumId: AutomationExecutionSupport.AUTOMATION_SOURCE_API, systemEnumId: "NETSUITE_SUITEQL",
                    fileTypeEnumId: "DftJson", createdDate: now, lastUpdatedDate: now])
        }
        ["MORNINGS_CHK_WARRANTY_NO_MEMO", "MORNINGS_CHK_WARRANTY_MEMO_AMOUNT"].each { String id ->
            def c = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", id).disableAuthz().useCache(false).one()
            c.set("automationId", auto); c.update()
        }
        AutomationExecutionSupport.resetExecutionHooks()
        AutomationExecutionSupport.setSourceExtractor { def ignoredEc, def ignoredAutomation, def source,
                Map<String, Object> ignoredWindow, Map<String, Object> ignoredParams ->
            boolean claims = source.get("fileSide") == "FILE_1"
            return [dataAvailable: true, fileTypeEnumId: "DftJson", recordCount: 4,
                    fileLocation: "component://darpan/data/test/mornings-warranty-${claims ? 'claims' : 'claim-memos'}.json".toString(),
                    fileName: "${claims ? 'claims' : 'memos'}.json".toString()]
        }
        Timestamp fire = Timestamp.from(LocalDateTime.parse("2026-10-15T06:00:00").atZone(LA).toInstant())   // reports 10-14 (DAR-BE-438)
        Map result = AutomationExecutionSupport.executeAutomation(ec, [automationId: auto, scheduledFireTime: fire,
                sparkMaster: "local[1]", sparkAppName: "AuditMorningsSmokeTests"])
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(1, result.executedCount, "${result}")

        Closure<List<Map>> findingsOf = { String checkId ->
            ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checkId).disableAuthz().useCache(false).list()
                    *.getMap().sort { it.recordKey }
        }
        List<Map> noMemo = findingsOf("MORNINGS_CHK_WARRANTY_NO_MEMO")
        assertEquals([["MORNINGS_R12", "M400103", "Warranty claim RMA900103 has no credit memo"]],
                noMemo.collect { [it.statementId, it.recordKey, it.headline] }, "only the claim with no memo; not the stray memo")
        // DAR-UI-080: the claim's HotWax return is kept beside it.
        assertEquals([["NETSUITE", "warrantyClaim", "RMA900103", "82000103", null], ["OMS", "return", "M400103", null, null]],
                records(noMemo[0].findingId as String))

        List<Map> amount = findingsOf("MORNINGS_CHK_WARRANTY_MEMO_AMOUNT")
        assertEquals(["M400102", "M400104"], amount*.recordKey, "65 and 65.00 are one amount; above and a cent below are not")
        assertEquals("Credit memo for return M400102 is 70.77; the claim is 65.00", amount[0].headline, "money to the cent")
        assertEquals([65.00, 70.77, 5.77, "USD"], [amount[0].expectedAmount, amount[0].actualAmount, amount[0].differenceAmount,
                amount[0].currencyUomId].collect { it instanceof BigDecimal ? (it as BigDecimal).setScale(2) : it })
        assertEquals([75.44, 75.43, -0.01], [amount[1].expectedAmount, amount[1].actualAmount, amount[1].differenceAmount]
                .collect { (it as BigDecimal).setScale(2) })
        assertEquals(["Warranty claim (RMA total)", "NetSuite credit memo total"], [amount[0].expectedSource, amount[0].actualSource])
    }

    /**
     * R16: a return the OMS cancelled whose NetSuite RMA is still open. Three cancelled returns: one with an open RMA, a
     * numeric Happiness Guarantee one whose RMA ("HG-628301", keyed without the prefix) is open, one with none; and an open
     * RMA for a return nobody cancelled, which no statement takes.
     */
    @Test
    void r16FindsACancelledReturnWhoseRmaIsStillOpen() {
        String auto = "MORNINGS_AUTO_CANCELLED_RETURN"
        Timestamp now = ec.user.nowTimestamp
        upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: auto], [automationId: auto,
                automationName: "Month close: cancelled returns left open", companyUserGroupId: TENANT,
                inputModeEnumId: AutomationExecutionSupport.AUTOMATION_INPUT_API_RANGE,
                savedRunId: "MORNINGS_CANCELLED_RETURN_RS", savedRunType: "ruleset", ruleSetId: "MORNINGS_CANCELLED_RETURN_RS",
                compareScopeId: "MORNINGS_CANCELLED_RETURN_SCOPE", relativeWindowTypeEnumId: AutomationWindows.WINDOW_PREVIOUS_DAY,
                relativeWindowCount: 1, windowTimeZone: "America/Los_Angeles", isActive: "Y", createdDate: now, lastUpdatedDate: now])
        upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: auto, fileSide: "FILE_1"], [
                automationId: auto, fileSide: "FILE_1", companyUserGroupId: TENANT,
                sourceTypeEnumId: AutomationExecutionSupport.AUTOMATION_SOURCE_API, systemEnumId: "OMS_RETURNS_GQL",
                fileTypeEnumId: "DftJson", createdDate: now, lastUpdatedDate: now])
        upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: auto, fileSide: "FILE_2"], [
                automationId: auto, fileSide: "FILE_2", companyUserGroupId: TENANT,
                sourceTypeEnumId: AutomationExecutionSupport.AUTOMATION_SOURCE_API, systemEnumId: "NETSUITE_SUITEQL",
                fileTypeEnumId: "DftJson", createdDate: now, lastUpdatedDate: now])
        def c = ec.entity.find("darpan.audit.AuditCheck").condition("checkId", "MORNINGS_CHK_CANCELLED_RETURN_OPEN").disableAuthz().useCache(false).one()
        c.set("automationId", auto); c.update()
        AutomationExecutionSupport.resetExecutionHooks()
        AutomationExecutionSupport.setSourceExtractor { def ignoredEc, def ignoredAutomation, def source,
                Map<String, Object> ignoredWindow, Map<String, Object> ignoredParams ->
            boolean oms = source.get("fileSide") == "FILE_1"
            return [dataAvailable: true, fileTypeEnumId: "DftJson", recordCount: 3,
                    fileLocation: "component://darpan/data/test/mornings-${oms ? 'cancelled-returns' : 'open-rmas'}.json".toString(),
                    fileName: "${oms ? 'returns' : 'rmas'}.json".toString()]
        }
        Timestamp fire = Timestamp.from(LocalDateTime.parse("2026-10-15T06:00:00").atZone(LA).toInstant())   // reports 10-14 (DAR-BE-438)
        Map result = AutomationExecutionSupport.executeAutomation(ec, [automationId: auto, scheduledFireTime: fire,
                sparkMaster: "local[1]", sparkAppName: "AuditMorningsSmokeTests"])
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        assertEquals(1, result.executedCount, "${result}")
        List<Map> found = ec.entity.find("darpan.audit.AuditFinding").condition("checkId", "MORNINGS_CHK_CANCELLED_RETURN_OPEN")
                .disableAuthz().useCache(false).list()*.getMap().sort { it.recordKey }
        assertEquals([["MORNINGS_R16", "628301", "Return 628301 is cancelled in the OMS; its RMA is Return Authorization : Pending Refund"],
                      ["MORNINGS_R16", "M500101", "Return M500101 is cancelled in the OMS; its RMA is Return Authorization : Pending Receipt"]],
                found.collect { [it.statementId, it.recordKey, it.headline] }, "the cancelled one with no RMA and the uncancelled RMA are not findings")
    }

    /**
     * DAR-BE-455. New Era Caps' HotWax has no orderStatusTimeline, so DAR-BE-356's changed read failed and every check of the
     * morning was PARTIAL. Before the read the audit asks the connection (the connector's changedReadSupportServiceName,
     * stubbed here with its three answers): "cannot" reads the window from 7 days before its recent start by order date and
     * skips the changed read, so the check is complete and its open findings are still read again by key; "can" keeps
     * today's reads exactly; a connection that cannot be asked fails the run, never guessed either way.
     */
    @Test
    void aHotWaxThatCannotSayWhatChangedIsReadAWeekFurtherBack() {
        String auto = "MORNINGS_AUTO_NEC", chk = "MORNINGS_CHK_NEC"
        // the HotWax endpoints' own fields (their Keep lines), as prod has them
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan-hotwax/data/HotWaxConnectorSeedData.xml")
        Map automation = find("darpan.reconciliation.ReconciliationAutomation", [automationId: AUTOMATION]).getMap()
        Map source = find("darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTOMATION, fileSide: "FILE_1"]).getMap()
        upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: auto], automation + [automationId: auto])
        upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: auto, fileSide: "FILE_1"], source + [automationId: auto,
                systemEnumId: "OMS_GQL", safeMetadataJson: '{"parameters":{"omsRestSourceConfigId":"NEC_OMS"}}'])
        upsert("darpan.audit.AuditCheck", [checkId: chk], find("darpan.audit.AuditCheck", [checkId: CHECK]).getMap() +
                [checkId: chk, checkCode: "nec-hotwax", automationId: auto])
        upsert("darpan.audit.AuditStatementCheck", [statementId: "MORNINGS_R2", checkId: chk],
                find("darpan.audit.AuditStatementCheck", [statementId: "MORNINGS_R2", checkId: CHECK]).getMap() + [checkId: chk])
        List<Map> asked = []
        Map answer = [ok: true, canReadChanged: false, lookbackDays: null, reason: "no order status timeline", errors: []]
        changedReadAnswer = { def ignoredEc, String service, Map params -> asked << ([service: service] + params); answer }
        try {
            List<Map> rows = fixture("component://darpan/data/test/mornings-invoices-morning-1.json")
            mornings("2026-11-12", [auto], rows)
            assertEquals([[kind: "window", from: at("2026-11-01"), changedSince: null, keys: null]], stubReads, "a first morning reads it all")
            assertEquals([], asked, "a whole-window read asks nothing")

            List<Map> rows2 = fixture("component://darpan/data/test/mornings-invoices-morning-2.json")
            List<Map> newDay = rows2.findAll { it.tranId == "INV9000004" }
            mornings("2026-11-13", [auto], newDay, [], rows2)
            assertEquals([[service: "reconciliation.HotWaxOmsExtractionServices.check#HotWaxOmsChangedRead", omsRestSourceConfigId: "NEC_OMS",
                           systemEnumId: "OMS_GQL", companyUserGroupId: TENANT]], asked, "asked once, through the side's own connection")
            assertEquals([[kind: "window", from: at("2026-11-01"), changedSince: null, keys: null],
                          [kind: "byKey", from: at("2026-11-01"), changedSince: null, keys: ["INV9000002", "INV9000003"]]], stubReads,
                    "no read of what changed, and the open findings by key within the month")
            assertEquals([at("2026-11-05"), null], stubRecentStarts, "the HotWax read starts a week before the 12th, by order date")
            Map run = checkRunOf(chk, "2026-11-13")
            assertEquals("AUDCS_RAN", run.statusEnumId, "complete, not partial: ${run.reason}")
            assertEquals(["AUDFS_FIXED", "AUDFS_OPEN"], ["INV9000002", "INV9000003"].collect { findingOf(chk, it)?.stateEnumId },
                    "a complete morning closes what it read fixed")
            assertTrue(resolveNote(auto)?.contains("HotWax cannot say what changed; read 7 more days by order date"), resolveNote(auto))

            answer = [ok: true, canReadChanged: true, lookbackDays: 7, reason: "answers", errors: []]
            mornings("2026-11-14", [auto], newDay, [], rows2)
            assertEquals([[kind: "window", from: at("2026-11-01"), changedSince: null, keys: null],
                          [kind: "changed", from: at("2026-11-01"), changedSince: at("2026-11-13"), keys: null],
                          [kind: "byKey", from: at("2026-11-01"), changedSince: null, keys: ["INV9000003"]]], stubReads,
                    "a HotWax that can say what changed keeps today's reads")
            assertEquals(at("2026-11-13"), stubRecentStarts[0], "from the last complete read, as before")
            assertEquals("AUDCS_RAN", checkRunOf(chk, "2026-11-14").statusEnumId)
            assertNull(resolveNote(auto), "nothing moved, nothing said")

            answer = [ok: false, canReadChanged: null, lookbackDays: 7, errors: ["HotWax could not be asked [TRANSIENT]: timed out"]]
            stubReads = []
            Map result = AutomationExecutionSupport.executeAutomation(ec, [automationId: auto, sparkMaster: "local[1]",
                    sparkAppName: "AuditMorningsSmokeTests",
                    scheduledFireTime: Timestamp.from(LocalDateTime.parse("2026-11-16T06:00:00").atZone(LA).toInstant())])
            ec.message.clearErrors()
            def failed = ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", auto)
                    .orderBy("-createdDate").disableAuthz().useCache(false).list()[0]
            assertTrue(failed.statusEnumId != AutomationExecutionSupport.STATUS_SUCCEEDED, "${result}")
            assertTrue((failed.errorMessage as String)?.contains("could not be asked whether it can say what changed"), failed.errorMessage as String)
            assertEquals([], stubReads, "an outage reads nothing: neither a guess of can nor of cannot")
        } finally {
            changedReadAnswer = null
            AutomationExecutionSupport.resetExecutionHooks()
        }
    }

    /**
     * DAR-BE-455. The real question, through the connector's own check#HotWaxOmsChangedRead: a connection this tenant cannot
     * use is refused by the service's config gate, and that refusal fails the question (never read as "can" or "cannot")
     * without leaving its error on the run's message facade.
     */
    @Test
    void aConnectionTheServiceRefusesFailsTheQuestionNotGuessed() {
        AutomationExecutionSupport.resetExecutionHooks()
        ec.message.clearErrors()
        Map source = [systemEnumId: "OMS_GQL", fileSide: "FILE_1", companyUserGroupId: TENANT,
                      safeMetadataJson: '{"parameters":{"omsRestSourceConfigId":"NO_SUCH_OMS"}}']
        IllegalStateException e = assertThrows(IllegalStateException) {
            AutomationExecutionSupport.changedReadAnswers(ec, [automationId: "X", companyUserGroupId: TENANT], [source], [:], [:])
        }
        assertTrue(e.message.contains("could not be asked whether it can say what changed"), e.message)
        assertFalse(ec.message.hasError(), "the refusal is the question's, not the run's: ${ec.message.errorsString}")
        assertEquals([], AutomationExecutionSupport.changedReadAnswers(ec, [automationId: "X", companyUserGroupId: TENANT],
                [[systemEnumId: "NETSUITE_SUITEQL", fileSide: "FILE_1"], null], [:], [:]), "a side not read from the recent start is not asked")
    }

    /**
     * DAR-BE-455: each stub read's window recent start (the stub stands in for AutomationExtractStep, which reads a HotWax side
     * from it), beside stubReads.
     */
    private List stubRecentStarts = []

    /** DAR-BE-455: the changed-read answer the next mornings get; null asks the connector's own service. */
    private Closure changedReadAnswer = null

    private Map checkRunOf(String checkId, String day) {
        return ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", checkId).condition("reportDate", Date.valueOf(day))
                .disableAuthz().useCache(false).one()?.getMap()
    }

    private Map findingOf(String checkId, String recordKey) {
        return ec.entity.find("darpan.audit.AuditFinding").condition("checkId", checkId).condition("recordKey", recordKey)
                .disableAuthz().useCache(false).one()?.getMap()
    }

    /** The changed-read note on the RESOLVE step of the automation's last run. */
    private String resolveNote(String automationId) {
        def execution = ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution").condition("automationId", automationId)
                .orderBy("-createdDate").disableAuthz().useCache(false).list()[0]
        def step = ec.entity.find("darpan.reconciliation.ReconciliationRunStep")
                .condition("reconciliationRunResultId", execution.reconciliationRunResultId)
                .condition("stageCode", darpan.facade.reconciliation.RunObservability.STAGE_RESOLVE).disableAuthz().useCache(false).one()
        String json = step?.metricsJson as String
        return json ? (new JsonSlurper().parseText(json) as Map).changedRead as String : null
    }

    /** DAR-BE-320: the reads the NetSuite stub answered on the last morning, in order. */
    private List<Map> stubReads = []
    /** DAR-BE-430: the stub refuses every read by change, as the extractor does for a query it cannot read so. */
    private boolean refuseChanged = false

    /**
     * The scheduled morning that reports `day`: 06:00 in Los Angeles the day after (DAR-BE-438). The NetSuite read answers `main` for the morning's own read, `changed`
     * for what changed in the window since the recent start (DAR-BE-320), and the records of `pool` by key, each from a
     * fresh file, since a re-check appends to the file it is given.
     */
    /**
     * DAR-BE-442. A play reports the day it is played (DAR-BE-438 kept that), so a month re-run on the 5th files under
     * the 5th while the scheduled default is the 4th: a blank date opens the period on its latest report instead, so the
     * re-run shows. A report filed after today, or under another period, does not move it.
     */
    @Test
    void aBlankDateOpensAPeriodOnItsLatestReport() {
        def audit = find("darpan.audit.Audit", [auditId: "MORNINGS_MONTH_CLOSE"])
        Map saved = [scheduleActive: audit.scheduleActive, scheduleTime: audit.scheduleTime, scheduleTimeZone: audit.scheduleTimeZone]
        audit.setAll([scheduleActive: "Y", scheduleTime: "01:45", scheduleTimeZone: "America/Los_Angeles"]); audit.update()
        Closure fileRun = { String id, String period, String day ->
            upsert("darpan.audit.AuditCheckRun", [checkRunId: id], [checkRunId: id, companyUserGroupId: TENANT, checkId: CHECK,
                    reportDate: Date.valueOf(day), period: period, windowFromDate: Date.valueOf(period + "-01"),
                    windowThruDate: Date.valueOf(day), statusEnumId: "AUDCS_RAN", runStamp: at(day)])
        }
        try {
            java.time.Instant noon = java.time.ZonedDateTime.of(2026, 10, 5, 12, 0, 0, 0, LA).toInstant()
            assertEquals(Date.valueOf("2026-10-04"), AuditReportGraph.latestMorning(ec, TENANT, "MORNINGS_MONTH_CLOSE", "2026-09", noon),
                    "the scheduled default: yesterday")
            fileRun("BE442_SEP_OCT05", "2026-09", "2026-10-05")
            fileRun("BE442_AUG_OCT06", "2026-08", "2026-10-06")
            assertEquals(Date.valueOf("2026-10-05"), AuditReportGraph.latestMorning(ec, TENANT, "MORNINGS_MONTH_CLOSE", "2026-09", noon),
                    "September's re-run played today shows, not yesterday")
            fileRun("BE442_SEP_OCT09", "2026-09", "2026-10-09")
            assertEquals(Date.valueOf("2026-10-05"), AuditReportGraph.latestMorning(ec, TENANT, "MORNINGS_MONTH_CLOSE", "2026-09", noon),
                    "a report filed after today never opens")
            assertEquals(Date.valueOf("2026-10-04"), AuditReportGraph.latestMorning(ec, TENANT, "MORNINGS_MONTH_CLOSE", "2026-07", noon),
                    "another period's later report does not move this one")
        } finally {
            ec.entity.find("darpan.audit.AuditCheckRun").condition("checkRunId", EntityCondition.IN,
                    ["BE442_SEP_OCT05", "BE442_AUG_OCT06", "BE442_SEP_OCT09"]).disableAuthz().deleteAll()
            audit.setAll(saved); audit.update()
        }
    }

    private static final List<String> SHARE_AUTOS = ["MORNINGS_AUTO_SHARE_1", "MORNINGS_AUTO_SHARE_2"]
    private static final List<String> SHARE_CHECKS = ["MORNINGS_CHK_SHARE_1", "MORNINGS_CHK_SHARE_2"]

    private static final List<String> VERIFY_AUTOS = ["MORNINGS_AUTO_VERIFY_1", "MORNINGS_AUTO_VERIFY_2"]
    private static final List<String> VERIFY_CHECKS = ["MORNINGS_CHK_VERIFY_1", "MORNINGS_CHK_VERIFY_2"]

    /** Two more checks like CHECK, each its own automation reading the same source over the same window. */
    private void sharingChecks(List<String> autos, List<String> checks, String codePrefix) {
        Map automation = find("darpan.reconciliation.ReconciliationAutomation", [automationId: AUTOMATION]).getMap()
        Map source = find("darpan.reconciliation.ReconciliationAutomationSource", [automationId: AUTOMATION, fileSide: "FILE_1"]).getMap()
        Map check = find("darpan.audit.AuditCheck", [checkId: CHECK]).getMap()
        Map link = find("darpan.audit.AuditStatementCheck", [statementId: "MORNINGS_R2", checkId: CHECK]).getMap()
        [autos, checks].transpose().eachWithIndex { List pair, int i ->
            String a = pair[0], c = pair[1]
            upsert("darpan.reconciliation.ReconciliationAutomation", [automationId: a], automation + [automationId: a])
            upsert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: a, fileSide: "FILE_1"], source + [automationId: a])
            upsert("darpan.audit.AuditCheck", [checkId: c], check + [checkId: c, checkCode: "${codePrefix}-${i + 1}".toString(), automationId: a])
            upsert("darpan.audit.AuditStatementCheck", [statementId: "MORNINGS_R2", checkId: c], link + [checkId: c])
        }
    }

    private void morning(String day, List<Map> main, List<Map> changed = main, List<Map> pool = main) {
        mornings(day, [AUTOMATION], main, changed, pool)
    }

    /** The morning of each automation in turn, every one answered by the same NetSuite stub (DAR-BE-320: shared reads). */
    private void mornings(String day, List<String> automationIds, List<Map> main, List<Map> changed = main, List<Map> pool = main,
                          Map<String, List<String>> verifyKeys = null, String verifyPeriod = null, Map extraInput = [:]) {
        stubReads = []
        stubRecentStarts = []
        AutomationExecutionSupport.resetExecutionHooks()
        AutomationExecutionSupport.setSourceExtractor { def ignoredEc, def ignoredAutomation, def source,
                Map<String, Object> window, Map<String, Object> params ->
            assertEquals("FILE_1", source.get("fileSide"), "a single-sided check never reads a second side")
            // DAR-BE-123: a verify's keys ride on the window; AutomationExtractStep sends them as lookupKeys
            List keys = (params?.lookupKeys ?: window?.auditVerifyKeys) as List
            String kind = params?.changedSince != null ? "changed" : keys ? "byKey" : "window"
            stubReads << [kind: kind, from: window.childWindowStartDate, changedSince: params?.changedSince, keys: keys]
            stubRecentStarts << window?.auditRecentReadStartDate
            // DAR-BE-430: as netsuite-darpan refuses a query it cannot read by change, before any request
            if (kind == "changed" && refuseChanged) throw new IllegalArgumentException("${AuditRecentReadSupport.CHANGED_READ_REFUSED}: test query cannot be read so")
            List<Map> rows = kind == "changed" ? changed : kind == "byKey" ? pool.findAll { keys.contains(it.tranId) } : main
            File f = File.createTempFile("mornings-${kind}-", ".json")
            f.deleteOnExit()
            f.text = JsonOutput.toJson([records: rows])
            return [dataAvailable: !rows.isEmpty(), fileLocation: f.absolutePath, fileName: f.name, fileTypeEnumId: "DftJson",
                    recordCount: rows.size()]
        }
        if (changedReadAnswer != null) AutomationExecutionSupport.setChangedReadCaller(changedReadAnswer)
        // DAR-BE-438: the run that reports `day` fires the morning after it.
        // A verify fires later the same morning, as a person asks for it (a run per automation and fire time).
        Timestamp fire = Timestamp.from(LocalDateTime.parse("${day}T0${verifyKeys ? 7 : 6}:00:00").plusDays(1).atZone(LA).toInstant())
        automationIds.each { String automationId ->
            Map result = AutomationExecutionSupport.executeAutomation(ec, [automationId: automationId, scheduledFireTime: fire,
                    sparkMaster: "local[1]", sparkAppName: "AuditMorningsSmokeTests"] +
                    (verifyKeys ? [auditVerifyKeys: verifyKeys[automationId]] : [:]) +
                    (verifyPeriod ? [auditVerifyPeriod: verifyPeriod] : [:]) + extraInput)
            assertFalse(ec.message.hasError(), ec.message.errorsString)
            assertEquals(1, result.executedCount, "${day} ${automationId}: ${result}")
            def execution = ec.entity.find("darpan.reconciliation.ReconciliationAutomationExecution")
                    .condition("automationId", automationId).orderBy("-createdDate").disableAuthz().useCache(false).list()[0]
            assertEquals(AutomationExecutionSupport.STATUS_SUCCEEDED, execution.statusEnumId, "${day} ${automationId}: ${execution.errorMessage}")
        }
    }

    private List<Map> fixture(String location) {
        return (List<Map>) ((Map) new JsonSlurper().parseText(ec.resource.getLocationReference(location).getText())).records
    }

    private static Timestamp at(String day) {
        return Timestamp.from(java.time.LocalDate.parse(day).atStartOfDay(LA).toInstant())
    }

    private Map<String, Map> findingsByRecord() {
        return ec.entity.find("darpan.audit.AuditFinding").condition("checkId", CHECK).disableAuthz().useCache(false).list()
                .collectEntries { [(it.recordKey): it.getMap()] }
    }

    private List<List> records(String findingId) {
        return ec.entity.find("darpan.audit.AuditFindingRecord").condition("findingId", findingId).orderBy("recordSeqId")
                .disableAuthz().useCache(false).list().collect { [it.systemEnumId, it.recordType, it.recordId, it.internalId, it.recordStatus] }
    }

    private List<String> events(String findingId) {
        return ec.entity.find("darpan.audit.AuditFindingEvent").condition("findingId", findingId).orderBy("eventSeqId")
                .disableAuthz().useCache(false).list()*.eventTypeEnumId
    }

    private Map checkRun(String day) {
        return ec.entity.find("darpan.audit.AuditCheckRun").condition("checkId", CHECK).condition("reportDate", Date.valueOf(day))
                .disableAuthz().useCache(false).one()?.getMap()
    }

    private List<List> reads(String checkRunId) {
        return ec.entity.find("darpan.audit.AuditSourceRead").condition("checkRunId", checkRunId).orderBy("readSeqId")
                .disableAuthz().useCache(false).list().collect { [it.systemEnumId, it.statusEnumId, it.recordCount as Long] }
    }

    private def find(String entityName, Map pk) {
        return ec.entity.find(entityName).condition(pk).disableAuthz().useCache(false).one()
    }

    private void upsert(String entityName, Map pk, Map fields) {
        if (find(entityName, pk) == null) ec.entity.makeValue(entityName).setAll(fields).create()
    }
}
