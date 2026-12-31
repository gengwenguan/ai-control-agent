package site.gwghome.aicontrol.capture

/** Capture thread only. Charge actual AVC bytes, never discard an encoded reference frame. */
internal class RelayCaptureBudget {
    private var target = VideoStream.NOMINAL_BITRATE
    private var at = 0L
    private var balance = 0L // millibits: bps * elapsed milliseconds
    private var lastSubmitted = Long.MIN_VALUE

    fun admit(bps: Int, nowMs: Long): Boolean {
        if (target != bps) {
            target = bps
            at = nowMs
            balance = 0
            lastSubmitted = Long.MIN_VALUE
        }
        if (target >= VideoStream.RELAY_NOMINAL_BITRATE) return true
        refill(nowMs)
        // Mild congestion keeps at least ~15 fps (66 ms); severe congestion falls back to ~10 fps (100 ms).
        val minGapMs = if (target >= 360_000) 66L else 100L
        if (balance < 0 && lastSubmitted != Long.MIN_VALUE && nowMs - lastSubmitted < minGapMs) return false
        lastSubmitted = nowMs
        return true
    }

    fun encoded(bytes: Int, nowMs: Long) {
        if (target >= VideoStream.RELAY_NOMINAL_BITRATE) return
        refill(nowMs)
        balance = (balance - bytes.toLong() * 8_000).coerceAtLeast(-target.toLong() * 120)
    }

    private fun refill(nowMs: Long) {
        val elapsed = (nowMs - at).coerceIn(0L, 120L)
        at = nowMs
        balance = (balance + target * elapsed).coerceAtMost(target.toLong() * 100)
    }
}
