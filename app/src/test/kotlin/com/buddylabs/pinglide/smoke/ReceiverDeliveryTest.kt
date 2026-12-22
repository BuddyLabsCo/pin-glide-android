package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.data.service.MessageDeliveryService
import com.buddylabs.pinglide.data.service.deliveryProblem
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.domain.forwarding.DeliveryAccessFailure
import com.buddylabs.pinglide.domain.forwarding.DeliveryCiphertext
import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.DeliveryOutcome
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.send
import com.buddylabs.pinglide.domain.identity.CurrentSenderRevokedException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Test

class DeliveryResponseLossTest {
    @Test
    fun lostResponseProbePreservesGenuineUploadAccessRejections() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val service = MessageDeliveryService(
                server.url("/").toString(),
                serviceHttpClient(debug = true).withLostDeliveryResponses()
            )
            val items = listOf(DeliveryItem("pairing", "receiver", DeliveryCiphertext("n", "c")))
            server.enqueue(deliveryProblem(401, "credential_expired"))
            check(
                service.send("upload", "message") { items }?.single() == DeliveryOutcome(
                    DeliveryResult.LoginRequired,
                    accessFailure = DeliveryAccessFailure.Expired
                )
            )
            server.enqueue(deliveryProblem(409, "device_registration_revoked"))
            check(
                runCatching {
                    service.send("upload", "message") { items }
                }.exceptionOrNull() is CurrentSenderRevokedException
            )
            check(server.requestCount == 2)
        }
    }
}

class ReceiverDeliveryTest {
    @Test
    fun senderObservesReceiptOfflineTimeoutAndLostResponseThroughDeliveryAdapter() = runBlocking {
        withTimeout(20_000) {
            val protocol = DeliveryProtocol()
            MockWebServer().use { server ->
                server.dispatcher = protocol
                server.start()
                val url = server.url("/").toString().removeSuffix("/")
                val client = serviceHttpClient(debug = true)
                val service = MessageDeliveryService(url, client)
                val items = listOf(
                    DeliveryItem(
                        "pairing",
                        "receiver",
                        DeliveryCiphertext("AAAAAAAAAAAAAAAA", "AAAAAAAAAAAAAAAAAAAAAA==")
                    )
                )
                suspend fun send(id: String, adapter: MessageDeliveryService = service) =
                    adapter.send("upload", id) { items }?.single()?.result

                check(send("offline") == DeliveryResult.Offline)
                ReceiverDelivery(url, client, "credential", "receiver", "sender", "pairing", {
                }).use { delivery ->
                    delivery.awaitReady()
                    protocol.connected.await()
                    check(send("received") == DeliveryResult.Received)
                    check(
                        delivery.lastReceipt.first { it?.messageId == "received" }?.senderId ==
                            "sender"
                    )
                    delivery.acknowledgeDeliveries = false
                    check(send("timeout") == DeliveryResult.AckTimeout)
                    check(
                        delivery.lastWithheldReceipt.first {
                            it?.messageId == "timeout"
                        }?.senderId ==
                            "sender"
                    )
                    check(!delivery.isClosed)
                    delivery.acknowledgeDeliveries = true
                    val lost = MessageDeliveryService(url, client.withLostDeliveryResponses())
                    check(send("lost", lost) == DeliveryResult.Uncertain)
                    check(
                        protocol.lastAcceptedReceipt?.get("messageId")?.jsonPrimitive?.content ==
                            "lost"
                    )
                    delivery.disconnect()
                    protocol.disconnected.await()
                    check(send("offline-again") == DeliveryResult.Offline)
                }
            }
        }
    }

    @Test
    fun pairingRemovalKeepsConnectionAndRevocationEndsCredentialUse() = runBlocking {
        withTimeout(10_000) {
            val protocol = DeliveryProtocol()
            MockWebServer().use { server ->
                server.dispatcher = protocol
                server.start()
                val url = server.url("/").toString().removeSuffix("/")
                val invalidated = CompletableDeferred<Unit>()
                ReceiverDelivery(
                    url,
                    serviceHttpClient(debug = true),
                    "credential",
                    "receiver",
                    "sender",
                    "pairing"
                ) { invalidated.complete(Unit) }.use { delivery ->
                    delivery.awaitReady()
                    val socket = protocol.connected.await()
                    // A readable correlation must be acknowledged even for unusable crypto fields.
                    check(
                        socket.send(
                            """{"version":2,"type":"delivery","senderId":"sender","messageId":"malformed","ciphertext":false}"""
                        )
                    )
                    check(protocol.pollReceipt("malformed") != null)
                    check(
                        socket.send(
                            """{"version":2,"type":"pairing_removed","senderId":"sender","pairingId":"pairing"}"""
                        )
                    )
                    delivery.awaitPairingRemoval()
                    check(!delivery.isClosed && !invalidated.isCompleted)
                    check(
                        socket.send(
                            """{"version":2,"type":"device_revoked","receiverId":"receiver"}"""
                        )
                    )
                    invalidated.await()
                    check(!delivery.isClosed)
                    check(socket.close(1008, "policy_violation"))
                    check(delivery.awaitClosed() == 1008)
                }
            }
        }
    }

    @Test
    fun invalidCredentialUpgradeFailsWithOnlySafeDiagnosticMetadata() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(401).body("sensitive-response").build())
            server.start()
            val invalidated = CompletableDeferred<Unit>()
            ReceiverDelivery(
                server.url("/").toString().removeSuffix("/"),
                serviceHttpClient(debug = true),
                "credential",
                "receiver",
                "sender",
                "pairing"
            ) { invalidated.complete(Unit) }.use { delivery ->
                val failure = runCatching { delivery.awaitReady() }.exceptionOrNull()
                check(failure is ReceiverFixtureFailure)
                check(
                    generateSequence<Throwable>(failure) { it.cause }.all {
                        it is ReceiverFixtureFailure &&
                            it.message == "Receiver delivery failed (HTTP 401)"
                    }
                )
                check(delivery.isClosed && invalidated.isCompleted)
            }
        }
    }
}

private class DeliveryProtocol : Dispatcher() {
    val connected = CompletableDeferred<WebSocket>()
    val disconnected = CompletableDeferred<Unit>()
    private val receipts = LinkedBlockingQueue<String>()

    @Volatile
    var lastAcceptedReceipt: JsonObject? = null
        private set

    fun pollReceipt(messageId: String): JsonObject? {
        val text = receipts.poll(1, TimeUnit.SECONDS) ?: return null
        val frame = Json.parseToJsonElement(text).jsonObject
        check(
            frame == Json.parseToJsonElement(
                """{"version":2,"type":"receipt","senderId":"sender","messageId":"$messageId"}"""
            )
        )
        return frame
    }

    override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
        "/v2/receiver/events" -> {
            check(request.headers["Authorization"] == "Bearer credential")
            check(request.headers["Sec-WebSocket-Protocol"] == "pin-glide.v2")
            MockResponse.Builder().addHeader("Sec-WebSocket-Protocol", "pin-glide.v2")
                .webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        connected.complete(webSocket)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        receipts.add(text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        disconnected.complete(Unit)
                        webSocket.close(code, null)
                    }
                }).build()
        }

        "/v2/messages" -> {
            check(request.headers["Authorization"] == "Bearer upload")
            val upload = Json.parseToJsonElement(checkNotNull(request.body).utf8()).jsonObject
            val id = upload.getValue("messageId").jsonPrimitive.content
            val status = if (!connected.isCompleted || disconnected.isCompleted) {
                "offline"
            } else {
                val item = upload.getValue("items").jsonArray.single().jsonObject
                val frame = JsonObject(
                    item + mapOf(
                        "version" to JsonPrimitive(2),
                        "type" to JsonPrimitive("delivery"),
                        "senderId" to JsonPrimitive("sender"),
                        "messageId" to JsonPrimitive(id)
                    )
                )
                check(
                    runBlocking { connected.await() }.send(frame.toString())
                )
                val receipt = pollReceipt(id)
                if (receipt == null) {
                    "ack_timeout"
                } else {
                    lastAcceptedReceipt = receipt
                    "received"
                }
            }
            val error = when (status) {
                "offline" -> """, "error":{"code":"receiver_offline","detail":"Offline"}"""
                "ack_timeout" -> """, "error":{"code":"ack_timeout","detail":"Timeout"}"""
                else -> ""
            }
            MockResponse.Builder().code(207).addHeader("Content-Type", "application/json")
                .body(
                    """{"messageId":"$id","requestId":"request","results":[{"index":0,"receiverId":"receiver","status":"$status"$error}]}"""
                )
                .build()
        }

        else -> MockResponse(code = 404)
    }
}
