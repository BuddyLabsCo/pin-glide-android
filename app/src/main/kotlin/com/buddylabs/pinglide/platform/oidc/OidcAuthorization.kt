package com.buddylabs.pinglide.platform.oidc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import java.io.Closeable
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.AuthorizationServiceConfiguration.RetrieveConfigurationCallback
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.connectivity.ConnectionBuilder
import okhttp3.Call

internal class OidcAuthorization(
    private val fetchDiscovery: (Uri, RetrieveConfigurationCallback) -> Unit,
    private val browser: (AuthorizationRequest) -> OidcBrowserSession,
    private val launchHost: (String) -> Unit,
    private val exchange: suspend (TokenRequest) -> String?,
    private val now: () -> Instant = Instant::now,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : ChallengeAuthorization {
    constructor(context: Context, client: Call.Factory) : this(
        { uri, callback ->
            AuthorizationServiceConfiguration.fetchFromUrl(uri, callback, httpsConnections)
        },
        { openBrowser(context, it) },
        { context.startActivity(browserActivityIntent(context, it)) },
        OidcTokenExchange(client)::exchange
    )

    private var pending: Pending? = null
    private var nextBrowserRequestCode = UUID.randomUUID().hashCode() and Int.MAX_VALUE

    suspend fun currentBrowserTransaction(): OidcBrowserTransaction? = withContext(dispatcher) {
        pending?.let { current ->
            current.launchedBrowser?.takeIf {
                !current.code.isCompleted && now().isBefore(current.transaction.expiresAt)
            } ?: current.browserTransaction
        }
    }

    override suspend fun authorize(challenge: IdentityChallenge): String = withContext(dispatcher) {
        if (pending != null) throw IdentityAuthorizationException()
        val transaction = try {
            OidcTransaction(challenge)
        } catch (_: Exception) {
            throw IdentityAuthorizationException()
        }
        val current = Pending(transaction, nextBrowserRequestCode)
        nextBrowserRequestCode = (nextBrowserRequestCode + 1) and Int.MAX_VALUE
        pending = current
        try {
            val remaining = Duration.between(now(), transaction.expiresAt).toMillis()
            withTimeoutOrNull(remaining) { authorize(current) }
                ?: throw IdentityAuthorizationException(IdentityAuthorizationFailure.Unavailable)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IdentityAuthorizationException) {
            throw failure
        } catch (_: IOException) {
            throw IdentityAuthorizationException(IdentityAuthorizationFailure.Unavailable)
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
        val configuration = discoverConfiguration(transaction.challenge, fetchDiscovery)
        transaction.validateDiscovery(
            configuration.discoveryDoc?.issuer,
            configuration.authorizationEndpoint.toString(),
            configuration.tokenEndpoint.toString()
        )
        transaction.requireUnexpired(now())
        val request = authorizationRequest(transaction, configuration)
        browser(request).use { session ->
            current.browserIntent = session.intent
            launchHost(current.id)
            val code = current.code.await()
            val response = AuthorizationResponse.Builder(request)
                .setState(transaction.state)
                .setAuthorizationCode(code)
                .build()
            val token = exchange(response.createTokenExchangeRequest())
            return transaction.acceptToken(token, now())
        }
    }

    @Suppress("DEPRECATION")
    fun browserResumed(id: String?, activity: Activity) {
        val current = pending?.takeIf { it.id == id && !it.code.isCompleted }
        if (current == null) {
            activity.finish()
            return
        }
        current.activity = WeakReference(activity)
        val intent = current.browserIntent ?: return
        current.browserIntent = null
        try {
            // Android delivers the browser result even if the original host was destroyed.
            activity.startActivityForResult(intent, current.browserRequestCode)
            current.launchedBrowser = current.browserTransaction.copy(
                browserPackage = intent.`package`,
                authorizationOrigin = intent.dataString?.let(::httpsOrigin)
            )
        } catch (_: RuntimeException) {
            current.code.completeExceptionally(IdentityAuthorizationException())
        }
    }

    fun browserReturned(id: String?, requestCode: Int, activity: Activity) {
        val current = pending?.takeIf {
            it.id == id && it.browserRequestCode == requestCode &&
                it.activity != null && !it.code.isCompleted
        } ?: return
        current.activity = WeakReference(activity)
        current.code.completeExceptionally(
            IdentityAuthorizationException(IdentityAuthorizationFailure.Cancelled)
        )
    }

    fun browserClosed(id: String?, activity: Activity) {
        pending?.takeIf {
            it.id == id && it.activity?.get() === activity
        }?.code?.completeExceptionally(
            IdentityAuthorizationException(IdentityAuthorizationFailure.Cancelled)
        )
    }

    fun redirect(callback: String): String? {
        val current = pending?.takeIf { it.activity != null && !it.code.isCompleted } ?: return null
        try {
            val code = current.transaction.consumeCallback(callback, now()) ?: return null
            current.code.complete(code)
        } catch (failure: IdentityAuthorizationException) {
            current.code.completeExceptionally(failure)
        }
        return current.id
    }

    private class Pending(val transaction: OidcTransaction, val browserRequestCode: Int) {
        val id = UUID.randomUUID().toString()
        val browserTransaction = OidcBrowserTransaction(
            id,
            transaction.challenge.purpose,
            transaction.challenge.senderId,
            transaction.challenge.recovery != null
        )
        val code = CompletableDeferred<String>()
        var browserIntent: Intent? = null
        var launchedBrowser: OidcBrowserTransaction? = null
        var activity: WeakReference<Activity>? = null
    }
}

internal class OidcBrowserSession(val intent: Intent, private val dispose: () -> Unit) : Closeable {
    override fun close() = dispose()
}

private val httpsConnections = ConnectionBuilder { uri ->
    if (!isHttps(uri.toString())) throw IOException("OIDC endpoint rejected")
    (URI(uri.toString()).toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 15_000
    }
}

private suspend fun discoverConfiguration(
    challenge: IdentityChallenge,
    fetch: (Uri, RetrieveConfigurationCallback) -> Unit
): AuthorizationServiceConfiguration = suspendCancellableCoroutine { continuation ->
    fetch(Uri.parse(challenge.discoveryUrl)) { configuration, failure ->
        if (continuation.isActive) {
            if (configuration == null || failure != null) {
                continuation.resumeWithException(IOException("OIDC discovery did not complete"))
            } else {
                continuation.resume(configuration)
            }
        }
    }
}

// Only the browser URL crosses the activity boundary. AppAuth's management activity serializes
// the complete request, including the verifier, into activity state.
private fun openBrowser(context: Context, request: AuthorizationRequest): OidcBrowserSession {
    val service =
        AuthorizationService(
            context,
            AppAuthConfiguration.Builder().setConnectionBuilder(httpsConnections).build()
        )
    try {
        val browser = service.browserDescriptor ?: throw IdentityAuthorizationException()
        val intent = if (browser.useCustomTab) {
            service.createCustomTabsIntentBuilder().build().intent
        } else {
            Intent(Intent.ACTION_VIEW)
        }
        return OidcBrowserSession(
            intent.setPackage(browser.packageName).setData(request.toUri()),
            service::dispose
        )
    } catch (failure: Exception) {
        service.dispose()
        throw failure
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
        if (transaction.challenge.purpose == IdentityPurpose.OwnerAuthentication) {
            setPrompt("login")
            setAdditionalParameters(mapOf("max_age" to "0"))
        }
    }
    .build().also {
        check(it.codeVerifierChallengeMethod == AuthorizationRequest.CODE_CHALLENGE_METHOD_S256)
    }
