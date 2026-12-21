package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcTransactionTest {
    private val now = Instant.parse("2026-12-21T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val boundary = OidcTransactionBoundary(
        entropy = OidcEntropy { size -> ByteArray(size) { (it + 1).toByte() } },
        clock = clock
    )
    private val challenge = OidcServiceChallenge(
        issuer = "https://identity.example.test",
        clientId = "pin-glide",
        discoveryUrl = "https://identity.example.test/.well-known/openid-configuration",
        contextId = "context-1",
        nonce = "service-nonce",
        redirectUri = "com.buddylabs.pinglide:/oidc/callback",
        scopes = setOf("openid", "profile"),
        expiresAt = now.plusSeconds(600)
    )
    private val request = OwnerAuthorizationRequest(
        purpose = AuthorizationPurpose.OwnerProof,
        contextBinding = "screen-transaction",
        senderBinding = "sender-1",
        fresh = true
    )

    @Test
    fun beginCreatesStateNonceAndS256PkceVerifierInTheTransaction() {
        val transaction = boundary.begin(challenge, request)

        assertTrue(transaction.state.isNotBlank())
        assertEquals(challenge.nonce, transaction.nonce)
        assertEquals(challenge.contextId, transaction.contextId)
        assertTrue(transaction.codeVerifier.length in 43..128)
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            OidcTransactionBoundary.pkceChallenge(
                "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
            )
        )
        assertEquals(request, transaction.request)
        assertTrue(boundary.contains(transaction.id))
    }

    @Test
    fun validCallbackReturnsTheCodeAndConsumesTheTransaction() {
        val transaction = boundary.begin(challenge, request)

        val code = boundary.accept(
            transaction.id,
            OidcCallback(
                redirectUri = challenge.redirectUri,
                authorizationCode = "authorization-code",
                state = transaction.state,
                nonce = transaction.nonce,
                contextId = transaction.contextId
            )
        )

        assertEquals("authorization-code", code)
        assertFalse(boundary.contains(transaction.id))
    }

    @Test
    fun invalidCallbackIsRejectedAndCannotBeReplayed() {
        val transaction = boundary.begin(challenge, request)

        val failure = runCatching {
            boundary.accept(
                transaction.id,
                OidcCallback(
                    redirectUri = challenge.redirectUri,
                    authorizationCode = "authorization-code",
                    state = "wrong-state",
                    nonce = transaction.nonce,
                    contextId = transaction.contextId
                )
            )
        }.exceptionOrNull() as OidcTransactionException

        assertEquals(OidcTransactionFailure.InvalidCallback, failure.failure)
        assertFalse(boundary.contains(transaction.id))
        val replay = runCatching {
            boundary.accept(
                transaction.id,
                OidcCallback(
                    redirectUri = challenge.redirectUri,
                    authorizationCode = "authorization-code",
                    state = transaction.state,
                    nonce = transaction.nonce,
                    contextId = transaction.contextId
                )
            )
        }.exceptionOrNull() as OidcTransactionException
        assertEquals(OidcTransactionFailure.Unmatched, replay.failure)
    }

    @Test
    fun callbackWithoutRegisteredUriIsRejected() {
        val transaction = boundary.begin(challenge, request)

        val failure = runCatching {
            boundary.accept(
                transaction.id,
                OidcCallback(
                    redirectUri = "",
                    authorizationCode = "authorization-code",
                    state = transaction.state,
                    nonce = transaction.nonce,
                    contextId = transaction.contextId
                )
            )
        }.exceptionOrNull() as OidcTransactionException

        assertEquals(OidcTransactionFailure.InvalidCallback, failure.failure)
        assertFalse(boundary.contains(transaction.id))
    }

    @Test
    fun cancellationAndExpiryRemoveTransactions() {
        val cancelled = boundary.begin(challenge, request)
        boundary.cancel(cancelled.id)
        assertFalse(boundary.contains(cancelled.id))

        val advancingClock = AdvancingClock(now)
        val expiringBoundary = OidcTransactionBoundary(
            entropy = OidcEntropy { size -> ByteArray(size) { 7 } },
            clock = advancingClock
        )
        val shortLived = expiringBoundary.begin(
            challenge,
            request
        )
        advancingClock.current = shortLived.expiresAt
        expiringBoundary.expire()
        assertFalse(expiringBoundary.contains(shortLived.id))
    }

    private class AdvancingClock(var current: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this

        override fun instant() = current
    }
}
