package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.generated.wss.DeviceRevoked
import com.buddylabs.pinglide.generated.wss.PairingRemoved
import com.buddylabs.pinglide.generated.wss.Receipt
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** Live protocol-only delivery. OkHttp handles native Ping/Pong while the socket is open. */
internal class ReceiverDelivery(
    baseUrl: String,
    client: OkHttpClient,
    token: String,
    private val receiverId: String,
    private val senderId: String,
    private val pairingId: String,
    private val invalidateCredential: () -> Unit
) : AutoCloseable {
    private val ready = CompletableDeferred<Unit>()
    private val closed = CompletableDeferred<Int>()
    private val removed = CompletableDeferred<Unit>()
    private val receipt = MutableStateFlow<Receipt?>(null)
    private val withheldReceipt = MutableStateFlow<Receipt?>(null)
    val lastReceipt = receipt.asStateFlow()
    val lastWithheldReceipt = withheldReceipt.asStateFlow()
    val isClosed: Boolean get() = closed.isCompleted

    /** Set false for an acknowledgement-timeout probe while keeping the Receiver online. */
    @Volatile
    var acknowledgeDeliveries = true
    private var revoked = false

    private val socket = client.newWebSocket(
        Request.Builder().url("$baseUrl/v2/receiver/events")
            .header("Authorization", "Bearer $token")
            .header("Sec-WebSocket-Protocol", "pin-glide.v2").build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (response.header("Sec-WebSocket-Protocol") == "pin-glide.v2") {
                    ready.complete(Unit)
                } else {
                    webSocket.cancel()
                    fail("Receiver delivery subprotocol mismatch")
                }
            }

            @Suppress("SwallowedException")
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val frame = Json.parseToJsonElement(text) as? JsonObject ?: error("Frame")
                    val version = frame["version"] as? JsonPrimitive
                    check(version?.isString == false && version.longOrNull == 2L)
                    when (frame.correlation("type")) {
                        "delivery" -> acknowledge(webSocket, frame)

                        "pairing_removed" -> {
                            val event = Json.decodeFromJsonElement<PairingRemoved>(frame)
                            if (event.senderId == senderId && event.pairingId == pairingId) {
                                removed.complete(Unit)
                            }
                        }

                        "device_revoked" -> {
                            val event = Json.decodeFromJsonElement<DeviceRevoked>(frame)
                            check(event.receiverId == receiverId)
                            revoked = true
                            invalidateCredential()
                        }

                        else -> error("Frame type")
                    }
                } catch (_: Exception) {
                    // Parsing failures can contain the original frame. Never propagate them.
                    webSocket.close(1002, null)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                webSocket.close(1002, null)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (code == 1008) invalidateCredential()
                webSocket.close(if (code == 1005) 1000 else code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.complete(code)
                endWaits("Receiver delivery closed ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code
                response?.close()
                if (status == 401) invalidateCredential()
                fail("Receiver delivery failed (HTTP ${status ?: "unavailable"})")
            }
        }
    )

    private fun acknowledge(webSocket: WebSocket, frame: JsonObject) {
        val arrival =
            Receipt(frame.correlation("messageId"), frame.correlation("senderId"), "receipt", 2)
        check(!revoked)
        if (acknowledgeDeliveries) {
            check(webSocket.send(Json.encodeToString(arrival))) { "Receiver Receipt send failed" }
            receipt.value = arrival
        } else {
            withheldReceipt.value = arrival
        }
    }

    private fun JsonObject.correlation(name: String): String =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotEmpty() && '\u0000' !in it } ?: error("Missing correlation")

    suspend fun awaitReady() = withTimeout(15_000) { ready.await() }

    suspend fun awaitPairingRemoval() = withTimeout(15_000) { removed.await() }

    suspend fun awaitClosed(): Int = withTimeout(15_000) { closed.await() }

    suspend fun disconnect() {
        socket.close(1000, null)
        try {
            check(awaitClosed() == 1000) { "Receiver delivery did not close normally" }
        } finally {
            close()
        }
    }

    private fun endWaits(message: String) {
        ready.completeExceptionally(ReceiverFixtureFailure(message))
        removed.completeExceptionally(ReceiverFixtureFailure(message))
    }

    private fun fail(message: String) {
        closed.completeExceptionally(ReceiverFixtureFailure(message))
        endWaits(message)
    }

    override fun close() {
        socket.cancel()
        fail("Receiver delivery stopped")
    }
}

/** Exercise Sender uncertainty by losing a 207 upload response after the real Service handles it. */
internal fun OkHttpClient.withLostDeliveryResponses(): OkHttpClient = newBuilder()
    .addInterceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        if (response.code == 207 && request.method == "POST" &&
            request.url.encodedPath == "/v2/messages"
        ) {
            response.close()
            throw IOException("Synthetic delivery response loss")
        }
        response
    }.build()
