package darpan.agent

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-BE-161. A finding's knowledge hints through the search seam, no Moqui: the words come from the finding's check,
 * statement, rule and conclusion; at most three hints, key and title only; a failing search gives none and never throws.
 */
class AgentKnowledgeHintsTests {

    private static final Map FINDING = [schema: "darpan.audit.finding/v1", finding: [id: "F-1",
            check: [id: "invoices-without-etail-id", label: "Invoices with no Etail id"], statement: [id: "R2", text: "Every invoice carries the Etail id."],
            evidence: [rule: "R2_ETAIL"], diagnosis: [conclusion: [code: "AGR_C1", label: "Backordered"]]]]

    @Test
    void "the words are the check id and label, the statement code, the rule and the conclusion code"() {
        assertEquals("invoices-without-etail-id Invoices with no Etail id R2 R2_ETAIL AGR_C1", AgentReadSupport.hintWords(FINDING))
        assertEquals("Invoices with no Etail id", AgentReadSupport.hintWords([check: [label: "Invoices with no Etail id"], evidence: [rule: ""]]),
                "an unwrapped finding works too and blanks are dropped")
    }

    @Test
    void "a finding with nothing to search for never calls the search"() {
        boolean called = false
        Closure<Map> search = { String w -> called = true; [hits: []] }
        assertEquals([], AgentReadSupport.knowledgeHints([id: "F-2", check: [:]], search))
        assertEquals([], AgentReadSupport.knowledgeHints(null, search))
        assertFalse(called)
    }

    @Test
    void "hints are at most three, key and title only"() {
        String asked = null
        List<Map> hits = (1..5).collect { int n -> [key: "k${n}".toString(), title: "T${n}".toString(), snippet: "body ${n}", score: 1f, audience: "agent"] as Map }
        List<Map> out = AgentReadSupport.knowledgeHints(FINDING) { String w -> asked = w; [hits: hits] }
        assertEquals([[key: "k1", title: "T1"], [key: "k2", title: "T2"], [key: "k3", title: "T3"]], out)
        assertEquals(AgentReadSupport.hintWords(FINDING), asked)
    }

    @Test
    void "a knowledge failure gives no hints and never fails the finding read"() {
        List<Map> out = AgentReadSupport.knowledgeHints(FINDING) { String w -> throw new IllegalStateException("index closed") }
        assertEquals([], out)
        assertEquals([], AgentReadSupport.knowledgeHints(FINDING) { String w -> null }, "a null answer is no hints")
    }
}
