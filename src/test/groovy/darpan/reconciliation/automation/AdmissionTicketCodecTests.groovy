package darpan.reconciliation.automation

import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test

import java.sql.Date
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-410 (architect, 2026-12-09). A ticket keeps execute#Automation's parameters as JSON. A JSON number comes back as a
 * Long, which skips Moqui's String-to-Timestamp conversion, so a Timestamp is written as its epoch milliseconds in a STRING
 * (ParameterInfo converts a digit string), a Date as yyyy-MM-dd; Lists and plain values pass through.
 */
class AdmissionTicketCodecTests {

    @Test
    void anEpochSurvivesTheRoundTripAsADigitString() {
        Timestamp fire = new Timestamp(1_765_260_123_456L)
        String json = AdmissionTicketCodec.encode([automationId: "AUT1", scheduledFireTime: fire])
        Map raw = new JsonSlurper().parseText(json) as Map
        assertEquals("1765260123456", raw.scheduledFireTime, "a digit string, never a JSON number")
        Map back = AdmissionTicketCodec.decode(json)
        assertEquals("1765260123456", back.scheduledFireTime)
        assertEquals(fire.time, Long.parseLong(back.scheduledFireTime as String))
    }

    @Test
    void aDateIsItsDayAndAListStaysAList() {
        Map back = AdmissionTicketCodec.decode(AdmissionTicketCodec.encode([
                auditWindowFromDate: Date.valueOf("2026-12-01"), auditVerifyKeys: ["#1001", "#1002"], auditFullRead: true,
                runTrigger         : "play"]))
        assertEquals("2026-12-01", back.auditWindowFromDate)
        assertEquals(["#1001", "#1002"], back.auditVerifyKeys)
        assertEquals(true, back.auditFullRead)
        assertEquals("play", back.runTrigger)
    }

    @Test
    void nullsAreLeftOutAndBlankJsonIsAnEmptyMap() {
        String json = AdmissionTicketCodec.encode([automationId: "AUT1", windowStartDate: null])
        assertFalse(json.contains("windowStartDate"))
        assertTrue(AdmissionTicketCodec.decode(null).isEmpty())
        assertTrue(AdmissionTicketCodec.decode(" ").isEmpty())
    }
}
