package site.gwghome.aicontrol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress
import java.net.Inet6Address
import java.net.URI

class LanAddressTest {
    @Test
    fun acceptsPrivateAndSharedWifiIpv4Ranges() {
        assertTrue(isLanIpv4(ipv4("10.1.2.3")))
        assertTrue(isLanIpv4(ipv4("172.16.1.2")))
        assertTrue(isLanIpv4(ipv4("192.168.1.2")))
        assertTrue(isLanIpv4(ipv4("100.64.0.1")))
        assertTrue(isLanIpv4(ipv4("100.127.255.254")))
    }

    @Test
    fun rejectsLoopbackLinkLocalPublicAndOutsideSharedRange() {
        assertFalse(isLanIpv4(ipv4("127.0.0.1")))
        assertFalse(isLanIpv4(ipv4("169.254.1.2")))
        assertFalse(isLanIpv4(ipv4("8.8.8.8")))
        assertFalse(isLanIpv4(ipv4("100.63.255.255")))
        assertFalse(isLanIpv4(ipv4("100.128.0.1")))
    }

    @Test
    fun acceptsGlobalUnicastIpv6AndRejectsLocalAddressTypes() {
        assertTrue(isGlobalIpv6(ipv6("2001:db8::1")))
        assertTrue(isGlobalIpv6(ipv6("3fff::1")))
        for (value in listOf("::", "::1", "fe80::1", "fec0::1", "fc00::1", "fd00::1", "ff02::1", "4000::1")) {
            assertFalse(value, isGlobalIpv6(ipv6(value)))
        }
    }

    @Test
    fun ipv6ControlAndGuideUrlsParseWithoutChangingTheAddress() {
        val address = ipv6("2001:db8::1")
        val origin = controlUrl(address)
        for (path in listOf("", "/api/v1/guide")) {
            val uri = URI(origin + path).parseServerAuthority()
            assertEquals("http", uri.scheme)
            assertEquals(9080, uri.port)
            assertEquals(path, uri.path)
            assertArrayEquals(address.address, InetAddress.getByName(uri.host).address)
        }
        assertEquals("http://192.168.1.2:9080", controlUrl(ipv4("192.168.1.2")))
    }

    @Test
    fun globalIpv6UrlOmitsInterfaceScopeIdentifiers() {
        val address = Inet6Address.getByAddress(null, ipv6("2001:db8::2").address, 42)
        assertTrue(requireNotNull(address.hostAddress).contains("%42"))
        val uri = URI(controlUrl(address)).parseServerAuthority()
        assertFalse(uri.rawAuthority.contains("%"))
        assertArrayEquals(address.address, InetAddress.getByName(uri.host).address)
    }

    private fun ipv4(value: String) = InetAddress.getByName(value) as java.net.Inet4Address
    private fun ipv6(value: String) = InetAddress.getByName(value) as Inet6Address
}
