package site.gwghome.aicontrol.control

import android.annotation.TargetApi
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Build
import android.os.SystemClock
import site.gwghome.aicontrol.capture.FrameReference
import kotlin.math.roundToInt

enum class DragPhase { START, MOVE, END }

data class DragCommand(
    val dragId: String,
    val phase: DragPhase,
    val point: PixelPoint? = null,
    val frame: FrameReference? = null,
    val durationMs: Long = 200,
    val screenIsCurrent: () -> Boolean = { true },
)

data class DragInfo(
    val dragId: String,
    val phase: String,
    val frame: FrameReference,
    val point: PixelPoint,
    val expiresAtMillis: Long?,
)

/**
 * Each continuation completes a segment without lifting the pointer. Only END
 * sends the final pointer-up. Called on the same main-thread queue as other actions.
 */
@TargetApi(Build.VERSION_CODES.O)
class DragController(
    private val handler: Handler,
    private val requestEnd: (String) -> Unit,
) {
    private var session: Session? = null

    @Volatile
    var info: DragInfo? = null
        private set

    val isActive: Boolean get() = session != null

    private val monitor = object : Runnable {
        override fun run() {
            val active = session ?: return
            if (!active.screenIsCurrent()) {
                requestRelease("stale_screen")
            } else if (!active.executing && SystemClock.uptimeMillis() >= active.idleDeadline) {
                requestRelease("drag_expired")
            }
            if (session != null) handler.postDelayed(this, MONITOR_INTERVAL_MS)
        }
    }

    fun reset() {
        session = null
        info = null
        handler.removeCallbacks(monitor)
    }

    fun requestRelease(reason: String) {
        val active = session ?: return
        if (active.releaseReason == null) {
            active.releaseReason = reason
            requestEnd(active.dragId)
        }
    }

    fun execute(
        service: ControlAccessibilityService,
        command: DragCommand,
        complete: (ActionOutcome) -> Unit,
    ) {
        var active = session
        if (command.phase == DragPhase.START) {
            if (active != null) {
                complete(rejected("drag_in_progress", "已有按住的拖动，请先结束", active))
                return
            }
            if (!command.screenIsCurrent()) {
                complete(rejected("stale_screen", "屏幕已变化，请重新观察"))
                return
            }
            val frame = requireNotNull(command.frame)
            val point = roundedPoint(requireNotNull(command.point))
            val path = stationaryPath(point)
            val stroke = GestureDescription.StrokeDescription(path, 0, CONTACT_DURATION_MS, true)
            active = Session(command.dragId, frame, point, stroke, command.screenIsCurrent)
            session = active
            handler.postDelayed(monitor, MONITOR_INTERVAL_MS)
        } else {
            if (active == null) {
                complete(rejected("drag_not_active", "没有正在按住的拖动"))
                return
            }
            if (active.dragId != command.dragId) {
                complete(rejected("drag_id_mismatch", "dragId 与当前拖动不一致", active))
                return
            }
            // Releasing never depends on capture or a fresh frame.
            if (command.phase == DragPhase.MOVE) {
                if (!active.screenIsCurrent() || command.frame != active.frame) {
                    requestRelease("stale_screen")
                    complete(rejected("stale_screen", "拖动开始后屏幕已变化，请先松开", active))
                    return
                }
                if (active.releaseReason != null) {
                    complete(rejected(active.releaseReason!!, "拖动正在自动松开", active))
                    return
                }
            }
        }

        val target = if (command.phase == DragPhase.MOVE) roundedPoint(requireNotNull(command.point)) else active.point
        val duration = if (command.phase == DragPhase.MOVE) command.durationMs else CONTACT_DURATION_MS
        val ending = command.phase == DragPhase.END
        if (command.phase == DragPhase.MOVE && target == active.point) {
            // Android 9 rejects a stationary continuation because it generates no
            // MotionEvents. Keep the original stroke and renew the lease locally.
            active.executing = true
            publish(active, "holding", duration)
            handler.postDelayed({
                if (session === active) {
                    active.executing = false
                    active.idleDeadline = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS
                    publish(active, "holding")
                    complete(ActionOutcome(ActionResultCode.COMPLETED, "继续保持按住", drag = info))
                }
            }, duration)
            return
        }
        val stroke = if (command.phase == DragPhase.START) {
            active.stroke
        } else {
            val path = stationaryPath(active.point).apply {
                if (target != active.point) lineTo(target.x, target.y)
            }
            active.stroke.continueStroke(path, 0, duration, !ending)
        }
        active.executing = true
        publish(active, if (ending) "ending" else "moving", duration)

        var finished = false
        lateinit var watchdog: Runnable
        fun finish(code: ActionResultCode, error: String? = null) {
            if (finished || session !== active) return
            finished = true
            handler.removeCallbacks(watchdog)
            active.executing = false
            if (code == ActionResultCode.COMPLETED) {
                active.point = target
                active.stroke = stroke
                active.idleDeadline = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS
                publish(active, if (ending) "ended" else "holding")
                val resultInfo = info
                if (ending) reset()
                complete(ActionOutcome(code, if (ending) "已松开" else "本段完成，继续保持按住", drag = resultInfo))
            } else if (error == "gesture_timeout") {
                // Dispatch a final continuation as soon as the queue is released.
                // Ignore any late callback from the timed-out segment.
                active.point = target
                active.stroke = stroke
                if (ending) reset() else requestRelease(error)
                complete(ActionOutcome(code, "等待手势回调超时，正在清理触点", error))
            } else {
                // Android cancels the touch stream when it rejects/cancels a continuation.
                reset()
                complete(ActionOutcome(code, "系统拒绝或取消了拖动，请重新观察", error))
            }
        }
        watchdog = Runnable { finish(ActionResultCode.UNAVAILABLE, "gesture_timeout") }
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = try {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        finish(ActionResultCode.COMPLETED)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription) {
                        finish(ActionResultCode.CANCELLED, "drag_cancelled")
                    }
                },
                handler,
            )
        } catch (_: RuntimeException) {
            false
        }
        if (accepted) {
            handler.postDelayed(watchdog, duration + CALLBACK_GRACE_MS)
        } else {
            finish(ActionResultCode.REJECTED, "drag_rejected")
        }
    }

    private fun publish(active: Session, phase: String, durationMs: Long = 0) {
        info = DragInfo(
            active.dragId, phase, active.frame, active.point,
            if (phase == "ended") null else System.currentTimeMillis() + durationMs + IDLE_TIMEOUT_MS,
        )
    }

    private fun rejected(code: String, detail: String, active: Session? = null) =
        ActionOutcome(ActionResultCode.REJECTED, detail, code, if (active != null) info else null)

    private fun stationaryPath(point: PixelPoint) = Path().apply { moveTo(point.x, point.y) }

    // Android rounds generated touch coordinates to physical pixels. Matching that
    // here avoids empty movements and guarantees exact continuation endpoints.
    private fun roundedPoint(point: PixelPoint) =
        PixelPoint(point.x.roundToInt().toFloat(), point.y.roundToInt().toFloat())

    private class Session(
        val dragId: String,
        val frame: FrameReference,
        var point: PixelPoint,
        var stroke: GestureDescription.StrokeDescription,
        val screenIsCurrent: () -> Boolean,
        var idleDeadline: Long = 0,
        var executing: Boolean = false,
        var releaseReason: String? = null,
    )

    companion object {
        const val IDLE_TIMEOUT_MS = 30_000L
        private const val CONTACT_DURATION_MS = 60L
        private const val MONITOR_INTERVAL_MS = 500L
        private const val CALLBACK_GRACE_MS = 2000L
    }
}
