package site.gwghome.aicontrol.capture

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Process
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** The record and codec belong to one worker; socket writes never block this worker. */
@TargetApi(29)
class PlaybackAudioEncoder(
    private val projection: MediaProjection,
    private val generation: Long,
    private val onPacket: (AudioPacket) -> Unit,
    private val onError: (Exception) -> Unit,
) : Closeable {
    private val stopped = AtomicBoolean(false)
    private val worker = Thread(::capture, "playback-audio-encoder")
    @Volatile private var recorder: AudioRecord? = null

    init { worker.start() }

    @SuppressLint("MissingPermission")
    private fun createRecorder(projection: MediaProjection): AudioRecord {
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid()).build()
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "Playback recording format unavailable" }
        return AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(config)
            .setBufferSizeInBytes(maxOf(minimum, PCM_BYTES * 5)).build()
    }

    private fun capture() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var codec: MediaCodec? = null
        var record: AudioRecord? = null
        try {
            val format = opusFormat()
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            record = createRecorder(projection)
            recorder = record
            if (stopped.get()) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Playback recording failed" }
            val pcm = ByteArray(PCM_BYTES)
            val timestamp = AudioTimestamp()
            val info = MediaCodec.BufferInfo()
            var framesRead = 0L
            while (!stopped.get()) {
                val input = codec.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    var size = 0
                    while (size < pcm.size && !stopped.get()) {
                        val read = record.read(pcm, size, pcm.size - size, AudioRecord.READ_BLOCKING)
                        check(read > 0) { "Playback recording stopped ($read)" }
                        size += read
                    }
                    if (stopped.get()) break
                    // AudioRecord framePosition and nanoTime use the same monotonic clock as video.
                    val pts = if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                        timestamp.nanoTime / 1_000 + (framesRead - timestamp.framePosition) * 1_000_000 / SAMPLE_RATE
                    } else System.nanoTime() / 1_000 - size / 4 * 1_000_000L / SAMPLE_RATE
                    framesRead += size / 4
                    requireNotNull(codec.getInputBuffer(input)).apply { clear(); put(pcm, 0, size) }
                    codec.queueInputBuffer(input, 0, size, pts, 0)
                }
                while (!stopped.get()) {
                    val output = codec.dequeueOutputBuffer(info, 0)
                    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (output < 0) break
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val buffer = requireNotNull(codec.getOutputBuffer(output))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            onPacket(AudioPacket(generation, info.presentationTimeUs,
                                ByteArray(info.size).also { buffer.get(it) }))
                        }
                    } finally { codec.releaseOutputBuffer(output, false) }
                }
            }
        } catch (error: Exception) {
            if (!stopped.get()) onError(error)
        } finally {
            recorder = null
            runCatching { record?.stop() }
            record?.release()
            runCatching { codec?.stop() }
            codec?.release()
        }
    }

    override fun close() {
        stopped.set(true)
        runCatching { recorder?.stop() } // Unblock a read before waiting for resource release.
        worker.join(1_000)
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        private const val PCM_BYTES = 960 * CHANNELS * 2 // 20 ms PCM16.
        private fun opusFormat() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS,
            SAMPLE_RATE, CHANNELS).apply { setInteger(MediaFormat.KEY_BIT_RATE, 96_000) }
        fun supported(): Boolean = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(opusFormat()) != null
        }.getOrDefault(false)
    }
}
