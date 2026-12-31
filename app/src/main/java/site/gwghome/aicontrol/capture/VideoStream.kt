package site.gwghome.aicontrol.capture

import java.io.Closeable
import java.nio.ByteBuffer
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
    fun subscribe(initialBitrate: Int = NOMINAL_BITRATE, disconnect: () -> Unit): Subscription {
        check(!closed) { "Screen projection stopped" }
        check(subscriberCount < MAX_VIEWERS) { "Too many video viewers" }
        val target = if (initialBitrate in ALLOWED_RELAY_BITRATES) initialBitrate else NOMINAL_BITRATE
        return Subscription(target, disconnect).also {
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

    inner class Subscription internal constructor(
        initialBitrate: Int,
        internal val disconnect: () -> Unit,
    ) : Closeable {
        internal var relayBitrate: Int = initialBitrate
            private set

        internal fun setRelayBitrate(bps: Int) = synchronized(this@VideoStream) {
            if (!closed && bps in ALLOWED_RELAY_BITRATES) {
                relayBitrate = bps
            }
        }
        private val queue = ArrayBlockingQueue<VideoFrame>(QUEUE_CAPACITY)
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
        internal const val NOMINAL_BITRATE = 1_500_000
        internal const val RELAY_NOMINAL_BITRATE = 900_000
        internal const val QUEUE_CAPACITY = 6
        private val ALLOWED_RELAY_BITRATES = setOf(
            1_500_000, 900_000, 700_000, 600_000, 480_000, 420_000, 360_000, 260_000, 240_000, 200_000, 180_000,
        )
        private const val MAX_VIEWERS = 8
    }
}

/** MediaCodec normally emits Annex B; some implementations emit length-prefixed NAL units. */
object AvcAccessUnit {
    private val START_CODE_4 = byteArrayOf(0, 0, 0, 1)

    fun copyAccessUnit(buffer: ByteBuffer, prefix: ByteArray = ByteArray(0)): ByteArray {
        val dup = buffer.duplicate()
        val remaining = dup.remaining()
        if (remaining >= 4) {
            val base = dup.position()
            val b0 = dup.get(base)
            val b1 = dup.get(base + 1)
            val b2 = dup.get(base + 2)
            val b3 = dup.get(base + 3)
            val isAnnexB = b0 == 0.toByte() && b1 == 0.toByte() &&
                (b2 == 1.toByte() || (b2 == 0.toByte() && b3 == 1.toByte()))
            if (isAnnexB) {
                val out = ByteArray(prefix.size + remaining)
                if (prefix.isNotEmpty()) {
                    System.arraycopy(prefix, 0, out, 0, prefix.size)
                }
                dup.get(out, prefix.size, remaining)
                return out
            }
        }
        // Length-prefixed AVCC fallback: validate and emit Annex-B directly into one stream.
        val output = java.io.ByteArrayOutputStream(prefix.size + remaining + 16)
        if (prefix.isNotEmpty()) output.write(prefix)
        val scratch = ByteArray(minOf(maxOf(remaining, 1), 16 * 1024))
        val basePos = buffer.position()
        var offset = 0
        while (offset + 4 <= remaining) {
            val length = dup.getInt(basePos + offset)
            require(length > 0 && length <= remaining - offset - 4) { "Invalid AVC NAL length" }
            output.write(START_CODE_4)
            dup.position(basePos + offset + 4)
            var left = length
            while (left > 0) {
                val chunk = minOf(left, scratch.size)
                dup.get(scratch, 0, chunk)
                output.write(scratch, 0, chunk)
                left -= chunk
            }
            offset += 4 + length
        }
        require(offset == remaining) { "Incomplete AVC access unit" }
        return output.toByteArray()
    }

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
