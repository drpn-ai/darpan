package darpan.facade.auth

import darpan.facade.auth.support.TwoFactorTestSupport
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-BE-459 — the new-device sign-in email against a booted Moqui on H2. A browser sends deviceToken with its sign-in;
 * a completed sign-in whose token this person has not used before sends DARPAN_NEW_DEVICE_SIGN_IN, except a person's
 * very first recorded device, which is enrolled silently (no flood of emails on deploy). Every approved CLI sign-in sends
 * DARPAN_CLI_SIGN_IN. Mail goes to PasswordResetSupport.sendEmail's recorder (TwoFactorTestSupport).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KnownDeviceSignInSmokeTests extends TwoFactorTestSupport {
    private static final String USER_ID = "KD_USER"
    private static final String USERNAME = "kd.user"
    private static final String OTHER_ID = "KD_OTHER"
    private static final String OTHER_USERNAME = "kd.other"
    private static final String SUPER_ID = "KD_SUPER"
    private static final String SUPER_USERNAME = "kd.super"
    private static final String PASSWORD = "Kd-passw0rd-one!"
    private static final long DAY = 24L * 3600L * 1000L

    KnownDeviceSignInSmokeTests() {
        super(PASSWORD)
    }

    @BeforeAll
    void setup() {
        boot("known-device-smoke")
    }

    @BeforeEach
    void reset() {
        [[USER_ID, USERNAME], [OTHER_ID, OTHER_USERNAME], [SUPER_ID, SUPER_USERNAME]].each { upsertAccount(it[0], it[1]) }
        group(SUPER_ID, "DARPAN_SUPER_ADMIN")
        ec.entity.find(KnownDeviceSupport.ENTITY).disableAuthz().deleteAll()
        ec.message.clearAll()
    }

    // ---- browser ----

    @Test
    @DisplayName("a person's first recorded device is enrolled silently: a token comes back, its hash is stored, no email")
    void firstDeviceIsEnrolledSilently() {
        Map login = anon("login#Session", [username: USERNAME, password: PASSWORD]).out
        assertTrue(login.authenticated as boolean)
        String token = login.deviceToken
        assertNotNull(token, "a sign-in with no token is handed one")
        assertEquals(43, token.length())
        List rows = devices(USER_ID)
        assertEquals(1, rows.size())
        assertEquals(AuthPrimitives.sha256Hex(token), rows[0].deviceTokenHash, "only the hash is stored")
        assertFalse(rows*.deviceTokenHash.contains(token))
        assertEquals([], newDeviceEmails())
    }

    @Test
    @DisplayName("the same device again sends nothing, keeps its token and moves lastSeenDate")
    void knownDeviceSendsNothing() {
        String token = signIn(USERNAME, null)
        backdate(USER_ID, token, 3)
        Timestamp before = (Timestamp) devices(USER_ID)[0].lastSeenDate
        assertEquals(token, signIn(USERNAME, token))
        assertEquals([], newDeviceEmails())
        assertTrue(((Timestamp) devices(USER_ID)[0].lastSeenDate).after(before))
    }

    @Test
    @DisplayName("a second browser (no token) gets a new token and one email naming the time, device, address and method")
    void newDeviceSendsOneEmail() {
        signIn(USERNAME, null)
        String second = signIn(USERNAME, null)
        assertNotNull(second)
        List emails = newDeviceEmails()
        assertEquals(1, emails.size())
        assertEquals("${USERNAME}@example.com".toString(), emails[0].to)
        Map params = emails[0].params
        assertEquals(USERNAME, params.firstName)
        assertNotNull(params.at)
        assertEquals("Unknown browser", params.device, "no User-Agent in a booted test")
        assertNotNull(params.ip)
        assertEquals(KnownDeviceSupport.methodLabel(KnownDeviceSupport.METHOD_PASSWORD), params.method)
        assertEquals(2, devices(USER_ID).size())
        // And that second browser is known from now on.
        signIn(USERNAME, second)
        assertEquals(1, newDeviceEmails().size())
    }

    @Test
    @DisplayName("a token is known per person: another person's token on a shared browser is new for this person, and kept")
    void tokenIsBoundToItsPerson() {
        String usersToken = signIn(USERNAME, null)
        signIn(OTHER_USERNAME, null)                       // OTHER's first device: silent
        assertEquals(usersToken, signIn(OTHER_USERNAME, usersToken), "one token per browser, whoever signs in on it")
        List emails = newDeviceEmails()
        assertEquals(1, emails.size())
        assertEquals("${OTHER_USERNAME}@example.com".toString(), emails[0].to)
        assertEquals(1, devices(USER_ID).size())
        assertEquals(2, devices(OTHER_ID).size())
    }

    @Test
    @DisplayName("a malformed token counts as none: a fresh token is minted")
    void malformedTokenIsReplaced() {
        signIn(USERNAME, null)
        String replaced = signIn(USERNAME, "not a token")
        assertNotEquals("not a token", replaced)
        assertEquals(43, replaced.length())
        assertEquals(1, newDeviceEmails().size())
    }

    @Test
    @DisplayName("a device unused for over a year counts as new again")
    void staleDeviceCountsAsNew() {
        String token = signIn(USERNAME, null)
        backdate(USER_ID, token, 366)
        assertEquals(token, signIn(USERNAME, token))
        assertEquals(1, newDeviceEmails().size())
        assertEquals(1, devices(USER_ID).size(), "the stale row is reused, not duplicated")
    }

    @Test
    @DisplayName("a person keeps at most 20 devices: the least recently used is dropped")
    void deviceListIsCapped() {
        signIn(USERNAME, null)
        Timestamp now = ec.user.nowTimestamp
        (1..KnownDeviceSupport.MAX_DEVICES).each { int i ->
            ec.entity.makeValue(KnownDeviceSupport.ENTITY).setAll([userId: USER_ID, deviceTokenHash: "old-${i}".toString(),
                    firstSeenDate: new Timestamp(now.time - (100 + i) * DAY), lastSeenDate: new Timestamp(now.time - (100 + i) * DAY)])
                    .create()
        }
        String newest = signIn(USERNAME, null)
        List rows = devices(USER_ID)
        assertEquals(KnownDeviceSupport.MAX_DEVICES, rows.size())
        assertTrue(rows*.deviceTokenHash.contains(AuthPrimitives.sha256Hex(newest)))
        assertFalse(rows*.deviceTokenHash.contains("old-${KnownDeviceSupport.MAX_DEVICES}".toString()), "the oldest went")
        assertFalse(rows*.deviceTokenHash.contains("old-${KnownDeviceSupport.MAX_DEVICES - 1}".toString()))
    }

    @Test
    @DisplayName("two-factor: the right password alone sends nothing and hands no token; the email goes once the code is right")
    void twoFactorSendsOnlyAfterTheCode() {
        String known = signIn(USERNAME, null)
        String secret = enrol(USERNAME)
        sent.clear()

        Map login = anon("login#Session", [username: USERNAME, password: PASSWORD, deviceToken: "${'n' * 43}".toString()]).out
        assertTrue(login.twoFactorRequired as boolean)
        assertNull(login.deviceToken, "no sign-in yet, no token")
        assertEquals([], newDeviceEmails(), "a right password without the code is not a sign-in")

        Map verified = anon("verify#SignInCode", [challengeToken: login.challengeToken, code: code(secret),
                deviceToken: "${'n' * 43}".toString()]).out
        assertTrue(verified.authenticated as boolean)
        assertEquals('n' * 43, verified.deviceToken)
        List emails = newDeviceEmails()
        assertEquals(1, emails.size())
        assertEquals(KnownDeviceSupport.methodLabel(KnownDeviceSupport.METHOD_APP_CODE), emails[0].params.method)

        // The known device with a code: nothing.
        String again = challenge(USERNAME)
        assertEquals(known, anon("verify#SignInCode", [challengeToken: again, code: code(secret), deviceToken: known]).out.deviceToken)
        assertEquals(1, newDeviceEmails().size())
    }

    @Test
    @DisplayName("turning two-factor on from a signed-in tab is not a sign-in: no device email")
    void signedInSetupIsNotASignIn() {
        signIn(USERNAME, null)
        enrol(USERNAME)
        assertEquals([], newDeviceEmails())
    }

    @Test
    @DisplayName("a failing send never fails the sign-in")
    void sendFailureLeavesTheSignIn() {
        signIn(USERNAME, null)
        PasswordResetSupport.sendEmail = { def ecArg, String templateId, String to, Map params -> throw new IllegalStateException("smtp down") }
        Map login = anon("login#Session", [username: USERNAME, password: PASSWORD]).out
        assertTrue(login.authenticated as boolean)
        assertNotNull(login.authToken)
        assertNotNull(login.deviceToken)
    }

    // ---- CLI ----

    @Test
    @DisplayName("every approved CLI sign-in emails the approver, known host or not; a denied one sends nothing")
    void everyCliApprovalSends() {
        group(USER_ID, "DARPAN_ADMIN")
        [1, 2].each {
            String userCode = startCli("kd-laptop", "TENANT")
            assertEquals([], signedInCall(USERNAME, "facade.CliAuthFacadeServices.approve#CliLogin", [userCode: userCode]).errors)
        }
        List emails = sent.findAll { it.templateId == KnownDeviceSupport.TEMPLATE_CLI_SIGN_IN }
        assertEquals(2, emails.size(), "the host label is the CLI's own word, so a known one hides nothing")
        assertEquals("${USERNAME}@example.com".toString(), emails[0].to)
        assertEquals("kd-laptop", emails[0].params.hostLabel)
        assertEquals("darpan", emails[0].params.cliName)
        assertNotNull(emails[0].params.ip)
        assertNotNull(emails[0].params.at)

        String denied = startCli("kd-other", "TENANT")
        assertEquals([], signedInCall(USERNAME, "facade.CliAuthFacadeServices.deny#CliLogin", [userCode: denied]).errors)
        assertEquals(2, sent.count { it.templateId == KnownDeviceSupport.TEMPLATE_CLI_SIGN_IN })
    }

    @Test
    @DisplayName("an approved darpan-admin sign-in says darpan-admin")
    void adminCliApprovalNamesDarpanAdmin() {
        String secret = enrol(SUPER_USERNAME)
        sent.clear()
        String userCode = startCli("kd-admin-box", "ADMIN")
        assertEquals([], signedInCall(SUPER_USERNAME, "facade.CliAuthFacadeServices.approve#CliLogin",
                [userCode: userCode, code: code(secret)]).errors)
        List emails = sent.findAll { it.templateId == KnownDeviceSupport.TEMPLATE_CLI_SIGN_IN }
        assertEquals(1, emails.size())
        assertEquals("darpan-admin", emails[0].params.cliName)
        assertEquals("kd-admin-box", emails[0].params.hostLabel)
    }

    // ---- helpers ----

    /** login#Session with the right password and token (null: none sent); the token handed back. */
    private String signIn(String username, String token) {
        Map params = [username: username, password: PASSWORD]
        if (token != null) params.deviceToken = token
        Map login = anon("login#Session", params)
        assertEquals([], login.errors)
        assertTrue(login.out.authenticated as boolean, "${login}")
        return login.out.deviceToken
    }

    private String enrol(String username) {
        Map begun = signedIn(username, "begin#TwoFactorSetup", [currentPassword: PASSWORD])
        assertEquals([], begun.errors)
        Map confirmed = signedIn(username, "confirm#TwoFactorSetup", [code: code(begun.out.secret as String)], false)
        assertEquals([], confirmed.errors)
        ec.user.logoutUser()
        return begun.out.secret
    }

    private String startCli(String hostLabel, String scope) {
        ec.user.logoutUser()
        Map started = ec.service.sync().name("facade.CliAuthFacadeServices.start#CliLogin")
                .parameters([hostLabel: hostLabel, scope: scope]).call()
        ec.message.clearAll()
        return started.userCode
    }

    private List<Map> newDeviceEmails() {
        return sent.findAll { it.templateId == KnownDeviceSupport.TEMPLATE_NEW_DEVICE }
    }

    private List devices(String userId) {
        return ec.entity.find(KnownDeviceSupport.ENTITY).condition("userId", userId).disableAuthz().useCache(false).list()
    }

    private void backdate(String userId, String token, int days) {
        def row = ec.entity.find(KnownDeviceSupport.ENTITY).condition("userId", userId)
                .condition("deviceTokenHash", AuthPrimitives.sha256Hex(token)).disableAuthz().useCache(false).one()
        Timestamp then = new Timestamp(ec.user.nowTimestamp.time - days * DAY)
        row.firstSeenDate = then
        row.lastSeenDate = then
        row.update()
    }
}
