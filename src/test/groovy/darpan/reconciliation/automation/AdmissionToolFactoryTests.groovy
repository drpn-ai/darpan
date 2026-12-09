package darpan.reconciliation.automation

import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContextFactory

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-410. The rebuild runs once from a ToolFactory's init: Moqui calls every init during startup, after the facades are
 * up and before the job runner's first check (120 s initial delay) or any request, so it runs before any submit. A failing
 * rebuild never stops Moqui from starting.
 */
class AdmissionToolFactoryTests {

    @Test
    void initRunsTheRebuildOnce() {
        List<Object> booted = []
        AdmissionToolFactory factory = new AdmissionToolFactory({ Object ecf -> booted << ecf })
        ExecutionContextFactory ecf = [:] as ExecutionContextFactory
        factory.init(null)
        factory.init(ecf)
        assertEquals([ecf], booted, "once per factory, and never with no ECF")
    }

    @Test
    void aRebuildThatThrowsNeverStopsStartup() {
        AdmissionToolFactory factory = new AdmissionToolFactory({ Object ecf -> throw new IllegalStateException("database down") })
        factory.init([:] as ExecutionContextFactory)
    }

    @Test
    void destroyDetachesTheStoreSoAReinitNeverWritesThroughAnOldFactory() {
        RunAdmission admission = new RunAdmission(1, 1, 85, { -> null }, { Runnable r -> } as java.util.concurrent.Executor, 50)
        admission.useStore(new FakeAdmissionStore())
        AdmissionToolFactory factory = new AdmissionToolFactory({ Object ecf -> }, { -> admission })
        factory.destroy()
        assertNull(admission.store)
    }

    @Test
    void moquiConfRegistersTheFactory() {
        String conf = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component/darpan/MoquiConf.xml").toFile().text
        assertTrue(conf.contains('<tool-factory class="darpan.reconciliation.automation.AdmissionToolFactory"'), "MoquiConf.xml registers it")
    }
}
