package site.gwghome.aicontrol.tv

import java.security.MessageDigest

enum class TvDeployStage {
    CHECKING_STORAGE,
    CHECKING_APK,
    UPLOADING_APK,
    VERIFYING_APK,
    STOPPING_OLD_AGENT,
    STARTING_AGENT,
    VERIFYING_SERVICE,
}

enum class TvDeployResult {
    STARTED,
    ALREADY_RUNNING,
}

class TvDeploymentCancelledException : Exception("TV deployment was cancelled")

class TvShellDeployer(
    private val device: AdbDevice,
    private val serviceHealthy: () -> Boolean,
    private val cancelled: () -> Boolean = { false },
    private val progress: (TvDeployStage) -> Unit = {},
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    fun start(apk: ByteArray, jpegQuality: Int = 60, frameIntervalMillis: Int = 200): TvDeployResult {
        require(apk.size in MIN_APK_SIZE..MAX_APK_SIZE && apk.startsWithZipHeader()) {
            "APK must be a ZIP archive between 4 bytes and 16 MiB"
        }
        require(jpegQuality in 20..90)
        require(frameIntervalMillis in 100..10_000)

        checkCancelled()
        progress(TvDeployStage.CHECKING_STORAGE)
        checkDataWritable()

        val digest = apk.sha256()
        progress(TvDeployStage.CHECKING_APK)
        val replaceApk = !remoteApkMatches(STAGED_APK, digest, apk.size)
        if (!replaceApk && healthy()) return TvDeployResult.ALREADY_RUNNING

        if (replaceApk) {
            checkCancelled()
            progress(TvDeployStage.UPLOADING_APK)
            device.push(UPLOAD_APK, apk)
            checkCancelled()
            progress(TvDeployStage.VERIFYING_APK)
            if (!remoteApkMatches(UPLOAD_APK, digest, apk.size)) {
                throw AdbException("Temporary APK verification failed; the old APK and process were preserved")
            }
        }

        checkCancelled()
        progress(TvDeployStage.CHECKING_STORAGE)
        checkDataWritable()
        checkCancelled()
        progress(TvDeployStage.STOPPING_OLD_AGENT)
        val stopOutput = device.shell(STOP_SCRIPT)
        if (!stopOutput.lineSequence().any { it.trim() == "CONTROL_STOPPED" }) {
            throw AdbException("The previous ShellAgent could not be stopped: $stopOutput")
        }

        checkCancelled()
        if (replaceApk) {
            val output = device.shell("mv $UPLOAD_APK $STAGED_APK && echo CONTROL_APK_READY")
            if (output.trim() != "CONTROL_APK_READY") throw AdbException("Could not replace the staged APK: $output")
        }

        checkCancelled()
        device.shell("am force-stop site.gwghome.aicontrol >/dev/null 2>&1 || true")
        checkCancelled()
        progress(TvDeployStage.STARTING_AGENT)
        val launchOutput = device.shell(
            """
            trap '' HUP
            CLASSPATH=$STAGED_APK app_process /system/bin $ENTRY $jpegQuality $frameIntervalMillis > $LOG_FILE 2>&1 < /dev/null &
            echo ${'$'}! > $PID_FILE || exit 1
            echo CONTROL_STARTED
            """.trimIndent(),
        )
        if (!launchOutput.lineSequence().any { it.trim() == "CONTROL_STARTED" }) {
            throw AdbException("ShellAgent launch failed: $launchOutput")
        }

        progress(TvDeployStage.VERIFYING_SERVICE)
        var lastLog = ""
        repeat(STARTUP_ATTEMPTS) {
            checkCancelled()
            lastLog = runCatching { device.shell("cat $LOG_FILE") }.getOrDefault(lastLog)
            if (lastLog.contains("Exception") || lastLog.lineSequence().any { line ->
                    line.contains("Error") || line.contains("FATAL")
                }
            ) {
                throw AdbException("ShellAgent reported a startup error: $lastLog")
            }
            if (lastLog.contains("SHELL_AGENT_READY") && healthy()) return TvDeployResult.STARTED
            sleep(STARTUP_POLL_MILLIS)
        }
        throw AdbException("ShellAgent did not become ready: $lastLog")
    }

    private fun checkDataWritable() {
        val output = device.shell(DATA_CHECK_SCRIPT).trim()
        if (output != "CONTROL_DATA_RW") {
            throw AdbException("TV /data is not writable; the existing APK and process were preserved: $output")
        }
    }

    private fun remoteApkMatches(path: String, digest: String, size: Int): Boolean {
        val output = device.shell(
            """
            if [ ! -f $path ]; then
                echo CONTROL_APK_MISSING
            elif command -v sha256sum >/dev/null 2>&1; then
                sha256sum $path
            else
                echo CONTROL_HASH_UNAVAILABLE
                wc -c < $path
            fi
            """.trimIndent(),
        ).trim()
        if (output == "CONTROL_APK_MISSING") return false
        if (output.startsWith("CONTROL_HASH_UNAVAILABLE\n")) {
            val remoteSize = output.lineSequence().last().trim().toIntOrNull()
                ?: throw AdbProtocolException("Could not read remote APK size: $output")
            if (remoteSize != size) return false
            val remote = device.pull(path, MAX_APK_SIZE)
            return remote.size == size && remote.sha256() == digest
        }
        val remoteDigest = output.substringBefore(' ').trim()
        if (remoteDigest.length != 64 || remoteDigest.any { it !in "0123456789abcdefABCDEF" }) {
            throw AdbProtocolException("Could not read remote APK digest: $output")
        }
        return remoteDigest.equals(digest, ignoreCase = true)
    }

    private fun healthy(): Boolean = runCatching(serviceHealthy).getOrDefault(false)

    private fun checkCancelled() {
        if (cancelled()) throw TvDeploymentCancelledException()
    }

    companion object {
        const val STAGED_APK = "/data/local/tmp/phone-control-shell.apk"
        const val UPLOAD_APK = "$STAGED_APK.upload"
        const val PID_FILE = "/data/local/tmp/phone-control-shell.pid"
        const val LOG_FILE = "/data/local/tmp/phone-control-shell.log"
        const val ENTRY = "site.gwghome.aicontrol.shell.ShellAgent"
        const val MAX_APK_SIZE = 16 * 1024 * 1024
        private const val MIN_APK_SIZE = 4
        private const val STARTUP_ATTEMPTS = 30
        private const val STARTUP_POLL_MILLIS = 300L

        private val DATA_CHECK_SCRIPT = """
            while read device mountpoint filesystem options rest; do
                if [ "${'$'}mountpoint" = /data ]; then
                    case ",${'$'}options," in
                        *,ro,*) echo CONTROL_DATA_READ_ONLY; exit 1 ;;
                        *,rw,*) echo CONTROL_DATA_RW; exit 0 ;;
                    esac
                fi
            done < /proc/mounts
            echo CONTROL_DATA_UNKNOWN
            exit 1
        """.trimIndent()

        private val STOP_SCRIPT = """
            if [ -f $PID_FILE ]; then
                pid=${'$'}(cat $PID_FILE)
                case "${'$'}pid" in ''|*[!0-9]*) exit 1 ;; esac
                if [ -r /proc/${'$'}pid/cmdline ]; then
                    name=${'$'}(tr '\000' ' ' < /proc/${'$'}pid/cmdline)
                    case "${'$'}name" in
                        *$ENTRY*)
                            kill "${'$'}pid" || exit 1
                            attempts=0
                            while kill -0 "${'$'}pid" 2>/dev/null; do
                                name=${'$'}(tr '\000' ' ' < /proc/${'$'}pid/cmdline 2>/dev/null)
                                case "${'$'}name" in *$ENTRY*) ;; *) break ;; esac
                                if [ "${'$'}attempts" -ge 5 ]; then
                                    echo CONTROL_STOP_TIMEOUT
                                    exit 1
                                fi
                                sleep 1
                                attempts=${'$'}((attempts + 1))
                            done
                            ;;
                        *) echo "Ignoring stale ShellAgent PID; other process left running" ;;
                    esac
                fi
                rm -f $PID_FILE || exit 1
            fi
            echo CONTROL_STOPPED
        """.trimIndent()
    }
}

private fun ByteArray.startsWithZipHeader(): Boolean =
    size >= 4 && this[0] == 0x50.toByte() && this[1] == 0x4b.toByte() &&
        this[2] == 0x03.toByte() && this[3] == 0x04.toByte()

private fun ByteArray.sha256(): String =
    MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }
