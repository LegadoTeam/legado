package io.legado.app.ui.login

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyLoginContractTest {

    @Test
    fun cookieScopeMustRemainStableWhileProxyLoginResultIsPending() {
        assertTrue(ProxyLoginContract.cookieScopeMatches(false, false, null, false, false, null))
        assertTrue(ProxyLoginContract.cookieScopeMatches(true, true, "scope-a", true, true, "scope-a"))
        assertTrue(ProxyLoginContract.cookieScopeMatches(true, false, "scope-b", true, false, "scope-b"))
        assertFalse(ProxyLoginContract.cookieScopeMatches(true, true, "scope-a", false, false, null))
        assertFalse(ProxyLoginContract.cookieScopeMatches(false, false, null, true, true, "scope-a"))
        assertFalse(ProxyLoginContract.cookieScopeMatches(true, true, "scope-a", true, false, "scope-a"))
        assertFalse(ProxyLoginContract.cookieScopeMatches(true, true, "scope-a", true, true, "scope-b"))
    }
}
