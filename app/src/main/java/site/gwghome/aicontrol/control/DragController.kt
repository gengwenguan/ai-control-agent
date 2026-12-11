package site.gwghome.aicontrol.control

import android.annotation.TargetApi
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.Build
import android.os.SystemClock
import site.gwghome.aicontrol.capture.FrameReference
import kotlin.math.roundToInt

enum class DragPhase { START, MOVE, END }

data class DragPointer(val id: Int, val point: PixelPoint)

data class DragCommand(
    val dragId: String,
    val phase: DragPhase,
    val pointers: List<DragPointer> = emptyList(),
    val frame: FrameReference? = null,
    val durationMs: Long = 200,
    val immediateIfUnchanged: Boolean = false,
    val screenIsCurrent: () -> Boolean = { true },
)

data class DragInfo(
    val dragId: String,
    val phase: String,
    val frame: FrameReference,
    val point: PixelPoint,
    val expiresAtMillis: Long?,
    val pointers: List<DragPointer>,
    val remainingTouchStarts: Int? = null,
)

/**
 * Each segment continues all retained pointers. Removed pointers lift, new ones
 * press, and END releases all. Called on the same queue as other actions.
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
            active = Session(command.dragId, frame, command.pointers.map(::roundedPointer), command.screenIsCurrent)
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

        val target = if (command.phase == DragPhase.END) emptyList() else command.pointers.map(::roundedPointer)
        val duration = when (command.phase) {
            DragPhase.START -> CONTACT_DURATION_MS
            DragPhase.MOVE -> command.durationMs
            DragPhase.END -> RELEASE_DURATION_MS
        }
        val ending = command.phase == DragPhase.END
        if (command.phase == DragPhase.MOVE &&
            DragGesture.touchStarts(active.pointers, target, active.touchStarts) > GestureDescription.getMaxStrokeCount()) {
            // MotionEventInjector retains the IDs of lifted strokes until all
            // pointers lift. Reject before dispatch so retained touches stay down.
            complete(rejected("touch_limit_reached", "本次连续操作的按下次数已达上限，请全部松开后重试", active))
            return
        }
        if (command.phase == DragPhase.MOVE && target.associateBy { it.id } == active.pointers.associateBy { it.id }) {
            // Android 9 rejects a stationary continuation because it generates no
            // MotionEvents. Keep the original stroke and renew the lease locally.
            fun finishHold() {
                if (session === active) {
                    active.executing = false
                    active.idleDeadline = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS
                    publish(active, "holding")
                    complete(ActionOutcome(ActionResultCode.COMPLETED, "继续保持按住", drag = info))
                }
            }
            if (command.immediateIfUnchanged) {
                // A reliable position before lift only confirms a target already injected.
                finishHold()
            } else {
                active.executing = true
                publish(active, "holding", duration)
                handler.postDelayed(::finishHold, duration)
            }
            return
        }
        if (command.phase == DragPhase.MOVE && DragGesture.requiresReleaseBeforeAdd(active.pointers, target)) {
            // Android 9 uses the stroke's array index for POINTER_DOWN. Finish
            // removals first so ended strokes cannot shift newly added indices.
            // This also keeps every gesture within getMaxStrokeCount().
            val retained = active.pointers.filter { old -> target.any { it.id == old.id } }
            dispatchSegment(service, active, retained, CONTACT_DURATION_MS, false) { result ->
                if (result.code == ActionResultCode.COMPLETED) {
                    dispatchSegment(service, active, target, duration, false, complete)
                } else complete(result)
            }
        } else if (command.phase == DragPhase.MOVE &&
            Build.VERSION.SDK_INT in Build.VERSION_CODES.O..Build.VERSION_CODES.P &&
            duration in 32L..64L && active.pointers.map { it.id }.toSet() == target.map { it.id }.toSet()) {
            // The final sample gap stays above Android 9's 20 ms extrapolation
            // window and below its 40 ms velocity-history reset.
            val initialDuration = duration - 28
            val fraction = initialDuration.toFloat() / duration
            val middle = target.map { next ->
                val from = active.pointers.first { it.id == next.id }.point
                roundedPointer(next.copy(point = PixelPoint(
                    from.x + (next.point.x - from.x) * fraction,
                    from.y + (next.point.y - from.y) * fraction,
                )))
            }
            if (middle.associateBy { it.id } == active.pointers.associateBy { it.id } || middle == target) {
                dispatchSegment(service, active, target, duration, false, complete)
            } else {
                dispatchSegment(service, active, middle, initialDuration, false) { result ->
                    if (result.code == ActionResultCode.COMPLETED) {
                        dispatchSegment(service, active, target, 28, false, complete)
                    } else complete(result)
                }
            }
        } else {
            dispatchSegment(service, active, target, duration, ending, complete)
        }
    }

    private fun dispatchSegment(
        service: ControlAccessibilityService,
        active: Session,
        target: List<DragPointer>,
        duration: Long,
        ending: Boolean,
        complete: (ActionOutcome) -> Unit,
    ) {
        val segment = DragGesture.segment(active.pointers, active.strokes, target, duration)
        val strokes = segment.continuing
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
                active.touchStarts = DragGesture.touchStarts(
                    active.pointers.filter { it.id in active.strokes }, target, active.touchStarts)
                active.pointers = target
                active.point = target.firstOrNull()?.point ?: active.point
                active.strokes = strokes
                active.idleDeadline = SystemClock.uptimeMillis() + IDLE_TIMEOUT_MS
                publish(active, if (ending) "ended" else "holding")
                val resultInfo = info
                if (ending) reset()
                complete(ActionOutcome(code, if (ending) "已松开" else "本段完成，继续保持按住", drag = resultInfo))
            } else if (error == "gesture_timeout") {
                // Dispatch a final continuation as soon as the queue is released.
                // Ignore any late callback from the timed-out segment.
                active.pointers = target
                active.point = target.firstOrNull()?.point ?: active.point
                active.strokes = strokes
                if (ending || strokes.isEmpty()) reset() else requestRelease(error)
                complete(ActionOutcome(code, "等待手势回调超时，正在清理触点", error))
            } else {
                // Android cancels the touch stream when it rejects/cancels a continuation.
                reset()
                complete(ActionOutcome(code, "系统拒绝或取消了拖动，请重新观察", error))
            }
        }
        watchdog = Runnable { finish(ActionResultCode.UNAVAILABLE, "gesture_timeout") }
        val gesture = segment.gesture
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
            active.pointers,
            GestureDescription.getMaxStrokeCount() - active.touchStarts,
        )
    }

    private fun rejected(code: String, detail: String, active: Session? = null) =
        ActionOutcome(ActionResultCode.REJECTED, detail, code, if (active != null) info else null)

    // Android rounds generated touch coordinates to physical pixels. Matching that
    // here avoids empty movements and guarantees exact continuation endpoints.
    private fun roundedPointer(pointer: DragPointer) = pointer.copy(point =
        PixelPoint(pointer.point.x.roundToInt().toFloat(), pointer.point.y.roundToInt().toFloat()))

    private class Session(
        val dragId: String,
        val frame: FrameReference,
        var pointers: List<DragPointer>,
        val screenIsCurrent: () -> Boolean,
        var idleDeadline: Long = 0,
        var executing: Boolean = false,
        var releaseReason: String? = null,
    ) {
        var point = pointers.first().point
        var strokes = linkedMapOf<Int, GestureDescription.StrokeDescription>()
        var touchStarts = 0
    }

    companion object {
        const val IDLE_TIMEOUT_MS = 30_000L
        private const val CONTACT_DURATION_MS = 16L
        private const val RELEASE_DURATION_MS = 20L
        private const val MONITOR_INTERVAL_MS = 500L
        private const val CALLBACK_GRACE_MS = 2000L
    }
}
