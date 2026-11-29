package darpan.reconciliation.automation

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 S99-030 (S06 F-C3): a catch that swallows a real read (a source, a URL, a tenant name, an enum label, the
 * message facade's errors) logs it. What is left as `catch (... ignored)` in the automation package is a parse or probe
 * fallback whose fallback IS the answer (a zone id, a timestamp, JSON, an SFTP probe). The cap is per file and only goes
 * down: a new silent catch fails here and needs either a log or a reviewer's yes to raise its file's number.
 */
class AutomationSilentCatchRatchetTests {

    private static final Map<String, Integer> CAP = [
            "AutomationExecutionSupport.groovy"  : 1,   // parseJsonMap: unparseable text reads as an empty map
            "AutomationRunNotifier.groovy"       : 0,
            "AutomationRuntimeSupport.groovy"    : 0,   // DAR-BE-409: its relativePath catch left with normalizeDataManagerPath
            "AutomationScheduler.groovy"         : 1,
            "AutomationSourceConfig.groovy"      : 0,
            "AutomationWindows.groovy"           : 8,   // zone/timestamp/duration parse fallbacks
            "DarpanSftpClient.groovy"            : 1,
            "SftpAutomationSupport.groovy"       : 4,
            "SourceExtractOptionsSupport.groovy" : 2,
            "pollSftpAndRunReconciliation.groovy": 9,
    ]

    @Test
    void silentCatchesInTheAutomationPackageOnlyGoDown() {
        File root = [new File('.'), new File('runtime/component/darpan')].find { new File(it, 'src/main/groovy/darpan').isDirectory() }
        File dir = new File(root, 'src/main/groovy/darpan/reconciliation/automation')
        List<String> over = []
        dir.listFiles().findAll { it.name.endsWith('.groovy') }.each { File f ->
            int count = f.readLines().count { it =~ /catch \([A-Za-z|. ]+ ignored\)/ } as int
            int cap = CAP.get(f.name, 0)
            if (count > cap) over << "${f.name}: ${count} silent catches, cap ${cap}".toString()
        }
        assertTrue(over.isEmpty(), "log what a catch swallows, or justify raising the cap: ${over}")
    }
}
