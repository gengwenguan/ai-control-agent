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
        if (target == VideoStream.NOMINAL_BITRATE) return true
        refill(nowMs)
        // Avoid a big IDR blocking all feedback pictures. With the normal 33 ms
        // render clock this allows a forced picture on the next tick after 100 ms.
        if (balance < 0 && lastSubmitted != Long.MIN_VALUE && nowMs - lastSubmitted < 100) return false
        lastSubmitted = nowMs
        return true
    }

    fun encoded(bytes: Int, nowMs: Long) {
        if (target == VideoStream.NOMINAL_BITRATE) return
        refill(nowMs)
        balance = (balance - bytes.toLong() * 8_000).coerceAtLeast(-target.toLong() * 120)
    }

    private fun refill(nowMs: Long) {
        val elapsed = (nowMs - at).coerceIn(0L, 120L)
        at = nowMs
        balance = (balance + target * elapsed).coerceAtMost(target.toLong() * 100)
    }
}
