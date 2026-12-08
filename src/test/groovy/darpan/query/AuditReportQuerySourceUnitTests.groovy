package darpan.query

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.ZoneId

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-BE-458: the auditReport source's pure parts — what an input may ask, settledThru, and a finding's history. No Moqui. */
class AuditReportQuerySourceUnitTests {
    private static final ZoneId LA = ZoneId.of("America/Los_Angeles")
    private static final Map<String, String> CODES = [AUDFE_FOUND: "found", AUDFE_FIXED: "fixed", AUDFE_REOPENED: "reopened",
            AUDFE_ACKNOWLEDGED: "acknowledged", AUDFE_ACK_CHANGED: "acknowledgementChanged", AUDFE_STILL_OPEN: "stillOpen",
            AUDAT_CHECK: "check", AUDAT_USER: "user"]

    @Test
    void anInputNamesAPartAndOnlyThatPartsFields() {
        assertNull(AuditReportQuerySource.inputProblem([part: "findings", fields: ["findingId", "records", "history"]]))
        assertNull(AuditReportQuerySource.inputProblem([part: "statements", fields: ["statementId", "checks"], allowanceDays: ["orders-in-ns": 1]]))
        assertTrue(AuditReportQuerySource.inputProblem([fields: ["findingId"]]).contains("names its part"))
        assertTrue(AuditReportQuerySource.inputProblem([part: "run", fields: ["findingId"]]).contains("findingId is not a run field"))
        assertTrue(AuditReportQuerySource.inputProblem([part: "findings", fields: ["findingId"], where: [field: "recordData", op: "equals", value: "x"]])
                .contains("recordData is not a findings field"), "a where may not reach past the fields either")
    }

    @Test
    void allowanceDaysAreWholeDaysUpToAMonth() {
        ["x", -1, 32, 1.5, null].each { Object days ->
            assertTrue(AuditReportQuerySource.inputProblem([part: "statements", fields: ["checks"], allowanceDays: [c: days]]).contains("whole days"), "${days}")
        }
        assertTrue(AuditReportQuerySource.inputProblem([part: "statements", fields: ["checks"], allowanceDays: 1]).contains("whole days"))
        assertTrue(AuditReportQuerySource.inputProblem([part: "run", fields: ["date"], window: [lastDays: 3]]).contains("takes no window"))
    }

    @Test
    void settledThruIsTheWindowEndLessTheAllowance() {
        // the morning of 8 Dec reports 7 Dec (window thru 8 Dec, exclusive); a one-day allowance settles the days before 7 Dec
        assertEquals("2026-12-07", AuditReportQuerySource.settledThru("2026-12-08", 1))
        assertEquals("2026-12-08", AuditReportQuerySource.settledThru("2026-12-08", 0))
        assertEquals("2026-11-30", AuditReportQuerySource.settledThru("2026-12-02", 2), "across a month end")
        assertNull(AuditReportQuerySource.settledThru("2026-12-08", null), "no allowance named: unknown, not zero")
    }

    @Test
    void historyDropsStillOpenAndPutsTheNoteOnTheLatestAcknowledgement() {
        List<Map> events = [
                event("AUDFE_FOUND", "AUDAT_CHECK", "C7", "2026-12-01 07:00:00"),
                event("AUDFE_STILL_OPEN", "AUDAT_CHECK", "C7", "2026-12-02 07:00:00"),
                event("AUDFE_ACKNOWLEDGED", "AUDAT_USER", "U1", "2026-12-02 10:00:00"),
                event("AUDFE_ACK_CHANGED", "AUDAT_USER", "U2", "2026-12-03 10:00:00"),
                event("AUDFE_SOMETHING_NEW", "AUDAT_CHECK", "C7", "2026-12-04 07:00:00")]
        List<Map> h = AuditReportQuerySource.history(events, CODES, [C7: "orders-in-netsuite"], [U1: "Priya"], "Sending today", LA)
        assertEquals(["found", "acknowledged", "acknowledgementChanged"], h*.event)
        assertEquals([type: "check", id: "orders-in-netsuite", label: null], [type: h[0].byType, id: h[0].byId, label: h[0].byLabel])
        assertEquals("Priya", h[1].byLabel)
        assertEquals("Darpan user", h[2].byLabel, "a user with no name read is still a person, never an id as a label")
        assertNull(h[1].note)
        assertEquals("Sending today", h[2].note)
        assertEquals("2026-12-01T07:00:00-08:00", h[0].at)
    }

    private static Map event(String type, String by, String byId, String stamp) {
        return [eventTypeEnumId: type, byTypeEnumId: by, byId: byId,
                eventStamp: Timestamp.from(java.time.LocalDateTime.parse(stamp.replace(" ", "T")).atZone(LA).toInstant())]
    }
}
