package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFramePacerTest {
    @Test
    fun activeFramesRenderImmediatelyAtThirtyFpsCadence() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = true))
        pacer.recordRendered(1000L)
        // Still within IDLE_HOLD_MS (150ms)
        assertTrue(pacer.shouldRender(1033L, hasNewTexture = false))
        assertEquals(VideoFramePacer.ACTIVE_INTERVAL_MS, pacer.nextDelayMs(1033L))
    }

    @Test
    fun staticScreenThrottlesToTwoFpsKeepaliveAfterIdleHold() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        pacer.recordRendered(1000L)

        // Past IDLE_HOLD_MS (150ms) and well before IDLE_INTERVAL_MS (500ms)
        assertFalse(pacer.shouldRender(1200L, hasNewTexture = false))
        assertEquals(300L, pacer.nextDelayMs(1200L))

        // At 500ms elapsed since last render, emit one keepalive picture.
        assertTrue(pacer.shouldRender(1500L, hasNewTexture = false))
        pacer.recordRendered(1500L)
        assertFalse(pacer.shouldRender(1550L, hasNewTexture = false))
    }

    @Test
    fun newTextureOrKeyFrameRequestWakesImmediatelyFromIdle() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        pacer.recordRendered(1000L)
        assertFalse(pacer.shouldRender(1200L, hasNewTexture = false))

        pacer.onNewTexture(1210L)
        assertTrue(pacer.shouldRender(1210L, hasNewTexture = true))
        pacer.recordRendered(1210L)

        assertFalse(pacer.shouldRender(1400L, hasNewTexture = false))
        pacer.onKeyFrameRequested(1410L)
        assertTrue(pacer.shouldRender(1410L, hasNewTexture = false))
        assertEquals(VideoFramePacer.ACTIVE_INTERVAL_MS, pacer.nextDelayMs(1410L))
    }

    @Test
    fun maxDelayCapsIdleWaitForAiSnapshotPolling() {
        val pacer = VideoFramePacer()
        pacer.onNewTexture(1000L)
        pacer.recordRendered(1000L)
        assertEquals(120L, pacer.nextDelayMs(1200L, maxDelayMs = 120L))
    }
}
