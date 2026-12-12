package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque

enum class ActionResultCode {
    COMPLETED,
    SUBMITTED,
    CANCELLED,
    REJECTED,
    UNAVAILABLE,
}

data class ActionOutcome(
    val code: ActionResultCode,
    val detail: String,
    val errorCode: String? = null,
    val drag: DragInfo? = null,
)

object AccessibilityBridge : ControlBackend {
    override val name = "accessibility"
    override val nativeKeyInjection = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<PendingAction>()

    @Volatile
    private var service: ControlAccessibilityService? = null
    private var current: PendingAction? = null
    private val uiController = UiObservationController(mainHandler) { service?.let(::ServiceUiAccess) }
    private val dragController: DragController? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            DragController(mainHandler) { dragId ->
                queue.addFirst(DragAction(DragCommand(dragId, DragPhase.END), ActionFuture()))
                drain()
            }
        } else null
    }

    override val isConnected: Boolean
        get() = service != null

    val isScreenshotAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            service?.let { AccessibilityScreenshotApi30.isAvailable(it) } == true

    internal fun screenshotService(): ControlAccessibilityService? = service

    override val isTextInputAvailable: Boolean
        get() = service?.let { TextInputController.isAvailable(ServiceUiAccess(it)) } == true

    override val isUiAvailable: Boolean
        get() = isTextInputAvailable

    override val isGestureAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && service?.serviceInfo?.capabilities?.let {
            it and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0
        } == true

    override val isDragAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isGestureAvailable

    override val maxTouchPoints: Int
        get() = if (isDragAvailable) android.accessibilityservice.GestureDescription.getMaxStrokeCount() else 0

    override val maxTouchStarts: Int get() = maxTouchPoints

    override val isUnlockAvailable: Boolean
        get() = isGestureAvailable && isUiAvailable

    override val isScreenHintAvailable: Boolean
        get() = isUiAvailable

    override val dragInfo: DragInfo?
        get() = dragController?.info

    override fun observeUi(): ActionFuture<UiSnapshot> = uiController.observe()

    override fun waitForUi(condition: UiWaitCondition, timeoutMs: Long): ActionFuture<UiWaitResult> =
        uiController.waitFor(condition, timeoutMs)

    fun onUiChanged() = uiController.onUiChanged()

    fun register(connectedService: ControlAccessibilityService) {
        mainHandler.post {
            service = connectedService
            uiController.onServiceChanged()
            drain()
        }
    }

    fun unregister(disconnectedService: ControlAccessibilityService) {
        mainHandler.post {
            if (service !== disconnectedService) {
                return@post
            }
            service = null
            dragController?.reset()
            uiController.onServiceChanged()
            current?.future?.complete(
                ActionOutcome(ActionResultCode.UNAVAILABLE, "无障碍服务已断开"),
            )
            current = null
            while (queue.isNotEmpty()) {
                queue.removeFirst().future.complete(
                    ActionOutcome(ActionResultCode.UNAVAILABLE, "无障碍服务已断开"),
                )
            }
        }
    }

    override fun tap(point: PixelPoint): ActionFuture<ActionOutcome> =
        enqueue(TapAction(point, ActionFuture()))

    override fun swipe(
        from: PixelPoint,
        to: PixelPoint,
        durationMillis: Long,
    ): ActionFuture<ActionOutcome> =
        enqueue(SwipeAction(from, to, durationMillis, ActionFuture()))

    override fun global(action: Int): ActionFuture<ActionOutcome> =
        enqueue(GlobalAction(action, ActionFuture()))

    override fun unlockToHome(): ActionFuture<ActionOutcome> =
        enqueue(UnlockAction(ActionFuture()))

    override fun showScreenHint(text: String, ttlMs: Long, packageName: String?): ActionFuture<ActionOutcome> {
        val future = ActionFuture<ActionOutcome>()
        mainHandler.post {
            if (!future.isCancelled) future.complete(
                service?.screenHint?.show(text, ttlMs, packageName)
                    ?: ActionOutcome(ActionResultCode.UNAVAILABLE, "请先连接手机无障碍服务", "hint_unavailable"),
            )
        }
        return future
    }

    override fun launchApp(intent: Intent): ActionFuture<ActionOutcome> =
        enqueue(LaunchAction(intent, ActionFuture()))

    override fun setText(text: String, packageName: String?): ActionFuture<ActionOutcome> =
        enqueue(TextAction(text, packageName, ActionFuture()))

    override fun drag(command: DragCommand): ActionFuture<ActionOutcome> =
        enqueue(DragAction(command, ActionFuture()))

    override fun node(operation: NodeOperation, selector: UiNodeCondition, packageName: String?) =
        enqueue(NodeAction(operation, selector, packageName, ActionFuture()))

    override fun focus(direction: FocusDirection, packageName: String?) =
        enqueue(FocusAction(direction, packageName, ActionFuture()))

    private fun <T : PendingAction> enqueue(action: T): ActionFuture<ActionOutcome> {
        action.future.onComplete {
            if (action.future.isCancelled && action is DragAction) {
                mainHandler.post {
                    if (current === action) dragController?.requestRelease("action_cancelled")
                }
            }
        }
        mainHandler.post {
            if (dragController?.isActive == true && action !is DragAction) {
                action.future.complete(
                    ActionOutcome(
                        ActionResultCode.REJECTED, "当前正在按住拖动，请先松开",
                        "drag_in_progress", dragController?.info,
                    ),
                )
                return@post
            }
            queue.addLast(action)
            drain()
        }
        return action.future
    }

    private fun drain() {
        if (current != null) {
            return
        }

        val connectedService = service
        if (connectedService == null) {
            while (queue.isNotEmpty()) {
                queue.removeFirst().future.complete(
                    ActionOutcome(ActionResultCode.UNAVAILABLE, "无障碍服务未连接"),
                )
            }
            return
        }

        while (queue.peekFirst()?.future?.isCancelled == true) {
            queue.removeFirst()
        }
        val action = queue.pollFirst() ?: return
        current = action
        if (dragController?.isActive == true && action !is DragAction) {
            finish(
                action,
                ActionOutcome(
                    ActionResultCode.REJECTED, "当前正在按住拖动，请先松开",
                    "drag_in_progress", dragController?.info,
                ),
            )
            return
        }
        if ((action is TapAction || action is SwipeAction) && !isGestureAvailable ||
            action is DragAction && !isDragAvailable
        ) {
            finish(action, ActionOutcome(
                ActionResultCode.UNAVAILABLE, "当前系统不支持该触摸手势，请使用控件或焦点操作",
                "gesture_unavailable",
            ))
            return
        }
        when (action) {
            is UnlockAction -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isUnlockAvailable) {
                    UnlockController.unlock(
                        connectedService, mainHandler,
                        shouldContinue = { current === action && !action.future.isCancelled && service === connectedService },
                        complete = { finish(action, it) },
                    )
                } else finish(action, ActionOutcome(ActionResultCode.UNAVAILABLE,
                    "唤醒解锁需要 Android API 24+ 及已连接的无障碍手势和窗口读取能力", "unlock_unavailable"))
            }
            is DragAction -> dragController!!.execute(connectedService, action.command) {
                finish(action, it)
            }
            is TapAction -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    CoordinateGestureController.dispatch(
                        connectedService, action.point, action.point, 60L, mainHandler,
                    ) { finish(action, it) }
                }
            }
            is SwipeAction -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    CoordinateGestureController.dispatch(
                        connectedService, action.from, action.to, action.durationMillis, mainHandler,
                    ) { finish(action, it) }
                }
            }
            is NodeAction -> finish(
                action,
                NodeActionController.node(ServiceUiAccess(connectedService), action.operation, action.selector, action.packageName),
            )
            is FocusAction -> finish(
                action,
                NodeActionController.focus(ServiceUiAccess(connectedService), action.direction, action.packageName),
            )
            is TextAction -> TextInputController.setText(
                ServiceUiAccess(connectedService),
                action.text,
                action.packageName,
                mainHandler,
                shouldContinue = { current === action && !action.future.isCancelled },
                complete = { finish(action, it) },
            )
            is LaunchAction -> {
                val outcome = try {
                    connectedService.startActivity(action.intent)
                    ActionOutcome(
                        ActionResultCode.SUBMITTED,
                        "已向系统提交应用启动请求，请通过截图确认前台画面",
                    )
                } catch (_: ActivityNotFoundException) {
                    ActionOutcome(ActionResultCode.REJECTED, "应用启动入口已失效")
                } catch (_: SecurityException) {
                    ActionOutcome(ActionResultCode.REJECTED, "系统拒绝启动该应用")
                }
                finish(action, outcome)
            }
            is GlobalAction -> {
                val performed = connectedService.performGlobalAction(action.action)
                finish(
                    action,
                    if (performed) {
                        ActionOutcome(ActionResultCode.COMPLETED, "系统操作执行完成")
                    } else {
                        ActionOutcome(ActionResultCode.REJECTED, "系统拒绝执行该操作")
                    },
                )
            }
        }
    }

    private fun finish(action: PendingAction, outcome: ActionOutcome) {
        mainHandler.post {
            if (current !== action) {
                return@post
            }
            action.future.complete(outcome)
            current = null
            drain()
        }
    }

    private sealed class PendingAction(
        open val future: ActionFuture<ActionOutcome>,
    )

    private data class TapAction(
        val point: PixelPoint,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class SwipeAction(
        val from: PixelPoint,
        val to: PixelPoint,
        val durationMillis: Long,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class GlobalAction(
        val action: Int,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class UnlockAction(
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class LaunchAction(
        val intent: Intent,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class TextAction(
        val text: String,
        val packageName: String?,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class DragAction(
        val command: DragCommand,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class NodeAction(
        val operation: NodeOperation,
        val selector: UiNodeCondition,
        val packageName: String?,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

    private data class FocusAction(
        val direction: FocusDirection,
        val packageName: String?,
        override val future: ActionFuture<ActionOutcome>,
    ) : PendingAction(future)

}
