package io.legado.app.web

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

internal data class WebAddress(
    val url: String,
    val primary: Boolean,
)

/**
 * 枚举 Web 服务可用的本机 IPv4 地址，并选出对外访问的主地址。
 * 主地址优先取系统非 VPN 的 Wi-Fi/以太网地址，其次按网卡名识别 Wi-Fi/以太网私有地址。
 */
internal object WebAddresses {

    const val LOOPBACK = "127.0.0.1"
    const val WILDCARD = "0.0.0.0"

    private val LAN_INTERFACE_PREFIXES = listOf(
        "wlan", "swlan", "eth", "en", "rndis", "usb", "softap", "ap"
    )

    data class Candidate(
        val interfaceName: String,
        val address: String,
        val siteLocal: Boolean,
    )

    fun list(
        connectivityManager: ConnectivityManager?,
        urlOf: (String) -> String,
    ): List<WebAddress> {
        val candidates = interfaceCandidates()
        val preferred = connectivityManager?.let(::preferredAddresses).orEmpty()
        return order(candidates, preferred, urlOf)
    }

    /**
     * 监听 0.0.0.0 时允许的 Host：本机所有 IPv4 地址、127.0.0.1 与 localhost。
     */
    fun allowedHosts(): Set<String> = buildSet {
        add(LOOPBACK)
        add("localhost")
        interfaceCandidates().forEach { add(it.address) }
    }

    internal fun order(
        candidates: List<Candidate>,
        preferredAddresses: List<String> = emptyList(),
        urlOf: (String) -> String = { it },
    ): List<WebAddress> {
        val primary = candidates.firstOrNull { it.address in preferredAddresses }
            ?: candidates.firstOrNull { it.siteLocal && isLanInterface(it.interfaceName) }
        return candidates
            .sortedWith(
                compareBy<Candidate> { it != primary }
                    .thenBy { it.interfaceName }
                    .thenBy { it.address }
            )
            .map { WebAddress(urlOf(it.address), it == primary) }
    }

    internal fun isLanInterface(name: String): Boolean {
        val lower = name.lowercase()
        return LAN_INTERFACE_PREFIXES.any { lower.startsWith(it) }
    }

    private fun interfaceCandidates(): List<Candidate> {
        val result = mutableListOf<Candidate>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (e: Exception) {
            null
        } ?: return result
        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            if (!nif.isUp || nif.isLoopback) continue
            val addresses = nif.inetAddresses ?: continue
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address !is Inet4Address || address.isLoopbackAddress || address.isLinkLocalAddress) {
                    continue
                }
                val hostAddress = address.hostAddress ?: continue
                result.add(Candidate(nif.name, hostAddress, address.isSiteLocalAddress))
            }
        }
        return result
    }

    private fun preferredAddresses(connectivityManager: ConnectivityManager): List<String> {
        return try {
            connectivityManager.allNetworks.mapNotNull { network ->
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                    ?: return@mapNotNull null
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    return@mapNotNull null
                }
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) {
                    return@mapNotNull null
                }
                connectivityManager.getLinkProperties(network)
            }.flatMap { it?.linkAddresses.orEmpty() }
                .map { it.address }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
