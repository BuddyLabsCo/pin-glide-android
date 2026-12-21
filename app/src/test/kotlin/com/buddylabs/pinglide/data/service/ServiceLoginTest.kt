package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginFailure
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceLoginTest {
    @Test
    fun v2LoginChallengeAndCredentialBundleProduceSenderIdentity() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{
                        "clientId":"pin-glide",
                        "contextId":"context",
                        "discoveryUrl":"https://id.example/.well-known/openid-configuration",
                        "expiresAt":"2030-01-01T00:05:00Z",
                        "issuer":"https://id.example",
                        "nonce":"nonce"
                    }
                        """.trimIndent()
                    ).build()
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{
                        "accountId":"account",
                        "senderId":"sender",
                        "userSession":{"token":"management","expiresAt":"2030-01-01T00:00:00Z"},
                        "uploader":{"token":"upload","expiresAt":"2030-01-01T00:00:00Z"},
                        "refresh":{"token":"refresh","expiresAt":"2030-01-08T00:00:00Z"}
                    }
                        """.trimIndent()
                    ).build()
            )

            var challengeContext = ""
            val identity = ServiceLogin(
                server.url("/").toString(),
                OkHttpClient()
            ).login("Pixel", null, IdentityPurpose.ExplicitLogin) {
                challengeContext = it.contextId
                assertEquals("https://id.example", it.issuer)
                assertEquals("nonce", it.nonce)
                assertEquals("pin-glide", it.clientId)
                assertEquals("2030-01-01T00:05:00Z", it.expiresAt)
                assertNull(it.senderId)
                assertEquals(IdentityPurpose.ExplicitLogin, it.purpose)
                "signed-id-token"
            }

            assertEquals("account", identity.accountId)
            assertEquals("sender", identity.senderId)
            assertEquals("management", identity.management.token)
            assertEquals("upload", identity.upload.token)
            assertEquals("refresh", identity.refresh.token)
            assertEquals("context", challengeContext)
            assertEquals("/v2/auth/login/init", server.takeRequest().target)
            val complete = server.takeRequest()
            assertEquals("/v2/auth/login/complete", complete.target)
            assertEquals(
                Json.parseToJsonElement(
                    """{"contextId":"context","deviceName":"Pixel","idToken":"signed-id-token"}"""
                ),
                Json.parseToJsonElement(checkNotNull(complete.body).utf8())
            )
        }
    }

    @Test
    fun cancelledExplicitLoginAndRestorationKeepDistinctPurposeWithSameSender() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val challenge =
                MockResponse.Builder().code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{"clientId":"client","contextId":"restore-context",
                            "discoveryUrl":"https://id.example/discovery",
                            "expiresAt":"2030-01-01T00:05:00Z","issuer":"https://id.example",
                            "nonce":"restore-nonce"}"""
                    ).build()
            val service = ServiceLogin(server.url("/").toString(), OkHttpClient())
            for (purpose in listOf(
                IdentityPurpose.ExplicitLogin,
                IdentityPurpose.SenderRestoration
            )) {
                server.enqueue(challenge)
                val failure = runCatching {
                    service.login("Pixel", "retained", purpose) {
                        assertEquals("retained", it.senderId)
                        assertEquals("restore-context", it.contextId)
                        assertEquals(purpose, it.purpose)
                        throw IdentityAuthorizationException(IdentityAuthorizationFailure.Cancelled)
                    }
                }.exceptionOrNull()
                assertTrue(
                    (failure as IdentityAuthorizationException).reason ==
                        IdentityAuthorizationFailure.Cancelled
                )
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun malformedChallengeNeverInvokesAuthorizationOrLeaksTransportError() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{"clientId":"client","contextId":"context","discoveryUrl":"not a uri",
                            "expiresAt":"2030-01-01T00:05:00Z","issuer":"https://id.example",
                            "nonce":"nonce"}"""
                    ).build()
            )
            val failure = runCatching {
                ServiceLogin(
                    server.url("/").toString(),
                    OkHttpClient()
                ).login("Pixel", null, IdentityPurpose.ExplicitLogin) {
                    error("Malformed challenge cannot authorize")
                }
            }.exceptionOrNull()
            assertEquals(LoginFailure.Unavailable, (failure as LoginServiceException).failure)
            assertEquals(1, server.requestCount)
        }
    }
}
