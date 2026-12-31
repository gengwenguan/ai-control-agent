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
        for (i in 1L..VideoSendWindow.MAX_IN_FLIGHT.toLong()) {
            assertEquals(i, window.sent(i * 10))
        }
        assertThrows(IllegalStateException::class.java) { window.sent(70) }
        assertTrue(window.acknowledge(2))
        assertEquals(7L, window.sent(70))
        assertEquals(8L, window.sent(80))
        assertThrows(IllegalStateException::class.java) { window.sent(90) }
        assertTrue(window.acknowledge(8))
        assertFalse(window.expired(2_000_000_000))
    }

    @Test
    fun invalidOrDuplicateAcknowledgementCannotGrantExtraCredits() {
        val window = VideoSendWindow()
        repeat(VideoSendWindow.MAX_IN_FLIGHT) { window.sent((it + 1) * 10L) }
        assertFalse(window.acknowledge(0))
        assertFalse(window.acknowledge(-1))
        assertFalse(window.acknowledge(VideoSendWindow.MAX_IN_FLIGHT.toLong() + 1))
        assertTrue(window.acknowledge(1))
        window.sent(70)
        assertTrue(window.acknowledge(1))
        assertThrows(IllegalStateException::class.java) { window.sent(80) }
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
        repeat(VideoSendWindow.MAX_IN_FLIGHT) { window.sent(it.toLong()) }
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
            window.sent(7)
            val closing = worker.submit<Boolean> { window.awaitCredit() }
            window.close()
            assertFalse(closing.get(1, TimeUnit.SECONDS))
            assertFalse(window.awaitCredit())
            assertThrows(IllegalStateException::class.java) { window.sent(8) }
        } finally {
            window.close()
            worker.shutdownNow()
        }
    }

    @Test
    fun slowViewerCannotUseOrExpireAnotherViewersCredits() {
        val slow = VideoSendWindow()
        val fast = VideoSendWindow()
        repeat(VideoSendWindow.MAX_IN_FLIGHT) { slow.sent(0) }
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
