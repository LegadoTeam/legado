package io.legado.app.web

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections

class WebAddressesTest {

    private fun candidate(name: String, address: String, siteLocal: Boolean = true) =
        WebAddresses.Candidate(name, address, siteLocal)

    @Test
    fun `preferred Wi-Fi address is selected while VPN is active`() {
        val result = WebAddresses.selectAddress(
            candidates = listOf(
                candidate("tun0", "10.8.0.2"),
                candidate("wlan0", "192.168.1.20"),
                candidate("rmnet_data0", "10.0.0.5"),
            ),
            preferredAddresses = listOf("192.168.1.20"),
        )
        assertEquals("192.168.1.20", result)
    }

    @Test
    fun `lan interface name selects address when system hides underlying network`() {
        val result = WebAddresses.selectAddress(
            candidates = listOf(
                candidate("tun0", "10.8.0.2"),
                candidate("wlan0", "192.168.1.20"),
            ),
        )
        assertEquals("192.168.1.20", result)
    }

    @Test
    fun `system preferred address wins over interface name`() {
        val result = WebAddresses.selectAddress(
            candidates = listOf(
                candidate("wlan0", "192.168.1.20"),
                candidate("eth0", "10.0.0.8"),
            ),
            preferredAddresses = listOf("10.0.0.8"),
        )
        assertEquals("10.0.0.8", result)
    }

    @Test
    fun `mobile and VPN only falls back to loopback`() {
        val result = WebAddresses.selectAddress(
            candidates = listOf(
                candidate("tun0", "10.8.0.2"),
                candidate("rmnet_data0", "10.0.0.5"),
            ),
        )
        assertEquals(WebAddresses.LOOPBACK, result)
    }

    @Test
    fun `public Wi-Fi address falls back to loopback`() {
        val result = WebAddresses.selectAddress(
            candidates = listOf(candidate("wlan0", "203.0.113.5", siteLocal = false)),
        )
        assertEquals(WebAddresses.LOOPBACK, result)
    }

    @Test
    fun `no candidates falls back to loopback`() {
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.selectAddress(emptyList()))
    }

    @Test
    fun `interface classification covers lan and non-lan names`() {
        assertTrue(WebAddresses.isLanInterface("wlan0"))
        assertTrue(WebAddresses.isLanInterface("eth0"))
        assertFalse(WebAddresses.isLanInterface("tun0"))
        assertFalse(WebAddresses.isLanInterface("rmnet_data0"))
    }

    @Test
    fun `interfaces failing during traversal are skipped`() {
        val brokenUp = Mockito.mock(NetworkInterface::class.java)
        Mockito.`when`(brokenUp.isUp).thenThrow(SocketException("interface removed"))
        val brokenLoopback = Mockito.mock(NetworkInterface::class.java)
        Mockito.`when`(brokenLoopback.isUp).thenReturn(true)
        Mockito.`when`(brokenLoopback.isLoopback).thenThrow(SocketException("interface removed"))
        val wlan = Mockito.mock(NetworkInterface::class.java)
        Mockito.`when`(wlan.isUp).thenReturn(true)
        Mockito.`when`(wlan.isLoopback).thenReturn(false)
        Mockito.`when`(wlan.name).thenReturn("wlan0")
        Mockito.`when`(wlan.inetAddresses).thenReturn(
            Collections.enumeration(listOf(InetAddress.getByName("192.168.1.20")))
        )
        val result = WebAddresses.interfaceCandidates {
            Collections.enumeration(listOf(brokenUp, brokenLoopback, wlan))
        }
        assertEquals(
            listOf(WebAddresses.Candidate("wlan0", "192.168.1.20", true)),
            result,
        )
    }

    @Test
    fun `interface list failure returns empty candidates`() {
        val result = WebAddresses.interfaceCandidates {
            throw SocketException("no interfaces")
        }
        assertTrue(result.isEmpty())
        assertEquals(WebAddresses.LOOPBACK, WebAddresses.selectAddress(result))
    }

    @Test
    fun `non-VPN Wi-Fi network address is preferred while VPN network exists`() {
        val vpnNetwork = Mockito.mock(Network::class.java)
        val wifiNetwork = Mockito.mock(Network::class.java)
        val vpnCaps = Mockito.mock(NetworkCapabilities::class.java)
        val wifiCaps = Mockito.mock(NetworkCapabilities::class.java)
        Mockito.`when`(vpnCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)).thenReturn(false)
        Mockito.`when`(wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)).thenReturn(true)
        Mockito.`when`(wifiCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(true)
        val linkProperties = Mockito.mock(LinkProperties::class.java)
        val publicAddress = Mockito.mock(LinkAddress::class.java)
        Mockito.`when`(publicAddress.address).thenReturn(InetAddress.getByName("203.0.113.5"))
        val wifiAddress = Mockito.mock(LinkAddress::class.java)
        Mockito.`when`(wifiAddress.address).thenReturn(InetAddress.getByName("192.168.1.20"))
        Mockito.`when`(linkProperties.linkAddresses).thenReturn(listOf(publicAddress, wifiAddress))
        val connectivityManager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(connectivityManager.allNetworks).thenReturn(arrayOf(vpnNetwork, wifiNetwork))
        Mockito.`when`(connectivityManager.getNetworkCapabilities(vpnNetwork)).thenReturn(vpnCaps)
        Mockito.`when`(connectivityManager.getNetworkCapabilities(wifiNetwork)).thenReturn(wifiCaps)
        Mockito.`when`(connectivityManager.getLinkProperties(wifiNetwork)).thenReturn(linkProperties)
        val result = WebAddresses.listenAddress(connectivityManager) {
            Collections.enumeration(
                listOf(
                    mockInterface("tun0", "10.8.0.2"),
                    mockInterface("wlan0", "192.168.1.20"),
                )
            )
        }
        assertEquals("192.168.1.20", result)
    }

    @Test
    fun `VPN only network falls back to loopback`() {
        val vpnNetwork = Mockito.mock(Network::class.java)
        val vpnCaps = Mockito.mock(NetworkCapabilities::class.java)
        Mockito.`when`(vpnCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)).thenReturn(false)
        val connectivityManager = Mockito.mock(ConnectivityManager::class.java)
        Mockito.`when`(connectivityManager.allNetworks).thenReturn(arrayOf(vpnNetwork))
        Mockito.`when`(connectivityManager.getNetworkCapabilities(vpnNetwork)).thenReturn(vpnCaps)
        val result = WebAddresses.listenAddress(connectivityManager) {
            Collections.enumeration(
                listOf(
                    mockInterface("tun0", "10.8.0.2"),
                    mockInterface("rmnet_data0", "10.0.0.5"),
                )
            )
        }
        assertEquals(WebAddresses.LOOPBACK, result)
    }

    private fun mockInterface(name: String, address: String): NetworkInterface {
        val nif = Mockito.mock(NetworkInterface::class.java)
        Mockito.`when`(nif.isUp).thenReturn(true)
        Mockito.`when`(nif.isLoopback).thenReturn(false)
        Mockito.`when`(nif.name).thenReturn(name)
        Mockito.`when`(nif.inetAddresses).thenReturn(
            Collections.enumeration(listOf(InetAddress.getByName(address)))
        )
        return nif
    }
}
