package darpan.migration

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Date
import java.sql.Timestamp

import static darpan.reconciliation.support.TestHelpers.asSystem
import static darpan.reconciliation.support.TestHelpers.upsert
import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-443 cleanup: STRAY_PERIOD_FINDINGS deletes the later-period copy a past-period re-check on 3.6.3 or older wrote
 * (gorjana R13 F-217112: November's F-130294 re-checked on 2026-12-02 and recorded under 2026-12). Its shape: open, an
 * earlier period of the same check holds the same record in a finding still open, and a complete morning of its own period ran after it was last
 * seen without seeing it again, so it can never close. Kept: a later-period finding mornings still see, an unclosable one
 * with no earlier twin, one whose earlier twin was fixed, one whose later morning was only partial, the earlier twin itself, and another tenant's rows. The
 * dry run lists and deletes nothing; a second run deletes nothing more.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SharedMoqui
class StrayPeriodFindingsSmokeTests {
    private static final String A = "STRAY_A"
    private static final String B = "STRAY_B"
    private static final String SERVICE = "migration.MigrationServices.migrate#StrayPeriodFindings"
    private static final List<String> CHILDREN = ["darpan.audit.AuditFindingRecord", "darpan.audit.AuditFindingCondition",
            "darpan.audit.AuditFindingEvent", "darpan.audit.AuditFindingAcknowledgement"]

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "stray-period-findings")
        ReconciliationSmokeTestSupport.loadSeedData(ec, "component://darpan/data/AuditSeedData.xml",
                "component://darpan/data/DarpanSystemSourceSeedData.xml")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem(ec) {
            [A, B].each { String t ->
                upsert(ec, "moqui.security.UserGroup", [userGroupId: t, description: "${t} Co".toString(), groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID])
                upsert(ec, "darpan.audit.Audit", [auditId: "${t}_MC".toString(), companyUserGroupId: t, auditCode: "month-close",
                        auditName: "Month close", periodEnumId: "AUDP_MONTH"])
                upsert(ec, "darpan.audit.AuditStatement", [statementId: "${t}_R13".toString(), companyUserGroupId: t, auditId: "${t}_MC".toString(),
                        statementCode: "R13", categoryEnumId: "AUDC_ORDERS", weightEnumId: "AUDSW_FIRM", sequenceNum: 1L, statementText: "Every cancel is in both."])
                ["CHK", "PART"].each { String c ->
                    upsert(ec, "darpan.audit.AuditCheck", [checkId: "${t}_${c}".toString(), companyUserGroupId: t, checkCode: "${c.toLowerCase()}-check".toString(), label: c])
                }
            }
        }
    }

    @AfterAll
    void cleanup() { ReconciliationSmokeTestSupport.cleanupMoqui(ec) }

    @BeforeEach
    void seed() {
        asSystem(ec) {
            (CHILDREN + ["darpan.audit.AuditFinding", "darpan.audit.AuditCheckRun"]).each {
                ec.entity.find(it).condition("companyUserGroupId", "in", [A, B]).disableAuthz().deleteAll()
            }
            [A, B].each { String t ->
                // November's open finding and the December copy a 3.6.3 re-check wrote on Dec 2 (report day Dec 1).
                finding(t, "STRAY_NOV", "CHK", "2026-11", "ORD-1", "2026-11-12", "2026-11-30")
                finding(t, "STRAY_DEC", "CHK", "2026-12", "ORD-1", "2026-12-01", "2026-12-01")
                // A record both months read: December's mornings still see it.
                finding(t, "SEEN_NOV", "CHK", "2026-11", "ORD-2", "2026-11-20", "2026-11-30")
                finding(t, "SEEN_DEC", "CHK", "2026-12", "ORD-2", "2026-12-01", "2026-12-03")
                // Never seen again, but no earlier twin: the alarm's, not this migration's.
                finding(t, "LONE_DEC", "CHK", "2026-12", "ORD-3", "2026-12-01", "2026-12-01")
                // A twin on a check whose later December morning was only partial (it may not have read the record).
                finding(t, "PART_NOV", "PART", "2026-11", "ORD-4", "2026-11-20", "2026-11-30")
                finding(t, "PART_DEC", "PART", "2026-12", "ORD-4", "2026-12-01", "2026-12-01")
                // November's twin was fixed (gorjana R9 F-216773 / F-217225, a Nov 30 return the read's slack carried into
                // December): the copy may be a real difference nobody else holds open, so it stays.
                finding(t, "FIXED_NOV", "CHK", "2026-11", "ORD-5", "2026-11-30", "2026-11-30", "AUDFS_FIXED")
                finding(t, "FIXED_DEC", "CHK", "2026-12", "ORD-5", "2026-12-01", "2026-12-01")
                run(t, "CHK", "2026-12", "2026-12-01", "AUDCS_RAN")
                run(t, "CHK", "2026-12", "2026-12-03", "AUDCS_RAN")
                run(t, "PART", "2026-12", "2026-12-01", "AUDCS_RAN")
                run(t, "PART", "2026-12", "2026-12-03", "AUDCS_PARTIAL")
            }
        }
    }

    @Test
    void deletesOnlyTheStrayCopyWithItsRowsAndAgainNothing() {
        Map out = call(false)
        assertTrue(out.ok as boolean, "migration ok: ${out.errors}")
        assertEquals(2, out.rowsUpdated, "one stray per tenant")
        [A, B].each { String t ->
            assertEquals(["${t}_FIXED_DEC", "${t}_FIXED_NOV", "${t}_LONE_DEC", "${t}_PART_DEC", "${t}_PART_NOV", "${t}_SEEN_DEC", "${t}_SEEN_NOV",
                          "${t}_STRAY_NOV"]*.toString(),
                    findingIds(t), "${t}: only the stray copy goes")
            CHILDREN.each { String child ->
                assertEquals(0L, count(child, "${t}_STRAY_DEC"), "${t}: ${child} rows of the stray go with it")
                assertEquals(1L, count(child, "${t}_STRAY_NOV"), "${t}: ${child} rows of the November finding stay")
            }
        }
        assertTrue((out.messages as List).any { it.toString().contains("${A}_STRAY_DEC") && it.toString().contains("${A}_STRAY_NOV") },
                "the message names the copy and the finding that owns its record: ${out.messages}")

        Map again = call(false)
        assertEquals(0, again.rowsUpdated, "a second run deletes nothing")
        assertEquals(8, findingIds(A).size())
    }

    @Test
    void dryRunListsAndDeletesNothing() {
        Map out = call(true)
        assertTrue(out.ok as boolean, "dry run ok: ${out.errors}")
        assertEquals(2, out.rowsUpdated, "the dry run counts what it would delete")
        assertTrue((out.messages as List).any { it.toString().startsWith("Would delete") && it.toString().contains("${B}_STRAY_DEC") },
                "the dry run names each stray: ${out.messages}")
        [A, B].each { assertEquals(9, findingIds(it).size(), "${it}: nothing deleted") }
    }

    // ------------------------------------------------------------------ fixture

    private Map call(boolean dryRun) {
        return (Map) asSystem(ec) { ec.service.sync().name(SERVICE).parameters([dryRun: dryRun]).call() }
    }

    private void finding(String t, String id, String check, String period, String recordKey, String found, String lastSeen,
                         String state = "AUDFS_OPEN") {
        String f = "${t}_${id}".toString()
        Timestamp stamp = Timestamp.valueOf("${found} 06:20:00")
        upsert(ec, "darpan.audit.AuditFinding", [findingId: f, companyUserGroupId: t, statementId: "${t}_R13".toString(),
                checkId: "${t}_${check}".toString(), recordKey: recordKey, period: period, stateEnumId: state,
                headline: "cancelled in Shopify, not in HotWax", firstFoundDate: Date.valueOf(found), lastSeenDate: Date.valueOf(lastSeen)])
        upsert(ec, "darpan.audit.AuditFindingRecord", [findingId: f, recordSeqId: "01", companyUserGroupId: t, systemEnumId: "SHOPIFY",
                recordType: "order", recordId: recordKey])
        upsert(ec, "darpan.audit.AuditFindingCondition", [findingId: f, sequenceNum: 1L, companyUserGroupId: t, label: "Completed in HotWax", passed: "Y"])
        upsert(ec, "darpan.audit.AuditFindingEvent", [findingId: f, eventSeqId: "01", companyUserGroupId: t, eventStamp: stamp,
                eventDate: Date.valueOf(found), eventTypeEnumId: "AUDFE_FOUND", byTypeEnumId: "AUDAT_CHECK", byId: "${t}_${check}".toString()])
        upsert(ec, "darpan.audit.AuditFindingAcknowledgement", [findingId: f, companyUserGroupId: t, note: "known",
                acknowledgedByUserId: "ADMIN", acknowledgedStamp: stamp])
    }

    private void run(String t, String check, String period, String reportDate, String status) {
        upsert(ec, "darpan.audit.AuditCheckRun", [checkRunId: "${t}_${check}_${reportDate}".toString(), companyUserGroupId: t,
                checkId: "${t}_${check}".toString(), period: period, reportDate: Date.valueOf(reportDate),
                windowFromDate: Date.valueOf("${period}-01"), windowThruDate: Date.valueOf(reportDate), statusEnumId: status,
                runStamp: Timestamp.valueOf("${reportDate} 09:50:00")])
    }

    private List<String> findingIds(String t) {
        return (List<String>) asSystem(ec) {
            ec.entity.find("darpan.audit.AuditFinding").condition("companyUserGroupId", t).disableAuthz().list()*.findingId
                    .collect { it as String }.sort()
        }
    }

    private long count(String entity, String findingId) {
        return (long) asSystem(ec) { ec.entity.find(entity).condition("findingId", findingId).disableAuthz().count() }
    }
}
