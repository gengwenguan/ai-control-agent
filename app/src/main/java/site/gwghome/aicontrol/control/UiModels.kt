package site.gwghome.aicontrol.control

data class UiBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

data class UiNode(
    val id: String,
    val parentId: String?,
    val text: String?,
    val contentDescription: String?,
    val hintText: String?,
    val resourceId: String?,
    val className: String?,
    val bounds: UiBounds,
    val clickable: Boolean,
    val editable: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val scrollable: Boolean,
    val longClickable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val password: Boolean,
    val focusable: Boolean = false,
)

data class UiSnapshot(
    val snapshotId: String,
    val observedAtMillis: Long,
    val windowId: Int,
    val windowType: String?,
    val packageName: String?,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<UiNode>,
    val truncated: Boolean,
)

data class UiNodeCondition(
    val text: String? = null,
    val textContains: String? = null,
    val contentDescription: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val clickable: Boolean? = null,
    val editable: Boolean? = null,
    val enabled: Boolean? = null,
    val focused: Boolean? = null,
    val focusable: Boolean? = null,
    val bounds: UiBounds? = null,
    val present: Boolean = true,
) {
    val hasSelector: Boolean
        get() = text != null || textContains != null || contentDescription != null ||
            resourceId != null || className != null || clickable != null ||
            editable != null || enabled != null || focused != null || focusable != null || bounds != null

    fun matches(node: UiNode): Boolean =
        (text == null || node.text == text) &&
            (textContains == null || node.text?.contains(textContains) == true) &&
            (contentDescription == null || node.contentDescription == contentDescription) &&
            (resourceId == null || node.resourceId == resourceId) &&
            (className == null || node.className == className) &&
            (clickable == null || node.clickable == clickable) &&
            (editable == null || node.editable == editable) &&
            (enabled == null || node.enabled == enabled) &&
            (focused == null || node.focused == focused) &&
            (focusable == null || node.focusable == focusable) &&
            (bounds == null || node.bounds == bounds)
}

data class UiWaitCondition(
    val packageName: String? = null,
    val node: UiNodeCondition? = null,
    val focusedEditable: Boolean? = null,
) {
    val hasCondition: Boolean
        get() = packageName != null || node != null || focusedEditable != null

    fun matches(ui: UiSnapshot): Boolean {
        if (packageName != null && ui.packageName != packageName) return false
        node?.let {
            val found = ui.nodes.any(it::matches)
            if (found != it.present || (!it.present && ui.truncated)) return false
        }
        focusedEditable?.let {
            val found = ui.nodes.any { node -> node.editable && node.enabled && node.focused }
            if (found != it || (!it && ui.truncated)) return false
        }
        return true
    }
}

data class UiWaitResult(val matched: Boolean, val elapsedMs: Long, val ui: UiSnapshot?)

class UiReadException(val code: String, override val message: String) : RuntimeException(message)
