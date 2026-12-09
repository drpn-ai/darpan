package darpan.reconciliation.automation

import org.moqui.context.ExecutionContextFactory
import org.moqui.context.ToolFactory
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * DAR-BE-410. Runs the admission rebuild once at startup. Moqui calls every tool factory's init synchronously while it
 * starts, after the facades are up and before the job runner's first check (120 s initial delay) or any request, so the
 * rebuild finishes before any submit and never races one (architect review 2026-12-09). A failing rebuild is logged and
 * never stops Moqui from starting: the tickets stay and the next boot tries again. destroy detaches the store.
 */
class AdmissionToolFactory implements ToolFactory<Void> {
    private static final Logger logger = LoggerFactory.getLogger(AdmissionToolFactory)

    private final Closure boot
    private final Closure<RunAdmission> admissionSource
    private boolean booted

    AdmissionToolFactory() {
        this({ ExecutionContextFactory ecf -> AdmissionBoot.start(ecf) }, { -> AutomationScheduler.getRunAdmission() })
    }

    /** Test seam: what init runs. */
    AdmissionToolFactory(Closure boot) { this(boot, { -> AutomationScheduler.getRunAdmission() }) }

    /** Test seam: what init runs, and the RunAdmission destroy detaches. */
    AdmissionToolFactory(Closure boot, Closure<RunAdmission> admissionSource) {
        this.boot = boot
        this.admissionSource = admissionSource
    }

    @Override String getName() { return "DarpanAdmissionTickets" }

    @Override
    void init(ExecutionContextFactory ecf) {
        if (ecf == null || booted) return
        booted = true
        try {
            boot.call(ecf)
        } catch (Throwable t) {
            logger.error("Admission rebuild failed; waiting tickets stay for the next boot", t)
        }
    }

    @Override Void getInstance(Object... parameters) { return null }

    @Override
    void destroy() {
        RunAdmission admission = admissionSource.call()
        AdmissionStore store = admission?.store
        admission?.useStore(null)
        if (store instanceof EntityAdmissionStore) ((EntityAdmissionStore) store).close()
    }
}
