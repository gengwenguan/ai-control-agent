package site.gwghome.aicontrol.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VideoSendWindowTest {
    @Test
    fun cumulativeAcknowledgementReleasesCredits() {
        val window = VideoSendWindow()
        assertEquals(1L, window.sent(10))
        assertEquals(2L, window.sent(20))
        assertEquals(3L, window.sent(30))
        assertThrows(IllegalStateException::class.java) { window.sent(40) }
        assertTrue(window.acknowledge(2))
        assertEquals(4L, window.sent(40))
        assertEquals(5L, window.sent(50))
        assertThrows(IllegalStateException::class.java) { window.sent(60) }
        assertTrue(window.acknowledge(5))
        assertFalse(window.expired(2_000_000_000))
    }

    @Test
    fun invalidOrDuplicateAcknowledgementCannotGrantExtraCredits() {
        val window = VideoSendWindow()
        window.sent(10)
        window.sent(20)
        window.sent(30)
        assertFalse(window.acknowledge(0))
        assertFalse(window.acknowledge(-1))
        assertFalse(window.acknowledge(4))
        assertTrue(window.acknowledge(1))
        window.sent(40)
        assertTrue(window.acknowledge(1))
        assertThrows(IllegalStateException::class.java) { window.sent(50) }
    }

    @Test
    fun expiryTracksOldestUnacknowledgedFrameIncludingBlockedWrites() {
        val window = VideoSendWindow()
        assertFalse(window.expired(Long.MAX_VALUE))
        window.sent(100)
        window.sent(500_000_100)
        assertFalse(window.expired(1_400_000_100))
        assertFalse(window.expired(3_000_000_099))
        assertTrue(window.expired(3_000_000_100))
        window.acknowledge(1)
        assertFalse(window.expired(3_000_000_100))
        assertTrue(window.expired(3_500_000_100))
        window.acknowledge(2)
        assertFalse(window.expired(Long.MAX_VALUE))
    }

    @Test
    fun blockedSenderWakesOnAcknowledgementAndOnClose() {
        val window = VideoSendWindow()
        repeat(3) { window.sent(it.toLong()) }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val entered = CountDownLatch(1)
            val waiting = worker.submit<Boolean> {
                entered.countDown()
                window.awaitCredit()
            }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(waiting.isDone)
            window.acknowledge(1)
            assertTrue(waiting.get(1, TimeUnit.SECONDS))
            window.sent(4)
            val closing = worker.submit<Boolean> { window.awaitCredit() }
            window.close()
            assertFalse(closing.get(1, TimeUnit.SECONDS))
            assertFalse(window.awaitCredit())
            assertThrows(IllegalStateException::class.java) { window.sent(5) }
        } finally {
            window.close()
            worker.shutdownNow()
        }
    }

    @Test
    fun slowViewerCannotUseOrExpireAnotherViewersCredits() {
        val slow = VideoSendWindow()
        val fast = VideoSendWindow()
        repeat(3) { slow.sent(0) }
        assertFalse(fast.acknowledge(1))
        repeat(10) {
            val sequence = fast.sent(0)
            assertTrue(fast.acknowledge(sequence))
        }
        assertTrue(slow.expired(3_000_000_000))
        assertFalse(fast.expired(3_000_000_000))
        assertThrows(IllegalStateException::class.java) { slow.sent(0) }
    }
}
