package site.gwghome.aicontrol.capture

/** One capture thread that sleeps until latest-frame endpoints request a fresh frame. */
class ShellCaptureScheduler(
    private val store: FrameStore,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) : CaptureDemand {
    override val source: String
        get() = "adb_shell"
    private val lock = Object()
    private var requested = false
    private var requiredFrameId: Long? = null
    private var attempts = 0L
    private var closed = false

    override fun schedule(): CaptureSchedule = CaptureSchedule("on_demand", 0)

    override fun activate() = Unit

    /** Latest-image endpoints coalesce and wait for one fresh frame. */
    override fun requestFrame(): ScreenFrame? = synchronized(lock) {
        if (closed) return@synchronized null
        val now = monotonicMillis()
        val status = store.status()
        if (requiredFrameId == null &&
            status.latestFrame != null &&
            status.frameAgeMs != null &&
            status.frameAgeMs <= store.captureConfig().frameIntervalMs
        ) return@synchronized status.latestFrame

        val before = requiredFrameId ?: (status.latestFrame?.id ?: -1L).also {
            requiredFrameId = it
            requested = true
            lock.notifyAll()
        }
        val beforeAttempt = attempts
        val deadline = now + REQUEST_TIMEOUT_MS
        try {
            while (!closed && attempts == beforeAttempt && (store.latest()?.id ?: -1L) == before) {
                val remaining = deadline - monotonicMillis()
                if (remaining <= 0) {
                    requiredFrameId = null
                    requested = false
                    lock.notifyAll()
                    break
                }
                lock.wait(remaining)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return@synchronized null
        }
        store.latest()?.takeIf { !closed && it.id != before }
    }

    /** Wait releases the monitor; only a latest-frame request wakes the capture thread. */
    @Throws(InterruptedException::class)
    fun awaitNextCapture(): Boolean = synchronized(lock) {
        while (!closed && !requested) {
            lock.wait()
        }
        if (closed) return@synchronized false
        requested = false
        true
    }

    fun captureFinished() {
        synchronized(lock) {
            attempts++
            requiredFrameId = null
            lock.notifyAll()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
    }

    companion object {
        const val REQUEST_TIMEOUT_MS = 3_000L
    }
}
