package darpan.facade.auth

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.*

/** DAR-BE-459 — the pure parts of KnownDeviceSupport: the device line in the email, the token check, method labels. */
class KnownDeviceSupportTests {

    @Test
    @DisplayName("the device line names the browser and the system from the User-Agent, or says 'Unknown browser'")
    void describesTheDevice() {
        [
                ["Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36", "Chrome on macOS"],
                ["Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Safari/605.1.15", "Safari on macOS"],
                ["Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0", "Edge on Windows"],
                ["Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0", "Firefox on Windows"],
                ["Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1", "Safari on iPhone"],
                ["Mozilla/5.0 (iPad; CPU OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0 Mobile/15E148 Safari/604.1", "Chrome on iPad"],
                ["Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36", "Chrome on Android"],
                ["Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 OPR/115.0.0.0", "Opera on Linux"],
                ["Mozilla/5.0 (X11; CrOS x86_64 14541.0.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36", "Chrome on ChromeOS"],
                ["curl/8.7.1", "Unknown browser"],
                ["", "Unknown browser"],
                [null, "Unknown browser"],
        ].each { List c ->
            assertEquals(c[1], KnownDeviceSupport.describeAgent(c[0] as String), "${c[0]}")
        }
    }

    @Test
    @DisplayName("a known browser on an unknown system, and the reverse, still say what is known")
    void halfKnownAgents() {
        assertEquals("Firefox", KnownDeviceSupport.describeAgent("Mozilla/5.0 (Plan9) Gecko/20100101 Firefox/133.0"))
        assertEquals("Unknown browser on Windows", KnownDeviceSupport.describeAgent("Mozilla/5.0 (Windows NT 10.0) SomeBrowser/1.0"))
    }

    @Test
    @DisplayName("only a 43-character base64url token is taken; anything else counts as none")
    void tokenShape() {
        assertEquals("a" * 43, KnownDeviceSupport.usableToken("a" * 43))
        assertEquals("A-_9" + "x" * 39, KnownDeviceSupport.usableToken("A-_9" + "x" * 39))
        assertEquals("a" * 43, KnownDeviceSupport.usableToken("  ${'a' * 43} ".toString()))
        [null, "", "a" * 42, "a" * 44, "a" * 42 + "=", "a" * 42 + "/", "not a token"].each {
            assertNull(KnownDeviceSupport.usableToken(it), "${it}")
        }
    }

    @Test
    @DisplayName("every sign-in method has words, and the second step is read from what was sent")
    void methods() {
        [KnownDeviceSupport.METHOD_PASSWORD, KnownDeviceSupport.METHOD_APP_CODE, KnownDeviceSupport.METHOD_RECOVERY_CODE,
         KnownDeviceSupport.METHOD_PASSKEY_SECOND, KnownDeviceSupport.METHOD_APP_SETUP, KnownDeviceSupport.METHOD_PASSKEY_SETUP,
         KnownDeviceSupport.METHOD_PASSKEY].each { assertNotNull(KnownDeviceSupport.methodLabel(it), it) }
        assertEquals(KnownDeviceSupport.METHOD_APP_CODE, KnownDeviceSupport.secondStepMethod("123456", null, null))
        assertEquals(KnownDeviceSupport.METHOD_RECOVERY_CODE, KnownDeviceSupport.secondStepMethod(null, "abcd-efgh", null))
        assertEquals(KnownDeviceSupport.METHOD_PASSKEY_SECOND, KnownDeviceSupport.secondStepMethod(null, null, "{}"))
        assertEquals(KnownDeviceSupport.methodLabel(KnownDeviceSupport.METHOD_PASSWORD), KnownDeviceSupport.methodLabel("BOGUS"))
    }
}
