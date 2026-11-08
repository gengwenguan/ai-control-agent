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
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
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
    private val released = AtomicBoolean(false)
    val demand = PhoneCaptureDemand(frameStore, onActivity = { handler.post(::updateCaptureActivity) })
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (released.compareAndSet(false, true)) {
                demand.close()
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
    private var pendingImage: Image? = null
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
                    encodeFrame(image, currentInfo)
                }
            }
        } finally {
            image.close()
        }
    }

    init {
        mediaProjection.registerCallback(projectionCallback, handler)
        handler.post(::startCapture)
    }

    fun close() {
        if (!released.compareAndSet(false, true)) {
            return
        }
        demand.close()
        handler.post {
            releaseResources(stopProjection = true)
            thread.quitSafely()
        }
    }

    private fun startCapture() {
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
        updateCaptureActivity()
    }

    private fun updateCaptureActivity() {
        if (released.get()) return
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
                lastEncodedAt = 0L
                if (info != displayInfo) reconfigure(info)
                else {
                    // Discard any pre-pause buffer before attaching the output.
                    imageReader?.acquireLatestImage()?.close()
                    virtualDisplay?.surface = imageReader?.surface
                }
                outputPaused = false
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

        if (released.get() || reader !== imageReader || demand.schedule().mode == "on_demand") {
            image.close()
            return
        }
        // Keep the newest image until it is due, including the final frame of an animation.
        pendingImage?.close()
        pendingImage = image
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
        virtualDisplay?.resize(info.width, info.height, info.densityDpi)
        virtualDisplay?.surface = newReader.surface
        imageReader = newReader
        displayInfo = info
        screenEpoch = frameStore.updateDisplay(
            info.width,
            info.height,
            info.rotation,
            info.densityDpi,
        )
        lastEncodedAt = 0L
        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()
    }

    private fun encodeFrame(image: Image, info: DisplayInfo) {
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
        pendingImage?.close()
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
    }
}
