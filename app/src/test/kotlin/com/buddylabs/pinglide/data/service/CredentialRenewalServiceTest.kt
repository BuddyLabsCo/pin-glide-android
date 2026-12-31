package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RenewalFailure
import com.buddylabs.pinglide.domain.identity.RenewalOperation
import com.buddylabs.pinglide.domain.identity.RenewalServiceException
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialRenewalServiceTest {
    private val identity = SenderIdentity(
        "account",
        "sender",
        ManagementCredential("management", "2030-01-01T00:00:00Z"),
        UploadCredential("upload", "2030-01-01T00:00:00Z"),
        RefreshCredential("refresh", "2030-01-08T00:00:00Z")
    )
    private val operation = RenewalOperation(
        "operation",
        0,
        1,
        "2029-01-01T00:00:00Z",
        identity.refresh.expiresAt
    )

    @Test
    fun preSendConnectFailureIsNotSent() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).build()
        val service = CredentialRenewalService("http://127.0.0.1:$port/", client)

        val failure = runCatching {
            service.renew(identity.refresh, operation)
        }.exceptionOrNull()

        assertEquals(RenewalFailure.NotSent, (failure as RenewalServiceException).failure)
    }

    @Test
    fun postSendConnectionDropRemainsUncertainAndIsNotRetried() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            )
            val service = CredentialRenewalService(server.url("/").toString(), OkHttpClient())

            val failure = runCatching {
                service.renew(identity.refresh, operation)
            }.exceptionOrNull()

            assertEquals(RenewalFailure.Uncertain, (failure as RenewalServiceException).failure)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun nonAuthoritativeErrorsStayUncertainWhileOperationConflictsRequireRecovery() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val service = CredentialRenewalService(server.url("/").toString(), OkHttpClient())
            val cases = listOf(
                Triple(408, problem(408, "request_timeout"), RenewalFailure.Uncertain),
                Triple(429, problem(429, "rate_limited"), RenewalFailure.Uncertain),
                Triple(403, proxyPage(403), RenewalFailure.Uncertain),
                Triple(404, proxyPage(404), RenewalFailure.Uncertain),
                Triple(401, proxyPage(401), RenewalFailure.Uncertain),
                Triple(409, proxyPage(409), RenewalFailure.Uncertain),
                Triple(503, problem(503, "service_unavailable"), RenewalFailure.Uncertain),
                Triple(409, problem(409, "operation_superseded"), RenewalFailure.RecoveryRequired),
                Triple(409, problem(409, "operation_mismatch"), RenewalFailure.RecoveryRequired),
                Triple(409, problem(409, "device_registration_revoked"), RenewalFailure.Revoked)
            )
            for ((status, response, expected) in cases) {
                server.enqueue(response)
                val failure = runCatching {
                    service.renew(identity.refresh, operation)
                }.exceptionOrNull()
                assertEquals(
                    "status $status",
                    expected,
                    (failure as RenewalServiceException).failure
                )
            }
            assertEquals(cases.size, server.requestCount)
        }
    }

    private fun problem(status: Int, code: String) = MockResponse.Builder().code(status)
        .addHeader("Content-Type", "application/problem+json")
        .body(
            """{"code":"$code","status":$status,"detail":"Unavailable","requestId":"request",
            "title":"Unavailable","type":"/problems/$code"}"""
        ).build()

    private fun proxyPage(status: Int) = MockResponse.Builder().code(status)
        .addHeader("Content-Type", "text/html")
        .body("<html>temporary proxy failure</html>").build()
}
