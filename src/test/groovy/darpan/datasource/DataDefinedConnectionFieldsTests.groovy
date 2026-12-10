package darpan.datasource

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-035. A data-defined endpoint may name a service that hands its read fresh connection fields: a system whose
 * sign-in expires (a Darpan-app Shopify install: a one-hour token, refreshed under a row lock by the system's own
 * component) answers the token to send, and the read signs with it instead of the stored one. The answer may only
 * replace the config's own fields, so a service can never add a field the definition's URL or sign-in would read.
 */
class DataDefinedConnectionFieldsTests {

    private static final String SERVICE = "facade.ExampleServices.get#FreshConnectionFields"

    private static Map record() { [shopApiUrl: "https://shop.example.com", apiVersion: "2026-10", accessToken: "stored"] }

    @Test
    void aFreshFieldReplacesTheStoredOne() {
        Map rec = record()
        List<String> errors = DataDefinedExtract.overlayConnectionFields(rec, [fields: [accessToken: "fresh"]], SERVICE)
        assertEquals([], errors)
        assertEquals("fresh", rec.accessToken)
        assertEquals("https://shop.example.com", rec.shopApiUrl)
    }

    @Test
    void aFieldTheConfigDoesNotHaveIsRefusedAndNothingChanges() {
        Map rec = record()
        List<String> errors = DataDefinedExtract.overlayConnectionFields(rec, [fields: [accessToken: "fresh", baseUrl: "https://elsewhere.example"]], SERVICE)
        assertTrue(errors[0].contains("baseUrl"), errors.toString())
        assertEquals("stored", rec.accessToken)
        assertTrue(!rec.containsKey("baseUrl"))
    }

    @Test
    void anAnswerWithoutFieldsIsAReadFailureNotTheStoredToken() {
        Map rec = record()
        List<String> errors = DataDefinedExtract.overlayConnectionFields(rec, [:], SERVICE)
        assertTrue(errors[0].contains(SERVICE), errors.toString())
        errors = DataDefinedExtract.overlayConnectionFields(rec, [fields: "accessToken=fresh"], SERVICE)
        assertTrue(errors[0].contains(SERVICE), errors.toString())
        assertEquals("stored", rec.accessToken)
    }

    @Test
    void aBlankFreshValueIsRefused() {
        Map rec = record()
        List<String> errors = DataDefinedExtract.overlayConnectionFields(rec, [fields: [accessToken: "  "]], SERVICE)
        assertTrue(errors[0].contains("accessToken"), errors.toString())
        assertEquals("stored", rec.accessToken)
    }
}
