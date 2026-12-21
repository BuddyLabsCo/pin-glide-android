package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.AuthorizationPurpose
import com.buddylabs.pinglide.domain.identity.OidcEntropy
import com.buddylabs.pinglide.domain.identity.OidcServiceChallenge
import com.buddylabs.pinglide.domain.identity.OidcTransactionBoundary
import com.buddylabs.pinglide.domain.identity.OwnerAuthorizationRequest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcRequestSpecTest {
    private val now = Instant.parse("2026-12-21T00:00:00Z")
    private val challenge = OidcServiceChallenge(
        issuer = "https://identity.example.test",
        clientId = "pin-glide",
        discoveryUrl = "https://identity.example.test/.well-known/openid-configuration",
        contextId = "context-1",
        nonce = "service-nonce",
        redirectUri = REGISTERED_OIDC_REDIRECT_URI,
        scopes = setOf("openid", "profile"),
        expiresAt = now.plusSeconds(600)
    )

    @Test
    fun freshRequestCarriesServiceValuesAndFreshAuthenticationParameters() {
        val transaction = OidcTransactionBoundary(
            entropy = OidcEntropy { size -> ByteArray(size) { (it + 1).toByte() } },
            clock = Clock.fixed(now, ZoneOffset.UTC)
        ).begin(
            challenge,
            OwnerAuthorizationRequest(
                purpose = AuthorizationPurpose.OwnerProof,
                contextBinding = "operation-1",
                senderBinding = "sender-1",
                fresh = true
            )
        )

        val spec = oidcRequestSpec(transaction)

        assertEquals(challenge.clientId, spec.clientId)
        assertEquals(REGISTERED_OIDC_REDIRECT_URI, spec.redirectUri)
        assertEquals(challenge.nonce, spec.nonce)
        assertEquals("login", spec.prompt)
        assertEquals("0", spec.maxAge)
        assertEquals(
            OidcTransactionBoundary.pkceChallenge(spec.codeVerifier),
            spec.codeChallenge
        )
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            OidcTransactionBoundary.pkceChallenge(
                "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
            )
        )
        assertTrue(hasTrustedDiscoveryIssuer(challenge, challenge.issuer))
        assertTrue(!hasTrustedDiscoveryIssuer(challenge, "https://other.example.test"))
        assertTrue(spec.codeVerifier.length in 43..128)
    }

    @Test
    fun ordinaryRequestDoesNotAddFreshAuthenticationParameters() {
        val transaction = OidcTransactionBoundary(
            entropy = OidcEntropy { size -> ByteArray(size) { 7 } },
            clock = Clock.fixed(now, ZoneOffset.UTC)
        ).begin(challenge, OwnerAuthorizationRequest(contextBinding = "operation-2"))

        val spec = oidcRequestSpec(transaction)

        assertNull(spec.prompt)
        assertNull(spec.maxAge)
    }
}
