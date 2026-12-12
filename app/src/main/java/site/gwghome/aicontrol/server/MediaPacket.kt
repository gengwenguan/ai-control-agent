package site.gwghome.aicontrol.server

import org.json.JSONObject
import site.gwghome.aicontrol.capture.AudioPacket
import site.gwghome.aicontrol.capture.VideoFrame
import java.nio.ByteBuffer

internal fun VideoFrame.packet(instanceId: String, sequence: Long? = null): ByteArray {
    val header = JSONObject()
        .put("type", "frame").put("version", 1)
        .put("sequence", sequence?.toString())
        .put("instanceId", instanceId)
        .put("generation", generation.toString()).put("screenEpoch", screenEpoch.toString())
        .put("sourceWidth", sourceWidth).put("sourceHeight", sourceHeight)
        .put("width", width).put("height", height)
        .put("codec", codec).put("timestampUs", timestampUs.toString())
        .put("keyFrame", keyFrame)
    return mediaPacket(header, data)
}

internal fun AudioPacket.packet(instanceId: String, sequence: Long? = null): ByteArray = mediaPacket(
    JSONObject().put("type", "audio").put("version", 1)
        .put("sequence", sequence?.toString()).put("instanceId", instanceId)
        .put("generation", generation.toString()).put("timestampUs", timestampUs.toString())
        .put("codec", "opus").put("sampleRate", 48_000).put("channels", 2),
    data,
)

private fun mediaPacket(header: JSONObject, data: ByteArray): ByteArray {
    val bytes = header.toString().toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(4 + bytes.size + data.size).putInt(bytes.size).put(bytes).put(data).array()
}
