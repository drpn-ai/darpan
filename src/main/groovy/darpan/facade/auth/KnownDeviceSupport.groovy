package darpan.facade.auth

import darpan.facade.common.TenantScopedFinder
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-459 — the new-device sign-in email (browser) and the CLI sign-in email (every approval).
 *
 * <p>Browser: the client keeps a random device token (localStorage, never a cookie: SM and local run bearer auth, whose
 * calls send no cookies) and sends it as deviceToken with each sign-in call. Once a sign-in is complete (a key issued),
 * noteSignIn looks the token up for that person in darpan.auth.KnownDevice. Not on file, or unused for 365 days: the
 * new-device email goes, and the device is recorded. A person with no device on file at all is recorded silently, so the
 * deploy sends nobody an email and neither does a brand-new account's first sign-in. The token is per browser, not per
 * person: a known token is handed back as it came, and one new for this person is kept too, so a shared browser keeps one.
 *
 * <p>CLI: noteCliApproval emails the approver on every approve#CliLogin. The host label is the CLI's own word (an attacker
 * running a device-code phish sets it to match), so it decides nothing; the start request's IP is the real address.
 *
 * <p>Neither may fail or slow a sign-in: the device write runs in its own transaction, mail goes async through
 * PasswordResetSupport.sendEmail (the seam tests record), and any failure is logged and swallowed.
 */
class KnownDeviceSupport {
    private static final Logger logger = LoggerFactory.getLogger(KnownDeviceSupport.class)

    static final String ENTITY = "darpan.auth.KnownDevice"
    static final String TEMPLATE_NEW_DEVICE = "DARPAN_NEW_DEVICE_SIGN_IN"
    static final String TEMPLATE_CLI_SIGN_IN = "DARPAN_CLI_SIGN_IN"
    static final int MAX_DEVICES = 20
    static final long STALE_MILLIS = 365L * 24L * 3600L * 1000L
    static final int USER_AGENT_MAX = 255
    static final String UNKNOWN_IP = "an address Darpan could not read"

    static final String METHOD_PASSWORD = "PASSWORD"
    static final String METHOD_APP_CODE = "APP_CODE"
    static final String METHOD_RECOVERY_CODE = "RECOVERY_CODE"
    static final String METHOD_PASSKEY_SECOND = "PASSKEY_SECOND"
    static final String METHOD_APP_SETUP = "APP_SETUP"
    static final String METHOD_PASSKEY_SETUP = "PASSKEY_SETUP"
    static final String METHOD_PASSKEY = "PASSKEY"

    /** How the person signed in, as the email says it ("... signed in with ${method}"). */
    private static final Map<String, String> METHOD_LABELS = [
            (METHOD_PASSWORD)      : "your password",
            (METHOD_APP_CODE)      : "your password and an authenticator app code",
            (METHOD_RECOVERY_CODE) : "your password and a recovery code",
            (METHOD_PASSKEY_SECOND): "your password and a passkey",
            (METHOD_APP_SETUP)     : "your password and a newly set up authenticator app",
            (METHOD_PASSKEY_SETUP) : "your password and a newly added passkey",
            (METHOD_PASSKEY)       : "a passkey",
    ].asImmutable()

    private static final String TOKEN_PATTERN = /^[A-Za-z0-9_-]{43}$/

    /**
     * After a sign-in call: when result is a completed sign-in (authenticated, with the signed-in person), record the
     * device and send the new-device email if it is new for that person. Returns the token the client keeps (the one sent
     * when usable, else a new one), or null when result is no sign-in (a refusal, a challenge still waiting).
     */
    static String noteSignIn(def ec, Map result, Object deviceToken, String method) {
        if (result?.authenticated != true) return null
        String userId = normalize(((Map) result.sessionInfo)?.userId) ?: normalize(ec?.user?.userId)
        if (!userId) return null
        String token = usableToken(deviceToken) ?: AuthPrimitives.newToken()
        try {
            String userAgent = requestUserAgent(ec)
            String ip = AuthPrimitives.recordedIp(ec.user.clientIp as String)
            boolean send = (boolean) ec.transaction.runRequireNew(null, "Could not record a sign-in device", {
                record(ec, userId, AuthPrimitives.sha256Hex(token), userAgent, ip)
            })
            if (send) {
                TwoFactorRecords.notify(ec, userId, TEMPLATE_NEW_DEVICE,
                        [device: describeAgent(userAgent), ip: ip ?: UNKNOWN_IP, method: methodLabel(method)])
            }
        } catch (Exception e) {
            logger.warn("Could not note the sign-in device of userId {}: {}", userId, e.message)
        }
        return token
    }

    /** approve#CliLogin, once the request is APPROVED: the CLI sign-in email to the approver (always: see the class note). */
    static void noteCliApproval(def ec, def deviceRow) {
        String userId = normalize(ec?.user?.userId)
        if (!userId || deviceRow == null) return
        try {
            String ip = normalize(deviceRow.requestIp)
            TwoFactorRecords.notify(ec, userId, TEMPLATE_CLI_SIGN_IN, [
                    hostLabel: normalize(deviceRow.hostLabel) ?: "a computer with no name",
                    ip       : (ip && ip != CliAuthSupport.UNKNOWN_ADDRESS) ? ip : UNKNOWN_IP,
                    cliName  : deviceRow.scopeId == "ADMIN" ? "darpan-admin" : "darpan"])
        } catch (Exception e) {
            logger.warn("Could not send the CLI sign-in notice to userId {}: {}", userId, e.message)
        }
    }

    /**
     * Records (or refreshes) the person's device; true when the new-device email should go: the device was not on file
     * or stale, and the person had another device on file (so not their first). Keeps MAX_DEVICES by lastSeenDate.
     */
    private static boolean record(def ec, String userId, String hash, String userAgent, String ip) {
        Timestamp now = ec.user.nowTimestamp
        List rows = find(ec, "the person's known sign-in devices").condition("userId", userId)
                .orderBy("-lastSeenDate").useCache(false).list()
        def row = rows.find { it.deviceTokenHash == hash }
        boolean known = row != null && row.lastSeenDate instanceof Timestamp &&
                now.time - ((Timestamp) row.lastSeenDate).time < STALE_MILLIS
        boolean firstDevice = rows.isEmpty()
        String agent = userAgent ? userAgent.take(USER_AGENT_MAX) : null
        if (row == null) {
            row = ec.entity.makeValue(ENTITY).setAll([userId: userId, deviceTokenHash: hash, firstSeenDate: now])
        } else if (!known) {
            row.firstSeenDate = now
        }
        row.setAll([lastSeenDate: now, userAgent: agent, lastIp: ip])
        row.createOrUpdate()
        rows.findAll { !it.is(row) }.drop(MAX_DEVICES - 1).each { it.delete() }
        return !known && !firstDevice
    }

    // ---- pure ----

    /** The token when it is one this server could have minted (43 base64url characters), else null. */
    static String usableToken(Object deviceToken) {
        String value = normalize(deviceToken)
        return value && value ==~ TOKEN_PATTERN ? value : null
    }

    static String methodLabel(String method) {
        return METHOD_LABELS[method] ?: METHOD_LABELS[METHOD_PASSWORD]
    }

    /** verify#SignInCode's method, from which answer was sent. */
    static String secondStepMethod(Object code, Object recoveryCode, Object passkeyAssertion) {
        if (normalize(passkeyAssertion)) return METHOD_PASSKEY_SECOND
        if (normalize(recoveryCode)) return METHOD_RECOVERY_CODE
        return METHOD_APP_CODE
    }

    /** "Chrome on macOS", "Safari on iPhone", "Firefox", "a browser on Windows" or "a browser": a rough reading, for a person
     *  to recognise their own device by, never for a decision. */
    static String describeAgent(String userAgent) {
        String ua = userAgent ?: ""
        String browser = ua.contains("Edg/") ? "Edge"
                : ua.contains("OPR/") ? "Opera"
                : (ua.contains("Firefox/") || ua.contains("FxiOS/")) ? "Firefox"
                : (ua.contains("Chrome/") || ua.contains("CriOS/")) ? "Chrome"
                : (ua.contains("Safari/") && ua.contains("Version/")) ? "Safari"
                : null
        String system = ua.contains("iPhone") ? "iPhone"
                : ua.contains("iPad") ? "iPad"
                : ua.contains("Android") ? "Android"
                : ua.contains("CrOS") ? "ChromeOS"
                : ua.contains("Windows") ? "Windows"
                : ua.contains("Mac OS X") ? "macOS"
                : ua.contains("Linux") ? "Linux"
                : null
        if (browser && system) return "${browser} on ${system}".toString()
        if (browser) return browser
        if (system) return "a browser on ${system}".toString()
        return "a browser"
    }

    // ---- reads ----

    private static String requestUserAgent(def ec) {
        try {
            return normalize(ec?.web?.request?.getHeader("User-Agent"))
        } catch (Exception ignored) {
            return null
        }
    }

    private static def find(def ec, String reason) {
        return TenantScopedFinder.findGlobalUnscoped(ec, ENTITY, "self-scoped auth: ${reason}".toString())
    }
}
