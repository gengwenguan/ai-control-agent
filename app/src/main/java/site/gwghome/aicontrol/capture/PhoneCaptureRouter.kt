package site.gwghome.aicontrol.capture

class PhoneCaptureRouter(
    private val frameStore: FrameStore,
    private val projectionDemand: () -> CaptureDemand?,
    private val accessibilityDemand: CaptureDemand,
) : CaptureDemand {
    override val isAvailable: Boolean
        get() = projectionDemand()?.isAvailable == true || accessibilityDemand.isAvailable

    override val source: String
        get() = projectionDemand()
            ?.takeIf { it.isAvailable }
            ?.source
            ?: accessibilityDemand.takeIf { it.isAvailable }?.source
            ?: "none"

    override fun schedule(): CaptureSchedule =
        projectionDemand()
            ?.takeIf { it.isAvailable }
            ?.schedule()
            ?: accessibilityDemand.schedule()

    override fun activate() = Unit

    override fun requestFrame(): ScreenFrame? {
        val projection = projectionDemand()?.takeIf { it.isAvailable }
        if (projection != null) {
            projection.requestFrame()?.let { return it }
            if (frameStore.status().projectionActive) return null
        }
        return accessibilityDemand.takeIf { it.isAvailable }?.requestFrame()
    }
}
