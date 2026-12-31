package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStreamTest {
    @Test
    fun relayRateCannotLowerOtherLocalViewersOrOutliveItsSubscription() {
        VideoStream({}, {}).use { stream ->
            val relay = stream.subscribe(VideoStream.RELAY_NOMINAL_BITRATE) {}
            assertEquals(VideoStream.RELAY_NOMINAL_BITRATE, stream.encoderBitrate)
            relay.setRelayBitrate(600_000)
            assertEquals(600_000, stream.encoderBitrate)
            relay.setRelayBitrate(360_000)
            assertEquals(360_000, stream.encoderBitrate)
            relay.setRelayBitrate(200_000)
            assertEquals(200_000, stream.encoderBitrate)
            relay.setRelayBitrate(260_000)
            assertEquals(260_000, stream.encoderBitrate)
            relay.setRelayBitrate(-1)
            assertEquals(260_000, stream.encoderBitrate)
            stream.subscribe {}.use { assertEquals(VideoStream.NOMINAL_BITRATE, stream.encoderBitrate) }
            assertEquals(260_000, stream.encoderBitrate)
            relay.setViewers(2)
            assertEquals(VideoStream.NOMINAL_BITRATE, stream.encoderBitrate)
            relay.close()
            relay.setRelayBitrate(180_000)
            stream.subscribe {}.use { assertEquals(VideoStream.NOMINAL_BITRATE, stream.encoderBitrate) }
        }
    }
    private fun frame(timestamp: Long, key: Boolean = false, generation: Long = 1) =
        VideoFrame(generation, generation, 1080, 1920, 720, 1280, "avc1.42e01f",
            timestamp, key, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41))

    @Test
    fun newViewerStartsAtKeyFrame() {
        VideoStream({}, {}).use { stream ->
            stream.subscribe {}.use { viewer ->
                stream.publish(frame(1))
                val key = frame(2, key = true)
                stream.publish(key)
                stream.publish(frame(3))
                assertSame(key, viewer.next())
                assertEquals(3L, viewer.next()!!.timestampUs)
                assertNull(viewer.next())
            }
        }
    }

    @Test
    fun overflowDiscardsDependentFramesAndRequestsKeyFrame() {
        var requests = 0
        VideoStream({}, { requests++ }).use { stream ->
            stream.subscribe {}.use { viewer ->
                for (timestamp in 1L..VideoStream.QUEUE_CAPACITY.toLong()) {
                    stream.publish(frame(timestamp, key = timestamp == 1L))
                }
                val beforeOverflow = requests
                val overflowTs = VideoStream.QUEUE_CAPACITY.toLong() + 1L
                stream.publish(frame(overflowTs))
                stream.publish(frame(overflowTs + 1L))
                assertEquals(beforeOverflow + 1, requests)
                val recovery = frame(overflowTs + 2L, key = true)
                stream.publish(recovery)
                assertSame(recovery, viewer.next())
                assertNull(viewer.next())
            }
        }
    }

    @Test
    fun expiredFramesDiscardPredictionAndResumeAtFreshKeyFrame() {
        var requests = 0
        VideoStream({}, { requests++ }).use { stream ->
            stream.subscribe {}.use { slow ->
                stream.subscribe {}.use { fast ->
                    stream.publish(frame(1, key = true))
                    assertEquals(1L, slow.next()!!.timestampUs)
                    stream.publish(frame(2))
                    stream.publish(frame(3))
                    val beforeDiscard = requests
                    slow.discardPendingFrames()
                    assertEquals(beforeDiscard + 1, requests)
                    assertNull(slow.next())
                    assertEquals(1L, fast.next()!!.timestampUs)
                    assertEquals(2L, fast.next()!!.timestampUs)
                    assertEquals(3L, fast.next()!!.timestampUs)
                    stream.publish(frame(4))
                    assertNull(slow.next())
                    val recovery = frame(5, key = true)
                    stream.publish(recovery)
                    assertSame(recovery, slow.next())
                }
            }
        }
    }

    @Test
    fun keyFrameAtOverflowResumesImmediately() {
        VideoStream({}, {}).use { stream ->
            stream.subscribe {}.use { viewer ->
                for (timestamp in 1L..VideoStream.QUEUE_CAPACITY.toLong()) {
                    stream.publish(frame(timestamp, key = timestamp == 1L))
                }
                val recoveryTs = VideoStream.QUEUE_CAPACITY.toLong() + 1L
                val recovery = frame(recoveryTs, key = true)
                stream.publish(recovery)
                stream.publish(frame(recoveryTs + 1L))
                assertSame(recovery, viewer.next())
                assertEquals(recoveryTs + 1L, viewer.next()!!.timestampUs)
                assertNull(viewer.next())
            }
        }
    }

    @Test
    fun slowViewerDoesNotDiscardFastViewersFrames() {
        VideoStream({}, {}).use { stream ->
            stream.subscribe {}.use { slow ->
                stream.subscribe {}.use { fast ->
                    val overflowTs = VideoStream.QUEUE_CAPACITY.toLong() + 1L
                    for (timestamp in 1L..overflowTs) {
                        val current = frame(timestamp, key = timestamp == 1L)
                        stream.publish(current)
                        assertSame(current, fast.next())
                    }
                    assertNull(slow.next())
                    val key = frame(overflowTs + 1L, key = true)
                    stream.publish(key)
                    assertSame(key, slow.next())
                    assertSame(key, fast.next())
                }
            }
        }
    }

    @Test
    fun generationChangeDropsOldPictureAndWaitsForNewKeyFrame() {
        VideoStream({}, {}).use { stream ->
            stream.subscribe {}.use { viewer ->
                stream.publish(frame(1, key = true))
                stream.publish(frame(2, generation = 2))
                val next = frame(3, key = true, generation = 2)
                stream.publish(next)
                assertSame(next, viewer.next())
                assertNull(viewer.next())
            }
        }
    }

    @Test
    fun lastViewerLeavingStopsStreamButAllowsNewSubscription() {
        var activity = 0
        VideoStream({ activity++ }, {}).use { stream ->
            val first = stream.subscribe {}
            val second = stream.subscribe {}
            first.close()
            first.close()
            assertTrue(stream.active)
            assertEquals(1, stream.subscriberCount)
            second.close()
            assertFalse(stream.active)
            assertEquals(4, activity)
            stream.subscribe {}.use { assertTrue(stream.active) }
        }
    }

    @Test
    fun stopDisconnectsEveryViewerAndRejectsNewSubscriptions() {
        var disconnected = 0
        val stream = VideoStream({}, {})
        val first = stream.subscribe { disconnected++ }
        val second = stream.subscribe { disconnected++ }
        stream.close()
        stream.close()
        assertEquals(2, disconnected)
        assertTrue(first.closed && second.closed)
        assertFalse(stream.active)
        assertEquals(0, stream.subscriberCount)
        assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
    }

    @Test
    fun subscriptionLimitRecoversWhenAViewerLeaves() {
        VideoStream({}, {}).use { stream ->
            val viewers = List(8) { stream.subscribe {} }
            assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
            assertEquals(8, stream.subscriberCount)
            viewers.first().close()
            stream.subscribe {}.use { assertEquals(8, stream.subscriberCount) }
        }
    }

    @Test
    fun multiplexedViewersAndWebSocketsShareCapacity() {
        VideoStream({}, {}).use { stream ->
            val moq = stream.subscribe {}
            assertTrue(moq.setViewers(5))
            val sockets = List(3) { stream.subscribe {} }
            assertEquals(8, stream.subscriberCount)
            assertFalse(moq.setViewers(6))
            assertThrows(IllegalStateException::class.java) { stream.subscribe {} }
            sockets.first().close()
            assertTrue(moq.setViewers(6))
            assertEquals(8, stream.subscriberCount)
            moq.close()
            assertEquals(2, stream.subscriberCount)
            assertFalse(moq.setViewers(1))
        }
    }
}
