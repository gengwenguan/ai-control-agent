package site.gwghome.aicontrol.control

import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo

enum class NodeOperation(val androidAction: Int) {
    CLICK(AccessibilityNodeInfo.ACTION_CLICK),
    FOCUS(AccessibilityNodeInfo.ACTION_FOCUS),
    SCROLL_FORWARD(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD),
    SCROLL_BACKWARD(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD),
}

enum class FocusDirection(val androidDirection: Int) {
    UP(View.FOCUS_UP), DOWN(View.FOCUS_DOWN),
    LEFT(View.FOCUS_LEFT), RIGHT(View.FOCUS_RIGHT), CENTER(0),
}

internal object NodeActionController {
    fun node(
        service: UiAccess,
        operation: NodeOperation,
        selector: UiNodeCondition,
        packageName: String?,
    ): ActionOutcome = withRoot(service, packageName) { root ->
        var target: AccessibilityNodeInfo? = null
        var matches = 0
        var visited = 0
        var incomplete = false
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (matches > 1) return
            if (visited++ >= MAX_VISITED || depth > MAX_DEPTH || !node.refresh()) {
                incomplete = true
                return
            }
            if (node.isVisibleToUser && selector.matches(describe(node))) {
                matches++
                if (target == null) {
                    @Suppress("DEPRECATION")
                    target = AccessibilityNodeInfo.obtain(node)
                }
            }
            for (index in 0 until node.childCount) {
                if (matches > 1) break
                if (visited >= MAX_VISITED) {
                    incomplete = true
                    break
                }
                val child = node.getChild(index)
                if (child == null) {
                    incomplete = true
                    continue
                }
                try {
                    visit(child, depth + 1)
                } finally {
                    recycle(child)
                }
            }
        }
        try {
            visit(root, 0)
            when {
                matches > 1 -> rejected("node_ambiguous", "多个控件符合条件，请增加匹配字段")
                incomplete -> rejected("ui_incomplete", "控件树无法完整读取，不能确认唯一目标，请重新观察")
                target == null -> rejected("node_not_found", "当前前台窗口没有匹配控件")
                else -> perform(target!!, root, operation, selector)
            }
        } finally {
            target?.let(::recycle)
        }
    }

    fun focus(
        service: UiAccess,
        direction: FocusDirection,
        packageName: String?,
    ): ActionOutcome = withRoot(service, packageName) { root ->
        val focused = findFocused(root)
            ?: return@withRoot rejected("no_focused_node", "当前没有输入焦点，请先用 node 的 FOCUS 选择控件")
        try {
            if (!focused.refresh() || !focused.isFocused || focused.windowId != root.windowId) {
                return@withRoot rejected("stale_node", "焦点已变化，请重新读取页面")
            }
            if (direction == FocusDirection.CENTER) {
                // TV card labels sometimes focus a child of the clickable card.
                var candidate: AccessibilityNodeInfo? = focused
                var ownsCandidate = false
                var depth = 0
                try {
                    while (candidate != null && depth++ <= MAX_DEPTH) {
                        val node = candidate
                        if (!node.refresh() || node.windowId != root.windowId) break
                        if (node.isClickable) {
                            return@withRoot perform(node, root, NodeOperation.CLICK)
                        }
                        if (node == root) break
                        val parent = node.parent
                        if (ownsCandidate) recycle(node)
                        candidate = parent
                        ownsCandidate = parent != null
                    }
                    rejected("node_action_rejected", "焦点控件及其祖先没有可点击入口")
                } finally {
                    if (ownsCandidate) candidate?.let(::recycle)
                }
            } else {
                val next = focused.focusSearch(direction.androidDirection)
                    ?: return@withRoot rejected("focus_target_not_found", "该方向没有可用焦点，请读取控件后直接 FOCUS")
                try {
                    if (next == focused) {
                        rejected("focus_target_not_found", "焦点已到边界")
                    } else {
                        perform(next, root, NodeOperation.FOCUS)
                    }
                } finally {
                    recycle(next)
                }
            }
        } finally {
            recycle(focused)
        }
    }

    private fun findFocused(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val cached = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (cached != null) {
            if (cached.refresh() && cached.isFocused && cached.windowId == root.windowId) return cached
            recycle(cached)
        }
        // ACTION_FOCUS may take effect before the focus event updates Android's
        // accessibility cache. Read fresh child state instead of using the old focus.
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (visited++ >= MAX_VISITED || depth > MAX_DEPTH || !node.refresh()) return null
            if (node.isFocused && node.isVisibleToUser) {
                @Suppress("DEPRECATION")
                return AccessibilityNodeInfo.obtain(node)
            }
            for (index in 0 until node.childCount) {
                if (visited >= MAX_VISITED) break
                val child = node.getChild(index) ?: continue
                try {
                    visit(child, depth + 1)?.let { return it }
                } finally {
                    recycle(child)
                }
            }
            return null
        }
        return visit(root, 0)
    }

    private fun withRoot(
        service: UiAccess,
        packageName: String?,
        action: (AccessibilityNodeInfo) -> ActionOutcome,
    ): ActionOutcome = try {
        val root = UiWindowReader.read(service).root
        try {
            if (packageName != null && root.packageName?.toString() != packageName) {
                rejected("target_app_mismatch", "前台窗口不属于指定应用")
            } else {
                action(root)
            }
        } finally {
            recycle(root)
        }
    } catch (error: UiReadException) {
        ActionOutcome(ActionResultCode.UNAVAILABLE, error.message, error.code)
    } catch (_: RuntimeException) {
        rejected("stale_node", "窗口或控件已变化，请重新观察")
    }

    private fun perform(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo,
        operation: NodeOperation,
        selector: UiNodeCondition? = null,
    ): ActionOutcome {
        if (!node.refresh() || node.windowId != root.windowId ||
            (selector != null && !selector.matches(describe(node)))
        ) {
            return rejected("stale_node", "目标控件已变化，请重新读取页面")
        }
        if (!node.isVisibleToUser || !node.isEnabled ||
            (operation == NodeOperation.FOCUS && !node.isFocusable)
        ) {
            return rejected("node_action_rejected", "目标控件不可见、不可用或不支持焦点")
        }
        if (operation == NodeOperation.FOCUS && node.isFocused) {
            return ActionOutcome(ActionResultCode.COMPLETED, "目标控件已经获得输入焦点")
        }
        return if (node.performAction(operation.androidAction)) {
            ActionOutcome(ActionResultCode.COMPLETED, "控件操作已接受，请等待并确认页面变化")
        } else {
            rejected("node_action_rejected", "应用拒绝该控件操作")
        }
    }

    private fun describe(node: AccessibilityNodeInfo): UiNode {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val text = when {
            node.isPassword -> null
            node.isEditable && ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) ||
                node.text == null) -> ""
            else -> node.text?.toString()
        }
        return UiNode(
            "", null, text, if (node.isPassword) null else node.contentDescription?.toString(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString() else null,
            node.viewIdResourceName, node.className?.toString(),
            UiBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
            node.isClickable, node.isEditable, node.isEnabled, node.isFocused,
            node.isScrollable, node.isLongClickable, node.isCheckable, node.isChecked,
            node.isSelected, node.isPassword, node.isFocusable,
        )
    }

    private fun rejected(code: String, detail: String) =
        ActionOutcome(ActionResultCode.REJECTED, detail, code)

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) = node.recycle()

    private const val MAX_VISITED = 2_000
    private const val MAX_DEPTH = 50
}
