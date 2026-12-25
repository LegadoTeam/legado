package io.legado.app.help.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewProxyConfigTest {

    @Test
    fun leaseCredentialsAreUnpredictableAndRedactedFromToString() {
        val first = createProxyLeaseCredentials()
        val second = createProxyLeaseCredentials()

        assertNotEquals(first.username, second.username)
        assertNotEquals(first.password, second.password)
        assertNotEquals(first.realm, second.realm)
        assertFalse(first.toString().contains(first.username))
        assertFalse(first.toString().contains(first.password))
        assertFalse(first.toString().contains(first.realm))
    }

    @Test
    fun unauthenticatedHttpAndSocks5ConfigsBecomeWebViewRules() {
        assertEquals(
            "http://proxy.example:8080",
            parseProxyConfig("http://proxy.example:8080").toWebViewProxyRule(),
        )
        assertEquals(
            "socks://proxy.example:1080",
            parseProxyConfig("socks5://proxy.example:1080").toWebViewProxyRule(),
        )
    }

    @Test
    fun authenticatedAndSocks4ConfigsCannotBeInstalledDirectlyInWebView() {
        val authenticated = parseProxyConfig("http://user:secret@proxy.example:8080")
        assertTrue(authenticated.hasAuthentication)
        assertTrue(runCatching { authenticated.toWebViewProxyRule() }.isFailure)

        val socks4 = parseProxyConfig("socks4://proxy.example:1080")
        assertTrue(runCatching { socks4.validateWebViewSupport() }.isFailure)
        assertTrue(runCatching { socks4.toWebViewProxyRule() }.isFailure)
    }

    @Test
    fun httpBasicWebViewCredentialsMustBeRepresentableInIso88591() {
        val unicode = parseProxyConfig("http://用户:secret@proxy.example:8080")
        assertTrue(runCatching { unicode.validateWebViewSupport() }.isFailure)
        val colon = ProxyConfig(ProxyProtocol.HTTP, "proxy.example", 8080, ProxyCredentials("user:name", "secret"))
        assertTrue(runCatching { colon.validateWebViewSupport() }.isFailure)
    }

    @Test
    fun extractsProxyOptionWithoutForwardingItAsARequestHeader() {
        val input = linkedMapOf(
            "Accept" to "text/html",
            " Proxy " to " socks5://proxy.example:1080 ",
            "Authorization" to "Bearer token",
        )

        val (proxy, headers) = input.withoutProxyHeader()

        assertEquals("socks5://proxy.example:1080", proxy)
        assertEquals(linkedMapOf("Accept" to "text/html", "Authorization" to "Bearer token"), headers)
        assertEquals(3, input.size)
    }

    @Test
    fun rejectsConflictingProxyOptions() {
        val input = linkedMapOf("proxy" to "http://one:8080", " Proxy " to "http://two:8080")

        assertTrue(runCatching { input.withoutProxyHeader() }.isFailure)
    }
}
