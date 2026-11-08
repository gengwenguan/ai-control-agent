package site.gwghome.aicontrol.control

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionFutureTest {
    @Test
    fun timeoutInvalidatesLateCompletionAndRunsCleanupOnce() {
        val future = ActionFuture<String>()
        val cleanups = AtomicInteger()
        future.onComplete { cleanups.incrementAndGet() }

        assertThrows(TimeoutException::class.java) { future.await(0) }
        assertTrue(future.isCancelled)
        assertEquals(1, cleanups.get())

        // A device callback arriving later must not resurrect an expired request.
        future.complete("late result")
        assertThrows(CancellationException::class.java) { future.get() }
        assertEquals(1, cleanups.get())
    }

    @Test
    fun interruptionCancelsRequestAndPreservesCallerInterrupt() {
        val future = ActionFuture<String>()
        val ready = CountDownLatch(1)
        val interruptPreserved = AtomicBoolean()
        val failure = AtomicReference<Throwable?>()
        val waiter = Thread {
            try {
                ready.countDown()
                future.await(10_000)
                failure.set(AssertionError("Interrupted request completed"))
            } catch (_: InterruptedException) {
                interruptPreserved.set(Thread.currentThread().isInterrupted)
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            waiter.start()
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            waiter.interrupt()
            waiter.join(2_000)
            assertFalse(waiter.isAlive)
            assertNull(failure.get())
            assertTrue(future.isCancelled)
            assertTrue(interruptPreserved.get())
        } finally {
            waiter.interrupt()
            waiter.join(2_000)
        }
    }

    @Test
    fun successfulCompletionKeepsResult() {
        val future = ActionFuture<String>()
        future.complete("completed")
        assertEquals("completed", future.await(0))
        assertFalse(future.isCancelled)
    }

    @Test
    fun backendFailureKeepsOriginalCause() {
        val future = ActionFuture<String>()
        val cause = IllegalStateException("backend failed")
        future.completeExceptionally(cause)
        val error = assertThrows(ExecutionException::class.java) { future.await(0) }
        assertSame(cause, error.cause)
        assertFalse(future.isCancelled)
    }
}
