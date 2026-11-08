package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameStoreTest {
    @Test
    fun changingDisplayCreatesNewEpochAndDropsOldFrames() {
        val store = FrameStore()
        val firstEpoch = store.beginProjection(
            1080,
            1920,
            0,
            480,
            source = "accessibility",
        )
        val firstFrame = store.publishFrame(
            epoch = firstEpoch,
            capturedAtMillis = 1,
            sourceWidth = 1080,
            sourceHeight = 1920,
            rotation = 0,
            densityDpi = 480,
            imageWidth = 720,
            imageHeight = 1280,
            jpegQuality = 70,
            jpeg = byteArrayOf(1),
        )
        val secondEpoch = store.updateDisplay(1920, 1080, 1, 480)

        assertTrue(secondEpoch > firstEpoch)
        assertNull(store.find(firstFrame!!.id))
        assertNull(store.latest())
        assertEquals(1920, store.status().sourceWidth)
        assertEquals("accessibility", store.status().captureSource)
    }

    @Test
    fun stoppedProjectionRejectsNewFrames() {
        val store = FrameStore()
        val epoch = store.beginProjection(1080, 1920, 0, 480)
        store.endProjection(epoch)

        val frame = store.publishFrame(
            epoch = epoch,
            capturedAtMillis = 1,
            sourceWidth = 1080,
            sourceHeight = 1920,
            rotation = 0,
            densityDpi = 480,
            imageWidth = 720,
            imageHeight = 1280,
            jpegQuality = 70,
            jpeg = byteArrayOf(1),
        )

        assertNull(frame)
        assertFalse(store.status().projectionActive)
        assertNull(store.status().captureSource)
    }

    @Test
    fun captureConfigUpdatesJpegQuality() {
        val store = FrameStore()

        assertEquals(60, store.captureConfig().jpegQuality)
        assertEquals(200, store.captureConfig().frameIntervalMs)
        assertEquals(45, store.updateCaptureConfig(45).jpegQuality)
        assertEquals(45, store.status().config.jpegQuality)
    }

    @Test
    fun captureConfigRejectsOutOfRangeJpegQuality() {
        val store = FrameStore()

        assertThrows(IllegalArgumentException::class.java) {
            store.updateCaptureConfig(19)
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateCaptureConfig(91)
        }
    }
}
