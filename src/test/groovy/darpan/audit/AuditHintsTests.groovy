package darpan.audit

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-349. A statement's hints (AuditStatement.hintsJson) judged on one finding's stored records: yes, no, or unknown
 * (null) when the read never returned the field, never no. Pure: no Moqui.
 */
class AuditHintsTests {

    private static final String MALBON_R11 = '''[
        {"id": "opp", "label": "Has a payment preference", "why": "No OPP, no sync to NetSuite", "system": "OMS",
         "path": "paymentPreferences.paymentMethodTypeId", "op": "NOT_BLANK"},
        {"id": "fulfilled", "label": "Fulfilled in HotWax", "system": "OMS", "path": "items.statusId", "op": "IN",
         "value": ["ITEM_COMPLETED"]},
        {"id": "allDone", "label": "Every line fulfilled", "system": "OMS", "path": "items.statusId", "op": "IN",
         "value": "ITEM_COMPLETED", "match": "all"},
        {"id": "cancelled", "label": "Cancelled in Shopify", "system": "Shopify", "path": "cancelledAt", "op": "NOT_BLANK"}
    ]'''

    /** An AuditFindingRecord row as the finding document reads it: the ROOT system and the stored JSON. */
    private static Map row(String root, Map data) {
        return [systemEnumId: root, recordType: "order", recordId: "M1", recordData: groovy.json.JsonOutput.toJson(data)]
    }

    private static Map byId(List<Map> hints) { hints.collectEntries { [(it.id): it] } }

    @Test
    void eachHintReadsItsOwnSystemsRecordAndAListPassesWhenAnyValueMatches() {
        List<Map> hints = AuditHints.evaluate(MALBON_R11, [
                row("OMS", [paymentPreferences: [[paymentMethodTypeId: "CREDIT_CARD"]],
                            items: [[statusId: "ITEM_COMPLETED"], [statusId: "ITEM_APPROVED"]]]),
                row("SHOPIFY", [cancelledAt: null])])
        assertEquals(["opp", "fulfilled", "allDone", "cancelled"], hints*.id, "the statement's order")
        Map h = byId(hints)
        assertEquals([id: "opp", label: "Has a payment preference", why: "No OPP, no sync to NetSuite", problem: null, passed: true], h.opp)
        assertEquals(true, h.fulfilled.passed, "one completed line is enough")
        assertEquals(false, h.allDone.passed, "match all: one line is not completed")
        assertEquals(false, h.cancelled.passed, "the read returned cancelledAt, blank")
        assertNull(h.fulfilled.why, "why is optional")
    }

    @Test
    void aFieldTheReadNeverReturnedIsUnknownNeverNo() {
        List<Map> hints = AuditHints.evaluate(MALBON_R11, [row("OMS", [statusId: "ORDER_APPROVED"])])
        Map h = byId(hints)
        assertNull(h.opp.passed, "no paymentPreferences in the read: unknown, not ✗")
        assertNull(h.fulfilled.passed, "no items in the read")
        assertNull(h.cancelled.passed, "no Shopify record on the finding")
        hints.each { assertEquals(["id", "label", "why", "problem", "passed"] as Set, it.keySet(), "${it.id}: one shape, passed null when unknown") }
    }

    @Test
    void aListTheReadReturnedEmptyIsJudgedNotUnknown() {
        Map h = byId(AuditHints.evaluate(MALBON_R11, [row("OMS", [paymentPreferences: [], items: []])]))
        assertEquals(false, h.opp.passed, "an order with no payment preference: ✗")
    }

    @Test
    void theSystemIsMatchedByItsReportKeyOrRootIdInAnyCaseAndRecordsOfOneSystemAreReadTogether() {
        String hints = '[{"id":"a","label":"A","system":"netsuite","path":"status","op":"IN","value":["Billed"]},' +
                '{"id":"b","label":"B","system":"NETSUITE","path":"status","op":"IN","value":["Billed"],"match":"all"}]'
        Map h = byId(AuditHints.evaluate(hints, [
                row("NETSUITE", [status: "Pending Billing"]), row("NETSUITE", [status: "Billed"])]))
        assertEquals(true, h.a.passed, "any of the two NetSuite records")
        assertEquals(false, h.b.passed, "all of them")
    }

    @Test
    void noHintsIsAnEmptyListAndABrokenHintSaysWhyInsteadOfFailingTheDocument() {
        assertEquals([], AuditHints.evaluate(null, [row("OMS", [a: 1])]))
        assertEquals([], AuditHints.evaluate("  ", [row("OMS", [a: 1])]))

        List<Map> broken = AuditHints.evaluate('{"not": "a list"}', [])
        assertEquals(1, broken.size())
        assertNull(broken[0].passed)
        assertTrue((broken[0].problem as String).contains("list"), broken[0].problem as String)

        Map h = byId(AuditHints.evaluate('''[
            {"id":"op","label":"Bad op","system":"OMS","path":"a","op":"EXPLODE"},
            {"id":"path","label":"Bad path","system":"OMS","path":"a..b","op":"BLANK"},
            {"id":"none","label":"No path","system":"OMS","op":"BLANK"},
            {"id":"ok","label":"Fine","system":"OMS","path":"a","op":"GT","value":"0"}]''', [row("OMS", [a: 1])]))
        ["op", "path", "none"].each { String id ->
            assertNull(h[id].passed, id)
            assertTrue(h[id].problem as boolean, "${id} says what is wrong")
        }
        assertEquals([id: "ok", label: "Fine", why: null, problem: null, passed: true], h.ok, "one broken hint leaves the others judged")
    }

    // ------------------------------------------------------------------ writing hints (validate)

    private static List<String> errorsOf(Object hints) { (List<String>) AuditHints.validate(hints).errors }

    private static Map hint(Map overrides = [:]) {
        return [id: "opp", label: "Has a payment preference", system: "OMS", path: "paymentPreferences.paymentMethodTypeId",
                op: "NOT_BLANK"] + overrides
    }

    @Test
    void validHintsAreStoredTrimmedWithTheSystemsReportKeyAndAListOrItsJsonBothRead() {
        List given = [hint(id: " opp ", label: " Has a payment preference ", system: "oms", why: "No OPP, no sync"),
                      [id: "fulfilled", label: "Fulfilled in HotWax", system: "OMS", path: "items.statusId", op: "IN",
                       value: ["ITEM_COMPLETED", " ITEM_APPROVED "], match: "ALL"],
                      [id: "billed", label: "Billed in NetSuite", system: "NETSUITE", path: "status", op: "IN", value: "Billed"]]
        Map out = AuditHints.validate(given)
        assertEquals([], out.errors)
        assertEquals([[id: "opp", label: "Has a payment preference", why: "No OPP, no sync", system: "OMS",
                       path: "paymentPreferences.paymentMethodTypeId", op: "NOT_BLANK"],
                      [id: "fulfilled", label: "Fulfilled in HotWax", system: "OMS", path: "items.statusId", op: "IN",
                       value: ["ITEM_COMPLETED", "ITEM_APPROVED"], match: "all"],
                      [id: "billed", label: "Billed in NetSuite", system: "NetSuite", path: "status", op: "IN", value: ["Billed"]]],
                out.hints)
        assertEquals(out.hints, new groovy.json.JsonSlurper().parseText(out.hintsJson as String), "hintsJson is the stored form")
        assertEquals(out.hints, AuditHints.validate(groovy.json.JsonOutput.toJson(given)).hints, "the JSON text reads the same")
        assertEquals(out.hints, AuditHints.validate(out.hintsJson).hints, "the stored form validates to itself")
    }

    @Test
    void anEmptyValueClearsTheHints() {
        [null, "", "  ", "[]", []].each { Object empty ->
            assertEquals([hints: null, hintsJson: null, errors: []], AuditHints.validate(empty), "${empty}")
        }
    }

    @Test
    void theHintsMustBeAJsonListOfObjects() {
        assertTrue(errorsOf('{"id": "opp"}')[0].contains("a list"), errorsOf('{"id": "opp"}')[0])
        assertTrue(errorsOf("[not json")[0].contains("JSON"), errorsOf("[not json")[0])
        assertEquals(["Hint 2 is not an object."], errorsOf([hint(), "opp"]))
        assertTrue(errorsOf(42)[0].contains("a list"), "a number is not a list")
    }

    @Test
    void everyHintNeedsAnIdALabelAPathAnOpAndASystemAndTheErrorNamesIt() {
        assertEquals(["Hint 1 needs an id."], errorsOf([hint(id: " ")]))
        assertEquals(['Hint "opp" needs a label.'], errorsOf([hint(label: null)]))
        assertEquals(['Hint "opp" needs a path.'], errorsOf([hint(path: "")]))
        assertEquals(['Hint "opp" needs an op.'], errorsOf([hint(op: null)]))
        assertEquals(['Hint "opp" needs a system: OMS, NetSuite or Shopify.'], errorsOf([hint(system: null)]))
        assertEquals(["Hint 2 needs an id.", 'Hint "b" needs a path.'], errorsOf([hint(), hint(id: null), hint(id: "b", path: null)]),
                "every bad entry is named, the good one is not")
    }

    @Test
    void theOpIsAConclusionOperatorAndTheSystemOneDarpanReads() {
        String op = errorsOf([hint(op: "EXPLODE")])[0]
        assertTrue(op.startsWith('Hint "opp": op EXPLODE is not one of '), op)
        assertTrue(op.contains("NOT_BLANK"), "the message lists the operators: ${op}")
        assertEquals([], errorsOf([hint(op: "not_blank")]), "an op in any case")
        assertEquals(['Hint "opp": system Magento is not OMS, NetSuite or Shopify.'], errorsOf([hint(system: "Magento")]))
    }

    @Test
    void thePathIsAFieldExpressionAndTheValueFitsTheOp() {
        assertEquals(['Hint "opp": path a..b is not a field expression Darpan reads.'], errorsOf([hint(path: "a..b")]))
        assertEquals(['Hint "opp": IN needs at least one value.'], errorsOf([hint(op: "IN")]))
        assertEquals(['Hint "opp": IN needs at least one value.'], errorsOf([hint(op: "IN", value: [" "])]))
        assertEquals(['Hint "opp": GT needs one number as its value.'], errorsOf([hint(op: "GT", value: "lots")]))
        assertEquals(['Hint "opp": WITHIN_HOURS needs one number as its value.'], errorsOf([hint(op: "WITHIN_HOURS", value: ["4", "8"])]))
        assertEquals([], errorsOf([hint(op: "GT", value: 5)]), "a number")
        assertEquals(['Hint "opp": NOT_BLANK takes no value.'], errorsOf([hint(value: "x")]))
        assertEquals(['Hint "opp": a value is text or a number, not [a:1].'], errorsOf([hint(op: "IN", value: [[a: 1]])]))
    }

    @Test
    void idsAreUniqueMatchIsAnyOrAllAndAnUnknownFieldIsRefused() {
        assertEquals(['Hint 2: id "opp" is already used by hint 1.'], errorsOf([hint(), hint(label: "Again")]))
        assertEquals(['Hint "opp": match must be any or all, not most.'], errorsOf([hint(match: "most")]))
        assertEquals([], errorsOf([hint(match: "Any")]))
        assertEquals(['Hint "opp" has a field Darpan does not read: values (it reads id, label, why, system, path, op, value, match).'],
                errorsOf([hint(values: ["x"])]))
    }

    @Test
    void theHintsAreCappedInCountAndSize() {
        List twentyOne = (1..21).collect { int n -> hint(id: "h${n}".toString()) }
        assertEquals(["A statement takes at most 20 hints; this has 21."], errorsOf(twentyOne))
        assertEquals([], errorsOf(twentyOne.take(20)))
        String longWhy = "x" * 9000
        assertEquals(["The hints are 9,138 characters stored; at most 8,000 fit."], errorsOf([hint(why: longWhy)]))
    }

    @Test
    void withinHoursIsMeasuredFromTheGivenInstant() {
        long asOf = java.time.Instant.parse("2026-12-01T12:00:00Z").toEpochMilli()
        String hints = '[{"id":"recent","label":"Approved in the last 4 hours","system":"OMS","path":"approvedAt","op":"WITHIN_HOURS","value":"4"}]'
        assertEquals(true, AuditHints.evaluate(hints, [row("OMS", [approvedAt: "2026-12-01T09:00:00Z"])], asOf)[0].passed)
        assertEquals(false, AuditHints.evaluate(hints, [row("OMS", [approvedAt: "2026-12-01T07:00:00Z"])], asOf)[0].passed)
    }
}
