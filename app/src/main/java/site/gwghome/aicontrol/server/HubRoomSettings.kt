package site.gwghome.aicontrol.server

import android.content.Context
import java.net.URI
import java.net.URLDecoder

internal data class PairingPayload(
    val address: String? = null,
    val room: String? = null,
    val token: String? = null,
    val controlOrigin: String? = null,
    val controllerToken: String? = null,
)

internal class HubRoomSettings private constructor(
    val address: String,
    val room: String,
    val token: String,
    val controlOrigin: String,
    val controllerToken: String,
) {
    // The controller's HTTPS address is only used for sharing the room URL.
    fun sameAs(other: HubRoomSettings) =
        address == other.address && room == other.room && token == other.token

    val roomStatusUrl: String?
        get() = controlOrigin.takeIf { it.isNotEmpty() }?.let { "$it/api/v1/remote-control/rooms/$room/status" }

    val controlUrl: String?
        get() = if (controlOrigin.isEmpty() || controllerToken.isEmpty()) null
            else "$controlOrigin/phone-control?room=$room#token=$controllerToken"

    fun retainedControllerToken(address: String, room: String, controlOrigin: String): String =
        controllerToken.takeIf {
            this.address == address.trim() && this.room == room.trim() &&
                this.controlOrigin == parseControlOrigin(controlOrigin)
        }.orEmpty()

    fun save(context: Context) {
        preferences(context).edit()
            .putString("address", address)
            .putString("room", room)
            .putString("token", token)
            .putString("control_origin", controlOrigin)
            .putString("controller_token", controllerToken)
            .apply()
    }

    companion object {
        private val ROOM = Regex("[A-Za-z0-9_-]{1,64}")
        private val TOKEN = Regex("[A-Fa-f0-9]{64}")
        private val JSON_STRING_PAIR = Regex(""""((?:\\.|[^"\\])*)"\s*:\s*"((?:\\.|[^"\\])*)"""")

        private fun unescapeJson(value: String): String = buildString(value.length) {
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '\\' && i + 1 < value.length) {
                    val next = value[++i]
                    when (next) {
                        '"', '\\', '/' -> append(next)
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        else -> append(next)
                    }
                } else {
                    append(c)
                }
                i++
            }
        }

        private fun parseQueryPairs(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            return raw.split('&').mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val k = runCatching { URLDecoder.decode(part.substring(0, idx), "UTF-8") }.getOrNull()
                    ?: return@mapNotNull null
                val v = runCatching { URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrNull()
                    ?: return@mapNotNull null
                k to v
            }.toMap()
        }

        /**
         * Pure-Kotlin parser for Wave 2 `#remotePhonePairingBundle` JSON or `/phone-control` share URLs.
         * Intentionally avoids `org.json` so JVM unit tests run without extra test dependencies.
         */
        fun parsePairingPayload(raw: String): PairingPayload? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                val fields = mutableMapOf<String, String>()
                JSON_STRING_PAIR.findAll(trimmed).forEach { match ->
                    fields[unescapeJson(match.groupValues[1])] = unescapeJson(match.groupValues[2]).trim()
                }
                val address = fields["address"]?.takeIf { it.isNotEmpty() }
                val room = (fields["room"] ?: fields["roomId"])?.takeIf { it.isNotEmpty() }
                val token = (fields["token"] ?: fields["deviceToken"])?.takeIf { it.isNotEmpty() }
                val origin = (fields["hubUrl"] ?: fields["controlOrigin"])?.takeIf { it.isNotEmpty() }
                val controllerToken = fields["controllerToken"]?.takeIf { it.isNotEmpty() }
                if (address == null && room == null && token == null &&
                    origin == null && controllerToken == null
                ) return null
                return PairingPayload(address, room, token, origin, controllerToken)
            }
            if (trimmed.startsWith("https://", ignoreCase = true)) {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                val host = uri.host ?: return null
                val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
                val origin = "https://$hostPart${if (uri.port > 0) ":${uri.port}" else ""}"
                val query = parseQueryPairs(uri.rawQuery)
                val fragment = parseQueryPairs(uri.rawFragment)
                val room = (query["room"] ?: fragment["room"])?.takeIf { it.isNotEmpty() }
                val controllerToken = (fragment["token"] ?: query["token"]
                    ?: fragment["controllerToken"] ?: query["controllerToken"])?.takeIf { it.isNotEmpty() }
                val address = (query["address"] ?: fragment["address"])?.takeIf { it.isNotEmpty() }
                val deviceToken = (query["deviceToken"] ?: fragment["deviceToken"])?.takeIf { it.isNotEmpty() }
                if (room == null && controllerToken == null) return null
                return PairingPayload(address, room, deviceToken, origin, controllerToken)
            }
            return null
        }

        fun parseControlOrigin(value: String): String? {
            val origin = value.trim()
            if (origin.isEmpty()) return ""
            val uri = runCatching { URI(origin) }.getOrNull() ?: return null
            if (uri.scheme != "https" || uri.host.isNullOrEmpty() ||
                (uri.port != -1 && uri.port !in 1..65535) || uri.rawUserInfo != null ||
                uri.rawQuery != null || uri.rawFragment != null || (uri.rawPath != "" && uri.rawPath != "/")
            ) return null
            return uri.toASCIIString().removeSuffix("/")
        }

        fun parse(address: String, room: String, token: String, controlOrigin: String = "",
                  controllerToken: String = ""): HubRoomSettings? {
            if (invalidField(address, room, token, controlOrigin, controllerToken) != null) return null
            return HubRoomSettings(URI(address.trim()).toASCIIString(), room.trim(), token.trim(),
                requireNotNull(parseControlOrigin(controlOrigin)), controllerToken.trim())
        }

        fun invalidField(address: String, room: String, token: String, controlOrigin: String = "",
                         controllerToken: String = ""): Field? {
            val uri = runCatching { URI(address.trim()) }.getOrNull()
            if (uri == null || uri.scheme != "moqt" || uri.host.isNullOrEmpty() || uri.port !in 1..65535 ||
                uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
                (uri.rawPath.isNotEmpty() && uri.rawPath != "/")) return Field.ADDRESS
            if (!ROOM.matches(room.trim())) return Field.ROOM
            if (!TOKEN.matches(token.trim())) return Field.TOKEN
            val origin = parseControlOrigin(controlOrigin)
            if (origin == null || (controllerToken.isNotBlank() && origin.isEmpty())) return Field.CONTROL_ORIGIN
            if (controllerToken.isNotBlank() && !TOKEN.matches(controllerToken.trim())) return Field.CONTROLLER_TOKEN
            return null
        }

        fun load(context: Context): HubRoomSettings? = preferences(context).let {
            parse(it.getString("address", "").orEmpty(), it.getString("room", "").orEmpty(),
                it.getString("token", "").orEmpty(), it.getString("control_origin", "").orEmpty(),
                it.getString("controller_token", "").orEmpty())
        }

        fun clear(context: Context) {
            preferences(context).edit().clear().apply()
        }

        private fun preferences(context: Context) = context.getSharedPreferences("hub_room", Context.MODE_PRIVATE)
    }

    enum class Field { ADDRESS, ROOM, TOKEN, CONTROL_ORIGIN, CONTROLLER_TOKEN }
}
