package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import site.gwghome.aicontrol.capture.FrameReference
import java.util.ArrayDeque

/** Runs only in the ADB-started shell process, never in the ordinary APK process. */
class ShellControlBackend(
    private val context: Context,
    private val automation: UiAutomation,
    private val handler: Handler,
) : ControlBackend {
    override val name = "adb_shell"
    override val nativeKeyInjection get() = isConnected
    @Volatile override var isConnected = true
        private set
    private val ui = object : UiAccess {
        override val context get() = this@ShellControlBackend.context
        override val serviceInfo get() = automation.serviceInfo
        override val windows get() = automation.windows
        override val rootInActiveWindow get() = automation.rootInActiveWindow
    }
    override val isUiAvailable get() = isConnected && TextInputController.isAvailable(ui)
    override val isTextInputAvailable get() = isUiAvailable
    override val isGestureAvailable get() = isConnected
    override val isDragAvailable get() = isConnected
    @Volatile override var dragInfo: DragInfo? = null
        private set
    private val observation = UiObservationController(handler) { if (isConnected) ui else null }
    private val queue = ArrayDeque<Pending>()
    private var current: Pending? = null
    private var touch: Touch? = null
    private var dragSession: DragSession? = null
    private val monitor = object : Runnable {
        override fun run() {
            val session = dragSession ?: return
            if (!session.screenIsCurrent() || SystemClock.uptimeMillis() >= session.deadline) {
                releaseTouch()
            } else handler.postDelayed(this, 500)
        }
    }

    init {
        automation.setOnAccessibilityEventListener { observation.onUiChanged() }
    }

    override fun observeUi() = observation.observe()
    override fun waitForUi(condition: UiWaitCondition, timeoutMs: Long) = observation.waitFor(condition, timeoutMs)

    override fun node(operation: NodeOperation, selector: UiNodeCondition, packageName: String?) =
        enqueue { _, done -> done(NodeActionController.node(ui, operation, selector, packageName)) }

    override fun focus(direction: FocusDirection, packageName: String?) = enqueue { _, done ->
        if (packageName != null) {
            val root = UiWindowReader.read(ui).root
            val matches = try { root.packageName?.toString() == packageName } finally {
                @Suppress("DEPRECATION")
                root.recycle()
            }
            if (!matches) {
                done(rejected("target_app_mismatch", "前台窗口不属于指定应用"))
                return@enqueue
            }
        }
        val key = when (direction) {
            FocusDirection.UP -> KeyEvent.KEYCODE_DPAD_UP
            FocusDirection.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            FocusDirection.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            FocusDirection.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            FocusDirection.CENTER -> KeyEvent.KEYCODE_DPAD_CENTER
        }
        done(injectKey(key))
    }

    override fun global(action: Int) = enqueue { _, done ->
        val key = when (action) {
            AccessibilityService.GLOBAL_ACTION_HOME -> KeyEvent.KEYCODE_HOME
            AccessibilityService.GLOBAL_ACTION_BACK -> KeyEvent.KEYCODE_BACK
            AccessibilityService.GLOBAL_ACTION_RECENTS -> KeyEvent.KEYCODE_APP_SWITCH
            else -> throw IllegalArgumentException("Unsupported global action")
        }
        done(injectKey(key))
    }

    override fun launchApp(intent: Intent) = enqueue { _, done ->
        // `am` supplies the correct shell caller identity to ActivityManager.
        val command = mutableListOf("/system/bin/am", "start", "-n",
            requireNotNull(intent.component).flattenToString(), "-f", intent.flags.toString())
        intent.action?.let { command.addAll(listOf("-a", it)) }
        intent.categories?.forEach { command.addAll(listOf("-c", it)) }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val failed = process.waitFor() != 0 || output.contains("Error:") || output.contains("Exception")
        done(if (failed) rejected("launch_rejected", "系统拒绝启动应用：${output.take(200)}")
        else ActionOutcome(ActionResultCode.SUBMITTED, "已提交启动，请等待并确认前台应用"))
    }

    override fun setText(text: String, packageName: String?) = enqueue { pending, done ->
        TextInputController.setText(ui, text, packageName, handler,
            { current === pending && !pending.future.isCancelled }, done)
    }

    override fun tap(point: PixelPoint) = swipe(point, point, 60)

    override fun swipe(from: PixelPoint, to: PixelPoint, durationMillis: Long) = enqueue { pending, done ->
        beginTouch(from)
        moveTouch(to, durationMillis, pending) { accepted ->
            val released = releaseTouch()
            done(inputOutcome(accepted && released))
        }
    }

    override fun drag(command: DragCommand) = enqueue(command.dragId) { pending, done ->
        val active = dragSession
        if (command.phase == DragPhase.START) {
            if (active != null) {
                done(rejected("drag_in_progress", "已有拖动，请先松开"))
            } else if (!command.screenIsCurrent()) {
                done(rejected("stale_screen", "屏幕已变化，请重新观察"))
            } else {
                val point = requireNotNull(command.point)
                val accepted = beginTouch(point)
                dragSession = DragSession(command.dragId, requireNotNull(command.frame), command.screenIsCurrent)
                publishDrag()
                handler.postDelayed(monitor, 500)
                done(inputOutcome(accepted, dragInfo))
            }
            return@enqueue
        }
        if (active == null || active.id != command.dragId) {
            done(rejected(if (active == null) "drag_not_active" else "drag_id_mismatch", "拖动会话不匹配"))
            return@enqueue
        }
        if (command.phase == DragPhase.END) {
            val ended = dragInfo?.copy(phase = "ended", expiresAtMillis = null)
            done(inputOutcome(releaseTouch(), ended))
        } else if (!active.screenIsCurrent() || command.frame != active.frame) {
            releaseTouch()
            done(rejected("stale_screen", "屏幕已变化，已松开"))
        } else {
            active.deadline = SystemClock.uptimeMillis() + command.durationMs + IDLE_TIMEOUT_MS
            moveTouch(requireNotNull(command.point), command.durationMs, pending) { accepted ->
                publishDrag()
                done(inputOutcome(accepted, dragInfo))
            }
        }
    }

    private fun injectKey(key: Int): ActionOutcome {
        // Some TV firmwares acknowledge UiAutomation key injection without
        // delivering it. Their standard `input` command follows the working
        // native dispatch path and supplies both key edges.
        val process = ProcessBuilder("/system/bin/input", "keyevent", key.toString())
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val failed = process.waitFor() != 0 || output.contains("Exception") || output.contains("Error:")
        return if (failed) rejected("key_injection_failed", "系统拒绝按键：${output.take(200)}")
        else inputOutcome(true)
    }

    private fun beginTouch(point: PixelPoint): Boolean {
        touch = Touch(SystemClock.uptimeMillis(), point)
        return sendTouch(MotionEvent.ACTION_DOWN, point)
    }

    private fun sendTouch(action: Int, point: PixelPoint): Boolean {
        val active = touch ?: return false
        val event = MotionEvent.obtain(active.downAt, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try {
            automation.injectInputEvent(event, false).also { active.point = point }
        } finally { event.recycle() }
    }

    private fun moveTouch(target: PixelPoint, duration: Long, pending: Pending, done: (Boolean) -> Unit) {
        val active = requireNotNull(touch)
        val from = active.point
        val started = SystemClock.uptimeMillis()
        var accepted = true
        fun step() {
            if (pending.future.isCancelled || touch !== active) {
                releaseTouch()
                done(false)
                return
            }
            val fraction = ((SystemClock.uptimeMillis() - started).toFloat() / duration).coerceIn(0f, 1f)
            accepted = sendTouch(MotionEvent.ACTION_MOVE, PixelPoint(
                from.x + (target.x - from.x) * fraction, from.y + (target.y - from.y) * fraction,
            )) && accepted
            if (fraction >= 1f) done(accepted) else handler.postDelayed({ step() }, 16)
        }
        step()
    }

    private fun releaseTouch(): Boolean {
        val active = touch
        return try {
            active == null || sendTouch(MotionEvent.ACTION_UP, active.point)
        } finally {
            touch = null
            dragSession = null
            dragInfo = null
            handler.removeCallbacks(monitor)
        }
    }

    private fun publishDrag() {
        val session = dragSession ?: return
        session.deadline = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS
        dragInfo = DragInfo(session.id, "holding", session.frame, requireNotNull(touch).point,
            System.currentTimeMillis() + IDLE_TIMEOUT_MS)
    }

    private fun enqueue(
        dragId: String? = null,
        execute: (Pending, (ActionOutcome) -> Unit) -> Unit,
    ): ActionFuture<ActionOutcome> {
        val pending = Pending(ActionFuture(), dragId, execute)
        pending.future.onComplete {
            if (pending.future.isCancelled) handler.post {
                if (current === pending && (pending.dragId != null || touch != null)) releaseTouch()
            }
        }
        handler.post { queue.addLast(pending); drain() }
        return pending.future
    }

    private fun drain() {
        if (current != null) return
        while (queue.peekFirst()?.future?.isCancelled == true) queue.removeFirst()
        val pending = queue.pollFirst() ?: return
        current = pending
        val done: (ActionOutcome) -> Unit = { result ->
            handler.post {
                if (current === pending) {
                    pending.future.complete(result)
                    current = null
                    drain()
                }
            }
        }
        try {
            when {
                !isConnected -> done(ActionOutcome(ActionResultCode.UNAVAILABLE, "Shell 控制已断开"))
                dragSession != null && pending.dragId == null ->
                    done(rejected("drag_in_progress", "正在按住拖动，请先松开"))
                else -> pending.execute(pending, done)
            }
        } catch (error: Exception) {
            if (touch != null) runCatching { releaseTouch() }
            done(ActionOutcome(ActionResultCode.REJECTED, "系统拒绝操作：${error.javaClass.simpleName}", "shell_action_failed"))
        }
    }

    fun close() {
        handler.post {
            releaseTouch()
            isConnected = false
            observation.onServiceChanged()
            current?.future?.cancel(false)
            current = null
            drain()
        }
    }

    private fun rejected(code: String, detail: String) = ActionOutcome(ActionResultCode.REJECTED, detail, code, dragInfo)
    private fun inputOutcome(accepted: Boolean, drag: DragInfo? = null) = ActionOutcome(
        ActionResultCode.SUBMITTED,
        if (accepted) "原生输入已提交，请观察页面确认"
        else "系统返回未确认，操作可能已经生效；请观察页面，不要直接重试",
        drag = drag,
    )
    private class Touch(val downAt: Long, var point: PixelPoint)
    private class DragSession(val id: String, val frame: FrameReference, val screenIsCurrent: () -> Boolean,
        var deadline: Long = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS)
    private class Pending(val future: ActionFuture<ActionOutcome>, val dragId: String?,
        val execute: (Pending, (ActionOutcome) -> Unit) -> Unit)
    private companion object { const val IDLE_TIMEOUT_MS = 30_000L }
}
