package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Configuration
import android.view.accessibility.AccessibilityEvent

class ControlAccessibilityService : AccessibilityService() {
    internal val screenHint = ScreenHintController(this)

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.register(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) screenHint.onWindowChanged()
        AccessibilityBridge.onUiChanged()
    }

    override fun onInterrupt() = screenHint.clear()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        screenHint.clear()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        screenHint.clear()
        AccessibilityBridge.unregister(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        screenHint.clear()
        AccessibilityBridge.unregister(this)
        super.onDestroy()
    }
}
