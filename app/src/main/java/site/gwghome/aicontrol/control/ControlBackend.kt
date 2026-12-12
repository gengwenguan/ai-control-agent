package site.gwghome.aicontrol.control

import android.content.Intent

interface ControlBackend {
    val name: String
    val nativeKeyInjection: Boolean
    val isConnected: Boolean
    val isTextInputAvailable: Boolean
    val isUiAvailable: Boolean
    val isGestureAvailable: Boolean
    val isDragAvailable: Boolean
    val maxTouchPoints: Int
    /** New presses before all pointers lift; null means no cumulative limit. */
    val maxTouchStarts: Int? get() = null
    val isUnlockAvailable: Boolean get() = false
    val isScreenHintAvailable: Boolean get() = false
    val dragInfo: DragInfo?
    fun observeUi(): ActionFuture<UiSnapshot>
    fun waitForUi(condition: UiWaitCondition, timeoutMs: Long): ActionFuture<UiWaitResult>
    fun tap(point: PixelPoint): ActionFuture<ActionOutcome>
    fun swipe(from: PixelPoint, to: PixelPoint, durationMillis: Long): ActionFuture<ActionOutcome>
    fun global(action: Int): ActionFuture<ActionOutcome>
    fun unlockToHome(): ActionFuture<ActionOutcome> = ActionFuture<ActionOutcome>().apply {
        complete(ActionOutcome(ActionResultCode.UNAVAILABLE, "当前后端不支持唤醒解锁", "unlock_unavailable"))
    }
    fun showScreenHint(text: String, ttlMs: Long, packageName: String?): ActionFuture<ActionOutcome> =
        ActionFuture<ActionOutcome>().apply {
            complete(ActionOutcome(ActionResultCode.UNAVAILABLE, "当前后端不支持屏幕提示", "hint_unavailable"))
        }
    fun launchApp(intent: Intent): ActionFuture<ActionOutcome>
    fun setText(text: String, packageName: String?): ActionFuture<ActionOutcome>
    fun drag(command: DragCommand): ActionFuture<ActionOutcome>
    fun node(operation: NodeOperation, selector: UiNodeCondition, packageName: String?): ActionFuture<ActionOutcome>
    fun focus(direction: FocusDirection, packageName: String?): ActionFuture<ActionOutcome>
}
