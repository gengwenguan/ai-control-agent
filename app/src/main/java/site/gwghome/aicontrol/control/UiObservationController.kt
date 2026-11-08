package site.gwghome.aicontrol.control

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID

internal class UiObservationController(
    private val handler: Handler,
    private val serviceProvider: () -> UiAccess?,
) {
    // Only accessed on the main thread. Waits never enter the device action queue.
    private val waiters = mutableListOf<PendingWait>()
    private val checkTask = Runnable { checkWaiters() }
    private var scheduledAt: Long? = null

    fun observe(): ActionFuture<UiSnapshot> {
        val future = ActionFuture<UiSnapshot>()
        handler.post {
            if (future.isDone) return@post
            try {
                future.complete(capture(requireService()))
            } catch (error: UiReadException) {
                future.completeExceptionally(error)
            }
        }
        return future
    }

    fun waitFor(condition: UiWaitCondition, timeoutMs: Long): ActionFuture<UiWaitResult> {
        val future = ActionFuture<UiWaitResult>()
        val startedAt = SystemClock.elapsedRealtime()
        handler.post {
            waiters.removeAll { it.future.isDone }
            if (future.isDone) return@post
            if (waiters.size >= MAX_WAITERS) {
                future.completeExceptionally(UiReadException("ui_wait_busy", "同时等待的请求过多"))
                return@post
            }
            waiters.add(PendingWait(condition, startedAt, startedAt + timeoutMs, future))
            scheduleCheck(0)
        }
        future.onComplete {
            handler.post {
                waiters.removeAll { it.future.isDone }
                if (waiters.isEmpty()) {
                    handler.removeCallbacks(checkTask)
                    scheduledAt = null
                }
            }
        }
        return future
    }

    fun onUiChanged() {
        handler.post {
            if (waiters.isNotEmpty()) scheduleCheck(EVENT_COALESCE_MS)
        }
    }

    fun onServiceChanged() {
        handler.post {
            if (waiters.isNotEmpty()) scheduleCheck(0)
        }
    }

    private fun scheduleCheck(delayMs: Long) {
        val at = SystemClock.uptimeMillis() + delayMs
        if (scheduledAt?.let { it <= at } == true) return
        handler.removeCallbacks(checkTask)
        scheduledAt = at
        handler.postAtTime(checkTask, at)
    }

    private fun checkWaiters() {
        scheduledAt = null
        waiters.removeAll { it.future.isDone }
        if (waiters.isEmpty()) return
        val ui = try {
            capture(requireService())
        } catch (error: UiReadException) {
            if (error.code != "window_unavailable") {
                val pending = waiters.toList()
                waiters.clear()
                pending.forEach { it.future.completeExceptionally(error) }
                return
            }
            // During activity transitions there may briefly be no readable root.
            null
        }
        val now = SystemClock.elapsedRealtime()
        val iterator = waiters.iterator()
        while (iterator.hasNext()) {
            val wait = iterator.next()
            if (ui != null) wait.lastUi = ui
            val matched = ui != null && wait.condition.matches(ui)
            if (matched || now >= wait.deadline) {
                iterator.remove()
                wait.future.complete(UiWaitResult(matched, now - wait.startedAt, wait.lastUi))
            }
        }
        if (waiters.isNotEmpty()) {
            val remaining = (waiters.minOf { it.deadline } - now).coerceAtLeast(0)
            scheduleCheck(minOf(FALLBACK_INTERVAL_MS, remaining))
        }
    }

    private fun requireService(): UiAccess {
        val service = serviceProvider() ?: throw UiReadException(
            "accessibility_unavailable", "无障碍服务未连接",
        )
        return service
    }

    private fun capture(service: UiAccess): UiSnapshot {
        try {
            val window = UiWindowReader.read(service)
            val root = window.root
            try {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                (service.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
                val nodes = mutableListOf<UiNode>()
                var visited = 0
                var truncated = false

                fun visit(node: AccessibilityNodeInfo, id: String, parentId: String?, depth: Int) {
                    if (visited >= MAX_VISITED || nodes.size >= MAX_NODES || depth > MAX_DEPTH) {
                        truncated = true
                        return
                    }
                    visited++
                    // Refreshing only the root leaves cached child geometry and
                    // focus state stale on some devices after page animations.
                    if (depth > 0 && !node.refresh()) {
                        truncated = true
                        return
                    }
                    val password = node.isPassword
                    val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString() else null
                    val text = when {
                        password -> null
                        node.isEditable && (showingHint || node.text == null) -> ""
                        else -> node.text?.toString()
                    }
                    val description = if (password) null else node.contentDescription?.toString()
                    val retain = parentId == null || (node.isVisibleToUser &&
                        (text != null || description != null || hint != null ||
                            node.viewIdResourceName != null || node.isClickable || node.isEditable ||
                            node.isScrollable || node.isLongClickable || node.isCheckable ||
                            node.isFocused || node.isFocusable))
                    if (retain) {
                        val bounds = Rect()
                        node.getBoundsInScreen(bounds)
                        nodes.add(
                            UiNode(
                                id, parentId, text, description, hint,
                                node.viewIdResourceName, node.className?.toString(),
                                UiBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                                node.isClickable, node.isEditable, node.isEnabled, node.isFocused,
                                node.isScrollable, node.isLongClickable, node.isCheckable,
                                node.isChecked, node.isSelected, password, node.isFocusable,
                            ),
                        )
                    }
                    for (index in 0 until node.childCount) {
                        if (visited >= MAX_VISITED || nodes.size >= MAX_NODES || depth >= MAX_DEPTH) {
                            truncated = true
                            break
                        }
                        val child = node.getChild(index)
                        if (child == null) {
                            truncated = true
                            continue
                        }
                        try {
                            visit(child, "$id.$index", if (retain) id else parentId, depth + 1)
                        } finally {
                            recycle(child)
                        }
                    }
                }

                visit(root, "0", null, 0)
                return UiSnapshot(
                    UUID.randomUUID().toString(), System.currentTimeMillis(), root.windowId,
                    window.type, root.packageName?.toString(), metrics.widthPixels, metrics.heightPixels,
                    nodes, truncated,
                )
            } finally {
                recycle(root)
            }
        } catch (error: UiReadException) {
            throw error
        } catch (_: RuntimeException) {
            throw UiReadException("window_unavailable", "无法读取当前窗口，请稍后重试")
        }
    }

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) = node.recycle()

    private data class PendingWait(
        val condition: UiWaitCondition,
        val startedAt: Long,
        val deadline: Long,
        val future: ActionFuture<UiWaitResult>,
        var lastUi: UiSnapshot? = null,
    )

    private companion object {
        const val MAX_NODES = 500
        const val MAX_VISITED = 2_000
        const val MAX_DEPTH = 50
        const val MAX_WAITERS = 16
        const val EVENT_COALESCE_MS = 50L
        const val FALLBACK_INTERVAL_MS = 200L
    }
}
