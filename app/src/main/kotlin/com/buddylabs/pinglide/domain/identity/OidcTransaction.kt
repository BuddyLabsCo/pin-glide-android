package com.buddylabs.pinglide.domain.identity

import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

enum class AuthorizationPurpose {
    Login,
    Restoration,
    OwnerProof
}

data class OwnerAuthorizationRequest(
    val purpose: AuthorizationPurpose = AuthorizationPurpose.Login,
    val contextBinding: String = UUID.randomUUID().toString(),
    val senderBinding: String? = null,
    val managementToken: String? = null,
    val fresh: Boolean = false
) {
    init {
        require(contextBinding.isNotBlank())
        require(senderBinding == null || senderBinding.isNotBlank())
        require(managementToken == null || managementToken.isNotBlank())
    }
}

data class OidcServiceChallenge(
    val issuer: String,
    val clientId: String,
    val discoveryUrl: String,
    val contextId: String,
    val nonce: String,
    val redirectUri: String,
    val scopes: Set<String>,
    val expiresAt: Instant
) {
    init {
        val issuerUri = URI(issuer)
        require(issuerUri.scheme == "https")
        require(!issuerUri.host.isNullOrBlank())
        require(issuerUri.rawQuery == null && issuerUri.rawFragment == null)
        require(clientId.isNotBlank())
        val discovery = URI(discoveryUrl)
        require(discovery.scheme == "https")
        require(!discovery.host.isNullOrBlank())
        require(contextId.isNotBlank() && nonce.isNotBlank())

        val redirect = URI(redirectUri)
        require(!redirect.scheme.isNullOrBlank())
        require(redirect.scheme !in setOf("http", "https"))
        require(scopes.isNotEmpty() && scopes.all { it.isNotBlank() })
    }
}

fun interface OidcChallengeProvider {
    suspend fun challenge(request: OwnerAuthorizationRequest): OidcServiceChallenge
}

data class OidcTransaction(
    val id: String,
    val challenge: OidcServiceChallenge,
    val request: OwnerAuthorizationRequest,
    val state: String,
    val nonce: String,
    val contextId: String,
    val codeVerifier: String,
    val expiresAt: Instant
)

data class OidcCallback(
    val redirectUri: String,
    val authorizationCode: String?,
    val state: String?,
    val nonce: String?,
    val contextId: String
)

enum class OidcTransactionFailure {
    Unmatched,
    Expired,
    InvalidCallback,
    Cancelled
}

class OidcTransactionException(val failure: OidcTransactionFailure) :
    Exception("OIDC transaction failed: $failure")

fun interface OidcEntropy {
    fun bytes(size: Int): ByteArray
}

class OidcTransactionBoundary(
    private val entropy: OidcEntropy = OidcEntropy { size ->
        ByteArray(size).also { java.security.SecureRandom().nextBytes(it) }
    },
    private val clock: Clock = Clock.systemUTC(),
    private val lifetime: Duration = Duration.ofMinutes(5)
) {
    private val transactions = mutableMapOf<String, OidcTransaction>()

    @Synchronized
    fun begin(
        challenge: OidcServiceChallenge,
        request: OwnerAuthorizationRequest
    ): OidcTransaction {
        expire()
        val now = clock.instant()
        if (!challenge.expiresAt.isAfter(now)) {
            throw OidcTransactionException(OidcTransactionFailure.Expired)
        }
        val expiresAt = minOf(challenge.expiresAt, now.plus(lifetime))
        val transaction = OidcTransaction(
            id = UUID.randomUUID().toString(),
            challenge = challenge,
            request = request,
            state = randomValue(),
            nonce = challenge.nonce,
            contextId = challenge.contextId,
            codeVerifier = randomValue(64),
            expiresAt = expiresAt
        )
        transactions[transaction.id] = transaction
        return transaction
    }

    @Synchronized
    fun accept(id: String, callback: OidcCallback): String {
        val transaction = transactions.remove(id)
            ?: throw OidcTransactionException(OidcTransactionFailure.Unmatched)
        val valid = clock.instant().isBefore(transaction.expiresAt) &&
            callback.redirectUri == transaction.challenge.redirectUri &&
            callback.contextId == transaction.contextId &&
            !callback.authorizationCode.isNullOrBlank() &&
            callback.state == transaction.state &&
            callback.nonce == transaction.nonce
        if (!valid) {
            throw OidcTransactionException(
                if (!clock.instant().isBefore(transaction.expiresAt)) {
                    OidcTransactionFailure.Expired
                } else {
                    OidcTransactionFailure.InvalidCallback
                }
            )
        }
        return checkNotNull(callback.authorizationCode)
    }

    @Synchronized
    fun cancel(id: String) {
        transactions.remove(id)
    }

    @Synchronized
    fun expire() {
        val now = clock.instant()
        transactions.entries.removeIf { !now.isBefore(it.value.expiresAt) }
    }

    @Synchronized
    fun expire(id: String): Boolean {
        val transaction = transactions[id] ?: return false
        if (!clock.instant().isBefore(transaction.expiresAt)) {
            transactions.remove(id)
            return true
        }
        return false
    }

    @Synchronized
    fun contains(id: String): Boolean = id in transactions

    companion object {
        fun pkceChallenge(codeVerifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
            )
    }

    private fun randomValue(size: Int = 32): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(entropy.bytes(size))
}
