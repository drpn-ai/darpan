package darpan.reconciliation.automation

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

/**
 * DAR-BE-410. At boot, before any submit (AdmissionToolFactory), queues again the runs the JVM before this one left waiting.
 * Only OTHER instances' tickets are touched, so a run this JVM already queued is never queued twice (architect review
 * 2026-12-09). A run that had started is never run again: its ticket ends INTERRUPTED and its execution row is the
 * watchdog's (StuckRunReaper: FAILED, one card; then the retry pass or a person). When it had written no execution row the
 * reaper never sees it, so one alerts-room line says so (Aditi 2026-12-09 11:44). A run that waited longer than
 * maxTicketAgeHours ends EXPIRED with one alerts-room line. The age is read strictly: when the settings table has not loaded,
 * nothing expires and nothing waiting is queued (the next boot tries again). Pure: every Moqui touch is a seam.
 */
class AdmissionRebuild {
    private static final Logger logger = LoggerFactory.getLogger(AdmissionRebuild)
    private static final long HOUR = 3_600_000L
    private static final String DOT = " · "

    /**
     * @param args store, admission (RunAdmission), now (Timestamp), maxAgeHours (Closure<Integer>, strict),
     *        alert (Closure: text -> posted), workOf (Closure: ticket -> Runnable, or null when its automation is gone),
     *        allowedServices (Set<String>)
     * @return [rebuilt, interrupted, expired, alerted, skipped]
     */
    static Map<String, Object> run(Map args) {
        AdmissionStore store = args.store as AdmissionStore
        RunAdmission admission = args.admission as RunAdmission
        Timestamp now = args.now as Timestamp
        Closure alert = args.alert as Closure
        Closure workOf = args.workOf as Closure
        Set<String> allowed = (args.allowedServices ?: [AdmissionStore.EXECUTE_AUTOMATION]) as Set<String>
        Map<String, Object> summary = [rebuilt: 0, interrupted: 0, expired: 0, alerted: 0, skipped: false]

        List<Map> tickets = store.otherInstanceTickets(admission.instanceId)
        List<Map> waiting = []
        for (Map ticket : tickets) {
            if (ticket.statusId == AdmissionStore.STARTED) {
                interrupt(store, ticket, alert, summary)
            } else {
                waiting << ticket
            }
        }

        Integer maxAgeHours
        try {
            maxAgeHours = (args.maxAgeHours as Closure).call() as Integer
        } catch (Throwable t) {
            logger.error("Admission rebuild: {} waiting run(s) left for the next boot, their age cannot be checked: {}", waiting.size(), t.toString())
            summary.skipped = true
            return summary
        }
        Timestamp oldest = new Timestamp(now.time - Math.max(1, maxAgeHours ?: 1) * HOUR)

        for (Map ticket : waiting) {
            String ticketId = ticket.ticketId as String
            Timestamp created = ticket.createdDate as Timestamp
            if (created != null && created.before(oldest)) {
                store.markEnded(ticketId, AdmissionStore.EXPIRED, "waited longer than ${maxAgeHours} hours across a restart".toString())
                summary.expired = (summary.expired as int) + 1
                post(alert, "${who(ticket)}: a run waited more than ${maxAgeHours} h for a slot across a restart and was not started. " +
                        "Asked by ${ticket.submittedByUserId ?: 'the system'} at ${created}.", summary)
                continue
            }
            if (!(ticket.serviceName in allowed)) {
                store.markEnded(ticketId, AdmissionStore.EXPIRED, "service ${ticket.serviceName} may not be started from a ticket".toString())
                summary.expired = (summary.expired as int) + 1
                logger.error("Admission rebuild: ticket {} names {}, which a ticket may not start; expired", ticketId, ticket.serviceName)
                continue
            }
            Runnable work = workOf.call(ticket) as Runnable
            if (work == null) {
                store.markEnded(ticketId, AdmissionStore.EXPIRED, "its automation is gone, inactive or archived")
                summary.expired = (summary.expired as int) + 1
                continue
            }
            admission.enqueueRebuilt(ticket.tenantId as String, ticket.label as String, work, ticketId)
            summary.rebuilt = (summary.rebuilt as int) + 1
        }

        admission.seedTurnOrder(store.tenantsByLastStart(new Timestamp(now.time - 24 * HOUR)))
        admission.drain()
        logger.info("Admission rebuild: {}", summary)
        return summary
    }

    private static void interrupt(AdmissionStore store, Map ticket, Closure alert, Map<String, Object> summary) {
        store.markEnded(ticket.ticketId as String, AdmissionStore.INTERRUPTED, "the instance stopped while it ran; not run again")
        summary.interrupted = (summary.interrupted as int) + 1
        Timestamp started = ticket.startedDate as Timestamp
        String automationId = (ticket.parameters as Map)?.automationId as String
        if (started != null && automationId && store.executionSince(automationId, started)) return
        post(alert, "${who(ticket)}: a run had started when Darpan restarted but wrote no execution row, so no watchdog card covers it. " +
                "It was not run again. Asked by ${ticket.submittedByUserId ?: 'the system'}, started ${started}.", summary)
    }

    private static String who(Map ticket) { return "${ticket.tenantId ?: '-'}${DOT}${ticket.label}" }

    private static void post(Closure alert, Object text, Map<String, Object> summary) {
        try {
            if (alert.call(text.toString())) summary.alerted = (summary.alerted as int) + 1
            else logger.warn("Admission rebuild: no alerts room took: {}", text)
        } catch (Throwable t) {
            logger.warn("Admission rebuild: alerts line not posted ({}): {}", t.toString(), text)
        }
    }
}
