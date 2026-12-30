package io.legado.app.web

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.mockito.Mockito
import java.net.InetAddress

class WebAddressesTest {

    @Test
    fun `current Wi-Fi network address is kept when it qualifies`() {
        val wifi = network(1)
        val ethernet = network(2)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi, ethernet),
            capabilities = mapOf(
                wifi to capabilities(notVpn = true, wifi = true),
                ethernet to capabilities(notVpn = true, ethernet = true),
            ),
            links = mapOf(
                wifi to linkProperties("192.168.1.20"),
                ethernet to linkProperties("10.0.0.8", interfaceName = "eth0"),
            ),
        )
        assertEquals(
            WebBinding(1L, "192.168.1.20"),
            WebAddresses(manager).refresh(),
        )
    }

    @Test
    fun `non-VPN Wi-Fi private address is selected while VPN is active`() {
        val vpn = network(1)
        val wifi = network(2)
        val manager = connectivityManager(
            active = vpn,
            networks = arrayOf(vpn, wifi),
            capabilities = mapOf(
                vpn to capabilities(notVpn = false),
                wifi to capabilities(notVpn = true, wifi = true),
            ),
            links = mapOf(wifi to linkProperties("203.0.113.5", "192.168.1.20")),
        )
        assertEquals(
            WebBinding(2L, "192.168.1.20"),
            WebAddresses(manager).refresh(),
        )
    }

    @Test
    fun `non-VPN ethernet private address is accepted`() {
        val ethernet = network(3)
        val manager = connectivityManager(
            active = ethernet,
            networks = arrayOf(ethernet),
            capabilities = mapOf(ethernet to capabilities(notVpn = true, ethernet = true)),
            links = mapOf(ethernet to linkProperties("10.0.0.8", interfaceName = "eth0")),
        )
        assertEquals(
            WebBinding(3L, "10.0.0.8"),
            WebAddresses(manager).refresh(),
        )
    }

    @Test
    fun `VPN only network falls back to loopback`() {
        val vpn = network(1)
        val manager = connectivityManager(
            active = vpn,
            networks = arrayOf(vpn),
            capabilities = mapOf(vpn to capabilities(notVpn = false)),
        )
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), WebAddresses(manager).refresh())
    }

    @Test
    fun `USB tethering only falls back to loopback`() {
        val usb = network(4)
        val manager = connectivityManager(
            active = usb,
            networks = arrayOf(usb),
            capabilities = mapOf(usb to capabilities(notVpn = true)),
            links = mapOf(usb to linkProperties("192.168.42.129")),
        )
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), WebAddresses(manager).refresh())
    }

    @Test
    fun `hotspot only falls back to loopback`() {
        val hotspot = network(5)
        val manager = connectivityManager(
            active = hotspot,
            networks = arrayOf(hotspot),
            capabilities = mapOf(hotspot to capabilities(notVpn = true)),
            links = mapOf(hotspot to linkProperties("192.168.43.1")),
        )
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), WebAddresses(manager).refresh())
    }

    @Test
    fun `public Wi-Fi address falls back to loopback`() {
        val wifi = network(6)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("203.0.113.5")),
        )
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), WebAddresses(manager).refresh())
    }

    @Test
    fun `refresh failure with no tracked network falls back to loopback`() {
        val manager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(manager.allNetworks).thenThrow(SecurityException("permission denied"))
        assertEquals(
            WebBinding(null, WebAddresses.LOOPBACK),
            WebAddresses(manager).refresh(),
        )
    }

    @Test
    fun `refresh failure keeps tracked address`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        val failure = RuntimeException("network service unavailable")
        Mockito.`when`(manager.allNetworks).thenThrow(failure)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
    }

    @Test
    fun `capability query failure keeps tracked address`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        val failure = RuntimeException("network service unavailable")
        Mockito.`when`(manager.getNetworkCapabilities(wifi)).thenThrow(failure)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.current())
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.onLinkPropertiesChanged(wifi))
    }

    @Test
    fun `link property query failure keeps tracked address`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        val failure = RuntimeException("link properties unavailable")
        Mockito.`when`(manager.getLinkProperties(wifi)).thenThrow(failure)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.onLinkPropertiesChanged(wifi))
    }

    @Test
    fun `missing link properties keeps tracked address`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        Mockito.`when`(manager.getLinkProperties(wifi)).thenReturn(null)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.onLinkPropertiesChanged(wifi))
    }

    @Test
    fun `link properties without private IPv4 removes binding`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        val publicOnly = linkProperties("203.0.113.5")
        Mockito.`when`(manager.getLinkProperties(wifi)).thenReturn(publicOnly)
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), addresses.onLinkPropertiesChanged(wifi))
    }

    @Test
    fun `missing connectivity manager falls back to loopback`() {
        assertEquals(
            WebBinding(null, WebAddresses.LOOPBACK),
            WebAddresses(null).refresh(),
        )
    }

    @Test
    fun `lost network is removed immediately even if system listing is stale`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        // System capability query still returns the old network; onLost must still clear the binding.
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), addresses.onLost(wifi))
    }

    @Test
    fun `reconnected network with same address keeps new identity`() {
        val wifi = network(1)
        val vpn = network(2)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        val before = addresses.refresh()
        assertEquals(WebBinding(1L, "192.168.1.20"), before)
        // VPN stays active; old Wi-Fi network is gone and a new network reuses the same address.
        val vpnCapabilities = capabilities(notVpn = false)
        Mockito.`when`(manager.activeNetwork).thenReturn(vpn)
        Mockito.`when`(manager.getNetworkCapabilities(vpn)).thenReturn(vpnCapabilities)
        val restored = network(3)
        val restoredCapabilities = capabilities(notVpn = true, wifi = true)
        val restoredLink = linkProperties("192.168.1.20")
        Mockito.`when`(manager.getNetworkCapabilities(restored)).thenReturn(restoredCapabilities)
        Mockito.`when`(manager.getLinkProperties(restored)).thenReturn(restoredLink)
        val after = addresses.onAvailable(restored)
        assertEquals("192.168.1.20", after.address)
        assertEquals(3L, after.networkHandle)
        assertNotEquals(before, after)
    }

    @Test
    fun `reconnected network after explicit loss selects new binding`() {
        val wifi = network(1)
        val vpn = network(2)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        val vpnCapabilities = capabilities(notVpn = false)
        Mockito.`when`(manager.activeNetwork).thenReturn(vpn)
        Mockito.`when`(manager.getNetworkCapabilities(vpn)).thenReturn(vpnCapabilities)
        Mockito.`when`(manager.getNetworkCapabilities(wifi)).thenReturn(null)
        assertEquals(WebBinding(null, WebAddresses.LOOPBACK), addresses.onLost(wifi))
        val restored = network(3)
        val restoredCapabilities = capabilities(notVpn = true, wifi = true)
        val restoredLink = linkProperties("192.168.1.20")
        Mockito.`when`(manager.getNetworkCapabilities(restored)).thenReturn(restoredCapabilities)
        Mockito.`when`(manager.getLinkProperties(restored)).thenReturn(restoredLink)
        assertEquals(WebBinding(3L, "192.168.1.20"), addresses.onAvailable(restored))
    }

    @Test
    fun `link properties change updates bound address`() {
        val wifi = network(1)
        val manager = connectivityManager(
            active = wifi,
            networks = arrayOf(wifi),
            capabilities = mapOf(wifi to capabilities(notVpn = true, wifi = true)),
            links = mapOf(wifi to linkProperties("192.168.1.20")),
        )
        val addresses = WebAddresses(manager)
        assertEquals(WebBinding(1L, "192.168.1.20"), addresses.refresh())
        val updatedLink = linkProperties("192.168.1.30")
        Mockito.`when`(manager.getLinkProperties(wifi)).thenReturn(updatedLink)
        assertEquals(WebBinding(1L, "192.168.1.30"), addresses.onLinkPropertiesChanged(wifi))
    }

    private fun network(handle: Long): Network {
        val network = Mockito.mock(Network::class.java)
        Mockito.`when`(network.networkHandle).thenReturn(handle)
        return network
    }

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

    private fun linkProperties(
        vararg addresses: String,
        interfaceName: String = "wlan0",
    ): LinkProperties {
        val linkProperties = Mockito.mock(LinkProperties::class.java)
        Mockito.`when`(linkProperties.interfaceName).thenReturn(interfaceName)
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
