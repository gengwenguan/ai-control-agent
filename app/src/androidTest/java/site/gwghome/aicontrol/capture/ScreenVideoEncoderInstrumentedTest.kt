package site.gwghome.aicontrol.capture

import android.graphics.Color
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.test.AndroidTestCase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Uses a real Surface and codec: output must arrive without another render tick. */
@Suppress("DEPRECATION")
class ScreenVideoEncoderInstrumentedTest : AndroidTestCase() {
    fun testSingleRenderPublishesOnCaptureLooper() {
        val thread = HandlerThread("encoder-output-test").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val frame = AtomicReference<VideoFrame>()
        val callbackLooper = AtomicReference<Looper>()
        var encoder: ScreenVideoEncoder? = null
        handler.post {
            try {
                encoder = ScreenVideoEncoder(320, 640, handler,
                    onFrameAvailable = {
                        try {
                            encoder!!.acquireFrame()
                            encoder!!.render(1_000_000_000L)
                        } catch (error: Throwable) {
                            failure.set(error)
                            done.countDown()
                        }
                    },
                    onAccessUnit = { timestamp, key, codec, data ->
                        callbackLooper.set(Looper.myLooper())
                        frame.set(VideoFrame(1, 1, 320, 640, encoder!!.width, encoder!!.height,
                            codec, timestamp, key, data))
                        done.countDown()
                    },
                    onError = { error ->
                        failure.set(error)
                        done.countDown()
                    })
                val surface = encoder!!.surface
                val canvas = surface.lockCanvas(null)
                try { canvas.drawColor(Color.RED) } finally { surface.unlockCanvasAndPost(canvas) }
            } catch (error: Throwable) {
                failure.set(error)
                done.countDown()
            }
        }
        try {
            assertTrue("Single render produced no output callback", done.await(10, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Encoder failed", it) }
            val output = requireNotNull(frame.get())
            assertSame(thread.looper, callbackLooper.get())
            assertEquals(1_000_000L, output.timestampUs)
            assertTrue(output.keyFrame)
            assertTrue(output.data.isNotEmpty())
            assertEquals(output.codec, AvcAccessUnit.codec(output.data))
        } finally {
            val closed = CountDownLatch(1)
            handler.post {
                try { encoder?.close() } finally { closed.countDown() }
            }
            try { assertTrue(closed.await(10, TimeUnit.SECONDS)) } finally { thread.quitSafely() }
        }
    }
}
