package darpan.audit

import groovy.xml.XmlParser
import org.junit.jupiter.api.Test

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DRP-170, DAR-BE-401. record#CheckOutcome writes one check's run, findings and closes for a morning in one transaction it begins itself
 * (AutomationExecutionSupport.dispatchInternalService calls it with none open). On the global 60 s default, GORJANA's R1
 * check (32k-48k NetSuite-only rows) timed out on 28, 29 and 30 Nov 2026 and every morning's findings were refused.
 * The service declares its own longer timeout. Chunking the writes is DRP-171. A pure unit test: no Moqui.
 */
class AuditLedgerTransactionTimeoutTest {

    /** Moqui's global default, which a big check's findings outran. */
    static final int GLOBAL_DEFAULT_SECONDS = 60

    @Test
    void recordCheckOutcomeDeclaresATimeoutLongerThanTheGlobalDefault() {
        def service = new XmlParser(false, false).parse(root().resolve("service/audit/AuditLedgerServices.xml").toFile())
                .service.find { it.@verb == "record" && it.@noun == "CheckOutcome" }
        assertNotNull(service, "audit.AuditLedgerServices.record#CheckOutcome is defined")
        String timeout = service.attribute("transaction-timeout")
        assertNotNull(timeout, "record#CheckOutcome declares transaction-timeout")
        assertTrue((timeout as int) >= 10 * GLOBAL_DEFAULT_SECONDS,
                "record#CheckOutcome transaction-timeout is ${timeout}s, at least 600s expected")
    }

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath().normalize()
        return [cwd, cwd.resolve("runtime/component/darpan"), cwd.resolve("darpan-backend/runtime/component/darpan")]
                .find { Files.exists(it.resolve("service/audit/AuditLedgerServices.xml")) }
    }
}
