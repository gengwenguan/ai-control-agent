package site.gwghome.aicontrol.server

import android.util.Log
import site.gwghome.aicontrol.BuildConfig

internal object MoqNative {
    val loaded = BuildConfig.MOQ_ENABLED && try {
        System.loadLibrary("ai_control_moq")
        true
    } catch (error: LinkageError) {
        Log.w("ScreenMoQ", "Cannot load MoQ library", error)
        false
    }

    external fun start(domain: String, id: String, port: Int, chain: Array<ByteArray>, key: ByteArray): Long
    external fun startHub(address: String, room: String, token: String, roots: String, instance: String, audio: Boolean): Long
    external fun updateTls(handle: Long, chain: Array<ByteArray>, key: ByteArray): Boolean
    external fun stop(handle: Long)
    external fun alive(handle: Long): Boolean
    external fun issue(handle: Long, secret: String, id: String, audio: Boolean): Boolean
    external fun pollEvent(handle: Long): String?
    external fun publish(handle: Long, packet: ByteArray): Boolean
    external fun publishAudio(handle: Long, timestampUs: Long, packet: ByteArray)
    external fun result(handle: Long, peer: String, data: ByteArray): Boolean
    external fun snapshot(handle: Long, peer: String, seq: Long, metadata: ByteArray, jpeg: ByteArray): Boolean
    external fun allowVideo(handle: Long, peer: String): Boolean
    external fun closePeer(handle: Long, peer: String)
}
