package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.data.storage.testSenderIdentity
import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.pairing.PairingEntryException
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverRecoveryWireTest {
    @Test
    fun recoveryUsesBoundOwnerContextAndSenderOnlyCompletionReport() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                jsonResponse(
                    """
                {"clientId":"client","contextId":"context","nonce":"nonce",
                "discoveryUrl":"https://id.invalid/discovery","issuer":"https://id.invalid",
                "expiresAt":"2030-01-01T00:00:00Z"}
            """
                )
            )
            server.enqueue(jsonResponse(session(false)))
            server.enqueue(jsonResponse(session(true)))
            val identity = testSenderIdentity("account", "sender", "test")
            val binding = RecoveryBinding("account", "sender", "receiver", "session", 1)
            val service = PairingSessionService(server.url("/").toString(), OkHttpClient())
            val challenge = service.challenge(identity, binding)
            assertEquals(IdentityPurpose.OwnerAuthentication, challenge.purpose)
            assertEquals(binding, challenge.recovery)
            assertEquals("context", challenge.contextId)

            val authorized = service.authorizeRecovery(
                identity.management.token,
                binding.sessionId,
                OwnerProof(challenge.contextId, "signed-owner-token")
            )
            assertEquals("recover_receiver", authorized.mode)
            assertNull(authorized.pairingId)
            val complete = service.completeRecovery(
                identity.management.token,
                binding.sessionId,
                false
            )
            assertTrue(complete.senderConfirmed)
            assertTrue(complete.receiverConfirmed)

            assertRequest(
                server,
                "/v2/auth/owner/init",
                identity.management.token,
                """{"deviceId":"receiver","operation":"recover_receiver","pairingSessionId":"session"}"""
            )
            assertRequest(
                server,
                "/v2/pairing-sessions/session/authorize",
                identity.management.token,
                """{"contextId":"context","idToken":"signed-owner-token"}"""
            )
            assertRequest(
                server,
                "/v2/pairing-sessions/session/complete",
                identity.management.token,
                """{"keyConfirmation":"not_available"}"""
            )
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun invalidOwnerProofIsRejectedWithoutTreatingItAsSenderCredentialExpiry() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(problem(401, "credential_invalid"))
            val service = PairingSessionService(server.url("/").toString(), OkHttpClient())
            val error = runCatching {
                service.authorizeRecovery(
                    "management",
                    "session",
                    OwnerProof("context", "signed-owner-token")
                )
            }.exceptionOrNull()
            assertTrue(error is PairingEntryException)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun expiredPairingSessionDuringAuthorizeRequiresAFreshScan() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(problem(410, "pairing_session_expired"))
            val service = PairingSessionService(server.url("/").toString(), OkHttpClient())
            val error = runCatching {
                service.authorizeRecovery("management", "session", OwnerProof("context", "token"))
            }.exceptionOrNull()
            assertEquals(PairingEntryProblem.Closed, (error as PairingEntryException).problem)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun credentialExpiryIsReportedForBothRecoverySubmissions() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(problem(401, "credential_expired")) }
            val service = PairingSessionService(server.url("/").toString(), OkHttpClient())
            val authorizeError = runCatching {
                service.authorizeRecovery("management", "session", OwnerProof("context", "token"))
            }.exceptionOrNull()
            val completeError = runCatching {
                service.completeRecovery("management", "session", true)
            }.exceptionOrNull()
            assertTrue(authorizeError is AccessExpiredException)
            assertTrue(completeError is AccessExpiredException)
            assertEquals(2, server.requestCount)
        }
    }

    private fun problem(status: Int, code: String) = MockResponse.Builder()
        .code(status).addHeader("Content-Type", "application/problem+json")
        .body(
            """{"status":$status,"code":"$code","title":"Rejected","detail":"Rejected","requestId":"request","type":"/problems/$code"}"""
        ).build()

    private fun jsonResponse(body: String) = MockResponse.Builder().code(200)
        .addHeader("Content-Type", "application/json").body(body.trimIndent()).build()

    private fun session(confirmed: Boolean) = """
        {"sessionId":"session","receiverId":"receiver","senderId":"sender",
        "mode":"recover_receiver","state":"${if (confirmed) "credential_ready" else "awaiting_confirmation"}",
        "expiresAt":"2030-01-01T00:00:00Z","senderConfirmed":$confirmed,"receiverConfirmed":$confirmed}
    """

    private fun assertRequest(server: MockWebServer, path: String, token: String, body: String) {
        val request = server.takeRequest()
        assertEquals(path, request.target)
        assertEquals("POST", request.method)
        assertEquals("Bearer $token", request.headers["Authorization"])
        assertEquals(
            Json.parseToJsonElement(body),
            Json.parseToJsonElement(checkNotNull(request.body).utf8())
        )
    }
}
