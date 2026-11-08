package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneCaptureRouterTest {
    @Test
    fun usesProjectionWithoutCallingAccessibilityWhenProjectionReturnsFrame() {
        val store = FrameStore()
        val epoch = store.beginProjection(100, 200, 0, 160)
        val frame = publish(store, epoch)
        val projection = FakeDemand("media_projection", frame = frame)
        val accessibility = FakeDemand("accessibility", frame = null)
        val router = PhoneCaptureRouter(store, { projection }, accessibility)

        assertEquals(frame.id, router.requestFrame()!!.id)
        assertEquals(1, projection.requests)
        assertEquals(0, accessibility.requests)
        assertEquals("media_projection", router.source)
    }

    @Test
    fun fallsBackToAccessibilityWhenProjectionIsUnavailable() {
        val store = FrameStore()
        val epoch = store.beginProjection(100, 200, 0, 160, source = "accessibility")
        val frame = publish(store, epoch)
        val projection = FakeDemand("media_projection", isAvailable = false)
        val accessibility = FakeDemand("accessibility", frame = frame)
        val router = PhoneCaptureRouter(store, { projection }, accessibility)

        assertEquals(frame.id, router.requestFrame()!!.id)
        assertEquals(0, projection.requests)
        assertEquals(1, accessibility.requests)
        assertEquals("accessibility", router.source)
    }

    @Test
    fun doesNotReplaceAStillActiveProjectionAfterFrameTimeout() {
        val store = FrameStore()
        store.beginProjection(100, 200, 0, 160)
        val projection = FakeDemand("media_projection", frame = null)
        val accessibility = FakeDemand("accessibility", frame = null)
        val router = PhoneCaptureRouter(store, { projection }, accessibility)

        assertNull(router.requestFrame())
        assertEquals(1, projection.requests)
        assertEquals(0, accessibility.requests)
        assertEquals("media_projection", store.status().captureSource)
    }

    @Test
    fun exposesUnavailableWhenNeitherBackendCanCapture() {
        val store = FrameStore()
        val projection = FakeDemand("media_projection", isAvailable = false)
        val accessibility = FakeDemand("accessibility", isAvailable = false)
        val router = PhoneCaptureRouter(store, { projection }, accessibility)

        assertEquals(false, router.isAvailable)
        assertEquals("none", router.source)
        assertNull(router.requestFrame())
    }

    private class FakeDemand(
        override val source: String,
        override val isAvailable: Boolean = true,
        private val frame: ScreenFrame? = null,
    ) : CaptureDemand {
        var requests = 0

        override fun schedule() = CaptureSchedule("test", 1)
        override fun activate() = Unit
        override fun requestFrame(): ScreenFrame? {
            requests++
            return frame
        }
    }

    private fun publish(store: FrameStore, epoch: Long): ScreenFrame =
        store.publishFrame(
            epoch,
            System.currentTimeMillis(),
            100,
            200,
            0,
            160,
            100,
            200,
            70,
            byteArrayOf(1),
        )!!
}
