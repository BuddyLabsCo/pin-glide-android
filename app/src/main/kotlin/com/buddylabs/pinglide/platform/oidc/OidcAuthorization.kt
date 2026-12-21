package com.buddylabs.pinglide.platform.oidc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import org.json.JSONObject

class OidcAuthorization(private val context: Context) : ChallengeAuthorization {
    private val service = AuthorizationService(context.applicationContext)
    private val main = Handler(Looper.getMainLooper())
    private var pending: Pending? = null

    override suspend fun authorize(challenge: IdentityChallenge): String =
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val id = UUID.randomUUID().toString()
                try {
                    check(pending == null)
                    check(Instant.parse(challenge.expiresAt).isAfter(Instant.now()))
                    check(Uri.parse(challenge.discoveryUrl).scheme == "https")
                    check(Uri.parse(challenge.issuer).scheme == "https")
                    AuthorizationServiceConfiguration.fetchFromUrl(
                        Uri.parse(challenge.discoveryUrl)
                    ) {
                            configuration,
                            exception
                        ->
                        if (!continuation.isActive) return@fetchFromUrl
                        if (configuration == null || exception != null ||
                            configuration.discoveryDoc?.issuer != challenge.issuer
                        ) {
                            continuation.resumeWithException(
                                IllegalStateException("OIDC discovery rejected")
                            )
                            return@fetchFromUrl
                        }
                        try {
                            val codeVerifier = randomValue(64)
                            val request = AuthorizationRequest.Builder(
                                configuration,
                                challenge.clientId,
                                ResponseTypeValues.CODE,
                                redirectUri
                            )
                                .setScope("openid")
                                .setState(id)
                                .setNonce(challenge.nonce)
                                .setCodeVerifier(codeVerifier)
                                .apply {
                                    if (challenge.fresh) {
                                        setPrompt("login")
                                        setAdditionalParameters(mapOf("max_age" to "0"))
                                    }
                                }
                                .build()
                            val requestState = Pending(
                                id,
                                challenge,
                                request,
                                continuation
                            )
                            pending = requestState
                            scheduleExpiry(requestState)
                            val complete = PendingIntent.getActivity(
                                context,
                                id.hashCode(),
                                Intent(context, OidcAuthorizationActivity::class.java),
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                            )
                            val cancelled = PendingIntent.getActivity(
                                context,
                                id.hashCode() + 1,
                                Intent(context, OidcAuthorizationActivity::class.java)
                                    .putExtra(OidcAuthorizationActivity.CANCELLED, true),
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                            )
                            service.performAuthorizationRequest(request, complete, cancelled)
                        } catch (failure: Exception) {
                            clear(id)
                            continuation.resumeWithException(failure)
                        }
                    }
                } catch (failure: Exception) {
                    continuation.resumeWithException(failure)
                }
                continuation.invokeOnCancellation { main.post { clear(id) } }
            }
        }

    fun complete(intent: Intent, cancelled: Boolean) {
        val current = pending ?: return
        if (current.continuation.isCompleted) {
            clear(current.id)
            return
        }
        if (cancelled) {
            fail(current, IllegalStateException("OIDC authorization cancelled"))
            return
        }
        completeAuthorization(current, intent)
    }

    private fun completeAuthorization(current: Pending, intent: Intent) {
        val response = AuthorizationResponse.fromIntent(intent)
        val exception = AuthorizationException.fromIntent(intent)
        val callbackFailure = callbackFailure(current, intent, response, exception)
        if (callbackFailure != null) {
            fail(current, callbackFailure)
            return
        }
        service.performTokenRequest(checkNotNull(response).createTokenExchangeRequest()) {
                token,
                failure
            ->
            main.post {
                completeToken(current, token?.idToken, failure)
            }
        }
    }

    private fun callbackFailure(
        current: Pending,
        intent: Intent,
        response: AuthorizationResponse?,
        exception: AuthorizationException?
    ): Exception? {
        if (exception != null) return exception
        if (response == null || response.state != current.request.state ||
            response.authorizationCode.isNullOrBlank()
        ) {
            return IllegalStateException("OIDC callback rejected")
        }
        if (response.request.redirectUri != redirectUri ||
            intent.data?.toString() != redirectUri.toString()
        ) {
            return IllegalStateException("OIDC callback rejected")
        }
        return null
    }

    private fun completeToken(
        current: Pending,
        idToken: String?,
        failure: AuthorizationException?
    ) {
        clear(current.id)
        if (!current.continuation.isActive) return
        if (failure != null) {
            current.continuation.resumeWithException(failure)
            return
        }
        if (idToken.isNullOrBlank() || tokenNonce(idToken) != current.challenge.nonce) {
            current.continuation.resumeWithException(
                IllegalStateException("OIDC token response rejected")
            )
            return
        }
        current.continuation.resume(idToken)
    }

    private fun fail(current: Pending, failure: Exception) {
        clear(current.id)
        if (current.continuation.isActive) current.continuation.resumeWithException(failure)
    }

    fun close() {
        pending?.let { clear(it.id) }
        service.dispose()
    }

    private data class Pending(
        val id: String,
        val challenge: IdentityChallenge,
        val request: AuthorizationRequest,
        val continuation: CancellableContinuation<String>
    )

    private fun scheduleExpiry(request: Pending) {
        val delay = (
            Instant.parse(request.challenge.expiresAt).toEpochMilli() -
                System.currentTimeMillis()
            ).coerceAtLeast(0)
        main.postDelayed({
            if (pending?.id == request.id) {
                clear(request.id)
                if (request.continuation.isActive) {
                    request.continuation.resumeWithException(
                        IllegalStateException("OIDC authorization expired")
                    )
                }
            }
        }, delay)
    }

    private fun clear(id: String) {
        if (pending?.id == id) pending = null
    }

    private companion object {
        val redirectUri = Uri.parse("com.buddylabs.pinglide:/oidc/callback")

        fun randomValue(size: Int): String {
            val bytes = ByteArray(size)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun tokenNonce(idToken: String): String? {
            val parts = idToken.split('.')
            if (parts.size < 2) return null
            return runCatching {
                val payload = String(
                    Base64.getUrlDecoder().decode(parts[1]),
                    Charsets.UTF_8
                )
                JSONObject(payload).optString("nonce").takeIf { it.isNotBlank() }
            }.getOrNull()
        }
    }
}
