package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal object TextInputController {
    fun isAvailable(service: UiAccess): Boolean =
        service.serviceInfo?.let {
            it.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0
        } == true

    fun setText(
        service: UiAccess,
        text: String,
        packageName: String?,
        handler: Handler,
        shouldContinue: () -> Boolean,
        complete: (ActionOutcome) -> Unit,
    ) {
        if (!isAvailable(service)) {
            complete(
                ActionOutcome(
                    ActionResultCode.UNAVAILABLE,
                    "请重新开启手机远控无障碍服务，以授予读取输入框的能力",
                    "window_content_unavailable",
                ),
            )
            return
        }
        val input = try {
            findFocusedInput(service)
        } catch (_: RuntimeException) {
            complete(
                ActionOutcome(ActionResultCode.UNAVAILABLE, "无法读取当前窗口", "window_unavailable"),
            )
            return
        }
        if (input == null) {
            complete(
                ActionOutcome(ActionResultCode.REJECTED, "请先点击目标输入框", "no_focused_input"),
            )
            return
        }
        val rejection = when {
            packageName != null && input.packageName?.toString() != packageName ->
                ActionOutcome(
                    ActionResultCode.REJECTED,
                    "当前输入框不属于指定应用",
                    "target_app_mismatch",
                )
            !input.isEditable || !input.isEnabled ->
                ActionOutcome(
                    ActionResultCode.REJECTED,
                    "当前焦点控件不可编辑",
                    "input_not_editable",
                )
            else -> null
        }
        if (rejection != null) {
            recycle(input)
            complete(rejection)
            return
        }
        val accepted = try {
            shouldContinue() && input.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                },
            )
        } catch (_: RuntimeException) {
            false
        }
        if (!accepted) {
            recycle(input)
            complete(
                ActionOutcome(
                    ActionResultCode.REJECTED,
                    "系统或应用拒绝直接写入该输入框",
                    "set_text_rejected",
                ),
            )
            return
        }

        fun confirm(attempt: Int) {
            val confirmed = try {
                input.refresh() &&
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && input.isShowingHintText) ""
                    else input.text?.toString().orEmpty()) == text
            } catch (_: RuntimeException) {
                false
            }
            if (confirmed || attempt >= CONFIRM_ATTEMPTS || !shouldContinue()) {
                recycle(input)
                complete(
                    if (confirmed) {
                        ActionOutcome(ActionResultCode.COMPLETED, "已确认输入框内容更新")
                    } else {
                        ActionOutcome(
                            ActionResultCode.REJECTED,
                            "已提交文字，但未能确认输入框内容；请查看截图后再决定是否重试",
                            "text_not_confirmed",
                        )
                    },
                )
            } else {
                handler.postDelayed({ confirm(attempt + 1) }, CONFIRM_INTERVAL_MILLIS)
            }
        }
        confirm(0)
    }

    private fun findFocusedInput(service: UiAccess): AccessibilityNodeInfo? {
        val windows = service.windows
        val root = try {
            windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            }?.root ?: service.rootInActiveWindow
        } finally {
            @Suppress("DEPRECATION")
            windows.forEach { it.recycle() }
        } ?: throw IllegalStateException("No accessible application window")
        var input: AccessibilityNodeInfo? = null
        try {
            input = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            return input
        } finally {
            if (root !== input) {
                recycle(root)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) = node.recycle()

    private const val CONFIRM_INTERVAL_MILLIS = 50L
    private const val CONFIRM_ATTEMPTS = 10
}
