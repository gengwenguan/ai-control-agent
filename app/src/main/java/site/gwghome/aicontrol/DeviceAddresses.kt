package site.gwghome.aicontrol

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale

/** Returns LAN IPv4 URLs and global IPv6 URLs from active interfaces. */
internal fun localDeviceUrls(): Pair<List<String>, List<String>> = runCatching {
    val interfaces = NetworkInterface.getNetworkInterfaces()
        ?: return@runCatching emptyList<String>() to emptyList<String>()
    val networks = Collections.list(interfaces)
        .filter { network -> runCatching { network.isUp && !network.isLoopback }.getOrDefault(false) }
        .sortedWith(compareBy({ lanInterfacePriority(it.name) }, { it.name }))
    val lan = networks.filter { isLanInterface(it.name) }
        .flatMap { Collections.list(it.inetAddresses) }
        .filterIsInstance<Inet4Address>()
        .filter(::isLanIpv4)
        .map(::controlUrl)
        .distinct()
    val ipv6 = networks.flatMap { Collections.list(it.inetAddresses) }
        .filterIsInstance<Inet6Address>()
        .filter(::isGlobalIpv6)
        .map(::controlUrl)
        .distinct()
    lan to ipv6
}.getOrDefault(emptyList<String>() to emptyList<String>())

private fun isLanInterface(name: String): Boolean {
    val normalized = name.lowercase(Locale.US)
    return normalized.startsWith("wlan") ||
        normalized.startsWith("wifi") ||
        normalized.startsWith("eth") ||
        normalized.startsWith("en")
}

private fun lanInterfacePriority(name: String): Int {
    val normalized = name.lowercase(Locale.US)
    return when {
        normalized.startsWith("wlan") || normalized.startsWith("wifi") -> 0
        normalized.startsWith("eth") || normalized.startsWith("en") -> 1
        else -> 2
    }
}

internal fun isLanIpv4(address: Inet4Address): Boolean {
    if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isMulticastAddress) {
        return false
    }
    if (address.isSiteLocalAddress) return true
    val octets = address.address
    return (octets[0].toInt() and 0xff) == 100 &&
        (octets[1].toInt() and 0xff) in 64..127
}

/** Currently allocated global-unicast IPv6 space; local, ULA and multicast addresses are excluded. */
internal fun isGlobalIpv6(address: Inet6Address): Boolean =
    (address.address[0].toInt() and 0xe0) == 0x20

internal fun controlUrl(address: InetAddress): String {
    val host = requireNotNull(address.hostAddress).substringBefore('%')
    return "http://${if (address is Inet6Address) "[$host]" else host}:9080"
}
