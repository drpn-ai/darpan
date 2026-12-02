package darpan.support

import org.junit.jupiter.api.Test

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.regex.Matcher
import java.util.regex.Pattern

import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-447 (7), Aditi 2026-12-02: "nothing should be left unchecked EVER". Every message in production Groovy that says
 * records were left unjudged ("left as reported", "left out", "not judged", "not checked", a cap, "may be truncated",
 * "skipped") is listed below with why it is safe: it marks the read PARTIAL (VerificationGaps / the pass's `unchecked`, so
 * the check closes nothing and reads again), it fails the read or the run, or it is not about records at all. A new one
 * fails here until it does one of those and is listed; a listed one that is gone fails too, so the list stays true.
 * Scans darpan and the system components beside it (an absent component is skipped). Pure; no Moqui boot.
 */
class NothingLeftUncheckedGuardTests {

    static final Pattern GAP = Pattern.compile(
            /left as reported|left out|not judged|not checked|not be checked|page cap|-fire cap|partial coverage|coverage partial|may be truncated|the most read|later ones are not|were skipped|was skipped|and skipped/,
            Pattern.CASE_INSENSITIVE)
    static final Pattern LITERAL = Pattern.compile(/"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'/)
    static final List<String> COMPONENTS = ["darpan", "shopify-darpan", "netsuite-darpan", "database-darpan", "darpan-hotwax"]

    static final String PARTIAL = "marks the side PARTIAL through the pass's unchecked reasons (VerificationGaps)"
    static final String FAILS = "fails the read or the run; nothing is passed as complete"
    static final String NOT_RECORDS = "not about records a check judges"

    /** component/path/File.groovy :: the literal's first 60 characters -> why it is safe. */
    static final Map<String, String> KNOWN = [
            "darpan/darpan/agent/pipeline/AgentProvenance.groovy :: after.operator must be EXCLUDE_IN or left out": NOT_RECORDS,
            "darpan/darpan/audit/AuditAutomationSupport.groovy :: Audit check \${check.checkCode}: \${keys.size()} record(s) onl": "dated before this run's read: the run that read them judged them (incremental read, DAR-BE-320)",
            "darpan/darpan/audit/AuditRunUpdateSupport.groovy :: Audit run update {}: not email addresses, left out: {}": NOT_RECORDS,
            "darpan/darpan/datasource/DataSourceDefinitionSupport.groovy :: \${where}: a drop needs a name, one word: the count of what i": NOT_RECORDS,
            "darpan/darpan/datasource/DeriveEngine.groovy :: Derive rules reached the \${RuleEngineSupport.MAX_RULE_FIRES}": FAILS,
            "darpan/darpan/facade/reconciliation/ExchangePairVerificationSupport.groovy ::  Sweep truncated — partial coverage.": "an older shopify-darpan sweep that stopped early: also unchecked, so PARTIAL",
            "darpan/darpan/facade/reconciliation/ExchangePairVerificationSupport.groovy :: OMS pair lookup failed for some exchanges; they are left as ": PARTIAL,
            "darpan/darpan/facade/reconciliation/ExchangePairVerificationSupport.groovy :: OMS pair lookup unavailable for some exchanges; they are lef": PARTIAL,
            "darpan/darpan/facade/reconciliation/ExchangePairVerificationSupport.groovy :: Shopify exchange sweep failed, so exchange presence was not ": PARTIAL,
            "darpan/darpan/facade/reconciliation/ExchangePairVerificationSupport.groovy :: Shopify exchange sweep unavailable, so exchange presence was": PARTIAL,
            "darpan/darpan/facade/reconciliation/MissingDiffVerificationSupport.groovy :: Verification lookup for \${label} could not be checked for \${": PARTIAL,
            "darpan/darpan/facade/reconciliation/MissingDiffVerificationSupport.groovy :: Verification lookup for \${label} failed; \${ids.size()} missi": PARTIAL,
            "darpan/darpan/facade/reconciliation/ReturnPresenceVerificationSupport.groovy :: Cancellation-refund lookup did not complete for \${chunk.size": PARTIAL,
            "darpan/darpan/facade/reconciliation/ReturnPresenceVerificationSupport.groovy :: Cancellation-refund lookup failed for \${chunk.size()} order(": PARTIAL,
            "darpan/darpan/facade/reconciliation/ReturnPresenceVerificationSupport.groovy :: Order-line pairing lookup did not complete for \${chunk.size(": PARTIAL,
            "darpan/darpan/facade/reconciliation/ReturnPresenceVerificationSupport.groovy :: Order-line pairing lookup failed for \${chunk.size()} order(s": PARTIAL,
            "darpan/darpan/facade/reconciliation/ReturnPresenceVerificationSupport.groovy :: Return presence check could not grade \${malformedCount} repo": "no date to grade against the grace window: the row stays a finding, never passed",
            "darpan/darpan/facade/reconciliation/ReturnPresenceVerificationSupport.groovy :: Return presence check could not read the OMS extract; the su": PARTIAL,
            "darpan/darpan/facade/reconciliation/RunVerificationSupport.groovy :: A verification lookup reported an error; the differences it ": PARTIAL,
            "darpan/darpan/facade/reconciliation/RunVerificationSupport.groovy :: Rebuilt return pairing could not run; the differences are le": PARTIAL,
            "darpan/darpan/facade/reconciliation/RunVerificationSupport.groovy :: Verification pass could not finish; the differences are left": PARTIAL,
            "darpan/darpan/judge/JudgeReplaySupport.groovy :: \${keyless} \${side} records set aside have no compare id: the": "replay harness (DAR-BE-318 parity gate), not a run: its counts are what the parity report compares",
            "darpan/darpan/judge/JudgeReplaySupport.groovy :: \${n} \${side} records set aside under a key the compare alrea": "replay harness (DAR-BE-318 parity gate), not a run: its counts are what the parity report compares",
            "darpan/darpan/judge/JudgeReplaySupport.groovy :: \${n} \${type} rows are not pairs and were not judged": "replay harness (DAR-BE-318 parity gate), not a run: its counts are what the parity report compares",
            "darpan/darpan/judge/JudgeReplaySupport.groovy :: \${repeated} \${side} records set aside under a compare id alr": "replay harness (DAR-BE-318 parity gate), not a run: its counts are what the parity report compares",
            "darpan/darpan/judge/JudgeReplaySupport.groovy :: The \${side} sidecar is truncated: what it left out reads as ": "replay harness (DAR-BE-318 parity gate), not a run: its counts are what the parity report compares",
            "darpan/darpan/peak/PeakPeriodLoader.groovy :: Peak period {} (tenant {}) left out of scheduling: its peak ": NOT_RECORDS,
            "darpan/darpan/peak/PeakPeriodLoader.groovy :: Peak period {} (tenant {}) left out of scheduling: peak hour": NOT_RECORDS,
            "darpan/darpan/pulse/SyncPulseSupport.groovy :: This pulse was skipped: \${normalize(admitted.error) ?: 'no r": "the whole pulse did not run (no run slot) and says so; it passes nothing",
            "darpan/darpan/reconciliation/core/CompareDatasetSupport.groovy :: \${sideRef} has \${count} record(s) with a blank key; they are": "Aditi 2026-12-02 (DAR-BE-447 step 3 dropped): a record with no key is out of the check's scope; the alerts room hears the count, and a filter keeps it out (Gorjana RS_100518 #GORWS)",
            "darpan/darpan/reconciliation/core/JsonRecordLines.groovy :: {} of the records array's elements in {} are not objects and": "array elements that are not records (not objects)",
            "darpan/darpan/reconciliation/core/RuleSetCompareScopeAdapter.groovy :: every record under them is reported as a duplicate finding a": "each record is reported as a duplicate finding",
            "darpan/darpan/reconciliation/notification/AstronomyFacts.groovy :: Each year the Sun passes in front of Ophiuchus, a constellat": NOT_RECORDS,
            "darpan/darpan/reconciliation/rule/RuleEngineSupport.groovy :: Rule evaluation for ruleSet={} reached the {}-fire cap; resu": FAILS,
            "darpan/darpan/reconciliation/rule/RuleEngineSupport.groovy :: reached the \${MAX_RULE_FIRES}-fire cap, so some rows may not": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyCompletedReturnsSupport.groovy :: Order \${orderId} has \${SHOPIFY_MOST} refunds or more, the mo": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyCompletedReturnsSupport.groovy :: Shopify did not give order \${orderId}'s refunds, so complete": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyCompletedReturnsSupport.groovy :: Shopify did not give the rest of order \${orderId}'s \${what},": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyCompletedReturnsSupport.groovy :: Shopify said there are more orders but gave no new cursor, s": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyReturnRefsSupport.groovy :: ; \${canceled} canceled return(s) on them were left out": "a canceled return books nothing in HotWax: out of scope, counted in the warning",
            "shopify-darpan/shopify/reconciliation/automation/ShopifyReturnRefsSupport.groovy :: ; \${refundEventsOnRebuiltOrders} refund(s) on them were not ": "OPEN (DAR-BE-447): Shopify serves no refunds on orders past its 60-day read limit without read_all_orders; the fix is that scope",
            "shopify-darpan/shopify/reconciliation/automation/ShopifyReturnRefsSupport.groovy :: Order \${orderId} has \${ShopifyNestedPages.SHOPIFY_MOST} fulf": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyReturnRefsSupport.groovy :: Order \${orderId} has \${ShopifyNestedPages.SHOPIFY_MOST} refu": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyReturnRefsSupport.groovy :: Shopify did not give the rest of order \${orderId}'s \${what},": FAILS,
            "shopify-darpan/shopify/reconciliation/automation/ShopifyReturnRefsSupport.groovy :: Shopify does not expose on orders past the read limit, so th": "OPEN (DAR-BE-447): Shopify serves no refunds on orders past its 60-day read limit without read_all_orders; the fix is that scope",
    ]

    @Test
    void everyMessageThatLeavesRecordsUnjudgedIsListedWithWhyItIsSafe() {
        Map<String, String> found = scan()
        List<String> unlisted = ((found.keySet() - KNOWN.keySet()) as List<String>).sort()
        List<String> gone = ((KNOWN.keySet() - found.keySet()) as List<String>).sort()
        assertTrue(unlisted.isEmpty(), ("These messages leave records unjudged. Make the read PARTIAL (VerificationGaps.note, or " +
                "the pass's unchecked) or fail it, then list it in KNOWN with why:\n" + unlisted.collect { "  \"${it}\"" }.join("\n")))
        assertTrue(gone.isEmpty(), "These listed messages are gone; take them off KNOWN:\n" + gone.join("\n"))
    }

    static Map<String, String> scan() {
        Path components = componentsRoot()
        Map<String, String> found = new TreeMap<>()
        COMPONENTS.each { String component ->
            Path root = components.resolve(component).resolve("src/main/groovy")
            if (!Files.isDirectory(root)) return
            Files.walk(root).withCloseable { stream ->
                stream.filter { Path p -> p.toString().endsWith(".groovy") }.forEach { Path file ->
                    String rel = component + "/" + root.relativize(file).toString().replace(File.separatorChar, '/' as char)
                    file.toFile().eachLine("UTF-8") { String line ->
                        String code = line.trim()
                        if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) return
                        Matcher m = LITERAL.matcher(line)
                        while (m.find()) {
                            String literal = m.group()
                            if (GAP.matcher(literal).find()) {
                                found.put(rel + " :: " + literal.substring(1, Math.min(literal.length() - 1, 61)), line.trim())
                            }
                        }
                    }
                }
            }
        }
        return found
    }

    private static Path componentsRoot() {
        for (String candidate : ["..", "runtime/component"]) {
            Path p = Paths.get(candidate).toAbsolutePath().normalize()
            if (Files.isDirectory(p.resolve("darpan/src/main/groovy"))) return p
        }
        throw new IllegalStateException("cannot find runtime/component from ${Paths.get('').toAbsolutePath()}")
    }
}
