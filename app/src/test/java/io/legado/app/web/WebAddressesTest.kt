package io.legado.app.web

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import java.net.InetAddress

class WebAddressesTest {

    @Test
    fun `current Wi-Fi network address is kept when it qualifies`() {
        val wifi = network()
        val ethernet = network()
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi, ethernet),
            capabilities = mapOf(
                wifi to capabilities(notVpn = true, wifi = true),
                ethernet to capabilities(notVpn = true, ethernet = true),
            ),
            links = mapOf(
                wifi to linkProperties("192.168.1.20"),
                ethernet to linkProperties("10.0.0.8"),
            ),
        )
        assertEquals("192.168.1.20", WebAddresses.listenAddress(manager))
    }

    @Test
    fun `non-VPN Wi-Fi private address is selected while VPN is active`() {
        val vpn = network()
        val wifi = network()
        val manager = connectivityManager(
            active = vpn,
            networks = arrayOf(vpn, wifi),
            capabilities = mapOf(
                vpn to capabilities(notVpn = false),
                wifi to capabilities(notVpn = true, wifi = true),
            ),
            links = mapOf(
                wifi to linkProperties("203.0.113.5", "192.168.1.20"),
            ),
        )
        assertEquals("192.168.1.20", WebAddresses.listenAddress(manager))
    }

    @Test
    fun `non-VPN ethernet private address is accepted`() {
        val ethernet = network()
        val manager = connectivityManager(
            active = ethernet,
            networks = arrayOf(ethernet),
            capabilities = mapOf(ethernet to capabilities(notVpn = true, ethernet = true)),
            links = mapOf(ethernet to linkProperties("10.0.0.8")),
        )
        assertEquals("10.0.0.8", WebAddresses.listenAddress(manager))
    }

    @Test
    fun `VPN only network falls back to loopback`() {
        val vpn = network()
        val manager = connectivityManager(
            active = vpn,
            networks = arrayOf(vpn),
            capabilities = mapOf(vpn to capabilities(notVpn = false)),
        )
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(manager))
    }

    @Test
    fun `USB tethering only falls back to loopback`() {
        val usb = network()
        val manager = connectivityManager(
            active = usb,
            networks = arrayOf(usb),
            capabilities = mapOf(usb to capabilities(notVpn = true)),
            links = mapOf(usb to linkProperties("192.168.42.129")),
        )
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(manager))
    }

    @Test
    fun `hotspot only falls back to loopback`() {
        val hotspot = network()
        val manager = connectivityManager(
            active = hotspot,
            networks = arrayOf(hotspot),
            capabilities = mapOf(hotspot to capabilities(notVpn = true)),
            links = mapOf(hotspot to linkProperties("192.168.43.1")),
        )
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(manager))
    }

    @Test
    fun `public Wi-Fi address falls back to loopback`() {
        val wifi = network()
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("203.0.113.5")),
        )
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(manager))
    }

    @Test
    fun `network query failure falls back to loopback`() {
        val manager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(manager.activeNetwork).thenThrow(SecurityException("permission denied"))
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(manager))
    }

    @Test
    fun `all networks query failure falls back to loopback`() {
        val manager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(manager.activeNetwork).thenReturn(null)
        Mockito.`when`(manager.allNetworks).thenThrow(RuntimeException("network service unavailable"))
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(manager))
    }

    @Test
    fun `missing connectivity manager falls back to loopback`() {
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.listenAddress(null))
    }

    private fun network() = Mockito.mock(Network::class.java)

    private fun capabilities(
        notVpn: Boolean,
        wifi: Boolean = false,
        ethernet: Boolean = false,
    ): NetworkCapabilities {
        val capabilities = Mockito.mock(NetworkCapabilities::class.java)
        Mockito.`when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
            .thenReturn(notVpn)
        Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            .thenReturn(wifi)
        Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            .thenReturn(ethernet)
        return capabilities
    }

    private fun linkProperties(vararg addresses: String): LinkProperties {
        val linkProperties = Mockito.mock(LinkProperties::class.java)
        val linkAddresses = addresses.map { address ->
            val linkAddress = Mockito.mock(LinkAddress::class.java)
            Mockito.`when`(linkAddress.address).thenReturn(InetAddress.getByName(address))
            linkAddress
        }
        Mockito.`when`(linkProperties.linkAddresses).thenReturn(linkAddresses)
        return linkProperties
    }

    private fun connectivityManager(
        active: Network?,
        networks: Array<Network>,
        capabilities: Map<Network, NetworkCapabilities?>,
        links: Map<Network, LinkProperties?> = emptyMap(),
    ): ConnectivityManager {
        val manager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(manager.activeNetwork).thenReturn(active)
        Mockito.`when`(manager.allNetworks).thenReturn(networks)
        capabilities.forEach { (network, capabilities) ->
            Mockito.`when`(manager.getNetworkCapabilities(network)).thenReturn(capabilities)
        }
        links.forEach { (network, linkProperties) ->
            Mockito.`when`(manager.getLinkProperties(network)).thenReturn(linkProperties)
        }
        return manager
    }
}
