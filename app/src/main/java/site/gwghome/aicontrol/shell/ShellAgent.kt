package site.gwghome.aicontrol.shell

import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import site.gwghome.aicontrol.capture.FrameStore
import site.gwghome.aicontrol.capture.ShellCaptureScheduler
import site.gwghome.aicontrol.control.ShellControlBackend
import site.gwghome.aicontrol.server.ControlHttpServer
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/** Entry point: CLASSPATH=<staged apk> app_process /system/bin <this class>. */
object ShellAgent {
    @JvmStatic fun main(args: Array<String>) {
        check(Process.myUid() == 2000 || Process.myUid() == 0) { "Start with an authorized ADB shell" }
        Looper.prepareMainLooper()
        val activityThread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null)
        val context = activityThread.javaClass.getMethod("getSystemContext").invoke(activityThread) as Context
        val events = HandlerThread("shell-ui-events").apply { start() }
        val connectionType = Class.forName("android.app.IUiAutomationConnection")
        val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
        val constructor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, connectionType)
        constructor.isAccessible = true
        val automation = constructor.newInstance(events.looper, connection)
        UiAutomation::class.java.getMethod("connect").invoke(automation)
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val store = FrameStore()
        val quality = args.getOrNull(0)?.toInt() ?: 60
        val interval = args.getOrNull(1)?.toInt() ?: 200
        store.updateCaptureConfig(quality, interval)
        val scheduler = ShellCaptureScheduler(store)
        val backend = ShellControlBackend(context, automation, Handler(Looper.getMainLooper()))
        val apk = ZipFile(requireNotNull(System.getenv("CLASSPATH")))
        val server = ControlHttpServer(context, store, backend = backend, captureDemand = { scheduler }, assetLoader = { path ->
            val entry = apk.getEntry("assets/$path") ?: throw FileNotFoundException(path)
            apk.getInputStream(entry).use { it.readBytes() }
        })
        server.start()
        val capture = Thread({ captureLoop(context, automation, store, scheduler) }, "shell-screen-capture")
        capture.start()
        Runtime.getRuntime().addShutdownHook(Thread {
            scheduler.close()
            server.stop()
            apk.close()
            capture.interrupt()
            backend.close()
            runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
            events.quitSafely()
        })
        println("SHELL_AGENT_READY uid=${Process.myUid()} port=${server.listeningPort}")
        Looper.loop()
    }

    private fun captureLoop(
        context: Context, automation: UiAutomation, store: FrameStore, scheduler: ShellCaptureScheduler,
    ) {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        val output = ByteArrayOutputStream(64 * 1024)
        var geometry: List<Int>? = null
        var epoch = 0L
        var lastCaptureErrorAt = 0L
        while (!Thread.currentThread().isInterrupted) {
            try {
                if (!scheduler.awaitNextCapture()) break
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            val started = SystemClock.elapsedRealtime()
            val config = store.captureConfig()
            try {
                val original = automation.takeScreenshot()
                if (original != null) {
                    try {
                        @Suppress("DEPRECATION")
                        val display = manager.defaultDisplay
                        display.getRealMetrics(metrics)
                        val currentGeometry = listOf(original.width, original.height, display.rotation, metrics.densityDpi)
                        if (geometry != currentGeometry || !store.status().projectionActive) {
                            epoch = store.beginProjection(
                                original.width,
                                original.height,
                                display.rotation,
                                metrics.densityDpi,
                                source = "adb_shell",
                            )
                            geometry = currentGeometry
                        }
                        val width = minOf(720, original.width)
                        val height = (original.height.toDouble() * width / original.width).roundToInt()
                        val scaled = Bitmap.createScaledBitmap(original, width, height, true)
                        try {
                            output.reset()
                            check(scaled.compress(Bitmap.CompressFormat.JPEG, config.jpegQuality, output))
                            store.publishFrame(epoch, System.currentTimeMillis(), original.width, original.height,
                                display.rotation, metrics.densityDpi, width, height, config.jpegQuality, output.toByteArray())
                        } finally { if (scaled !== original) scaled.recycle() }
                    } finally { original.recycle() }
                } else store.captureFailed(epoch, "screenshot_unavailable")
            } catch (error: RuntimeException) {
                store.captureFailed(epoch, error.javaClass.simpleName)
                if (lastCaptureErrorAt == 0L || started - lastCaptureErrorAt >= 30_000L) {
                    System.err.println("Shell capture: ${error.javaClass.simpleName} (logged at most once per 30s)")
                    lastCaptureErrorAt = started
                }
            } finally { scheduler.captureFinished() }
        }
        scheduler.close()
        store.endProjection(epoch)
    }
}
