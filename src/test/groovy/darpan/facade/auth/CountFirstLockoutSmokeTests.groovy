package darpan.facade.auth

import darpan.facade.auth.support.TwoFactorTestSupport
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.Moqui
import org.moqui.impl.util.MoquiShiroRealm

import java.sql.Timestamp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import static org.junit.jupiter.api.Assertions.*

/**
 * DAR-BE-399 (security; Aditi 2026-11-29 10:04: true fail-closed). Every check of a guessable secret (a password at
 * sign-in, the signed-in person's own password, an authenticator code, a recovery code) counts the attempt BEFORE it
 * compares the guess, in a transaction of its own, and a match takes its count back. So a count that cannot be written
 * (a lock wait, a database error) refuses the attempt, the right answer included: no guess is ever checked uncounted.
 * An attempt at an account whose lockout is already in effect is refused without being compared, so a burst of parallel
 * guesses gets at most max-failures + 1 compared per lockout, as one guess at a time always did.
 *
 * Here the count is blocked the way production would block it: another transaction holds the person's UserAccount row
 * (H2's lock_timeout, 30 s, then gives up). A passkey is no guess (a signature) and counts nothing, as before.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CountFirstLockoutSmokeTests extends TwoFactorTestSupport {
    private static final String USER_ID = "CF_USER"
    private static final String USERNAME = "cf.user"
    private static final String PASSWORD = "Cf-passw0rd-one!"
    private static final String WRONG = "Cf-not-the-passw0rd!"
    /** MoquiDefaultConf's login max-failures: the (max+1)-th failure locks. */
    private static final int MAX_FAILURES = 3

    CountFirstLockoutSmokeTests() {
        super(PASSWORD)
    }

    @BeforeAll
    void setup() {
        boot("count-first-lockout")
    }

    @BeforeEach
    void freshPerson() {
        upsertAccount(USER_ID, USERNAME)
        ec.message.clearAll()
    }

    @Test
    @DisplayName("a check whose count cannot be written is refused, the right answer included (password, code, recovery code, sign-in)")
    void aCheckWhoseCountCannotBeWrittenIsRefused() {
        Map enrolled = enrol()
        String rightCode = code(enrolled.secret as String)
        String token = challenge(USERNAME)
        Long stepBefore = TwoFactorSupport.activeApp(ec, USER_ID).lastUsedTimeStep as Long

        Map<String, Object> outcomes = whileTheAccountRowIsHeld {
            inParallel([
                    ownPassword : {
                        assertTrue(Moqui.executionContext.user.internalLoginUser(USERNAME))
                        AuthFacadeSupport.ownPasswordMatches(Moqui.executionContext, PASSWORD)
                    },
                    code        : {
                        def tec = Moqui.executionContext
                        // As verify#SignInCode and the fresh proof call it: inside a service, whose records an anonymous
                        // caller may write.
                        tec.artifactExecution.disableAuthz()
                        tec.transaction.runRequireNew(null, "test: a right code", { TwoFactorSupport.consumeTotp(tec, USER_ID, rightCode) })
                    },
                    recoveryCode: {
                        Map verified = Moqui.executionContext.service.sync().name("facade.AuthFacadeServices.verify#SignInCode")
                                .parameters([challengeToken: token, recoveryCode: enrolled.recoveryCodes[0]]).call() ?: [:]
                        verified.authenticated == true
                    },
                    signIn      : { Moqui.executionContext.user.loginUser(USERNAME, PASSWORD) },
            ])
        }

        assertEquals(false, outcomes.ownPassword, "the right current password, uncounted, is refused")
        assertEquals(false, outcomes.code, "the right authenticator code, uncounted, is refused")
        assertEquals(false, outcomes.recoveryCode, "the right recovery code, uncounted, is refused")
        assertEquals(false, outcomes.signIn, "the right password at sign-in, uncounted, is refused")
        assertEquals(0, failures(), "nothing was counted: the count could not be written")
        assertEquals(stepBefore, TwoFactorSupport.activeApp(ec, USER_ID).lastUsedTimeStep, "the refused right code was not used up")
        assertEquals(10L, ec.entity.find(TwoFactorRecords.RECOVERY).condition("userId", USER_ID).condition("usedDate", null)
                .disableAuthz().useCache(false).count(), "nor the refused recovery code")
    }

    @Test
    @DisplayName("the attempt that starts a lockout is still checked; a right one takes its count and that lockout back, a later one is refused uncompared")
    void theAttemptThatStartsALockoutIsCheckedAndARightOneTakesItBack() {
        signInAs()
        MAX_FAILURES.times { assertFalse(AuthFacadeSupport.ownPasswordMatches(ec, WRONG)) }
        assertEquals(MAX_FAILURES, failures())

        assertTrue(AuthFacadeSupport.ownPasswordMatches(ec, PASSWORD), "the (max+1)-th attempt is compared, as before")
        assertEquals(MAX_FAILURES, failures(), "a match takes its own count back")
        assertEquals("N", account(USER_ID).disabled, "and the lockout its count started")

        assertFalse(AuthFacadeSupport.ownPasswordMatches(ec, WRONG))
        assertEquals("Y", account(USER_ID).disabled, "the (max+1)-th failure locks")
        assertFalse(AuthFacadeSupport.ownPasswordMatches(ec, PASSWORD), "a lockout in effect refuses the right password")
        assertEquals(MAX_FAILURES + 2, failures(), "and counts it: it was an attempt")
    }

    @Test
    @DisplayName("a right password the sign-in refuses for another reason (password change required) counts nothing")
    void aRightPasswordRefusedForAnotherReasonCountsNothing() {
        ec.entity.find("moqui.security.UserAccount").condition("userId", USER_ID).disableAuthz().updateAll([requirePasswordChange: "Y"])
        (MAX_FAILURES + 2).times {
            ec.message.clearAll()
            assertFalse(ec.user.loginUser(USERNAME, PASSWORD))
            assertTrue(ec.message.errors.any { it.contains("[PWDCHG]") }, "${ec.message.errors}")
        }
        ec.message.clearAll()
        assertEquals(0, failures(), "each attempt's count was taken back when its password matched")
        assertEquals("N", account(USER_ID).disabled)
    }

    @Test
    @DisplayName("parallel wrong guesses at sign-in: every one is counted, and at most max-failures + 1 are compared")
    void parallelSignInGuessesAreCountedFirstAndBounded() {
        Assumptions.assumeTrue(MoquiShiroRealm.declaredMethods.any { it.name == "countLoginAttempt" },
                "this framework's realm compares before it counts (drpn-ai/moqui-framework before DAR-BE-399)")
        int guesses = 12
        Map<String, Object> outcomes = inParallel((1..guesses).collectEntries { int i ->
            [("g${i}".toString()): {
                def tec = Moqui.executionContext
                tec.user.loginUser(USERNAME, WRONG)
                tec.message.errors.join(" | ")
            }]
        } as Map<String, Closure>)

        int compared = outcomes.values().count { it.toString().contains("Password incorrect") } as int
        assertEquals(guesses, failures(), "every guess was counted: ${outcomes}")
        assertTrue(compared <= MAX_FAILURES + 1, "${compared} guesses were compared, past max-failures + 1: ${outcomes}")
        assertEquals("Y", account(USER_ID).disabled)
    }

    @Test
    @DisplayName("a password set that does not ask to enable the account keeps a lockout in effect (update#PasswordInternal)")
    void aPasswordSetKeepsALockoutItDidNotAskToLift() {
        def disabledParameter = ec.ecfi.serviceFacade.getServiceDefinition("org.moqui.impl.UserServices.update#PasswordInternal")
                .serviceNode.first("in-parameters").children("parameter").find { it.attribute("name") == "disabled" }
        Assumptions.assumeTrue(disabledParameter?.attribute("default-value") == null,
                "this framework writes disabled = N on every password set (drpn-ai/moqui-framework before DAR-BE-399)")
        // Every password set ends in update#PasswordInternal. It wrote disabled = N unless told otherwise, so a lockout a
        // burst of guesses started while change#ExpiredPassword hashed was wiped by the change, unseen by the read that
        // follows it; an admin reset re-enabled a user an admin had disabled.
        Timestamp lockedAt = ec.user.nowTimestamp
        ec.entity.find("moqui.security.UserAccount").condition("userId", USER_ID).disableAuthz()
                .updateAll([disabled: "Y", disabledDateTime: lockedAt, successiveFailedLogins: MAX_FAILURES + 1])

        Map kept = setPassword("Cf-passw0rd-two!", [:])
        assertEquals(true, kept.updateSuccessful, "${ec.message.errors}")
        assertEquals("Y", account(USER_ID).disabled, "the lockout stands")
        assertEquals(lockedAt.time, (account(USER_ID).disabledDateTime as Timestamp).time)

        Map enabled = setPassword("Cf-passw0rd-three!", [disabled: "N"])
        assertEquals(true, enabled.updateSuccessful, "${ec.message.errors}")
        assertEquals("N", account(USER_ID).disabled, "a caller that asks to enable still does (the password reset)")
    }

    // ---- helpers ----

    private Map setPassword(String password, Map extra) {
        ec.message.clearAll()
        return ec.service.sync().name("org.moqui.impl.UserServices.update#PasswordInternal")
                .parameters([userId: USER_ID, newPassword: password, newPasswordVerify: password] + extra).disableAuthz().call()
    }

    private int failures() {
        return (account(USER_ID).successiveFailedLogins ?: 0) as int
    }

    private void signInAs() {
        ec.user.logoutUser()
        assertTrue(ec.user.internalLoginUser(USERNAME))
    }

    /** Two-factor on with an authenticator app: [secret, recoveryCodes]. */
    private Map enrol() {
        Map begun = signedIn(USERNAME, "begin#TwoFactorSetup", [currentPassword: PASSWORD])
        assertEquals([], begun.errors)
        Map confirmed = signedIn(USERNAME, "confirm#TwoFactorSetup", [code: code(begun.out.secret as String)], false)
        assertEquals([], confirmed.errors)
        ec.user.logoutUser()
        return [secret: begun.out.secret, recoveryCodes: confirmed.out.recoveryCodes]
    }

    /** Runs work while another transaction holds the person's UserAccount row for update, so a count waits on it. */
    private <T> T whileTheAccountRowIsHeld(Closure<T> work) {
        CountDownLatch held = new CountDownLatch(1)
        CountDownLatch release = new CountDownLatch(1)
        List<Throwable> holderFailure = Collections.synchronizedList([])
        Thread holder = Thread.start {
            def hec = Moqui.executionContext
            try {
                hec.transaction.runUseOrBegin(300, "test: hold the account row", {
                    hec.entity.find("moqui.security.UserAccount").condition("userId", USER_ID).forUpdate(true)
                            .useCache(false).disableAuthz().one()
                    held.countDown()
                    release.await(240, TimeUnit.SECONDS)
                })
            } catch (Throwable t) {
                holderFailure << t
                held.countDown()
            } finally {
                hec.destroy()
            }
        }
        assertTrue(held.await(30, TimeUnit.SECONDS), "the row was never held")
        assertEquals([], holderFailure)
        try {
            return work.call()
        } finally {
            release.countDown()
            holder.join(60_000L)
        }
    }

    /** Each closure on its own thread and ExecutionContext, started together: name -> its result (or the Throwable). */
    private static Map<String, Object> inParallel(Map<String, Closure> work) {
        CountDownLatch start = new CountDownLatch(1)
        Map<String, Object> results = Collections.synchronizedMap([:])
        List<Thread> threads = work.collect { String name, Closure body ->
            Thread.start {
                def tec = Moqui.executionContext
                try {
                    start.await()
                    results[name] = body.call()
                } catch (Throwable t) {
                    results[name] = t
                } finally {
                    tec.destroy()
                }
            }
        }
        start.countDown()
        threads*.join(120_000L)
        return results
    }
}
