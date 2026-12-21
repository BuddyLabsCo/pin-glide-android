package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class OidcTransactionTest {
    private val now = Instant.parse("2030-01-01T00:00:00Z")
    private val challenge = IdentityChallenge(
        "context",
        "client",
        "https://id.example/discovery",
        "https://id.example",
        "2030-01-01T00:05:00Z",
        "nonce",
        IdentityPurpose.ExplicitLogin
    )

    @Test
    fun callbackIsBoundToOneLiveTransactionAndConsumedOnce() {
        val transaction = OidcTransaction(challenge)
        val next = OidcTransaction(challenge)
        assertNotEquals(transaction.state, next.state)
        assertNotEquals(transaction.verifier, next.verifier)
        val redirect = "$OIDC_REDIRECT?state=${transaction.state}&code=one%2Buse"

        assertNull(next.consumeCallback(redirect, now))
        assertEquals("one+use", transaction.consumeCallback(redirect, now))
        assertNull(transaction.consumeCallback(redirect, now))
    }

    @Test
    fun matchingMalformedCallbackClosesTransaction() {
        val invalidCallbacks = listOf(
            "com.buddylabs.pinglide:/wrong?state=STATE&code=code",
            "$OIDC_REDIRECT?state=STATE&code=code#fragment",
            "$OIDC_REDIRECT?state=STATE&state=other&code=code",
            "$OIDC_REDIRECT?state=STATE&code=one&code=two",
            "$OIDC_REDIRECT?state=STATE&code=%ZZ",
            "$OIDC_REDIRECT?bad%ZZ=value&state=STATE&code=code",
            "$OIDC_REDIRECT?state=STATE&state=%ZZ&code=code",
            "$OIDC_REDIRECT?state=STATE",
            "$OIDC_REDIRECT?state=STATE&code=code&error=access_denied",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable&code=code",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable&code=",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable&error=access_denied",
            "$OIDC_REDIRECT?state=STATE&state=other&error=temporarily_unavailable",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable#fragment",
            "com.buddylabs.pinglide:/wrong?state=STATE&error=temporarily_unavailable",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable&bad%ZZ=value",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable&malformed",
            "$OIDC_REDIRECT?state=STATE&error=temporarily_unavailable&error_description=a&error_description=b",
            "$OIDC_REDIRECT?state=STATE&error=access_denied"
        )
        for (callback in invalidCallbacks) {
            val transaction = OidcTransaction(challenge)
            val failure = assertThrows(IdentityAuthorizationException::class.java) {
                transaction.consumeCallback(callback.replace("STATE", transaction.state), now)
            }
            assertEquals(IdentityAuthorizationFailure.InvalidAuthentication, failure.reason)
            assertNull(transaction.consumeCallback(redirect(transaction), now))
        }
    }

    @Test
    fun onlyMatchingValidProviderOutageCallbacksAreTemporaryAndConsumedOnce() {
        for (error in listOf("temporarily_unavailable", "server_error")) {
            val transaction = OidcTransaction(challenge)
            assertNull(transaction.consumeCallback("$OIDC_REDIRECT?state=other&error=$error", now))
            val callback = "$OIDC_REDIRECT?state=${transaction.state}&error=$error"
            val failure = assertThrows(IdentityAuthorizationException::class.java) {
                transaction.consumeCallback(callback, now)
            }
            assertEquals(IdentityAuthorizationFailure.Unavailable, failure.reason)
            assertNull(transaction.consumeCallback(callback, now))
            assertNull(transaction.consumeCallback(redirect(transaction), now))
            val retry = OidcTransaction(challenge)
            assertNull(retry.consumeCallback(callback, now))
            assertEquals("code", retry.consumeCallback(redirect(retry), now))
        }
    }

    @Test
    fun malformedCallbackWithUnrelatedStateKeepsLiveAttemptUsable() {
        val transaction = OidcTransaction(challenge)
        assertNull(transaction.consumeCallback("$OIDC_REDIRECT?state=other&code=%ZZ", now))
        assertEquals("code", transaction.consumeCallback(redirect(transaction), now))
    }

    @Test
    fun expiryAndCancellationRejectLaterCallbacksAndTokens() {
        val expired = OidcTransaction(challenge)
        assertNull(
            expired.consumeCallback("$OIDC_REDIRECT?state=other&code=code", expired.expiresAt)
        )
        val callbackFailure = assertThrows(IdentityAuthorizationException::class.java) {
            expired.consumeCallback(redirect(expired), expired.expiresAt)
        }
        assertEquals(IdentityAuthorizationFailure.Unavailable, callbackFailure.reason)
        assertNull(expired.consumeCallback(redirect(expired), now))

        val cancelled = OidcTransaction(challenge)
        cancelled.close()
        assertNull(cancelled.consumeCallback(redirect(cancelled), now))
        val cancelledFailure = assertThrows(IdentityAuthorizationException::class.java) {
            cancelled.acceptToken(token("nonce"), cancelled.expiresAt)
        }
        assertEquals(IdentityAuthorizationFailure.InvalidAuthentication, cancelledFailure.reason)

        val exchanging = OidcTransaction(challenge)
        exchanging.consumeCallback(redirect(exchanging), now)
        val validToken = token("nonce", expiry = exchanging.expiresAt.plusSeconds(1))
        val tokenFailure = assertThrows(IdentityAuthorizationException::class.java) {
            exchanging.acceptToken(validToken, exchanging.expiresAt)
        }
        assertEquals(IdentityAuthorizationFailure.Unavailable, tokenFailure.reason)
        val replayFailure = assertThrows(IdentityAuthorizationException::class.java) {
            exchanging.acceptToken(validToken, now)
        }
        assertEquals(IdentityAuthorizationFailure.InvalidAuthentication, replayFailure.reason)
    }

    @Test
    fun tokenMustCarryTheChallengeNonceAndCannotBeAcceptedTwice() {
        val wrongNonce = OidcTransaction(challenge)
        wrongNonce.consumeCallback(redirect(wrongNonce), now)
        val failure = assertThrows(IdentityAuthorizationException::class.java) {
            wrongNonce.acceptToken(token("other"), now)
        }
        assertEquals(IdentityAuthorizationFailure.InvalidAuthentication, failure.reason)
        assertThrows(IdentityAuthorizationException::class.java) {
            wrongNonce.acceptToken(token("nonce"), now)
        }

        val transaction = OidcTransaction(challenge)
        transaction.consumeCallback(redirect(transaction), now)
        val token = token("nonce")
        assertEquals(token, transaction.acceptToken(token, now))
        assertThrows(IdentityAuthorizationException::class.java) {
            transaction.acceptToken(token, now)
        }
    }

    @Test
    fun tokenMustHaveExpectedIssuerAudienceAndFreshClaims() {
        val invalid = listOf(
            token("nonce", issuer = "https://other.example"),
            token("nonce", audience = "another-client"),
            token("nonce", expiry = now),
            token("nonce", issuedAt = now.minusSeconds(601)),
            token("nonce", issuedAt = now.plusSeconds(601)),
            "e===.${token("nonce").substringAfter('.')}"
        )
        for (idToken in invalid) {
            val transaction = OidcTransaction(challenge)
            transaction.consumeCallback(redirect(transaction), now)
            val failure = assertThrows(IdentityAuthorizationException::class.java) {
                transaction.acceptToken(idToken, now)
            }
            assertEquals(IdentityAuthorizationFailure.InvalidAuthentication, failure.reason)
            assertThrows(IdentityAuthorizationException::class.java) {
                transaction.acceptToken(token("nonce"), now)
            }
        }
    }

    @Test
    fun discoveryRequiresExactIssuerAndHttpsEndpoints() {
        val transaction = OidcTransaction(challenge)
        val authorization = "https://id.example/authorize"
        val token = "https://id.example/token"
        transaction.validateDiscovery(challenge.issuer, authorization, token)
        assertThrows(IdentityAuthorizationException::class.java) {
            transaction.validateDiscovery("https://id.example/", authorization, token)
        }
        assertThrows(IdentityAuthorizationException::class.java) {
            transaction.validateDiscovery(
                challenge.issuer,
                authorization,
                "http://id.example/token"
            )
        }
        assertThrows(IdentityAuthorizationException::class.java) {
            transaction.validateDiscovery(
                challenge.issuer,
                "https://user@id.example/authorize",
                token
            )
        }
    }

    private fun redirect(transaction: OidcTransaction) =
        "$OIDC_REDIRECT?state=${transaction.state}&code=code"

    private fun token(
        nonce: String,
        issuer: String = "https://id.example",
        audience: String = "client",
        expiry: Instant = now.plusSeconds(300),
        issuedAt: Instant = now
    ): String {
        val claims = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(
                """{"nonce":"$nonce","iss":"$issuer","sub":"account","aud":"$audience",
                    "iat":${issuedAt.epochSecond},"exp":${expiry.epochSecond}}""".toByteArray()
            )
        return "eyJhbGciOiJSUzI1NiJ9.$claims.c2lnbmF0dXJl"
    }
}
