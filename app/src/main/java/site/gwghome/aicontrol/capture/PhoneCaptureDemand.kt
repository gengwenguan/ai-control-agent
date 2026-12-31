package site.gwghome.aicontrol.capture

/** MediaProjection is pull-driven: attach output only while a fresh frame is requested. */
class PhoneCaptureDemand(
    private val store: FrameStore,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onActivity: () -> Unit,
) : CaptureDemand {
    private val lock = Object()
    private var requiredFrameId: Long? = null
    private var waiters = 0
    private var closed = false

    override val isAvailable: Boolean
        get() = synchronized(lock) { !closed }

    override val source: String
        get() = "media_projection"

    override fun schedule(): CaptureSchedule = synchronized(lock) {
        if (!closed && requiredFrameId != null) {
            CaptureSchedule("active", store.captureConfig().frameIntervalMs)
        } else {
            CaptureSchedule("on_demand", 0)
        }
    }

    override fun activate() = Unit

    override fun requestFrame(): ScreenFrame? {
        var shouldActivate = false
        val before = synchronized(lock) {
            if (closed) return null
            val status = store.status()
            if (requiredFrameId == null &&
                status.latestFrame != null &&
                status.frameAgeMs != null &&
                status.frameAgeMs <= store.captureConfig().frameIntervalMs
            ) {
                return status.latestFrame
            }
            val previous = requiredFrameId ?: (status.latestFrame?.id ?: -1L).also {
                requiredFrameId = it
                shouldActivate = true
            }
            waiters++
            previous
        }
        if (shouldActivate) onActivity()
        var shouldDeactivate = false
        val frame = synchronized(lock) {
            val deadline = monotonicMillis() + REQUEST_TIMEOUT_MS
            try {
                while (!closed && (store.latest()?.id ?: -1L) == before) {
                    val remaining = deadline - monotonicMillis()
                    if (remaining <= 0) {
                        shouldDeactivate = true
                        requiredFrameId = null
                        lock.notifyAll()
                        break
                    }
                    lock.wait(remaining)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                if (waiters <= 1 && requiredFrameId != null) {
                    requiredFrameId = null
                    shouldDeactivate = true
                    lock.notifyAll()
                }
                return@synchronized null
            } finally {
                waiters = (waiters - 1).coerceAtLeast(0)
            }
            store.latest()?.takeIf { !closed && it.id != before }
        }
        if (shouldDeactivate) onActivity()
        return frame
    }

    fun framePublished() {
        synchronized(lock) {
            requiredFrameId = null
            lock.notifyAll()
        }
        onActivity()
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
        onActivity()
    }

    companion object {
        const val REQUEST_TIMEOUT_MS = 3_000L
    }
}
