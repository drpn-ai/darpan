package darpan.pulse

import darpan.peak.PeakWindow
import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-328 plan 3, Task 4: the pulse engine's pure parts (classify, due, window, effective values). */
class SyncPulseSupportTests {

    private static final Instant NOW = Instant.parse("2026-11-21T10:00:00Z")

    private static Map rec(String key, int minutesOld) {
        return [key: key, orderName: key, createdAt: NOW.minus(Duration.ofMinutes(minutesOld)), otherKey: key]
    }

    @Test
    void aNewPulseDayStartsAfterAWholeTenantDayWithNoPulse() {
        java.time.ZoneId ny = java.time.ZoneId.of("America/New_York")
        Instant blackFriday = Instant.parse("2026-11-28T04:30:00Z")      // Nov 27, 23:30 in New York
        assertTrue(SyncPulseSupport.startsNewPulseDay(blackFriday, Instant.parse("2026-11-30T05:05:00Z"), ny), "Nov 27 -> Nov 30")
        assertFalse(SyncPulseSupport.startsNewPulseDay(blackFriday, Instant.parse("2026-11-28T05:30:00Z"), ny),
                "Nov 27 -> Nov 28 00:30: back-to-back dates are one stretch")
        assertTrue(SyncPulseSupport.startsNewPulseDay(blackFriday, Instant.parse("2026-11-29T05:05:00Z"), ny),
                "Nov 27 -> Nov 29 00:05 in New York, though under 25 hours: a whole tenant day had no pulse")
        assertFalse(SyncPulseSupport.startsNewPulseDay(null, NOW, ny), "a pair's first pulse closes nothing")
    }

    @Test
    void exactlyAllowanceOldIsPast() {
        Map out = SyncPulseSupport.classify([rec("#A", 60)], [] as Set, NOW, 60)
        assertEquals(["#A"], out.past*.key)
        assertEquals([], out.waiting)
        assertEquals(60L, out.past[0].ageMinutes)
    }

    @Test
    void youngerIsWaiting() {
        Map young = rec("#B", 0) + [createdAt: NOW.minus(Duration.ofMinutes(60)).plusSeconds(1)]
        Map out = SyncPulseSupport.classify([young], [] as Set, NOW, 60)
        assertEquals(["#B"], out.waiting*.key, "one second short of the allowance is still waiting")
        assertEquals([], out.past)
    }

    @Test
    void presentIsDone() {
        Map out = SyncPulseSupport.classify([rec("#A", 90), rec("#B", 5)], ["#A", "#B"] as Set, NOW, 60)
        assertEquals([], out.waiting)
        assertEquals([], out.past)
        assertEquals(["#A", "#B"] as Set, out.presentKeys)
    }

    @Test
    void unaskedIsNeitherWaitingNorPast() {
        Map out = SyncPulseSupport.classify([rec("bad key", 90), rec("#B", 5), rec(" #C ", 120)], [] as Set, NOW, 60,
                ["bad key ", "#C"] as Set)
        assertEquals(["#B"], out.waiting*.key)
        assertEquals([], out.past, "a key the target was never asked is not past its allowance")
        assertEquals(2, out.unaskedCount)
    }

    @Test
    void dueAfterCadence() {
        assertTrue(SyncPulseSupport.isDue([lastPulseStamp: null], 60, NOW), "never pulsed: due")
        assertTrue(SyncPulseSupport.isDue([lastPulseStamp: ts(NOW.minus(Duration.ofMinutes(60)))], 60, NOW))
        assertTrue(SyncPulseSupport.isDue([lastPulseStamp: ts(NOW.minus(Duration.ofMinutes(60)).plusMillis(400))], 60, NOW),
                "a tick a little early (job jitter) does not slip the pulse a whole tick")
    }

    @Test
    void notDueBefore() {
        assertFalse(SyncPulseSupport.isDue([lastPulseStamp: ts(NOW.minus(Duration.ofMinutes(55)))], 60, NOW))
        assertFalse(SyncPulseSupport.isDue([lastPulseStamp: ts(NOW.minus(Duration.ofMinutes(5)))], 60, NOW))
    }

    @Test
    void offWhenCadenceNull() {
        assertFalse(SyncPulseSupport.isDue([lastPulseStamp: null], null, NOW))
        assertFalse(SyncPulseSupport.isDue([lastPulseStamp: ts(NOW.minus(Duration.ofDays(3)))], null, NOW))
    }

    @Test
    void windowIsAllowancePlusTwoCadencesSlackAndATick() {
        Map w = SyncPulseSupport.pulseWindow(NOW, 60, 120)
        assertEquals(NOW.minus(Duration.ofMinutes(60 + 240 + 2 + 5)), w.from)
        assertEquals(NOW, w.thru)
        assertEquals(NOW.minus(Duration.ofMinutes(60)), SyncPulseSupport.pulseWindow(NOW, 60, null).from, "no cadence, no margin")
    }

    @Test
    void periodOverridesAllowanceAndCadence() {
        LocalDate day = LocalDate.parse("2026-11-27")
        List<PeakWindow> windows = [new PeakWindow("BF", "Black Friday", day, day.plusDays(3), null, null, [])]
        Map pair = [syncPairId: "SP1", allowanceMinutes: 60, pulseEveryMinutes: 240]
        Map rows = [BF: [allowanceMinutes: 30, pulseEveryMinutes: 60]]

        assertEquals([allowanceMinutes: 30, pulseEveryMinutes: 60, peakPeriodId: "BF"],
                SyncPulseSupport.effectiveValues(pair, windows, rows, day))
        assertEquals([allowanceMinutes: 60, pulseEveryMinutes: 240, peakPeriodId: null],
                SyncPulseSupport.effectiveValues(pair, windows, rows, day.minusDays(1)), "outside the period: the pair's own")
        assertEquals([allowanceMinutes: 60, pulseEveryMinutes: 60, peakPeriodId: "BF"],
                SyncPulseSupport.effectiveValues(pair, windows, [BF: [allowanceMinutes: null, pulseEveryMinutes: 60]], day),
                "a null period value means normal")
        assertEquals([allowanceMinutes: 60, pulseEveryMinutes: null, peakPeriodId: null],
                SyncPulseSupport.effectiveValues(pair + [pulseEveryMinutes: null], windows, [:], day.minusDays(1)))
    }

    @Test
    void aPulsePostEndsWithALinkToItsPulseInItsTenant() {
        String url = SyncPulseSupport.pulseUrl("https://app.drpn.ai/", "100000", "GORJANA")
        assertEquals("https://app.drpn.ai/pulses/100000?tenantId=GORJANA", url)
        assertEquals("HotWax → NetSuite orders: 1 past the 6h allowance.\nOldest #954037, 6h 4m · 4 waiting\n" +
                "<https://app.drpn.ai/pulses/100000?tenantId=GORJANA|Open the pulse>",
                SyncPulseSupport.withPulseLink("HotWax → NetSuite orders: 1 past the 6h allowance.\nOldest #954037, 6h 4m · 4 waiting", url))
    }

    @Test
    void withoutTheAppsAddressAPulsePostCarriesNoLink() {
        assertEquals(null, SyncPulseSupport.pulseUrl(null, "100000", "GORJANA"))
        assertEquals(null, SyncPulseSupport.pulseUrl("  ", "100000", "GORJANA"))
        assertEquals("caught up", SyncPulseSupport.withPulseLink("caught up", null))
        // an id that is not URL-safe is encoded, so the link stays one link
        assertEquals("https://x.test/pulses/a%7Cb?tenantId=T%26U", SyncPulseSupport.pulseUrl("https://x.test", "a|b", "T&U"))
    }

    @Test
    void aCaughtUpPostIsACardWithWhatTheEpisodeClosedAndSlackGetsTheWordsAndLink() {
        Map decision = [kind: "clear", text: "HotWax → NetSuite orders: caught up. Nothing past the 6h allowance.\n0 waiting · oldest none · 1 finding closed",
                        card: SyncPulseSupport.clearCard("HotWax → NetSuite orders", 360, 1, 0)]
        Map msg = SyncPulseSupport.pulseMessage(decision, "https://app.drpn.ai/pulses/100000?tenantId=GORJANA")
        assertFalse(msg.containsKey("text"), "Chat shows text above a card: the card goes alone")
        assertEquals(decision.text, msg.fallbackText)
        assertEquals(decision.text + "\n<https://app.drpn.ai/pulses/100000?tenantId=GORJANA|Open the pulse>", msg.slackText)
        Map card = (msg.cardsV2 as List<Map>)[0].card as Map
        assertEquals("pulse-clear", (msg.cardsV2 as List<Map>)[0].cardId)
        assertEquals("Caught up · nothing past the 6h allowance", card.header.subtitle)
        List<Map> widgets = (card.sections as List<Map>)[0].widgets as List<Map>
        assertEquals("<font color=\"#188038\">1 finding closed</font>", widgets[0].decoratedText.text)
        assertEquals("Open the pulse", widgets[1].buttonList.buttons[0].text)
        assertEquals(2, widgets.size(), "no waiting row (Aditi 2026-11-27)")
    }

    @Test
    void aPastCardEscapesTheOrderNameAndACardWithoutTheAppsAddressHasNoButton() {
        Map card = SyncPulseSupport.pastCard("L", 120, 3, [orderName: "#<9>", ageMinutes: 125])
        assertEquals("3 past the 2h allowance", card.subtitle)
        assertEquals("<font color=\"#d93025\">#&lt;9&gt;</font> · waiting 2h 5m", card.widgets[0].decoratedText.text)
        Map msg = SyncPulseSupport.pulseMessage([kind: "past", text: "words", card: card], null)
        assertEquals(1, (((msg.cardsV2 as List<Map>)[0].card.sections as List<Map>)[0].widgets as List).size())
        assertEquals("words", msg.slackText)
    }

    @Test
    void theHourlySummaryStaysTextWithTheLink() {
        assertEquals([text: "summary\n<https://x.test/pulses/1|Open the pulse>"],
                SyncPulseSupport.pulseMessage([kind: "summary", text: "summary"], "https://x.test/pulses/1"))
    }

    private static Timestamp ts(Instant i) { Timestamp.from(i) }
}
