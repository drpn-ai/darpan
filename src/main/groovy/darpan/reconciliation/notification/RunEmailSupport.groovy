package darpan.reconciliation.notification

import darpan.audit.AuditDigestSupport
import darpan.audit.AuditSchedule
import darpan.email.EmailCopy
import darpan.facade.auth.PasswordResetSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.common.TenantScopedFinder
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.readField

/**
 * DAR-BE-451 (Aditi 2026-12-03: "reconciliation runs can send an email too"). Who an automation's runs are emailed to, and
 * the send. Recipients live on the automation (ReconciliationAutomation.runEmailAddresses), as an audit's run email lives on
 * its audit, and only a tenant admin sets them (facade set#AutomationRunEmail). A finished run's email carries the words its
 * chat card carries (RunNotificationVoice, DAR-BE-210/248) in the official frame (DARPAN_RECON_RUN); a quiet day sends its
 * one line (DAR-BE-390). A run error is never emailed: it goes to Darpan's alerts room only (DAR-BE-015). A disabled
 * account is never mailed, checked at send (DAR-BE-397). A saved run played by hand has no automation, so no email. An
 * automation an audit's checks run through is emailed by its audit, once per audit run (DAR-BE-207), never per check run
 * (Aditi 2026-12-03), so its runs send none and set#AutomationRunEmail refuses it.
 * Sends go through PasswordResetSupport.sendEmail, the seam tests record. Never throws: a failed email never touches the run.
 */
class RunEmailSupport {
    private static final Logger logger = LoggerFactory.getLogger(RunEmailSupport)
    private static final String WHY = "run email on a background thread: the automation is read for the run's own tenant"
    static final String TEMPLATE = "DARPAN_RECON_RUN"
    static final String AUTOMATION = "darpan.reconciliation.ReconciliationAutomation"

    /** The addresses in raw (a list, or text split on , and ;), lowercased, each once; anything not an address is left out. */
    static List<String> recipients(Object raw) {
        return AuditDigestSupport.emailsOf(joined(raw))*.toLowerCase().unique()
    }

    /** What in raw is not an email address, as given. */
    static List<String> notAddresses(Object raw) {
        return split(raw).findAll { !AuditDigestSupport.emailsOf(it) }
    }

    /** raw as runEmailAddresses stores it: "a@x.example, b@y.example", or null for none. */
    static String stored(Object raw) {
        return recipients(raw).join(", ") ?: null
    }

    /** The automation's run email as its page shows it: {to [addresses], canEdit (the caller is a tenant admin)}. */
    static Map<String, Object> settings(def ec, def automation) {
        return [to     : recipients(readField(automation, "runEmailAddresses")),
                canEdit: TenantAccessSupport.isTenantAdmin(ec, normalize(readField(automation, "companyUserGroupId")))] as Map<String, Object>
    }

    /**
     * Emails one run of automationId (the tenant's own; another tenant's is never read) to its recipients, disabled accounts
     * left out. words is asked only when someone is to be mailed: {lines [the card's words], runUrl}. quiet marks a quiet
     * day's one line. Returns {sent, reason, to}; never throws.
     */
    static Map<String, Object> sendRun(def ec, String tenantId, String automationId, boolean quiet, Closure<Map> words) {
        try {
            if (!tenantId || !automationId) return [sent: false, reason: "NO_AUTOMATION"] as Map<String, Object>
            def automation = TenantScopedFinder.findOneOwnedByTenant(ec, AUTOMATION, "automationId", automationId, tenantId, WHY)
            if (automation == null) return [sent: false, reason: "NO_AUTOMATION"] as Map<String, Object>
            if (AuditSchedule.auditOfAutomation(ec, tenantId, automationId)) return [sent: false, reason: "AUDIT"] as Map<String, Object>
            List<String> to = AuditDigestSupport.withoutDisabled(ec, recipients(automation.runEmailAddresses))
            if (!to) return [sent: false, reason: "NO_RECIPIENTS"] as Map<String, Object>
            Map said = words.call() ?: [:]
            List<String> lines = cardLines(said.lines)
            if (!lines) return [sent: false, reason: "NO_WORDS"] as Map<String, Object>
            String runName = normalize(automation.automationName) ?: automationId
            String tenantName = TenantAccessSupport.resolveTenantLabelForUserGroupId(ec, tenantId) ?: tenantId
            Map<String, Object> params = [runName: runName, tenantName: tenantName, runLines: lines, runUrl: normalize(said.runUrl),
                    quiet: quiet] as Map<String, Object>
            // The subject is a copy block; a database without it still sends a subject that says what happened.
            params.runSubject = EmailCopy.text(ec, TEMPLATE, "subject.run", params + [headline: lines[0]]) ?: "${tenantName}: ${lines[0]}".toString()
            PasswordResetSupport.sendEmail.call(ec, TEMPLATE, to.join(","), params)
            return [sent: true, reason: null, to: to] as Map<String, Object>
        } catch (Throwable e) {
            logger.warn("Run email for automation {} of tenant {} failed (best-effort): {}", automationId, tenantId, e.getClass().name)
            return [sent: false, reason: "FAILED"] as Map<String, Object>
        }
    }

    /**
     * The card's lines as an email shows them: chat's *bold* markers dropped (an email has no bold), a blank line kept as the
     * break between the headline and the Details, none at either end.
     */
    static List<String> cardLines(Object raw) {
        List<String> lines = ((raw ?: []) as List).collect { (normalize(it) ?: "").replaceAll(/^\*(.+)\*$/, '$1') } as List<String>
        while (lines && !lines[0]) lines.remove(0)
        while (lines && !lines[-1]) lines.remove(lines.size() - 1)
        return lines
    }

    private static List<String> split(Object raw) {
        List given = raw instanceof Collection ? raw as List : (raw ? raw.toString().split(/[,;]/) as List : [])
        return given.collect { it?.toString()?.trim() }.findAll { it } as List<String>
    }

    private static String joined(Object raw) { return split(raw).join(",") }
}
