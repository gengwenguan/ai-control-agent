package site.gwghome.aicontrol.server

import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import site.gwghome.aicontrol.control.ControlBackend
import site.gwghome.aicontrol.control.DragCommand
import site.gwghome.aicontrol.control.DragPhase
import java.io.Closeable

internal data class ControlRequest(
    val requestId: String,
    val path: String,
    val body: JSONObject,
    val phase: DragPhase?,
    val dragId: String?,
    val group: ControlMoveGroup?,
    val boundary: Boolean,
)

/** Only this session's worker writes replies or waits for Android gestures. */
internal class ControlSession(
    private val instanceId: String,
    private val server: ControlHttpServer,
    private val backend: ControlBackend,
    private val send: (String) -> Unit,
    private val closeTransport: () -> Unit,
    private val dragErrorsOnly: Boolean = false,
) : Closeable {
    private data class Work(
        val request: ControlRequest?,
        val requestId: String?,
        val result: ControlHttpServer.ApiResult?,
        val clockReceiveTimeUs: Long? = null,
        val errorsOnlyDragId: String? = null,
        val datagram: Boolean = false,
    )
    private val queue = ControlCommandQueue<Work>(discardSuperseded = { work ->
        val request = work.request
        if (work.errorsOnlyDragId != null && request != null) {
            server.completeAction(request.requestId, superseded(request.requestId))
            true
        } else false
    })
    private val ownedDrags = mutableSetOf<String>() // Worker-owned; never release another viewer's START.
    private val worker = Thread({ runWorker() }, "control-session-worker").apply { isDaemon = true }

    fun start() = worker.start()

    fun receiveMove(text: String) {
        if (!dragErrorsOnly) return
        val request = runCatching {
            server.validateControlRequest(server.prepareControlRequest(JSONObject(text)))
        }.getOrNull() ?: return
        if (request.phase != DragPhase.MOVE || request.boundary || request.body.opt("dragErrorsOnly") != true) return
        queue.offerLatestMove(Work(request, request.requestId, null, errorsOnlyDragId = request.dragId, datagram = true))
    }

    fun receive(text: String) {
        val receivedAtUs = System.nanoTime() / 1_000
        if (text == "ping") return
        if (text.startsWith("clock:")) {
            val id = text.removePrefix("clock:")
            if (id.length !in 1..128 ||
                !queue.offer(Work(null, id, null, receivedAtUs), preserveLatestMove = true)) close()
            return
        }
        var request: ControlRequest? = null
        var reserved: ControlRequest? = null
        var requestId: String? = null
        var errorsOnlyDragId: String? = null
        var cachedReply = false
        val result = server.actionAttempt {
            val json = JSONObject(text)
            val body = json.optJSONObject("body")
            requestId = body?.optString("requestId")?.takeIf { it.length in 1..128 }
            if (dragErrorsOnly && json.optString("path") == "/api/v1/actions/drag" &&
                body?.opt("dragErrorsOnly") == true) {
                errorsOnlyDragId = body.optString("dragId")
            }
            val parsed = server.prepareControlRequest(json)
            requestId = parsed.requestId
            val cached = server.reserveAction(parsed.requestId)
            cachedReply = cached != null
            if (cached == null) {
                reserved = parsed
                request = server.validateControlRequest(parsed)
            }
            cached ?: ControlHttpServer.ApiResult(NanoHTTPD.Response.Status.OK, "{}")
        }
        val parsed = request
        // A retry must not release the current gesture based on an earlier result.
        if (errorsOnlyDragId != null && (cachedReply ||
                (reserved == null && JSONObject(result.body).optString("code") == "duplicate_request_in_progress"))) return
        if (parsed == null) reserved?.let { server.completeAction(it.requestId, result) }
        if (!queue.offer(Work(parsed, requestId, if (parsed == null) result else null,
                errorsOnlyDragId = errorsOnlyDragId),
                parsed?.group, parsed?.phase == DragPhase.MOVE, parsed?.boundary == true)) {
            parsed?.let { server.completeAction(it.requestId, cancelled()) }
            close()
        }
    }

    private fun runWorker() {
        try {
            val ready = JSONObject().put("type", "ready").put("version", 1).put("instanceId", instanceId)
                .put("clockSync", true)
            if (dragErrorsOnly) ready.put("dragErrorsOnly", true)
            send(ready.toString())
            var failedDragId: String? = null
            var activeMoveGroup: ControlMoveGroup? = null
            while (!Thread.currentThread().isInterrupted) {
                val entry = queue.take() ?: break
                val work = entry.value
                if (work.clockReceiveTimeUs != null) {
                    val reply = JSONObject().put("type", "clock").put("id", work.requestId)
                        .put("instanceId", instanceId).put("receiveTimeUs", work.clockReceiveTimeUs.toString())
                    send(reply.put("sendTimeUs", (System.nanoTime() / 1_000).toString()).toString())
                    continue
                }
                val request = work.request
                val errorsOnlyId = work.errorsOnlyDragId
                val alreadyFailed = errorsOnlyId != null && errorsOnlyId == failedDragId
                if (work.datagram && (request?.group != activeMoveGroup || errorsOnlyId !in ownedDrags || alreadyFailed)) continue
                val result = if (request == null) requireNotNull(work.result) else {
                    val action = when {
                        entry.superseded -> superseded(request.requestId)
                        alreadyFailed ||
                            request.phase != null && request.phase != DragPhase.START && request.dragId !in ownedDrags ->
                            server.controlProblem(NanoHTTPD.Response.Status.CONFLICT, "drag_not_owned",
                                "该控制连接未建立此拖动，请重新按下")
                        else -> server.actionAttempt {
                            val beforeLift = errorsOnlyId != null && request.phase == DragPhase.MOVE &&
                                request.boundary && request.body.opt("beforeLift") == true
                            server.executeAction(request.path, request.body, immediateIfUnchanged = beforeLift)
                        }
                    }
                    (if (work.datagram) action else server.completeAction(request.requestId, action)).also {
                        if (it.status.requestStatus in 200..299 && !entry.superseded && !work.datagram) {
                            if (request.phase == DragPhase.START) ownedDrags.add(requireNotNull(request.dragId))
                            if (request.phase == DragPhase.END) ownedDrags.remove(request.dragId)
                            if (request.group != null) activeMoveGroup = request.group
                            else if (activeMoveGroup?.dragId == request.dragId) activeMoveGroup = null
                        }
                    }
                }
                val httpStatus = result.status.requestStatus
                if (errorsOnlyId != null && (httpStatus in 200..299 || alreadyFailed)) continue
                val body = JSONObject(result.body)
                if (errorsOnlyId != null) {
                    // Following snapshots were collected before the browser heard about
                    // the failure. They cannot continue this gesture.
                    failedDragId = errorsOnlyId
                    val owned = ownedDrags.remove(errorsOnlyId)
                    if (activeMoveGroup?.dragId == errorsOnlyId) activeMoveGroup = null
                    if (request?.phase == DragPhase.END && body.optString("code") == "drag_not_active") continue
                    if (owned) backend.drag(DragCommand(errorsOnlyId, DragPhase.END))
                }
                val reply = JSONObject().put("type", if (errorsOnlyId == null) "result" else "dragError")
                    .put("requestId", work.requestId ?: JSONObject.NULL)
                    .put("instanceId", instanceId).put("httpStatus", httpStatus).put("body", body)
                if (errorsOnlyId != null) reply.put("dragId", errorsOnlyId)
                send(reply.toString())
            }
        } catch (_: Exception) {
            // Interrupted await cancels ActionFuture; AccessibilityBridge releases an executing drag.
        } finally {
            queue.close().forEach { work -> work.request?.let { server.completeAction(it.requestId, cancelled()) } }
            // Enqueue without awaiting on the interrupted worker; a late successful START is owned here too.
            ownedDrags.forEach { backend.drag(DragCommand(it, DragPhase.END)) }
            runCatching(closeTransport)
        }
    }

    private fun superseded(requestId: String) = ControlHttpServer.ApiResult(NanoHTTPD.Response.Status.ACCEPTED,
        JSONObject().put("requestId", requestId).put("status", "superseded")
            .put("detail", "未执行的移动已由较新目标替代").toString())

    private fun cancelled() = server.controlProblem(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
        "control_disconnected", "控制连接已断开，未执行的请求已取消")

    override fun close() {
        runCatching(closeTransport)
        worker.interrupt()
    }
}
