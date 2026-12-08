package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoFrameReferenceTest {
    @Test
    fun videoReferenceDoesNotNeedOrAllocateJpegFrame() {
        val store = FrameStore()
        val epoch = store.beginProjection(1080, 1920, 0, 480)
        repeat(200) {
            assertEquals(FrameReference(epoch, 1080, 1920), store.currentReference(epoch))
        }
        assertNull(store.latest())
        assertNull(store.findReference(1))
        assertNull(store.currentReference(epoch + 1))
    }

    @Test
    fun rotationStopAndRestartInvalidateOldVideoCoordinates() {
        val store = FrameStore()
        val portrait = store.beginProjection(1080, 1920, 0, 480)
        val landscape = store.updateDisplay(1920, 1080, 1, 480)
        assertNull(store.currentReference(portrait))
        assertEquals(FrameReference(landscape, 1920, 1080), store.currentReference(landscape))
        store.endProjection(landscape)
        assertNull(store.currentReference(landscape))
        val restarted = store.beginProjection(1080, 1920, 0, 480)
        assertNull(store.currentReference(landscape))
        assertEquals(FrameReference(restarted, 1080, 1920), store.currentReference(restarted))
        // A late close from the old projection must not invalidate the current session.
        store.endProjection(landscape)
        assertEquals(FrameReference(restarted, 1080, 1920), store.currentReference(restarted))
    }
}
