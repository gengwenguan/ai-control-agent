package site.gwghome.aicontrol.server

import android.content.Context
import java.net.URI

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
