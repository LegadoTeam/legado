package io.legado.app.receiver

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import splitties.systemservices.connectivityManager

/**
 * 监测网络变化
 */
@SuppressLint("ObsoleteSdkInt")
class NetworkChangedListener(
    private val context: Context,
    private val includeDetailedChanges: Boolean = false,
    private val includeLanChanges: Boolean = false,
) {

    var onNetworkChanged: (() -> Unit)? = null

    private val receiver: NetworkChangedReceiver? by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            NetworkChangedReceiver()
        }
        return@lazy null
    }

    private val networkCallback: ConnectivityManager.NetworkCallback? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return@lazy object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged?.invoke()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (includeDetailedChanges) {
                        onNetworkChanged?.invoke()
                    }
                }

                override fun onLost(network: Network) {
                    if (includeDetailedChanges) {
                        onNetworkChanged?.invoke()
                    }
                }
            }
        }
        return@lazy null
    }

    /**
     * 默认网络被 VPN 占用时，继续跟踪底层 Wi-Fi/以太网地址变化。
     */
    private val lanRequest: NetworkRequest by lazy {
        NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
    }

    private val lanNetworkCallback: ConnectivityManager.NetworkCallback? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && includeLanChanges) {
            return@lazy object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged?.invoke()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    onNetworkChanged?.invoke()
                }

                override fun onLost(network: Network) {
                    onNetworkChanged?.invoke()
                }
            }
        }
        return@lazy null
    }

    @SuppressLint("MissingPermission", "UnspecifiedRegisterReceiverFlag")
    fun register() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            networkCallback?.let {
                connectivityManager.registerDefaultNetworkCallback(it)
            }
            lanNetworkCallback?.let {
                connectivityManager.registerNetworkCallback(lanRequest, it)
            }
        } else {
            receiver?.let {
                context.registerReceiver(it, it.filter)
            }
        }
    }

    fun unRegister() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            networkCallback?.let {
                connectivityManager.unregisterNetworkCallback(it)
            }
            lanNetworkCallback?.let {
                connectivityManager.unregisterNetworkCallback(it)
            }
        } else {
            receiver?.let {
                context.unregisterReceiver(it)
            }
        }
    }

    inner class NetworkChangedReceiver : BroadcastReceiver() {

        val filter = IntentFilter().apply {
            @Suppress("DEPRECATION")
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
        }

        override fun onReceive(context: Context, intent: Intent) {
            onNetworkChanged?.invoke()
        }

    }

}
