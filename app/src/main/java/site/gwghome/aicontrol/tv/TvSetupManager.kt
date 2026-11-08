package site.gwghome.aicontrol.tv

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class TvSetupPhase {
    IDLE,
    CONNECTING,
    TESTING_SHELL,
    CHECKING_STORAGE,
    CHECKING_APK,
    UPLOADING_APK,
    VERIFYING_APK,
    STOPPING_OLD_AGENT,
    STARTING_AGENT,
    VERIFYING_SERVICE,
    SUCCESS,
    CANCELLED,
    ERROR,
}

data class TvSetupState(
    val phase: TvSetupPhase = TvSetupPhase.IDLE,
    val running: Boolean = false,
    val detail: String? = null,
)

data class TvTarget(val host: String, val port: Int)

enum class TvGuardianPhase {
    DISABLED,
    STOPPED,
    WAITING_FOR_TARGET,
    CHECKING,
    HEALTHY,
    CONFIRMING_FAILURE,
    RECOVERING,
    WAITING_RETRY,
}

data class TvGuardianState(
    val enabled: Boolean = false,
    val phase: TvGuardianPhase = TvGuardianPhase.DISABLED,
    val lastCheckedAtMillis: Long? = null,
    val nextCheckAtMillis: Long? = null,
    val consecutiveFailures: Int = 0,
    val detail: String? = null,
)

class TvSetupManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val identityStore = AdbIdentityStore(appContext)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tv-adb-deploy").apply { isDaemon = true }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "tv-adb-timeout").apply { isDaemon = true }
    }
    private val lock = Any()
    private val guardianPolicy = TvGuardianPolicy(requiredFailures = GUARDIAN_REQUIRED_FAILURES)
    private var guardianFuture: ScheduledFuture<*>? = null
    private var guardianGeneration = 0L
    private var controlServiceActive = false
    private var activeOwner: OperationOwner? = null

    @Volatile
    var state: TvSetupState = TvSetupState()
        private set

    @Volatile
    var guardianState: TvGuardianState = TvGuardianState(
        enabled = preferences.getBoolean(KEY_GUARDIAN_ENABLED, false),
        phase = if (preferences.getBoolean(KEY_GUARDIAN_ENABLED, false)) {
            TvGuardianPhase.STOPPED
        } else {
            TvGuardianPhase.DISABLED
        },
    )
        private set

    @Volatile
    private var activeConnection: Closeable? = null
    private var activeCancellation: AtomicBoolean? = null

    fun savedTarget(): TvTarget = TvTarget(
        preferences.getString(KEY_HOST, "") ?: "",
        preferences.getInt(KEY_PORT, DEFAULT_ADB_PORT),
    )

    fun saveTarget(host: String, port: Int) {
        if (host.isNotBlank() && port in 1..65535) {
            val normalized = host.trim()
            val changed = normalized != preferences.getString(KEY_HOST, "") ||
                port != preferences.getInt(KEY_PORT, DEFAULT_ADB_PORT)
            preferences.edit().putString(KEY_HOST, normalized).putInt(KEY_PORT, port).apply()
            if (changed) {
                synchronized(lock) {
                    if (controlServiceActive && guardianState.enabled) scheduleGuardianLocked(0)
                }
            }
        }
    }

    fun guardianEnabled(): Boolean = preferences.getBoolean(KEY_GUARDIAN_ENABLED, false)

    fun setGuardianEnabled(enabled: Boolean) {
        var connectionToClose: Closeable? = null
        preferences.edit().putBoolean(KEY_GUARDIAN_ENABLED, enabled).apply()
        synchronized(lock) {
            guardianGeneration++
            guardianFuture?.cancel(false)
            guardianFuture = null
            guardianPolicy.reset()
            if (!enabled) {
                guardianState = TvGuardianState(enabled = false, phase = TvGuardianPhase.DISABLED)
                if (activeOwner == OperationOwner.GUARDIAN) {
                    activeCancellation?.set(true)
                    connectionToClose = activeConnection
                }
            } else {
                guardianState = TvGuardianState(
                    enabled = true,
                    phase = if (controlServiceActive) {
                        TvGuardianPhase.CHECKING
                    } else {
                        TvGuardianPhase.STOPPED
                    },
                )
                if (controlServiceActive) scheduleGuardianLocked(0)
            }
        }
        runCatching { connectionToClose?.close() }
    }

    fun onControlServiceStarted() {
        synchronized(lock) {
            controlServiceActive = true
            if (guardianEnabled()) {
                guardianState = guardianState.copy(
                    enabled = true,
                    phase = TvGuardianPhase.CHECKING,
                    detail = null,
                )
                scheduleGuardianLocked(0)
            }
        }
    }

    fun onControlServiceStopped() {
        synchronized(lock) {
            controlServiceActive = false
            guardianGeneration++
            guardianFuture?.cancel(false)
            guardianFuture = null
            guardianPolicy.reset()
            guardianState = if (guardianEnabled()) {
                TvGuardianState(enabled = true, phase = TvGuardianPhase.STOPPED)
            } else {
                TvGuardianState(enabled = false, phase = TvGuardianPhase.DISABLED)
            }
        }
        cancel()
    }

    fun test(host: String, port: Int): Boolean = begin(Operation.TEST, host, port)

    fun start(host: String, port: Int): Boolean = begin(Operation.START, host, port)

    fun cancel() {
        val cancellation: AtomicBoolean
        val connection: Closeable?
        synchronized(lock) {
            cancellation = activeCancellation ?: return
            cancellation.set(true)
            connection = activeConnection
        }
        runCatching { connection?.close() }
    }

    private fun begin(operation: Operation, rawHost: String, port: Int): Boolean {
        val host = normalizeHost(rawHost)
        require(host.isNotBlank()) { "TV host is required" }
        require(port in 1..65535) { "ADB port must be between 1 and 65535" }
        synchronized(lock) {
            if (state.running) return false
            saveTarget(host, port)
            val cancellation = AtomicBoolean(false)
            activeCancellation = cancellation
            activeOwner = OperationOwner.MANUAL
            state = TvSetupState(TvSetupPhase.CONNECTING, running = true)
            executor.execute { run(operation, host, port, cancellation) }
            return true
        }
    }

    private fun run(
        operation: Operation,
        host: String,
        port: Int,
        cancellation: AtomicBoolean,
    ): TvSetupState {
        val timedOut = AtomicBoolean(false)
        var timeout: ScheduledFuture<*>? = null
        try {
            val identity = identityStore.loadOrCreate()
            checkCancelled(cancellation)
            timeout = scheduler.schedule({
                timedOut.set(true)
                cancellation.set(true)
                val connection = synchronized(lock) {
                    if (activeCancellation === cancellation) activeConnection else null
                }
                runCatching { connection?.close() }
            }, OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val client = AdbClient.connect(
                host = host,
                port = port,
                identity = identity,
                socketReady = { socket ->
                    synchronized(lock) {
                        activeConnection = socket
                        if (cancellation.get()) runCatching { socket.close() }
                    }
                },
            )
            synchronized(lock) { activeConnection = client }
            client.use { device ->
                checkCancelled(cancellation)
                if (operation == Operation.TEST) {
                    update(TvSetupPhase.TESTING_SHELL)
                    val identityOutput = device.shell("id")
                    if (!identityOutput.contains("uid=2000") && !identityOutput.contains("uid=0")) {
                        throw AdbException("ADB connected, but the remote shell identity is unexpected: $identityOutput")
                    }
                    update(TvSetupPhase.SUCCESS, detail = "connection")
                } else {
                    val source = File(appContext.applicationInfo.sourceDir)
                    if (!source.isFile || source.length() !in 4..TvShellDeployer.MAX_APK_SIZE.toLong()) {
                        throw AdbException("The current application APK is unavailable or too large")
                    }
                    val apk = source.readBytes()
                    val result = TvShellDeployer(
                        device = device,
                        serviceHealthy = { tvServiceHealthy(host) },
                        cancelled = { cancellation.get() },
                        progress = { stage -> update(stage.phase) },
                    ).start(apk)
                    update(
                        TvSetupPhase.SUCCESS,
                        detail = if (result == TvDeployResult.ALREADY_RUNNING) "already_running" else "started",
                    )
                }
            }
        } catch (_: TvDeploymentCancelledException) {
            if (timedOut.get()) {
                update(TvSetupPhase.ERROR, detail = "operation_timeout")
            } else {
                update(TvSetupPhase.CANCELLED)
            }
        } catch (error: Throwable) {
            if (cancellation.get() && !timedOut.get()) {
                update(TvSetupPhase.CANCELLED)
            } else {
                update(
                    TvSetupPhase.ERROR,
                    detail = if (timedOut.get()) "operation_timeout" else error.message ?: error.javaClass.simpleName,
                )
            }
        } finally {
            timeout?.cancel(false)
            runCatching { activeConnection?.close() }
            synchronized(lock) {
                if (activeCancellation === cancellation) {
                    activeConnection = null
                    activeCancellation = null
                    activeOwner = null
                }
                if (state.running) state = state.copy(running = false)
            }
        }
        return state
    }

    private fun scheduleGuardianLocked(delayMillis: Long) {
        if (!controlServiceActive || !guardianState.enabled) return
        guardianGeneration++
        val generation = guardianGeneration
        guardianFuture?.cancel(false)
        guardianState = guardianState.copy(
            nextCheckAtMillis = System.currentTimeMillis() + delayMillis,
        )
        guardianFuture = scheduler.schedule({
            val shouldQueue = synchronized(lock) {
                val valid = generation == guardianGeneration &&
                    controlServiceActive &&
                    guardianState.enabled
                if (valid) guardianFuture = null
                valid
            }
            if (shouldQueue) executor.execute { runGuardianCheck(generation) }
        }, delayMillis, TimeUnit.MILLISECONDS)
    }

    private fun scheduleGuardian(delayMillis: Long) {
        synchronized(lock) { scheduleGuardianLocked(delayMillis) }
    }

    private fun runGuardianCheck(generation: Long) {
        if (!guardianCurrent(generation)) return
        val target = savedTarget()
        if (target.host.isBlank()) {
            guardianState = guardianState.copy(
                phase = TvGuardianPhase.WAITING_FOR_TARGET,
                nextCheckAtMillis = null,
                detail = null,
            )
            scheduleGuardian(GUARDIAN_HEALTHY_INTERVAL_MILLIS)
            return
        }

        guardianState = guardianState.copy(
            phase = TvGuardianPhase.CHECKING,
            nextCheckAtMillis = null,
            detail = null,
        )
        val healthy = runCatching { tvServiceHealthy(target.host) }.getOrDefault(false)
        val checkedAt = System.currentTimeMillis()
        if (!guardianCurrent(generation)) return
        if (healthy) {
            val decision = guardianPolicy.onHealthy()
            guardianState = TvGuardianState(
                enabled = true,
                phase = TvGuardianPhase.HEALTHY,
                lastCheckedAtMillis = checkedAt,
                consecutiveFailures = 0,
            )
            scheduleGuardian(decision.delayMillis)
            return
        }

        val failureDecision = guardianPolicy.onUnhealthy()
        if (!failureDecision.recoverNow) {
            guardianState = TvGuardianState(
                enabled = true,
                phase = TvGuardianPhase.CONFIRMING_FAILURE,
                lastCheckedAtMillis = checkedAt,
                consecutiveFailures = guardianPolicy.consecutiveFailures,
            )
            scheduleGuardian(failureDecision.delayMillis)
            return
        }

        val cancellation = AtomicBoolean(false)
        val canRecover = synchronized(lock) {
            if (generation != guardianGeneration ||
                !controlServiceActive ||
                !guardianState.enabled ||
                state.running
            ) {
                false
            } else {
                activeCancellation = cancellation
                activeOwner = OperationOwner.GUARDIAN
                state = TvSetupState(TvSetupPhase.CONNECTING, running = true)
                guardianState = TvGuardianState(
                    enabled = true,
                    phase = TvGuardianPhase.RECOVERING,
                    lastCheckedAtMillis = checkedAt,
                    consecutiveFailures = guardianPolicy.consecutiveFailures,
                )
                true
            }
        }
        if (!canRecover) {
            if (guardianCurrent(generation)) scheduleGuardian(GUARDIAN_CONFIRMATION_INTERVAL_MILLIS)
            return
        }

        val result = run(Operation.START, target.host, target.port, cancellation)
        if (!guardianCurrent(generation)) return
        if (result.phase == TvSetupPhase.SUCCESS) {
            val decision = guardianPolicy.onRecoverySucceeded()
            guardianState = TvGuardianState(
                enabled = true,
                phase = TvGuardianPhase.HEALTHY,
                lastCheckedAtMillis = System.currentTimeMillis(),
                detail = "restored",
            )
            scheduleGuardian(decision.delayMillis)
        } else {
            val decision = guardianPolicy.onRecoveryFailed()
            guardianState = TvGuardianState(
                enabled = true,
                phase = TvGuardianPhase.WAITING_RETRY,
                lastCheckedAtMillis = checkedAt,
                consecutiveFailures = guardianPolicy.consecutiveFailures,
                detail = result.detail ?: result.phase.name.lowercase(),
            )
            scheduleGuardian(decision.delayMillis)
        }
    }

    private fun guardianCurrent(generation: Long): Boolean = synchronized(lock) {
        generation == guardianGeneration && controlServiceActive && guardianState.enabled
    }

    private fun update(phase: TvSetupPhase, detail: String? = null) {
        state = TvSetupState(phase, running = phase !in TERMINAL_PHASES, detail = detail)
    }

    private fun tvServiceHealthy(host: String): Boolean {
        val urlHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val connection = URL("http://$urlHost:$TV_HTTP_PORT/api/v1/status").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = HTTP_TIMEOUT_MILLIS
            connection.readTimeout = HTTP_TIMEOUT_MILLIS
            connection.requestMethod = "GET"
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return false
            val body = connection.inputStream.use { input ->
                input.readAtMost(MAX_STATUS_BYTES)?.toString(Charsets.UTF_8)
            } ?: return false
            val status = JSONObject(body)
            status.optString("service") == "phone-control" &&
                status.optString("deviceType") == "tv" &&
                status.optString("controlBackend") == "adb_shell" &&
                status.optBoolean("controlConnected", false)
        } finally {
            connection.disconnect()
        }
    }

    private fun checkCancelled(cancellation: AtomicBoolean) {
        if (cancellation.get()) throw TvDeploymentCancelledException()
    }

    private fun normalizeHost(value: String): String {
        val host = value.trim().removePrefix("adb://").removeSurrounding("[", "]")
        require(host.none { it.isWhitespace() } && '/' !in host) { "Enter a host or IP address, not a URL" }
        return host
    }

    private enum class Operation { TEST, START }
    private enum class OperationOwner { MANUAL, GUARDIAN }

    companion object {
        const val DEFAULT_ADB_PORT = 5555
        const val TV_HTTP_PORT = 9080
        const val GUARDIAN_REQUIRED_FAILURES = 2
        private const val PREFERENCES = "tv_adb_setup"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_GUARDIAN_ENABLED = "guardian_enabled"
        private const val HTTP_TIMEOUT_MILLIS = 1_500
        private const val MAX_STATUS_BYTES = 64 * 1024
        private const val OPERATION_TIMEOUT_SECONDS = 180L
        private const val GUARDIAN_HEALTHY_INTERVAL_MILLIS = 60_000L
        private const val GUARDIAN_CONFIRMATION_INTERVAL_MILLIS = 30_000L
        private val TERMINAL_PHASES = setOf(
            TvSetupPhase.IDLE,
            TvSetupPhase.SUCCESS,
            TvSetupPhase.CANCELLED,
            TvSetupPhase.ERROR,
        )

        @Volatile
        private var instance: TvSetupManager? = null

        fun get(context: Context): TvSetupManager =
            instance ?: synchronized(this) {
                instance ?: TvSetupManager(context).also { instance = it }
            }
    }
}

private fun InputStream.readAtMost(limit: Int): ByteArray? {
    val output = ByteArrayOutputStream(minOf(limit, 8 * 1024))
    val buffer = ByteArray(4 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (output.size().toLong() + count > limit) return null
        output.write(buffer, 0, count)
    }
}

private val TvDeployStage.phase: TvSetupPhase
    get() = when (this) {
        TvDeployStage.CHECKING_STORAGE -> TvSetupPhase.CHECKING_STORAGE
        TvDeployStage.CHECKING_APK -> TvSetupPhase.CHECKING_APK
        TvDeployStage.UPLOADING_APK -> TvSetupPhase.UPLOADING_APK
        TvDeployStage.VERIFYING_APK -> TvSetupPhase.VERIFYING_APK
        TvDeployStage.STOPPING_OLD_AGENT -> TvSetupPhase.STOPPING_OLD_AGENT
        TvDeployStage.STARTING_AGENT -> TvSetupPhase.STARTING_AGENT
        TvDeployStage.VERIFYING_SERVICE -> TvSetupPhase.VERIFYING_SERVICE
    }

private class AdbIdentityStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "tv_adb_identity.pk8"))
    private val lock = Any()

    fun loadOrCreate(): AdbIdentity = synchronized(lock) {
        if (file.baseFile.isFile) {
            runCatching {
                file.openRead().use { input ->
                    val encoded = input.readBytes()
                    require(encoded.size in 256..4096)
                    AdbIdentity.fromPrivateKey(encoded)
                }
            }.getOrNull()?.let { return it }
        }
        AdbIdentity.generate().also { identity ->
            val output = file.startWrite()
            try {
                output.write(identity.encodedPrivateKey)
                file.finishWrite(output)
            } catch (error: Throwable) {
                file.failWrite(output)
                throw error
            }
        }
    }
}
