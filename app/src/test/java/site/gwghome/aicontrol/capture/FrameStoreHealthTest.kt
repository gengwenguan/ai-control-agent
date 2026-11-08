package site.gwghome.aicontrol.capture

import org.junit.Assert.*
import org.junit.Test

class FrameStoreHealthTest {
    @Test fun frameAgeUsesMonotonicPublicationTime() {
        var clock = 100L
        val store = FrameStore { clock }
        val epoch = store.beginProjection(100, 200, 0, 160)
        store.publishFrame(epoch, 5000, 100, 200, 0, 160, 100, 200, 70, byteArrayOf(1))
        clock = 10_100
        assertEquals(10_000L, store.status().frameAgeMs)
        assertEquals(5000L, store.status().lastSuccessAtMillis)
        store.publishFrame(epoch, 1000, 100, 200, 0, 160, 100, 200, 70, byteArrayOf(2))
        assertEquals(0L, store.status().frameAgeMs)
    }

    @Test fun failedCaptureClearsOldFrameAndRecoversOnNewPublication() {
        val store = FrameStore { 100L }
        val epoch = store.beginProjection(100, 200, 0, 160)
        store.publishFrame(epoch, 5000, 100, 200, 0, 160, 100, 200, 70, byteArrayOf(1))
        store.captureFailed(epoch, "screenshot_unavailable")
        assertFalse(store.status().projectionActive)
        assertNull(store.latest())
        assertNull(store.status().frameAgeMs)
        assertEquals(5000L, store.status().lastSuccessAtMillis)
        assertEquals("screenshot_unavailable", store.status().lastError)
        assertNotNull(store.status().lastErrorAtMillis)
        val next = store.beginProjection(100, 200, 0, 160)
        store.captureFailed(epoch, "old_epoch_error")
        assertTrue(store.status().projectionActive)
        store.publishFrame(next, 6000, 100, 200, 0, 160, 100, 200, 70, byteArrayOf(2))
        assertNull(store.status().lastError)
        assertNull(store.status().lastErrorAtMillis)
    }
}
