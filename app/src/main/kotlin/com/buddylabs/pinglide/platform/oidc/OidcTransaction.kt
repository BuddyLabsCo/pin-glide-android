package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal const val OIDC_REDIRECT = "com.buddylabs.pinglide:/oidc/callback"

internal class OidcTransaction(val challenge: IdentityChallenge) {
    val state = randomValue()
    val verifier = randomValue()
    val expiresAt: Instant = Instant.parse(challenge.expiresAt)
    private var phase = Phase.Waiting

    init {
        require(challenge.contextId.isNotBlank() && challenge.clientId.isNotBlank())
        require(challenge.nonce.isNotBlank())
        require(isHttps(challenge.issuer) && isHttps(challenge.discoveryUrl))
    }

    fun validateDiscovery(issuer: String?, authorizationEndpoint: String, tokenEndpoint: String) {
        if (issuer != challenge.issuer || !isHttps(authorizationEndpoint) ||
            !isHttps(tokenEndpoint)
        ) {
            throw IdentityAuthorizationException()
        }
    }

    fun consumeCallback(callback: String, now: Instant): String? {
        if (phase != Phase.Waiting) return null
        val uri = runCatching { URI(callback) }.getOrNull() ?: return null
        val parameters = runCatching {
            uri.rawQuery.orEmpty().split('&').map {
                decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
            }.groupBy({ it.first }, { it.second })
        }.getOrNull() ?: return null
        val states = parameters["state"].orEmpty()
        if (state !in states) return null

        val code = parameters["code"]?.singleOrNull()
        if (callback.substringBefore('?') != OIDC_REDIRECT || uri.rawFragment != null ||
            states.size != 1 || code.isNullOrBlank() || "error" in parameters ||
            !now.isBefore(expiresAt)
        ) {
            close()
            throw IdentityAuthorizationException()
        }
        phase = Phase.Exchanging
        return code
    }

    fun acceptToken(idToken: String?, now: Instant): String {
        val exchanging = phase == Phase.Exchanging
        close()
        if (!exchanging || idToken.isNullOrBlank() || idToken.length > 65_536 ||
            !now.isBefore(expiresAt) || !hasExpectedNonce(idToken)
        ) {
            throw IdentityAuthorizationException()
        }
        return idToken
    }

    fun close() {
        phase = Phase.Closed
    }

    private fun hasExpectedNonce(token: String): Boolean = runCatching {
        val parts = token.split('.')
        require(parts.size == 3 && parts.all { it.isNotBlank() })
        val payload = Base64.getUrlDecoder().decode(parts[1]).toString(Charsets.UTF_8)
        Json.parseToJsonElement(payload).jsonObject["nonce"] == JsonPrimitive(challenge.nonce)
    }.getOrDefault(false)

    private enum class Phase { Waiting, Exchanging, Closed }

    private companion object {
        fun randomValue(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

        fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")
    }
}

internal fun isHttps(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
        uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535)
}.getOrDefault(false)
