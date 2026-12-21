package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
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
        val authorization = CurrentSenderAuthorizationService(
            "https://example.invalid",
            recordingClient(headers)
        )

        assertEquals("username", service.profile(identity))
        authorization.check(identity)
        assertEquals(listOf("Bearer management", "Bearer management"), headers)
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
                                    "sub":"account",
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
