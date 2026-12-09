package darpan.common

import org.junit.jupiter.api.Test

import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

class ValueSupportTests {
    /** S99-068: one reading of a stored zone id: trimmed, and a blank or unknown id is UTC (or the caller's fallback). */
    @Test
    void stringifyWritesADecimalPlainKeepingItsScale() {
        // DAR-BE-416: a double read as 1.25E7 reaches a mismatch as BigDecimal 1.25E+7; the finding shows 12500000.
        assertEquals("12500000", ValueSupport.stringify(new BigDecimal("1.25E+7")))
        assertEquals("96.90", ValueSupport.stringify(new BigDecimal("96.90")), "the scale as written stays")
        assertEquals("0.0000001", ValueSupport.stringify(new BigDecimal("1E-7")))
        assertEquals("abc", ValueSupport.stringify("abc"))
        assertNull(ValueSupport.stringify(null))
        // OC242: a decimal too large to write out keeps its own short text, never a billion digits.
        assertEquals("1E+999999999", ValueSupport.stringify(new BigDecimal("1E+999999999")))
    }

    @Test
    void stringifyNeverWritesOutAZeroOrDecimalWithAHugeScale() {
        // Security review 2026-12-09: of() strips 0E-999999999 to 0 and passed the bound, then the ORIGINAL scale was
        // written out (a billion zeros). The value written is the bounded one.
        assertEquals("0", ValueSupport.stringify(new BigDecimal("0E-40")))
        assertEquals("0", ValueSupport.stringify(new BigDecimal("0E-999999999")))
        assertEquals("1.5", ValueSupport.stringify(new BigDecimal("1.50000000000000000000000000000")))
    }

    @Test
    void zoneOrUtcReadsAStoredZoneIdAndFallsBackToUtc() {
        assertEquals(ZoneId.of("Asia/Kolkata"), ValueSupport.zoneOrUtc(" Asia/Kolkata "))
        assertEquals(ZoneId.of("UTC"), ValueSupport.zoneOrUtc(null))
        assertEquals(ZoneId.of("UTC"), ValueSupport.zoneOrUtc("   "))
        assertEquals(ZoneId.of("UTC"), ValueSupport.zoneOrUtc("Mars/Olympus_Mons"))
        assertEquals(ZoneId.of("UTC"), ValueSupport.zoneOrUtc("+99:00"))
        assertEquals(ZoneOffset.ofHours(-5), ValueSupport.zoneOrUtc("-05:00"))
        ZoneId fallback = ZoneId.of("America/New_York")
        assertEquals(fallback, ValueSupport.zoneOr("not a zone", fallback))
        assertEquals(fallback, ValueSupport.zoneOr("", fallback))
        assertNull(ValueSupport.zoneOr(null, null))
        assertEquals(ZoneId.of("Europe/London"), ValueSupport.zoneOr("Europe/London", fallback))
    }

    @Test
    void normalizeTrimsValuesAndPreservesNullOrBlank() {
        assertEquals("KREWE_SHOPIFY", ValueSupport.normalize(" KREWE_SHOPIFY "))
        assertEquals("42", ValueSupport.normalize(42))
        assertEquals("", ValueSupport.normalize("   "))
        assertNull(ValueSupport.normalize(null))
    }

    @Test
    void normalizeBlankToNullCollapsesWhitespaceOnlyText() {
        assertEquals("orders", ValueSupport.normalizeBlankToNull(" orders "))
        assertEquals("0", ValueSupport.normalizeBlankToNull(0))
        assertNull(ValueSupport.normalizeBlankToNull("   "))
        assertNull(ValueSupport.normalizeBlankToNull(null))
    }

    @Test
    void normalizedCaseUsesTrimmedTextAndRootLocale() {
        assertEquals("orders", ValueSupport.normalizeLower(" Orders "))
        assertEquals("ORDERS", ValueSupport.normalizeUpper(" Orders "))
        assertNull(ValueSupport.normalizeLower(null))
        assertEquals("", ValueSupport.normalizeUpper("   "))
    }

    @Test
    void stringifyPreservesUntrimmedTextAndNull() {
        assertEquals(" orders ", ValueSupport.stringify(" orders "))
        assertEquals("10", ValueSupport.stringify(10))
        assertNull(ValueSupport.stringify(null))
    }

    @Test
    void valuesDifferUsesObjectEquality() {
        assertFalse(ValueSupport.valuesDiffer("10", "10"))
        assertTrue(ValueSupport.valuesDiffer("10", 10))
        assertTrue(ValueSupport.valuesDiffer(null, ""))
        assertFalse(ValueSupport.valuesDiffer(null, null))
    }

    @Test
    void numericNormalizersHandleNumbersTextAndDefaults() {
        assertEquals(25, ValueSupport.normalizeInt(" 25 ", 0))
        assertEquals(10, ValueSupport.normalizeInt(10.8G, 0))
        assertEquals(7, ValueSupport.normalizeInt("not-a-number", 7))
        assertEquals(200, ValueSupport.boundedInt("999", 20, 1, 200))
        assertEquals(1, ValueSupport.boundedInt("-5", 20, 1, 200))
        assertEquals(123L, ValueSupport.normalizeLong(" 123 ", null))
        assertNull(ValueSupport.normalizeLong("nope", null))
    }

    @Test
    void boolNormalizerHandlesCommonIndicatorsAndDefaults() {
        assertTrue(ValueSupport.normalizeBool("Y", false))
        assertTrue(ValueSupport.normalizeBool(" true ", false))
        assertFalse(ValueSupport.normalizeBool("off", true))
        assertTrue(ValueSupport.normalizeBool("unknown", true))
    }

    @Test
    void fileTokenSanitizerReplacesInvalidCharactersAndUsesFallback() {
        assertEquals("orders_2026.csv", ValueSupport.sanitizeFileToken(" orders 2026.csv ", "file"))
        assertEquals("orders__.json", ValueSupport.sanitizeFileToken("orders:?.json", "file"))
        assertEquals("file", ValueSupport.sanitizeFileToken("   ", "file"))
        assertEquals("file", ValueSupport.sanitizeFileToken(null, "file"))
    }

    @Test
    void pathFileNameSanitizerUsesLastPathPart() {
        assertEquals("orders_2026.csv", ValueSupport.sanitizePathFileName("../tmp/orders 2026.csv", "file"))
        assertEquals("file", ValueSupport.sanitizePathFileName("", "file"))
    }

    @Test
    void fileNameFromPathReturnsLastPathPartWithoutSanitizing() {
        assertEquals("orders 2026.csv", ValueSupport.fileNameFromPath("../tmp/orders 2026.csv"))
        assertNull(ValueSupport.fileNameFromPath(" "))
    }

    @Test
    void displayNameSanitizerAllowsSpacesAndUsesFallback() {
        assertEquals("Rule 1 _draft_", ValueSupport.sanitizeDisplayName(" Rule 1 <draft> ", "Unnamed Rule"))
        assertEquals("Unnamed Rule", ValueSupport.sanitizeDisplayName("   ", "Unnamed Rule"))
    }

    @Test
    void recordReadersHandleMapsAndEntityLikeObjects() {
        assertEquals("KREWE", ValueSupport.readString([tenant: " KREWE "], "tenant"))
        assertEquals("value", ValueSupport.readString(new Expando(field: " value "), "field"))
        assertNull(ValueSupport.readField(null, "field"))
        assertEquals("", ValueSupport.readString([field: " "], "field"))
    }

    /**
     * DAR-OPS-029 S99-045: the one timestamp reader (it was three: runSavedRunDiff's, AutomationWindows' and
     * AutomationFacadeSupport's), taking the union of what they took: a Timestamp, Date, Instant, ZonedDateTime or
     * LocalDateTime as itself; text as an ISO instant, as JDBC "yyyy-mm-dd hh:mm:ss[.f]" (with a T in place of the
     * space too), or as an ISO local date-time (minutes are enough). Blank is null; anything else is refused by name.
     */
    @Test
    void toTimestampReadsEveryShapeTheThreeCopiesTook() {
        Timestamp t = Timestamp.valueOf("2026-11-01 10:15:30")
        assertNull(ValueSupport.toTimestamp(null))
        assertNull(ValueSupport.toTimestamp("  "))
        assertTrue(ValueSupport.toTimestamp(t).is(t))
        assertEquals(t, ValueSupport.toTimestamp(new Date(t.time)))
        assertEquals(t, ValueSupport.toTimestamp(t.toInstant()))
        assertEquals(t, ValueSupport.toTimestamp(t.toInstant().atZone(ZoneId.of("Asia/Kolkata"))))
        assertEquals(t, ValueSupport.toTimestamp(LocalDateTime.of(2026, 11, 1, 10, 15, 30)))

        assertEquals(Timestamp.from(Instant.parse("2026-11-01T04:45:30Z")), ValueSupport.toTimestamp("2026-11-01T04:45:30Z"))
        assertEquals(Timestamp.from(Instant.parse("2026-11-01T04:45:30.250Z")), ValueSupport.toTimestamp(" 2026-11-01T04:45:30.250Z "))
        assertEquals(t, ValueSupport.toTimestamp("2026-11-01 10:15:30"))
        assertEquals(Timestamp.valueOf("2026-11-01 10:15:30.5"), ValueSupport.toTimestamp("2026-11-01 10:15:30.5"))
        assertEquals(t, ValueSupport.toTimestamp("2026-11-01T10:15:30"))
        assertEquals(Timestamp.valueOf("2026-11-01 10:15:00"), ValueSupport.toTimestamp("2026-11-01T10:15"))

        IllegalArgumentException refused = assertThrows(IllegalArgumentException) { ValueSupport.toTimestamp("yesterday") }
        assertEquals("Invalid timestamp 'yesterday'", refused.message)
    }
}
