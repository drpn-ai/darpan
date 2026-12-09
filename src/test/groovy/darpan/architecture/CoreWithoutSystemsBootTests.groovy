package darpan.architecture

import darpan.admin.transfer.TransferSpecs
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import groovy.xml.XmlSlurper
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.moqui.context.ExecutionContext

import java.nio.file.Files
import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-177 (Aditi 2026-11-02): darpan core runs with no system component installed. Boots Moqui on a runtime whose
 * component folder holds everything except darpan-hotwax, shopify-darpan and netsuite-darpan (links to the real
 * runtime, so nothing is copied), and asks whether anything core defines names a table only a system component
 * defines.
 *
 * Slice A: core's entity ECAs and its tenant EntityFilter rows. The transfer specs already skip a connection kind whose
 * table is not defined (TransferSpecs.isEntityAvailable); this holds that line too.
 */
class CoreWithoutSystemsBootTests {

    static final List<String> SYSTEM_COMPONENTS = ["darpan-hotwax", "shopify-darpan", "netsuite-darpan"]

    static ExecutionContext ec
    static Path runtime

    @BeforeAll
    static void bootCoreOnly() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        Path real = backendRoot.resolve("runtime")
        runtime = backendRoot.resolve("runtime/tmp/core-only-runtime")
        if (Files.exists(runtime)) runtime.toFile().deleteDir()
        Files.createDirectories(runtime.resolve("component"))
        real.toFile().listFiles().each { File f ->
            if (f.name in ["component", "tmp"]) return
            Files.createSymbolicLink(runtime.resolve(f.name), f.toPath())
        }
        Files.createDirectories(runtime.resolve("tmp"))
        real.resolve("component").toFile().listFiles().findAll { it.isDirectory() && !(it.name in SYSTEM_COMPONENTS) }.each { File c ->
            Files.createSymbolicLink(runtime.resolve("component").resolve(c.name), c.toPath())
        }
        ec = ReconciliationSmokeTestSupport.bootMoquiOnRuntime(backendRoot, runtime, "core-only-boot")
    }

    @AfterAll
    static void stop() {
        if (ec != null) ReconciliationSmokeTestSupport.cleanupMoqui(ec)
        if (runtime != null && Files.exists(runtime)) runtime.toFile().deleteDir()
    }

    @Test
    void coreBootsWithNoSystemComponent() {
        assertFalse(ec.entity.isEntityDefined("darpan.shopify.ShopifyAuthConfig"), "the system components are really absent")
        assertFalse(ec.entity.isEntityDefined("darpan.hotwax.HotWaxOmsRestSourceConfig"))
        assertTrue(ec.entity.isEntityDefined("darpan.audit.AuditFinding"))
    }

    @Test
    void everyEntityEcaInCoreNamesATableCoreDefines() {
        File entityDir = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component/darpan/entity").toFile()
        List<String> named = entityDir.listFiles().findAll { it.name.endsWith(".eecas.xml") }.collectMany { File f ->
            new XmlSlurper().parse(f).'eeca'.collect { "${f.name}: ${it.@entity}".toString() }
        }
        assertTrue(named.size() > 10, "the ECA files were read: ${named.size()}")
        assertEquals([], named.findAll { !ec.entity.isEntityDefined(it.substring(it.indexOf(': ') + 2)) })
    }

    @Test
    void everyTenantFilterCoreSeedsNamesATableCoreDefines() {
        // Smoke boots load no seed data, so the rows are read from core's data files (every type a deploy loads).
        File dataDir = ReconciliationSmokeTestSupport.resolveBackendRoot().resolve("runtime/component/darpan/data").toFile()
        List<String> filtered = dataDir.listFiles().findAll { it.name.endsWith(".xml") }.collectMany { File f ->
            new XmlSlurper().parse(f).'**'.findAll { it.name() == "moqui.security.EntityFilter" }
                    .collect { "${it.@entityFilterId}: ${it.@entityName}".toString() }
        }
        assertTrue(filtered.size() > 10, "the filter rows were read: ${filtered.size()}")
        assertEquals([], filtered.findAll { !ec.entity.isEntityDefined(it.substring(it.indexOf(': ') + 2)) }.sort())
    }

    @Test
    void everyTransferKindIsDefinedOrSkippedAsAnAbsentConnection() {
        List<String> missing = TransferSpecs.KINDS.findAll { !TransferSpecs.isEntityAvailable(ec, it.entityName as String) }
                .collect { it.kind as String }
        assertTrue(missing.every { it in TransferSpecs.CONNECTION_KINDS }, "only a connection kind may be absent: ${missing}")
    }
}
