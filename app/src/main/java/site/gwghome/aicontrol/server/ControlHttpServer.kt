package site.gwghome.aicontrol.server

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import site.gwghome.aicontrol.capture.CaptureConfig
import site.gwghome.aicontrol.capture.CaptureSchedule
import site.gwghome.aicontrol.capture.CaptureStatus
import site.gwghome.aicontrol.capture.FrameReference
import site.gwghome.aicontrol.capture.FrameStore
import site.gwghome.aicontrol.capture.ScreenFrame
import site.gwghome.aicontrol.capture.CaptureDemand
import site.gwghome.aicontrol.capture.VideoStream
import site.gwghome.aicontrol.capture.AudioStream
import site.gwghome.aicontrol.capture.PlaybackAudioEncoder
import site.gwghome.aicontrol.DeviceProfile
import site.gwghome.aicontrol.BuildConfig
import site.gwghome.aicontrol.control.AccessibilityBridge
import site.gwghome.aicontrol.control.ActionOutcome
import site.gwghome.aicontrol.control.ActionFuture
import site.gwghome.aicontrol.control.ActionResultCode
import site.gwghome.aicontrol.control.AppCatalog
import site.gwghome.aicontrol.control.CoordinateMapper
import site.gwghome.aicontrol.control.ControlBackend
import site.gwghome.aicontrol.control.DeviceState
import site.gwghome.aicontrol.control.DragCommand
import site.gwghome.aicontrol.control.DragController
import site.gwghome.aicontrol.control.DragInfo
import site.gwghome.aicontrol.control.DragPhase
import site.gwghome.aicontrol.control.DragPointer
import site.gwghome.aicontrol.control.FocusDirection
import site.gwghome.aicontrol.control.NodeOperation
import site.gwghome.aicontrol.control.UiNodeCondition
import site.gwghome.aicontrol.control.UiBounds
import site.gwghome.aicontrol.control.UiReadException
import site.gwghome.aicontrol.control.UiSnapshot
import site.gwghome.aicontrol.control.UiWaitCondition
import site.gwghome.aicontrol.control.UnlockController
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.LinkedHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class ControlHttpServer(
    context: Context,
    private val frameStore: FrameStore,
    host: String = DEFAULT_HOST,
    port: Int = DEFAULT_PORT,
    private val backend: ControlBackend = AccessibilityBridge,
    private val assetLoader: ((String) -> ByteArray)? = null,
    private val captureDemand: (() -> CaptureDemand?)? = null,
    private val httpsStatus: (() -> JSONObject?)? = null,
    private val videoStream: (() -> VideoStream?)? = null,
    private val audioStream: (() -> AudioStream?)? = null,
) : NanoWSD(host, port) {
    private val appContext = context.applicationContext ?: context
    private val profile = DeviceProfile.detect(appContext)
    private val appCatalog = AppCatalog(appContext)
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val volumeLock = Any()
    private val actionLock = Any()
    private val inFlightRequestIds = mutableSetOf<String>()
    private val completedActions = LinkedHashMap<String, ApiResult>()
    private val instanceId = UUID.randomUUID().toString()
    private val connectionSocket = ThreadLocal<Socket>()
    internal val diagnostics = WebDiagnostics(java.io.File(appContext.filesDir, "web-diagnostics"))
    private val projectionVideo: () -> VideoStream? =
        { videoStream?.invoke()?.takeIf { !profile.isTv && frameStore.status().projectionActive } }
    private val playbackAudio: () -> AudioStream? =
        { if (audioUnavailableReason() == null) audioStream?.invoke() else null }
    internal val moq = MoqVideoController(instanceId, this, backend, projectionVideo, playbackAudio)
    internal val hub = MoqHubController(appContext, instanceId, this, backend, projectionVideo, playbackAudio,
        supportsAudio = { opusEncoderAvailable })

    internal fun executeConnection(socket: Socket, input: InputStream, temporary: TempFileManager) {
        connectionSocket.set(socket)
        try {
            // NanoWSD writes frame-header bytes separately, then flushes each complete frame.
            HTTPSession(temporary, input, socket.getOutputStream().buffered()).execute()
        } finally {
            connectionSocket.remove()
        }
    }

    // NanoWSD disables gzip by default. Opt in only for the MoQ module;
    // WebSocket upgrades and the other response types retain that default.
    override fun useGzipWhenAccepted(response: Response): Boolean =
        response.status == Response.Status.OK && response.mimeType == "text/javascript; charset=utf-8"

    override fun openWebSocket(handshake: IHTTPSession): WebSocket =
        if (handshake.uri == "/api/v1/control") {
            ControlWebSocket(handshake, requireNotNull(connectionSocket.get()), instanceId, this, backend)
        } else if (handshake.uri == "/api/v1/screen/audio") {
            AudioWebSocket(handshake, requireNotNull(connectionSocket.get()), instanceId,
                requireNotNull(audioStream?.invoke()))
        } else {
            VideoWebSocket(handshake, requireNotNull(connectionSocket.get()), instanceId,
                requireNotNull(videoStream?.invoke()))
        }

    override fun createClientHandler(acceptSocket: Socket, inputStream: InputStream): ClientHandler =
        NoReverseDnsClientHandler(inputStream, acceptSocket)

    override fun serve(session: IHTTPSession): Response {
        return try {
            if (isWebsocketRequested(session)) {
                val socket = connectionSocket.get()
                val origin = session.headers["origin"]
                val expected = "https://${session.headers["host"]}"
                when {
                    session.method != Method.GET || session.uri !in setOf("/api/v1/screen/video", "/api/v1/screen/audio", "/api/v1/control") ->
                        problemResponse(ApiProblem(Response.Status.NOT_FOUND, "not_found", "接口不存在"))
                    socket !is javax.net.ssl.SSLSocket ->
                        problemResponse(ApiProblem(Response.Status.BAD_REQUEST, "wss_required", "长连接需要 HTTPS/WSS"))
                    origin != expected ->
                        problemResponse(ApiProblem(Response.Status.FORBIDDEN, "invalid_origin", "长连接仅接受同源页面"))
                    session.uri == "/api/v1/screen/video" &&
                        (profile.isTv || videoStream?.invoke() == null || !frameStore.status().projectionActive) ->
                        problemResponse(ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "video_unavailable", "视频需要手机录屏授权"))
                    session.uri == "/api/v1/screen/audio" ->
                        audioUnavailableReason()?.let {
                            problemResponse(ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "audio_unavailable", it))
                        } ?: super.serve(session)
                    else -> super.serve(session)
                }
            } else route(session)
        } catch (problem: ApiProblem) {
            problemResponse(problem)
        } catch (_: JSONException) {
            problemResponse(
                ApiProblem(
                    Response.Status.BAD_REQUEST,
                    "invalid_json",
                    "请求体不是有效的 JSON",
                ),
            )
        } catch (_: IOException) {
            problemResponse(
                ApiProblem(
                    Response.Status.BAD_REQUEST,
                    "invalid_request_body",
                    "无法读取请求体",
                ),
            )
        } catch (_: Exception) {
            problemResponse(
                ApiProblem(
                    Response.Status.INTERNAL_ERROR,
                    "internal_error",
                    "请求执行失败",
                ),
            )
        }
    }

    private fun route(session: IHTTPSession): Response {
        val path = session.uri
        if (session.method == Method.GET && path == "/") {
            return bundledWebResponse()
        }
        if (session.method == Method.GET && path == "/app.css") {
            return assetResponse("web/app.css", "text/css; charset=utf-8")
        }
        if (session.method == Method.GET && path == "/app.js") {
            return assetResponse("web/app.js", "application/javascript; charset=utf-8")
        }
        if (session.method == Method.GET && path == "/diagnostics.js") {
            return assetResponse("web/diagnostics.js", "application/javascript; charset=utf-8")
        }
        if (session.method == Method.GET && path == "/manifest.webmanifest") {
            return assetResponse("web/manifest.webmanifest", "application/manifest+json; charset=utf-8")
        }
        if (session.method == Method.GET && path == "/icon.svg") {
            return assetResponse("web/icon.svg", "image/svg+xml")
        }
        if (session.method == Method.GET && path == "/moq.js" && BuildConfig.MOQ_ENABLED) {
            return assetResponse("moq.js", "text/javascript; charset=utf-8")
        }
        if (session.method == Method.GET && path == "/api/v1/health") {
            return jsonResponse(
                Response.Status.OK,
                JSONObject()
                    .put("ok", true)
                    .put("service", SERVICE_NAME)
                    .put("time", timestamp()),
            )
        }

        return when {
            session.method == Method.GET && path == "/api/v1/status" -> statusResponse()
            session.method == Method.POST && path == MoqVideoController.TICKET_PATH -> moqTicket(session)
            path == WebDiagnostics.PATH && session.method in setOf(Method.GET, Method.POST) -> webDiagnostics(session)
            session.method == Method.GET && path == GUIDE_PATH -> guideResponse()
            session.method == Method.GET && path == "/api/v1/apps" -> appsResponse(session)
            session.method == Method.GET && path == "/api/v1/ui" -> uiResponse()
            session.method == Method.GET && path == "/api/v1/drag" -> dragStatusResponse()
            session.method == Method.POST && path == "/api/v1/ui/wait" -> waitForUiResponse(session)
            session.method == Method.GET && path == "/api/v1/screen/latest" ->
                latestFrameMetadataResponse()
            session.method == Method.GET && path == "/api/v1/screen/latest.jpg" ->
                latestFrameImageResponse(session)
            session.method == Method.GET && path.matches(FRAME_PATH_REGEX) ->
                frameResponse(path)
            session.method == Method.GET && path == "/api/v1/config/capture" ->
                captureConfigResponse()
            session.method == Method.POST && path == "/api/v1/config/capture" ->
                updateCaptureConfigResponse(session)
            session.method == Method.GET && path == "/api/v1/openapi.yaml" ->
                assetResponse("openapi.yaml", "application/yaml; charset=utf-8")
            session.method == Method.POST && path in ACTION_PATHS -> {
                if (path == SCREEN_HINT_PATH) {
                    val socket = connectionSocket.get()
                    val origin = session.headers["origin"]
                    val secure = socket is javax.net.ssl.SSLSocket
                    if ((!secure && socket?.inetAddress?.isLoopbackAddress != true) ||
                        (origin != null && (!secure || origin != "https://${session.headers["host"]}"))) {
                        throw ApiProblem(Response.Status.FORBIDDEN, "hint_transport_required",
                            "屏幕提示需要可信控制网络内的 HTTPS 或本机回环连接")
                    }
                }
                val body = readJsonBody(session)
                apiResultResponse(executeOnce(requireRequestId(body)) { executeAction(path, body) })
            }
            else -> problemResponse(
                ApiProblem(Response.Status.NOT_FOUND, "not_found", "接口不存在"),
            )
        }
    }

    private fun moqTicket(session: IHTTPSession): Response {
        val host = session.headers["host"]
        val origin = session.headers["origin"]
        if (connectionSocket.get() !is javax.net.ssl.SSLSocket || host == null || origin != "https://$host") {
            throw ApiProblem(Response.Status.FORBIDDEN, "invalid_origin", "MoQ 连接凭据仅接受同源 HTTPS 请求")
        }
        if (!profile.isTv && videoStream?.invoke() != null && frameStore.status().projectionActive) {
            moq.issue(origin, host)?.let { return jsonResponse(Response.Status.OK, it) }
        }
        throw ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "moq_unavailable", "MoQ 暂不可用")
    }

    private fun webDiagnostics(session: IHTTPSession): Response {
        if (session.method == Method.POST &&
            (connectionSocket.get() !is javax.net.ssl.SSLSocket ||
                session.headers["origin"] != "https://${session.headers["host"]}")) {
            throw ApiProblem(Response.Status.FORBIDDEN, "invalid_origin", "诊断上传仅接受同源 HTTPS 请求")
        }
        return try {
            val body = if (session.method == Method.POST) {
                diagnostics.accept(readJsonBody(session), instanceId, BuildConfig.VERSION_NAME)
            } else {
                diagnostics.query(session.parameters["sessionId"]?.firstOrNull(), session.parameters["peerId"]?.firstOrNull())
            }
            jsonResponse(Response.Status.OK, body)
        } catch (_: IllegalArgumentException) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_diagnostics", "诊断批次格式无效")
        }
    }

    private fun statusResponse(): Response {
        val receiveTimeUs = System.nanoTime() / 1_000
        val body = statusJson()
        body.put("clock", JSONObject()
            .put("receiveTimeUs", receiveTimeUs.toString())
            .put("sendTimeUs", (System.nanoTime() / 1_000).toString()))
        return jsonResponse(Response.Status.OK, body)
    }

    private val opusEncoderAvailable by lazy {
        Build.VERSION.SDK_INT >= 29 && PlaybackAudioEncoder.supported()
    }

    private fun audioUnavailableReason(): String? = when {
        profile.isTv || Build.VERSION.SDK_INT < 29 -> "播放声音采集需要 Android 10 及以上手机"
        appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED ->
            "请在手机增强设置中授权播放声音采集"
        audioStream?.invoke() == null || !frameStore.status().projectionActive -> "播放声音采集需要手机录屏授权"
        !opusEncoderAvailable -> "手机没有可用的 Opus 编码器"
        else -> audioStream?.invoke()?.error
    }

    private fun statusJson(): JSONObject {
        val demand = captureDemand?.invoke()
        val schedule = demand?.schedule()
        val capture = frameStore.status()
        val captureAvailable = demand?.isAvailable ?: capture.projectionActive
        val mediaVolume = mediaVolumeJson()
        val audioReason = audioUnavailableReason()
        return JSONObject()
            .put("service", SERVICE_NAME)
            .put("instanceId", instanceId)
            .put("app", JSONObject().put("versionName", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE))
            .put("diagnostics", JSONObject().put("web", WebDiagnostics.PATH).put("intervalMs", 30_000).put("retentionHours", 48))
            .put("controlBackend", backend.name)
            .put("controlConnected", backend.isConnected)
            .put("deviceType", profile.type)
            .put(
                "capabilities",
                JSONObject()
                    .put("screenCapture", captureAvailable)
                    .put("screenVideo", !profile.isTv && videoStream?.invoke() != null && capture.projectionActive)
                    .put("playbackAudio", audioReason == null)
                    .put("mediaVolume", mediaVolume.getBoolean("available"))
                    .put("coordinateGestures", captureAvailable && backend.isGestureAvailable)
                    .put("continuousDrag", captureAvailable && backend.isDragAvailable)
                    .put("maxTouchPoints", backend.maxTouchPoints)
                    .put("maxTouchStarts", backend.maxTouchStarts ?: JSONObject.NULL)
                    .put("nodeActions", backend.isUiAvailable)
                    .put("focusNavigation", profile.isTv && (backend.nativeKeyInjection || backend.isUiAvailable))
                    .put("focusBackend", backend.name)
                    .put("nativeKeyInjection", backend.nativeKeyInjection)
                    .put("appLaunch", backend.isConnected)
                    .put("textInput", backend.isTextInputAvailable)
                    .put("globalActions", backend.isConnected)
                    .put("unlockToHome", !profile.isTv && backend.isUnlockAvailable)
                    .put("screenHint", !profile.isTv && backend.isScreenHintAvailable),
            )
            .put("deviceState", deviceStateJson())
            .put("mediaVolume", mediaVolume)
            .put("authenticationRequired", false)
            .put("https", httpsStatus?.invoke() ?: JSONObject()
                .put("enabled", false).put("active", false).put("port", 9443)
                .put("state", "unavailable").put("syncState", "unavailable"))
            .put("guideUrl", GUIDE_PATH)
            .put("openapiUrl", "/api/v1/openapi.yaml")
            .put("accessibilityConnected", backend.name == "accessibility" && backend.isConnected)
            .put("textInputAvailable", backend.isTextInputAvailable)
            .put("uiAvailable", backend.isUiAvailable)
            .put("dragAvailable", backend.isDragAvailable)
            .put("capture", captureJson(capture, demand, schedule))
            .put("video", JSONObject()
                .put("available", !profile.isTv && videoStream?.invoke() != null && capture.projectionActive)
                .put("active", videoStream?.invoke()?.active == true)
                .put("subscribers", videoStream?.invoke()?.subscriberCount ?: 0)
                .put("url", "/api/v1/screen/video").put("transport", "wss")
                .put("codec", "h264").put("maxFps", 30).put("maxDimension", 1280))
            .put("moq", moq.status(!profile.isTv && videoStream?.invoke() != null && capture.projectionActive))
            .put("audio", JSONObject()
                .put("available", audioReason == null)
                .put("reason", audioReason ?: JSONObject.NULL)
                .put("active", audioStream?.invoke()?.active == true)
                .put("subscribers", audioStream?.invoke()?.subscriberCount ?: 0)
                .put("url", "/api/v1/screen/audio").put("transport", "wss")
                .put("source", "playback").put("codec", "opus").put("sampleRate", 48_000).put("channels", 2))
            .put(
                "server",
                JSONObject()
                    .put("host", DEFAULT_HOST)
                    .put("port", listeningPort),
            )
    }

    private fun guideResponse(): Response {
        val deviceContext = JSONObject()
            .put("observedAt", timestamp())
            .put(
                "device",
                JSONObject()
                    .put("manufacturer", Build.MANUFACTURER)
                    .put("model", Build.MODEL)
                    .put("device", Build.DEVICE)
                    .put("androidVersion", Build.VERSION.RELEASE)
                    .put("sdkInt", Build.VERSION.SDK_INT),
            )
            .put(
                "app",
                JSONObject()
                    .put("packageName", BuildConfig.APPLICATION_ID)
                    .put("versionName", BuildConfig.VERSION_NAME)
                    .put("versionCode", BuildConfig.VERSION_CODE),
            )
            .put("runtime", statusJson())
        val source = if (profile.isTv) {
            readAsset("tv-guide.md").toString(Charsets.UTF_8)
        } else {
            readAsset("ai-guide.md").toString(Charsets.UTF_8) + "\n\n" +
                readAsset("drag-guide.md").toString(Charsets.UTF_8)
        }
        val guide = source
            .replace("<!-- CURRENT_DEVICE_JSON -->", "```json\n${deviceContext.toString(2)}\n```")
        return fixedAssetResponse(
            guide.toByteArray(Charsets.UTF_8),
            "text/markdown; charset=utf-8",
        )
    }

    private fun uiResponse(): Response =
        jsonResponse(
            Response.Status.OK,
            uiJson(awaitUi(backend.observeUi(), UI_RESPONSE_GRACE_MS)),
        )

    private fun waitForUiResponse(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val node = if (body.has("node")) {
            val selector = body.get("node") as? JSONObject ?: throw ApiProblem(
                Response.Status.BAD_REQUEST, "invalid_field", "字段 node 必须为对象",
            )
            parseNodeCondition(selector)
        } else {
            null
        }
        val condition = UiWaitCondition(
            packageName = body.optionalUiString("packageName", allowEmpty = false),
            node = node,
            focusedEditable = body.optionalUiBoolean("focusedEditable"),
        )
        if (!condition.hasCondition) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST, "missing_condition", "至少需要提供一个页面等待条件",
            )
        }
        val timeoutMs = if (body.has("timeoutMs")) {
            val value = (body.get("timeoutMs") as? Number)?.toDouble()
            if (value == null || !value.isFinite() || value % 1.0 != 0.0 ||
                value < 0 || value > MAX_UI_WAIT_MS
            ) {
                throw ApiProblem(
                    Response.Status.BAD_REQUEST, "invalid_timeout", "timeoutMs 必须为 0 到 $MAX_UI_WAIT_MS 的整数",
                )
            }
            value.toLong()
        } else {
            DEFAULT_UI_WAIT_MS
        }
        val result = awaitUi(
            backend.waitForUi(condition, timeoutMs),
            timeoutMs + UI_RESPONSE_GRACE_MS,
        )
        return jsonResponse(
            if (result.matched) Response.Status.OK else Response.Status.REQUEST_TIMEOUT,
            JSONObject()
                .put("matched", result.matched)
                .put("elapsedMs", result.elapsedMs)
                .put("ui", result.ui?.let(::uiJson) ?: JSONObject.NULL),
        )
    }

    private fun <T> awaitUi(future: ActionFuture<T>, timeoutMs: Long): T =
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(false)
            throw ApiProblem(
                Response.Status.SERVICE_UNAVAILABLE, "ui_read_timeout", "读取页面控件等待超时",
            )
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is UiReadException) {
                throw ApiProblem(Response.Status.SERVICE_UNAVAILABLE, cause.code, cause.message)
            }
            throw error
        } catch (_: InterruptedException) {
            future.cancel(false)
            Thread.currentThread().interrupt()
            throw ApiProblem(
                Response.Status.SERVICE_UNAVAILABLE, "ui_read_interrupted", "页面控件请求已中断",
            )
        }

    private fun JSONObject.optionalUiString(name: String, allowEmpty: Boolean = true): String? {
        if (!has(name)) return null
        val value = get(name) as? String
        if (value == null || (!allowEmpty && value.isBlank())) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST, "invalid_field", "字段 $name 必须为${if (allowEmpty) "" else "非空"}字符串",
            )
        }
        return value
    }

    private fun JSONObject.optionalUiBoolean(name: String): Boolean? {
        if (!has(name)) return null
        return get(name) as? Boolean ?: throw ApiProblem(
            Response.Status.BAD_REQUEST, "invalid_field", "字段 $name 必须为布尔值",
        )
    }

    private fun parseNodeCondition(selector: JSONObject): UiNodeCondition =
        UiNodeCondition(
            text = selector.optionalUiString("text"),
            textContains = selector.optionalUiString("textContains"),
            contentDescription = selector.optionalUiString("contentDescription"),
            resourceId = selector.optionalUiString("resourceId", allowEmpty = false),
            className = selector.optionalUiString("className", allowEmpty = false),
            clickable = selector.optionalUiBoolean("clickable"),
            editable = selector.optionalUiBoolean("editable"),
            enabled = selector.optionalUiBoolean("enabled"),
            focused = selector.optionalUiBoolean("focused"),
            focusable = selector.optionalUiBoolean("focusable"),
            bounds = if (selector.has("bounds")) {
                val bounds = selector.requireObject("bounds")
                fun coordinate(name: String): Int {
                    val value = (bounds.get(name) as? Number)?.toDouble()
                    if (value == null || !value.isFinite() || value % 1.0 != 0.0 ||
                        value < Int.MIN_VALUE || value > Int.MAX_VALUE
                    ) {
                        throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_field", "bounds.$name 必须为整数")
                    }
                    return value.toInt()
                }
                UiBounds(coordinate("left"), coordinate("top"), coordinate("right"), coordinate("bottom"))
            } else null,
            present = selector.optionalUiBoolean("present") ?: true,
        ).also {
            if (!it.hasSelector) {
                throw ApiProblem(Response.Status.BAD_REQUEST, "missing_condition", "至少需要一个控件匹配条件")
            }
        }

    private fun nodeActionResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            val operation = try {
                NodeOperation.valueOf(body.requireStrictString("action").uppercase())
            } catch (_: IllegalArgumentException) {
                throw ApiProblem(
                    Response.Status.BAD_REQUEST, "invalid_node_action",
                    "action 必须为 CLICK、FOCUS、SCROLL_FORWARD 或 SCROLL_BACKWARD",
                )
            }
            val selector = parseNodeCondition(body.requireObject("selector"))
            if (!selector.present) {
                throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_selector", "控件操作不支持 present:false")
            }
            val packageName = body.optionalUiString("packageName", allowEmpty = false)
            actionResult(requestId, awaitAction(backend.node(operation, selector, packageName)))
        }
    }

    private fun focusActionResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            if (!profile.isTv) {
                throw ApiProblem(Response.Status.CONFLICT, "unsupported_device", "焦点方向导航仅在 TV 模式开放")
            }
            val direction = try {
                FocusDirection.valueOf(body.requireStrictString("direction").uppercase())
            } catch (_: IllegalArgumentException) {
                throw ApiProblem(
                    Response.Status.BAD_REQUEST, "invalid_direction", "direction 必须为 UP、DOWN、LEFT、RIGHT 或 CENTER",
                )
            }
            val packageName = body.optionalUiString("packageName", allowEmpty = false)
            actionResult(requestId, awaitAction(backend.focus(direction, packageName)))
        }
    }

    private fun awaitAction(
        future: ActionFuture<ActionOutcome>,
        timeoutMs: Long = ACTION_TIMEOUT_MILLIS,
        timeoutDetail: String = "动作等待超时；未执行的请求已取消，已开始的动作可能已生效，请观察页面确认结果",
        interruptedDetail: String = "动作请求已中断；未执行的请求已取消，请观察页面确认结果",
    ): ActionOutcome = try {
        future.await(timeoutMs)
    } catch (_: TimeoutException) {
        throw ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "action_timeout", timeoutDetail)
    } catch (_: InterruptedException) {
        throw ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "action_interrupted", interruptedDetail)
    }

    private fun uiJson(ui: UiSnapshot): JSONObject =
        JSONObject()
            .put("snapshotId", ui.snapshotId)
            .put("observedAt", timestamp(ui.observedAtMillis))
            .put("windowId", ui.windowId)
            .put("windowType", ui.windowType ?: JSONObject.NULL)
            .put("packageName", ui.packageName ?: JSONObject.NULL)
            .put("screen", JSONObject().put("width", ui.screenWidth).put("height", ui.screenHeight))
            .put("truncated", ui.truncated)
            .put(
                "nodes",
                JSONArray().apply {
                    ui.nodes.forEach { node ->
                        put(
                            JSONObject()
                                .put("id", node.id)
                                .put("parentId", node.parentId ?: JSONObject.NULL)
                                .put("text", node.text ?: JSONObject.NULL)
                                .put("contentDescription", node.contentDescription ?: JSONObject.NULL)
                                .put("hintText", node.hintText ?: JSONObject.NULL)
                                .put("resourceId", node.resourceId ?: JSONObject.NULL)
                                .put("className", node.className ?: JSONObject.NULL)
                                .put(
                                    "bounds",
                                    JSONObject().put("left", node.bounds.left).put("top", node.bounds.top)
                                        .put("right", node.bounds.right).put("bottom", node.bounds.bottom),
                                )
                                .put("clickable", node.clickable)
                                .put("editable", node.editable)
                                .put("enabled", node.enabled)
                                .put("focused", node.focused)
                                .put("focusable", node.focusable)
                                .put("scrollable", node.scrollable)
                                .put("longClickable", node.longClickable)
                                .put("checkable", node.checkable)
                                .put("checked", node.checked)
                                .put("selected", node.selected)
                                .put("password", node.password),
                        )
                    }
                },
            )

    private fun latestFrameMetadataResponse(): Response {
        val frame = requestedLatestFrame() ?: throw ApiProblem(
            Response.Status.SERVICE_UNAVAILABLE,
            "frame_unavailable",
            "当前没有可用的屏幕画面",
        )
        return jsonResponse(Response.Status.OK, frameJson(frame))
    }

    private fun appsResponse(session: IHTTPSession): Response {
        val query = session.parameters["query"]?.firstOrNull()?.trim().orEmpty()
        val apps = appCatalog.list(query)
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("query", query)
                .put("total", apps.size)
                .put(
                    "apps",
                    JSONArray().apply {
                        apps.forEach { app ->
                            put(
                                JSONObject()
                                    .put("packageName", app.packageName)
                                    .put("label", app.label)
                                    .put(
                                        "launch",
                                        JSONObject()
                                            .put("method", "POST")
                                            .put("path", LAUNCH_APP_PATH)
                                            .put("body", JSONObject().put("packageName", app.packageName))
                                            .put("requiredFields", JSONArray(listOf("requestId"))),
                                    )
                                    .put(
                                        "launchIntent",
                                        JSONObject()
                                            .put("action", app.launchIntent.action)
                                            .put(
                                                "categories",
                                                JSONArray(app.launchIntent.categories?.sorted() ?: emptyList<String>()),
                                            )
                                            .put(
                                                "component",
                                                app.launchIntent.component?.flattenToString() ?: JSONObject.NULL,
                                            )
                                            .put("flags", app.launchIntent.flags),
                                    ),
                            )
                        }
                    },
                ),
        )
    }

    private fun launchAppResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            val packageName = body.requireString("packageName")
            val intent = appCatalog.launchIntent(packageName) ?: throw ApiProblem(
                Response.Status.NOT_FOUND,
                "app_not_launchable",
                "未找到该应用的启动入口，应用可能未安装、已停用或没有可启动的界面",
            )
            val outcome = awaitAction(backend.launchApp(intent))
            actionResult(requestId, outcome, packageName)
        }
    }

    private fun textInputResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            if (!body.has("text") || body.isNull("text")) {
                throw ApiProblem(Response.Status.BAD_REQUEST, "missing_field", "缺少字段：text")
            }
            val text = body.get("text") as? String ?: throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "invalid_field",
                "字段 text 必须为字符串",
            )
            val packageName = if (body.has("packageName")) body.requireString("packageName") else null
            val outcome = awaitAction(
                backend.setText(text, packageName),
                timeoutDetail = "文字输入等待超时；未执行的请求已取消，请观察输入框当前内容再决定是否重试",
            )
            if (outcome.code != ActionResultCode.COMPLETED) {
                throw ApiProblem(
                    if (outcome.code == ActionResultCode.UNAVAILABLE) {
                        Response.Status.SERVICE_UNAVAILABLE
                    } else {
                        Response.Status.CONFLICT
                    },
                    outcome.errorCode ?: "accessibility_unavailable",
                    outcome.detail,
                )
            }
            actionResult(requestId, outcome)
        }
    }

    private fun captureConfigResponse(): Response =
        jsonResponse(Response.Status.OK, captureConfigJson(frameStore.captureConfig()))

    private fun updateCaptureConfigResponse(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val jpegQuality = if (body.has("jpegQuality")) body.optInt("jpegQuality", -1) else null
        val frameIntervalMs = if (body.has("frameIntervalMs")) {
            body.optInt("frameIntervalMs", -1)
        } else {
            null
        }
        if (jpegQuality != null && jpegQuality !in MIN_JPEG_QUALITY..MAX_JPEG_QUALITY) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "invalid_jpeg_quality",
                "jpegQuality 必须位于 $MIN_JPEG_QUALITY 到 $MAX_JPEG_QUALITY 之间",
            )
        }
        if (frameIntervalMs != null && frameIntervalMs !in FrameStore.FRAME_INTERVAL_OPTIONS_MS) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "invalid_frame_interval",
                "frameIntervalMs 必须为 ${FrameStore.FRAME_INTERVAL_OPTIONS_MS} 之一",
            )
        }
        if (jpegQuality == null && frameIntervalMs == null) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "missing_capture_config",
                "请提供 jpegQuality 或 frameIntervalMs",
            )
        }
        return jsonResponse(
            Response.Status.OK,
            captureConfigJson(frameStore.updateCaptureConfig(jpegQuality, frameIntervalMs)),
        )
    }

    private fun latestFrameImageResponse(session: IHTTPSession): Response {
        val frame = requestedLatestFrame() ?: throw ApiProblem(
            Response.Status.SERVICE_UNAVAILABLE,
            "frame_unavailable",
            "当前没有可用的屏幕画面",
        )
        val etag = "\"frame-$instanceId-${frame.id}\""
        val unchanged = session.headers["if-none-match"]?.split(',')?.any {
            val tag = it.trim().removePrefix("W/")
            tag == "*" || tag == etag
        } == true
        return if (unchanged) {
            newFixedLengthResponse(Response.Status.NOT_MODIFIED, "image/jpeg", "").apply {
                addSecurityHeaders()
                addHeader("Cache-Control", "no-store")
                addHeader("ETag", etag)
            }
        } else {
            jpegResponse(frame)
        }
    }

    private fun requestedLatestFrame(): ScreenFrame? {
        val demand = captureDemand?.invoke()
        return if (demand != null) demand.requestFrame() else frameStore.latest()
    }

    internal fun hubSnapshot(seq: Long): Pair<ByteArray, ByteArray> {
        var jpeg = ByteArray(0)
        val result = actionAttempt {
            val frame = requestedLatestFrame() ?: throw ApiProblem(
                Response.Status.SERVICE_UNAVAILABLE, "frame_unavailable", "当前没有可用的屏幕画面")
            if (frame.jpeg.size !in 1..2 * 1024 * 1024) throw ApiProblem(
                Response.Status.SERVICE_UNAVAILABLE, "frame_too_large", "当前画面无法通过 Hub 传输")
            ApiResult(Response.Status.OK, frameJson(frame).toString()).also { jpeg = frame.jpeg }
        }
        return JSONObject().put("type", "snapshot").put("seq", seq).put("instanceId", instanceId)
            .put("httpStatus", result.status.requestStatus).put("body", JSONObject(result.body))
            .toString().toByteArray(Charsets.UTF_8) to jpeg
    }

    private fun frameResponse(path: String): Response {
        val match = FRAME_PATH_REGEX.matchEntire(path)
            ?: throw ApiProblem(Response.Status.NOT_FOUND, "not_found", "画面不存在")
        val frameId = match.groupValues[1].toLongOrNull()
            ?: throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_frame_id", "画面编号无效")
        val frame = frameStore.find(frameId)
            ?: throw ApiProblem(Response.Status.NOT_FOUND, "frame_not_found", "该画面已不在缓存中")

        return jpegResponse(frame)
    }

    private fun jpegResponse(frame: ScreenFrame): Response =
        newFixedLengthResponse(
            Response.Status.OK,
            "image/jpeg",
            ByteArrayInputStream(frame.jpeg),
            frame.jpeg.size.toLong(),
        ).apply {
            addSecurityHeaders()
            addHeader("Cache-Control", "no-store")
            addHeader("ETag", "\"frame-$instanceId-${frame.id}\"")
            addHeader("X-Frame-Id", frame.id.toString())
            addHeader("X-Screen-Epoch", frame.screenEpoch.toString())
            addHeader("X-Frame-Metadata", frameJson(frame).toString())
        }

    private fun tapResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            requireGestureSupport(continuous = false)
            val frame = requireCurrentFrame(body)
            requireNormalizedSpace(body)
            val point = body.requireObject("point")
            val mapped = CoordinateMapper.normalizedToPixels(
                point.requireDouble("x"),
                point.requireDouble("y"),
                frame.sourceWidth,
                frame.sourceHeight,
            )
            val outcome = awaitAction(backend.tap(mapped))
            actionResult(requestId, outcome)
        }
    }

    private fun swipeResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            requireGestureSupport(continuous = false)
            val frame = requireCurrentFrame(body)
            requireNormalizedSpace(body)
            val from = body.requireObject("from")
            val to = body.requireObject("to")
            val durationMillis = body.optLong("durationMs", DEFAULT_SWIPE_DURATION_MILLIS)
            if (durationMillis !in MIN_SWIPE_DURATION_MILLIS..MAX_SWIPE_DURATION_MILLIS) {
                throw ApiProblem(
                    Response.Status.BAD_REQUEST,
                    "invalid_duration",
                    "durationMs 必须位于 $MIN_SWIPE_DURATION_MILLIS 到 " +
                        "$MAX_SWIPE_DURATION_MILLIS 之间",
                )
            }
            val mappedFrom = CoordinateMapper.normalizedToPixels(
                from.requireDouble("x"),
                from.requireDouble("y"),
                frame.sourceWidth,
                frame.sourceHeight,
            )
            val mappedTo = CoordinateMapper.normalizedToPixels(
                to.requireDouble("x"),
                to.requireDouble("y"),
                frame.sourceWidth,
                frame.sourceHeight,
            )
            val outcome = awaitAction(
                backend.swipe(mappedFrom, mappedTo, durationMillis),
                timeoutMs = durationMillis + ACTION_TIMEOUT_MILLIS,
            )
            actionResult(requestId, outcome)
        }
    }

    private fun globalActionResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            val actionName = body.requireString("action").uppercase()
            val action = when (actionName) {
                "BACK" -> AccessibilityService.GLOBAL_ACTION_BACK
                "HOME" -> AccessibilityService.GLOBAL_ACTION_HOME
                "RECENTS" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                else -> throw ApiProblem(
                    Response.Status.BAD_REQUEST,
                    "invalid_global_action",
                    "action 必须为 BACK、HOME 或 RECENTS",
                )
            }
            val outcome = awaitAction(backend.global(action))
            actionResult(requestId, outcome)
        }
    }

    private fun deviceStateJson(): JSONObject {
        val state = DeviceState.read(appContext)
        return JSONObject()
            .put("interactive", state.interactive)
            .put("keyguardLocked", state.keyguardLocked)
            .put("keyguardSecure", state.keyguardSecure)
    }

    private fun mediaVolumeJson(): JSONObject = synchronized(volumeLock) {
        val result = JSONObject().put("available", false)
            .put("level", JSONObject.NULL).put("min", JSONObject.NULL).put("max", JSONObject.NULL)
        if (profile.isTv) return@synchronized result.put("reason", "手机媒体音量控制不适用于电视")
        val manager = audioManager
            ?: return@synchronized result.put("reason", "手机音量服务不可用")
        try {
            result.put("level", manager.getStreamVolume(AudioManager.STREAM_MUSIC))
                .put("min", if (Build.VERSION.SDK_INT >= 28) manager.getStreamMinVolume(AudioManager.STREAM_MUSIC) else 0)
                .put("max", manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                .put("available", !manager.isVolumeFixed)
                .put("reason", if (manager.isVolumeFixed) "当前设备使用固定音量，无法调节" else JSONObject.NULL)
        } catch (_: RuntimeException) {
            result.put("reason", "无法读取手机媒体音量")
        }
    }

    private fun mediaVolumeResult(body: JSONObject): ApiResult = synchronized(volumeLock) {
        val requestId = requireRequestId(body)
        val direction = when (body.requireStrictString("direction")) {
            "UP" -> AudioManager.ADJUST_RAISE
            "DOWN" -> AudioManager.ADJUST_LOWER
            else -> throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_volume_direction", "direction 必须为 UP 或 DOWN")
        }
        if (profile.isTv) {
            throw ApiProblem(Response.Status.CONFLICT, "unsupported_device", "媒体音量控制仅在手机模式开放")
        }
        val manager = audioManager
            ?: throw ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "volume_unavailable", "手机音量服务不可用")
        try {
            if (manager.isVolumeFixed) {
                throw ApiProblem(Response.Status.CONFLICT, "volume_fixed", "当前设备使用固定音量，无法调节")
            }
            // Select media explicitly, independently of the foreground app; no system volume overlay.
            manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
        } catch (_: SecurityException) {
            throw ApiProblem(Response.Status.FORBIDDEN, "volume_access_denied", "系统不允许调整媒体音量")
        }
        val volume = mediaVolumeJson()
        if (!volume.getBoolean("available")) {
            throw ApiProblem(Response.Status.SERVICE_UNAVAILABLE, "volume_unavailable", "无法确认手机媒体音量，请读取状态后再操作")
        }
        ApiResult(Response.Status.OK, JSONObject()
            .put("requestId", requestId).put("status", "completed")
            .put("detail", "已读取调整后的媒体音量").put("mediaVolume", volume).toString())
    }

    private fun unlockResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        return run {
            if (profile.isTv) {
                throw ApiProblem(Response.Status.CONFLICT, "unsupported_device", "唤醒解锁到主屏幕仅在手机模式开放")
            }
            val outcome = awaitAction(backend.unlockToHome(), UnlockController.TIMEOUT_MS + ACTION_TIMEOUT_MILLIS)
            val result = actionResult(requestId, outcome)
            result.copy(body = JSONObject(result.body).put("deviceState", deviceStateJson()).toString())
        }
    }

    private fun screenHintResult(body: JSONObject): ApiResult {
        val requestId = requireRequestId(body)
        if (profile.isTv) {
            throw ApiProblem(Response.Status.CONFLICT, "unsupported_device", "屏幕提示仅支持手机")
        }
        val text = body.requireStrictString("text").trim()
        if (text.codePointCount(0, text.length) !in 1..120) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_hint_text", "提示文字必须包含 1 到 120 个字符")
        }
        val ttlMs = if (body.has("ttlMs")) {
            when (val ttl = body.get("ttlMs")) {
                is Int -> ttl.toLong()
                is Long -> ttl
                else -> 0L
            }
        } else 4_000L
        if (ttlMs !in 500L..10_000L) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_hint_ttl", "ttlMs 必须为 500 到 10000 的整数")
        }
        val packageName = body.optionalUiString("packageName", allowEmpty = false)
        return actionResult(requestId, awaitAction(backend.showScreenHint(text, ttlMs, packageName)))
    }

    private fun dragStatusResponse(): Response {
        val drag = backend.dragInfo
        return jsonResponse(
            Response.Status.OK,
            JSONObject()
                .put("available", backend.isDragAvailable)
                .put("maxTouchPoints", backend.maxTouchPoints)
                .put("maxTouchStarts", backend.maxTouchStarts ?: JSONObject.NULL)
                .put("active", drag != null)
                .put("idleTimeoutMs", DragController.IDLE_TIMEOUT_MS)
                .put("drag", drag?.let { dragJson(it) } ?: JSONObject.NULL),
        )
    }

    private fun dragResult(body: JSONObject, immediateIfUnchanged: Boolean): ApiResult {
        body.requireStrictString("requestId")
        val requestId = requireRequestId(body)
        val command = parseDrag(body, immediateIfUnchanged)
        val outcome = awaitAction(
            backend.drag(command),
            timeoutMs = command.durationMs + ACTION_TIMEOUT_MILLIS,
            timeoutDetail = "拖动请求等待超时，请读取 /api/v1/drag；未执行的请求已取消，已开始的拖动正在清理",
            interruptedDetail = "拖动请求已中断，请读取 /api/v1/drag；未执行的请求已取消，已开始的拖动正在清理",
        )
        return actionResult(requestId, outcome)
    }

    private fun parseDrag(body: JSONObject, immediateIfUnchanged: Boolean = false): DragCommand {
            requireGestureSupport(continuous = true)
            val dragId = body.requireStrictString("dragId")
            if (!REQUEST_ID_REGEX.matches(dragId)) {
                throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_drag_id", "dragId 格式与 requestId 相同")
            }
            val phase = when (body.requireStrictString("phase")) {
                "start" -> DragPhase.START
                "move" -> DragPhase.MOVE
                "end" -> DragPhase.END
                else -> throw ApiProblem(
                    Response.Status.BAD_REQUEST, "invalid_drag_phase", "phase 必须为 start、move 或 end",
                )
            }
            val frame = if (phase == DragPhase.END) null else {
                if (body.has("frameId")) body.requireStrictString("frameId")
                requireCurrentFrame(body)
            }
            val pointers = if (frame == null) emptyList() else {
                if (body.has("space") && body.requireStrictString("space") != "normalized") {
                    throw ApiProblem(
                        Response.Status.BAD_REQUEST, "unsupported_coordinate_space", "仅支持 normalized 坐标",
                    )
                }
                fun mapPoint(raw: JSONObject) = CoordinateMapper.normalizedToPixels(
                    raw.requireNormalizedNumber("x"), raw.requireNormalizedNumber("y"), frame.sourceWidth, frame.sourceHeight)
                if (body.has("pointers")) {
                    if (body.has("point")) {
                        throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_pointers", "point 与 pointers 只能提供一个")
                    }
                    val raw = body.optJSONArray("pointers")
                        ?: throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_pointers", "pointers 必须为数组")
                    if (raw.length() !in 1..backend.maxTouchPoints) {
                        throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_pointers",
                            "pointers 数量必须为 1–${backend.maxTouchPoints}")
                    }
                    val result = (0 until raw.length()).map { index ->
                        val pointer = raw.optJSONObject(index)
                            ?: throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_pointers", "触点必须为对象")
                        val id = (pointer.opt("id") as? Number)?.toDouble()
                        if (id == null || !id.isFinite() || id % 1.0 != 0.0 || id !in 0.0..Int.MAX_VALUE.toDouble()) {
                            throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_pointer_id", "触点 id 必须为非负 32 位整数")
                        }
                        DragPointer(id.toInt(), mapPoint(pointer.requireObject("point")))
                    }
                    if (result.map { it.id }.distinct().size != result.size) {
                        throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_pointer_id", "触点 id 不能重复")
                    }
                    result
                } else listOf(DragPointer(0, mapPoint(body.requireObject("point"))))
            }
            val duration = if (phase == DragPhase.MOVE && body.has("durationMs")) {
                val number = body.get("durationMs") as? Number
                val value = number?.toDouble()
                if (value == null || !value.isFinite() ||
                    value % 1.0 != 0.0 || value !in 32.0..5000.0
                ) {
                    throw ApiProblem(
                        Response.Status.BAD_REQUEST, "invalid_duration", "durationMs 必须为 32–5000 的整数",
                    )
                }
                value.toLong()
            } else {
                200L
            }
            return DragCommand(dragId, phase, pointers, frame, duration, immediateIfUnchanged) {
                val current = frameStore.status()
                current.projectionActive && current.screenEpoch == frame?.screenEpoch
            }
    }

    private fun requireGestureSupport(continuous: Boolean) {
        if (backend.nativeKeyInjection) return
        val requiredSdk = if (continuous) Build.VERSION_CODES.O else Build.VERSION_CODES.N
        if (Build.VERSION.SDK_INT < requiredSdk) {
            throw ApiProblem(
                Response.Status.CONFLICT, "unsupported_android_version",
                "该操作需要 Android API $requiredSdk 或更高版本；请使用控件或焦点接口",
            )
        }
    }

    private fun timestamp(millis: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(millis))

    private fun dragJson(drag: DragInfo): JSONObject =
        JSONObject()
            .put("dragId", drag.dragId)
            .put("phase", drag.phase)
            .put("screenEpoch", drag.frame.screenEpoch.toString())
            .put(
                "source",
                JSONObject().put("width", drag.frame.sourceWidth).put("height", drag.frame.sourceHeight),
            )
            .put(
                "point",
                JSONObject()
                    .put("x", drag.point.x.toDouble() / maxOf(1, drag.frame.sourceWidth - 1))
                    .put("y", drag.point.y.toDouble() / maxOf(1, drag.frame.sourceHeight - 1)),
            )
            .put("pointers", JSONArray().apply {
                drag.pointers.forEach { pointer ->
                    put(JSONObject().put("id", pointer.id).put("point", JSONObject()
                        .put("x", pointer.point.x.toDouble() / maxOf(1, drag.frame.sourceWidth - 1))
                        .put("y", pointer.point.y.toDouble() / maxOf(1, drag.frame.sourceHeight - 1))))
                }
            })
            .put("remainingTouchStarts", drag.remainingTouchStarts ?: JSONObject.NULL)
            .put(
                "expiresAt",
                drag.expiresAtMillis?.let { timestamp(it) } ?: JSONObject.NULL,
            )

    private fun actionResult(
        requestId: String,
        outcome: ActionOutcome,
        packageName: String? = null,
    ): ApiResult {
        val body = JSONObject()
            .put("requestId", requestId)
            .put("status", outcome.code.name.lowercase())
            .put("detail", outcome.detail)
        outcome.errorCode?.let { body.put("code", it) }
        outcome.drag?.let { body.put("drag", dragJson(it)) }
        packageName?.let { body.put("packageName", it) }
        val status = when (outcome.code) {
            ActionResultCode.COMPLETED -> Response.Status.OK
            ActionResultCode.SUBMITTED -> Response.Status.ACCEPTED
            ActionResultCode.UNAVAILABLE -> Response.Status.SERVICE_UNAVAILABLE
            ActionResultCode.CANCELLED,
            ActionResultCode.REJECTED,
            -> Response.Status.CONFLICT
        }
        return ApiResult(status, body.toString())
    }

    private fun executeOnce(requestId: String, block: () -> ApiResult): ApiResult {
        reserveAction(requestId)?.let { return it }
        return completeAction(requestId, actionAttempt(block))
    }

    /** Reserve on receipt, so HTTP retries cannot execute an action still queued on WSS. */
    internal fun reserveAction(requestId: String): ApiResult? {
        synchronized(actionLock) {
            completedActions[requestId]?.let { return it }
            if (!inFlightRequestIds.add(requestId)) {
                throw ApiProblem(
                    Response.Status.CONFLICT,
                    "duplicate_request_in_progress",
                    "相同 requestId 的请求正在执行",
                )
            }
        }
        return null
    }

    internal fun actionAttempt(block: () -> ApiResult): ApiResult =
        try {
            block()
        } catch (problem: ApiProblem) {
            problem.toApiResult()
        } catch (_: JSONException) {
            controlProblem(Response.Status.BAD_REQUEST, "invalid_json", "请求体不是有效的 JSON")
        } catch (_: Exception) {
            controlProblem(Response.Status.INTERNAL_ERROR, "internal_error", "请求执行失败")
        }

    internal fun completeAction(requestId: String, result: ApiResult): ApiResult {
        synchronized(actionLock) {
            completedActions[requestId] = result
            while (completedActions.size > MAX_COMPLETED_ACTIONS) {
                completedActions.remove(completedActions.entries.first().key)
            }
            inFlightRequestIds.remove(requestId)
        }
        return result
    }

    internal fun controlProblem(status: Response.Status, code: String, detail: String): ApiResult =
        ApiProblem(status, code, detail).toApiResult()

    internal fun prepareControlRequest(message: JSONObject): ControlRequest {
        val path = message.requireStrictString("path")
        if (path !in ACTION_PATHS) throw ApiProblem(Response.Status.NOT_FOUND, "not_found", "接口不存在")
        val body = message.requireObject("body")
        body.requireStrictString("requestId")
        body.requireStrictString("instanceId")
        val requestId = requireRequestId(body)
        return ControlRequest(requestId, path, body, null, null, null, false)
    }

    internal fun validateControlRequest(request: ControlRequest): ControlRequest {
        val boundary = request.body.optionalUiBoolean("boundary") ?: false
        val drag = if (request.path == "/api/v1/actions/drag") parseDrag(request.body) else null
        return request.copy(phase = drag?.phase, dragId = drag?.dragId, group =
            drag?.frame?.let {
                ControlMoveGroup(drag.dragId, it.screenEpoch, it.sourceWidth, it.sourceHeight,
                    drag.pointers.map { pointer -> pointer.id })
            }, boundary = boundary)
    }

    internal fun executeAction(path: String, body: JSONObject, immediateIfUnchanged: Boolean = false): ApiResult = when (path) {
        "/api/v1/actions/tap" -> tapResult(body)
        "/api/v1/actions/swipe" -> swipeResult(body)
        "/api/v1/actions/drag" -> dragResult(body, immediateIfUnchanged)
        "/api/v1/actions/global" -> globalActionResult(body)
        "/api/v1/actions/volume" -> mediaVolumeResult(body)
        "/api/v1/actions/unlock" -> unlockResult(body)
        SCREEN_HINT_PATH -> screenHintResult(body)
        "/api/v1/actions/text" -> textInputResult(body)
        "/api/v1/actions/node" -> nodeActionResult(body)
        "/api/v1/actions/focus" -> focusActionResult(body)
        LAUNCH_APP_PATH -> launchAppResult(body)
        else -> controlProblem(Response.Status.NOT_FOUND, "not_found", "接口不存在")
    }

    private fun requireCurrentFrame(body: JSONObject): FrameReference {
        if (body.has("screenEpoch")) {
            if (body.has("frameId")) throw ApiProblem(Response.Status.BAD_REQUEST,
                "invalid_frame_reference", "frameId 与 screenEpoch 只能提供一个")
            if (!body.has("instanceId")) throw ApiProblem(Response.Status.BAD_REQUEST,
                "missing_field", "视频画面引用必须提供 instanceId")
            val epoch = body.requireStrictString("screenEpoch").toLongOrNull()
                ?: throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_screen_epoch", "screenEpoch 必须为十进制字符串")
            return frameStore.currentReference(epoch) ?: throw ApiProblem(Response.Status.CONFLICT,
                "stale_screen", "屏幕尺寸、方向或录屏授权已经变化")
        }
        val rawFrameId = body.requireString("frameId")
        val frameId = rawFrameId.toLongOrNull() ?: throw ApiProblem(
            Response.Status.BAD_REQUEST,
            "invalid_frame_id",
            "frameId 必须为十进制字符串",
        )
        val frame = frameStore.findReference(frameId) ?: throw ApiProblem(
            Response.Status.CONFLICT,
            "stale_frame",
            "引用的画面编号已过期",
        )
        val currentStatus = frameStore.status()
        if (!currentStatus.projectionActive || currentStatus.screenEpoch != frame.screenEpoch) {
            throw ApiProblem(
                Response.Status.CONFLICT,
                "stale_screen",
                "该画面生成后屏幕尺寸或方向已经变化",
            )
        }
        return frame
    }

    private fun requireNormalizedSpace(body: JSONObject) {
        if (body.optString("space", "normalized") != "normalized") {
            throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "unsupported_coordinate_space",
                "当前仅支持归一化坐标",
            )
        }
    }

    private fun requireRequestId(body: JSONObject): String {
        if (body.has("instanceId") && body.requireString("instanceId") != instanceId) {
            throw ApiProblem(
                Response.Status.CONFLICT,
                "service_restarted",
                "控制服务已重启，请重新读取状态和页面；本次动作未执行",
            )
        }
        val requestId = body.requireString("requestId")
        if (!REQUEST_ID_REGEX.matches(requestId)) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "invalid_request_id",
                "requestId 必须包含 1 到 128 个字母、数字、点、冒号、下划线或连字符",
            )
        }
        return requestId
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLength > MAX_REQUEST_BYTES) {
            throw ApiProblem(
                Response.Status.BAD_REQUEST,
                "request_too_large",
                "请求体超过 $MAX_REQUEST_BYTES 字节",
            )
        }
        val files = HashMap<String, String>()
        // JSON is UTF-8; NanoHTTPD otherwise assumes US-ASCII without a charset.
        session.headers["content-type"] = "application/json; charset=utf-8"
        session.parseBody(files)
        return JSONObject(files["postData"] ?: "")
    }

    private fun captureJson(
        status: CaptureStatus,
        demand: CaptureDemand? = captureDemand?.invoke(),
        schedule: CaptureSchedule? = demand?.schedule(),
    ): JSONObject {
        val body = JSONObject()
            .put("projectionActive", status.projectionActive)
            .put("active", status.projectionActive)
            .put(
                "mediaProjectionActive",
                demand?.isAvailable == true && demand.source == "media_projection",
            )
            .put("available", demand?.isAvailable ?: status.projectionActive)
            .put("source", status.captureSource ?: demand?.source ?: "none")
            .put("screenEpoch", status.screenEpoch.toString())
            .put("sourceWidth", status.sourceWidth)
            .put("sourceHeight", status.sourceHeight)
            .put("rotation", status.rotation)
            .put("densityDpi", status.densityDpi)
            .put("config", captureConfigJson(status.config))
            .put("mode", schedule?.mode ?: "continuous")
            .put("effectiveFrameIntervalMs", schedule?.frameIntervalMs ?: status.config.frameIntervalMs)
            .put("frameAgeMs", status.frameAgeMs ?: JSONObject.NULL)
            .put("lastSuccessAt", status.lastSuccessAtMillis?.let { timestamp(it) } ?: JSONObject.NULL)
            .put("lastError", status.lastError ?: JSONObject.NULL)
            .put("lastErrorAt", status.lastErrorAtMillis?.let { timestamp(it) } ?: JSONObject.NULL)
        status.latestFrame?.let { body.put("latestFrame", frameJson(it)) }
        return body
    }

    private fun captureConfigJson(config: CaptureConfig): JSONObject =
        JSONObject()
            .put("jpegQuality", config.jpegQuality)
            .put("jpegQualityMin", MIN_JPEG_QUALITY)
            .put("jpegQualityMax", MAX_JPEG_QUALITY)
            .put("frameIntervalMs", config.frameIntervalMs)
            .put("frameIntervalOptionsMs", JSONArray(FrameStore.FRAME_INTERVAL_OPTIONS_MS))

    private fun frameJson(frame: ScreenFrame): JSONObject =
        JSONObject()
            .put("instanceId", instanceId)
            .put("frameId", frame.id.toString())
            .put("screenEpoch", frame.screenEpoch.toString())
            .put("capturedAt", timestamp(frame.capturedAtMillis))
            .apply {
                frame.sampledAtMonotonicUs?.let { put("sampledAtMonotonicUs", it.toString()) }
            }
            .put(
                "source",
                JSONObject()
                    .put("width", frame.sourceWidth)
                    .put("height", frame.sourceHeight)
                    .put("rotation", frame.rotation)
                    .put("densityDpi", frame.densityDpi),
            )
            .put(
                "image",
                JSONObject()
                    .put("width", frame.imageWidth)
                    .put("height", frame.imageHeight)
                    .put("mimeType", "image/jpeg")
                    .put("bytes", frame.jpeg.size)
                    .put("jpegQuality", frame.jpegQuality)
                    .put("url", "/api/v1/frames/${frame.id}.jpg"),
            )

    private fun bundledWebResponse(): Response {
        val html = readAsset("web/index.html").toString(Charsets.UTF_8)
            .replace(WEB_CSS_MARKER, readAsset("web/app.css").toString(Charsets.UTF_8))
            .replace(WEB_JS_MARKER, readAsset("web/app.js").toString(Charsets.UTF_8))
        return fixedAssetResponse(
            html.toByteArray(Charsets.UTF_8),
            "text/html; charset=utf-8",
            contentSecurityPolicy = "default-src 'self'; " +
                "script-src 'nonce-$WEB_ASSET_NONCE' 'strict-dynamic'; " +
                "style-src 'nonce-$WEB_ASSET_NONCE'; " +
                "img-src 'self' blob:; connect-src 'self'; base-uri 'none'; " +
                "frame-ancestors 'none'",
        )
    }

    private fun assetResponse(assetPath: String, mimeType: String): Response {
        return fixedAssetResponse(readAsset(assetPath), mimeType)
    }

    private fun readAsset(assetPath: String): ByteArray =
        try {
            assetLoader?.invoke(assetPath) ?: appContext.assets.open(assetPath).use { it.readBytes() }
        } catch (_: IOException) {
            throw ApiProblem(Response.Status.NOT_FOUND, "asset_not_found", "静态资源不存在")
        }

    private fun fixedAssetResponse(
        bytes: ByteArray,
        mimeType: String,
        contentSecurityPolicy: String? = null,
    ): Response = newFixedLengthResponse(
            Response.Status.OK,
            mimeType,
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        ).apply {
            addSecurityHeaders()
            addHeader("Cache-Control", "no-store")
            if (contentSecurityPolicy != null) {
                addHeader("Content-Security-Policy", contentSecurityPolicy)
            }
        }

    private fun apiResultResponse(result: ApiResult): Response =
        newFixedLengthResponse(
            result.status,
            result.mimeType,
            result.body,
        ).apply {
            addSecurityHeaders()
            addHeader("Cache-Control", "no-store")
        }

    private fun jsonResponse(status: Response.Status, body: JSONObject): Response =
        apiResultResponse(ApiResult(status, body.toString()))

    private fun problemResponse(problem: ApiProblem): Response =
        apiResultResponse(problem.toApiResult())

    private fun Response.addSecurityHeaders() {
        closeConnection(true)
        addHeader("X-Control-Instance-Id", instanceId)
        addHeader("X-Content-Type-Options", "nosniff")
        addHeader("Referrer-Policy", "no-referrer")
    }

    private inner class NoReverseDnsClientHandler(
        private val inputStream: InputStream,
        private val acceptSocket: Socket,
    ) : ClientHandler(inputStream, acceptSocket) {
        override fun close() {
            closeQuietly(acceptSocket)
            closeQuietly(inputStream)
        }

        override fun run() {
            var outputStream: OutputStream? = null
            val tempFileManager = DefaultTempFileManager()
            try {
                outputStream = acceptSocket.getOutputStream()
                // The InetAddress overload performs a blocking reverse DNS lookup.
                executeConnection(acceptSocket, inputStream, tempFileManager)
            } catch (exception: Exception) {
                if (exception !is SocketException && exception !is SocketTimeoutException) {
                    Log.w(TAG, "HTTP client connection ended unexpectedly", exception)
                }
            } finally {
                tempFileManager.clear()
                closeQuietly(outputStream)
                close()
                asyncRunner.closed(this)
            }
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
        }
    }

    private fun JSONObject.requireObject(name: String): JSONObject {
        if (!has(name) || isNull(name)) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "missing_field", "缺少字段：$name")
        }
        return getJSONObject(name)
    }

    private fun JSONObject.requireString(name: String): String {
        if (!has(name) || isNull(name)) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "missing_field", "缺少字段：$name")
        }
        val value = getString(name)
        if (value.isBlank()) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_field", "字段 $name 不能为空")
        }
        return value
    }

    private fun JSONObject.requireDouble(name: String): Double {
        if (!has(name) || isNull(name)) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "missing_field", "缺少字段：$name")
        }
        return getDouble(name)
    }

    private fun JSONObject.requireStrictString(name: String): String {
        if (!has(name) || isNull(name)) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "missing_field", "缺少字段：$name")
        }
        return (get(name) as? String)?.takeIf { it.isNotBlank() } ?: throw ApiProblem(
            Response.Status.BAD_REQUEST, "invalid_field", "字段 $name 必须为非空字符串",
        )
    }

    private fun JSONObject.requireNormalizedNumber(name: String): Double {
        if (!has(name) || isNull(name)) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "missing_field", "缺少字段：$name")
        }
        val value = (get(name) as? Number)?.toDouble()
        if (value == null || !value.isFinite() || value !in 0.0..1.0) {
            throw ApiProblem(Response.Status.BAD_REQUEST, "invalid_coordinate", "字段 $name 必须为 0..1 的数值")
        }
        return value
    }

    internal data class ApiResult(
        val status: Response.Status,
        val body: String,
        val mimeType: String = "application/json; charset=utf-8",
    )

    private class ApiProblem(
        val status: Response.Status,
        val code: String,
        override val message: String,
    ) : RuntimeException(message) {
        fun toApiResult(): ApiResult {
            val body = JSONObject()
                .put("type", "about:blank")
                .put("title", code.replace('_', ' '))
                .put("status", status.requestStatus)
                .put("code", code)
                .put("detail", message)
            return ApiResult(
                status,
                body.toString(),
                "application/problem+json; charset=utf-8",
            )
        }
    }

    companion object {
        private const val TAG = "ControlHttpServer"
        const val DEFAULT_HOST = "::"
        const val DEFAULT_PORT = 9080

        private const val SERVICE_NAME = "phone-control"
        private const val GUIDE_PATH = "/api/v1/guide"
        private const val LAUNCH_APP_PATH = "/api/v1/actions/launch"
        private const val SCREEN_HINT_PATH = "/api/v1/actions/hint"
        private const val WEB_ASSET_NONCE = "cGhvbmUtY29udHJvbA=="
        private const val WEB_CSS_MARKER = "/*__PHONE_APP_CSS__*/"
        private const val WEB_JS_MARKER = "/*__PHONE_APP_JS__*/"
        private val FRAME_PATH_REGEX = Regex("^/api/v1/frames/(\\d+)\\.jpg$")
        private val REQUEST_ID_REGEX = Regex("^[A-Za-z0-9._:-]{1,128}$")
        private val ACTION_PATHS = setOf("tap", "swipe", "drag", "global", "volume", "unlock", "text", "node", "focus", "launch")
            .map { "/api/v1/actions/$it" }.toSet() + SCREEN_HINT_PATH
        private const val MAX_REQUEST_BYTES = 16 * 1024L
        private const val MAX_COMPLETED_ACTIONS = 256
        private const val MIN_JPEG_QUALITY = 20
        private const val MAX_JPEG_QUALITY = 90
        private const val UI_RESPONSE_GRACE_MS = 3_000L
        private const val DEFAULT_UI_WAIT_MS = 5_000L
        private const val MAX_UI_WAIT_MS = 30_000L
        private const val ACTION_TIMEOUT_MILLIS = 3_000L
        private const val DEFAULT_SWIPE_DURATION_MILLIS = 350L
        private const val MIN_SWIPE_DURATION_MILLIS = 50L
        private const val MAX_SWIPE_DURATION_MILLIS = 5_000L
    }
}
