package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager

/** One queued action: wake, dismiss an unsecured keyguard, then confirm HOME. */
@TargetApi(Build.VERSION_CODES.N)
internal object UnlockController {
    const val TIMEOUT_MS = 8_000L

    @Suppress("DEPRECATION")
    fun unlock(
        service: AccessibilityService,
        handler: Handler,
        shouldContinue: () -> Boolean,
        complete: (ActionOutcome) -> Unit,
    ) {
        val home = service.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
        if (home == null || home == "android") {
            complete(ActionOutcome(ActionResultCode.REJECTED, "未找到默认桌面，请先在手机上选择桌面", "home_unavailable"))
            return
        }
        val power = service.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "phone-control:unlock",
        )
        var finished = false
        var swipes = 0
        var homeSent = false
        var dismissTried = false
        var dismissActive = false
        var dismissal: UnlockActivity.DismissRequest? = null
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS

        fun finish(outcome: ActionOutcome) {
            if (finished) return
            finished = true
            dismissal?.cancel()
            if (wakeLock.isHeld) wakeLock.release()
            complete(outcome)
        }

        fun active(): Boolean {
            if (finished) return false
            if (!shouldContinue()) {
                finish(ActionOutcome(ActionResultCode.CANCELLED, "唤醒解锁请求已取消", "action_cancelled"))
                return false
            }
            return true
        }

        fun step() {
            if (!active()) return
            try {
                val state = DeviceState.read(service)
                if (SystemClock.uptimeMillis() >= deadline) {
                    val blocked = state.interactive && state.keyguardLocked && dismissActive && dismissal?.activity == null
                    finish(ActionOutcome(
                        ActionResultCode.REJECTED,
                        if (blocked) "系统阻止解锁界面显示，请允许远控应用在锁屏显示和后台弹出界面"
                        else "未能在期限内确认已解锁并进入桌面，请查看设备状态",
                        if (blocked) "lockscreen_permission_required" else if (!state.interactive) "wake_failed"
                        else if (state.keyguardLocked) "unlock_failed" else "home_not_visible",
                    ))
                    return
                }
                if (!state.interactive) {
                    handler.postDelayed({ step() }, 150)
                    return
                }
                if (state.keyguardLocked) {
                    if (state.keyguardSecure) {
                        finish(ActionOutcome(ActionResultCode.REJECTED,
                            "屏幕已唤醒，但需要在手机上完成密码、图案或生物识别验证", "secure_keyguard"))
                        return
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !dismissTried) {
                        dismissTried = true
                        dismissActive = true
                        dismissal = UnlockActivity.dismiss(service, shouldContinue) { dismissActive = false }
                    }
                    if (dismissActive) {
                        // HOME temporarily suppresses background app switches;
                        // wait within the action deadline rather than failing early.
                        handler.postDelayed({ step() }, 150)
                        return
                    }
                    if (swipes < 2) {
                        val metrics = DisplayMetrics()
                        (service.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                            .defaultDisplay.getRealMetrics(metrics)
                        swipes++
                        CoordinateGestureController.dispatch(service,
                            PixelPoint((metrics.widthPixels - 1) * 0.5f, (metrics.heightPixels - 1) * 0.82f),
                            PixelPoint((metrics.widthPixels - 1) * 0.5f, (metrics.heightPixels - 1) * 0.20f),
                            550, handler,
                        ) { outcome ->
                            if (active()) {
                                if (outcome.code != ActionResultCode.COMPLETED) {
                                    finish(outcome.copy(errorCode = "unlock_gesture_failed"))
                                } else handler.postDelayed({ step() }, 700)
                            }
                        }
                        return
                    }
                } else if (!homeSent) {
                    if (!service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
                        finish(ActionOutcome(ActionResultCode.REJECTED, "系统拒绝返回桌面", "home_rejected"))
                        return
                    }
                    homeSent = true
                } else {
                    val visible = try {
                        val root = UiWindowReader.read(ServiceUiAccess(service)).root
                        try { root.packageName?.toString() == home } finally { root.recycle() }
                    } catch (_: UiReadException) { false }
                    if (visible) {
                        finish(ActionOutcome(ActionResultCode.COMPLETED, "已唤醒、解除锁屏并确认进入主屏幕"))
                        return
                    }
                }
                handler.postDelayed({ step() }, 150)
            } catch (_: RuntimeException) {
                finish(ActionOutcome(ActionResultCode.UNAVAILABLE, "系统无法完成唤醒解锁，请查看设备状态", "unlock_unavailable"))
            }
        }

        try {
            if (!active()) return
            val wasInteractive = power.isInteractive
            wakeLock.acquire(TIMEOUT_MS + 1_000)
            // Screen-on and MIUI keyguard animations must settle before swiping.
            handler.postDelayed({ step() }, if (wasInteractive) 200 else 800)
        } catch (_: RuntimeException) {
            finish(ActionOutcome(ActionResultCode.UNAVAILABLE, "系统拒绝唤醒屏幕", "wake_unavailable"))
        }
    }
}
