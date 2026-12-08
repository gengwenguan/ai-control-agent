package site.gwghome.aicontrol.capture

data class ScreenFrame(
    val id: Long,
    val screenEpoch: Long,
    val capturedAtMillis: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val rotation: Int,
    val densityDpi: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val jpegQuality: Int,
    val jpeg: ByteArray,
    val sampledAtMonotonicUs: Long? = null,
)

data class CaptureConfig(
    val jpegQuality: Int,
    val frameIntervalMs: Int = 200,
)

data class FrameReference(
    val screenEpoch: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
)

data class CaptureStatus(
    val projectionActive: Boolean,
    val captureSource: String?,
    val screenEpoch: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val rotation: Int,
    val densityDpi: Int,
    val config: CaptureConfig,
    val latestFrame: ScreenFrame?,
    val frameAgeMs: Long?,
    val lastSuccessAtMillis: Long?,
    val lastError: String?,
    val lastErrorAtMillis: Long?,
)

class FrameStore(private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lock = Any()
    private val frames = LinkedHashMap<Long, ScreenFrame>()
    private val references = LinkedHashMap<Long, FrameReference>()
    private var nextFrameId = 1L
    private var nextEpoch = 1L
    private var projectionActive = false
    private var captureSource: String? = null
    private var screenEpoch = 0L
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var rotation = 0
    private var densityDpi = 0
    private var jpegQuality = DEFAULT_JPEG_QUALITY
    private var frameIntervalMs = DEFAULT_FRAME_INTERVAL_MS
    private var lastPublishedAt: Long? = null
    private var lastSuccessAtMillis: Long? = null
    private var lastError: String? = null
    private var lastErrorAtMillis: Long? = null

    fun beginProjection(
        width: Int,
        height: Int,
        rotation: Int,
        densityDpi: Int,
        source: String = "media_projection",
    ): Long =
        synchronized(lock) {
            projectionActive = true
            captureSource = source
            updateDisplayLocked(width, height, rotation, densityDpi)
        }

    fun updateDisplay(width: Int, height: Int, rotation: Int, densityDpi: Int): Long =
        synchronized(lock) {
            updateDisplayLocked(width, height, rotation, densityDpi)
        }

    fun endProjection(epoch: Long) {
        synchronized(lock) {
            if (screenEpoch == epoch) {
                projectionActive = false
                captureSource = null
                frames.clear()
                references.clear()
            }
        }
    }

    fun captureFailed(epoch: Long, error: String) {
        synchronized(lock) {
            if (screenEpoch != epoch) return
            endProjection(epoch)
            lastError = error
            lastErrorAtMillis = System.currentTimeMillis()
        }
    }

    fun recordCaptureError(error: String) {
        synchronized(lock) {
            lastError = error
            lastErrorAtMillis = System.currentTimeMillis()
        }
    }

    fun publishFrame(
        epoch: Long,
        capturedAtMillis: Long,
        sourceWidth: Int,
        sourceHeight: Int,
        rotation: Int,
        densityDpi: Int,
        imageWidth: Int,
        imageHeight: Int,
        jpegQuality: Int,
        jpeg: ByteArray,
        sampledAtMonotonicUs: Long? = null,
    ): ScreenFrame? = synchronized(lock) {
        if (!projectionActive || screenEpoch != epoch) {
            return@synchronized null
        }

        val frame = ScreenFrame(
            id = nextFrameId++,
            screenEpoch = epoch,
            capturedAtMillis = capturedAtMillis,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            rotation = rotation,
            densityDpi = densityDpi,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            jpegQuality = jpegQuality,
            jpeg = jpeg,
            sampledAtMonotonicUs = sampledAtMonotonicUs,
        )
        frames[frame.id] = frame
        lastPublishedAt = monotonicMillis()
        lastSuccessAtMillis = capturedAtMillis
        lastError = null
        lastErrorAtMillis = null
        references[frame.id] = FrameReference(screenEpoch, sourceWidth, sourceHeight)
        while (frames.size > MAX_RETAINED_FRAMES) {
            frames.remove(frames.entries.first().key)
        }
        while (references.size > MAX_RETAINED_REFERENCES) {
            references.remove(references.entries.first().key)
        }
        frame
    }

    fun latest(): ScreenFrame? = synchronized(lock) {
        frames.entries.lastOrNull()?.value
    }

    fun find(frameId: Long): ScreenFrame? = synchronized(lock) {
        frames[frameId]
    }

    fun findReference(frameId: Long): FrameReference? = synchronized(lock) {
        references[frameId]
    }

    fun currentReference(epoch: Long): FrameReference? = synchronized(lock) {
        if (!projectionActive || screenEpoch != epoch) null
        else FrameReference(screenEpoch, sourceWidth, sourceHeight)
    }

    fun captureConfig(): CaptureConfig = synchronized(lock) {
        captureConfigLocked()
    }

    fun updateCaptureConfig(
        jpegQuality: Int? = null,
        frameIntervalMs: Int? = null,
    ): CaptureConfig = synchronized(lock) {
        require(jpegQuality == null || jpegQuality in MIN_JPEG_QUALITY..MAX_JPEG_QUALITY) {
            "jpegQuality must be between $MIN_JPEG_QUALITY and $MAX_JPEG_QUALITY"
        }
        require(frameIntervalMs == null || frameIntervalMs in FRAME_INTERVAL_OPTIONS_MS) {
            "frameIntervalMs must be one of $FRAME_INTERVAL_OPTIONS_MS"
        }
        jpegQuality?.let { this.jpegQuality = it }
        frameIntervalMs?.let { this.frameIntervalMs = it }
        captureConfigLocked()
    }

    fun status(): CaptureStatus = synchronized(lock) {
        CaptureStatus(
            projectionActive = projectionActive,
            captureSource = captureSource,
            screenEpoch = screenEpoch,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            rotation = rotation,
            densityDpi = densityDpi,
            config = captureConfigLocked(),
            latestFrame = frames.entries.lastOrNull()?.value,
            frameAgeMs = if (frames.isEmpty()) null else lastPublishedAt?.let {
                (monotonicMillis() - it).coerceAtLeast(0)
            },
            lastSuccessAtMillis = lastSuccessAtMillis,
            lastError = lastError,
            lastErrorAtMillis = lastErrorAtMillis,
        )
    }

    private fun captureConfigLocked(): CaptureConfig =
        CaptureConfig(jpegQuality, frameIntervalMs)

    private fun updateDisplayLocked(
        width: Int,
        height: Int,
        rotation: Int,
        densityDpi: Int,
    ): Long {
        screenEpoch = nextEpoch++
        sourceWidth = width
        sourceHeight = height
        this.rotation = rotation
        this.densityDpi = densityDpi
        frames.clear()
        references.clear()
        return screenEpoch
    }

    companion object {
        val FRAME_INTERVAL_OPTIONS_MS = listOf(200, 300, 500, 800, 1000, 1500, 2000)
        private const val MAX_RETAINED_FRAMES = 6
        private const val MAX_RETAINED_REFERENCES = 128
        private const val DEFAULT_FRAME_INTERVAL_MS = 200
        private const val DEFAULT_JPEG_QUALITY = 60
        private const val MIN_JPEG_QUALITY = 20
        private const val MAX_JPEG_QUALITY = 90
    }
}
