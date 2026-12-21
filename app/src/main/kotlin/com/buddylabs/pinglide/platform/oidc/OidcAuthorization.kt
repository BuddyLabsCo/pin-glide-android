package com.buddylabs.pinglide.platform.oidc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.connectivity.ConnectionBuilder

internal class OidcAuthorization(private val context: Context) : ChallengeAuthorization {
    private var pending: Pending? = null

    override suspend fun authorize(challenge: IdentityChallenge): String =
        withContext(Dispatchers.Main.immediate) {
            if (pending != null) throw IdentityAuthorizationException()
            val transaction = try {
                OidcTransaction(challenge)
            } catch (_: Exception) {
                throw IdentityAuthorizationException()
            }
            val current = Pending(transaction)
            pending = current
            try {
                val remaining = Duration.between(Instant.now(), transaction.expiresAt).toMillis()
                withTimeoutOrNull(remaining) { authorize(current) }
                    ?: throw IdentityAuthorizationException()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IdentityAuthorizationException) {
                throw failure
            } catch (_: Exception) {
                throw IdentityAuthorizationException()
            } finally {
                pending = null
                transaction.close()
                current.code.cancel()
                current.activity?.get()?.finish()
            }
        }

    private suspend fun authorize(current: Pending): String {
        val transaction = current.transaction
        val configuration = discover(transaction)
        if (!Instant.now().isBefore(transaction.expiresAt)) throw IdentityAuthorizationException()
        val request = authorizationRequest(transaction, configuration)
        val service = AuthorizationService(context, appAuthConfiguration)
        try {
            current.browserIntent = browserIntent(service, request)
            context.startActivity(browserActivityIntent(context, current.id))
            val code = current.code.await()
            val response = AuthorizationResponse.Builder(request)
                .setState(transaction.state)
                .setAuthorizationCode(code)
                .build()
            val token = exchange(service, response)
            return transaction.acceptToken(token, Instant.now())
        } finally {
            service.dispose()
        }
    }

    private suspend fun discover(transaction: OidcTransaction): AuthorizationServiceConfiguration =
        suspendCancellableCoroutine { continuation ->
            AuthorizationServiceConfiguration.fetchFromUrl(
                Uri.parse(transaction.challenge.discoveryUrl),
                { configuration, failure ->
                    if (continuation.isActive) {
                        if (configuration == null || failure != null) {
                            continuation.resumeWithException(IdentityAuthorizationException())
                        } else {
                            continuation.resume(configuration)
                        }
                    }
                },
                httpsConnections
            )
        }.also {
            transaction.validateDiscovery(
                it.discoveryDoc?.issuer,
                it.authorizationEndpoint.toString(),
                it.tokenEndpoint.toString()
            )
        }

    private suspend fun exchange(
        service: AuthorizationService,
        response: AuthorizationResponse
    ): String? = suspendCancellableCoroutine { continuation ->
        service.performTokenRequest(response.createTokenExchangeRequest()) { token, failure ->
            if (continuation.isActive) {
                if (failure != null) {
                    continuation.resumeWithException(IdentityAuthorizationException())
                } else {
                    continuation.resume(token?.idToken)
                }
            }
        }
    }

    // Only the browser URL crosses the activity boundary. AppAuth's management activity serializes
    // the complete request, including the verifier, into activity state.
    private fun browserIntent(
        service: AuthorizationService,
        request: AuthorizationRequest
    ): Intent {
        val browser = service.browserDescriptor ?: throw IdentityAuthorizationException()
        val intent = if (browser.useCustomTab) {
            service.createCustomTabsIntentBuilder().build().intent
        } else {
            Intent(Intent.ACTION_VIEW)
        }
        return intent.setPackage(browser.packageName).setData(request.toUri())
    }

    fun browserResumed(id: String?, activity: Activity) {
        val current = pending?.takeIf { it.id == id && !it.code.isCompleted }
        if (current == null) {
            activity.finish()
            return
        }
        current.activity = WeakReference(activity)
        val intent = current.browserIntent
        current.browserIntent = null
        if (intent == null) {
            current.code.completeExceptionally(IdentityAuthorizationException(cancelled = true))
        } else {
            try {
                activity.startActivity(intent)
            } catch (_: RuntimeException) {
                current.code.completeExceptionally(IdentityAuthorizationException())
            }
        }
    }

    fun browserClosed(id: String?) {
        pending?.takeIf { it.id == id }?.code?.completeExceptionally(
            IdentityAuthorizationException(cancelled = true)
        )
    }

    fun redirect(callback: String): String? {
        val current = pending?.takeIf { it.activity != null && !it.code.isCompleted } ?: return null
        try {
            val code = current.transaction.consumeCallback(callback, Instant.now()) ?: return null
            current.code.complete(code)
        } catch (failure: IdentityAuthorizationException) {
            current.code.completeExceptionally(failure)
        }
        return current.id
    }

    private class Pending(val transaction: OidcTransaction) {
        val id = UUID.randomUUID().toString()
        val code = CompletableDeferred<String>()
        var browserIntent: Intent? = null
        var activity: WeakReference<Activity>? = null
    }

    private companion object {
        val httpsConnections = ConnectionBuilder { uri ->
            if (!isHttps(uri.toString())) throw IOException("OIDC endpoint rejected")
            (URI(uri.toString()).toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 15_000
            }
        }
        val appAuthConfiguration = AppAuthConfiguration.Builder()
            .setConnectionBuilder(httpsConnections)
            .build()
    }
}

internal fun authorizationRequest(
    transaction: OidcTransaction,
    configuration: AuthorizationServiceConfiguration
): AuthorizationRequest = AuthorizationRequest.Builder(
    configuration,
    transaction.challenge.clientId,
    ResponseTypeValues.CODE,
    Uri.parse(OIDC_REDIRECT)
)
    .setScope("openid")
    .setState(transaction.state)
    .setNonce(transaction.challenge.nonce)
    .setCodeVerifier(transaction.verifier)
    .apply {
        if (transaction.challenge.fresh) {
            setPrompt("login")
            setAdditionalParameters(mapOf("max_age" to "0"))
        }
    }
    .build().also {
        check(it.codeVerifierChallengeMethod == AuthorizationRequest.CODE_CHALLENGE_METHOD_S256)
    }
