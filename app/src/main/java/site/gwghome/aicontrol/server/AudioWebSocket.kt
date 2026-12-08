package site.gwghome.aicontrol.server

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import android.util.Log
import site.gwghome.aicontrol.capture.AudioStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioWebSocket(
    handshake: NanoHTTPD.IHTTPSession,
    private val socket: Socket,
    private val instanceId: String,
    private val stream: AudioStream,
) : NanoWSD.WebSocket(handshake) {
    private var subscription: AudioStream.Subscription? = null
    private val window = VideoSendWindow()
    private val disconnected = AtomicBoolean(false)
    private val diagnosticId = Integer.toHexString(System.identityHashCode(this))

    private fun disconnect(reason: String, error: Exception? = null) {
        if (!disconnected.compareAndSet(false, true)) return
        Log.i("PlaybackAudio", "connection=$diagnosticId reason=$reason ${window.diagnostics(System.nanoTime())}", error)
        window.close()
        subscription?.close()
        runCatching { socket.close() }
    }

    override fun onOpen() {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val viewer = stream.subscribe { disconnect("stream_closed") }
            subscription = viewer
            if (disconnected.get()) { viewer.close(); return }
            Thread({
                val watchdog = watches.scheduleAtFixedRate({
                    if (window.expired(System.nanoTime())) disconnect("ack_timeout")
                }, 100, 100, TimeUnit.MILLISECONDS)
                try {
                    while (!viewer.closed && isOpen && window.awaitCredit()) {
                        val audio = viewer.next() ?: continue
                        val now = System.nanoTime()
                        if (now / 1_000 - audio.timestampUs > 250_000) continue
                        val sequence = window.sent(now)
                        val header = JSONObject().put("type", "audio").put("version", 1)
                            .put("sequence", sequence.toString()).put("instanceId", instanceId)
                            .put("generation", audio.generation.toString())
                            .put("timestampUs", audio.timestampUs.toString())
                            .put("codec", "opus").put("sampleRate", 48_000).put("channels", 2)
                            .toString().toByteArray(Charsets.UTF_8)
                        send(ByteBuffer.allocate(4 + header.size + audio.data.size)
                            .putInt(header.size).put(header).put(audio.data).array())
                    }
                } catch (error: Exception) {
                    disconnect("send_failure", error)
                } finally {
                    window.close()
                    watchdog.cancel(false)
                    viewer.close()
                }
            }, "playback-audio-sender").apply { isDaemon = true; start() }
        } catch (error: Exception) { disconnect("open_failure", error) }
    }

    override fun onMessage(message: NanoWSD.WebSocketFrame) {
        if (message.opCode != NanoWSD.WebSocketFrame.OpCode.Text || message.binaryPayload.size > 32) {
            disconnect("invalid_message")
            return
        }
        val text = message.textPayload
        if (text == "ping") return
        if (!text.startsWith("ack:")) { disconnect("unknown_message"); return }
        val value = text.substring(4)
        if (value.isEmpty() || value.any { it !in '0'..'9' } ||
            !window.acknowledge(value.toLongOrNull() ?: -1)) disconnect("invalid_ack")
    }

    override fun onPong(pong: NanoWSD.WebSocketFrame) = Unit
    override fun onException(exception: IOException) = disconnect("read_failure", exception)
    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) =
        disconnect("websocket_close code=$code remote=$initiatedByRemote")

    companion object {
        private val watches = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "playback-audio-watchdog").apply { isDaemon = true }
        }
    }
}
