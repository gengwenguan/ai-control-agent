package site.gwghome.aicontrol.control

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import site.gwghome.aicontrol.R
import kotlin.math.roundToInt

/** Owned by the connected accessibility service and used only on the main thread. */
internal class ScreenHintController(private val service: ControlAccessibilityService) {
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager get() = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: TextView? = null
    private var targetPackage: String? = null
    private val expire = Runnable { clear() }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = clear()
    }
    private var watchingScreen = false

    fun show(text: String, ttlMs: Long, packageName: String?): ActionOutcome {
        val active = foregroundPackage()
        if (active == null || packageName != null && active != packageName) {
            return ActionOutcome(ActionResultCode.REJECTED,
                "当前没有匹配且已解锁的应用页面，请重新读取页面", "hint_target_unavailable")
        }
        return try {
            val label = service.getString(R.string.screen_hint_text, text)
            val existing = view
            if (existing == null) {
                val hint = TextView(service).apply {
                    setText(label)
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    maxWidth = minOf(dp(360), service.resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(1)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    background = GradientDrawable().apply {
                        setColor(Color.argb(158, 20, 22, 27))
                        cornerRadius = dp(8).toFloat()
                    }
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(8)
                }
                windowManager.addView(hint, params)
                view = hint
                val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
                if (Build.VERSION.SDK_INT >= 33) {
                    service.registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    service.registerReceiver(screenOff, filter)
                }
                watchingScreen = true
            } else {
                existing.text = label
            }
            targetPackage = active
            handler.removeCallbacks(expire)
            handler.postDelayed(expire, ttlMs)
            ActionOutcome(ActionResultCode.COMPLETED, "已在手机屏幕上显示提示")
        } catch (_: RuntimeException) {
            clear()
            ActionOutcome(ActionResultCode.UNAVAILABLE, "当前无法显示屏幕提示", "hint_unavailable")
        }
    }

    fun onWindowChanged() {
        if (view != null && foregroundPackage() != targetPackage) clear()
    }

    fun clear() {
        handler.removeCallbacks(expire)
        targetPackage = null
        if (watchingScreen) {
            watchingScreen = false
            service.unregisterReceiver(screenOff)
        }
        val previous = view
        view = null
        if (previous != null) runCatching { windowManager.removeViewImmediate(previous) }
    }

    private fun foregroundPackage(): String? {
        val state = DeviceState.read(service)
        if (!state.interactive || state.keyguardLocked) return null
        val window = try { UiWindowReader.read(ServiceUiAccess(service)) }
        catch (_: UiReadException) { return null }
        return try {
            window.root.packageName?.toString()?.takeIf { window.type == null || window.type == "APPLICATION" }
        } finally {
            @Suppress("DEPRECATION")
            window.root.recycle()
        }
    }

    private fun dp(value: Int) = (value * service.resources.displayMetrics.density).roundToInt()
}
