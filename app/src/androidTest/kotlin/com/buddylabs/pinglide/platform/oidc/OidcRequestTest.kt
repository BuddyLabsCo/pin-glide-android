package com.buddylabs.pinglide.platform.oidc

import android.net.Uri
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import java.security.MessageDigest
import java.util.Base64
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OidcRequestTest {
    private val configuration = AuthorizationServiceConfiguration(
        Uri.parse("https://id.example/authorize"),
        Uri.parse("https://id.example/token")
    )

    @Test
    fun appAuthUsesS256PublicClientAndTheSameVerifierForCodeExchange() {
        val transaction = transaction(fresh = false)
        val request = authorizationRequest(transaction, configuration)
        val url = request.toUri()
        assertEquals("code", url.getQueryParameter("response_type"))
        assertEquals("openid", url.getQueryParameter("scope"))
        assertEquals("client", url.getQueryParameter("client_id"))
        assertEquals(OIDC_REDIRECT, url.getQueryParameter("redirect_uri"))
        assertEquals(transaction.state, url.getQueryParameter("state"))
        assertEquals("service-nonce", url.getQueryParameter("nonce"))
        assertEquals("S256", url.getQueryParameter("code_challenge_method"))
        val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(transaction.verifier.toByteArray())
        )
        assertEquals(expectedChallenge, url.getQueryParameter("code_challenge"))
        assertNull(url.getQueryParameter("code_verifier"))
        assertNull(url.getQueryParameter("prompt"))
        assertNull(url.getQueryParameter("max_age"))

        val exchange = AuthorizationResponse.Builder(request)
            .setState(transaction.state).setAuthorizationCode("code").build()
            .createTokenExchangeRequest()
        assertEquals(transaction.verifier, exchange.codeVerifier)
        assertEquals("service-nonce", exchange.nonce)
        assertEquals(OIDC_REDIRECT, exchange.redirectUri.toString())
        assertEquals("code", exchange.authorizationCode)
    }

    @Test
    fun ownerRequestRequiresFreshAuthentication() {
        val url = authorizationRequest(transaction(fresh = true), configuration).toUri()
        assertEquals("login", url.getQueryParameter("prompt"))
        assertEquals("0", url.getQueryParameter("max_age"))
    }

    private fun transaction(fresh: Boolean) = OidcTransaction(
        IdentityChallenge(
            "service-context",
            "client",
            "https://id.example/discovery",
            "https://id.example",
            "2030-01-01T00:05:00Z",
            "service-nonce",
            fresh,
            "bound-sender"
        )
    )
}
