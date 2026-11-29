package darpan.reconciliation.automation

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * S99-232 part 2 (OC249, S06 Q4): two quick "retry from extracts" on one failed window both passed every check and ran
 * twice. A replay now takes a claim on its execution first: a second one while it is held is refused in words. A replay
 * that is refused or never submitted gives the claim back at once; a submitted one holds it for the lease.
 */
class ReplayClaimTests {

    private static final long T0 = 1_000_000L

    @AfterEach
    void reset() { AutomationScheduler.resetForTests() }

    @Test
    void aSecondReplayOfTheSameWindowIsRefusedWhileTheFirstHoldsItsClaim() {
        assertTrue(AutomationScheduler.claimReplay("EX1", T0))
        assertFalse(AutomationScheduler.claimReplay("EX1", T0 + 1_000L), "a double click")
        assertTrue(AutomationScheduler.claimReplay("EX2", T0 + 1_000L), "another window is its own claim")
        assertFalse(AutomationScheduler.claimReplay("EX1", T0 + AutomationScheduler.REPLAY_CLAIM_LEASE_MILLIS - 1L))
        assertTrue(AutomationScheduler.claimReplay("EX1", T0 + AutomationScheduler.REPLAY_CLAIM_LEASE_MILLIS), "the lease ran out")
    }

    @Test
    void aReleasedClaimCanBeTakenAgainAtOnce() {
        assertTrue(AutomationScheduler.claimReplay("EX1", T0))
        AutomationScheduler.releaseReplay("EX1")
        assertTrue(AutomationScheduler.claimReplay("EX1", T0 + 1L), "a refused or unsubmitted replay gave it back")
    }

    @Test
    void resetForTestsClearsEveryClaim() {
        assertTrue(AutomationScheduler.claimReplay("EX1", T0))
        AutomationScheduler.resetForTests()
        assertTrue(AutomationScheduler.claimReplay("EX1", T0 + 1L))
    }
}
