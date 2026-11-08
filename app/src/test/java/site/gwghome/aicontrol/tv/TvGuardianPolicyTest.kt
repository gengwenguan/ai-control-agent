package site.gwghome.aicontrol.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvGuardianPolicyTest {
    private fun policy() = TvGuardianPolicy(
        requiredFailures = 2,
        healthyIntervalMillis = 60,
        confirmationIntervalMillis = 30,
        retryDelaysMillis = longArrayOf(30, 60, 120, 240),
    )

    @Test
    fun requiresTwoConsecutiveFailuresBeforeRecovery() {
        val policy = policy()

        val first = policy.onUnhealthy()
        assertFalse(first.recoverNow)
        assertEquals(30, first.delayMillis)
        assertEquals(1, policy.consecutiveFailures)

        val second = policy.onUnhealthy()
        assertTrue(second.recoverNow)
        assertEquals(0, second.delayMillis)
        assertEquals(2, policy.consecutiveFailures)
    }

    @Test
    fun healthyCheckClearsFailureHistory() {
        val policy = policy()
        policy.onUnhealthy()
        policy.onUnhealthy()
        policy.onRecoveryFailed()

        val decision = policy.onHealthy()

        assertFalse(decision.recoverNow)
        assertEquals(60, decision.delayMillis)
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(0, policy.recoveryFailures)
    }

    @Test
    fun recoveryFailuresUseBoundedBackoff() {
        val policy = policy()
        policy.onUnhealthy()
        policy.onUnhealthy()

        assertEquals(30, policy.onRecoveryFailed().delayMillis)
        assertEquals(60, policy.onRecoveryFailed().delayMillis)
        assertEquals(120, policy.onRecoveryFailed().delayMillis)
        assertEquals(240, policy.onRecoveryFailed().delayMillis)
        assertEquals(240, policy.onRecoveryFailed().delayMillis)
        assertEquals(5, policy.recoveryFailures)
    }

    @Test
    fun recoverySuccessReturnsToHealthyInterval() {
        val policy = policy()
        policy.onUnhealthy()
        policy.onUnhealthy()
        policy.onRecoveryFailed()

        val decision = policy.onRecoverySucceeded()

        assertFalse(decision.recoverNow)
        assertEquals(60, decision.delayMillis)
        assertEquals(0, policy.consecutiveFailures)
        assertEquals(0, policy.recoveryFailures)
    }
}
