package site.gwghome.aicontrol.control

import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Completion and cancellation use FutureTask's atomic state, available on API 22. */
class ActionFuture<T> : FutureTask<T>(Callable { error("Completed by the controller") }) {
    private val callbacks = mutableListOf<() -> Unit>()

    fun complete(value: T) = set(value)

    fun completeExceptionally(error: Throwable) = setException(error)

    /** Invalidate an expired request so the device queue can skip it. */
    fun await(timeoutMs: Long): T = try {
        get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (error: TimeoutException) {
        cancel(false)
        throw error
    } catch (error: InterruptedException) {
        cancel(false)
        Thread.currentThread().interrupt()
        throw error
    }

    fun onComplete(callback: () -> Unit) {
        val invokeNow = synchronized(callbacks) {
            if (isDone) true else {
                callbacks.add(callback)
                false
            }
        }
        if (invokeNow) callback()
    }

    override fun done() {
        val pending = synchronized(callbacks) {
            callbacks.toList().also { callbacks.clear() }
        }
        pending.forEach { it() }
    }
}
