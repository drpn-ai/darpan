package darpan.facade.auth

import darpan.common.Digests
import darpan.common.MessageScope
import groovy.transform.CompileDynamic
import groovy.transform.CompileStatic
import org.apache.commons.validator.routines.InetAddressValidator
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.security.SecureRandom
import java.sql.Timestamp

/**
 * The small pieces every sign-in path shares (two-factor and passkeys, password reset, CLI sign-in): a random token, the
 * SHA-256 a token is stored as, base64url, the client IP as a record keeps it, and the floor a refusal is held to.
 */
@CompileStatic
class AuthPrimitives {
    private static final Logger logger = LoggerFactory.getLogger(AuthPrimitives.class)
    private static final SecureRandom random = new SecureRandom()

    static final int TOKEN_BYTES = 32
    /** The longest text form of an IP address (IPv6 with an embedded IPv4 part). */
    static final int MAX_IP_LENGTH = 45

    /** TOKEN_BYTES random bytes, base64url without padding (43 characters). Only its hash is ever stored. */
    static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES]
        random.nextBytes(bytes)
        return b64url(bytes)
    }

    /** SHA-256, hex. Enough for a value with 80 or more random bits: nothing to guess, so no slow hash is needed. */
    static String sha256Hex(String value) {
        return Digests.sha256Hex(value)
    }

    static String sha256Hex(byte[] value) {
        return Digests.sha256Hex(value)
    }

    static String b64url(byte[] bytes) {
        return Base64.urlEncoder.withoutPadding().encodeToString(bytes)
    }

    static byte[] b64urlDecode(String value) {
        return Base64.urlDecoder.decode(value)
    }

    /**
     * The client IP as a record stores it: an IPv4 or IPv6 literal, else null. It comes from a proxy header, so it is
     * checked rather than trusted to fit a column: an oversized or made-up value would otherwise fail the insert (and the
     * step with it) or put text that is no address on the record.
     */
    static String recordedIp(String clientIp) {
        String ip = clientIp?.trim()
        if (!ip || ip.length() > MAX_IP_LENGTH) return null
        return InetAddressValidator.getInstance().isValid(ip) ? ip : null
    }

    /**
     * DAR-BE-399: one sign-in attempt at a guessable secret, counted BEFORE its guess is compared (countAttempt). Aditi
     * 2026-11-29: a count that cannot be written refuses the attempt, the right answer included (true fail-closed).
     */
    static final class Attempt {
        final String userId
        /** False when the count was not written: the attempt is refused. */
        final boolean counted
        /** Whether the account took sign-ins before this attempt (no lockout in effect, not disabled or terminated). */
        final boolean open
        /** When this attempt's count started a lockout (it is still compared: the (max+1)-th always was), else null. */
        final Timestamp lockedAt

        Attempt(String userId, boolean counted, boolean open, Timestamp lockedAt) {
            this.userId = userId
            this.counted = counted
            this.open = open
            this.lockedAt = lockedAt
        }

        /** Counted, and the account was open: the guess may be compared. */
        boolean mayCheck() { return counted && open }
    }

    private static final String INCREMENT = "org.moqui.impl.UserServices.increment#UserAccountFailedLogins"

    /**
     * DAR-BE-399: counts one attempt for the person before its guess is compared, in a transaction of its own (so it stands
     * when the caller's refusal rolls back): the framework's increment#UserAccountFailedLogins (its lock rule: the
     * (max-failures+1)-th count locks, and locks again once a lockout has run out), with the row read under its lock just
     * before and after, so it is known whether the account was open and whether this count started a lockout. A count that
     * cannot be written is logged at ERROR (Darpan's error email keeps ERROR) and comes back uncounted: the caller refuses.
     *
     * A failed service call does not throw in Moqui: it adds its exception text to ec.message. So the work is isolated
     * (MessageScope): the counter's errors (database text) never reach the caller's reply, and the caller's own messages
     * come back as they were.
     */
    @CompileDynamic
    static Attempt countAttempt(def ec, String userId) {
        if (!userId) return new Attempt(userId, false, false, null)
        Object result = MessageScope.isolated(ec) {
            try {
                return ec.transaction.runRequireNew(null, "Could not count a sign-in attempt", {
                    def before = accountForUpdate(ec, userId)
                    if (before == null) throw new IllegalStateException("no account")
                    boolean open = CliAuthSupport.canSignIn(ec, before)
                    Timestamp lockBefore = (Timestamp) before.disabledDateTime
                    ec.service.sync().name(INCREMENT).parameters([userId: userId]).call()
                    if (ec.message.hasError()) throw new IllegalStateException(ec.message.errors.join("; ") as String)
                    def after = accountForUpdate(ec, userId)
                    Timestamp lockAfter = (Timestamp) after?.disabledDateTime
                    boolean started = "Y" == after?.disabled && lockAfter != null && lockAfter.time != lockBefore?.time
                    return new Attempt(userId, true, open, started ? lockAfter : null)
                })
            } catch (Exception e) {
                return e.message ?: e.class.simpleName
            }
        }
        if (result instanceof Attempt) return (Attempt) result
        logger.error("A sign-in attempt for userId {} could not be counted, so it was refused: {}", userId, result)
        return new Attempt(userId, false, false, null)
    }

    /**
     * DAR-BE-399: a guess that matched takes its attempt's count back, and the lockout that count started, in a transaction
     * of its own (the caller holds no lock on the account row). True when the match may stand. False, refusing the match,
     * when a lockout another attempt started is in effect (the count stays: the attempt was made), or when the refund could
     * not be written (logged at ERROR).
     */
    @CompileDynamic
    static boolean settleMatch(def ec, Attempt attempt) {
        Object result = MessageScope.isolated(ec) {
            try {
                return ec.transaction.runRequireNew(null, "Could not settle a sign-in attempt", {
                    return settleMatchOn(ec, accountForUpdate(ec, attempt.userId), attempt)
                })
            } catch (Exception e) {
                return e.message ?: e.class.simpleName
            }
        }
        if (result instanceof Boolean) return (boolean) result
        logger.error("A matched sign-in for userId {} could not take its count back, so it was refused: {}", attempt.userId, result)
        return false
    }

    /**
     * settleMatch on the account row the caller already holds under its lock, in the caller's transaction (a forced password
     * change: the new password and the refund commit or roll back together). Throws when the refund is not written.
     * A refusal comes back before anything is written.
     */
    @CompileDynamic
    static boolean settleMatchOn(def ec, def account, Attempt attempt) {
        if (account == null) return false
        Timestamp since = (Timestamp) account.disabledDateTime
        boolean ownLockout = attempt.lockedAt != null && since != null && since.time == attempt.lockedAt.time
        if (!ownLockout && PasswordResetSupport.lockedOut(ec, account)) return false
        account.successiveFailedLogins = Math.max(0, ((account.successiveFailedLogins ?: 0) as int) - 1)
        if (ownLockout) {
            account.disabled = "N"
            account.disabledDateTime = null
        }
        account.update()
        return true
    }

    @CompileDynamic
    private static def accountForUpdate(def ec, String userId) {
        return TwoFactorRecords.find(ec, "moqui.security.UserAccount", "self-scoped auth: the person's account, locked to count a sign-in attempt")
                .condition("userId", userId).forUpdate(true).useCache(false).one()
    }

    /**
     * Holds a refusal open until floorMillis after startedNanos, so how fast it came back says nothing about which branch
     * ran. Overshooting is not an error, but it means the masking stopped working, so it is logged: a silent regression
     * here looks exactly like a working defence.
     */
    static void holdToFloor(long startedNanos, long floorMillis, String what) {
        long elapsedMillis = Math.floorDiv(System.nanoTime() - startedNanos, 1_000_000L)
        long remainingMillis = floorMillis - elapsedMillis
        if (remainingMillis <= 0) {
            logger.warn("{} took {}ms, past its {}ms floor: replies may be told apart by timing", what, elapsedMillis, floorMillis)
            return
        }
        try {
            Thread.sleep(remainingMillis)
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt()
        }
    }
}
