package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAddressesTest {

    private fun candidate(name: String, address: String, siteLocal: Boolean = true) =
        WebAddresses.Candidate(name, address, siteLocal)

    private fun urlOf(address: String) = "http://$address:1122"

    @Test
    fun `system preferred Wi-Fi address is primary while VPN is active`() {
        val result = WebAddresses.order(
            candidates = listOf(
                candidate("tun0", "10.8.0.2"),
                candidate("wlan0", "192.168.1.20"),
                candidate("rmnet_data0", "10.0.0.5"),
            ),
            preferredAddresses = listOf("192.168.1.20"),
            urlOf = ::urlOf,
        )
        assertEquals(
            listOf(
                WebAddress("http://192.168.1.20:1122", true),
                WebAddress("http://10.0.0.5:1122", false),
                WebAddress("http://10.8.0.2:1122", false),
            ),
            result,
        )
    }

    @Test
    fun `lan interface name marks primary when system hides underlying network`() {
        val result = WebAddresses.order(
            candidates = listOf(
                candidate("tun0", "10.8.0.2"),
                candidate("wlan0", "192.168.1.20"),
            ),
            urlOf = ::urlOf,
        )
        assertEquals("http://192.168.1.20:1122", result.first().url)
        assertTrue(result.first().primary)
        assertFalse(result[1].primary)
    }

    @Test
    fun `mobile and VPN addresses stay unmarked and keep default order`() {
        val result = WebAddresses.order(
            candidates = listOf(
                candidate("tun0", "10.8.0.2"),
                candidate("rmnet_data0", "10.0.0.5"),
            ),
            urlOf = ::urlOf,
        )
        assertEquals(
            listOf(
                WebAddress("http://10.0.0.5:1122", false),
                WebAddress("http://10.8.0.2:1122", false),
            ),
            result,
        )
    }

    @Test
    fun `public address on Wi-Fi stays unmarked`() {
        val result = WebAddresses.order(
            candidates = listOf(candidate("wlan0", "203.0.113.5", siteLocal = false)),
            urlOf = ::urlOf,
        )
        assertEquals(listOf(WebAddress("http://203.0.113.5:1122", false)), result)
    }

    @Test
    fun `interface classification covers lan and non-lan names`() {
        assertTrue(WebAddresses.isLanInterface("wlan0"))
        assertTrue(WebAddresses.isLanInterface("eth0"))
        assertFalse(WebAddresses.isLanInterface("tun0"))
        assertFalse(WebAddresses.isLanInterface("rmnet_data0"))
    }
}
