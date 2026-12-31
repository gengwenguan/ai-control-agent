package site.gwghome.aicontrol.capture

/**
 * Capture-thread frame pacer for event-driven video encoding with static-screen throttling.
 * Active frames encode immediately (up to ~30 fps). Once the screen stays unchanged longer
 * than [IDLE_HOLD_MS], rendering drops to [IDLE_INTERVAL_MS] (2 fps) as a keepalive.
 */
internal class VideoFramePacer {
    private var lastActivityAtMs = 0L
    private var lastRenderedAtMs = 0L
    private var keyFrameRequested = false

    fun reset() {
        lastActivityAtMs = 0L
        lastRenderedAtMs = 0L
        keyFrameRequested = false
    }

    fun onNewTexture(nowMs: Long) {
        lastActivityAtMs = nowMs
    }

    fun onKeyFrameRequested(nowMs: Long) {
        keyFrameRequested = true
        lastActivityAtMs = nowMs
    }

    fun shouldRender(nowMs: Long, hasNewTexture: Boolean): Boolean {
        if (hasNewTexture || keyFrameRequested || lastRenderedAtMs == 0L) return true
        if (nowMs - lastActivityAtMs < IDLE_HOLD_MS) return true
        return nowMs - lastRenderedAtMs >= IDLE_INTERVAL_MS
    }

    fun recordRendered(nowMs: Long) {
        lastRenderedAtMs = nowMs
        keyFrameRequested = false
    }

    fun nextDelayMs(nowMs: Long, maxDelayMs: Long = IDLE_INTERVAL_MS): Long {
        val base = if (lastRenderedAtMs == 0L || nowMs - lastActivityAtMs < IDLE_HOLD_MS) {
            ACTIVE_INTERVAL_MS
        } else {
            (IDLE_INTERVAL_MS - (nowMs - lastRenderedAtMs)).coerceIn(ACTIVE_INTERVAL_MS, IDLE_INTERVAL_MS)
        }
        return base.coerceAtMost(maxDelayMs.coerceAtLeast(ACTIVE_INTERVAL_MS))
    }

    companion object {
        const val ACTIVE_INTERVAL_MS = 33L
        const val IDLE_HOLD_MS = 150L
        const val IDLE_INTERVAL_MS = 500L
    }
}
