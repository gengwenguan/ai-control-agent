package site.gwghome.aicontrol.server

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.os.Build
import android.test.AndroidTestCase
import org.json.JSONObject
import site.gwghome.aicontrol.capture.FrameStore
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Real AudioManager + HTTP routing, including request deduplication. Restores volume after each test. */
@Suppress("DEPRECATION")
class MediaVolumeInstrumentedTest : AndroidTestCase() {
    private lateinit var server: ControlHttpServer
    private lateinit var manager: AudioManager
    private var original = 0

    override fun setUp() {
        super.setUp()
        manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        original = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        server = ControlHttpServer(context, FrameStore(), host = "127.0.0.1", port = 0)
        server.start()
    }

    override fun tearDown() {
        try {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, original, 0)
        } finally {
            server.stop()
            super.tearDown()
        }
    }

    private fun request(body: JSONObject? = null, expected: Int = 200): JSONObject {
        val path = if (body == null) "status" else "actions/volume"
        val connection = URL("http://127.0.0.1:${server.listeningPort}/api/v1/$path")
            .openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3000
            connection.readTimeout = 3000
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            assertEquals(expected, connection.responseCode)
            val input = if (expected < 400) connection.inputStream else connection.errorStream
            return JSONObject(input.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun action(direction: Any) = JSONObject().put("requestId", UUID.randomUUID().toString())
        .put("direction", direction)

    fun testActualStepsLimitsAndDeduplicationWithoutCapture() {
        assertFalse(manager.isVolumeFixed)
        val min = if (Build.VERSION.SDK_INT >= 28) manager.getStreamMinVolume(AudioManager.STREAM_MUSIC) else 0
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        assertTrue(max > min)
        val status = request()
        assertFalse(status.getJSONObject("capture").getBoolean("available"))
        assertTrue(status.getJSONObject("capabilities").getBoolean("mediaVolume"))
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, min, 0)
        assertEquals(min, request(action("DOWN")).getJSONObject("mediaVolume").getInt("level"))
        val up = action("UP")
        val first = request(up)
        assertEquals(min + 1, first.getJSONObject("mediaVolume").getInt("level"))
        assertEquals(first.toString(), request(up).toString())
        assertEquals(min + 1, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
        assertEquals(max, request(action("UP")).getJSONObject("mediaVolume").getInt("level"))
        assertEquals(max - 1, request(action("DOWN")).getJSONObject("mediaVolume").getInt("level"))
    }

    fun testInvalidDirectionAndStaleInstanceDoNotAdjustVolume() {
        assertEquals("invalid_volume_direction", request(action("MUTE"), 400).getString("code"))
        request(action(1), 400)
        assertEquals("service_restarted",
            request(action("UP").put("instanceId", "old-instance"), 409).getString("code"))
        assertEquals(original, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    fun testMissingAudioServiceDoesNotBreakStatus() {
        server.stop()
        val noAudio = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.AUDIO_SERVICE) null else super.getSystemService(name)
        }
        server = ControlHttpServer(noAudio, FrameStore(), host = "127.0.0.1", port = 0)
        server.start()
        val volume = request().getJSONObject("mediaVolume")
        assertFalse(volume.getBoolean("available"))
        assertTrue(volume.isNull("level"))
        assertEquals("volume_unavailable", request(action("UP"), 503).getString("code"))
    }
}
