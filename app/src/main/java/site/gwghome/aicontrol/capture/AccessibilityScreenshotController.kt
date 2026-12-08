package site.gwghome.aicontrol.capture

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import site.gwghome.aicontrol.control.AccessibilityBridge
import site.gwghome.aicontrol.control.AccessibilityScreenshotApi30
import site.gwghome.aicontrol.control.AccessibilityScreenshotException
import site.gwghome.aicontrol.control.AccessibilityScreenshotImage
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

class AccessibilityScreenshotController(
    context: Context,
    private val frameStore: FrameStore,
) : CaptureDemand, Closeable {
    private val appContext = context.applicationContext
    private val thread = HandlerThread("accessibility-screen-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { command -> handler.post(command) }
    private val closed = AtomicBoolean(false)
    private val lock = Object()
    private var generation = 0L
    private var inFlight = false
    private var ownEpoch = 0L

    override val isAvailable: Boolean
        get() = !closed.get() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            AccessibilityBridge.isScreenshotAvailable

    override val source: String
        get() = "accessibility"

    override fun schedule(): CaptureSchedule {
        if (!isAvailable) suspendForProjection()
        return CaptureSchedule(
            mode = if (isAvailable) "on_demand" else "unavailable",
            frameIntervalMs = 0,
        )
    }

    override fun activate() = Unit

    override fun requestFrame(): ScreenFrame? {
        if (!isAvailable) {
            suspendForProjection()
            return null
        }
        val status = frameStore.status()
        if (status.captureSource == source &&
            status.latestFrame != null &&
            (status.frameAgeMs ?: Long.MAX_VALUE) < frameStore.captureConfig().frameIntervalMs
        ) {
            return status.latestFrame
        }

        val beforeId = status.latestFrame?.id ?: -1L
        var shouldLaunch = false
        val requestGeneration = synchronized(lock) {
            if (closed.get()) return null
            if (!inFlight) {
                inFlight = true
                shouldLaunch = true
            }
            generation
        }
        if (shouldLaunch) launchCapture(requestGeneration, allowIntervalRetry = true)

        var timedOut = false
        val frame = synchronized(lock) {
            val deadline = SystemClock.elapsedRealtime() + REQUEST_TIMEOUT_MILLIS
            try {
                while (!closed.get() &&
                    inFlight &&
                    (frameStore.latest()?.id ?: -1L) == beforeId
                ) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0) {
                        timedOut = true
                        generation++
                        inFlight = false
                        lock.notifyAll()
                        break
                    }
                    lock.wait(remaining)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@synchronized null
            }
            frameStore.latest()?.takeIf {
                !closed.get() &&
                    it.id != beforeId &&
                    frameStore.status().captureSource == source
            }
        }
        if (timedOut) frameStore.recordCaptureError("accessibility_screenshot_timeout")
        return frame
    }

    fun suspendForProjection() {
        val epoch = synchronized(lock) {
            generation++
            inFlight = false
            lock.notifyAll()
            ownEpoch.also { ownEpoch = 0L }
        }
        if (epoch != 0L) frameStore.endProjection(epoch)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        suspendForProjection()
        thread.quitSafely()
    }

    private fun launchCapture(requestGeneration: Long, allowIntervalRetry: Boolean) {
        handler.post {
            if (!isCurrent(requestGeneration)) {
                completeRequest(requestGeneration)
                return@post
            }
            val service = AccessibilityBridge.screenshotService()
            if (service == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                failRequest(requestGeneration, "accessibility_screenshot_unavailable")
                return@post
            }
            runCatching {
                val sampledAtMonotonicUs = System.nanoTime() / 1_000
                AccessibilityScreenshotApi30.capture(
                    service = service,
                    jpegQuality = frameStore.captureConfig().jpegQuality,
                    executor = executor,
                ) { result ->
                    result.fold(
                        onSuccess = { publish(requestGeneration, it, sampledAtMonotonicUs) },
                        onFailure = {
                            if (allowIntervalRetry &&
                                it is AccessibilityScreenshotException &&
                                it.errorCode == ERROR_INTERVAL_TOO_SHORT &&
                                isCurrent(requestGeneration)
                            ) {
                                handler.postDelayed(
                                    {
                                        launchCapture(
                                            requestGeneration,
                                            allowIntervalRetry = false,
                                        )
                                    },
                                    INTERVAL_RETRY_MILLIS,
                                )
                            } else {
                                failRequest(
                                    requestGeneration,
                                    it.message ?: it.javaClass.simpleName,
                                )
                            }
                        },
                    )
                }
            }.onFailure {
                failRequest(requestGeneration, it.message ?: it.javaClass.simpleName)
            }
        }
    }

    private fun publish(
        requestGeneration: Long,
        image: AccessibilityScreenshotImage,
        sampledAtMonotonicUs: Long,
    ) {
        if (!isCurrent(requestGeneration)) {
            completeRequest(requestGeneration)
            return
        }
        val info = readDisplayInfo(image)
        val epoch = synchronized(lock) {
            if (!isCurrent(requestGeneration)) return@synchronized 0L
            val status = frameStore.status()
            ownEpoch = if (ownEpoch != 0L &&
                status.projectionActive &&
                status.screenEpoch == ownEpoch &&
                status.captureSource == source
            ) {
                if (status.sourceWidth != info.width ||
                    status.sourceHeight != info.height ||
                    status.rotation != info.rotation ||
                    status.densityDpi != info.densityDpi
                ) {
                    frameStore.updateDisplay(
                        info.width,
                        info.height,
                        info.rotation,
                        info.densityDpi,
                    )
                } else {
                    ownEpoch
                }
            } else {
                frameStore.beginProjection(
                    info.width,
                    info.height,
                    info.rotation,
                    info.densityDpi,
                    source = source,
                )
            }
            ownEpoch
        }
        if (epoch != 0L) {
            frameStore.publishFrame(
                epoch = epoch,
                capturedAtMillis = System.currentTimeMillis(),
                sourceWidth = info.width,
                sourceHeight = info.height,
                rotation = info.rotation,
                densityDpi = info.densityDpi,
                imageWidth = image.imageWidth,
                imageHeight = image.imageHeight,
                jpegQuality = frameStore.captureConfig().jpegQuality,
                jpeg = image.jpeg,
                sampledAtMonotonicUs = image.sampledAtMonotonicUs ?: sampledAtMonotonicUs,
            )
        }
        completeRequest(requestGeneration)
    }

    private fun failRequest(requestGeneration: Long, error: String) {
        if (isCurrent(requestGeneration)) frameStore.recordCaptureError(error)
        completeRequest(requestGeneration)
    }

    private fun completeRequest(requestGeneration: Long) {
        synchronized(lock) {
            if (generation == requestGeneration) {
                inFlight = false
                lock.notifyAll()
            }
        }
    }

    private fun isCurrent(requestGeneration: Long): Boolean =
        !closed.get() && synchronized(lock) { generation == requestGeneration }

    @Suppress("DEPRECATION")
    private fun readDisplayInfo(image: AccessibilityScreenshotImage): DisplayInfo {
        val manager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        manager.defaultDisplay.getRealMetrics(metrics)
        return DisplayInfo(
            width = image.sourceWidth,
            height = image.sourceHeight,
            rotation = manager.defaultDisplay.rotation,
            densityDpi = metrics.densityDpi,
        )
    }

    private data class DisplayInfo(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val densityDpi: Int,
    )

    private companion object {
        const val REQUEST_TIMEOUT_MILLIS = 3_000L
        const val INTERVAL_RETRY_MILLIS = 350L
        const val ERROR_INTERVAL_TOO_SHORT = 3
    }
}
