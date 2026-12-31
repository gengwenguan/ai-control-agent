package site.gwghome.aicontrol.server

import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Credits cover socket buffers and browser decoding, until display or explicit discard. */
internal class VideoSendWindow {
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val pending = ArrayDeque<Pair<Long, Long>>()
    private var sequence = 0L
    private var acknowledged = 0L
    private var closed = false

    fun awaitCredit(): Boolean = lock.withLock {
        while (!closed && pending.size >= MAX_IN_FLIGHT) available.await()
        !closed
    }

    fun sent(nowNs: Long): Long = lock.withLock {
        check(!closed && pending.size < MAX_IN_FLIGHT)
        (++sequence).also { pending.addLast(it to nowNs) }
    }

    fun acknowledge(value: Long): Boolean = lock.withLock {
        if (value <= 0 || value > sequence) return false
        if (value <= acknowledged) return true
        acknowledged = value
        while (pending.isNotEmpty() && pending.first.first <= value) pending.removeFirst()
        available.signalAll()
        true
    }

    fun expired(nowNs: Long): Boolean = lock.withLock {
        pending.peekFirst()?.let { nowNs - it.second >= TimeUnit.SECONDS.toNanos(3) } ?: false
    }

    fun diagnostics(nowNs: Long): String = lock.withLock {
        val ageMs = pending.peekFirst()?.let { TimeUnit.NANOSECONDS.toMillis(nowNs - it.second) } ?: -1
        "sent=$sequence ack=$acknowledged pending=${pending.size} oldestAgeMs=$ageMs"
    }

    fun close() = lock.withLock {
        closed = true
        available.signalAll()
    }

    companion object {
        internal const val MAX_IN_FLIGHT = 6
    }
}
