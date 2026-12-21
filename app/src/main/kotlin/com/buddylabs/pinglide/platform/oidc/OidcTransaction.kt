package com.buddylabs.pinglide.platform.oidc

import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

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
        require(URI(challenge.issuer).rawQuery == null)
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
        val entries = callback.substringBefore('#').substringAfter('?', "").split('&').map {
            runCatching {
                require('=' in it)
                val name = decode(it.substringBefore('='))
                require(name.isNotEmpty())
                name to decode(it.substringAfter('='))
            }.getOrNull()
        }
        val parameters = entries.filterNotNull().groupBy({ it.first }, { it.second })
        val states = parameters["state"].orEmpty()
        if (state !in states) return null
        requireUnexpired(now)

        val uri = runCatching { URI(callback) }.getOrNull()
        val code = parameters["code"]?.singleOrNull()
        if (uri == null || entries.any { it == null } ||
            callback.substringBefore('?') != OIDC_REDIRECT || uri.rawFragment != null ||
            states.size != 1
        ) {
            close()
            throw IdentityAuthorizationException()
        }
        if ("error" in parameters) rejectProviderError(parameters)
        if (code.isNullOrBlank()) {
            close()
            throw IdentityAuthorizationException()
        }
        phase = Phase.Exchanging
        return code
    }

    private fun rejectProviderError(parameters: Map<String, List<String>>): Nothing {
        close()
        val error = parameters["error"]?.singleOrNull()
        val temporary = "code" !in parameters && parameters.values.all { it.size == 1 } &&
            error in setOf("temporarily_unavailable", "server_error")
        throw IdentityAuthorizationException(
            if (temporary) {
                IdentityAuthorizationFailure.Unavailable
            } else {
                IdentityAuthorizationFailure.InvalidAuthentication
            }
        )
    }

    fun acceptToken(idToken: String?, now: Instant): String {
        val exchanging = phase == Phase.Exchanging
        close()
        if (!exchanging) throw IdentityAuthorizationException()
        requireUnexpired(now)
        if (idToken.isNullOrBlank() || idToken.length > 65_536 || !validIdToken(idToken, now)) {
            throw IdentityAuthorizationException()
        }
        return idToken
    }

    fun requireUnexpired(now: Instant) {
        if (!now.isBefore(expiresAt)) {
            close()
            throw IdentityAuthorizationException(IdentityAuthorizationFailure.Unavailable)
        }
    }

    fun close() {
        phase = Phase.Closed
    }

    private fun validIdToken(token: String, now: Instant): Boolean = runCatching {
        val parts = token.split('.')
        require(parts.size == 3 && parts.all { it.isNotBlank() })
        val decoder = Base64.getUrlDecoder()
        val header = Json.parseToJsonElement(
            decoder.decode(parts[0]).toString(Charsets.UTF_8)
        ).jsonObject
        val algorithm = header["alg"]?.jsonPrimitive
        require(
            algorithm?.isString == true && algorithm.content.isNotBlank() &&
                algorithm.content != "none"
        )
        require(decoder.decode(parts[2]).isNotEmpty())
        val claims = Json.parseToJsonElement(
            decoder.decode(parts[1]).toString(Charsets.UTF_8)
        ).jsonObject
        validClaims(claims, now)
    }.getOrDefault(false)

    private fun validClaims(claims: JsonObject, now: Instant): Boolean {
        val subject = claims["sub"]?.jsonPrimitive
        val expiry = claims["exp"]?.jsonPrimitive?.takeUnless { it.isString }?.longOrNull
        val issuedAt = claims["iat"]?.jsonPrimitive?.takeUnless { it.isString }?.longOrNull
        return claims["iss"] == JsonPrimitive(challenge.issuer) &&
            subject?.isString == true && subject.content.isNotBlank() &&
            claims["nonce"] == JsonPrimitive(challenge.nonce) && validAudience(claims) &&
            expiry != null && now.epochSecond < expiry &&
            issuedAt != null && issuedAt in (now.epochSecond - 600)..(now.epochSecond + 600)
    }

    private fun validAudience(claims: JsonObject): Boolean {
        val client = JsonPrimitive(challenge.clientId)
        val audience = claims["aud"]
        val containsClient = audience == client || (
            audience is JsonArray && client in audience &&
                audience.all { it is JsonPrimitive && it.isString }
            )
        val authorizedParty = claims["azp"]
        return containsClient && (authorizedParty == null || authorizedParty == client)
    }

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
