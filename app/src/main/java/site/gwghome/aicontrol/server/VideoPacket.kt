package site.gwghome.aicontrol.server

import org.json.JSONObject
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
        .put("keyFrame", keyFrame).toString().toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(4 + header.size + data.size)
        .putInt(header.size).put(header).put(data).array()
}
