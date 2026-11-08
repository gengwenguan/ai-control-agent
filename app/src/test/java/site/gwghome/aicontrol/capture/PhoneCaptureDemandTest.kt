package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PhoneCaptureDemandTest {
    @Test
    fun startsOnDemandAndActionsDoNotActivateCapture() {
        val store = FrameStore()
        val demand = PhoneCaptureDemand(store, onActivity = {})

        assertEquals("on_demand", demand.schedule().mode)
        assertEquals(0, demand.schedule().frameIntervalMs)
        demand.activate()
        assertEquals("on_demand", demand.schedule().mode)
        demand.close()
        assertFalse(demand.isAvailable)
    }

    @Test
    fun concurrentRequestsWaitForOneFreshFrameThenPauseOutput() {
        val now = AtomicLong(100)
        val store = FrameStore { now.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        val old = publish(store, epoch)
        now.addAndGet(201)
        val attached = CountDownLatch(1)
        val callbacks = AtomicInteger()
        val demand = PhoneCaptureDemand(store, { now.get() }) {
            callbacks.incrementAndGet()
            attached.countDown()
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val readers = (1..2).map { pool.submit<ScreenFrame?> { demand.requestFrame() } }
            assertTrue(attached.await(2, TimeUnit.SECONDS))
            assertEquals("active", demand.schedule().mode)
            val fresh = publish(store, epoch)
            demand.framePublished()
            for (reader in readers) {
                assertEquals(fresh.id, reader.get(2, TimeUnit.SECONDS)!!.id)
            }
            assertTrue(fresh.id > old.id)
            assertEquals("on_demand", demand.schedule().mode)
            assertTrue(callbacks.get() >= 2)
        } finally {
            demand.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun recentFrameIsReusedWithoutAttachingOutput() {
        val now = AtomicLong(100)
        val store = FrameStore { now.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        val frame = publish(store, epoch)
        val callbacks = AtomicInteger()
        val demand = PhoneCaptureDemand(store, { now.get() }) { callbacks.incrementAndGet() }

        assertEquals(frame.id, demand.requestFrame()!!.id)
        assertEquals(0, callbacks.get())
        assertEquals("on_demand", demand.schedule().mode)
        demand.close()
    }

    @Test
    fun closeUnblocksPendingRequestWithoutReturningOldImage() {
        val now = AtomicLong(100)
        val store = FrameStore { now.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        publish(store, epoch)
        now.addAndGet(201)
        val requested = CountDownLatch(1)
        val demand = PhoneCaptureDemand(store, { now.get() }) { requested.countDown() }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val reader = pool.submit<ScreenFrame?> { demand.requestFrame() }
            assertTrue(requested.await(2, TimeUnit.SECONDS))
            demand.close()
            assertNull(reader.get(2, TimeUnit.SECONDS))
        } finally {
            demand.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun missingFrameTimesOutAndReturnsToOnDemandMode() {
        val offset = AtomicLong(0)
        val store = FrameStore { System.nanoTime() / 1_000_000 + offset.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        val old = publish(store, epoch)
        val demand = PhoneCaptureDemand(
            store,
            { System.nanoTime() / 1_000_000 + offset.get() },
            {},
        )
        offset.set(201)
        val started = System.nanoTime()
        assertNull(demand.requestFrame())
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(elapsed >= 2900 && elapsed < 5000)
        assertEquals(old.id, store.latest()!!.id)
        assertEquals("on_demand", demand.schedule().mode)
        demand.close()
    }

    private fun publish(store: FrameStore, epoch: Long): ScreenFrame =
        store.publishFrame(
            epoch,
            System.currentTimeMillis(),
            100,
            200,
            0,
            160,
            100,
            200,
            20,
            byteArrayOf(1),
        )!!
}
