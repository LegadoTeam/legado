package io.legado.app.web

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.MainThread
import java.net.Inet4Address

internal data class WebBinding(
    val networkHandle: Long?,
    val address: String,
)

/**
 * 跟踪系统确认的非 VPN Wi-Fi/以太网私有地址，所有方法需在主线程调用。
 * 优先使用当前网络的地址；LAN 回调报告丢失时立即移除，恢复时按网络身份和地址重新确认绑定。
 */
@MainThread
internal class WebAddresses(private val connectivityManager: ConnectivityManager?) {

    companion object {
        const val LOOPBACK = "127.0.0.1"
        private fun loopback() = WebBinding(null, LOOPBACK)
    }

    private class Entry(
        val network: Network,
        val address: String,
        val interfaceName: String?,
    )

    private val entries = linkedMapOf<Long, Entry>()

    fun refresh(): WebBinding {
        val manager = connectivityManager ?: return loopback()
        val networks = try {
            manager.allNetworks
        } catch (e: Exception) {
            // 查询失败时保留已跟踪地址；尚未跟踪任何网络时回退本机
            return current()
        }
        val handles = networks.mapTo(mutableSetOf()) { it.networkHandle }
        entries.keys.retainAll(handles)
        networks.forEach(::update)
        return current()
    }

    fun onAvailable(network: Network): WebBinding {
        update(network)
        return current()
    }

    fun onLinkPropertiesChanged(network: Network): WebBinding {
        update(network)
        return current()
    }

    fun onLost(network: Network): WebBinding {
        entries.remove(network.networkHandle)
        return current()
    }

    fun current(): WebBinding {
        pruneStale()
        val manager = connectivityManager ?: return loopback()
        val activeHandle = try {
            manager.activeNetwork?.networkHandle
        } catch (e: Exception) {
            null
        }
        if (activeHandle != null) {
            entries[activeHandle]?.let { return WebBinding(activeHandle, it.address) }
        }
        val first = entries.entries.firstOrNull() ?: return loopback()
        return WebBinding(first.key, first.value.address)
    }

    private fun update(network: Network) {
        val manager = connectivityManager ?: return
        val capabilities = try {
            manager.getNetworkCapabilities(network)
        } catch (e: Exception) {
            // 查询失败时保留已有条目
            return
        }
        if (capabilities == null || !qualifies(capabilities)) {
            entries.remove(network.networkHandle)
            return
        }
        val linkProperties = try {
            manager.getLinkProperties(network)
        } catch (e: Exception) {
            // 查询失败时保留已有条目
            return
        }
        if (linkProperties == null) return
        val address = linkProperties.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
        if (address != null) {
            val interfaceName = linkProperties.interfaceName
            if (interfaceName != null) {
                // 同一网卡上的新网络替换旧条目，避免同 IP 重连时选中已失效的旧网络
                val iterator = entries.entries.iterator()
                while (iterator.hasNext()) {
                    val item = iterator.next()
                    if (item.key != network.networkHandle && item.value.interfaceName == interfaceName) {
                        iterator.remove()
                    }
                }
            }
            entries[network.networkHandle] = Entry(network, address, interfaceName)
        } else {
            entries.remove(network.networkHandle)
        }
    }

    private fun pruneStale() {
        val manager = connectivityManager ?: return
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val capabilities = try {
                manager.getNetworkCapabilities(entry.network)
            } catch (e: Exception) {
                continue
            }
            if (capabilities == null || !qualifies(capabilities)) {
                iterator.remove()
            }
        }
    }

    private fun qualifies(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
}
