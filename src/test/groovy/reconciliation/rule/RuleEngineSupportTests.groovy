package reconciliation.rule

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertSame

class RuleEngineSupportTests {

    @Test
    void sanitizeIdTokenNormalizesGeneratedIds() {
        assertEquals("RS_123_BAD_ID", RuleEngineSupport.sanitizeIdToken("123 bad id!", "RS"))
        assertEquals("RUN", RuleEngineSupport.sanitizeIdToken("", "RUN"))
    }

    @Test
    void invalidateRuleSetCacheForgetsOneRuleSetOrAll() {
        // Audit 2026-06-11 #27: ruleSetId is a globally unique PK, so the cache is keyed on it directly (no illusory
        // ec.context.tenantId scoping). A forget of one rule set leaves the others; no ruleSetId forgets them all.
        def ec = new Expando(cache: RuleEngineSupportTestEc.cacheFacade())
        try {
            ["RS_ONE", "RS_TWO"].each { RuleSetKieBases.keep(ec, it, RuleSetKieBases.generationOf(it), [kieBase: it]) }

            RuleEngineSupport.invalidateRuleSetCache(ec, "RS_ONE")
            assertNull(RuleSetKieBases.cached(ec, "RS_ONE"))
            assertSame("RS_TWO", RuleSetKieBases.cached(ec, "RS_TWO").kieBase)

            RuleEngineSupport.invalidateRuleSetCache(ec, null)
            assertNull(RuleSetKieBases.cached(ec, "RS_TWO"))
        } finally {
            RuleEngineSupport.resetForTests()
        }
    }
}
