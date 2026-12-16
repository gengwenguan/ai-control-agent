package site.gwghome.aicontrol.capture

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

data class VideoFrame(
    val generation: Long,
    val screenEpoch: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val width: Int,
    val height: Int,
    val codec: String,
    val timestampUs: Long,
    val keyFrame: Boolean,
    val data: ByteArray,
)

/** One encoder, independent bounded queues. After losing an AU, resume only at an IDR. */
class VideoStream(private val onActivity: () -> Unit, private val onKeyFrame: () -> Unit) : Closeable {
    private val clients = mutableSetOf<Subscription>()
    private var closed = false
    val active: Boolean get() = synchronized(this) { clients.isNotEmpty() && !closed }
    val subscriberCount: Int get() = synchronized(this) { clients.sumOf { it.viewers } }
    internal val encoderBitrate: Int get() = synchronized(this) {
        clients.singleOrNull()?.takeIf { it.viewers == 1 }?.relayBitrate ?: NOMINAL_BITRATE
    }
    fun requestKeyFrame() = onKeyFrame()

    @Synchronized
    fun subscribe(disconnect: () -> Unit): Subscription {
        check(!closed) { "Screen projection stopped" }
        check(subscriberCount < MAX_VIEWERS) { "Too many video viewers" }
        return Subscription(disconnect).also {
            clients.add(it)
            onActivity()
            onKeyFrame()
        }
    }

    @Synchronized
    fun publish(frame: VideoFrame) {
        clients.forEach { it.offer(frame) }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        disconnectAll()
    }

    @Synchronized
    fun disconnectAll() {
        clients.toList().forEach { it.disconnect(); it.close() }
    }

    inner class Subscription internal constructor(internal val disconnect: () -> Unit) : Closeable {
        internal var relayBitrate: Int = NOMINAL_BITRATE
            private set

        internal fun setRelayBitrate(bps: Int) = synchronized(this@VideoStream) {
            if (!closed && (bps == NOMINAL_BITRATE || bps == 420_000 || bps == 260_000 || bps == 180_000)) {
                relayBitrate = bps
            }
        }
        private val queue = ArrayBlockingQueue<VideoFrame>(3)
        private var waitingForKey = true
        private var generation = -1L
        internal var viewers = 1
            private set
        @Volatile var closed = false
            private set

        internal fun offer(frame: VideoFrame) {
            if (closed) return
            if (generation != frame.generation) {
                queue.clear()
                waitingForKey = true
                generation = frame.generation
            }
            if (waitingForKey && !frame.keyFrame) return
            if (!queue.offer(frame)) {
                queue.clear()
                waitingForKey = true
                onKeyFrame()
                if (!frame.keyFrame) return
                queue.offer(frame)
            }
            waitingForKey = false
        }

        fun next(): VideoFrame? = queue.poll(500, TimeUnit.MILLISECONDS)

        /** Multiplexed transports share a queue but each remote viewer needs credit. */
        fun setViewers(count: Int): Boolean = synchronized(this@VideoStream) {
            if (closed || count < 1 || subscriberCount - viewers + count > MAX_VIEWERS) return false
            viewers = count
            true
        }

        /** An expired AU breaks prediction just like queue overflow. */
        fun discardPendingFrames() {
            synchronized(this@VideoStream) {
                if (closed) return
                queue.clear()
                waitingForKey = true
                onKeyFrame()
            }
        }

        override fun close() {
            synchronized(this@VideoStream) {
                if (closed) return
                closed = true
                queue.clear()
                clients.remove(this)
                onActivity()
            }
        }
    }

    companion object {
        internal const val NOMINAL_BITRATE = 700_000
        private const val MAX_VIEWERS = 8
    }
}

/** MediaCodec normally emits Annex B; some implementations emit length-prefixed NAL units. */
object AvcAccessUnit {
    fun annexB(data: ByteArray): ByteArray {
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || data[2] == 0.toByte() && data[3] == 1.toByte())) return data
        val output = java.io.ByteArrayOutputStream(data.size)
        var offset = 0
        while (offset + 4 <= data.size) {
            val length = ((data[offset].toInt() and 255) shl 24) or
                ((data[offset + 1].toInt() and 255) shl 16) or
                ((data[offset + 2].toInt() and 255) shl 8) or (data[offset + 3].toInt() and 255)
            require(length > 0 && length <= data.size - offset - 4) { "Invalid AVC NAL length" }
            output.write(byteArrayOf(0, 0, 0, 1))
            output.write(data, offset + 4, length)
            offset += 4 + length
        }
        require(offset == data.size) { "Incomplete AVC access unit" }
        return output.toByteArray()
    }

    fun codec(parameterSets: ByteArray): String {
        for (i in 0 until parameterSets.size - 6) {
            val start = when {
                parameterSets[i] != 0.toByte() || parameterSets[i + 1] != 0.toByte() -> continue
                parameterSets[i + 2] == 1.toByte() -> i + 3
                parameterSets[i + 2] == 0.toByte() && parameterSets[i + 3] == 1.toByte() -> i + 4
                else -> continue
            }
            if (start + 3 < parameterSets.size && parameterSets[start].toInt() and 31 == 7) {
                return "avc1." + (1..3).joinToString("") { "%02x".format(parameterSets[start + it].toInt() and 255) }
            }
        }
        error("AVC encoder did not provide an SPS")
    }
}
