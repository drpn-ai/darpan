package darpan.reconciliation.automation

import darpan.audit.AuditRecheckSupport
import darpan.config.DarpanSettings
import darpan.dataset.KeptCopySupport
import darpan.ops.ErrorChatSupport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Path

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-427. A cause that carries holds its rows' keys for the automation's next run (Aditi 2026-12-09): the held rows
 * show as expected, their keys go beside the result, and the next run reads them again by key on both sides, live and
 * outside its window, and judges them with that day's facts. A key leaves only when a complete run examined it and did
 * not hold it again; one held three runs in a row is a line to Darpan's alerts room.
 */
class HeldKeyCarryTests {

    @TempDir
    Path tmp

    @AfterEach
    void resetSeams() {
        ErrorChatSupport.resetForTests()
        DarpanSettings.resetForTests()
    }

    private File extract(String name, List<Map> records) {
        File f = tmp.resolve(name).toFile()
        f.text = JsonOutput.toJson([records: records])
        return f
    }

    private static Map held(String key, String code = "CONC_FULFILLED_LAST_HOUR", int times = 1) {
        return [key: key, code: code, times: times]
    }

    @Test
    void aHeldKeyIsReadAgainByKeyOnBothSidesAndJudgedOnTheNextRun() {
        // run 1: Shopify fulfilled #1001 at 06:57, HotWax had not completed it at the 07:00 read; the cause held it
        File run1Result = extract("run1-result.json", [])
        HeldKeyCarry.write(HeldKeyCarry.sidecarFor(run1Result),
                (List<Map>) HeldKeyCarry.next([], [[key: "1001", code: "CONC_FULFILLED_LAST_HOUR"]], [] as Set<String>, false).held)

        // run 2: the next day's window holds neither side's #1001; the held key is asked of each side by key
        List<String> keys = HeldKeyCarry.read(HeldKeyCarry.sidecarFor(run1Result))*.key as List<String>
        assertEquals(["1001"], keys)
        File shopify = extract("shopify.json", [[id: "2001"]])
        File hotwax = extract("hotwax.json", [[orderId: "2001"]])
        List<Map> plan = [[side: [result: [:]], fileSide: "FILE_1", keyField: "id", file: shopify],
                          [side: [result: [:]], fileSide: "FILE_2", keyField: "orderId", file: hotwax]]
        Map<String, List<String>> asked = [:]
        Map outcome = AuditRecheckSupport.readAndAppend(plan, keys) { Map side, List<String> ks ->
            String fileSide = plan.find { it.side.is(side) }.fileSide as String
            asked.put(fileSide, ks)
            fileSide == "FILE_1" ? extract("s-bykey.json", [[id: "1001", isFulfilled: "Y"]]) :
                    extract("h-bykey.json", [[orderId: "1001", isCompleted: "Y"]])
        }
        assertNull(outcome.failure)
        assertEquals([FILE_1: ["1001"], FILE_2: ["1001"]], asked, "each side is asked for the held key")

        // both sides now hold it, so the compare judged it: it agrees, nothing holds it, and it leaves the carry
        Set<String> examined = HeldKeyCarry.examined([[file: shopify, keyField: "id"], [file: hotwax, keyField: "orderId"]], keys)
        assertEquals(["1001"] as Set, examined)
        Map next = HeldKeyCarry.next(HeldKeyCarry.read(HeldKeyCarry.sidecarFor(run1Result)), [], examined, false)
        assertEquals([], next.held)
        assertEquals([], next.alerts)
    }

    @Test
    void aHeldKeyIsReadWithoutTheRunsWindow() {
        // the next day's window may not reach the held order; read within it, the key would never be found and never judged
        Map params = HeldKeyCarry.byKeyParams([windowStartDate: "2026-11-30", automationExecutionId: "E2"], ["1001"], "runtime://x")
        assertEquals(["1001"], params.lookupKeys)
        assertFalse(params.lookupWithinWindow as boolean)
        assertEquals("runtime://x", params.sideOutputLocation)
    }

    @Test
    void aKeyHeldThreeRunsInARowPostsOneLineToTheAlertsRoomOnly() {
        List<Map> carry = []
        List<List<Map>> alertsByRun = []
        3.times {
            Map next = HeldKeyCarry.next(carry, [[key: "1001", code: "CONC_FULFILLED_LAST_HOUR"], [key: "1002", code: "CONC_PLACED_LAST_DAY"]],
                    ["1001", "1002"] as Set<String>, false)
            carry = (List<Map>) next.held
            alertsByRun << (List<Map>) next.alerts
        }
        assertEquals([[], []], alertsByRun.take(2), "nothing is said before the third run")
        assertEquals(["1001", "1002"], alertsByRun[2]*.key)
        assertEquals([3, 3], carry*.times, "still carried: an alert never drops a key unjudged")

        List<Map> posted = []
        DarpanSettings.rowLoader = { -> [("errors.chat.webhookUrl".toString()): [settingValue: "https://alerts.example/hook"]] }
        ErrorChatSupport.postHook = { String url, Map payload -> posted << [url: url, text: payload.text]; [ok: true] }
        assertTrue(HeldKeyCarry.alert(null, "MEPHISTO", "100001", alertsByRun[2]))
        assertEquals(1, posted.size(), "one line for the run, every key in it")
        assertEquals("https://alerts.example/hook", posted[0].url)
        String text = posted[0].text as String
        assertTrue(text.contains("MEPHISTO") && text.contains("100001") && text.contains("1001") && text.contains("1002") &&
                text.contains("3 runs in a row"), text)

        // a fourth run holding them again says nothing more
        assertEquals([], HeldKeyCarry.next(carry, [[key: "1001", code: "C"]], ["1001"] as Set<String>, false).alerts)
    }

    @Test
    void nothingToSayPostsNothing() {
        List<Map> posted = []
        DarpanSettings.rowLoader = { -> [("errors.chat.webhookUrl".toString()): [settingValue: "https://alerts.example/hook"]] }
        ErrorChatSupport.postHook = { String url, Map payload -> posted << payload; [ok: true] }
        assertFalse(HeldKeyCarry.alert(null, "MEPHISTO", "100001", []))
        assertEquals([], posted)
    }

    @Test
    void aPartialRunKeepsTheCarry() {
        // the held keys' read by key failed: nothing this run says can drop them, and their count of runs does not move
        List<Map> prior = [held("1001", "CONC_FULFILLED_LAST_HOUR", 2), held("1003")]
        Map next = HeldKeyCarry.next(prior, [[key: "1002", code: "CONC_FULFILLED_LAST_HOUR"]], ["1001", "1003"] as Set<String>, true)
        assertEquals([held("1001", "CONC_FULFILLED_LAST_HOUR", 2), held("1003"), held("1002")], next.held)
        assertEquals([], next.alerts)
    }

    @Test
    void aHeldKeyNoSideHoldsAnyMoreIsStillCarriedNeverDroppedUnjudged() {
        // read by key on both sides and found on neither: the compare never looked at it, so it is not examined
        File shopify = extract("s.json", [[id: "2001"]])
        File hotwax = extract("h.json", [[orderId: "2001"]])
        Set<String> examined = HeldKeyCarry.examined([[file: shopify, keyField: "id"], [file: hotwax, keyField: "orderId"]], ["1001"])
        assertEquals([] as Set, examined)
        assertEquals([held("1001")], HeldKeyCarry.next([held("1001")], [], examined, false).held)
        // a side whose key cannot be read examines nothing
        assertEquals([] as Set, HeldKeyCarry.examined([[file: shopify, keyField: null]], ["2001"]))
    }

    @Test
    void aKeptCopyRunStillReadsTheHeldKeyLive() {
        // the run's window is served from the kept copy; the held key's read is by key, which the copy never answers
        // as AutomationExtractStep sends the held read on: its by-key parameters, the key field, the side's own output
        Map sent = HeldKeyCarry.byKeyParams([sourceConfigId: "SHOP_1"], ["1001"], "runtime://x").subMap(["sourceConfigId", "lookupKeys"]) +
                [lookupKeyField: "id", outputLocation: "runtime://x", fileName: "held.json"]
        Map side = KeptCopySupport.side([:], sent,
                [tenantId: "MEPHISTO", windowStart: new java.sql.Timestamp(0L), windowEnd: new java.sql.Timestamp(86_400_000L)])
        assertTrue(side.byKeys as boolean)
        Map served = KeptCopySupport.sliceIfServed(null, side)
        assertFalse(served.served as boolean)
        assertEquals(KeptCopySupport.BY_KEYS, served.reason)
    }

    @Test
    void aRunWithNothingHeldReadsNothingExtra() {
        // a plain automation (no audit check), nothing held: no side is asked anything
        List<String> calls = []
        Map recheck = AuditRecheckSupport.appendOpenFindings(null, [automationId: "100001"], [], [:],
                [[source: [fileSide: "FILE_1"], result: [fileLocation: "x"]], [source: [fileSide: "FILE_2"], result: [fileLocation: "y"]]],
                { def source, List<String> keys -> calls << "window"; null }, { -> calls << "start" }, null,
                [], { def source, List<String> keys -> calls << "held"; null })
        assertNull(recheck)
        assertEquals([], calls)
        // and a carry with nothing held and nothing before writes an empty sidecar: the next run asks for nothing either
        File result = extract("quiet-result.json", [])
        HeldKeyCarry.write(HeldKeyCarry.sidecarFor(result), (List<Map>) HeldKeyCarry.next(null, [], [] as Set<String>, false).held)
        assertEquals([], HeldKeyCarry.read(HeldKeyCarry.sidecarFor(result)))
    }

    @Test
    void theSidecarSitsBesideTheResultAndARunWithoutOneSaysSo() {
        File result = extract("run-result.json", [])
        assertEquals(new File(result.parentFile, "run-result.json.held.json"), HeldKeyCarry.sidecarFor(result))
        assertNull(HeldKeyCarry.read(HeldKeyCarry.sidecarFor(result)), "no sidecar: a run that kept no carry (a verify, an older build)")
        HeldKeyCarry.write(HeldKeyCarry.sidecarFor(result), [held("1001")])
        assertEquals([held: [held("1001")]], new JsonSlurper().parse(HeldKeyCarry.sidecarFor(result)))
    }
}
