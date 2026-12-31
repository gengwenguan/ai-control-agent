package site.gwghome.aicontrol.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Build
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class ScreenCaptureController(
    context: Context,
    private val mediaProjection: MediaProjection,
    private val frameStore: FrameStore,
    private val onProjectionStopped: () -> Unit,
) {
    private val appContext = context.applicationContext
    private val thread = HandlerThread("phone-screen-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val released = AtomicBoolean(false)
    @Volatile private var displayDirty = true
    private var lastDisplayCheckAt = 0L
    private var scheduledRenderAtMs = Long.MAX_VALUE
    private var virtualDisplayWidth = 0
    private var virtualDisplayHeight = 0
    private var virtualDisplayDpi = 0
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) displayDirty = true
        }
    }
    val demand = PhoneCaptureDemand(frameStore, onActivity = { handler.post(::updateCaptureActivity) })
    private val videoPacer = VideoFramePacer()
    val video: VideoStream = VideoStream(
        onActivity = { handler.post(::updateCaptureActivity) },
        onKeyFrame = {
            handler.post {
                val now = SystemClock.uptimeMillis()
                videoPacer.onKeyFrameRequested(now)
                runCatching { videoEncoder?.requestKeyFrame() }
                if (!released.get() && video.active && videoEncoder != null) {
                    scheduleRenderAt(now, force = true)
                }
            }
        },
    )
    private var videoEncoder: ScreenVideoEncoder? = null
    val audio = AudioStream(onActivity = { handler.post(::updateCaptureActivity) })
    private var audioEncoder: PlaybackAudioEncoder? = null
    private var audioGeneration = 0L
    private var videoGeneration = 0L
    private var texturePending = false
    private var lastVideoJpegAt = 0L
    private val renderVideo = object : Runnable {
        override fun run() {
            scheduledRenderAtMs = Long.MAX_VALUE
            if (released.get() || !video.active) return
            val startedAt = SystemClock.uptimeMillis()
            try {
                val currentInfo = displayInfo
                val info = if (currentInfo == null || displayDirty || startedAt - lastDisplayCheckAt >= DISPLAY_RECHECK_FALLBACK_MS) {
                    displayDirty = false
                    lastDisplayCheckAt = startedAt
                    readDisplayInfo()
                } else {
                    currentInfo
                }
                if (info != displayInfo) {
                    reconfigure(info)
                    return // Reconfiguration starts the new encoder's render loop.
                }
                val encoder = videoEncoder ?: return
                val target = video.encoderBitrate
                encoder.updateBitrate(target, startedAt)
                val sampledAtNanos = System.nanoTime()
                val hasNewTexture = texturePending
                if (hasNewTexture) {
                    texturePending = false
                    encoder.acquireFrame()
                }
                if (videoPacer.shouldRender(startedAt, hasNewTexture) && encoder.admitPicture(target, startedAt)) {
                    encoder.render(sampledAtNanos)
                    videoPacer.recordRendered(startedAt)
                }
                val aiMode = demand.schedule().mode != "on_demand"
                val jpegIntervalMs = frameStore.captureConfig().frameIntervalMs
                if (aiMode && SystemClock.elapsedRealtime() - lastVideoJpegAt >= jpegIntervalMs) {
                    encoder.snapshot()?.let { bitmap ->
                        try { publishVideoJpeg(bitmap, info, sampledAtNanos / 1_000) } finally { bitmap.recycle() }
                    }
                }
                val maxDelay = if (aiMode) {
                    (lastVideoJpegAt + jpegIntervalMs - SystemClock.elapsedRealtime())
                        .coerceAtLeast(VideoFramePacer.ACTIVE_INTERVAL_MS)
                } else {
                    VideoFramePacer.IDLE_INTERVAL_MS
                }
                // Processing is part of the frame interval, not an extra delay.
                scheduleRenderAt(startedAt + videoPacer.nextDelayMs(startedAt, maxDelay), force = true)
            } catch (error: Exception) {
                stopVideo(error)
            }
        }
    }
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (released.compareAndSet(false, true)) {
                demand.close()
                video.close()
                audio.close()
                handler.post {
                    releaseResources(stopProjection = false)
                    onProjectionStopped()
                    thread.quitSafely()
                }
            }
        }
    }

    private var virtualDisplay: VirtualDisplay? = null
    private var outputPaused = false
    private var imageReader: ImageReader? = null
    private var displayInfo: DisplayInfo? = null
    private var screenEpoch = 0L
    private var lastEncodedAt = 0L
    private data class SampledImage(val image: Image, val sampledAtMonotonicUs: Long)
    private var pendingImage: SampledImage? = null
    private var paddedBitmap: Bitmap? = null
    private var outputBitmap: Bitmap? = null
    private var outputCanvas: Canvas? = null
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val jpegStream = ByteArrayOutputStream(64 * 1024)
    private val encodePendingFrame = Runnable {
        val image = pendingImage ?: return@Runnable
        pendingImage = null
        try {
            if (!released.get()) {
                val currentInfo = readDisplayInfo()
                if (currentInfo != displayInfo) {
                    reconfigure(currentInfo)
                } else {
                    lastEncodedAt = SystemClock.elapsedRealtime()
                    encodeFrame(image.image, currentInfo, image.sampledAtMonotonicUs)
                }
            }
        } catch (error: RuntimeException) {
            Log.w("ScreenCapture", "Frame encode failed", error)
            frameStore.recordCaptureError("画面采集异常：${error.message ?: error.javaClass.simpleName}")
        } catch (error: OutOfMemoryError) {
            Log.e("ScreenCapture", "Out of memory encoding frame", error)
            frameStore.recordCaptureError("画面采集内存不足")
        } finally {
            image.image.close()
        }
    }

    init {
        displayManager.registerDisplayListener(displayListener, handler)
        mediaProjection.registerCallback(projectionCallback, handler)
        handler.post(::startCapture)
    }

    private fun scheduleRenderAt(targetAtMs: Long, force: Boolean = false) {
        if (!force && targetAtMs >= scheduledRenderAtMs) return
        scheduledRenderAtMs = targetAtMs
        handler.removeCallbacks(renderVideo)
        val now = SystemClock.uptimeMillis()
        if (targetAtMs <= now) handler.post(renderVideo)
        else handler.postAtTime(renderVideo, targetAtMs)
    }

    private fun cancelScheduledRender() {
        scheduledRenderAtMs = Long.MAX_VALUE
        handler.removeCallbacks(renderVideo)
    }

    private fun ensureVirtualDisplaySize(width: Int, height: Int, dpi: Int) {
        if (virtualDisplayWidth == width && virtualDisplayHeight == height && virtualDisplayDpi == dpi) return
        virtualDisplay?.resize(width, height, dpi)
        virtualDisplayWidth = width
        virtualDisplayHeight = height
        virtualDisplayDpi = dpi
    }

    fun close() {
        if (!released.compareAndSet(false, true)) {
            return
        }
        demand.close()
        video.close()
        audio.close()
        handler.post {
            releaseResources(stopProjection = true)
            thread.quitSafely()
        }
    }

    private fun startCapture() {
        try {
            val info = readDisplayInfo()
            displayInfo = info
            screenEpoch = frameStore.beginProjection(
                info.width,
                info.height,
                info.rotation,
                info.densityDpi,
            )
            val reader = createImageReader(info)
            imageReader = reader
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "PhoneRemoteControl",
                info.width,
                info.height,
                info.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
            virtualDisplayWidth = info.width
            virtualDisplayHeight = info.height
            virtualDisplayDpi = info.densityDpi
            displayDirty = false
            lastDisplayCheckAt = SystemClock.uptimeMillis()
            updateCaptureActivity()
        } catch (error: RuntimeException) {
            Log.e("ScreenCapture", "Failed to start screen capture", error)
            frameStore.recordCaptureError("屏幕采集启动失败：${error.message ?: error.javaClass.simpleName}")
            if (released.compareAndSet(false, true)) {
                demand.close()
                video.close()
                audio.close()
                releaseResources(stopProjection = true)
                onProjectionStopped()
                thread.quitSafely()
            }
        }
    }

    private fun updateCaptureActivity() {
        if (released.get()) return
        updateAudioActivity()
        if (virtualDisplay == null) return
        if (video.active) {
            if (videoEncoder == null) {
                try {
                    val info = readDisplayInfo()
                    if (info != displayInfo) reconfigure(info)
                    startVideo(info)
                } catch (error: Exception) {
                    Log.w("ScreenCapture", "Cannot start AVC encoder", error)
                    frameStore.recordCaptureError("视频编码不可用：${error.message}")
                    video.disconnectAll()
                    updateCaptureActivity()
                }
            } else if (demand.schedule().mode != "on_demand") {
                scheduleRenderAt(SystemClock.uptimeMillis(), force = true)
            }
            return
        }
        if (videoEncoder != null) {
            virtualDisplay?.surface = null
            cancelScheduledRender()
            videoEncoder?.close()
            videoEncoder = null
            outputPaused = true
        }
        if (demand.schedule().mode == "on_demand") {
            if (!outputPaused) {
                virtualDisplay?.surface = null
                outputPaused = true
                clearPendingImage()
                recycleBitmaps()
            }
        } else {
            if (outputPaused) {
                val info = readDisplayInfo()
                displayDirty = false
                lastDisplayCheckAt = SystemClock.uptimeMillis()
                lastEncodedAt = 0L
                if (info != displayInfo) reconfigure(info)
                else ensureVirtualDisplaySize(info.width, info.height, info.densityDpi)
                // Reconfiguration while paused also leaves the output detached.
                // Discard any pre-pause buffer, then attach the current reader.
                imageReader?.acquireLatestImage()?.close()
                virtualDisplay?.surface = imageReader?.surface
                outputPaused = false
            }
        }
    }

    private fun updateAudioActivity() {
        if (Build.VERSION.SDK_INT < 29) return
        if (!audio.active) {
            audioEncoder?.close()
            audioEncoder = null
        } else if (audioEncoder == null) {
            val generation = ++audioGeneration
            audioEncoder = PlaybackAudioEncoder(mediaProjection, generation, audio::publish) { error ->
                handler.post {
                    if (!released.get() && generation == audioGeneration) {
                        Log.w("ScreenCapture", "Playback audio unavailable", error)
                        audio.fail("播放声音采集失败：${error.message}")
                        updateAudioActivity()
                    }
                }
            }
        }
    }

    private fun createImageReader(info: DisplayInfo): ImageReader {
        val reader = ImageReader.newInstance(
            info.width,
            info.height,
            PixelFormat.RGBA_8888,
            MAX_IMAGES,
        )
        reader.setOnImageAvailableListener(
            { availableReader -> handleImage(availableReader) },
            handler,
        )
        return reader
    }

    private fun handleImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return
        val sampledAtMonotonicUs = System.nanoTime() / 1_000

        if (released.get() || videoEncoder != null || reader !== imageReader || demand.schedule().mode == "on_demand") {
            image.close()
            return
        }
        // Keep the newest image until it is due, including the final frame of an animation.
        pendingImage?.image?.close()
        pendingImage = SampledImage(image, sampledAtMonotonicUs)
        val interval = frameStore.captureConfig().frameIntervalMs
        val delay = (lastEncodedAt + interval - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        handler.removeCallbacks(encodePendingFrame)
        handler.postDelayed(encodePendingFrame, delay)
    }

    private fun reconfigure(info: DisplayInfo) {
        clearPendingImage()
        recycleBitmaps()
        val oldReader = imageReader
        val newReader = createImageReader(info)
        virtualDisplay?.surface = null
        ensureVirtualDisplaySize(info.width, info.height, info.densityDpi)
        cancelScheduledRender()
        videoEncoder?.close()
        videoEncoder = null
        imageReader = newReader
        displayInfo = info
        displayDirty = false
        lastDisplayCheckAt = SystemClock.uptimeMillis()
        screenEpoch = frameStore.updateDisplay(
            info.width,
            info.height,
            info.rotation,
            info.densityDpi,
        )
        lastEncodedAt = 0L
        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()
        if (video.active) startVideo(info)
        else virtualDisplay?.surface = if (outputPaused) null else newReader.surface
    }

    private fun startVideo(info: DisplayInfo) {
        if (videoEncoder != null) return
        clearPendingImage()
        recycleBitmaps()
        val generation = ++videoGeneration
        texturePending = false
        videoPacer.reset()
        lastVideoJpegAt = 0L
        val encoder = ScreenVideoEncoder(info.width, info.height, handler,
            onFrameAvailable = {
                val now = SystemClock.uptimeMillis()
                texturePending = true
                videoPacer.onNewTexture(now)
                if (!released.get() && video.active && videoEncoder != null) {
                    scheduleRenderAt(videoPacer.nextActiveRenderAtMs(now))
                }
            },
            onAccessUnit = { timestamp, key, codec, data ->
                videoEncoder?.let {
                    video.publish(VideoFrame(generation, screenEpoch, info.width, info.height,
                        it.width, it.height, codec, timestamp, key, data))
                }
            },
            onError = ::stopVideo)
        videoEncoder = encoder
        virtualDisplay?.surface = null
        ensureVirtualDisplaySize(encoder.width, encoder.height, info.densityDpi)
        virtualDisplay?.surface = encoder.surface
        outputPaused = false
        scheduleRenderAt(SystemClock.uptimeMillis(), force = true)
    }

    private fun stopVideo(error: Exception) {
        Log.w("ScreenCapture", "Video encoding stopped", error)
        frameStore.recordCaptureError("视频编码不可用：${error.message}")
        video.disconnectAll()
        updateCaptureActivity()
    }

    private fun publishVideoJpeg(bitmap: Bitmap, info: DisplayInfo, sampledAtMonotonicUs: Long) {
        val config = frameStore.captureConfig()
        jpegStream.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, config.jpegQuality, jpegStream)
        frameStore.publishFrame(screenEpoch, System.currentTimeMillis(), info.width, info.height,
            info.rotation, info.densityDpi, bitmap.width, bitmap.height, config.jpegQuality, jpegStream.toByteArray(),
            sampledAtMonotonicUs = sampledAtMonotonicUs)
        lastVideoJpegAt = SystemClock.elapsedRealtime()
        demand.framePublished()
    }

    private fun encodeFrame(image: Image, info: DisplayInfo, sampledAtMonotonicUs: Long) {
        val capturedAtMillis = System.currentTimeMillis()
        val config = frameStore.captureConfig()
        val plane = image.planes.firstOrNull() ?: return
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride <= 0) {
            return
        }

        val paddedWidth = image.width + (rowStride - pixelStride * image.width) / pixelStride
        val padded = paddedBitmap?.takeIf {
            it.width == paddedWidth && it.height == image.height
        } ?: Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888).also {
            paddedBitmap?.recycle()
            paddedBitmap = it
        }
        plane.buffer.rewind()
        padded.copyPixelsFromBuffer(plane.buffer)

        val outputWidth = minOf(image.width, MAX_OUTPUT_WIDTH)
        val outputHeight = (
            image.height * (outputWidth.toDouble() / image.width.toDouble())
            ).roundToInt().coerceAtLeast(1)
        val output = outputBitmap?.takeIf {
            it.width == outputWidth && it.height == outputHeight
        } ?: Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888).also {
            outputCanvas = null
            outputBitmap?.recycle()
            outputBitmap = it
            outputCanvas = Canvas(it)
        }
        outputCanvas?.drawBitmap(
            padded,
            Rect(0, 0, image.width, image.height),
            Rect(0, 0, outputWidth, outputHeight),
            scalePaint,
        )
        jpegStream.reset()
        output.compress(Bitmap.CompressFormat.JPEG, config.jpegQuality, jpegStream)
        val jpeg = jpegStream.toByteArray()

        frameStore.publishFrame(
            epoch = screenEpoch,
            capturedAtMillis = capturedAtMillis,
            sourceWidth = info.width,
            sourceHeight = info.height,
            rotation = info.rotation,
            densityDpi = info.densityDpi,
            imageWidth = outputWidth,
            imageHeight = outputHeight,
            jpegQuality = config.jpegQuality,
            jpeg = jpeg,
            sampledAtMonotonicUs = sampledAtMonotonicUs,
        )
        demand.framePublished()
    }

    @Suppress("DEPRECATION")
    private fun readDisplayInfo(): DisplayInfo {
        val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return DisplayInfo(
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            rotation = windowManager.defaultDisplay.rotation,
            densityDpi = metrics.densityDpi,
        )
    }

    private fun releaseResources(stopProjection: Boolean) {
        audioEncoder?.close()
        audioEncoder = null
        cancelScheduledRender()
        displayManager.unregisterDisplayListener(displayListener)
        virtualDisplay?.surface = null
        videoEncoder?.close()
        videoEncoder = null
        clearPendingImage()
        recycleBitmaps()
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
        virtualDisplay?.release()
        virtualDisplay = null
        frameStore.endProjection(screenEpoch)
        mediaProjection.unregisterCallback(projectionCallback)
        if (stopProjection) {
            mediaProjection.stop()
        }
    }

    private fun clearPendingImage() {
        handler.removeCallbacks(encodePendingFrame)
        pendingImage?.image?.close()
        pendingImage = null
    }

    private fun recycleBitmaps() {
        outputCanvas = null
        outputBitmap?.recycle()
        outputBitmap = null
        paddedBitmap?.recycle()
        paddedBitmap = null
    }

    private data class DisplayInfo(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val densityDpi: Int,
    )

    private companion object {
        const val MAX_IMAGES = 3
        const val MAX_OUTPUT_WIDTH = 720
        const val DISPLAY_RECHECK_FALLBACK_MS = 2_000L
    }
}
