package site.gwghome.aicontrol.capture

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

private const val RATE_STATS_TAG = "RelayVideoStats"
private val EMPTY_BYTES = ByteArray(0)

internal data class VideoEncoderProfile(val profile: Int, val level: Int)

internal object ScreenVideoEncoderDefaults {
    const val I_FRAME_INTERVAL_SECONDS = 2
    const val OPERATING_RATE_FPS = 30

    fun candidateProfiles(sdkInt: Int = Build.VERSION.SDK_INT): List<VideoEncoderProfile> =
        if (sdkInt >= 29) {
            listOf(
                VideoEncoderProfile(
                    MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                    MediaCodecInfo.CodecProfileLevel.AVCLevel4,
                ),
                VideoEncoderProfile(
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    MediaCodecInfo.CodecProfileLevel.AVCLevel4,
                ),
            )
        } else {
            // API < 29 has no KEY_MAX_B_FRAMES=0 guarantee; stay on Baseline to prevent reordering.
            listOf(
                VideoEncoderProfile(
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                    MediaCodecInfo.CodecProfileLevel.AVCLevel4,
                ),
            )
        }
}

/** All methods run on the capture thread; a single projection texture serves AVC and AI JPEG. */
internal class ScreenVideoEncoder(
    sourceWidth: Int,
    sourceHeight: Int,
    handler: Handler,
    onFrameAvailable: () -> Unit,
    private val onAccessUnit: (Long, Boolean, String, ByteArray) -> Unit,
    private val onError: (Exception) -> Unit,
    private val initialBitrate: Int = VideoStream.NOMINAL_BITRATE,
) : Closeable {
    private val scale = minOf(1.0, 1280.0 / maxOf(sourceWidth, sourceHeight))
    val width = (((sourceWidth * scale).roundToInt() + 8) / 16 * 16).coerceAtLeast(16)
    val height = (((sourceHeight * scale).roundToInt() + 8) / 16 * 16).coerceAtLeast(16)
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var codecStarted = false
    private val budget = RelayCaptureBudget()
    private var sampleStart = 0L
    private var sampleBytes = 0L
    private var sampleFrames = 0
    private var sampleSkipped = 0
    private var inputSurface: Surface? = null
    private val egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var eglInitialized = false
    private var closed = false
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var pbuffer = EGL14.EGL_NO_SURFACE
    private var currentSurface = EGL14.EGL_NO_SURFACE
    private var texture = 0
    private var program = 0
    private var imageLoc = -1
    private var flipYLoc = -1
    private var transformLoc = -1
    private var positionLoc = -1
    private var uvLoc = -1
    private var surfaceTexture: SurfaceTexture? = null
    private var projectionSurface: Surface? = null
    val surface: Surface get() = requireNotNull(projectionSurface)
    private var hasFrame = false
    private var snapshotBuffer: ByteBuffer? = null
    private var parameterSets = byteArrayOf()
    private var codecName = ""
    private val transform = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f))
    }
    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // Surface input.

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed) return
            try {
                try {
                    val buffer = codec.getOutputBuffer(index) ?: return
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        check(codecName.isNotEmpty()) { "Missing AVC output configuration" }
                        val frameBytes = AvcAccessUnit.copyAccessUnit(
                            buffer,
                            if (key) parameterSets else EMPTY_BYTES,
                        )
                        val size = frameBytes.size
                        budget.encoded(size, android.os.SystemClock.uptimeMillis())
                        sampleBytes += size
                        sampleFrames++
                        onAccessUnit(info.presentationTimeUs, key, codecName, frameBytes)
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            } catch (error: Exception) {
                onError(error)
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (closed) return
            try {
                parameterSets = (0..1).mapNotNull { format.getByteBuffer("csd-$it") }.fold(byteArrayOf()) { all, buffer ->
                    all + AvcAccessUnit.annexB(bytes(buffer))
                }
                codecName = AvcAccessUnit.codec(parameterSets)
            } catch (error: Exception) {
                onError(error)
            }
        }

        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            if (!closed) onError(error)
        }
    }

    init {
        try {
            var configured = false
            var lastError: Exception? = null
            for (candidate in ScreenVideoEncoderDefaults.candidateProfiles()) {
                for (lowLatency in listOf(true, false)) {
                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, initialBitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, ScreenVideoEncoderDefaults.I_FRAME_INTERVAL_SECONDS)
                        setInteger(MediaFormat.KEY_PROFILE, candidate.profile)
                        // ACodec on older Android requires level whenever profile is specified.
                        setInteger(MediaFormat.KEY_LEVEL, candidate.level)
                        if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        if (lowLatency) {
                            setInteger(
                                MediaFormat.KEY_BITRATE_MODE,
                                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                            )
                            if (Build.VERSION.SDK_INT >= 23) {
                                setInteger(MediaFormat.KEY_PRIORITY, 0)
                                setInteger(MediaFormat.KEY_OPERATING_RATE, ScreenVideoEncoderDefaults.OPERATING_RATE_FPS)
                            }
                            if (Build.VERSION.SDK_INT >= 30) {
                                setInteger(MediaFormat.KEY_LATENCY, 1)
                            }
                        }
                    }
                    // API 22 uses the Looper on which this encoder was constructed.
                    if (Build.VERSION.SDK_INT >= 23) codec.setCallback(callback, handler)
                    else codec.setCallback(callback)
                    try {
                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        inputSurface = codec.createInputSurface()
                        codec.start()
                        // Android 14+ VQApply may boost VBR bitrate during configure(); re-assert target immediately.
                        runCatching {
                            codec.setParameters(Bundle().apply {
                                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, initialBitrate)
                            })
                        }
                        codecStarted = true
                        configured = true
                        break
                    } catch (error: Exception) {
                        if (error !is MediaCodec.CodecException &&
                            error !is IllegalArgumentException &&
                            error !is IllegalStateException
                        ) {
                            throw error
                        }
                        lastError = error
                        Log.w(
                            "ScreenVideoEncoder",
                            "AVC profile ${candidate.profile} lowLatency=$lowLatency rejected, trying fallback",
                            error,
                        )
                        inputSurface?.release()
                        inputSurface = null
                        runCatching { codec.reset() }
                    }
                }
                if (configured) break
            }
            if (!configured) throw (lastError ?: IllegalStateException("No supported AVC encoder profile"))
            check(EGL14.eglInitialize(egl, IntArray(2), 0, IntArray(2), 1)) { "EGL initialization failed" }
            eglInitialized = true
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(egl, intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                0x3142, 1, EGL14.EGL_NONE,
            ), 0, configs, 0, 1, count, 0) && count[0] > 0) { "No recordable EGL configuration" }
            val config = requireNotNull(configs[0])
            eglContext = EGL14.eglCreateContext(egl, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "EGL context creation failed" }
            pbuffer = EGL14.eglCreatePbufferSurface(egl, config,
                intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(egl, config, inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            check(pbuffer != EGL14.EGL_NO_SURFACE && window != EGL14.EGL_NO_SURFACE) { "EGL surface creation failed" }
            makeCurrent(pbuffer)
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            texture = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            program = GLES20.glCreateProgram()
            val vertex = shader(GLES20.GL_VERTEX_SHADER,
                "attribute vec2 position; attribute vec2 uv; uniform mat4 transform; uniform float flipY; varying vec2 tex; " +
                    "void main(){gl_Position=vec4(position.x, position.y * flipY, 0., 1.);tex=(transform*vec4(uv,0.,1.)).xy;}")
            val fragment = shader(GLES20.GL_FRAGMENT_SHADER,
                "#extension GL_OES_EGL_image_external : require\nprecision mediump float; " +
                    "uniform samplerExternalOES image; varying vec2 tex; void main(){vec4 c=texture2D(image,tex);gl_FragColor=vec4(c.rgb,1.0);}")
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
            check(linked[0] != 0) { "Video shader linking failed" }
            imageLoc = GLES20.glGetUniformLocation(program, "image")
            flipYLoc = GLES20.glGetUniformLocation(program, "flipY")
            transformLoc = GLES20.glGetUniformLocation(program, "transform")
            positionLoc = GLES20.glGetAttribLocation(program, "position")
            uvLoc = GLES20.glGetAttribLocation(program, "uv")
            surfaceTexture = SurfaceTexture(texture).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({ onFrameAvailable() }, handler)
            }
            projectionSurface = Surface(surfaceTexture)
            makeCurrent(window)
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun acquireFrame() {
        makeCurrent(window)
        surfaceTexture?.updateTexImage()
        surfaceTexture?.getTransformMatrix(transform)
        hasFrame = true
    }

    fun render(timestampNs: Long) {
        if (!hasFrame) return
        makeCurrent(window)
        draw()
        check(EGLExt.eglPresentationTimeANDROID(egl, window, timestampNs))
        check(EGL14.eglSwapBuffers(egl, window)) { "Video surface swap failed" }
    }

    fun snapshot(): Bitmap? {
        if (!hasFrame) return null
        makeCurrent(pbuffer)
        try {
            draw(flipY = -1f)
            val expected = width * height * 4
            val bytes = snapshotBuffer?.takeIf { it.capacity() == expected }
                ?: ByteBuffer.allocateDirect(expected).order(ByteOrder.nativeOrder()).also { snapshotBuffer = it }
            bytes.clear()
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
            bytes.rewind()
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(bytes)
            }
        } finally {
            makeCurrent(window)
        }
    }

    private var appliedBitrate = initialBitrate
    private var rejectedBitrate = 0
    private var retryAt = 0L

    fun admitPicture(target: Int, nowMs: Long): Boolean {
        if (sampleStart == 0L) sampleStart = nowMs
        if (nowMs - sampleStart >= 2_000) {
            if (Log.isLoggable(RATE_STATS_TAG, Log.DEBUG)) {
                Log.d(RATE_STATS_TAG, "target=$target actual=${sampleBytes * 8_000 / (nowMs - sampleStart)} frames=$sampleFrames skipped=$sampleSkipped")
            }
            sampleStart = nowMs
            sampleBytes = 0
            sampleFrames = 0
            sampleSkipped = 0
        }
        val admit = budget.admit(target, nowMs)
        if (!admit) sampleSkipped++
        return admit
    }

    // Runs on the capture thread. An unsupported dynamic parameter must not
    // terminate MediaProjection, restart the codec or discard a reference frame.
    fun updateBitrate(bps: Int, nowMs: Long) {
        if (!codecStarted || bps == appliedBitrate || (bps == rejectedBitrate && nowMs < retryAt)) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            appliedBitrate = bps
            rejectedBitrate = 0
            android.util.Log.i("ScreenVideoRate", "encoder target bps=$bps")
        } catch (_: RuntimeException) {
            rejectedBitrate = bps
            retryAt = nowMs + 5_000
            android.util.Log.w("ScreenVideoRate", "encoder declined target bps=$bps")
        }
    }

    fun requestKeyFrame() {
        if (codecStarted) codec.setParameters(Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        })
    }

    private fun bytes(buffer: ByteBuffer): ByteArray = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }

    private fun makeCurrent(target: android.opengl.EGLSurface) {
        if (currentSurface == target) return
        check(EGL14.eglMakeCurrent(egl, target, target, eglContext)) { "EGL makeCurrent failed" }
        currentSurface = target
    }

    private fun draw(flipY: Float = 1f) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(imageLoc, 0)
        GLES20.glUniform1f(flipYLoc, flipY)
        GLES20.glUniformMatrix4fv(transformLoc, 1, false, transform, 0)
        vertices.position(0)
        GLES20.glVertexAttribPointer(positionLoc, 2, GLES20.GL_FLOAT, false, 16, vertices)
        vertices.position(2)
        GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 16, vertices)
        GLES20.glEnableVertexAttribArray(positionLoc)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun shader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    override fun close() {
        if (closed) return
        closed = true
        surfaceTexture?.setOnFrameAvailableListener(null)
        projectionSurface?.release()
        surfaceTexture?.release()
        projectionSurface = null
        surfaceTexture = null
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            if (pbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(egl, pbuffer, pbuffer, eglContext)
                GLES20.glDeleteProgram(program)
                GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            }
            EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            currentSurface = EGL14.EGL_NO_SURFACE
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, window)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, pbuffer)
            EGL14.eglDestroyContext(egl, eglContext)
        }
        if (eglInitialized) {
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(egl)
            eglInitialized = false
        }
        if (codecStarted) runCatching { codec.stop() }
        codec.release()
        inputSurface?.release()
        codecStarted = false
    }
}
