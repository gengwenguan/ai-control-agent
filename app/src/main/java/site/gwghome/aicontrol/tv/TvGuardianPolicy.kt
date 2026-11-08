package site.gwghome.aicontrol.tv

data class TvGuardianDecision(
    val recoverNow: Boolean,
    val delayMillis: Long,
)

class TvGuardianPolicy(
    val requiredFailures: Int = 2,
    private val healthyIntervalMillis: Long = 60_000L,
    private val confirmationIntervalMillis: Long = 30_000L,
    retryDelaysMillis: LongArray = longArrayOf(30_000L, 60_000L, 120_000L, 240_000L),
) {
    private val retryDelays = retryDelaysMillis.copyOf()

    var consecutiveFailures: Int = 0
        private set
    var recoveryFailures: Int = 0
        private set

    init {
        require(requiredFailures >= 2)
        require(healthyIntervalMillis > 0)
        require(confirmationIntervalMillis > 0)
        require(retryDelays.isNotEmpty() && retryDelays.all { it > 0 })
    }

    fun reset() {
        consecutiveFailures = 0
        recoveryFailures = 0
    }

    fun onHealthy(): TvGuardianDecision {
        reset()
        return TvGuardianDecision(recoverNow = false, delayMillis = healthyIntervalMillis)
    }

    fun onUnhealthy(): TvGuardianDecision {
        consecutiveFailures++
        return if (consecutiveFailures >= requiredFailures) {
            TvGuardianDecision(recoverNow = true, delayMillis = 0)
        } else {
            TvGuardianDecision(recoverNow = false, delayMillis = confirmationIntervalMillis)
        }
    }

    fun onRecoverySucceeded(): TvGuardianDecision = onHealthy()

    fun onRecoveryFailed(): TvGuardianDecision {
        consecutiveFailures = maxOf(consecutiveFailures, requiredFailures)
        val delay = retryDelays[recoveryFailures.coerceAtMost(retryDelays.lastIndex)]
        recoveryFailures++
        return TvGuardianDecision(recoverNow = false, delayMillis = delay)
    }
}
