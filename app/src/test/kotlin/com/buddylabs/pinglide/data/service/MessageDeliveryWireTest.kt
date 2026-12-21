package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.TestCiphertext
import com.buddylabs.pinglide.domain.forwarding.TestMessageResult
import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.CurrentSenderRevokedException
import com.buddylabs.pinglide.domain.pairing.PairingFailure
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.generated.http.infrastructure.Serializer
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageDeliveryWireTest {
    private val serviceJson = Serializer.kotlinxSerializationJson

    @Test
    fun v2MessageUploadMapsIndexedOutcomesAndUsesOnlyCiphertextRoutingFields() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{"messageId":"message","requestId":"request","results":[
                          {"index":1,"status":"offline","receiverId":"two",
                           "error":{"code":"receiver_offline","detail":"Offline"}},
                          {"index":0,"status":"received","receiverId":"one"}]}"""
                    ).build()
            )
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            val results = service.send("upload", "message") {
                listOf(
                    DeliveryItem("p1", "one", TestCiphertext("n1", "c1")),
                    DeliveryItem("p2", "two", TestCiphertext("n2", "c2"))
                )
            }
            assertEquals(listOf(TestMessageResult.Received, TestMessageResult.Offline), results)
            val request = server.takeRequest()
            assertEquals("/v2/messages", request.target)
            assertEquals("Bearer upload", request.headers["Authorization"])
            assertEquals(
                serviceJson.parseToJsonElement(
                    """{"messageId":"message","items":[
                       {"ciphertext":"c1","cryptoVersion":1,"nonce":"n1","pairingId":"p1",
                        "receiverId":"one"},
                       {"ciphertext":"c2","cryptoVersion":1,"nonce":"n2","pairingId":"p2",
                        "receiverId":"two"}]}"""
                ),
                serviceJson.parseToJsonElement(checkNotNull(request.body).utf8())
            )
        }
    }

    @Test
    fun recoveryCannotSubmitAnItemRemovedFromTheSelectedBatch() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(deliveryUnavailable())
            server.enqueue(deliveryUnavailable())
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            val items = mutableListOf(
                DeliveryItem("p1", "one", TestCiphertext("n1", "c1")),
                DeliveryItem("p2", "two", TestCiphertext("n2", "c2"))
            )
            var selections = 0
            val results = service.send("upload", "message") {
                if (++selections == 2) items.removeAt(0)
                items
            }
            assertNull(results)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun wholeRequestUncertaintyRecoversTheIdenticalEnvelopeOnce() = runBlocking {
        for (first in listOf(
            deliveryUnavailable(),
            MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        )) {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(first)
                server.enqueue(deliveryUnavailable())
                val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
                val results = service.send("upload", "message") {
                    listOf(DeliveryItem("p1", "one", TestCiphertext("n1", "c1")))
                }
                assertEquals(listOf(TestMessageResult.Uncertain), results)
                assertEquals(2, server.requestCount)
                val initial = server.takeRequest()
                val recovery = server.takeRequest()
                assertEquals(initial.body?.utf8(), recovery.body?.utf8())
                assertEquals(initial.headers["Authorization"], recovery.headers["Authorization"])
            }
        }
    }

    @Test
    fun terminalResultsKeepInputIndexesIncludingDuplicateReceivers() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                deliveryResults(
                    """{"index":2,"receiverId":"other","status":"ack_timeout",
                          "error":{"code":"ack_timeout","detail":"Timeout"}},
                       {"index":1,"receiverId":"same","status":"rejected",
                          "error":{"code":"duplicate_receiver","detail":"Duplicate"}},
                       {"index":0,"receiverId":"same","status":"rejected",
                          "error":{"code":"duplicate_receiver","detail":"Duplicate"}}"""
                )
            )
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            val results = service.send("upload", "message") {
                listOf(
                    DeliveryItem("p1", "same", TestCiphertext("n1", "c1")),
                    DeliveryItem("p2", "same", TestCiphertext("n2", "c2")),
                    DeliveryItem("p3", "other", TestCiphertext("n3", "c3"))
                )
            }
            assertEquals(
                listOf(
                    TestMessageResult.DuplicateTarget,
                    TestMessageResult.DuplicateTarget,
                    TestMessageResult.AckTimeout
                ),
                results
            )
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun malformedIndexesAndReceiverMismatchesCannotEraseOtherTerminalResults() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                deliveryResults(
                    """{"index":0,"receiverId":"one","status":"received"},
                       {"index":1,"receiverId":"two","status":"received"},
                       {"index":1,"receiverId":"two","status":"received"},
                       {"index":2,"receiverId":"wrong","status":"received"}"""
                )
            )
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            val results = service.send("upload", "message") {
                listOf(
                    DeliveryItem("p1", "one", TestCiphertext("n1", "c1")),
                    DeliveryItem("p2", "two", TestCiphertext("n2", "c2")),
                    DeliveryItem("p3", "three", TestCiphertext("n3", "c3"))
                )
            }
            assertEquals(
                listOf(
                    TestMessageResult.Received,
                    TestMessageResult.Uncertain,
                    TestMessageResult.Uncertain
                ),
                results
            )
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun responseBodyFailureAndMalformedSuccessNeverTriggerRecovery() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (response in listOf(
                deliveryResults("""{"index":0,"receiverId":"one","status":"received"}""")
                    .newBuilder().onResponseBody(SocketEffect.CloseSocket()).build(),
                deliveryResults("malformed")
            )) {
                server.enqueue(response)
                val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
                val results = service.send("upload", "message") {
                    listOf(DeliveryItem("p1", "one", TestCiphertext("n1", "c1")))
                }
                assertEquals(listOf(TestMessageResult.Uncertain), results)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun unsupportedHttpResponseIsNotANoResponseTransportFailure() = runBlocking {
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(207).message("Response")
                .header("Content-Type", "text/html")
                .body("Unsupported response".toResponseBody())
                .build()
        }.build()
        val service = TestDeliveryService("https://delivery.test", client)
        val results = service.send("upload", "message") {
            listOf(DeliveryItem("p1", "one", TestCiphertext("n1", "c1")))
        }
        assertEquals(listOf(TestMessageResult.Uncertain), results)
        assertEquals(1, calls)
    }

    @Test
    fun wholeRequestErrorsUseStableCodesAndNeverResend() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            suspend fun send() = service.send("upload", "message") {
                listOf(DeliveryItem("p1", "one", TestCiphertext("n1", "c1")))
            }
            for ((status, code) in listOf(400 to "invalid_request", 422 to "validation_failed")) {
                server.enqueue(problem(status, code))
                assertEquals(listOf(TestMessageResult.RequestError), send())
            }
            server.enqueue(problem(503, "service_unavailable"))
            assertEquals(listOf(TestMessageResult.Uncertain), send())
            server.enqueue(problem(401, "credential_expired"))
            assertEquals(
                AccessExpiredException::class.java,
                runCatching {
                    send()
                }.exceptionOrNull()?.javaClass
            )
            server.enqueue(problem(401, "credential_invalid"))
            assertEquals(
                PairingFailure.LoginRequired,
                (
                    runCatching {
                        send()
                    }.exceptionOrNull() as PairingServiceException
                    ).failure
            )
            server.enqueue(problem(409, "device_registration_revoked"))
            assertEquals(
                CurrentSenderRevokedException::class.java,
                runCatching {
                    send()
                }.exceptionOrNull()?.javaClass
            )
            assertEquals(6, server.requestCount)
        }
    }

    @Test
    fun requestRejectionDuringRecoveryKeepsOriginalDeliveryUncertain() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(deliveryUnavailable())
            server.enqueue(problem(422, "validation_failed"))
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            val results = service.send("upload", "message") {
                listOf(DeliveryItem("p1", "one", TestCiphertext("n1", "c1")))
            }
            assertEquals(listOf(TestMessageResult.Uncertain), results)
            assertEquals(2, server.requestCount)
        }
    }

    private fun deliveryUnavailable() = problem(503, "delivery_status_unavailable")

    private fun deliveryResults(results: String) = MockResponse.Builder()
        .code(207)
        .addHeader("Content-Type", "application/json")
        .body("""{"messageId":"message","requestId":"request","results":[$results]}""")
        .build()

    private fun problem(status: Int, code: String) = MockResponse.Builder()
        .code(status)
        .addHeader("Content-Type", "application/problem+json")
        .body(
            """{"status":$status,"code":"$code","requestId":"request",
               "title":"Problem","detail":"Problem","type":"/problems/problem"}"""
        ).build()
}
