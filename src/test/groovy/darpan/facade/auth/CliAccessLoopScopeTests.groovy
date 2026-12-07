package darpan.facade.auth

import org.junit.jupiter.api.Test

import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.*

/** DAR-OPS-034: a LOOP-scope key (a self-starting loop, issued by a super admin) lives 90 days and skips interactive two-factor. Pure. */
class CliAccessLoopScopeTests {
    private static final long DAY = 86_400_000L
    private static Timestamp ago(long ms) { new Timestamp(System.currentTimeMillis() - ms) }

    @Test void "a loop sign-in lasts 90 days"() {
        assertFalse(CliAccess.signInExpired(ago(89 * DAY), CliAccess.LOOP_SCOPE))
        assertTrue(CliAccess.signInExpired(ago(90 * DAY), CliAccess.LOOP_SCOPE))
    }

    @Test void "a loop key is issued for 90 days, an admin key for 12 hours, others by the user's grants"() {
        assertEquals(90 * 86_400, CliAccess.fixedLifetimeSeconds(CliAccess.LOOP_SCOPE))
        assertEquals(12 * 3_600, CliAccess.fixedLifetimeSeconds(CliAccess.ADMIN_SCOPE))
        assertNull(CliAccess.fixedLifetimeSeconds(null))
    }

    @Test void "two-factor applies to every scope but LOOP"() {
        assertFalse(CliAccess.twoFactorApplies(CliAccess.LOOP_SCOPE))
        assertTrue(CliAccess.twoFactorApplies(CliAccess.ADMIN_SCOPE))
        assertTrue(CliAccess.twoFactorApplies(null))
    }
}
