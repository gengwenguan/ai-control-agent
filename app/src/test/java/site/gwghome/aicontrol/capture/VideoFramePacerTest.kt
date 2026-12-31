package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFramePacerTest {
    @Test
    fun capsHighRefreshTexturesToThirtyFpsAndPreservesPendingFrame() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = true))
        pacer.recordRendered(1000L)

        // 120 Hz callback arriving 8 ms later must wait until 33 ms cadence.
        pacer.onNewTexture(1008L)
        assertFalse(pacer.shouldRender(1008L, hasNewTexture = true))
        assertEquals(1033L, pacer.nextActiveRenderAtMs(1008L))
        assertEquals(25L, pacer.nextDelayMs(1008L))

        // At 1033 ms, pending frame renders even if hasNewTexture was already cleared.
        assertTrue(pacer.shouldRender(1033L, hasNewTexture = false))
    }

    @Test
    fun budgetSkipDoesNotBusySpin() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = true))
        pacer.recordRendered(1000L)

        pacer.onNewTexture(1010L)
        assertTrue(pacer.shouldRender(1033L, hasNewTexture = false))
        // recordRendered intentionally omitted to simulate budget rejection.
        assertEquals(VideoFramePacer.ACTIVE_INTERVAL_MS, pacer.nextDelayMs(1033L))
    }

    @Test
    fun staticScreenThrottlesToTwoFpsKeepaliveAfterShortIdleHold() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        pacer.recordRendered(1000L)

        // One trailing polish frame allowed within IDLE_HOLD_MS (60ms) once 33ms elapsed.
        assertTrue(pacer.shouldRender(1033L, hasNewTexture = false))
        pacer.recordRendered(1033L)

        // Past IDLE_HOLD_MS (60ms) and well before IDLE_INTERVAL_MS (500ms).
        assertFalse(pacer.shouldRender(1200L, hasNewTexture = false))
        assertEquals(333L, pacer.nextDelayMs(1200L))

        // At 500ms elapsed since last render, emit one keepalive picture.
        assertTrue(pacer.shouldRender(1533L, hasNewTexture = false))
        pacer.recordRendered(1533L)
        assertFalse(pacer.shouldRender(1583L, hasNewTexture = false))
    }

    @Test
    fun newTextureAfterIdleAndKeyFrameRequestWakeImmediately() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        pacer.recordRendered(1000L)
        assertFalse(pacer.shouldRender(1200L, hasNewTexture = false))

        pacer.onNewTexture(1210L)
        assertEquals(1210L, pacer.nextActiveRenderAtMs(1210L))
        assertTrue(pacer.shouldRender(1210L, hasNewTexture = true))
        pacer.recordRendered(1210L)

        // Keyframe request wakes immediately even inside the 33 ms window.
        pacer.onKeyFrameRequested(1220L)
        assertEquals(1220L, pacer.nextActiveRenderAtMs(1220L))
        assertTrue(pacer.shouldRender(1220L, hasNewTexture = false))
        assertEquals(VideoFramePacer.ACTIVE_INTERVAL_MS, pacer.nextDelayMs(1220L))
    }

    @Test
    fun maxDelayCapsIdleWaitForAiSnapshotPolling() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        pacer.recordRendered(1000L)
        assertEquals(120L, pacer.nextDelayMs(1200L, maxDelayMs = 120L))
    }
}
