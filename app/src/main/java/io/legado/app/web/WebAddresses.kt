package io.legado.app.web

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * 为 Web 服务选择实际绑定的本机 IPv4 地址。
 * 只使用系统确认的非 VPN Wi-Fi/以太网私有地址，没有符合条件的地址或查询失败时回退到本机回环地址。
 */
internal object WebAddresses {

    const val LOOPBACK = "127.0.0.1"

    fun listenAddress(connectivityManager: ConnectivityManager?): String {
        connectivityManager ?: return LOOPBACK
        return try {
            val active = connectivityManager.activeNetwork
            if (active != null) {
                lanAddress(connectivityManager, active)?.let { return it }
            }
            connectivityManager.allNetworks
                .mapNotNull { network -> lanAddress(connectivityManager, network) }
                .firstOrNull()
                ?: LOOPBACK
        } catch (e: Exception) {
            LOOPBACK
        }
    }

    private fun lanAddress(connectivityManager: ConnectivityManager, network: Network): String? {
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        ) return null
        return connectivityManager.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }
}
