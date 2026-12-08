package site.gwghome.aicontrol.server

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import site.gwghome.aicontrol.control.ControlBackend
import site.gwghome.aicontrol.control.DragCommand
import site.gwghome.aicontrol.control.DragPhase
import java.io.IOException
import java.net.Socket

internal data class ControlRequest(
    val requestId: String,
    val path: String,
    val body: JSONObject,
    val phase: DragPhase?,
    val dragId: String?,
    val group: ControlMoveGroup?,
    val boundary: Boolean,
)

/** Independent of video. Only the worker writes replies or waits for Android gestures. */
internal class ControlWebSocket(
    handshake: NanoHTTPD.IHTTPSession,
    private val socket: Socket,
    private val instanceId: String,
    private val server: ControlHttpServer,
    private val backend: ControlBackend,
) : NanoWSD.WebSocket(handshake) {
    private data class Work(
        val request: ControlRequest?,
        val requestId: String?,
        val result: ControlHttpServer.ApiResult?,
        val clockReceiveTimeUs: Long? = null,
    )
    private val queue = ControlCommandQueue<Work>()
    private val ownedDrags = mutableSetOf<String>() // Worker-owned; never release another viewer's START.
    private val worker = Thread({ runWorker() }, "control-wss-worker").apply { isDaemon = true }

    override fun onOpen() {
        socket.tcpNoDelay = true
        socket.soTimeout = 10_000
        worker.start()
    }

    override fun onMessage(message: NanoWSD.WebSocketFrame) {
        val receivedAtUs = System.nanoTime() / 1_000
        if (message.opCode != NanoWSD.WebSocketFrame.OpCode.Text || message.binaryPayload.size > 16 * 1024) {
            disconnect()
            return
        }
        if (message.textPayload == "ping") return
        if (message.textPayload.startsWith("clock:")) {
            val id = message.textPayload.removePrefix("clock:")
            if (id.length !in 1..128 || !queue.offer(Work(null, id, null, receivedAtUs))) disconnect()
            return
        }
        var request: ControlRequest? = null
        var reserved: ControlRequest? = null
        var requestId: String? = null
        val result = server.actionAttempt {
            val json = JSONObject(message.textPayload)
            requestId = json.optJSONObject("body")?.optString("requestId")?.takeIf { it.length in 1..128 }
            val parsed = server.prepareControlRequest(json)
            requestId = parsed.requestId
            val cached = server.reserveAction(parsed.requestId)
            if (cached == null) {
                reserved = parsed
                request = server.validateControlRequest(parsed)
            }
            cached ?: ControlHttpServer.ApiResult(NanoHTTPD.Response.Status.OK, "{}")
        }
        val parsed = request
        if (parsed == null) reserved?.let { server.completeAction(it.requestId, result) }
        if (!queue.offer(Work(parsed, requestId, if (parsed == null) result else null),
                parsed?.group, parsed?.phase == DragPhase.MOVE, parsed?.boundary == true)) {
            parsed?.let { server.completeAction(it.requestId, cancelled()) }
            disconnect()
        }
    }

    private fun runWorker() {
        try {
            send(JSONObject().put("type", "ready").put("version", 1).put("instanceId", instanceId)
                .put("clockSync", true).toString())
            while (isOpen && !Thread.currentThread().isInterrupted) {
                val entry = queue.take() ?: break
                val work = entry.value
                if (work.clockReceiveTimeUs != null) {
                    val reply = JSONObject().put("type", "clock").put("id", work.requestId)
                        .put("instanceId", instanceId).put("receiveTimeUs", work.clockReceiveTimeUs.toString())
                    send(reply.put("sendTimeUs", (System.nanoTime() / 1_000).toString()).toString())
                    continue
                }
                val request = work.request
                val result = if (request == null) requireNotNull(work.result) else {
                    val action = when {
                        entry.superseded -> ControlHttpServer.ApiResult(NanoHTTPD.Response.Status.ACCEPTED,
                            JSONObject().put("requestId", request.requestId).put("status", "superseded")
                                .put("detail", "未执行的移动已由较新目标替代").toString())
                        request.phase != null && request.phase != DragPhase.START && request.dragId !in ownedDrags ->
                            server.controlProblem(NanoHTTPD.Response.Status.CONFLICT, "drag_not_owned",
                                "该控制连接未建立此拖动，请重新按下")
                        else -> server.actionAttempt { server.executeAction(request.path, request.body) }
                    }
                    server.completeAction(request.requestId, action).also {
                        if (it.status.requestStatus in 200..299 && !entry.superseded) {
                            if (request.phase == DragPhase.START) ownedDrags.add(requireNotNull(request.dragId))
                            if (request.phase == DragPhase.END) ownedDrags.remove(request.dragId)
                        }
                    }
                }
                send(JSONObject().put("type", "result").put("requestId", work.requestId ?: JSONObject.NULL)
                    .put("instanceId", instanceId).put("httpStatus", result.status.requestStatus)
                    .put("body", JSONObject(result.body)).toString())
            }
        } catch (_: Exception) {
            // Interrupted await cancels ActionFuture; AccessibilityBridge releases an executing drag.
        } finally {
            queue.close().forEach { work -> work.request?.let { server.completeAction(it.requestId, cancelled()) } }
            // Enqueue without awaiting on the interrupted worker; a late successful START is owned here too.
            ownedDrags.forEach { backend.drag(DragCommand(it, DragPhase.END)) }
            runCatching { socket.close() }
        }
    }

    private fun cancelled() = server.controlProblem(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
        "control_disconnected", "控制连接已断开，未执行的请求已取消")

    private fun disconnect() {
        runCatching { socket.close() }
        worker.interrupt()
    }

    override fun onPong(pong: NanoWSD.WebSocketFrame) = Unit
    override fun onException(exception: IOException) { disconnect() }
    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        disconnect()
    }
}
