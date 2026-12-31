package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFramePacerTest {
    @Test
    fun enforcesFixedThirtyFpsIntervalForActiveAndStaticFrames() {
        val pacer = VideoFramePacer()
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = true))
        pacer.recordRendered(1000L)

        // 120 Hz callback arriving 8 ms later must wait until 33 ms cadence.
        assertFalse(pacer.shouldRender(1008L, hasNewTexture = true))
        assertEquals(25L, pacer.nextDelayMs(1008L))

        // At 1033 ms, render on schedule even when screen is static.
        assertTrue(pacer.shouldRender(1033L, hasNewTexture = false))
        pacer.recordRendered(1033L)
        assertFalse(pacer.shouldRender(1050L, hasNewTexture = false))
        assertTrue(pacer.shouldRender(1066L, hasNewTexture = false))
        pacer.recordRendered(1066L)
        assertEquals(VideoFramePacer.ACTIVE_INTERVAL_MS, pacer.nextDelayMs(1066L))
    }

    @Test
    fun budgetSkipDoesNotBusySpin() {
        val pacer = VideoFramePacer()
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = true))
        pacer.recordRendered(1000L)

        assertTrue(pacer.shouldRender(1033L, hasNewTexture = false))
        // recordRendered intentionally omitted to simulate budget rejection.
        assertEquals(VideoFramePacer.ACTIVE_INTERVAL_MS, pacer.nextDelayMs(1033L))
    }

    @Test
    fun keyFrameRequestRendersImmediatelyEvenInsideInterval() {
        val pacer = VideoFramePacer()
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = true))
        pacer.recordRendered(1000L)

        assertFalse(pacer.shouldRender(1010L, hasNewTexture = false))
        pacer.onKeyFrameRequested(1010L)
        assertTrue(pacer.shouldRender(1010L, hasNewTexture = false))
        pacer.recordRendered(1010L)
        assertFalse(pacer.shouldRender(1020L, hasNewTexture = false))
    }

    @Test
    fun resetClearsLastRenderTimestamp() {
        val pacer = VideoFramePacer()
        assertTrue(pacer.shouldRender(1000L, hasNewTexture = false))
        pacer.recordRendered(1000L)
        assertFalse(pacer.shouldRender(1005L, hasNewTexture = false))

        pacer.reset()
        assertTrue(pacer.shouldRender(1005L, hasNewTexture = false))
    }
}
