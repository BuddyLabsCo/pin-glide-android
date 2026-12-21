package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AuthorizationPurpose
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.OwnerAuthorizationRequest
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OidcIdentityServiceTest {
    private val client = OkHttpClient()

    @Test
    fun ownerProofUsesOwnerInitializationWithManagementCredentialAndBinding() = runBlocking {
        val provider = ServiceOidcChallengeProvider(
            "https://service.example",
            responseFactory { request ->
                assertEquals("/v2/auth/owner/init", request.url.encodedPath)
                assertEquals("Bearer management", request.header("Authorization"))
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                val body = buffer.readUtf8()
                assertTrue(body.contains("\"operation\":\"revoke\""))
                assertTrue(body.contains("\"contextBinding\":\"operation-1\""))
                assertTrue(body.contains("\"senderId\":\"sender-1\""))
                challengeBody()
            }
        )

        val challenge = provider.challenge(
            OwnerAuthorizationRequest(
                purpose = AuthorizationPurpose.OwnerProof,
                contextBinding = "operation-1",
                senderBinding = "sender-1",
                managementToken = "management",
                fresh = true
            )
        )

        assertEquals("context-1", challenge.contextId)
        assertEquals("service-nonce", challenge.nonce)
    }

    @Test
    fun transportFailuresBecomeSafeLoginServiceErrors() {
        val provider = ServiceOidcChallengeProvider(
            "https://service.example",
            failureFactory()
        )

        assertThrows(LoginServiceException::class.java) {
            runBlocking { provider.challenge(OwnerAuthorizationRequest()) }
        }
    }

    private fun challengeBody() = """{
            "issuer":"https://identity.example",
            "clientId":"pin-glide",
            "discoveryUrl":"https://identity.example/.well-known/openid-configuration",
            "contextId":"context-1",
            "nonce":"service-nonce",
            "redirectUri":"com.buddylabs.pinglide:/oidc/callback",
            "scopes":["openid"],
            "expiresAt":"2030-01-01T00:00:00Z"
        }
    """.trimIndent()

    private fun responseFactory(inspect: (Request) -> String): Call.Factory =
        Call.Factory { request ->
            object : Call by client.newCall(request) {
                override fun enqueue(responseCallback: Callback) {
                    val body = inspect(request).toResponseBody()
                    responseCallback.onResponse(
                        this,
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body)
                            .build()
                    )
                }
            }
        }

    private fun failureFactory(): Call.Factory = Call.Factory { request ->
        object : Call by client.newCall(request) {
            override fun enqueue(responseCallback: Callback) {
                responseCallback.onFailure(this, IOException("offline"))
            }
        }
    }
}
