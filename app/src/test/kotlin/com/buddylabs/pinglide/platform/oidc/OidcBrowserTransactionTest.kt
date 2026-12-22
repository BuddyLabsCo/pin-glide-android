package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import java.net.URI
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcBrowserTransactionTest {
    @Test
    fun credentialsRequireTheSelectedBrowserAndExactHttpsOrigin() {
        val current =
            OidcBrowserTransaction(
                "transaction",
                IdentityPurpose.OwnerAuthentication,
                "sender",
                false,
                "browser",
                URI("https://id.example:443")
            )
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
        val current = OidcBrowserTransaction(
            "transaction",
            IdentityPurpose.OwnerAuthentication,
            "sender",
            false
        )
        assertFalse(current.matches("browser", "https://id.example/login"))
    }

    @Test
    fun onlyOwnerRevocationOfTheIntendedDeviceMatches() {
        val current = OidcBrowserTransaction(
            "transaction",
            IdentityPurpose.OwnerAuthentication,
            "sender",
            false
        )
        assertTrue(current.isRevocationFor("sender"))
        assertFalse(current.isRevocationFor("receiver"))
        assertFalse(current.copy(purpose = IdentityPurpose.ExplicitLogin).isRevocationFor("sender"))
        assertFalse(
            current.copy(purpose = IdentityPurpose.SenderRestoration).isRevocationFor("sender")
        )
        assertFalse(current.copy(hasRecoveryBinding = true).isRevocationFor("sender"))
    }
}
