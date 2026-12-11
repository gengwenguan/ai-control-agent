package site.gwghome.aicontrol.server

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Bounded private storage, independent of the media/control transport. */
internal class WebDiagnostics(private val directory: File) {
    private val fields = setOf(
        "instanceId", "version", "versionCode", "attemptId", "peerId", "transport", "mode",
        "phase", "reason", "detail", "code", "retryable", "seq", "commandType", "source", "stage", "stageMs", "errorName",
        "received", "decoded", "drawn", "acknowledged", "bytes", "lastTimestampUs", "lastFrameAgeMs",
        "decodeQueueSize", "width", "height", "rttMs", "pendingActions",
        "feedbackSeq", "feedbackTimestampUs", "feedbackAgeMs",
        "at", "elapsedMs", "kind", "hidden", "online", "lastSent", "consumed", "pending", "progressWaitMs",
    )
    private val identifier = Regex("[a-zA-Z0-9._-]{1,96}")
    private val url = Regex("(?:https?|wss?)://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val credential = Regex("(?:ticket|token|authorization)\\s*[:=]\\s*\\S+", RegexOption.IGNORE_CASE)

    @Synchronized
    fun accept(body: JSONObject, instanceId: String, version: String): JSONObject {
        val batchId = body.optString("batchId")
        val sessionId = body.optString("sessionId")
        require(identifier.matches(batchId) && identifier.matches(sessionId)) { "invalid diagnostic identifier" }
        require(body.toString().toByteArray(Charsets.UTF_8).size <= MAX_BATCH_BYTES) { "diagnostic batch too large" }
        val input = body.optJSONArray("events") ?: throw IllegalArgumentException("diagnostic events required")
        require(input.length() <= 40) { "too many diagnostic events" }
        prune()
        val target = File(directory, "web-$batchId.json")
        if (!target.exists()) {
            val events = JSONArray()
            for (index in 0 until input.length()) {
                events.put(filter(input.optJSONObject(index) ?: throw IllegalArgumentException("invalid diagnostic event")))
            }
            val environment = body.optJSONObject("environment")
            val stored = JSONObject().put("batchId", batchId).put("sessionId", sessionId)
                .put("createdAt", body.optLong("createdAt")).put("receivedAt", System.currentTimeMillis())
                .put("receiverInstanceId", instanceId).put("receiverVersion", version)
                .put("environment", JSONObject().put("browser", clean(environment?.optString("browser") ?: ""))
                    .put("mobile", environment?.optBoolean("mobile") ?: false))
                .put("events", events).put("summary", filter(body.optJSONObject("summary") ?: JSONObject()))
            write(target, stored)
        }
        return JSONObject().put("accepted", true).put("batchId", batchId)
    }

    @Synchronized
    fun closed(event: JSONObject, instanceId: String, version: String) {
        prune()
        val id = event.optString("id")
        if (!identifier.matches(id)) return
        write(File(directory, "native-${java.util.UUID.randomUUID()}.json"),
            JSONObject().put("peerId", id).put("instanceId", instanceId).put("version", version)
                .put("receivedAt", System.currentTimeMillis()).put("reason", clean(event.optString("reason")))
                .put("detail", clean(event.optString("detail"))).put("video", filter(event.optJSONObject("video") ?: JSONObject())))
    }

    @Synchronized
    fun query(sessionId: String?, peerId: String?): JSONObject {
        require(sessionId == null || identifier.matches(sessionId)) { "invalid diagnostic identifier" }
        require(peerId == null || identifier.matches(peerId)) { "invalid peer identifier" }
        prune()
        val batches = files().mapNotNull { file ->
            runCatching { JSONObject(file.readText()) }.getOrNull()
        }
        val web = batches.filter { it.has("batchId") && (sessionId == null || it.optString("sessionId") == sessionId) }
        val peers = mutableSetOf<String>()
        if (peerId != null) peers.add(peerId)
        for (batch in web) {
            val events = batch.getJSONArray("events")
            for (index in 0 until events.length()) events.getJSONObject(index).optString("peerId").takeIf { it.isNotEmpty() }?.let(peers::add)
            batch.getJSONObject("summary").optString("peerId").takeIf { it.isNotEmpty() }?.let(peers::add)
        }
        val native = batches.filter { !it.has("batchId") &&
            (peerId?.let { id -> it.optString("peerId") == id } ?: (sessionId == null || it.optString("peerId") in peers)) }
        return JSONObject().put("batches", JSONArray(web.takeLast(32)))
            .put("native", JSONArray(native.takeLast(32))).put("retentionHours", 48)
    }

    private fun clean(value: String): String = credential.replace(url.replace(value, "[url]"), "[credential]").take(256)

    private fun filter(input: JSONObject): JSONObject = JSONObject().apply {
        for (key in input.keys()) {
            if (key !in fields) continue
            when (val value = input.opt(key)) {
                is String -> put(key, clean(value))
                is Boolean -> put(key, value)
                is Number -> if (value.toDouble().isFinite()) put(key, value)
            }
        }
    }

    private fun files(): List<File> = directory.listFiles()?.filter { it.extension == "json" }
        ?.sortedBy { it.lastModified() } ?: emptyList()

    private fun write(target: File, body: JSONObject) {
        check(directory.isDirectory || directory.mkdirs()) { "diagnostic storage unavailable" }
        val temporary = File(directory, target.name + ".tmp")
        try {
            temporary.writeText(body.toString())
            check(temporary.renameTo(target)) { "diagnostic write failed" }
        } finally { temporary.delete() }
        prune()
    }

    private fun prune() {
        val records = files().toMutableList()
        var bytes = records.sumOf { it.length() }
        while (records.isNotEmpty() && (records.size > 256 || bytes > 2 * 1024 * 1024 ||
                System.currentTimeMillis() - records.first().lastModified() > 48 * 60 * 60 * 1000L)) {
            val oldest = records.removeAt(0)
            bytes -= oldest.length()
            oldest.delete()
        }
    }

    companion object {
        const val PATH = "/api/v1/diagnostics/web"
        const val MAX_BATCH_BYTES = 16 * 1024
    }
}
