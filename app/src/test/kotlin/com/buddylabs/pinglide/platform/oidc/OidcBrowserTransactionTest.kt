package com.buddylabs.pinglide.platform.oidc

import java.net.URI
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcBrowserTransactionTest {
    @Test
    fun credentialsRequireTheSelectedBrowserAndExactHttpsOrigin() {
        val current =
            OidcBrowserTransaction("transaction", "browser", URI("https://id.example:443"))
        assertTrue(current.matches("browser", "https://id.example/login?redirect=inside"))
        assertTrue(current.matches("browser", "https://ID.EXAMPLE:443/sign-in#form"))
        assertFalse(current.matches("other.browser", "https://id.example/login"))
        for (address in listOf(
            "id.example",
            "http://id.example/login",
            "https://id.example:444/login",
            "https://id.example.evil.example/login",
            "https://id.example@evil.example/login",
            "https://evil.example@id.example/login"
        )) {
            assertFalse(current.matches("browser", address))
        }
        assertFalse(current.matches("browser", null))
    }

    @Test
    fun undispatchedTransactionCannotAuthorizeCredentialEntry() {
        val current = OidcBrowserTransaction("transaction")
        assertFalse(current.matches("browser", "https://id.example/login"))
    }
}
