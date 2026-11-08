package site.gwghome.aicontrol.control

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal object UiWindowReader {
    data class Window(val root: AccessibilityNodeInfo, val type: String?)

    fun read(service: UiAccess): Window {
        if (!TextInputController.isAvailable(service)) {
            throw UiReadException("window_content_unavailable", "请重新开启远控无障碍服务，以授予读取页面控件的能力")
        }
        val windows = service.windows
        var type: String? = null
        val root = try {
            val candidates = windows.filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val window = candidates.filter { it.isFocused }.maxByOrNull { it.layer }
                ?: candidates.filter { it.isActive }.maxByOrNull { it.layer }
            if (window != null) {
                type = when (window.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "ACCESSIBILITY_OVERLAY"
                    AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "SPLIT_SCREEN_DIVIDER"
                    else -> "UNKNOWN"
                }
                // Never act on an app behind a focused, unreadable system dialog.
                window.root
            } else {
                service.rootInActiveWindow
            }
        } finally {
            @Suppress("DEPRECATION")
            windows.forEach { it.recycle() }
        } ?: throw UiReadException("window_unavailable", "当前没有可读取的前台窗口")
        if (!root.refresh()) {
            @Suppress("DEPRECATION")
            root.recycle()
            throw UiReadException("window_unavailable", "当前窗口正在变化，请稍后重试")
        }
        return Window(root, type)
    }
}
