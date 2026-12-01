package darpan.common

import org.junit.jupiter.api.Test
import org.moqui.impl.context.ContextJavaUtil

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-OPS-029 OC217 and S29 F6: the framework fork's masking that upstream Moqui does not do. An ArtifactHit row's
 * requestUrl, referrerUrl and errorMessage (ContextJavaUtil.maskUrl / maskErrorText) and an entity value's printed
 * fields (isSensitiveFieldName). Its parameterString is upstream 4.0.1's own (ArtifactHitInfo.isSensitiveParameterName
 * leaves secret-named parameters out; DAR-BE-435 replaced the fork's OC149 hitParameterString with it).
 * Unit pool: no Moqui.
 */
class ArtifactHitParameterMaskingTests {

    // DAR-OPS-029 OC217 (GAP-16): the row's requestUrl, referrerUrl and errorMessage are masked by key: password, secret, token,
    // key, code, credential, assertion, recovery, state, session, cookie, jwt, otp and auth values (an OAuth callback's code
    // and state, a session in a link).
    @Test
    void aUrlsSecretQueryValuesAndItsPasswordAreMasked() {
        assertEquals("https://app/apps/darpan/slackOauthCallback?code=***&state=***",
                ContextJavaUtil.maskUrl("https://app/apps/darpan/slackOauthCallback?code=4%2F0AX&state=abc"))
        assertEquals("https://app/x?page=2&apiKey=***#top", ContextJavaUtil.maskUrl("https://app/x?page=2&apiKey=k1#top"))
        assertEquals("https://svc:***@host/p?jsessionid=***", ContextJavaUtil.maskUrl("https://svc:pw@host/p?jsessionid=s1"))
        assertEquals("https://app/plain?page=2", ContextJavaUtil.maskUrl("https://app/plain?page=2"))
        assertEquals(null, ContextJavaUtil.maskUrl(null))
    }

    @Test
    void anErrorMessagesSecretsAreMasked() {
        assertEquals("Login failed for password=***; token: ***;", ContextJavaUtil.maskErrorText("Login failed for password=hunter2; token: t1;"))
        assertEquals("callback https://app/cb?code=*** rejected", ContextJavaUtil.maskErrorText("callback https://app/cb?code=c1 rejected"))
        assertEquals("Order M1 not found;", ContextJavaUtil.maskErrorText("Order M1 not found;"))
    }

    /** DAR-OPS-029 (S29 F6): the entity-field rule EntityValueBase.toString uses: secret-bearing names, not every id or code. */
    @Test
    void sensitiveFieldNamesForEntityPrinting() {
        ["webhookUrl", "googleChatWebhookUrl", "headersJson", "currentPassword", "clientSecret", "accessToken", "apiKey",
         "privateKeyPem", "recoveryCode", "credentialsJson"].each { assertTrue(ContextJavaUtil.isSensitiveFieldName(it), it) }
        ["statusId", "chatSpaceId", "spaceName", "currencyUomId", "recordKey", "conclusionCode", "baseUrl"].each {
            assertFalse(ContextJavaUtil.isSensitiveFieldName(it), it)
        }
    }
}
