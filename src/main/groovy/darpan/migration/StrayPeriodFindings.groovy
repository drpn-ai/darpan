package darpan.migration

import darpan.facade.common.TenantScopedFinder
import groovy.transform.CompileDynamic
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-443 cleanup: deletes the later-period copies of findings that a past-period re-check wrote on 3.6.3 or older.
 * Until af6f5c8a a verify read and recorded under the period of the morning it fired in, not its finding's: re-checking a
 * November finding on 2 December wrote a December finding from the November record (gorjana R13 F-217112, from F-130294).
 * The December read never holds that record, so the copy can never close and raises FINDINGS_CANNOT_CLOSE every morning.
 *
 * <p><strong>What counts as a stray.</strong> An open finding when (1) an earlier period of the same tenant, check and
 * statement holds an open finding for the same record (a fixed twin keeps the copy: gorjana R9 F-217225, a Nov 30 return
 * the read's slack carried into December against F-216773, fixed, may be a real difference), and (2) a complete (ran) morning of its own period has a report date after
 * its last-seen date. A complete morning reads every open finding of its period again (DAR-BE-119), so a finding it did not
 * see again is out of its period's reads: one it can never close. A later-period finding mornings still see, an unclosable
 * one with no earlier twin (the alarm's to explain), and one whose later mornings were only partial are kept.</p>
 *
 * <p><strong>How it deletes.</strong> The finding with its records, conditions, events and acknowledgement, as retention's
 * finding sweep does, each by its own tenant. The earlier finding, which owns the record, is untouched. The dry run lists
 * every stray with its twin. Idempotent: a second run finds nothing.</p>
 */
@CompileDynamic
class StrayPeriodFindings {
    private static final Logger logger = LoggerFactory.getLogger(StrayPeriodFindings.class)
    private static final String REASON = "migration STRAY_PERIOD_FINDINGS (DAR-BE-443): every tenant's findings, each stray deleted with its own tenant condition"
    static final List<String> CHILDREN = ["darpan.audit.AuditFindingRecord", "darpan.audit.AuditFindingCondition",
                                          "darpan.audit.AuditFindingEvent", "darpan.audit.AuditFindingAcknowledgement"]

    static Map run(def ec, boolean dryRun) {
        // The latest complete morning of each check and period.
        Map<String, java.sql.Date> lastRan = [:]
        TenantScopedFinder.findGlobalUnscoped(ec, "darpan.audit.AuditCheckRun", REASON).condition("statusEnumId", "AUDCS_RAN")
                .selectField("companyUserGroupId").selectField("checkId").selectField("period").selectField("reportDate").useCache(false).list().each {
            String k = key(it.companyUserGroupId, it.checkId, it.period)
            java.sql.Date d = it.reportDate as java.sql.Date
            if (lastRan[k] == null || d.after(lastRan[k])) lastRan[k] = d
        }

        // Open findings a later complete morning of their period did not see again.
        Map<String, List<Map>> unseen = [:]
        TenantScopedFinder.findGlobalUnscoped(ec, "darpan.audit.AuditFinding", REASON).condition("stateEnumId", "AUDFS_OPEN")
                .selectField("findingId").selectField("companyUserGroupId").selectField("checkId").selectField("statementId")
                .selectField("period").selectField("recordKey").selectField("lastSeenDate").useCache(false).list().each {
            java.sql.Date ran = lastRan[key(it.companyUserGroupId, it.checkId, it.period)]
            if (ran == null || !ran.after(it.lastSeenDate as java.sql.Date)) return
            unseen.computeIfAbsent(key(it.companyUserGroupId, it.checkId, it.statementId, it.recordKey)) { [] } <<
                    [findingId: it.findingId, tenant: it.companyUserGroupId, period: it.period, recordKey: it.recordKey]
        }

        // Of those, the ones an earlier period of the same check, statement and record still holds open: that finding owns
        // the problem, so the copy carries nothing of its own. A fixed twin keeps the copy (it may be a real difference).
        List<Map> strays = []
        (unseen.values().collect { it[0].recordKey as String } as Set<String>).toList().collate(500).each { List<String> chunk ->
            TenantScopedFinder.findGlobalUnscoped(ec, "darpan.audit.AuditFinding", REASON).condition("recordKey", "in", chunk)
                    .condition("stateEnumId", "AUDFS_OPEN").selectField("findingId").selectField("companyUserGroupId").selectField("checkId").selectField("statementId")
                    .selectField("period").selectField("recordKey").useCache(false).list().each { twin ->
                unseen[key(twin.companyUserGroupId, twin.checkId, twin.statementId, twin.recordKey)]?.each { Map f ->
                    if ((twin.period as String) < (f.period as String) && !f.twinId) f.twinId = twin.findingId
                }
            }
        }
        unseen.values().flatten().each { Map f -> if (f.twinId) strays << f }

        List<String> messages = []
        int deleted = 0
        strays.sort { it.findingId as String }.each { Map f ->
            String what = "${f.tenant} ${f.findingId} (${f.period}; its record is ${f.twinId}'s)".toString()
            if (dryRun) {
                deleted++
                messages << "Would delete ${what}".toString()
                return
            }
            CHILDREN.each { String child ->
                TenantScopedFinder.findGlobalUnscoped(ec, child, REASON)
                        .condition([companyUserGroupId: f.tenant, findingId: f.findingId]).deleteAll()
            }
            TenantScopedFinder.findGlobalUnscoped(ec, "darpan.audit.AuditFinding", REASON)
                    .condition([companyUserGroupId: f.tenant, findingId: f.findingId]).deleteAll()
            deleted++
            messages << "Deleted ${what}".toString()
        }
        logger.info("STRAY_PERIOD_FINDINGS${dryRun ? ' (dry run)' : ''}: ${deleted} stray finding(s)")
        if (!strays) messages << "No stray findings."
        return [deleted: deleted, messages: messages]
    }

    private static String key(Object... parts) { parts.collect { it as String }.join('\u0001') }
}
