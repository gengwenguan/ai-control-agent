package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStreamTest {
    @Test
    fun slowListenerKeepsRecentAudioWithoutDroppingFastListenersPackets() {
        AudioStream({}).use { stream ->
            stream.subscribe {}.use { slow ->
                stream.subscribe {}.use { fast ->
                    for (timestamp in 1L..8L) {
                        stream.publish(AudioPacket(1, timestamp, byteArrayOf(1)))
                        assertEquals(timestamp, fast.next()!!.timestampUs)
                    }
                    assertEquals(listOf(6L, 7L, 8L), List(3) { slow.next()!!.timestampUs })
                }
            }
        }
    }

    @Test
    fun lastListenerLeavingStopsCaptureAndAllowsNewSubscription() {
        var changes = 0
        AudioStream({ changes++ }).use { stream ->
            val first = stream.subscribe {}
            val second = stream.subscribe {}
            first.close()
            first.close()
            assertTrue(stream.active)
            second.close()
            assertFalse(stream.active)
            assertEquals(4, changes)
            stream.subscribe {}.use { assertTrue(stream.active) }
        }
    }

    @Test
    fun failureDisconnectsListenersAndRejectsFurtherSubscriptions() {
        var disconnected = 0
        AudioStream({}).use { stream ->
            val viewers = List(8) { stream.subscribe { disconnected++ } }
            assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
            stream.fail("recording stopped")
            assertEquals(8, disconnected)
            assertEquals(0, stream.subscriberCount)
            assertTrue(viewers.all { it.closed })
            assertFalse(stream.active)
            assertEquals("recording stopped", stream.error)
            assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
        }
    }

    @Test
    fun transientFailureRecoversAfterCooldown() {
        var now = 1_000L
        AudioStream({}, errorCooldownMs = 10_000L, clockMs = { now }).use { stream ->
            stream.subscribe {}
            stream.fail("transient glitch")
            assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
            now += 9_999L
            assertEquals("transient glitch", stream.error)
            assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
            now += 1L
            // Both transports check availability before they attempt to subscribe.
            assertEquals(null, stream.error)
            stream.subscribe {}.use {
                assertTrue(stream.active)
                assertEquals(null, stream.error)
            }
        }
    }
}
