package site.gwghome.aicontrol.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiWaitConditionTest {
    @Test
    fun selectorsMustMatchOneNode() {
        val ui = snapshot(
            node(text = "搜索", editable = false),
            node(text = "", editable = true),
        )
        assertFalse(UiWaitCondition(node = UiNodeCondition(text = "搜索", editable = true)).matches(ui))
        assertTrue(UiWaitCondition(node = UiNodeCondition(text = "", editable = true)).matches(ui))
    }

    @Test
    fun falseSelectorsAndEmptyTextAreConditions() {
        val selector = UiNodeCondition(text = "", focused = false, enabled = false)
        assertTrue(selector.hasSelector)
        assertTrue(selector.matches(node(text = "", focused = false, enabled = false)))
        assertFalse(selector.matches(node(text = "", focused = true, enabled = false)))
        assertFalse(UiNodeCondition(present = false).hasSelector)
        assertTrue(UiWaitCondition(focusedEditable = false).hasCondition)
    }

    @Test
    fun packageGuardAlsoAppliesToAbsence() {
        val condition = UiWaitCondition(
            packageName = "com.target",
            node = UiNodeCondition(text = "加载中", present = false),
        )
        assertFalse(condition.matches(snapshot(node()).copy(packageName = "com.other")))
        assertTrue(condition.matches(snapshot(node())))
        assertFalse(condition.matches(snapshot(node(text = "加载中"))))
    }

    @Test
    fun truncatedObservationCannotProveAbsence() {
        val ui = snapshot(node(text = "完成")).copy(truncated = true)
        assertFalse(UiWaitCondition(node = UiNodeCondition(text = "加载中", present = false)).matches(ui))
        assertFalse(UiWaitCondition(focusedEditable = false).matches(ui))
        assertTrue(UiWaitCondition(node = UiNodeCondition(text = "完成")).matches(ui))
    }

    @Test
    fun focusedEditableRequiresEnabledInputAndAllConditions() {
        val condition = UiWaitCondition(
            packageName = "com.target",
            node = UiNodeCondition(textContains = "蓝牙"),
            focusedEditable = true,
        )
        assertFalse(condition.matches(snapshot(node(text = "蓝牙耳机", editable = true))))
        assertFalse(condition.matches(snapshot(node(text = "蓝牙耳机", editable = true, focused = true, enabled = false))))
        assertTrue(condition.matches(snapshot(node(text = "蓝牙耳机", editable = true, focused = true))))
        assertFalse(condition.matches(snapshot(node(text = "蓝牙耳机", editable = true, focused = true)).copy(packageName = null)))
    }

    @Test
    fun substringMatchIsCaseSensitiveAndDoesNotMatchNull() {
        assertTrue(UiNodeCondition(textContains = "耳机").matches(node(text = "蓝牙耳机 降噪")))
        assertFalse(UiNodeCondition(textContains = "search").matches(node(text = "Search")))
        assertFalse(UiNodeCondition(textContains = "").matches(node(text = null)))
    }

    private fun snapshot(vararg nodes: UiNode) =
        UiSnapshot("test", 0, 1, "APPLICATION", "com.target", 1080, 1920, nodes.toList(), false)

    private fun node(
        text: String? = "其他",
        editable: Boolean = false,
        enabled: Boolean = true,
        focused: Boolean = false,
    ) = UiNode(
        "0", null, text, null, null, null, "android.widget.EditText", UiBounds(0, 0, 100, 100),
        false, editable, enabled, focused, false, false, false, false, false, false,
    )
}
