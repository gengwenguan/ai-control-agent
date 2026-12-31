package site.gwghome.aicontrol.capture

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

data class AudioPacket(val generation: Long, val timestampUs: Long, val data: ByteArray)

/** Opus packets can resume after a loss; keep only recent audio for each viewer. */
class AudioStream(
    private val onActivity: () -> Unit,
    private val errorCooldownMs: Long = 10_000L,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : Closeable {
    private val clients = mutableSetOf<Subscription>()
    private var closed = false
    private var failedAtMs = 0L
    @Volatile var error: String? = null
        private set
    val active: Boolean get() = synchronized(this) { !closed && clients.isNotEmpty() }
    val subscriberCount: Int get() = synchronized(this) { clients.size }

    @Synchronized
    fun subscribe(disconnect: () -> Unit): Subscription {
        check(!closed) { "Screen projection stopped" }
        if (error != null) {
            check(clockMs() - failedAtMs >= errorCooldownMs) { error ?: "Screen projection stopped" }
            error = null
        }
        check(clients.size < 8) { "Too many audio listeners" }
        return Subscription(disconnect).also { clients.add(it); onActivity() }
    }

    @Synchronized
    fun publish(packet: AudioPacket) {
        clients.forEach {
            if (!it.queue.offer(packet)) {
                it.queue.poll()
                it.queue.offer(packet)
            }
        }
    }

    @Synchronized
    fun fail(reason: String) {
        error = reason
        failedAtMs = clockMs()
        clients.toList().forEach { it.disconnect(); it.close() }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        clients.toList().forEach { it.disconnect(); it.close() }
    }

    inner class Subscription internal constructor(internal val disconnect: () -> Unit) : Closeable {
        internal val queue = ArrayBlockingQueue<AudioPacket>(3)
        @Volatile var closed = false
            private set
        fun next(): AudioPacket? = queue.poll(500, TimeUnit.MILLISECONDS)
        override fun close() {
            synchronized(this@AudioStream) {
                if (closed) return
                closed = true
                queue.clear()
                clients.remove(this)
                onActivity()
            }
        }
    }
}
