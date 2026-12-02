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

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-UI-058 — the app's facade over the audit run: the ACTIVE tenant's audits, report and finding, as the assembler's
 * JSON unchanged (the same document GraphQL and the CLI read). Another tenant's audit or finding reads as not found.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class AuditFacadeSmokeTests {

    private static final String FACADE = "facade.AuditFacadeServices"
    private static final String LEDGER = "audit.AuditLedgerServices"
    private static final String MINE = "KREWE"
    private static final String OTHER = "TFAC_OTHER"

    private ExecutionContext ec
    private String myFinding
    private String otherFinding

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "audit-facade")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml", "component://darpan/data/AutomationSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)   // signs in a KREWE editor, KREWE active
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("moqui.security.UserGroup", [userGroupId: OTHER, description: "Other tenant"])
            [MINE, OTHER].each { String t ->
                insert("darpan.auth.TenantSetting", [companyUserGroupId: t, timeZone: "America/Los_Angeles"])
                insert("darpan.audit.Audit", [auditId: "${t}_MC".toString(), companyUserGroupId: t, auditCode: "month-close",
                        auditName: "Month close", periodEnumId: "AUDP_MONTH"])
                insert("darpan.audit.AuditStatement", [statementId: "${t}_R2".toString(), companyUserGroupId: t, auditId: "${t}_MC".toString(),
                        statementCode: "R2", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 2L,
                        statementText: "Every invoice carries the Etail id."])
                insert("darpan.audit.AuditCheck", [checkId: "${t}_INV".toString(), companyUserGroupId: t, checkCode: "invoices-without-etail-id",
                        label: "Invoices with no Etail id"])
                insert("darpan.audit.AuditStatementCheck", [checkId: "${t}_INV".toString(), statementId: "${t}_R2".toString(),
                        companyUserGroupId: t, sequenceNum: 1L])
            }
            // DAR-UI-072. Each tenant's morning ran in an automation execution that kept one extract per side.
            [MINE, OTHER].each { String t ->
                String automationId = "${t}_AUTO".toString()
                insert("darpan.reconciliation.ReconciliationAutomation", [automationId: automationId, automationName: automationId,
                        companyUserGroupId: t, inputModeEnumId: "AUT_IN_API_RANGE", savedRunId: "${t}_RUN".toString()])
                insert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: automationId, fileSide: "FILE_1",
                        companyUserGroupId: t, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "NETSUITE_SUITEQL"])
                insert("darpan.reconciliation.ReconciliationAutomationSource", [automationId: automationId, fileSide: "FILE_2",
                        companyUserGroupId: t, sourceTypeEnumId: "AUT_SRC_API", systemEnumId: "OMS_RETURNS_GQL"])
                insert("darpan.reconciliation.ReconciliationAutomationExecution", [automationExecutionId: "${t}_EX".toString(),
                        automationId: automationId, companyUserGroupId: t, statusEnumId: "AUT_STAT_SUCCESS",
                        file1DataManagerPath: "reconciliation-runs/${t}/ns.json".toString(), file1RecordCount: 10L,
                        file2DataManagerPath: "reconciliation-runs/${t}/oms.json".toString(), file2RecordCount: 9L])
            }
            insert("darpan.audit.Audit", [auditId: "${OTHER}_ONLY".toString(), companyUserGroupId: OTHER, auditCode: "other-only",
                    auditName: "Other only", periodEnumId: "AUDP_MONTH"])
            myFinding = morning(MINE, "INV-K1")
            // DAR-UI-073. A cause explains KREWE's finding, so the findings page can filter by it.
            insert("moqui.basic.EnumerationType", [enumTypeId: "DarpanConclusion", description: "Run result conclusion"])
            insert("moqui.basic.Enumeration", [enumId: "TFAC_CONC", enumTypeId: "DarpanConclusion", enumCode: "TFAC_CONC",
                    description: "Backordered in NetSuite"])
            ec.entity.find("darpan.audit.AuditFinding").condition("findingId", myFinding).one().set("conclusionEnumId", "TFAC_CONC").update()
            otherFinding = morning(OTHER, "INV-O1")
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }

    private String morning(String tenant, String invoice) {
        Map base = [companyUserGroupId: tenant, checkId: "${tenant}_INV".toString(), reportDate: Date.valueOf("2026-10-08")]
        ec.service.sync().name("${LEDGER}.record#CheckRun").parameters(base + [automationExecutionId: "${tenant}_EX".toString(), sourceReads: [[systemEnumId: "NETSUITE_SUITEQL",
                statusEnumId: "AUDSR_COMPLETE", recordCount: 10L, readStamp: new java.sql.Timestamp(System.currentTimeMillis())]]]).call()
        Map found = ec.service.sync().name("${LEDGER}.record#CheckFindings").parameters(base + [findings: [[statementCode: "R2",
                recordKey: invoice, headline: "Invoice ${invoice} has no Etail id".toString(),
                records: [[systemEnumId: "NETSUITE_SUITEQL", recordType: "invoice", recordId: invoice]]]]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        return (found.findingIds as List)[0] as String
    }

    @AfterAll
    void cleanup() {
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clearMessages() {
        ec.message.clearErrors()
    }

    private Map call(String verbNoun, Map params = [:]) {
        Map out = ec.service.sync().name("${FACADE}.${verbNoun}").parameters(params).call() ?: [:]
        Map result = out + [hadError: ec.message.hasError(), errorText: ec.message.errorsString]
        ec.message.clearErrors()
        return result
    }

    @Test
    void theActiveTenantsAuditsAreListed() {
        Map out = call("get#Audits")
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals([[id: "month-close", name: "Month close", period: "month"]], out.audits, "only KREWE's, by code")
    }

    @Test
    void theReportIsTheAssemblersJsonUnchanged() {
        Map out = call("get#AuditReport", [audit: "month-close", date: "2026-10-08"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        Map doc = (Map) out.report
        assertEquals("darpan.audit.report/v1", doc.schema)
        assertEquals(MINE, doc.report.tenant.id)
        assertTrue(doc.categories instanceof Map, "keyed, as the JSON contract has it (GraphQL turns these into lists)")
        Map r2 = (Map) ((Map) ((Map) doc.categories).orders.statements).R2
        assertEquals(["Invoice INV-K1 has no Etail id"], (r2.findings as List<Map>)*.headline)
        assertFalse(doc.toString().contains("INV-O1"), "nothing of the other tenant")
    }

    // DAR-BE-347. A blank date reads the last morning that was due (AuditDefaultMorningTests has the cases): today, or
    // yesterday while today's scheduled run is still ahead, by the wall clock in the tenant's zone.
    @Test
    void aBlankDateReadsTodayOrYesterdayInTheTenantsZone() {
        Map out = call("get#AuditReport", [audit: "month-close"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("America/Los_Angeles"))
        assertTrue(((Map) out.report).report.date in [today.toString(), today.minusDays(1).toString()],
                ((Map) out.report).report.date as String)
    }

    @Test
    void anotherTenantsAuditOrFindingReadsAsNotFound() {
        Map audit = call("get#AuditReport", [audit: "other-only"])
        assertTrue(audit.hadError as boolean)
        assertTrue((audit.errorText as String).contains("Audit other-only was not found"), audit.errorText as String)
        assertNull(audit.report)

        Map finding = call("get#AuditFinding", [findingId: otherFinding])
        assertTrue(finding.hadError as boolean)
        assertTrue((finding.errorText as String).contains("not found"), finding.errorText as String)
        assertNull(finding.finding)
    }

    // DAR-BE-123. Resolve re-checks only the active tenant's finding, and only through its check's automation.
    @Test
    void aFindingIsVerifiedOnlyForItsTenantAndThroughItsChecksAutomation() {
        Map other = call("verify#AuditFinding", [findingId: otherFinding])
        assertTrue(other.hadError as boolean)
        assertTrue((other.errorText as String).contains("not found"), other.errorText as String)

        Map mine = call("verify#AuditFinding", [findingId: myFinding])
        assertTrue(mine.hadError as boolean)
        assertTrue((mine.errorText as String).contains("its check has no automation yet"), mine.errorText as String)
        assertFalse(mine.submitted as boolean)
    }

    @Test
    void aFindingIsTheAssemblersJsonUnchanged() {
        Map out = call("get#AuditFinding", [findingId: myFinding])
        assertFalse(out.hadError as boolean, out.errorText as String)
        Map doc = (Map) out.finding
        assertEquals("darpan.audit.finding/v1", doc.schema)
        assertEquals([invoice: [[id: "INV-K1", internalId: null, status: null]]], doc.finding.records.NetSuite,
                "records keyed by system and type, as the JSON contract has it")
    }

    @Test
    void aMalformedDateIsRefusedInWords() {
        Map out = call("get#AuditReport", [audit: "month-close", date: "2026-13-45"])
        assertTrue((out.errorText as String).contains("date must be YYYY-MM-DD"), out.errorText as String)
    }

    // DAR-UI-075. The board's "more", filters and export read the findings as the report lists them: one per order.
    @Test
    void theFindingsByOrderAreTheReportsUnitsForAStatementOrTheWholeAudit() {
        // Its own audit, so the other tests' statements and audit-wide reads stay as they are.
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.Audit", [auditId: "${MINE}_BYO".toString(), companyUserGroupId: MINE, auditCode: "by-order",
                    auditName: "By order", periodEnumId: "AUDP_MONTH"])
            insert("darpan.audit.AuditStatement", [statementId: "${MINE}_R7".toString(), companyUserGroupId: MINE, auditId: "${MINE}_BYO".toString(),
                    statementCode: "R7", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 7L, statementText: "Every line is billed."])
            insert("darpan.audit.AuditCheck", [checkId: "${MINE}_BYO_C".toString(), companyUserGroupId: MINE, checkCode: "lines-billed", label: "Lines billed"])
            insert("darpan.audit.AuditStatementCheck", [checkId: "${MINE}_BYO_C".toString(), statementId: "${MINE}_R7".toString(),
                    companyUserGroupId: MINE, sequenceNum: 1L])
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        Closure<Map> line = { String item ->
            [statementCode: "R7", recordKey: item, headline: "Item ${item} is not billed".toString(),
             records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "orderItem", recordId: item]]]
        }
        Map found = ec.service.sync().name("${LEDGER}.record#CheckFindings").parameters([companyUserGroupId: MINE,
                checkId: "${MINE}_BYO_C".toString(), reportDate: Date.valueOf("2026-10-08"),
                findings: [line("M7/01"), line("M9/01"), line("M9/02")]]).call()
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        List<String> ids = found.findingIds as List<String>

        Map out = call("get#AuditFindingsByOrder", [audit: "by-order", statement: "R7", period: "2026-10"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        List<Map> units = out.findings as List<Map>
        assertEquals(["M7", "M9"], units*.id, "M7's one line, then order M9's two lines as one: each an order")
        assertEquals(["order", "order"], units*.kind)
        assertEquals(ids[1..2], (units[1].lines as List<Map>)*.id)
        assertEquals([["R7", "orders"], ["R7", "orders"]], units.collect { [it.statement, it.category] })
        assertEquals(units*.id, (call("get#AuditFindingsByOrder", [audit: "by-order", period: "2026-10"]).findings as List<Map>)*.id,
                "the whole audit: every statement's units")
        // DAR-BE-361: state picks the open or the acknowledged rows (nothing is acknowledged here); blank is every row.
        assertEquals(units*.id, (call("get#AuditFindingsByOrder", [audit: "by-order", period: "2026-10", state: "open"]).findings as List<Map>)*.id)
        assertEquals([], call("get#AuditFindingsByOrder", [audit: "by-order", period: "2026-10", state: "acknowledged"]).findings)
        Map pending = call("get#AuditFindingsByOrder", [audit: "by-order", period: "2026-10", state: "pending"])
        assertTrue((pending.errorText as String).contains("state must be open or acknowledged"), pending.errorText as String)
        // DAR-BE-442: a day needs a period, and must be a date.
        Map noPeriod = call("get#AuditFindingsByOrder", [audit: "by-order", date: "2026-10-07"])
        assertTrue((noPeriod.errorText as String).contains("A date needs a period"), noPeriod.errorText as String)
        Map badDay = call("get#AuditFindingsByOrder", [audit: "by-order", period: "2026-10", date: "7 Oct"])
        assertTrue((badDay.errorText as String).contains("date must be YYYY-MM-DD"), badDay.errorText as String)
        Map other = call("get#AuditFindingsByOrder", [audit: "other-only", period: "2026-10"])
        assertTrue((other.errorText as String).contains("Audit other-only was not found"), other.errorText as String)
    }

    // DAR-UI-072. What each system's read wrote for a check's morning, to download beside the report.
    @Test
    void aChecksExtractsAreWhatItsAutomationRunReadPerSystem() {
        Map out = call("get#AuditCheckExtracts", [audit: "month-close", check: "invoices-without-etail-id", date: "2026-10-08", period: "2026-10"])
        assertFalse(out.hadError as boolean, out.errorText as String)
        assertEquals([[system: "NetSuite", records: 10L, filePath: "reconciliation-runs/KREWE/ns.json"],
                      [system: "OMS", records: 9L, filePath: "reconciliation-runs/KREWE/oms.json"]],
                (out.extracts as List<Map>).collect { [system: it.system, records: it.records as Long, filePath: it.filePath] })

        assertEquals([], call("get#AuditCheckExtracts", [audit: "month-close", check: "invoices-without-etail-id", date: "2026-10-09", period: "2026-10"]).extracts,
                "no run that morning")
        Map other = call("get#AuditCheckExtracts", [audit: "other-only", check: "invoices-without-etail-id", date: "2026-10-08", period: "2026-10"])
        assertTrue((other.errorText as String).contains("Audit other-only was not found"), other.errorText as String)
        assertFalse(call("get#AuditCheckExtracts", [audit: "month-close", check: "invoices-without-etail-id", date: "2026-10-08", period: "2026-10"])
                .toString().contains("TFAC_OTHER"), "nothing of the other tenant")
    }

    // DAR-BE-348. The priority filter runs after the level is resolved and before any cap or page.
    private void seedPriorityAudit() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.Audit", [auditId: "${MINE}_PRI".toString(), companyUserGroupId: MINE, auditCode: "prio-audit",
                    auditName: "Priorities", periodEnumId: "AUDP_MONTH"])
            [["R41", "AUDP_P0", 41L], ["R42", null, 42L]].each { List st ->
                insert("darpan.audit.AuditStatement", [statementId: "${MINE}_${st[0]}".toString(), companyUserGroupId: MINE,
                        auditId: "${MINE}_PRI".toString(), statementCode: st[0], categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM",
                        sequenceNum: st[2], statementText: "Statement ${st[0]}.".toString(), priorityEnumId: st[1]])
                insert("darpan.audit.AuditCheck", [checkId: "${MINE}_${st[0]}_C".toString(), companyUserGroupId: MINE,
                        checkCode: "check-${st[0]}".toString().toLowerCase(), label: "Check ${st[0]}".toString()])
                insert("darpan.audit.AuditStatementCheck", [checkId: "${MINE}_${st[0]}_C".toString(), statementId: "${MINE}_${st[0]}".toString(),
                        companyUserGroupId: MINE, sequenceNum: 1L])
            }
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        [["R41", 60], ["R42", 5]].each { List st ->
            ec.service.sync().name("${LEDGER}.record#CheckFindings").parameters([companyUserGroupId: MINE,
                    checkId: "${MINE}_${st[0]}_C".toString(), reportDate: Date.valueOf("2026-10-08"),
                    findings: (1..(st[1] as int)).collect { int n -> [statementCode: st[0], recordKey: "${st[0]}-${n}".toString(),
                            headline: "Order ${st[0]}-${n} is wrong".toString(),
                            records: [[systemEnumId: "OMS_RETURNS_GQL", recordType: "order", recordId: "${st[0]}-${n}".toString()]]] }]).call()
        }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
    }

    @Test
    void findingsByOrderFiltersByPriorityPastTheCap() {
        seedPriorityAudit()
        Closure<List<Map>> units = { String level ->
            Map out = this.call("get#AuditFindingsByOrder", [audit: "prio-audit", period: "2026-10"] + (level == null ? [:] : [priority: level]))
            assertFalse(out.hadError as boolean, out.errorText as String)
            out.findings as List<Map>
        }
        assertEquals(65, units(null).size(), "blank is no filter")
        assertEquals(60, units("P0").size(), "more than the 50-row cap, all of them")
        assertEquals(5, units("P2").size(), "a statement with no level is P2")
        assertEquals(0, units("P1").size())
        assertTrue(units("P0").every { it.priority == "P0" })

        // The paged query takes the same filter as a search term, resolving before it pages.
        Map page = AuditFindingsPage.findingsPage(ec, MINE, [[key: "audit", comparator: "eq", values: ["prio-audit"]],
                [key: "priority", comparator: "eq", values: ["P0"]]], "FIRST_FOUND", false, 50, null)
        assertEquals(50, (page.page.edges as List).size())
        assertTrue(page.page.pageInfo.hasNextPage as boolean)
        assertTrue((page.page.edges as List).every { it.node.priority == "P0" })
        Map next = AuditFindingsPage.findingsPage(ec, MINE, [[key: "audit", comparator: "eq", values: ["prio-audit"]],
                [key: "priority", comparator: "in", values: ["P0"]]], "FIRST_FOUND", false, 50, page.page.pageInfo.endCursor as String)
        assertEquals(10, (next.page.edges as List).size())
        assertFalse(next.page.pageInfo.hasNextPage as boolean)
        Map low = AuditFindingsPage.findingsPage(ec, MINE, [[key: "audit", comparator: "eq", values: ["prio-audit"]],
                [key: "priority", comparator: "eq", values: ["P2"]]], "STATEMENT", false, 100, null)
        assertEquals(5, (low.page.edges as List).size())
        assertTrue(AuditFindingsPage.findingsPage(ec, MINE, [[key: "priority", comparator: "eq", values: ["URGENT"]]],
                "FIRST_FOUND", false, 10, null).publicError.toString().contains("priority must be one of"))
    }

    @Test
    void unknownPriorityIsAnError() {
        Map out = call("get#AuditFindingsByOrder", [audit: "month-close", period: "2026-10", priority: "URGENT"])
        assertTrue(out.hadError as boolean, "an error, not an empty list")
        assertTrue((out.errorText as String).contains("priority must be one of P0, P1, P2, KNOWN"), out.errorText as String)
    }

    // DAR-BE-369. "Re-check all" re-checks the open findings of the asked statement and period only, one run per
    // automation with all their keys; a check with no automation is skipped and counted; progress counts what moved.
    @Test
    void reCheckAllSendsOneRunPerAutomationWithTheOpenKeysOfItsStatementAndPeriod() {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            insert("darpan.audit.Audit", [auditId: "${MINE}_RCA".toString(), companyUserGroupId: MINE, auditCode: "recheck-all",
                    auditName: "Re-check all", periodEnumId: "AUDP_MONTH"])
            ["R1", "R2", "R3"].eachWithIndex { String code, int i ->
                insert("darpan.audit.AuditStatement", [statementId: "${MINE}_RCA_${code}".toString(), companyUserGroupId: MINE,
                        auditId: "${MINE}_RCA".toString(), statementCode: code, categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM",
                        sequenceNum: (long) i, statementText: "Statement ${code}".toString()])
            }
            insert("darpan.audit.AuditCheck", [checkId: "${MINE}_RCA_RUN".toString(), companyUserGroupId: MINE, checkCode: "rca-run",
                    label: "Has an automation", automationId: "${MINE}_AUTO".toString()])
            insert("darpan.audit.AuditCheck", [checkId: "${MINE}_RCA_NEW".toString(), companyUserGroupId: MINE, checkCode: "rca-new",
                    label: "No automation yet"])
            // R1: two open on the automation's check (one order, two lines), one fixed, one open in another period; one open
            // on the check with no automation. R2: one open, which an R1-only re-check leaves alone.
            String s1 = "${MINE}_RCA_R1", s2 = "${MINE}_RCA_R2", run = "${MINE}_RCA_RUN", fresh = "${MINE}_RCA_NEW"
            finding("F-RCA1", s1, run, "500\u001F01", "2026-11", "AUDFS_OPEN")
            finding("F-RCA2", s1, run, "500\u001F02", "2026-11", "AUDFS_OPEN")
            finding("F-RCA3", s1, run, "501", "2026-11", "AUDFS_FIXED")
            finding("F-RCA4", s1, run, "502", "2026-10", "AUDFS_OPEN")
            finding("F-RCA5", s1, fresh, "503", "2026-11", "AUDFS_OPEN")
            finding("F-RCA6", s2, run, "504", "2026-11", "AUDFS_OPEN")
            finding("F-RCA7", "${MINE}_RCA_R3".toString(), fresh, "505", "2026-11", "AUDFS_OPEN")
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
        try {
            reCheckAll()
        } finally {
            // Its own rows go, so the audits list and the audit-wide reads of the other tests stay as they are.
            disabled {
                ec.entity.find("darpan.audit.AuditFinding").condition("findingId", EntityCondition.LIKE, "F-RCA%").deleteAll()
                ec.entity.find("darpan.audit.AuditCheckRun").condition("checkRunId", EntityCondition.LIKE, "RCA-CR%").deleteAll()
                ec.entity.find("darpan.audit.AuditCheck").condition("checkId", EntityCondition.LIKE, "${MINE}_RCA_%".toString()).deleteAll()
                ec.entity.find("darpan.audit.AuditStatement").condition("statementId", EntityCondition.LIKE, "${MINE}_RCA_%".toString()).deleteAll()
                ec.entity.find("darpan.audit.Audit").condition("auditId", "${MINE}_RCA".toString()).deleteAll()
            }
        }
    }

    private void reCheckAll() {
        Map audit = AuditSettingsSupport.auditOf(ec, MINE, "recheck-all")

        List<Map> sent = []
        Map out = AuditFindingsVerifySupport.verify(ec, MINE, audit, "R1", "2026-11") { Map p -> sent << p; [submitted: true] }
        assertFalse(ec.message.hasError(), ec.message.errorsString)
        // DAR-BE-443: the run reads and records the findings' period, not the morning it fires on
        assertEquals([["${MINE}_AUTO".toString(), ["500\u001F01", "500\u001F02"], "2026-11"]],
                sent.collect { [it.automationId, it.auditVerifyKeys, it.auditVerifyPeriod] })
        assertEquals([2, 1, 1], [out.findings, out.runs, out.skipped])
        // DAR-BE-444 (c): no run of these checks recorded 2026-11 here, so no day is sent: the verify reports on its own day.
        assertEquals([[null, "2026-11"]], sent.collect { [it.auditVerifyReportDate, it.auditVerifyPeriod] })
        // With runs recorded, it records under the period's latest day (Nov 25), never a later period's (Dec 1).
        disabled {
            [["RCA-CR1", "2026-11", "2026-11-20"], ["RCA-CR2", "2026-11", "2026-11-25"], ["RCA-CR3", "2026-12", "2026-12-01"]].each {
                insert("darpan.audit.AuditCheckRun", [checkRunId: it[0], companyUserGroupId: MINE, checkId: "${MINE}_RCA_RUN".toString(),
                        reportDate: Date.valueOf(it[2]), period: it[1], windowFromDate: Date.valueOf(it[2]), windowThruDate: Date.valueOf(it[2]),
                        statusEnumId: "AUDCS_RAN", runStamp: new java.sql.Timestamp(System.currentTimeMillis())])
            }
        }
        sent.clear()
        AuditFindingsVerifySupport.verify(ec, MINE, audit, "R1", "2026-11") { Map p -> sent << p; [submitted: true] }
        assertEquals([[Date.valueOf("2026-11-25"), "2026-11"]], sent.collect { [it.auditVerifyReportDate, it.auditVerifyPeriod] })

        sent.clear()
        AuditFindingsVerifySupport.verify(ec, MINE, audit, null, "2026-11") { Map p -> sent << p; [submitted: true] }
        assertEquals([["500\u001F01", "500\u001F02", "504"]], sent*.auditVerifyKeys, "blank statement: the whole audit, one run")

        Map unknown = call("verify#AuditFindings", [audit: "recheck-all", period: "2026-11", statement: "R9"])
        assertTrue((unknown.errorText as String).contains("Statement R9 is not part of audit recheck-all"), unknown.errorText as String)
        Map other = call("verify#AuditFindings", [audit: "other-only", period: "2026-11"])
        assertTrue((other.errorText as String).contains("Audit other-only was not found"), other.errorText as String)
        // Through the facade (R3: its only open finding's check has no automation yet) nothing starts, and that is no error.
        Map none = call("verify#AuditFindings", [audit: "recheck-all", period: "2026-11", statement: "R3"])
        assertFalse(none.hadError as boolean, none.errorText as String)
        assertEquals([0, 0, 1], [none.findings, none.runs, none.skipped])

        // Progress: F-RCA1 checked and closed, F-RCA2 checked still open, the rest checked before `since`.
        java.sql.Timestamp since = new java.sql.Timestamp(System.currentTimeMillis())
        disabled {
            stamp("F-RCA1", new java.sql.Timestamp(since.time + 1000), "AUDFS_FIXED")
            stamp("F-RCA2", new java.sql.Timestamp(since.time + 1000), "AUDFS_OPEN")
            stamp("F-RCA6", new java.sql.Timestamp(since.time - 60000), "AUDFS_OPEN")
        }
        Map progress = call("get#AuditRecheckProgress", [audit: "recheck-all", period: "2026-11", statement: "R1", since: since])
        assertFalse(progress.hadError as boolean, progress.errorText as String)
        assertEquals([2, 1], [progress.checked, progress.closed])
        // DAR-BE-444 (c): F-RCA5 is open and its read has not come back: the re-check has not reached it (yet, or ever).
        assertEquals(1, progress.notChecked)
    }

    private void finding(String id, String statementId, String checkId, String key, String period, String state) {
        insert("darpan.audit.AuditFinding", [findingId: id, companyUserGroupId: MINE, statementId: statementId, checkId: checkId,
                recordKey: key, period: period, stateEnumId: state, headline: "Finding ${id}".toString(),
                firstFoundDate: Date.valueOf("2026-11-01"), lastSeenDate: Date.valueOf("2026-11-01")])
    }

    private void stamp(String findingId, java.sql.Timestamp checked, String state) {
        ec.entity.find("darpan.audit.AuditFinding").condition("findingId", findingId).one()
                .set("lastCheckedStamp", checked).set("stateEnumId", state).update()
    }

    private void disabled(Closure body) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try { body() } finally { if (!wasDisabled) ec.artifactExecution.enableAuthz() }
    }

    private void insert(String entityName, Map<String, Object> fields) {
        ec.entity.makeValue(entityName).setAll(fields).createOrUpdate()
    }
}
