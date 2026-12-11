package darpan.support

import org.junit.jupiter.api.Test

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-470: Moqui's runRequireNew runs its closure on a new thread, where the tenant ThreadLocals are gone, so a
 * scheduled job's reads inside it find nothing (DatasetRefreshSupport's lock guard never swapped, the scheduled config
 * snapshot read nothing). Every new transaction in darpan core goes through TenantAccessSupport.runRequireNew, which carries
 * the tenant. This guard fails on a direct `.transaction.runRequireNew(` anywhere else in src/main/groovy.
 * Text scan, no Moqui: runs in the unit pool.
 */
class RequireNewCarriesTenantGuardTests {

    private static final String HELPER = 'darpan/facade/common/TenantAccessSupport.groovy'

    @Test
    void everyNewTransactionCarriesTheTenant() {
        Path root = findMainGroovy()
        List<String> violations = []
        root.toFile().eachFileRecurse { File f ->
            if (!f.name.endsWith('.groovy')) return
            String rel = root.relativize(f.toPath()).toString().replace(File.separatorChar, '/' as char)
            if (rel == HELPER) return
            f.readLines('UTF-8').eachWithIndex { String line, int i ->
                String code = line.trim()
                if (code.startsWith('*') || code.startsWith('//') || code.startsWith('/*')) return
                if (code.contains('.transaction.runRequireNew(')) violations << "${rel}:${i + 1}: ${code.take(120)}".toString()
            }
        }
        assertTrue(violations.isEmpty(),
                "Use TenantAccessSupport.runRequireNew(ec, timeout, message) { } so the tenant reaches the new thread (DAR-BE-470):\n" +
                        violations.join('\n'))
    }

    private static Path findMainGroovy() {
        Path p = Paths.get('src/main/groovy').toAbsolutePath()
        if (Files.isDirectory(p)) return p
        Path q = Paths.get('runtime/component/darpan/src/main/groovy').toAbsolutePath()
        assertTrue(Files.isDirectory(q), "cannot find src/main/groovy from ${Paths.get('').toAbsolutePath()}")
        return q
    }
}
