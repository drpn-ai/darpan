package darpan.query

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-458: the webhook delivery's pure parts — the stamp, which connection it names, what a schedule keeps. No Moqui. */
class QueryWebhookUnitTests {
    private static final Map VALUES = [queryId: "Q1", queryRunId: "R9", scheduleId: "S1", sentAt: "2026-12-08T03:30:00Z"]

    @Test
    void aStampWritesAtItsPathAndLeavesTheResultAsItWas() {
        Map data = [run: [auditId: "MONTH_CLOSE", period: "2026-12"], findings: [[id: "F1"]]]
        Map out = QueryDelivery.stamped(data, ["run.savedRunId": "queryId", "run.createdDate": "sentAt", "sentBy": "scheduleId"], VALUES)
        assertEquals([auditId: "MONTH_CLOSE", period: "2026-12", savedRunId: "Q1", createdDate: "2026-12-08T03:30:00Z"], out.run)
        assertEquals("S1", out.sentBy)
        assertEquals([[id: "F1"]], out.findings)
        assertEquals([auditId: "MONTH_CLOSE", period: "2026-12"], data.run, "the script's result is not changed")
    }

    @Test
    void aStampMakesTheMapsItsPathNeedsAndReplacesAPlainValueOnIt() {
        assertEquals([meta: [sent: [at: "2026-12-08T03:30:00Z"]]], QueryDelivery.stamped([:], ["meta.sent.at": "sentAt"], VALUES))
        assertEquals([run: [savedRunId: "Q1"]], QueryDelivery.stamped([run: "x"], ["run.savedRunId": "queryId"], VALUES))
        assertEquals([a: 1], QueryDelivery.stamped([a: 1], null, VALUES))
    }

    @Test
    void aStampNamesOnlyKnownValuesAtPlainPaths() {
        assertNull(QueryDelivery.stampProblem(null))
        assertNull(QueryDelivery.stampProblem(["run.savedRunId": "queryId", "a.b.c.d": "queryRunId"]))
        assertTrue(QueryDelivery.stampProblem(["run.savedRunId": "apiToken"]).contains("not 'apiToken'"))
        assertTrue(QueryDelivery.stampProblem(["a.b.c.d.e": "sentAt"]).contains("up to four"))
        assertTrue(QueryDelivery.stampProblem(["run[0]": "sentAt"]).contains("not a dotted path"))
        assertTrue(QueryDelivery.stampProblem(["": "sentAt"]).contains("not a dotted path"))
        assertTrue(QueryDelivery.stampProblem("run.savedRunId").contains("maps a path"))
    }

    @Test
    void aWebhookNamesExactlyOneConnection() {
        Map named = QueryDelivery.connectionNamed([destinationId: "D", omsRestSourceConfigId: " OMS_1 "])
        assertEquals("OMS_1", named.id)
        assertEquals("omsRestSourceConfigId", named.pkField)
        assertNull(QueryDelivery.connectionNamed([destinationId: "D"]))
        assertNull(QueryDelivery.connectionNamed([omsRestSourceConfigId: "OMS_1", nsAuthConfigId: "NS_1"]), "two connections: which one signs in?")
        assertNull(QueryDelivery.connectionNamed([omsRestSourceConfigId: "  "]))
    }

    @Test
    void aScheduleKeepsOnlyWhatTheWebhookUses() {
        Map kept = TenantQuerySupport.webhookParameters([destinationId: " D_V1 ", omsRestSourceConfigId: "OMS_1", stamp: ["run.savedRunId": "queryId"],
                                                         url: "https://elsewhere.example.test", apiToken: "secret", nsAuthConfigId: ""])
        assertEquals([destinationId: "D_V1", omsRestSourceConfigId: "OMS_1", stamp: ["run.savedRunId": "queryId"]], kept)
    }
}
