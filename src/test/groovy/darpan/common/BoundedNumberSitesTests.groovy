package darpan.common

import darpan.conclusion.brain.BrainConclude
import darpan.conclusion.brain.BrainFactAdapter
import darpan.reconciliation.source.KeepLineTranslator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import reconciliation.rule.RuleDiffSupport

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 (OC242, security). The places OC219's BoundedDecimal had not reached: a record's or a rule's number is never
 * expanded (1E999999999 as plain text, or minus 1, is a billion digits) and never aborts its pass (NaN's
 * NumberFormatException, 100E2147483647's ArithmeticException on a strip). The 1E999999999 cases are red by construction,
 * not run red: before OC242 each allocates about 1 GB on a shared test lane. The NaN and 100E2147483647 cases ran red.
 */
@Timeout(10)
class BoundedNumberSitesTests {

    private static final BigDecimal HUGE = new BigDecimal("1E999999999")
    private static final BigDecimal OVERFLOWS = new BigDecimal("100E2147483647")

    @Test
    void aBrainNumberIsBoundedAndKeepsItsScale() {
        assertNull(BrainFactAdapter.number(HUGE))
        assertNull(BrainFactAdapter.number("1E999999999"))
        assertNull(BrainFactAdapter.shopMoney([shopMoney: [amount: OVERFLOWS]]), "a strip that overflows is no amount")
        assertEquals(2, BrainFactAdapter.number("96.90").scale())
        assertEquals(0, new BigDecimal("60").compareTo(BrainFactAdapter.shopMoney([shopMoney: [amount: "60.00"]])))
    }

    @Test
    void aConclusionTemplateWritesAHugeNumberAsItsShortText() {
        assertEquals("1.00E+2147483649", BrainConclude.fill("{a}", [a: OVERFLOWS]))
        assertEquals("1E+999999999 of 60", BrainConclude.fill("{a} of {b}", [a: HUGE, b: new BigDecimal("60.00")]))
    }

    @Test
    void aRuleDiffOnANumberItCannotBoundComparesAsText() {
        assertTrue(RuleDiffSupport.differsByAtLeast(Double.NaN, 1, "0.01"), "NaN is not a number, so it differs")
        assertTrue(RuleDiffSupport.differsByAtLeast(HUGE, "1", "0.01"), "a billion-digit subtraction never runs")
        assertTrue(!RuleDiffSupport.violatesOperator(Double.NaN, 1, ">"), "NaN compares as its text ('NaN' > '1') and throws nothing")
        assertTrue(RuleDiffSupport.differsByAtLeast("1", "2", "1E999999999"), "a tolerance it cannot bound tolerates nothing")
        assertTrue(RuleDiffSupport.differsByAtLeast("1", "2", "abc"))
        assertTrue(!RuleDiffSupport.differsByAtLeast("1.00", "1.005", "0.01"), "a bounded tolerance still tolerates")
        assertTrue(!RuleDiffSupport.differsByAtLeast(HUGE, HUGE, "0.01"), "equal text is equal")
    }

    private static Object keepTest(Object compareValue, String kind, String operator = "ENTCO_IN") {
        List<Map> lines = [[conditionSeqId: "01", parentConditionSeqId: null, sequenceNum: 1, conditionTypeId: "RCT_COMPARE",
                            fieldName: "f", operatorEnumId: operator, compareValue: compareValue]]
        return ((List<Map>) KeepLineTranslator.declared([[sequenceNum: 1, label: "ACME lines", kinds: [f: kind], lines: lines]], [:])[0].tests)[0].test
    }

    @Test
    void aKeepLineNumberIsNeverExpanded() {
        // each test's first assertion is a cheap red, so the run before OC242 stopped before any expansion
        // exactly an IllegalArgumentException: NaN's NumberFormatException is one too, and once let the red run reach 1E999999999
        assertEquals(IllegalArgumentException, assertThrows(IllegalArgumentException) { keepTest(Double.NaN, "FVT_DECIMAL", "ENTCO_EQUALS") }.getClass())
        assertEquals(["1E+999999999"], ((Map) keepTest([HUGE], "FVT_TEXT")).values, "a text field keeps the short text")
        assertThrows(IllegalArgumentException) { keepTest([HUGE], "FVT_DECIMAL") }
        assertThrows(IllegalArgumentException) { keepTest(OVERFLOWS, "FVT_DECIMAL", "ENTCO_EQUALS") }
        assertThrows(IllegalArgumentException) { keepTest(OVERFLOWS, "FVT_INTEGER", "ENTCO_EQUALS") }
        assertEquals(["2.50"], ((Map) keepTest(["2.50"], "FVT_DECIMAL")).values)
    }
}
