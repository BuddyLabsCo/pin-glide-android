package com.buddylabs.pinglide.data.service

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QqLoginServiceTest {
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
            val identity = QqLoginService(
                server.url("/").toString(),
                OkHttpClient()
            ).login("Pixel", null) {
                challengeContext = it.contextId
                assertEquals("https://id.example", it.issuer)
                "signed-id-token"
            }

            assertEquals("account", identity.accountId)
            assertEquals("sender", identity.senderId)
            assertEquals("management", identity.management.token)
            assertEquals("context", challengeContext)
            assertEquals("/v2/auth/login/init", server.takeRequest().target)
            val complete = server.takeRequest()
            assertEquals("/v2/auth/login/complete", complete.target)
            assertTrue(checkNotNull(complete.body).utf8().contains("signed-id-token"))
        }
    }
}
