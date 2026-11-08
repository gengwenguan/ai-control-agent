package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal interface UiAccess {
    val context: Context
    val serviceInfo: AccessibilityServiceInfo?
    val windows: List<AccessibilityWindowInfo>
    val rootInActiveWindow: AccessibilityNodeInfo?
}

internal class ServiceUiAccess(private val service: AccessibilityService) : UiAccess {
    override val context: Context get() = service
    override val serviceInfo get() = service.serviceInfo
    override val windows get() = service.windows
    override val rootInActiveWindow get() = service.rootInActiveWindow
}
