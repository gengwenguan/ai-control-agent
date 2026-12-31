package site.gwghome.aicontrol.capture

/**
 * Capture-thread frame pacer for event-driven video encoding with static-screen throttling.
 * Active frames are capped at ~30 fps ([ACTIVE_INTERVAL_MS]) so high-refresh displays cannot
 * overwhelm MediaCodec or bounded downstream queues. Once the screen stays unchanged longer
 * than [IDLE_HOLD_MS], rendering drops to [IDLE_INTERVAL_MS] (2 fps) as a keepalive.
 */
internal class VideoFramePacer {
    private var lastActivityAtMs = 0L
    private var lastRenderedAtMs = 0L
    private var keyFrameRequested = false
    private var hasPendingFrame = false

    fun reset() {
        lastActivityAtMs = 0L
        lastRenderedAtMs = 0L
        keyFrameRequested = false
        hasPendingFrame = false
    }

    fun onNewTexture(nowMs: Long) {
        lastActivityAtMs = nowMs
        hasPendingFrame = true
    }

    fun onKeyFrameRequested(nowMs: Long) {
        keyFrameRequested = true
        lastActivityAtMs = nowMs
    }

    fun nextActiveRenderAtMs(nowMs: Long): Long {
        if (keyFrameRequested || lastRenderedAtMs == 0L) return nowMs
        return (lastRenderedAtMs + ACTIVE_INTERVAL_MS).coerceAtLeast(nowMs)
    }

    fun shouldRender(nowMs: Long, hasNewTexture: Boolean = false): Boolean {
        if (hasNewTexture) hasPendingFrame = true
        if (keyFrameRequested || lastRenderedAtMs == 0L) return true
        val sinceRender = nowMs - lastRenderedAtMs
        if (hasPendingFrame) return sinceRender >= ACTIVE_INTERVAL_MS
        if (nowMs - lastActivityAtMs < IDLE_HOLD_MS) return sinceRender >= ACTIVE_INTERVAL_MS
        return sinceRender >= IDLE_INTERVAL_MS
    }

    fun recordRendered(nowMs: Long) {
        lastRenderedAtMs = nowMs
        keyFrameRequested = false
        hasPendingFrame = false
    }

    fun nextDelayMs(nowMs: Long, maxDelayMs: Long = IDLE_INTERVAL_MS): Long {
        if (hasPendingFrame && lastRenderedAtMs != 0L && nowMs - lastRenderedAtMs < ACTIVE_INTERVAL_MS) {
            return (lastRenderedAtMs + ACTIVE_INTERVAL_MS - nowMs)
                .coerceAtLeast(1L)
                .coerceAtMost(maxDelayMs.coerceAtLeast(1L))
        }
        val base = if (hasPendingFrame || lastRenderedAtMs == 0L || nowMs - lastActivityAtMs < IDLE_HOLD_MS) {
            ACTIVE_INTERVAL_MS
        } else {
            (IDLE_INTERVAL_MS - (nowMs - lastRenderedAtMs)).coerceIn(ACTIVE_INTERVAL_MS, IDLE_INTERVAL_MS)
        }
        return base.coerceAtMost(maxDelayMs.coerceAtLeast(ACTIVE_INTERVAL_MS))
    }

    companion object {
        const val ACTIVE_INTERVAL_MS = 33L
        const val IDLE_HOLD_MS = 60L
        const val IDLE_INTERVAL_MS = 500L
    }
}
