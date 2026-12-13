package site.gwghome.aicontrol.server

import android.util.Log
import org.json.JSONObject
import site.gwghome.aicontrol.capture.AudioStream
import site.gwghome.aicontrol.capture.VideoStream
import site.gwghome.aicontrol.certificates.CertificateMaterial
import site.gwghome.aicontrol.control.ControlBackend
import java.security.PrivateKey
import java.util.UUID

internal class MoqVideoController(
    private val instanceId: String,
    private val server: ControlHttpServer,
    private val backend: ControlBackend,
    private val stream: () -> VideoStream?,
    private val audio: () -> AudioStream?,
) {
    private val namespace = "ai-control/$instanceId/screen"
    @Volatile private var listener: Listener? = null

    @Synchronized
    fun install(material: CertificateMaterial, privateKey: PrivateKey) {
        if (!MoqNative.loaded) return
        runCatching {
            val existing = listener
            if (existing?.alive == true && existing.domain == material.domain && existing.version == material.version) return
            val chain = material.chain.map { it.encoded }.toTypedArray()
            val key = privateKey.encoded
            try {
                if (existing?.alive == true && existing.domain == material.domain) {
                    check(MoqNative.updateTls(existing.handle, chain, key)) { "MoQ TLS update rejected" }
                    existing.expiresAt = material.leaf.notAfter.time
                    existing.version = material.version
                } else {
                    stop()
                    val handle = MoqNative.start(material.domain, instanceId, ControlHttpsServer.PORT, chain, key)
                    listener = Listener(handle, material).also { it.start() }
                }
            } finally {
                key.fill(0)
            }
        }.onFailure { Log.w("ScreenMoQ", "MoQ certificate activation failed", it) }
    }

    @Synchronized
    fun stop() {
        val previous = listener
        listener = null
        if (previous != null) MoqNative.stop(previous.handle)
    }

    fun status(captureActive: Boolean): JSONObject = JSONObject()
        .put("available", captureActive && listener?.alive == true)
        .put("url", ENDPOINT)
        .put("namespace", namespace)
        .put("videoTrack", "video")
        .put("frameFormat", "ai-control.screen.v1")
        .put("protocolVersion", "moq-transport-22")
        .put("mediaDatagrams", true)
        .put("videoDatagramRepair", true)
        .put("subscribers", listener?.viewers ?: 0)

    fun issue(origin: String?, host: String?): JSONObject? {
        val current = listener?.takeIf { it.alive } ?: return null
        if (host != "${current.domain}:${ControlHttpsServer.PORT}" || origin != "https://$host") return null
        val token = UUID.randomUUID().toString()
        if (!MoqNative.issue(current.handle, token, UUID.randomUUID().toString(), audio() != null)) return null
        return JSONObject().put("ticket", token).put("expiresInMs", 10_000).put("instanceId", instanceId)
    }

    private inner class Listener(val handle: Long, material: CertificateMaterial) {
        val domain = material.domain
        var version = material.version
        @Volatile var expiresAt = material.leaf.notAfter.time
        @Volatile var viewers = 0
        val alive: Boolean get() = System.currentTimeMillis() < expiresAt && MoqNative.alive(handle)
        private val controls = mutableMapOf<String, ControlSession>()
        private val videoPeers = mutableSetOf<String>()
        private var source: VideoStream? = null
        private var subscription: VideoStream.Subscription? = null
        private val audioPeers = mutableSetOf<String>()
        private var audioSubscription: AudioStream.Subscription? = null

        fun start() {
            Thread(::run, "screen-moq-events").apply { isDaemon = true; start() }
        }

        private fun run() {
            try {
                while (alive) {
                    if (subscription?.closed == true || source != null && stream() !== source) {
                        videoPeers.toList().forEach(::closePeer)
                    }
                    val event = MoqNative.pollEvent(handle)?.let(::JSONObject) ?: continue
                    val id = event.optString("id")
                    when (event.getString("type")) {
                        "opened" -> controls[id] = ControlSession(instanceId, server, backend, { text ->
                            check(MoqNative.result(handle, id, text.toByteArray(Charsets.UTF_8)))
                        }, { MoqNative.closePeer(handle, id) }, dragErrorsOnly = true).also { it.start() }
                        "command" -> controls[id]?.receive(event.getString("message"))
                        "dragMove" -> controls[id]?.receiveMove(event.getString("message"))
                        "video" -> if (event.getBoolean("active")) openVideo(id) else releaseVideo(id)
                        "audio" -> updateAudio(id, event.getBoolean("active"))
                        "keyFrame" -> source?.requestKeyFrame()
                        "closed" -> {
                            val reason = event.optString("reason", "unknown")
                            runCatching { server.diagnostics.closed(event, instanceId, site.gwghome.aicontrol.BuildConfig.VERSION_NAME) }
                                .onFailure { Log.w("ScreenMoQ", "Could not store peer diagnostics", it) }
                            if (reason != "local_close" && reason != "transport_closed") {
                                Log.w("ScreenMoQ", "MoQ peer $id closed: $reason; ${event.optString("detail")}; ${event.optJSONObject("video")}")
                            }
                            closePeer(id)
                        }
                    }
                }
            } catch (error: Exception) {
                Log.w("ScreenMoQ", "MoQ listener ended", error)
            } finally {
                subscription?.close()
                audioSubscription?.close()
                controls.values.forEach { it.close() }
                viewers = 0
                MoqNative.stop(handle)
            }
        }

        private fun openVideo(id: String) {
            if (id in videoPeers) return
            val active = stream()
            val queue = subscription
            val allowed = when {
                active == null -> false
                queue != null -> active === source && queue.setViewers(videoPeers.size + 1)
                else -> runCatching {
                    val next = active.subscribe { /* Closed flag is observed by the event loop. */ }
                    source = active
                    subscription = next
                    Thread({ publish(next) }, "screen-moq-publisher").apply { isDaemon = true; start() }
                }.isSuccess
            }
            if (allowed) {
                videoPeers.add(id)
                viewers = videoPeers.size
                if (!MoqNative.allowVideo(handle, id)) closePeer(id)
            } else closePeer(id)
        }

        private fun publish(queue: VideoStream.Subscription) {
            try {
                while (!queue.closed && alive) {
                    val frame = queue.next() ?: continue
                    if (System.nanoTime() / 1_000 - frame.timestampUs > 250_000 ||
                        !MoqNative.publish(handle, frame.packet(instanceId))) queue.discardPendingFrames()
                }
            } finally {
                queue.close()
            }
        }

        private fun releaseVideo(id: String) {
            if (!videoPeers.remove(id)) return
            viewers = videoPeers.size
            if (videoPeers.isEmpty()) {
                subscription?.close()
                subscription = null
                source = null
            } else subscription?.setViewers(videoPeers.size)
        }

        private fun updateAudio(id: String, active: Boolean) {
            if (!active) {
                if (audioPeers.remove(id) && audioPeers.isEmpty()) {
                    audioSubscription?.close()
                    audioSubscription = null
                }
                return
            }
            if (id !in controls || !audioPeers.add(id) || audioSubscription?.closed == false) return
            val source = audio() ?: return
            val queue = runCatching { source.subscribe {} }.getOrNull() ?: return
            audioSubscription = queue
            Thread({
                try {
                    while (!queue.closed && alive) {
                        val packet = queue.next() ?: continue
                        if (!queue.closed && System.nanoTime() / 1_000 - packet.timestampUs <= 250_000) {
                            MoqNative.publishAudio(handle, packet.timestampUs, packet.packet(instanceId))
                        }
                    }
                } finally {
                    queue.close()
                }
            }, "audio-moq-publisher").apply { isDaemon = true; start() }
        }

        private fun closePeer(id: String) {
            controls.remove(id)?.close()
            MoqNative.closePeer(handle, id)
            releaseVideo(id)
            updateAudio(id, false)
        }
    }

    companion object {
        const val ENDPOINT = "/api/v1/moq"
        const val TICKET_PATH = "$ENDPOINT/ticket"
    }
}
