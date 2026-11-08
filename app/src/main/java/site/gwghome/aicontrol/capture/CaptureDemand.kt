package site.gwghome.aicontrol.capture

data class CaptureSchedule(val mode: String, val frameIntervalMs: Int)

interface CaptureDemand {
    val isAvailable: Boolean
        get() = true
    val source: String
        get() = "unknown"
    fun schedule(): CaptureSchedule
    fun activate()
    fun requestFrame(): ScreenFrame?
}
