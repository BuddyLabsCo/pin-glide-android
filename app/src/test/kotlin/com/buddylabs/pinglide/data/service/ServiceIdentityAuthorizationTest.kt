package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AccountAccessRejectedException
import com.buddylabs.pinglide.domain.identity.AccountService
import com.buddylabs.pinglide.domain.identity.AuthorizationCheckException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.CurrentSenderAuthorization
import com.buddylabs.pinglide.domain.identity.CurrentSenderAuthorizationCheck
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.LogoutRaceStore
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RenewalFailure
import com.buddylabs.pinglide.domain.identity.RenewalOperation
import com.buddylabs.pinglide.domain.identity.RenewalServiceException
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ServiceIdentityAuthorizationTest {
    private val identity = SenderIdentity(
        "account",
        "sender",
        ManagementCredential("management", "2030-01-01T00:00:00Z"),
        UploadCredential("upload", "2030-01-01T00:00:00Z"),
        RefreshCredential("refresh", "2030-01-08T00:00:00Z")
    )

    @Test
    fun profileAndAuthorizationUseManagementCredential() = runBlocking {
        val headers = CopyOnWriteArrayList<String>()
        val service = ServiceAccount("https://example.invalid", recordingClient(headers))
        val account: AccountService = service
        val authorization: CurrentSenderAuthorizationCheck = service

        assertEquals("username", account.profile(identity).nickname)
        authorization.check(identity)
        assertEquals(listOf("Bearer management", "Bearer management"), headers)
    }

    @Test
    fun profileFetchesHttpsPictureWithoutManagementCredentialAndKeepsNameOnFailure() = runBlocking {
        MockWebServer().use { server ->
            val certificate = HeldCertificate.Builder().addSubjectAlternativeName(
                "127.0.0.1"
            ).build()
            val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            server.useHttps(serverTls.sslSocketFactory())
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val trusted = HandshakeCertificates.Builder().addTrustedCertificate(
                certificate.certificate
            ).build()
            val client = serviceHttpClient(debug = false).newBuilder()
                .sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager).build()
            val origin = server.url("/").newBuilder().host("127.0.0.1").build()
            val pictureUrl = origin.resolve("/avatar.png")
            val picture = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jR1sAAAAASUVORK5CYII="
            )
            val service = ServiceAccount(origin.toString(), client, client)
            for (available in listOf(true, false)) {
                server.enqueue(
                    MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "application/json")
                        .body(
                            """{"sub":"verified-subject","email":null,"email_verified":null,
                                "preferred_username":"username","name":"Display Name",
                                "picture":"$pictureUrl"}"""
                        ).build()
                )
                server.enqueue(
                    if (available) {
                        MockResponse.Builder().code(200).addHeader("Content-Type", "image/png")
                            .body(Buffer().write(picture)).build()
                    } else {
                        MockResponse.Builder().code(503).build()
                    }
                )
                val profile = service.profile(identity)
                assertEquals("username", profile.nickname)
                if (available) {
                    assertArrayEquals(
                        picture,
                        profile.picture
                    )
                } else {
                    assertNull(profile.picture)
                }
                val getProfile = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("/v2/self/account", getProfile.target)
                assertEquals("Bearer management", getProfile.headers["Authorization"])
                val getPicture = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("/avatar.png", getPicture.target)
                assertNotNull(getPicture.handshake)
                assertNull(getPicture.headers["Authorization"])
            }
        }
    }

    @Test
    fun refreshRotationAndLogoutUseTheV2RenewalCredentialContract() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder().code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{"operationId":"operation","attempt":1,"accountId":"account",
                            "senderId":"sender",
                            "userSession":{"token":"new-m","expiresAt":"2030-01-02T00:00:00Z"},
                            "uploader":{"token":"new-u","expiresAt":"2030-01-02T00:00:00Z"},
                            "refresh":{"token":"new-f","expiresAt":"2030-01-09T00:00:00Z"}}"""
                    ).build()
            )
            server.enqueue(MockResponse.Builder().code(204).build())
            val origin = server.url("/").toString()
            val client = OkHttpClient()
            val operation = RenewalOperation(
                "operation",
                1,
                1,
                "2030-01-01T00:00:00Z",
                identity.refresh.expiresAt
            )

            val reply = CredentialRenewalService(origin, client).renew(identity.refresh, operation)
            assertEquals("operation", reply.operationId)
            assertEquals(1L, reply.attempt)
            assertEquals("new-m", reply.identity.management.token)
            assertEquals("new-u", reply.identity.upload.token)
            assertEquals("new-f", reply.identity.refresh.token)
            ServiceAccount(origin, client).logout(reply.identity.refresh)

            val refresh = server.takeRequest()
            assertEquals("/v2/auth/refresh", refresh.target)
            assertEquals(null, refresh.headers["Authorization"])
            assertEquals(
                Json.parseToJsonElement(
                    """{"operationId":"operation","attempt":1,"refreshToken":"refresh"}"""
                ),
                Json.parseToJsonElement(checkNotNull(refresh.body).utf8())
            )
            val logout = server.takeRequest()
            assertEquals("/v2/auth/logout", logout.target)
            assertEquals(null, logout.headers["Authorization"])
            assertEquals(
                Json.parseToJsonElement("""{"mode":"logout","refreshToken":"new-f"}"""),
                Json.parseToJsonElement(checkNotNull(logout.body).utf8())
            )
        }
    }

    @Test
    fun accountLookupDistinguishesInvalidCredentialFromInconclusiveStatus() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val service = ServiceAccount(server.url("/").toString(), OkHttpClient())
            for ((status, code, failure) in listOf(
                Triple(401, "credential_invalid", AccountAccessRejectedException::class.java),
                Triple(503, "service_unavailable", AuthorizationCheckException::class.java)
            )) {
                server.enqueue(
                    MockResponse.Builder().code(status)
                        .addHeader("Content-Type", "application/problem+json")
                        .body(
                            """{"code":"$code","status":$status,"detail":"Unavailable",
                                "requestId":"request","title":"Unavailable","type":"/problems/$code"}"""
                        ).build()
                )
                assertEquals(
                    failure,
                    runCatching {
                        service.check(identity)
                    }.exceptionOrNull()?.javaClass
                )
                assertEquals("Bearer management", server.takeRequest().headers["Authorization"])
            }
        }
    }

    @Test
    fun identicalInactiveAccountAndReplacedFamilyResponsesPreserveHomeRecovery() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/").toString()
            val client = OkHttpClient()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                for (detail in listOf("Confirmed Account inactive", "Credential family replaced")) {
                    val store = LogoutRaceStore(IdentitySnapshot(1, identity))
                    val renewal =
                        CredentialRenewal(store, CredentialRenewalService(origin, client), scope)
                    server.enqueue(problem("credential_invalid", detail))
                    server.enqueue(problem("credential_revoked", detail))
                    CurrentSenderAuthorization(renewal, ServiceAccount(origin, client)).check()
                    assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
                    assertEquals(RefreshState.LoginRequired, store.snapshot.refreshState)
                    assertEquals(identity, store.snapshot.identity)
                    assertEquals(listOf("pairing-key"), store.pairingKeys)
                }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun renewalRetainsDistinctCredentialRejectionReasons() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val service = CredentialRenewalService(server.url("/").toString(), OkHttpClient())
            val operation =
                RenewalOperation(
                    "operation",
                    0,
                    1,
                    "2029-01-01T00:00:00Z",
                    identity.refresh.expiresAt
                )
            for ((code, expected) in listOf(
                "credential_invalid" to RenewalFailure.CredentialInvalid,
                "credential_expired" to RenewalFailure.CredentialExpired,
                "credential_revoked" to RenewalFailure.CredentialRevoked,
                "refresh_reuse_detected" to RenewalFailure.RefreshReuseDetected
            )) {
                server.enqueue(problem(code, "Unavailable"))
                val failure = runCatching {
                    service.renew(identity.refresh, operation)
                }.exceptionOrNull()
                assertEquals(expected, (failure as RenewalServiceException).failure)
            }
        }
    }

    private fun problem(code: String, detail: String) = MockResponse.Builder().code(401)
        .addHeader("Content-Type", "application/problem+json")
        .body(
            """{"code":"$code","status":401,"detail":"$detail","requestId":"request",
            "title":"Unavailable","type":"/problems/$code"}"""
        ).build()

    @Test
    fun accountSwitchUsesOnlyManagementCredentialAndRequires204() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val service = ServiceAccount(server.url("/").toString(), OkHttpClient())
            for (status in listOf(503, 200)) {
                server.enqueue(MockResponse.Builder().code(status).build())
                assertEquals(
                    AuthorizationCheckException::class.java,
                    runCatching {
                        service.switchAccount(identity.management)
                    }.exceptionOrNull()?.javaClass
                )
            }
            server.enqueue(MockResponse.Builder().code(204).build())
            service.switchAccount(identity.management)
            repeat(3) {
                val request = server.takeRequest()
                assertEquals("/v2/auth/logout", request.target)
                assertEquals("Bearer management", request.headers["Authorization"])
                assertEquals(
                    Json.parseToJsonElement("""{"mode":"switch_account"}"""),
                    Json.parseToJsonElement(checkNotNull(request.body).utf8())
                )
            }
        }
    }

    private fun recordingClient(headers: MutableList<String>): Call.Factory {
        val client = OkHttpClient()
        return Call.Factory { request ->
            headers += checkNotNull(request.header("Authorization"))
            object : Call by client.newCall(request) {
                override fun enqueue(responseCallback: Callback) {
                    responseCallback.onResponse(
                        this,
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(
                                """{
                                    "sub":"verified-oidc-subject",
                                    "email":null,
                                    "email_verified":null,
                                    "preferred_username":"username",
                                    "name":"Display Name",
                                    "picture":null
                                }
                                """.trimIndent().toResponseBody("application/json".toMediaType())
                            )
                            .build()
                    )
                }
            }
        }
    }
}
