package darpan.datasource

import groovy.json.JsonOutput
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-308 T3 (ex DAR-BE-331). A definition that names a shared pacer in limits.sharedPacing takes its turns with the
 * pacer a system's component registered, in front of its cost bucket; one that names none is never paced. A made-up
 * system (ACME) throughout: core names no system.
 */
class GraphQlTransportSharedPacingTests {

    private static final Map RECORD = [baseUrl: "https://acme.example", token: "t-1", companyUserGroupId: "BLUE"]

    private static Map definition(Map limits = [:]) {
        return [connection: [urlTemplate: "{baseUrl}/api/graphql", auth: [kinds: [TOKEN: [method: "BEARER", tokenFields: ["token"]]]]],
                limits: [maxCostPerCall: 1000, maxInFlight: 4] + limits]
    }

    private static String ok() { JsonOutput.toJson([data: [ok: true], extensions: [cost: [actualQueryCost: 7]]]) }

    @AfterEach
    void forget() { SharedPacing.resetForTests() }

    /** A tenant in a "one at a time" period: a turn holds the tenant's slot from its wait until its answer. */
    private static class OneAtATime implements SharedPacer {
        final Semaphore slot = new Semaphore(1, true)
        final List<String> tenants = Collections.synchronizedList([])

        PacedTurn turnFor(Map record, String url) {
            tenants << (record.companyUserGroupId as String)
            return new PacedTurn() {
                long waitMillis(int reservation, double rate, double maximum) { slot.acquire(); return 0L }

                void settle(int reservation, Map body) { slot.release() }
            }
        }
    }

    @Test
    @DisplayName("two reads under one tenant in a one-at-a-time period never overlap: each waits its turn at the pacer")
    void twoReadsUnderOneTenantNeverOverlap() {
        OneAtATime pacer = new OneAtATime()
        SharedPacing.register("ACME", pacer)
        AtomicInteger inFlight = new AtomicInteger()
        AtomicInteger most = new AtomicInteger()
        Closure sender = { String url, Map headers, String body ->
            most.accumulateAndGet(inFlight.incrementAndGet(), Math.&max)
            Thread.sleep(40)
            inFlight.decrementAndGet()
            return [statusCode: 200, body: ok()]
        }
        CountDownLatch done = new CountDownLatch(2)
        List<Throwable> failed = Collections.synchronizedList([])
        2.times {
            Thread.start {
                try {
                    GraphQlTransport t = new GraphQlTransport(definition(sharedPacing: "ACME"), RECORD, sender)
                    3.times { t.execute("query Q { ok }", null, 10) }
                } catch (Throwable e) {
                    failed << e
                } finally {
                    done.countDown()
                }
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals([], failed)
        assertEquals(1, most.get(), "never two calls at once")
        assertEquals(["BLUE"] * 6, pacer.tenants, "a turn per call, for the connection's owner tenant")
        assertEquals(1, pacer.slot.availablePermits(), "every turn was handed back")
    }

    @Test
    @DisplayName("a definition without sharedPacing is unpaced: its pacer is never asked and two reads overlap")
    void aDefinitionWithoutTheFlagIsUnpaced() {
        OneAtATime pacer = new OneAtATime()
        SharedPacing.register("ACME", pacer)
        CountDownLatch bothIn = new CountDownLatch(2)
        Closure sender = { String url, Map headers, String body ->
            bothIn.countDown()
            // Each call waits for the other: only two calls in flight at once get past this.
            assertTrue(bothIn.await(5, TimeUnit.SECONDS), "the two reads overlapped")
            return [statusCode: 200, body: ok()]
        }
        List<Throwable> failed = Collections.synchronizedList([])
        List<Thread> threads = (1..2).collect {
            Thread.start {
                try {
                    new GraphQlTransport(definition(), RECORD, sender).execute("query Q { ok }", null, 10)
                } catch (Throwable e) {
                    failed << e
                }
            }
        }
        threads*.join(10_000)
        assertEquals([], failed)
        assertEquals([], pacer.tenants, "the pacer is never asked")
    }

    @Test
    @DisplayName("the turn's wait comes before the call, and its settle gets the answer the call got")
    void theTurnWaitsThenSettlesWithTheAnswer() {
        List<List> calls = []
        SharedPacing.register("ACME", { Map record, String url ->
            calls << ["turn", url]
            return new PacedTurn() {
                long waitMillis(int reservation, double rate, double maximum) { calls << ["wait", reservation, rate]; return 250L }

                void settle(int reservation, Map body) { calls << ["settle", reservation, body?.extensions] }
            }
        } as SharedPacer)
        List<Long> slept = []
        GraphQlTransport t = new GraphQlTransport(definition(sharedPacing: "ACME"), RECORD,
                { String url, Map headers, String body -> calls << ["send"]; [statusCode: 200, body: ok()] })
        t.sleeper = { long ms -> slept << ms }
        t.execute("query Q { ok }", null, 10)
        assertEquals([["turn", "https://acme.example/api/graphql"], ["wait", 10, 50d], ["send"],
                      ["settle", 10, [cost: [actualQueryCost: 7]]]], calls)
        assertEquals([250L], slept)
    }

    @Test
    @DisplayName("an interrupt while waiting for the bucket or a call slot hands the turn back once: a one-at-a-time slot is never kept")
    void anInterruptedWaitHandsTheTurnBack() {
        OneAtATime pacer = new OneAtATime()
        SharedPacing.register("ACME", pacer)
        GraphQlTransport t = new GraphQlTransport(definition(sharedPacing: "ACME"), RECORD,
                { String url, Map headers, String body -> [statusCode: 200, body: ok()] })
        // The bucket owes a wait (its first answer reported it empty), and that wait is interrupted.
        t.governor.settle(10, [left: 0, max: 100, perSecond: 1], [available: "left", maximum: "max", restoreRate: "perSecond"])
        t.sleeper = { long ms -> throw new InterruptedException("stop") }
        assertThrows(InterruptedException) { t.execute("query Q { ok }", null, 10) }
        assertEquals(1, pacer.slot.availablePermits(), "the turn was handed back")
    }

    @Test
    @DisplayName("a key nobody registered reads unpaced (one warning), and a pacer that says not now is not paced")
    void noPacerOrNotNowIsUnpaced() {
        List<Map> seen = []
        Closure sender = { String url, Map headers, String body -> seen << [:]; [statusCode: 200, body: ok()] }
        new GraphQlTransport(definition(sharedPacing: "NOBODY"), RECORD, sender).execute("query Q { ok }", null, 10)
        SharedPacing.register("ACME", { Map record, String url -> null } as SharedPacer)
        new GraphQlTransport(definition(sharedPacing: "ACME"), RECORD, sender).execute("query Q { ok }", null, 10)
        assertEquals(2, seen.size())
        assertNull(SharedPacing.turnFor(null, RECORD, "x"))
    }

    @Test
    @DisplayName("the definition check takes a key such as ACME and refuses anything else")
    void theCheckTakesAKey() {
        Map acme = AcmeLedgerFixture.definition()
        assertEquals([], DataSourceDefinitionSupport.check("GRAPHQL", acme + [limits: (Map) acme.limits + [sharedPacing: "ACME"]]))
        ["acme", "ACME PACE", "", 7].each { Object bad ->
            List<String> errors = DataSourceDefinitionSupport.check("GRAPHQL", acme + [limits: (Map) acme.limits + [sharedPacing: bad]])
            assertTrue(errors.contains("sharedPacing is a key: capitals, digits and _."), "${bad} -> ${errors}")
        }
    }
}
