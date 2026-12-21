package com.buddylabs.pinglide.platform.oidc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.buddylabs.pinglide.domain.identity.OidcCallback
import com.buddylabs.pinglide.domain.identity.OidcServiceChallenge
import com.buddylabs.pinglide.domain.identity.OidcTransaction
import com.buddylabs.pinglide.domain.identity.OidcTransactionBoundary
import com.buddylabs.pinglide.domain.identity.OwnerAuthorization
import com.buddylabs.pinglide.domain.identity.OwnerAuthorizationException
import com.buddylabs.pinglide.domain.identity.OwnerAuthorizationRequest
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import org.json.JSONObject

fun interface OidcChallengeProvider {
    suspend fun challenge(request: OwnerAuthorizationRequest): OidcServiceChallenge
}

const val REGISTERED_OIDC_REDIRECT_URI = "com.buddylabs.pinglide:/oauth2redirect"

class AppAuthOidcAuthorization(
    context: Context,
    private val challenges: OidcChallengeProvider,
    private val boundary: OidcTransactionBoundary = OidcTransactionBoundary()
) : OwnerAuthorization {
    private val applicationContext = context.applicationContext
    private val authorizationService = AuthorizationService(applicationContext)
    private val expiryHandler = Handler(Looper.getMainLooper())

    override suspend fun authorize(): String = authorize(OwnerAuthorizationRequest())

    override suspend fun authorize(request: OwnerAuthorizationRequest): String {
        val challenge = challenges.challenge(request)
        check(challenge.redirectUri == REGISTERED_OIDC_REDIRECT_URI)
        val transaction = boundary.begin(challenge, request)
        scheduleExpiry(transaction)
        return try {
            val configuration = fetchConfiguration(challenge)
            check(configuration.discoveryDoc?.issuer == challenge.issuer)
            val authorizationRequest = buildAuthorizationRequest(configuration, transaction)
            val result = awaitBrowser(transaction, authorizationRequest)
            if (result.cancelled) throw OwnerAuthorizationException(cancelled = true)
            val response = AuthorizationResponse.fromIntent(result.intent)
            val failure = AuthorizationException.fromIntent(result.intent)
            if (response == null || failure != null) {
                throw OwnerAuthorizationException()
            }
            boundary.accept(
                transaction.id,
                OidcCallback(
                    redirectUri = result.intent.dataString
                        ?: response.request.redirectUri.toString(),
                    authorizationCode = response.authorizationCode,
                    state = response.state,
                    nonce = responseNonce(response),
                    contextBinding = request.contextBinding
                )
            )
        } catch (cancelled: CancellationException) {
            boundary.cancel(transaction.id)
            throw cancelled
        } catch (failure: OwnerAuthorizationException) {
            boundary.cancel(transaction.id)
            throw failure
        } catch (_: Exception) {
            boundary.cancel(transaction.id)
            throw OwnerAuthorizationException()
        }
    }

    private fun buildAuthorizationRequest(
        configuration: AuthorizationServiceConfiguration,
        transaction: OidcTransaction
    ): AuthorizationRequest {
        val builder = AuthorizationRequest.Builder(
            configuration,
            transaction.challenge.clientId,
            ResponseTypeValues.CODE,
            Uri.parse(transaction.challenge.redirectUri)
        )
            .setScopes(transaction.challenge.scopes)
            .setState(transaction.state)
            .setNonce(transaction.nonce)
            .setCodeVerifier(transaction.codeVerifier)
        if (transaction.request.fresh) {
            builder.setPrompt("login")
            builder.setAdditionalParameters(mapOf("max_age" to "0"))
        }
        return builder.build()
    }

    private fun scheduleExpiry(transaction: OidcTransaction) {
        val delay = (transaction.expiresAt.toEpochMilli() - System.currentTimeMillis())
            .coerceAtLeast(0)
        expiryHandler.postDelayed({ boundary.expire(transaction.id) }, delay)
    }

    private suspend fun fetchConfiguration(
        challenge: OidcServiceChallenge
    ): AuthorizationServiceConfiguration = suspendCancellableCoroutine { continuation ->
        AuthorizationServiceConfiguration.fetchFromIssuer(
            Uri.parse(challenge.issuer)
        ) { configuration, exception ->
            if (configuration != null && exception == null) {
                continuation.resume(configuration)
            } else {
                continuation.resumeWithException(
                    exception
                        ?: IllegalStateException("OIDC discovery did not return a configuration")
                )
            }
        }
    }

    private suspend fun awaitBrowser(
        transaction: OidcTransaction,
        request: AuthorizationRequest
    ): BrowserResult = suspendCancellableCoroutine { continuation ->
        OidcAuthorizationRegistry.register(transaction.id, continuation)
        continuation.invokeOnCancellation {
            OidcAuthorizationRegistry.remove(transaction.id)
        }
        try {
            authorizationService.performAuthorizationRequest(
                request,
                pendingIntent(transaction.id, completed = true),
                pendingIntent(transaction.id, completed = false)
            )
        } catch (failure: Exception) {
            OidcAuthorizationRegistry.remove(transaction.id)
            continuation.resumeWithException(failure)
        }
    }

    private fun pendingIntent(id: String, completed: Boolean): PendingIntent {
        val requestCode = id.hashCode() + if (completed) 0 else 1
        val intent = Intent(
            if (completed) {
                OidcAuthorizationReceiver.ACTION_COMPLETED
            } else {
                OidcAuthorizationReceiver.ACTION_CANCELLED
            }
        ).setPackage(applicationContext.packageName)
            .putExtra(OidcAuthorizationReceiver.EXTRA_TRANSACTION_ID, id)
        return PendingIntent.getBroadcast(
            applicationContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun responseNonce(response: AuthorizationResponse): String? {
        response.additionalParameters["nonce"]?.let { return it }
        val token = response.idToken ?: return null
        val parts = token.split('.')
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

internal data class BrowserResult(val intent: Intent, val cancelled: Boolean)

internal object OidcAuthorizationRegistry {
    private val pending = mutableMapOf<String, CancellableContinuation<BrowserResult>>()

    @Synchronized
    fun register(id: String, continuation: CancellableContinuation<BrowserResult>) {
        check(pending.put(id, continuation) == null)
    }

    @Synchronized
    fun remove(id: String) {
        pending.remove(id)
    }

    @Synchronized
    fun complete(id: String, result: BrowserResult) {
        val continuation = pending.remove(id) ?: return
        if (continuation.isActive) continuation.resume(result)
    }
}

class OidcAuthorizationReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_TRANSACTION_ID) ?: return
        OidcAuthorizationRegistry.complete(
            id,
            BrowserResult(intent, intent.action == ACTION_CANCELLED)
        )
    }

    companion object {
        const val ACTION_COMPLETED = "com.buddylabs.pinglide.OIDC_COMPLETED"
        const val ACTION_CANCELLED = "com.buddylabs.pinglide.OIDC_CANCELLED"
        const val EXTRA_TRANSACTION_ID = "oidc_transaction_id"
    }
}
