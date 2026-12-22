package com.buddylabs.pinglide.platform.oidc

import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthorizationException
import net.openid.appauth.TokenRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OidcRequestTest {
    @Test
    fun replacementHostReattachesWithoutRelaunchAndExchangesTheAcceptedCode() = runTest {
        val fixture = Fixture(this)
        val attempt = fixture.begin()
        val url = attempt.url
        assertEquals("code", url.getQueryParameter("response_type"))
        assertEquals("openid", url.getQueryParameter("scope"))
        assertEquals("client", url.getQueryParameter("client_id"))
        assertEquals(OIDC_REDIRECT, url.getQueryParameter("redirect_uri"))
        assertFalse(attempt.state.isBlank())
        assertEquals("service-nonce", url.getQueryParameter("nonce"))
        assertEquals("S256", url.getQueryParameter("code_challenge_method"))
        assertNull(url.getQueryParameter("code_verifier"))
        assertNull(url.getQueryParameter("prompt"))
        assertNull(url.getQueryParameter("max_age"))

        val replacement = recordingActivity()
        fixture.authorization.browserResumed(attempt.id, replacement)
        fixture.authorization.browserClosed(attempt.id, attempt.activity)
        runCurrent()
        assertFalse(attempt.result.isCompleted)
        assertEquals(1, attempt.activity.launches.size)
        assertTrue(replacement.launches.isEmpty())
        fixture.succeed(attempt, code = "code+value", returningActivity = replacement)
        assertTrue(replacement.finished)
        assertEquals(1, fixture.closedSessions)

        val exchange = fixture.exchanges.single()
        val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance(
                "SHA-256"
            ).digest(checkNotNull(exchange.codeVerifier).toByteArray())
        )
        assertEquals(expectedChallenge, url.getQueryParameter("code_challenge"))
        assertEquals("service-nonce", exchange.nonce)
        assertEquals(OIDC_REDIRECT, exchange.redirectUri.toString())
        assertEquals("code+value", exchange.authorizationCode)
        val form = fixture.forms.single()
        assertEquals("client", form["client_id"])
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("code+value", form["code"])
        assertEquals(exchange.codeVerifier, form["code_verifier"])
        assertEquals(OIDC_REDIRECT, form["redirect_uri"])
        assertNull(form["client_secret"])
        fixture.retryAfter(attempt)
    }

    @Test
    fun ownerRequestRequiresFreshAuthentication() = runTest {
        val fixture = Fixture(this)
        val attempt = fixture.begin(IdentityPurpose.OwnerAuthentication)
        assertEquals("login", attempt.url.getQueryParameter("prompt"))
        assertEquals("0", attempt.url.getQueryParameter("max_age"))
        fixture.succeed(attempt)
    }

    @Test
    fun browserTargetIsPublishedOnlyForTheLiveDispatchedTransaction() = runTest {
        val fixture = Fixture(this)
        assertNull(fixture.authorization.currentBrowserTransaction())
        val waiting = fixture.request(IdentityPurpose.OwnerAuthentication)
        val pending = checkNotNull(fixture.authorization.currentBrowserTransaction())
        assertFalse(pending.matches("com.android.chrome", "https://id.example/login"))
        assertTrue(pending.isRevocationFor("bound-sender"))
        waiting.cancelAndJoin()

        val launched = fixture.begin(IdentityPurpose.OwnerAuthentication)
        val browser = checkNotNull(fixture.authorization.currentBrowserTransaction())
        assertNotEquals(pending.id, browser.id)
        assertEquals(launched.id, browser.id)
        assertTrue(browser.matches("com.android.chrome", "https://id.example/login"))
        assertTrue(browser.isRevocationFor("bound-sender"))
        fixture.succeed(launched)
        assertNull(fixture.authorization.currentBrowserTransaction())
    }

    @Test
    fun matchingMalformedCallbackFailsAndReleasesPendingAuthorization() = runTest {
        val fixture = Fixture(this)
        val attempt = fixture.begin()
        assertEquals(
            attempt.id,
            fixture.authorization.redirect("$OIDC_REDIRECT?state=${attempt.state}&code=%ZZ")
        )
        fixture.assertFailure(attempt, IdentityAuthorizationFailure.InvalidAuthentication)
        assertTrue(fixture.exchanges.isEmpty())
        fixture.retryAfter(attempt)
    }

    @Test
    fun malformedTokenResponseFailsSafelyAndRetryExchangesAgain() = runTest {
        val fixture = Fixture(this)
        val attempt = fixture.begin()
        fixture.nextToken = "e===.${fixture.token().substringAfter('.')}"
        assertEquals(attempt.id, fixture.authorization.redirect(attempt.callback()))
        fixture.assertFailure(attempt, IdentityAuthorizationFailure.InvalidAuthentication)
        assertEquals(1, fixture.exchanges.size)
        fixture.retryAfter(attempt)
        assertEquals(2, fixture.exchanges.size)
    }

    @Test
    fun temporaryTokenExchangeFailuresReleaseAuthorizationAndAllowFreshRetry() = runTest {
        val fixture = Fixture(this)
        for (failure in ExchangeFailure.entries) {
            val attempt = fixture.begin()
            fixture.nextFailure = failure
            assertEquals(attempt.id, fixture.authorization.redirect(attempt.callback()))
            fixture.assertFailure(attempt, IdentityAuthorizationFailure.Unavailable)
            fixture.retryAfter(attempt)
        }
    }

    @Test
    fun discoveryFailureIsUnavailableAndAllowsFreshAuthorization() = runTest {
        val fixture = Fixture(this)
        fixture.failDiscovery = true
        fixture.assertDiscoveryUnavailableAndRetry(fixture.request())
    }

    @Test
    fun challengeExpiryDuringDiscoveryIsUnavailableBeforeScheduledTimeout() = runTest {
        val fixture = Fixture(this)
        fixture.discoveryClockAdvanceMillis = 1000
        fixture.assertDiscoveryUnavailableAndRetry(fixture.request(lifetimeMillis = 1000))
    }

    @Test
    fun browserDismissalAndExpiryEachReleasePendingAuthorization() = runTest {
        val fixture = Fixture(this)
        val cancelled = fixture.begin()
        fixture.authorization.browserResumed(cancelled.id, cancelled.activity)
        runCurrent()
        assertFalse(cancelled.result.isCompleted)
        fixture.authorization.browserReturned(
            cancelled.id,
            cancelled.requestCode,
            cancelled.activity
        )
        fixture.assertFailure(cancelled, reason = IdentityAuthorizationFailure.Cancelled)
        fixture.retryAfter(cancelled)

        val expired = fixture.begin(lifetimeMillis = 1000)
        advanceTimeBy(1000)
        fixture.assertFailure(expired, IdentityAuthorizationFailure.Unavailable)
        fixture.retryAfter(expired)
    }

    @Test
    fun dismissalBeforeReplacementHostResumesCancelsImmediatelyAndAllowsRetry() = runTest {
        val fixture = Fixture(this)
        val attempt = fixture.begin()
        val replacement = recordingActivity()

        // Android can deliver the activity result to a recreated host before its first resume.
        fixture.authorization.browserReturned(attempt.id, attempt.requestCode, replacement)
        fixture.assertFailure(
            attempt,
            reason = IdentityAuthorizationFailure.Cancelled,
            expectedHost = replacement
        )
        assertTrue(replacement.launches.isEmpty())
        assertTrue(fixture.exchanges.isEmpty())
        assertNull(fixture.authorization.redirect(attempt.callback()))
        fixture.authorization.browserResumed(attempt.id, replacement)
        fixture.retryAfter(attempt)
    }

    @Test
    fun cancellingCallingCoroutineReleasesPendingAuthorization() = runTest {
        val fixture = Fixture(this)
        val attempt = fixture.begin()
        attempt.result.cancelAndJoin()
        assertTrue(attempt.activity.finished)
        fixture.retryAfter(attempt)
    }

    private enum class ExchangeFailure { Transport, RateLimited, ServiceUnavailable, ResponseRead }

    private class Fixture(private val scope: TestScope) {
        private val start = Instant.parse("2030-01-01T00:00:00Z")
        private val hosts = mutableListOf<String>()
        val exchanges = mutableListOf<TokenRequest>()
        val forms = mutableListOf<Map<String, String>>()
        var closedSessions = 0
            private set
        var nextToken: String? = null
        var nextFailure: ExchangeFailure? = null
        var failDiscovery = false
        var discoveryClockAdvanceMillis = 0L
        private var clockOffsetMillis = 0L
        private val client = OkHttpClient()
        private val transport = OidcTokenExchange(
            Call.Factory { request ->
                val form = request.body as FormBody
                forms += (0 until form.size).associate { form.name(it) to form.value(it) }
                val body = JSONObject().put("token_type", "Bearer")
                    .put("id_token", nextToken ?: token()).toString()
                nextToken = null
                val failure = nextFailure.also { nextFailure = null }
                object : Call by client.newCall(request) {
                    override fun enqueue(responseCallback: Callback) {
                        if (failure == ExchangeFailure.Transport) {
                            responseCallback.onFailure(this, IOException("Connection failed"))
                            return
                        }
                        val status = when (failure) {
                            ExchangeFailure.RateLimited -> 429
                            ExchangeFailure.ServiceUnavailable -> 503
                            else -> 200
                        }
                        val responseBody = if (failure == ExchangeFailure.ResponseRead) {
                            TimeoutBody()
                        } else {
                            body.toResponseBody("application/json".toMediaType())
                        }
                        responseCallback.onResponse(
                            this,
                            Response.Builder().request(request)
                                .protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                                .body(responseBody).build()
                        )
                    }
                }
            }
        )
        val authorization = OidcAuthorization(
            fetchDiscovery = { uri, callback ->
                assertEquals("https://id.example/discovery", uri.toString())
                clockOffsetMillis += discoveryClockAdvanceMillis
                discoveryClockAdvanceMillis = 0
                if (failDiscovery) {
                    failDiscovery = false
                    callback.onFetchConfigurationCompleted(
                        null,
                        AuthorizationException.GeneralErrors.NETWORK_ERROR
                    )
                } else {
                    val configuration = oidcFixtureConfiguration()
                    callback.onFetchConfigurationCompleted(configuration, null)
                }
            },
            browser = { request ->
                OidcBrowserSession(
                    Intent(Intent.ACTION_VIEW, request.toUri()).setPackage("com.android.chrome")
                ) {
                    closedSessions++
                }
            },
            launchHost = { hosts += it },
            exchange = { request ->
                exchanges += request
                transport.exchange(request)
            },
            now = ::now,
            dispatcher = StandardTestDispatcher(scope.testScheduler)
        )

        fun request(
            purpose: IdentityPurpose = IdentityPurpose.ExplicitLogin,
            lifetimeMillis: Long = 300_000
        ): Deferred<Result<String>> {
            val challenge = IdentityChallenge(
                "service-context",
                "client",
                "https://id.example/discovery",
                "https://id.example",
                now().plusMillis(lifetimeMillis).toString(),
                "service-nonce",
                purpose,
                "bound-sender"
            )
            val result = scope.async { runCatching { authorization.authorize(challenge) } }
            scope.runCurrent()
            return result
        }

        fun begin(
            purpose: IdentityPurpose = IdentityPurpose.ExplicitLogin,
            lifetimeMillis: Long = 300_000
        ): Attempt {
            val expectedHosts = hosts.size + 1
            val result = request(purpose, lifetimeMillis)
            assertEquals(expectedHosts, hosts.size)
            val activity = recordingActivity()
            val id = hosts.last()
            authorization.browserResumed(id, activity)
            val launch = activity.launches.single()
            return Attempt(id, checkNotNull(launch.first.data), launch.second, activity, result)
        }

        suspend fun succeed(
            attempt: Attempt,
            code: String = "code",
            returningActivity: RecordingOidcActivity = attempt.activity
        ) {
            assertEquals(attempt.id, authorization.redirect(attempt.callback(code)))
            authorization.browserReturned(attempt.id, attempt.requestCode, returningActivity)
            scope.runCurrent()
            assertTrue(attempt.result.isCompleted)
            assertEquals(token(), attempt.result.await().getOrThrow())
        }

        suspend fun assertDiscoveryUnavailableAndRetry(request: Deferred<Result<String>>) {
            assertTrue(request.isCompleted)
            assertEquals(0L, scope.testScheduler.currentTime)
            val failure = request.await().exceptionOrNull() as IdentityAuthorizationException
            assertEquals(IdentityAuthorizationFailure.Unavailable, failure.reason)
            assertTrue(hosts.isEmpty())
            assertTrue(exchanges.isEmpty())
            succeed(begin())
        }

        suspend fun assertFailure(
            attempt: Attempt,
            reason: IdentityAuthorizationFailure,
            expectedHost: RecordingOidcActivity = attempt.activity
        ) {
            scope.runCurrent()
            assertTrue(attempt.result.isCompleted)
            val failure = attempt.result.await().exceptionOrNull() as IdentityAuthorizationException
            assertEquals(reason, failure.reason)
            assertTrue(expectedHost.finished)
        }

        suspend fun retryAfter(previous: Attempt) {
            val retry = begin(IdentityPurpose.SenderRestoration)
            assertNotEquals(previous.state, retry.state)
            assertNull(authorization.redirect(previous.callback()))
            authorization.browserReturned(retry.id, previous.requestCode, retry.activity)
            scope.runCurrent()
            assertFalse(retry.result.isCompleted)
            succeed(retry)
        }

        fun token(): String {
            val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"iss":"https://id.example","sub":"account","aud":"client","nonce":"service-nonce",
                    "iat":${now().epochSecond},"exp":${now().plusSeconds(
                    300
                ).epochSecond}}""".toByteArray()
            )
            return "eyJhbGciOiJSUzI1NiJ9.$payload.c2lnbmF0dXJl"
        }

        private fun now(): Instant =
            start.plusMillis(scope.testScheduler.currentTime + clockOffsetMillis)
    }

    private class TimeoutBody : ResponseBody() {
        private val timedOut = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                throw SocketTimeoutException("Timed out reading response body")
        }.buffer()

        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = -1L
        override fun source() = timedOut
    }

    private class Attempt(
        val id: String,
        val url: Uri,
        val requestCode: Int,
        val activity: RecordingOidcActivity,
        val result: Deferred<Result<String>>
    ) {
        val state = checkNotNull(url.getQueryParameter("state"))
        fun callback(code: String = "code") = "$OIDC_REDIRECT?state=$state&code=${Uri.encode(code)}"
    }

    private companion object {
        fun recordingActivity(): RecordingOidcActivity {
            lateinit var activity: RecordingOidcActivity
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                activity =
                    RecordingOidcActivity()
            }
            return activity
        }
    }
}
