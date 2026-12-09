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

    @Test
    void withinHoursIsMeasuredFromTheGivenInstant() {
        long asOf = java.time.Instant.parse("2026-12-01T12:00:00Z").toEpochMilli()
        String hints = '[{"id":"recent","label":"Approved in the last 4 hours","system":"OMS","path":"approvedAt","op":"WITHIN_HOURS","value":"4"}]'
        assertEquals(true, AuditHints.evaluate(hints, [row("OMS", [approvedAt: "2026-12-01T09:00:00Z"])], asOf)[0].passed)
        assertEquals(false, AuditHints.evaluate(hints, [row("OMS", [approvedAt: "2026-12-01T07:00:00Z"])], asOf)[0].passed)
    }
}
