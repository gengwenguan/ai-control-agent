package site.gwghome.aicontrol.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

class TvShellDeployerTest {
    private val apk = byteArrayOf(0x50, 0x4b, 0x03, 0x04) + ByteArray(8192) { (it % 239).toByte() }

    @Test
    fun reusesMatchingApkWhenServiceIsHealthy() {
        val device = FakeDevice().apply { files[TvShellDeployer.STAGED_APK] = apk }

        val result = TvShellDeployer(device, serviceHealthy = { true }).start(apk)

        assertEquals(TvDeployResult.ALREADY_RUNNING, result)
        assertFalse(device.events.any { it == "push" || it == "stop" || it == "launch" })
    }

    @Test
    fun uploadsAndVerifiesBeforeStoppingOldAgent() {
        val device = FakeDevice()

        val result = TvShellDeployer(device, serviceHealthy = { true }, sleep = {}).start(apk)

        assertEquals(TvDeployResult.STARTED, result)
        assertTrue(device.events.indexOf("push") < device.events.indexOf("stop"))
        assertTrue(device.events.indexOf("stop") < device.events.indexOf("move"))
        assertTrue(device.events.indexOf("move") < device.events.indexOf("launch"))
        assertEquals(apk.toList(), device.files[TvShellDeployer.STAGED_APK]?.toList())
    }

    @Test
    fun verificationFailurePreservesOldProcessAndApk() {
        val old = apk + 1
        val device = FakeDevice(corruptUpload = true).apply {
            files[TvShellDeployer.STAGED_APK] = old
        }

        try {
            TvShellDeployer(device, serviceHealthy = { false }).start(apk)
            fail("Expected verification failure")
        } catch (error: AdbException) {
            assertTrue(error.message.orEmpty().contains("verification failed"))
        }

        assertFalse(device.events.contains("stop"))
        assertFalse(device.events.contains("move"))
        assertEquals(old.toList(), device.files[TvShellDeployer.STAGED_APK]?.toList())
    }

    @Test
    fun cancellationAfterUploadDoesNotStopOldAgent() {
        val cancelled = AtomicBoolean(false)
        val device = FakeDevice()
        val deployer = TvShellDeployer(
            device = device,
            serviceHealthy = { false },
            cancelled = { cancelled.get() },
            progress = { if (it == TvDeployStage.VERIFYING_APK) cancelled.set(true) },
        )

        try {
            deployer.start(apk)
            fail("Expected cancellation")
        } catch (_: TvDeploymentCancelledException) {
            // Expected.
        }

        assertTrue(device.events.contains("push"))
        assertFalse(device.events.contains("stop"))
        assertFalse(device.events.contains("move"))
    }

    private class FakeDevice(private val corruptUpload: Boolean = false) : AdbDevice {
        val files = mutableMapOf<String, ByteArray>()
        val events = mutableListOf<String>()

        override fun shell(script: String, maxOutputBytes: Int): String {
            return when {
                script.contains("while read device mountpoint") -> "CONTROL_DATA_RW"
                script.contains("if [ ! -f ") -> {
                    val path = if (script.contains(TvShellDeployer.UPLOAD_APK)) {
                        TvShellDeployer.UPLOAD_APK
                    } else {
                        TvShellDeployer.STAGED_APK
                    }
                    files[path]?.let { "${it.sha256()}  $path" } ?: "CONTROL_APK_MISSING"
                }
                script.contains("while kill -0") -> {
                    events += "stop"
                    "CONTROL_STOPPED"
                }
                script.startsWith("mv ") -> {
                    events += "move"
                    files[TvShellDeployer.STAGED_APK] = files.remove(TvShellDeployer.UPLOAD_APK)!!
                    "CONTROL_APK_READY"
                }
                script.startsWith("am force-stop") -> {
                    events += "force-stop"
                    ""
                }
                script.contains("CLASSPATH=") -> {
                    events += "launch"
                    "CONTROL_STARTED"
                }
                script.startsWith("cat ") -> "SHELL_AGENT_READY uid=2000 port=9080"
                else -> throw AssertionError("Unexpected shell script: $script")
            }
        }

        override fun push(path: String, data: ByteArray, mode: Int, modifiedSeconds: Int) {
            events += "push"
            files[path] = if (corruptUpload) data.copyOf().also { it[it.lastIndex]++ } else data.copyOf()
        }

        override fun pull(path: String, maxBytes: Int): ByteArray =
            files[path]?.copyOf() ?: throw AdbException("Missing file")

        override fun close() = Unit
    }
}

private fun ByteArray.sha256(): String =
    MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }
