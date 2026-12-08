package site.gwghome.aicontrol.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.Display
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.math.roundToInt

data class AccessibilityScreenshotImage(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val jpeg: ByteArray,
    val sampledAtMonotonicUs: Long? = null,
)

class AccessibilityScreenshotException(val errorCode: Int) :
    IllegalStateException("accessibility_screenshot_error_$errorCode")

@TargetApi(30)
object AccessibilityScreenshotApi30 {
    fun isAvailable(service: ControlAccessibilityService): Boolean =
        // Android can return null while the accessibility service is unbinding.
        (service.serviceInfo?.capabilities ?: 0) and
            AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0

    fun capture(
        service: ControlAccessibilityService,
        jpegQuality: Int,
        executor: Executor,
        complete: (Result<AccessibilityScreenshotImage>) -> Unit,
    ) {
        val requestedAtUptimeMs = SystemClock.uptimeMillis()
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val callbackAtMonotonicUs = System.nanoTime() / 1_000
                    val callbackAtUptimeMs = SystemClock.uptimeMillis()
                    // ScreenshotResult uses uptimeMillis; convert at callback, before bitmap/JPEG work.
                    val sampledAtMonotonicUs = screenshot.timestamp
                        .takeIf { it in requestedAtUptimeMs..callbackAtUptimeMs }
                        ?.let { callbackAtMonotonicUs - (callbackAtUptimeMs - it) * 1_000 }
                    val buffer = screenshot.hardwareBuffer
                    try {
                        val source = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            ?: throw IllegalStateException("hardware_bitmap_unavailable")
                        try {
                            val software = source.copy(Bitmap.Config.ARGB_8888, false)
                                ?: throw IllegalStateException("software_bitmap_unavailable")
                            try {
                                val outputWidth = minOf(source.width, MAX_OUTPUT_WIDTH)
                                val outputHeight = (
                                    source.height * (outputWidth.toDouble() / source.width.toDouble())
                                    ).roundToInt().coerceAtLeast(1)
                                val output = Bitmap.createBitmap(
                                    outputWidth,
                                    outputHeight,
                                    Bitmap.Config.ARGB_8888,
                                )
                                try {
                                    Canvas(output).drawBitmap(
                                        software,
                                        Rect(0, 0, software.width, software.height),
                                        Rect(0, 0, outputWidth, outputHeight),
                                        Paint(Paint.FILTER_BITMAP_FLAG),
                                    )
                                    val stream = ByteArrayOutputStream(64 * 1024)
                                    check(output.compress(Bitmap.CompressFormat.JPEG, jpegQuality, stream))
                                    complete(
                                        Result.success(
                                            AccessibilityScreenshotImage(
                                                sourceWidth = source.width,
                                                sourceHeight = source.height,
                                                imageWidth = outputWidth,
                                                imageHeight = outputHeight,
                                                jpeg = stream.toByteArray(),
                                                sampledAtMonotonicUs = sampledAtMonotonicUs,
                                            ),
                                        ),
                                    )
                                } finally {
                                    output.recycle()
                                }
                            } finally {
                                software.recycle()
                            }
                        } finally {
                            source.recycle()
                        }
                    } catch (error: Throwable) {
                        complete(Result.failure(error))
                    } finally {
                        buffer.close()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    complete(
                        Result.failure(
                            AccessibilityScreenshotException(errorCode),
                        ),
                    )
                }
            },
        )
    }

    private const val MAX_OUTPUT_WIDTH = 720
}
