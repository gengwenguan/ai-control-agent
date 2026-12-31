package site.gwghome.aicontrol.capture

/**
 * Capture-thread frame pacer for fixed 30 fps encoding.
 * Hardware encoders keep steadier rate control and GOP timing at a constant [ACTIVE_INTERVAL_MS]
 * cadence instead of dropping to 2 fps on static screens (which can trigger MediaTek QP spikes).
 */
internal class VideoFramePacer {
    private var lastRenderedAtMs = 0L
    private var keyFrameRequested = false

    fun reset() {
        lastRenderedAtMs = 0L
        keyFrameRequested = false
    }

    fun onKeyFrameRequested(nowMs: Long) {
        keyFrameRequested = true
    }

    fun shouldRender(nowMs: Long, hasNewTexture: Boolean = false): Boolean {
        if (keyFrameRequested || lastRenderedAtMs == 0L) return true
        return nowMs - lastRenderedAtMs >= ACTIVE_INTERVAL_MS
    }

    fun recordRendered(nowMs: Long) {
        lastRenderedAtMs = nowMs
        keyFrameRequested = false
    }

    fun nextDelayMs(nowMs: Long, maxDelayMs: Long = ACTIVE_INTERVAL_MS): Long {
        if (lastRenderedAtMs != 0L && nowMs - lastRenderedAtMs < ACTIVE_INTERVAL_MS) {
            return (lastRenderedAtMs + ACTIVE_INTERVAL_MS - nowMs)
                .coerceAtLeast(1L)
                .coerceAtMost(maxDelayMs.coerceAtLeast(1L))
        }
        return ACTIVE_INTERVAL_MS.coerceAtMost(maxDelayMs.coerceAtLeast(ACTIVE_INTERVAL_MS))
    }

    companion object {
        const val ACTIVE_INTERVAL_MS = 33L
    }
}
