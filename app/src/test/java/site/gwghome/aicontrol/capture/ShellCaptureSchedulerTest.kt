package site.gwghome.aicontrol.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ShellCaptureSchedulerTest {
    @Test
    fun waitsIndefinitelyWithoutFrameRequestAndActionsDoNotWakeCapture() {
        val scheduler = ShellCaptureScheduler(FrameStore())
        val pool = Executors.newSingleThreadExecutor()
        try {
            val waiter = pool.submit<Boolean> { scheduler.awaitNextCapture() }
            Thread.sleep(100)
            assertFalse(waiter.isDone)
            scheduler.activate()
            Thread.sleep(100)
            assertFalse(waiter.isDone)
            assertEquals("on_demand", scheduler.schedule().mode)
            assertEquals(0, scheduler.schedule().frameIntervalMs)
            scheduler.close()
            assertFalse(waiter.get(2, TimeUnit.SECONDS))
        } finally {
            scheduler.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun requestsWakeOnceAndReturnOneFrameToConcurrentReaders() {
        val now = AtomicLong(100)
        val store = FrameStore { now.get() }
        val scheduler = ShellCaptureScheduler(store) { now.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        val old = publish(store, epoch)
        now.addAndGet(201)
        val pool = Executors.newFixedThreadPool(3)
        val entered = CountDownLatch(2)
        val captureStarted = CountDownLatch(1)
        val allowPublish = CountDownLatch(1)
        try {
            val producer = pool.submit {
                assertTrue(scheduler.awaitNextCapture())
                captureStarted.countDown()
                assertTrue(allowPublish.await(2, TimeUnit.SECONDS))
                publish(store, epoch)
                scheduler.captureFinished()
            }
            val readers = (1..2).map {
                pool.submit<ScreenFrame?> {
                    entered.countDown()
                    scheduler.requestFrame()
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(captureStarted.await(2, TimeUnit.SECONDS))
            allowPublish.countDown()
            val fresh = readers.map { it.get(2, TimeUnit.SECONDS) }
            assertTrue(fresh.all { it != null && it.id > old.id })
            assertEquals(fresh[0]!!.id, fresh[1]!!.id)
            producer.get(2, TimeUnit.SECONDS)
        } finally {
            scheduler.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun recentFrameIsReusedWithoutWakingCaptureThread() {
        val now = AtomicLong(100)
        val store = FrameStore { now.get() }
        val scheduler = ShellCaptureScheduler(store) { now.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        val frame = publish(store, epoch)

        assertEquals(frame.id, scheduler.requestFrame()!!.id)
        scheduler.close()
    }

    @Test
    fun failedDemandDoesNotReturnCachedOldFrame() {
        val now = AtomicLong(100)
        val store = FrameStore { now.get() }
        val scheduler = ShellCaptureScheduler(store) { now.get() }
        val epoch = store.beginProjection(100, 200, 0, 160)
        publish(store, epoch)
        now.addAndGet(201)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val producer = pool.submit {
                assertTrue(scheduler.awaitNextCapture())
                store.captureFailed(epoch, "screenshot_unavailable")
                scheduler.captureFinished()
            }
            val reader = pool.submit<ScreenFrame?> { scheduler.requestFrame() }
            assertNull(reader.get(2, TimeUnit.SECONDS))
            producer.get(2, TimeUnit.SECONDS)
        } finally {
            scheduler.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun unresponsiveCaptureHasBoundedWaitAndPreservesOldCache() {
        val offset = AtomicLong(0)
        val store = FrameStore { System.nanoTime() / 1_000_000 + offset.get() }
        val scheduler = ShellCaptureScheduler(
            store,
            { System.nanoTime() / 1_000_000 + offset.get() },
        )
        val epoch = store.beginProjection(100, 200, 0, 160)
        val old = publish(store, epoch)
        offset.set(201)
        val started = System.nanoTime()
        assertNull(scheduler.requestFrame())
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(elapsedMs >= 2900 && elapsedMs < 5000)
        assertEquals(old.id, store.latest()!!.id)
        scheduler.close()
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
