package com.buddylabs.pinglide.platform.oidc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenResponse

class OidcAuthorization(private val context: Context) : ChallengeAuthorization {
    private val service = AuthorizationService(context)
    private var pending: Pending? = null

    override suspend fun authorize(challenge: IdentityChallenge): String =
        suspendCancellableCoroutine { continuation ->
            try {
                require(Instant.parse(challenge.expiresAt).isAfter(Instant.now()))
                require(Uri.parse(challenge.discoveryUrl).scheme == "https")
                require(Uri.parse(challenge.issuer).scheme == "https")
                AuthorizationServiceConfiguration.fetchFromUrl(Uri.parse(challenge.discoveryUrl)) {
                        configuration,
                        exception
                    ->
                    if (configuration == null || exception != null ||
                        configuration.discoveryDoc?.docJson?.optString("issuer") != challenge.issuer
                    ) {
                        continuation.resumeWithException(
                            IllegalStateException("OIDC discovery rejected")
                        )
                        return@fetchFromUrl
                    }
                    val request = AuthorizationRequest.Builder(
                        configuration,
                        challenge.clientId,
                        ResponseTypeValues.CODE,
                        redirectUri
                    ).setScope("openid")
                        .setNonce(challenge.nonce)
                        .apply {
                            if (challenge.fresh) {
                                setPrompt("login")
                                setAdditionalParameters(mapOf("max_age" to "0"))
                            }
                        }
                        .build()
                    val requestId = UUID.randomUUID().toString()
                    pending = Pending(requestId, request, continuation)
                    val complete = PendingIntent.getActivity(
                        context,
                        requestId.hashCode(),
                        Intent(context, OidcAuthorizationActivity::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    )
                    val cancelled = PendingIntent.getActivity(
                        context,
                        requestId.hashCode() + 1,
                        Intent(context, OidcAuthorizationActivity::class.java)
                            .putExtra(OidcAuthorizationActivity.CANCELLED, true),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    )
                    service.performAuthorizationRequest(request, complete, cancelled)
                }
            } catch (failure: Exception) {
                continuation.resumeWithException(failure)
            }
            continuation.invokeOnCancellation { pending = null }
        }

    fun complete(intent: Intent, cancelled: Boolean) {
        val current = pending ?: return
        pending = null
        if (cancelled) {
            current.continuation.resumeWithException(
                IllegalStateException("OIDC authorization cancelled")
            )
            return
        }
        val response = AuthorizationResponse.fromIntent(intent)
        val exception = AuthorizationException.fromIntent(intent)
        if (response == null || exception != null || response.state != current.request.state ||
            response.request.redirectUri != redirectUri
        ) {
            current.continuation.resumeWithException(
                exception ?: IllegalStateException("OIDC callback rejected")
            )
            return
        }
        service.performTokenRequest(response.createTokenExchangeRequest()) { token, failure ->
            if (token?.idToken.isNullOrBlank() || failure != null) {
                current.continuation.resumeWithException(
                    failure ?: IllegalStateException("OIDC token response missing ID token")
                )
            } else {
                current.continuation.resume(token.idToken!!)
            }
        }
    }

    fun close() = service.dispose()

    private data class Pending(
        val id: String,
        val request: AuthorizationRequest,
        val continuation: kotlinx.coroutines.CancellableContinuation<String>
    )

    private companion object {
        val redirectUri = Uri.parse("com.buddylabs.pinglide:/oidc/callback")
    }
}
