package site.gwghome.aicontrol.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HubRoomSettingsTest {
    private val deviceAddress = "moqt://device.example.com:4443/"
    private val room = "phone-02"
    private val deviceToken = "a".repeat(64)

    @Test
    fun roomStatusUrlUsesTheControllerOriginAndRoomWithoutCredentials() {
        val settings = requireNotNull(HubRoomSettings.parse(
            deviceAddress, room, deviceToken, " https://control.example.com:8443/ ",
        ))

        assertEquals("https://control.example.com:8443/api/v1/remote-control/rooms/phone-02/status",
            settings.roomStatusUrl)
        assertEquals(deviceAddress, settings.address)
    }

    @Test
    fun existingRoomsCanAddAControllerOriginWithoutChangingTheirConnection() {
        val existing = requireNotNull(HubRoomSettings.parse(deviceAddress, room, deviceToken))
        val updated = requireNotNull(HubRoomSettings.parse(
            deviceAddress, room, deviceToken, "https://[2001:db8::2]/",
        ))

        assertNull(existing.roomStatusUrl)
        assertTrue(existing.sameAs(updated))
        assertEquals("https://[2001:db8::2]/api/v1/remote-control/rooms/phone-02/status",
            updated.roomStatusUrl)
    }

    @Test
    fun sharedOriginRejectsInsecureOrCredentialBearingUrls() {
        val invalidOrigins = listOf(
            deviceAddress,
            "http://control.example.com",
            "https://name:secret@control.example.com",
            "https://control.example.com:65536",
            "https://control.example.com/admin",
            "https://control.example.com/?token=secret",
            "https://control.example.com/#secret",
        )
        for (origin in invalidOrigins) {
            assertNull(origin, HubRoomSettings.parse(deviceAddress, room, deviceToken, origin))
        }
    }

    @Test
    fun sharedLinkUsesTheSeparateControllerTokenInTheFragment() {
        val controllerToken = "B".repeat(64)
        val settings = requireNotNull(HubRoomSettings.parse(
            deviceAddress, room, deviceToken, " https://control.example.com:8443/ ", " $controllerToken ",
        ))
        assertEquals("https://control.example.com:8443/phone-control?room=phone-02#token=$controllerToken",
            settings.controlUrl)
        assertEquals("room=phone-02", java.net.URI(settings.controlUrl).rawQuery)
        assertEquals("token=$controllerToken", java.net.URI(settings.controlUrl).rawFragment)
        assertTrue(settings.sameAs(requireNotNull(HubRoomSettings.parse(deviceAddress, room, deviceToken))))
    }

    @Test
    fun oldConfigurationsStayValidWithoutASharingToken() {
        for (origin in listOf("", "https://control.example.com")) {
            val settings = requireNotNull(HubRoomSettings.parse(deviceAddress, room, deviceToken, origin))
            assertNull(settings.controlUrl)
            assertEquals("", settings.controllerToken)
        }
    }

    @Test
    fun sharingTokenRequiresAnHttpsOriginAndExactHexFormat() {
        assertEquals(HubRoomSettings.Field.CONTROL_ORIGIN,
            HubRoomSettings.invalidField(deviceAddress, room, deviceToken, "", "b".repeat(64)))
        for (token in listOf("b".repeat(63), "b".repeat(65), "g".repeat(64), "b".repeat(63) + "#")) {
            assertEquals(HubRoomSettings.Field.CONTROLLER_TOKEN,
                HubRoomSettings.invalidField(deviceAddress, room, deviceToken, "https://control.example.com", token))
        }
    }

    @Test
    fun savingTheSameRoomPreservesTheControllerToken() {
        val token = "b".repeat(64)
        val settings = requireNotNull(HubRoomSettings.parse(
            deviceAddress, room, deviceToken, "https://control.example.com", token,
        ))
        assertEquals(token, settings.retainedControllerToken(
            " $deviceAddress ", " $room ", " https://control.example.com/ ",
        ))
    }

    @Test
    fun changingAnySharingDestinationDoesNotReuseTheOldToken() {
        val settings = requireNotNull(HubRoomSettings.parse(
            deviceAddress, room, deviceToken, "https://control.example.com", "b".repeat(64),
        ))
        assertEquals("", settings.retainedControllerToken("moqt://other.example.com:4443/", room, settings.controlOrigin))
        assertEquals("", settings.retainedControllerToken(deviceAddress, "another-room", settings.controlOrigin))
        assertEquals("", settings.retainedControllerToken(deviceAddress, room, "https://other.example.com"))
        assertEquals("", settings.retainedControllerToken(deviceAddress, room, ""))
    }
}
