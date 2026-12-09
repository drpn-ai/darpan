package darpan.reconciliation.automation

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

/**
 * DAR-BE-410. What AdmissionToolFactory does at startup: attaches the ticket store to the shared RunAdmission and queues
 * again the runs the JVM before this one left waiting (AdmissionRebuild).
 */
class AdmissionBoot {
    /** How long a waiting run may wait across a restart before it ends EXPIRED (Aditi 2026-12-09: 6 h, editable in prod). */
    static final String MAX_AGE_KEY = "darpan.reconciliation.automation.maxTicketAgeHours"
    /** Finished tickets are kept this long, for a look back after an incident, then purged at the next startup. */
    static final int PURGE_AFTER_DAYS = 14
    private static final Logger logger = LoggerFactory.getLogger(AdmissionBoot)

    static Map<String, Object> start(def ecfi) {
        RunAdmission admission = AutomationScheduler.getRunAdmission()
        EntityAdmissionStore store = new EntityAdmissionStore(ecfi)
        admission.useStore(store)
        Timestamp now = new Timestamp(System.currentTimeMillis())
        try {
            store.purgeFinished(new Timestamp(now.time - PURGE_AFTER_DAYS * 86_400_000L))
        } catch (Throwable t) {
            logger.warn("Admission tickets: finished ones not purged this boot: {}", t.toString())
        }
        return AdmissionRebuild.run([
                store          : store,
                admission      : admission,
                now            : now,
                maxAgeHours    : { -> store.maxAgeHours() },
                alert          : { String text -> store.postAlert(text) },
                workOf         : { Map ticket ->
                    Map params = ticket.parameters as Map ?: [:]
                    store.automationLive(params.automationId as String) ? AutomationScheduler.serviceWork(ecfi, params) : null
                },
                allowedServices: [AdmissionStore.EXECUTE_AUTOMATION] as Set<String>])
    }
}
