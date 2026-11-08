package site.gwghome.aicontrol.control

import android.annotation.TargetApi
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler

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
}
