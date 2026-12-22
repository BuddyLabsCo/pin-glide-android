package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.generated.wss.PairingRelayIn
import java.util.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

internal class ReceiverRelay(
    baseUrl: String,
    client: OkHttpClient,
    token: String,
    private val sessionId: String
) : AutoCloseable {
    private val frames = Channel<String>(16)
    private val socket = client.newWebSocket(
        Request.Builder().url("$baseUrl/v2/pairing-sessions/$sessionId/events")
            .header("Authorization", "Bearer $token")
            .header("Sec-WebSocket-Protocol", "pin-glide.v2").build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (response.header("Sec-WebSocket-Protocol") != "pin-glide.v2") {
                    fail(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > 65536 || !frames.trySend(text).isSuccess) fail(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = fail(webSocket)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                frames.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                response?.close()
                frames.close(IllegalStateException("Receiver relay failed"))
            }

            private fun fail(webSocket: WebSocket) {
                frames.close(IllegalStateException("Receiver relay protocol error"))
                webSocket.cancel()
            }
        }
    )

    suspend fun receive(): String = frames.receive()

    fun send(payload: ByteArray) {
        val frame =
            PairingRelayIn(
                Base64.getEncoder().encodeToString(payload),
                sessionId,
                "pairing_relay",
                2
            )
        check(socket.send(Json.encodeToString(frame))) { "Receiver relay send failed" }
    }

    override fun close() {
        socket.cancel()
        frames.cancel()
    }
}
