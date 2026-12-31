package site.gwghome.aicontrol.server

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import site.gwghome.aicontrol.capture.AudioStream
import site.gwghome.aicontrol.capture.VideoStream
import site.gwghome.aicontrol.control.ControlBackend
import java.io.File
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class MoqHubController(
    private val context: Context,
    private val instanceId: String,
    private val server: ControlHttpServer,
    private val backend: ControlBackend,
    private val stream: () -> VideoStream?,
    private val audio: () -> AudioStream?,
    private val supportsAudio: () -> Boolean,
) {
    private var worker: Worker? = null
    @Synchronized
    fun phaseFor(settings: HubRoomSettings): String =
        worker?.takeIf { it.settings.sameAs(settings) }?.phase ?: "disabled"

    @Synchronized
    fun configure(settings: HubRoomSettings?) {
        if (settings != null && worker?.let { it.settings.sameAs(settings) && it.isAlive } == true) return
        val previous = worker
        worker = null
        previous?.shutdown()
        previous?.let { runCatching { it.join(1_000) } }
        if (settings != null && MoqNative.loaded) worker = Worker(settings).also(Thread::start)
    }

    private inner class Worker(val settings: HubRoomSettings) : Thread("hub-room-events") {
        @Volatile var phase = "connecting"
        @Volatile private var handle = 0L
        @Volatile private var stopping = false
        private var peer: String? = null
        private var control: ControlSession? = null
        private var picture: Thread? = null
        private var videoWanted = false
        private var audioWanted = false
        private var videoSource: VideoStream? = null
        private var audioSource: AudioStream? = null
        private var videoQueue: VideoStream.Subscription? = null
        private var audioQueue: AudioStream.Subscription? = null
        private var videoRetryAtMs = 0L
        private var audioRetryAtMs = 0L

        init { isDaemon = true }

        fun shutdown() {
            stopping = true
            val current = handle
            if (current != 0L) {
                runCatching { MoqNative.stop(current) }
            }
        }

        override fun run() {
            var roots: File? = null
            try {
                val issuers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>()
                    .first().acceptedIssuers
                check(issuers.isNotEmpty())
                roots = File.createTempFile("hub-roots-", ".pem", context.cacheDir)
                roots.bufferedWriter().use { out ->
                    issuers.forEach { cert ->
                        out.appendLine("-----BEGIN CERTIFICATE-----")
                        out.appendLine(Base64.encodeToString(cert.encoded, Base64.NO_WRAP))
                        out.appendLine("-----END CERTIFICATE-----")
                    }
                }
                if (stopping) return
                val connection = MoqNative.startHub(settings.address, settings.room, settings.token,
                    roots.absolutePath, instanceId, supportsAudio())
                handle = connection
                while (!stopping && MoqNative.alive(connection)) {
                    MoqNative.pollEvent(connection)?.let { onEvent(connection, JSONObject(it)) }
                    syncMedia(connection)
                }
            } catch (_: Exception) {
                phase = "room_failed"
                Log.w("HubRoom", "Room worker could not continue")
            } finally {
                releasePeer()
                if (handle != 0L) MoqNative.stop(handle)
                handle = 0L
                roots?.delete()
            }
        }

        private fun onEvent(connection: Long, event: JSONObject) {
            if (stopping) return
            val id = event.optString("id")
            when (event.getString("type")) {
                "hubStatus" -> {
                    phase = event.getString("phase")
                    Log.i("HubRoom", "Connection phase: $phase")
                }
                "opened" -> {
                    releasePeer()
                    peer = id
                    control = ControlSession(instanceId, server, backend, { text ->
                        check(MoqNative.result(connection, id, text.toByteArray(Charsets.UTF_8)))
                    }, { MoqNative.closePeer(connection, id) }, dragErrorsOnly = true).also { it.start() }
                }
                "command" -> if (peer == id && !stopping) control?.receive(event.getString("message"))
                "dragMove" -> if (peer == id && !stopping) control?.receiveMove(event.getString("message"))
                "clockProbe" -> if (peer == id) {
                    val receivedUs = System.nanoTime() / 1_000
                    val reply = JSONObject().put("type", "clock")
                        .put("id", event.getLong("seq").toString()).put("instanceId", instanceId)
                        .put("receiveTimeUs", receivedUs.toString())
                        .put("sendTimeUs", (System.nanoTime() / 1_000).toString())
                    // A full reply queue discards this optional sample.
                    MoqNative.result(connection, id, reply.toString().toByteArray(Charsets.UTF_8))
                }
                "snapshot" -> if (peer == id && !stopping) {
                    val seq = event.getLong("seq")
                    picture?.interrupt()
                    picture = publisher("hub-room-snapshot") {
                        val (result, jpeg) = server.hubSnapshot(seq)
                        if (!stopping && !Thread.currentThread().isInterrupted) {
                            MoqNative.snapshot(connection, id, seq, result, jpeg)
                        }
                    }
                }
                "video" -> if (peer == id) videoWanted = event.getBoolean("active")
                "audio" -> if (peer == id) audioWanted = event.getBoolean("active")
                "keyFrame" -> videoSource?.requestKeyFrame()
                "hubVideoRate" -> if (peer == id) videoQueue?.setRelayBitrate(event.getInt("bps"))
                "closed" -> if (peer == id) releasePeer()
            }
        }

        private fun syncMedia(connection: Long) {
            val id = peer ?: return
            val nowMs = System.nanoTime() / 1_000_000L
            val video = if (videoWanted && !stopping) stream() else null
            if (video !== videoSource) {
                videoRetryAtMs = 0L
            }
            if ((video !== videoSource || videoQueue?.closed == true) && (video == null || nowMs >= videoRetryAtMs)) {
                videoQueue?.close()
                videoSource = null
                videoQueue = null
                if (video != null) {
                    val started = runCatching {
                        val queue = video.subscribe(VideoStream.RELAY_NOMINAL_BITRATE) {}
                        videoQueue = queue
                        videoSource = video
                        if (!MoqNative.allowVideo(connection, id)) {
                            queue.close()
                            false
                        } else {
                            publisher("hub-room-video") {
                                queue.use {
                                    while (!queue.closed && !stopping) {
                                        val frame = queue.next() ?: continue
                                        if (System.nanoTime() / 1_000 - frame.timestampUs > 350_000 ||
                                            !MoqNative.publish(connection, frame.packet(instanceId))) queue.discardPendingFrames()
                                    }
                                }
                            }
                            true
                        }
                    }.getOrDefault(false)
                    if (!started) {
                        videoRetryAtMs = nowMs + 5_000L
                    }
                }
            }
            val sound = if (audioWanted && !stopping) audio() else null
            if (sound !== audioSource) {
                audioRetryAtMs = 0L
            }
            if ((sound !== audioSource || audioQueue?.closed == true) && (sound == null || nowMs >= audioRetryAtMs)) {
                audioQueue?.close()
                audioSource = null
                audioQueue = null
                if (sound != null) {
                    val started = runCatching {
                        val queue = sound.subscribe {}
                        audioQueue = queue
                        audioSource = sound
                        publisher("hub-room-audio") {
                            queue.use {
                                while (!queue.closed && !stopping) {
                                    val packet = queue.next() ?: continue
                                    if (!queue.closed && System.nanoTime() / 1_000 - packet.timestampUs <= 250_000) {
                                        MoqNative.publishAudio(connection, packet.timestampUs, packet.packet(instanceId))
                                    }
                                }
                            }
                        }
                        true
                    }.getOrDefault(false)
                    if (!started) {
                        audioRetryAtMs = nowMs + 5_000L
                    }
                }
            }
        }

        private fun releasePeer() {
            control?.close()
            control = null
            peer = null
            picture?.interrupt()
            picture = null
            videoWanted = false
            audioWanted = false
            videoQueue?.close()
            videoQueue = null
            videoSource = null
            audioQueue?.close()
            audioQueue = null
            audioSource = null
        }
    }

    private fun publisher(name: String, publish: () -> Unit): Thread =
        Thread(publish, name).apply { isDaemon = true; start() }
}
