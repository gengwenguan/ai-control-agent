package site.gwghome.aicontrol.server

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import android.util.Log
import site.gwghome.aicontrol.capture.VideoStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** NanoWSD owns the Upgrade and frame parser; the capture thread never writes to a socket. */
internal class VideoWebSocket(
    handshake: NanoHTTPD.IHTTPSession,
    private val socket: Socket,
    private val instanceId: String,
    private val stream: VideoStream,
) : NanoWSD.WebSocket(handshake) {
    private var subscription: VideoStream.Subscription? = null
    private val window = VideoSendWindow()
    private val diagnosticId = Integer.toHexString(System.identityHashCode(this))

    private fun disconnect(reason: String, error: Exception? = null) {
        Log.w("ScreenVideo", "connection=$diagnosticId reason=$reason ${window.diagnostics(System.nanoTime())}", error)
        window.close()
        runCatching { socket.close() }
        subscription?.close()
    }

    override fun onOpen() {
        Log.i("ScreenVideo", "connection=$diagnosticId opened")
        try {
            // Small delta frames must not wait for Nagle/ACK batching.
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val viewer = stream.subscribe { disconnect("stream_closed") }
            subscription = viewer
            Thread({
                val watchdog = watches.scheduleAtFixedRate({
                    if (window.expired(System.nanoTime())) disconnect("ack_timeout")
                }, 100, 100, TimeUnit.MILLISECONDS)
                try {
                    while (!viewer.closed && isOpen && window.awaitCredit()) {
                        val frame = viewer.next() ?: continue
                        val now = System.nanoTime()
                        if (now / 1000 - frame.timestampUs > 250_000) {
                            viewer.discardPendingFrames()
                            continue
                        }
                        val sequence = window.sent(now)
                        val header = JSONObject()
                            .put("type", "frame").put("version", 1)
                            .put("sequence", sequence.toString())
                            .put("instanceId", instanceId)
                            .put("generation", frame.generation.toString())
                            .put("screenEpoch", frame.screenEpoch.toString())
                            .put("sourceWidth", frame.sourceWidth).put("sourceHeight", frame.sourceHeight)
                            .put("width", frame.width).put("height", frame.height)
                            .put("codec", frame.codec).put("timestampUs", frame.timestampUs.toString())
                            .put("keyFrame", frame.keyFrame).toString().toByteArray(Charsets.UTF_8)
                        val packet = ByteBuffer.allocate(4 + header.size + frame.data.size)
                            .putInt(header.size).put(header).put(frame.data).array()
                        send(packet)
                    }
                } catch (error: Exception) {
                    disconnect("send_failure", error)
                } finally {
                    window.close()
                    watchdog.cancel(false)
                    viewer.close()
                }
            }, "screen-video-sender").apply { isDaemon = true; start() }
        } catch (error: Exception) {
            disconnect("open_failure", error)
        }
    }

    override fun onMessage(message: NanoWSD.WebSocketFrame) {
        if (message.opCode != NanoWSD.WebSocketFrame.OpCode.Text || message.binaryPayload.size > 32) {
            disconnect("invalid_message")
            return
        }
        val text = message.textPayload
        when {
            text == "ping" -> Unit // Client heartbeat keeps the blocking read and dead-peer detection bounded.
            text == "key" -> stream.requestKeyFrame()
            text.startsWith("ack:") -> {
                val value = text.substring(4)
                if (value.isEmpty() || value.any { it !in '0'..'9' } ||
                    !window.acknowledge(value.toLongOrNull() ?: -1)) disconnect("invalid_ack")
            }
            else -> disconnect("unknown_message")
        }
    }

    override fun onPong(pong: NanoWSD.WebSocketFrame) = Unit
    override fun onException(exception: IOException) { disconnect("read_failure", exception) }
    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        disconnect("websocket_close code=$code remote=$initiatedByRemote")
    }

    companion object {
        private val watches = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "screen-video-watchdog").apply { isDaemon = true }
        }
    }
}
