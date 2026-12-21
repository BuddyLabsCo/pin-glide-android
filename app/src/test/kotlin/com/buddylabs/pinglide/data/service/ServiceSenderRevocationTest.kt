package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.AuthorizationCheckException
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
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
import org.junit.Test

class ServiceSenderRevocationTest {
    private val identity = SenderIdentity(
        "account",
        "sender",
        ManagementCredential("management", "2030-01-01T00:00:00Z"),
        UploadCredential("upload", "2030-01-01T00:00:00Z"),
        RefreshCredential("refresh", "2030-01-01T00:00:00Z")
    )
    private val client = OkHttpClient()

    @Test
    fun exactSelfTargetClosureIsDefinitiveWithoutReplayingProof() = runBlocking {
        var calls = 0
        val service = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request ->
                calls++
                responseCall(request, 409, "device_registration_revoked", 409)
            }
        )

        assertEquals(
            RevocationReply.CurrentSenderRevoked,
            service.revoke(identity, "sender", OwnerProof("context", "fresh-proof"))
        )
        assertEquals(1, calls)
    }

    @Test
    fun otherTargetClosureAndMismatchedProblemsRemainUnconfirmed() = runBlocking {
        val cases = listOf(
            Triple("other-sender", 404, "resource_not_found"),
            Triple("sender", 401, "credential_invalid"),
            Triple("sender", 503, "service_unavailable"),
            Triple("other-sender", 409, "device_registration_revoked"),
            Triple("sender", 409, "unknown_problem")
        )
        for ((index, case) in cases.withIndex()) {
            val (target, status, code) = case
            val service = ServiceSenderRevocation(
                "https://example.invalid",
                Call.Factory { request -> responseCall(request, status, code, status) }
            )
            assertEquals(
                when (index) {
                    0 -> RevocationReply.Unconfirmed
                    1 -> RevocationReply.ProofFailed
                    else -> RevocationReply.Unconfirmed
                },
                service.revoke(identity, target, OwnerProof("context", "fresh-proof"))
            )
        }
        val mismatched = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request ->
                responseCall(request, 409, "device_registration_revoked", 403)
            }
        )
        assertEquals(
            RevocationReply.Unconfirmed,
            mismatched.revoke(identity, "sender", OwnerProof("context", "fresh-proof"))
        )
    }

    @Test
    fun confirmedSelfRevocationRetainsTheExplicitSuccessOutcome() = runBlocking {
        val service = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request -> responseCall(request, 204, "", 204) }
        )
        assertEquals(
            RevocationReply.Revoked,
            service.revoke(identity, "sender", OwnerProof("context", "fresh-proof"))
        )
    }

    @Test
    fun requestUsesDistinctOwnerContextAndIdToken() = runBlocking {
        var requestBody = ""
        val service = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request ->
                assertEquals("/v2/devices/other-sender/revoke", request.url.encodedPath)
                assertEquals("POST", request.method)
                assertEquals("Bearer management", request.header("Authorization"))
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                requestBody = buffer.readUtf8()
                responseCall(request, 204, "", 204)
            }
        )

        assertEquals(
            RevocationReply.Revoked,
            service.revoke(identity, "other-sender", OwnerProof("owner-context", "signed-id-token"))
        )
        assertEquals(
            kotlinx.serialization.json.Json.parseToJsonElement(
                """{"contextId":"owner-context","idToken":"signed-id-token"}"""
            ),
            kotlinx.serialization.json.Json.parseToJsonElement(requestBody)
        )
    }

    @Test
    fun emptyOwnerContextCannotStartOrSubmitRevocation() = runBlocking {
        var calls = 0
        val service = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request ->
                calls++
                responseCall(request, 204, "", 204)
            }
        )

        assertEquals(
            RevocationReply.ProofFailed,
            service.revoke(identity, "sender", OwnerProof("", "signed-id-token"))
        )
        assertEquals(0, calls)
    }

    @Test
    fun ownerChallengeUsesManagementScopeAndBindsExactDevice() = runBlocking {
        val service = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request ->
                assertEquals("/v2/auth/owner/init", request.url.encodedPath)
                assertEquals("Bearer management", request.header("Authorization"))
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                assertEquals(
                    kotlinx.serialization.json.Json.parseToJsonElement(
                        """{"deviceId":"other-sender","operation":"revoke_device"}"""
                    ),
                    kotlinx.serialization.json.Json.parseToJsonElement(buffer.readUtf8())
                )
                responseCall(
                    request,
                    200,
                    "",
                    200,
                    body = """{
                        "clientId":"pin-glide",
                        "contextId":"issued-context",
                        "discoveryUrl":"https://id.example/.well-known/openid-configuration",
                        "expiresAt":"2030-01-01T00:05:00Z",
                        "issuer":"https://id.example",
                        "nonce":"nonce"
                    }"""
                )
            }
        )

        val challenge = service.challenge(identity, "other-sender")
        assertEquals("issued-context", challenge.contextId)
        assertEquals("nonce", challenge.nonce)
        assertEquals("other-sender", challenge.senderId)
        assertEquals(
            com.buddylabs.pinglide.domain.identity.IdentityPurpose.OwnerAuthentication,
            challenge.purpose
        )
    }

    @Test
    fun ownerInitRejectedManagementCredentialRequiresRenewal() = runBlocking {
        for (code in listOf("credential_invalid", "credential_expired")) {
            val service = ServiceSenderRevocation(
                "https://example.invalid",
                Call.Factory { request -> responseCall(request, 401, code, 401) }
            )
            val failure = runCatching {
                service.challenge(identity, "other-sender")
            }.exceptionOrNull()
            assertEquals(AccessExpiredException::class.java, failure?.javaClass)
        }
    }

    @Test
    fun ownerInitTemporaryFailureDoesNotRejectManagementCredential() = runBlocking {
        val service = ServiceSenderRevocation(
            "https://example.invalid",
            Call.Factory { request -> responseCall(request, 503, "service_unavailable", 503) }
        )
        val failure = runCatching { service.challenge(identity, "other-sender") }.exceptionOrNull()
        assertEquals(AuthorizationCheckException::class.java, failure?.javaClass)
    }

    private fun responseCall(
        request: Request,
        status: Int,
        code: String,
        problemStatus: Int,
        body: String? = null
    ): Call = object : Call by client.newCall(request) {
        override fun enqueue(responseCallback: Callback) {
            responseCallback.onResponse(
                this,
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Response")
                    .body(
                        (
                            body ?: """{
                                "status":$problemStatus,"code":"$code",
                                "detail":"Closed","requestId":"request",
                                "title":"Closed","type":"/problems/$code"
                            }
                            """.trimIndent()
                            ).toResponseBody()
                    )
                    .build()
            )
        }
    }
}
