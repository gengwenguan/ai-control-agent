package site.gwghome.aicontrol.control

import android.annotation.TargetApi
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.SystemClock

// Kept separate so API 22 can load the control bridge without gesture classes.
@TargetApi(Build.VERSION_CODES.N)
internal object CoordinateGestureController {
    fun dispatch(
        service: AccessibilityService,
        from: PixelPoint,
        to: PixelPoint,
        durationMs: Long,
        handler: Handler,
        complete: (ActionOutcome) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O..Build.VERSION_CODES.P && from != to) {
            dispatchSampledSwipe(service, from, to, durationMs, handler, complete)
            return
        }
        val path = Path().apply {
            moveTo(from.x, from.y)
            if (from != to) lineTo(to.x, to.y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val accepted = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) {
                    complete(ActionOutcome(ActionResultCode.COMPLETED, "手势执行完成"))
                }

                override fun onCancelled(gestureDescription: GestureDescription) {
                    complete(ActionOutcome(ActionResultCode.CANCELLED, "手势已取消"))
                }
            },
            handler,
        )
        if (!accepted) complete(ActionOutcome(ActionResultCode.REJECTED, "系统拒绝提交该手势"))
    }

    @TargetApi(Build.VERSION_CODES.O)
    private fun dispatchSampledSwipe(
        service: AccessibilityService,
        from: PixelPoint,
        to: PixelPoint,
        durationMs: Long,
        handler: Handler,
        complete: (ActionOutcome) -> Unit,
    ) {
        // Android 8–9 samples each gesture every 100 ms. Short continuations
        // supply real MOVE events without changing the path or lifting the finger.
        val startedAt = SystemClock.uptimeMillis()
        var previous: GestureDescription.StrokeDescription? = null
        var point = from
        fun next() {
            val elapsed = SystemClock.uptimeMillis() - startedAt
            val duration = (durationMs - elapsed).coerceIn(1L, 16L)
            val fraction = ((elapsed + duration).toFloat() / durationMs).coerceAtMost(1f)
            val target = if (fraction == 1f) to else PixelPoint(
                from.x + (to.x - from.x) * fraction, from.y + (to.y - from.y) * fraction,
            )
            val continuing = fraction < 1f
            val path = Path().apply {
                moveTo(point.x, point.y)
                if (target != point) lineTo(target.x, target.y)
            }
            val stroke = previous?.continueStroke(path, 0, duration, continuing)
                ?: GestureDescription.StrokeDescription(path, 0, duration, continuing)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = service.dispatchGesture(gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) {
                        previous = stroke
                        point = target
                        if (continuing) next()
                        else complete(ActionOutcome(ActionResultCode.COMPLETED, "手势执行完成"))
                    }

                    override fun onCancelled(gestureDescription: GestureDescription) {
                        complete(ActionOutcome(ActionResultCode.CANCELLED, "手势已取消"))
                    }
                }, handler)
            if (!accepted) complete(ActionOutcome(ActionResultCode.REJECTED, "系统拒绝提交该手势"))
        }
        next()
    }
}
