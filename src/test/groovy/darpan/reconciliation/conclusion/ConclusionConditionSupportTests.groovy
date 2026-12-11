package darpan.reconciliation.conclusion

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-063. One condition against one subject. Everything except quantifier and dotted paths is the
 * DAR-UI-044 evaluator's check() verbatim; those two default to its behaviour.
 */
class ConclusionConditionSupportTests {

    static Map cond(Map m) {
        return [presence: "ANY", keyScope: "FULL", quantifier: "ALL", fieldExpression: null, operator: null,
                conditionValues: [], checkLabel: "c"] + m
    }

    @Test
    void presenceOnlyReportsThePresenceItSaw() {
        Map r = ConclusionConditionSupport.check(cond(presence: "EXCLUDED"), [presence: "EXCLUDED", record: [:]])
        assertTrue(r.passed)
        assertEquals("excluded", r.value)
    }

    @Test
    void unknownSatisfiesNoPresenceCondition() {
        assertFalse(ConclusionConditionSupport.check(cond(presence: "ABSENT"), [presence: "UNKNOWN"]).passed)
    }

    @Test
    void allIsTheDefaultAndMeansEveryRecord() {
        Map side = [presence: "KEPT", record: [q: "0"], records: [[q: "0"], [q: "2"]]]
        assertFalse(ConclusionConditionSupport.check(cond(fieldExpression: "q", operator: "GT_ZERO"), side).passed)
        Map noQuantifier = cond(fieldExpression: "q", operator: "GT_ZERO")
        noQuantifier.remove("quantifier")
        assertFalse(ConclusionConditionSupport.check(noQuantifier, side).passed)
    }

    /** Aditi 2026-10-23: an open credit memo is R4's only with more than $5 unapplied. */
    @Test
    void gtHoldsAboveItsNumberAndReportsTheAmountRead() {
        Map over = ConclusionConditionSupport.check(cond(fieldExpression: "unapplied", operator: "GT", conditionValues: ["5"]),
                [presence: "KEPT", record: [unapplied: "6.19"]])
        assertTrue(over.passed)
        assertEquals("6.19", over.value)
        ["5", "5.00", "1.61", "0", "", null, "n/a"].each { String v ->
            assertFalse(ConclusionConditionSupport.check(cond(fieldExpression: "unapplied", operator: "GT", conditionValues: ["5"]),
                    [presence: "KEPT", record: [unapplied: v]]).passed, "${v} is not more than 5")
        }
    }

    /** DAR-BE-327, Aditi 2026-11-20: a gorjana return dated before go-live (2024-10-08 00:00 PDT) never reaches NetSuite. */
    @Test
    void ltHoldsBelowItsNumberSoADateBeforeGoLiveMatches() {
        Map c = cond(fieldExpression: "returnDate", operator: "LT", conditionValues: ["1728370800000"])
        Map before = ConclusionConditionSupport.check(c, [presence: "KEPT", record: [returnDate: 1668844800000L]]) // 2022-11-19
        assertTrue(before.passed)
        assertEquals("1668844800000", before.value)
        [1728370800000L, 1795103893708L, "", null, "n/a"].each { Object v ->
            assertFalse(ConclusionConditionSupport.check(c, [presence: "KEPT", record: [returnDate: v]]).passed, "${v} is not before go-live")
        }
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "unapplied", operator: "LT", conditionValues: ["5"]),
                [presence: "KEPT", record: [unapplied: "-1.5"]]).passed, "plain numbers too")
    }

    /** Aditi 2026-10-24: "it takes a fulfilled item 24 hrs to be billed... outside that timeline it is an issue". */
    @Test
    void withinHoursHoldsForATimeInsideTheLastHoursOnly() {
        Closure at = { long hoursAgo -> java.time.Instant.now().minusSeconds(hoursAgo * 3600L).toString() }
        Map c = cond(fieldExpression: "completedAt", operator: "WITHIN_HOURS", conditionValues: ["24"])
        assertTrue(ConclusionConditionSupport.check(c, [presence: "KEPT", record: [completedAt: at(3)]]).passed)
        assertTrue(ConclusionConditionSupport.check(c, [presence: "KEPT", record: [completedAt: System.currentTimeMillis() - 3_600_000L]]).passed, "epoch millis")
        [at(25), at(72), "", null, "not a time"].each { Object v ->
            assertFalse(ConclusionConditionSupport.check(c, [presence: "KEPT", record: [completedAt: v]]).passed, "${v} is not within 24 hours")
        }
    }

    // DAR-OPS-029 S03a (lens E3, handoff from S04): WITHIN_HOURS measures back from the instant it is given, not the clock,
    // so a replay of 2026-11-01's run concludes as that run did.
    @Test
    void withinHoursMeasuresBackFromTheInstantItIsGiven() {
        long runAt = java.time.Instant.parse("2026-11-01T00:00:00Z").toEpochMilli()
        Map c = cond(fieldExpression: "completedAt", operator: "WITHIN_HOURS", conditionValues: ["24"])
        Map side = [presence: "KEPT", record: [completedAt: "2026-10-31T12:00:00Z"]]
        assertTrue(ConclusionConditionSupport.check(c, side, runAt).passed, "12 hours before the run")
        assertFalse(ConclusionConditionSupport.check(c, side, runAt + 2 * 86_400_000L).passed, "60 hours before a later run")
        assertFalse(ConclusionConditionSupport.check(c, side).passed, "the clock today: weeks later, so not within 24 hours")
    }

    @Test
    void anyHoldsWhenOneRecordDoes() {
        Map side = [presence: "KEPT", record: [q: "0"], records: [[q: "0"], [q: "2"]]]
        Map r = ConclusionConditionSupport.check(cond(fieldExpression: "q", operator: "GT_ZERO", quantifier: "ANY"), side)
        assertTrue(r.passed)
        assertEquals("0, 2", r.value)
    }

    @Test
    void aDottedPathFansOutAcrossLists() {
        Map record = [prefs: [[method: "CARD"], [method: null]]]
        assertEquals(["CARD", null], ConclusionConditionSupport.valuesAt(record, "prefs.method"))
        Map side = [presence: "KEPT", record: record]
        assertFalse(ConclusionConditionSupport.check(cond(fieldExpression: "prefs.method", operator: "NOT_BLANK"), side).passed)
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "prefs.method", operator: "NOT_BLANK", quantifier: "ANY"), side).passed)
    }

    @Test
    void aPathThatYieldsNothingReadsAsOneBlank() {
        assertEquals([null], ConclusionConditionSupport.valuesAt([prefs: []], "prefs.method"))
        assertEquals([null], ConclusionConditionSupport.valuesAt([other: 1], "prefs.method"))
        Map r = ConclusionConditionSupport.check(cond(fieldExpression: "prefs.method", operator: "BLANK"),
                [presence: "KEPT", record: [prefs: []]])
        assertTrue(r.passed)
        assertNull(r.value)
    }

    @Test
    void aNestedMapIsWalked() {
        assertEquals(["N1"], ConclusionConditionSupport.valuesAt([ident: [NS_ID: "N1"]], "ident.NS_ID"))
    }

    /**
     * DAR-BE-475. An undotted list field (NetSuite's LINE_LINKED fulfillments) reads as its items, as a dotted leaf does,
     * and an empty one as one blank value: never its toString, "[]" or "[IF1, IF2]".
     */
    @Test
    void aFlatListReadsAsItsItemsAndAnEmptyOneAsBlank() {
        assertEquals(["IF1", "IF2"], ConclusionConditionSupport.valuesAt([fulfillments: ["IF1", "IF2"]], "fulfillments"))
        assertEquals([null], ConclusionConditionSupport.valuesAt([fulfillments: []], "fulfillments"))
        assertEquals(["N1"], ConclusionConditionSupport.valuesAt([tranId: "N1"], "tranId"), "a plain value is read as before")
    }

    @Test
    void blankAndNotBlankTestAListField() {
        Map none = [presence: "PRESENT", record: [fulfillments: []]]
        Map two = [presence: "PRESENT", record: [fulfillments: ["IF1", "IF2"]]]
        Map hasOne = cond(fieldExpression: "fulfillments", operator: "NOT_BLANK")
        Map hasNone = cond(fieldExpression: "fulfillments", operator: "BLANK")

        assertFalse(ConclusionConditionSupport.check(hasOne, none).passed as boolean)
        assertTrue(ConclusionConditionSupport.check(hasNone, none).passed as boolean)
        assertNull(ConclusionConditionSupport.check(hasNone, none).value, "an empty list shows no value, never []")
        assertTrue(ConclusionConditionSupport.check(hasOne, two).passed as boolean)
        assertEquals("IF1, IF2", ConclusionConditionSupport.check(hasOne, two).value)
        assertFalse(ConclusionConditionSupport.check(hasNone, two).passed as boolean)
        // Prod's live trees read fulfillments NOT_IN "-" (Malbon RS_100516, Rails RS_100411): NOT_IN holds on a blank, so
        // their answers do not change; only the value shown does.
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "fulfillments", operator: "NOT_IN",
                conditionValues: ["-"]), none).passed as boolean)
    }

    /**
     * DAR-BE-345 (Aditi 2026-11-24, option A): a HotWax exchange order's lines carry no flag, only its name (EXC-#1032413-1),
     * so R4 tells them apart by prefix. Case is ignored as IN ignores it; a blank starts with nothing, so NOT_ holds on it.
     */
    @Test
    void startsWithAnyMatchesAListedPrefixAndItsOppositeHoldsOnABlank() {
        Map exc = cond(fieldExpression: "omsOrderName", operator: "STARTS_WITH_ANY", conditionValues: ["EXC-", "REPL-"])
        Map notExc = cond(fieldExpression: "omsOrderName", operator: "NOT_STARTS_WITH_ANY", conditionValues: ["EXC-", "REPL-"])
        Map read = ConclusionConditionSupport.check(exc, [presence: "KEPT", record: [omsOrderName: "EXC-#1032413-1"]])
        assertTrue(read.passed)
        assertEquals("EXC-#1032413-1", read.value)
        assertTrue(ConclusionConditionSupport.check(exc, [presence: "KEPT", record: [omsOrderName: "repl-#707865-1"]]).passed, "case is ignored")
        ["#1041642", "#12947OUT", "XEXC-#1", "", null].each { Object v ->
            Map side = [presence: "KEPT", record: [omsOrderName: v]]
            assertFalse(ConclusionConditionSupport.check(exc, side).passed, "${v} is not an exchange")
            assertTrue(ConclusionConditionSupport.check(notExc, side).passed, "${v} does not start with a listed prefix")
        }
        assertFalse(ConclusionConditionSupport.check(notExc, [presence: "KEPT", record: [omsOrderName: "EXC-#1035299-1"]]).passed)
    }

    @Test
    void operatorsAreUnchanged() {
        Map side = [presence: "KEPT", record: [s: "f", e: "", n: "x"]]
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "s", operator: "IN", conditionValues: ["F"]), side).passed)
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "s", operator: "NOT_IN", conditionValues: ["G"]), side).passed)
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "e", operator: "BLANK"), side).passed)
        assertTrue(ConclusionConditionSupport.check(cond(fieldExpression: "n", operator: "NOT_BLANK"), side).passed)
        assertFalse(ConclusionConditionSupport.check(cond(fieldExpression: "n", operator: "GT_ZERO"), side).passed)
    }

    /**
     * DAR-BE-454 (Aditi 2026-12-04: the line-level digital cause). A segment's [field OP value] keeps only the list elements
     * it matches, so one condition reads "every OPEN line requires no shipping": a shipped physical line plus an unshipped
     * gift card is the cause; an open physical line is not; no open line reads as one blank (not the cause).
     */
    @Test
    void aFilteredSegmentReadsOnlyTheLinesItMatches() {
        Map c = cond(fieldExpression: "lineItems[unfulfilledQuantity>0].requiresShipping", operator: "IN", conditionValues: ["FALSE"])
        Map shipped = [unfulfilledQuantity: 0, requiresShipping: true]
        Map openCard = [unfulfilledQuantity: 1, requiresShipping: false]
        Map openShirt = [unfulfilledQuantity: 2, requiresShipping: true]
        Closure side = { List lines -> [presence: "KEPT", record: [lineItems: lines]] }

        Map r = ConclusionConditionSupport.check(c, side([shipped, openCard]))
        assertTrue(r.passed)
        assertEquals("false", r.value, "the shipped line is not read")
        assertFalse(ConclusionConditionSupport.check(c, side([shipped, openCard, openShirt])).passed)
        assertFalse(ConclusionConditionSupport.check(c, side([shipped])).passed, "no open line: one blank, never the cause")

        assertEquals(["EGC-25", "WARRANTY"], ConclusionConditionSupport.valuesAt(
                [orderItems: [[sku: "EGC-25", productTypeId: "digital_good"], [sku: "TEE", productTypeId: "FINISHED_GOOD"],
                              [sku: "WARRANTY", productTypeId: "DIGITAL_GOOD"]]], "orderItems[productTypeId=DIGITAL_GOOD].sku"),
                "= ignores case")
        assertEquals(["TEE", null], ConclusionConditionSupport.valuesAt(
                [orderItems: [[sku: "EGC-25", productTypeId: "DIGITAL_GOOD"], [sku: "TEE", productTypeId: "FINISHED_GOOD"],
                              [sku: null]]], "orderItems[productTypeId!=DIGITAL_GOOD|SERVICE].sku"),
                "!= keeps an element without the field, and | lists alternatives")
        assertEquals([null], ConclusionConditionSupport.valuesAt([lineItems: [[q: "x"]]], "lineItems[q>1].sku"), "a non-number is not more")
    }

    @Test
    void aPathParsesOnlyWhenEverySegmentAndFilterDoes() {
        assertEquals([[name: "lineItems", filter: [field: "unfulfilledQuantity", op: ">", values: ["0"]]], [name: "requiresShipping", filter: null]],
                ConclusionConditionSupport.pathSegments("lineItems[unfulfilledQuantity>0].requiresShipping"))
        assertEquals([[name: "isCompleted", filter: null]], ConclusionConditionSupport.pathSegments("isCompleted"))
        ["", "lineItems[]", "lineItems[q>x].a", "lineItems[q>=1].a", "lineItems[q=1]x.a", "a..b", "1a", "a.b.c.d.e.f",
         "lineItems[q=1][r=2].a", "lineItems[a.b=1].c"].each { String bad ->
            assertNull(ConclusionConditionSupport.pathSegments(bad), bad)
        }
    }

    // DAR-BE-349. A hint is unknown, never failed, when the read never returned its field: valuesAt reads both as [null],
    // so pathPresent tells them apart.
    @Test
    void aPathIsPresentWhenTheReadReturnedItsFieldsEvenWithNothingInThem() {
        Map order = [statusId: "ORDER_APPROVED", paymentPreferences: [[paymentMethodTypeId: "CREDIT_CARD"], [statusId: "X"]],
                     shipGroups: [], note: null]
        assertTrue(ConclusionConditionSupport.pathPresent(order, "statusId"), "a scalar field")
        assertTrue(ConclusionConditionSupport.pathPresent(order, "note"), "a field the read returned as null is present (blank)")
        assertTrue(ConclusionConditionSupport.pathPresent(order, "paymentPreferences.paymentMethodTypeId"),
                "one element of the list has it")
        assertTrue(ConclusionConditionSupport.pathPresent(order, "shipGroups.facilityId"), "an empty list: present, nothing in it")
        assertTrue(ConclusionConditionSupport.pathPresent(order, "paymentPreferences[statusId=Y].paymentMethodTypeId"),
                "a filter that keeps nothing: present, nothing in it")
    }

    @Test
    void aPathIsMissingWhenTheReadNeverReturnedAFieldOnIt() {
        Map order = [statusId: "ORDER_APPROVED", paymentPreferences: [[statusId: "X"]]]
        assertFalse(ConclusionConditionSupport.pathPresent(order, "orderTypeId"), "a top-level field the read left out")
        assertFalse(ConclusionConditionSupport.pathPresent(order, "items.productId"), "a list the read left out")
        assertFalse(ConclusionConditionSupport.pathPresent(order, "paymentPreferences.paymentMethodTypeId"),
                "no element of the list has the field")
        assertFalse(ConclusionConditionSupport.pathPresent(null, "statusId"), "no record at all")
        assertEquals([null], ConclusionConditionSupport.valuesAt(order, "orderTypeId"), "valuesAt reads it as blank, unchanged")
    }

    // DAR-BE-349. OPERATORS is what a hint may name: every one is judged, nothing else is.
    @Test
    void everyListedOperatorIsJudgedAndAnUnlistedOneIsRefused() {
        ConclusionConditionSupport.OPERATORS.each { String op ->
            ConclusionConditionSupport.check(cond(fieldExpression: "a", operator: op, conditionValues: ["1"]), [record: [a: "1"]], 0L)
        }
        try {
            ConclusionConditionSupport.check(cond(fieldExpression: "a", operator: "EXPLODE"), [record: [a: "1"]])
            assert false: "an operator not listed is refused"
        } catch (IllegalArgumentException expected) {
            assertFalse(ConclusionConditionSupport.OPERATORS.contains("EXPLODE"))
        }
    }

    @Test
    void pathPresentRefusesAPathValuesAtCannotRead() {
        try {
            ConclusionConditionSupport.pathPresent([a: 1], "a..b")
            assert false: "an unreadable path is refused"
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.message.contains("a..b"))
        }
    }
}
