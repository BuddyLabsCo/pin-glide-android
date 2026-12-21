package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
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
            "$OIDC_REDIRECT?state=STATE&code=code&error=access_denied"
        )
        for (callback in invalidCallbacks) {
            val transaction = OidcTransaction(challenge)
            assertThrows(IdentityAuthorizationException::class.java) {
                transaction.consumeCallback(callback.replace("STATE", transaction.state), now)
            }
            assertNull(transaction.consumeCallback(redirect(transaction), now))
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
        assertThrows(IdentityAuthorizationException::class.java) {
            expired.consumeCallback(redirect(expired), expired.expiresAt)
        }
        assertNull(expired.consumeCallback(redirect(expired), now))

        val cancelled = OidcTransaction(challenge)
        cancelled.close()
        assertNull(cancelled.consumeCallback(redirect(cancelled), now))
        assertThrows(IdentityAuthorizationException::class.java) {
            cancelled.acceptToken(token("nonce"), now)
        }

        val exchanging = OidcTransaction(challenge)
        exchanging.consumeCallback(redirect(exchanging), now)
        assertThrows(IdentityAuthorizationException::class.java) {
            exchanging.acceptToken(token("nonce"), exchanging.expiresAt)
        }
    }

    @Test
    fun tokenMustCarryTheChallengeNonceAndCannotBeAcceptedTwice() {
        val wrongNonce = OidcTransaction(challenge)
        wrongNonce.consumeCallback(redirect(wrongNonce), now)
        assertThrows(IdentityAuthorizationException::class.java) {
            wrongNonce.acceptToken(token("other"), now)
        }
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
            assertThrows(IdentityAuthorizationException::class.java) {
                transaction.acceptToken(idToken, now)
            }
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
