package com.buddylabs.pinglide.smoke

import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

internal open class PairingProtocol(private val closeReceiverBeforeActivation: Boolean = false) :
    Dispatcher() {
    private val expiry = Instant.now().plusSeconds(240).toString()
    private val sockets = mutableMapOf<WebSocket, String>()
    private var claimed = false
    protected val receiverClaimed get() = claimed
    private var senderConfirmed = false
    private var receiverConfirmed = false
    private var alias = ""
    private val receiverReport = CountDownLatch(1)
    val cancelled = CompletableDeferred<Unit>()
    val deliverySocket = CompletableDeferred<WebSocket>()

    @Volatile
    protected var deliveryConnected = false
        private set
    val receiverReported: Boolean get() = receiverReport.count == 0L

    @Volatile
    var redeemed = false
        private set

    @Volatile
    var redemptionRequests = 0
        private set

    @Volatile
    var deliveryUpgradeRequests = 0
        private set

    override fun dispatch(request: RecordedRequest): MockResponse {
        // Force the Receiver to report first so the fixture must await activation before redeeming.
        if (request.target == "/v2/pairing-sessions/session/complete" &&
            request.headers["Authorization"] == "Bearer test-management"
        ) {
            check(receiverReport.await(10, TimeUnit.SECONDS))
        }
        return synchronized(this) { handle(request) }
    }

    private fun handle(request: RecordedRequest): MockResponse {
        val token = request.headers["Authorization"]
        return when (request.target) {
            "/v2/pairing-sessions" -> {
                check(token == null && body(request) == """{"mode":"new_receiver"}""")
                response(
                    201,
                    """{"session":${session()},"pairingToken":"pairing-credential","pairingTokenExpiresAt":"$expiry"}"""
                )
            }

            "/v2/pairing-sessions/session/events" -> upgrade(request, token)

            "/v2/receiver/events" -> {
                deliveryUpgradeRequests++
                check(redeemed)
                check(token == "Bearer receiver-credential")
                check(request.headers["Sec-WebSocket-Protocol"] == "pin-glide.v2")
                MockResponse.Builder().addHeader("Sec-WebSocket-Protocol", "pin-glide.v2")
                    .webSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            deliveryConnected = true
                            deliverySocket.complete(webSocket)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            deliveryConnected = false
                            webSocket.close(code, null)
                        }

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?
                        ) {
                            deliveryConnected = false
                        }
                    }).build()
            }

            "/v2/pairing-sessions/session/authorize" -> {
                check(token == "Bearer test-management")
                claimed = true
                broadcastState()
                response(200, session())
            }

            "/v2/pairing-sessions/session" -> cancelSession(request, token)

            "/v2/pairing-sessions/session/complete" -> complete(request, token)

            "/v2/pairing-sessions/session/receiver-token" -> redeem(request, token)

            "/v2/self/receivers" -> {
                check(token == "Bearer test-management")
                val items = if (senderConfirmed && receiverConfirmed) association() else ""
                response(200, """{"items":[$items]}""")
            }

            "/v2/self/pairings/pairing" -> rename(request, token)

            else -> MockResponse(code = 404)
        }
    }

    private fun cancelSession(request: RecordedRequest, token: String?): MockResponse {
        check(request.method == "DELETE" && token == "Bearer test-management" && claimed)
        cancelled.complete(Unit)
        return MockResponse(code = 204)
    }

    private fun upgrade(request: RecordedRequest, token: String?): MockResponse {
        check(request.headers["Sec-WebSocket-Protocol"] == "pin-glide.v2")
        val side = when (token) {
            "Bearer pairing-credential" -> "receiver"
            "Bearer test-management" -> "sender"
            else -> error("Unexpected relay credential")
        }
        return MockResponse.Builder().addHeader("Sec-WebSocket-Protocol", "pin-glide.v2")
            .webSocketUpgrade(peer(side)).build()
    }

    private fun redeem(request: RecordedRequest, token: String?): MockResponse {
        redemptionRequests++
        check(token == "Bearer pairing-credential" && senderConfirmed && receiverConfirmed)
        val redeem = Json.parseToJsonElement(body(request)).jsonObject
        check(redeem.getValue("attempt").jsonPrimitive.content == "0")
        check(redeem.getValue("operationId").jsonPrimitive.content.isNotBlank())
        redeemed = true
        return response(200, """{"receiverId":"receiver","receiverToken":"receiver-credential"}""")
    }

    private fun rename(request: RecordedRequest, token: String?): MockResponse {
        check(token == "Bearer test-management" && senderConfirmed && receiverConfirmed)
        alias =
            Json.parseToJsonElement(
                body(request)
            ).jsonObject.getValue("alias").jsonPrimitive.content
        return response(200, association())
    }

    private fun complete(request: RecordedRequest, token: String?): MockResponse {
        check(body(request) == """{"keyConfirmation":"confirmed"}""")
        when (token) {
            "Bearer test-management" -> senderConfirmed = true

            "Bearer pairing-credential" -> {
                receiverConfirmed = true
                if (closeReceiverBeforeActivation) {
                    // Close before releasing the Sender report so activation cannot reach the Receiver.
                    val receiver = sockets.entries.single { it.value == "receiver" }.key
                    sockets.remove(receiver)
                    check(receiver.close(1000, null))
                }
                receiverReport.countDown()
            }

            else -> error("Unexpected confirmation credential")
        }
        broadcastState()
        return response(200, session())
    }

    private fun peer(side: String) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@PairingProtocol) {
                sockets[webSocket] = side
                webSocket.send(stateFrame())
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(this@PairingProtocol) {
                val frame = Json.parseToJsonElement(text).jsonObject
                check(frame.getValue("version").jsonPrimitive.content == "2")
                check(frame.getValue("sessionId").jsonPrimitive.content == "session")
                check(frame.getValue("type").jsonPrimitive.content == "pairing_relay")
                val payload = frame.getValue("payload")
                sockets.filterValues { it != side }.keys.forEach {
                    it.send(
                        """{"version":2,"type":"pairing_relay","sessionId":"session","side":"$side","payload":$payload}"""
                    )
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(this@PairingProtocol) { sockets.remove(webSocket) }
            webSocket.close(code, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(this@PairingProtocol) { sockets.remove(webSocket) }
        }
    }

    private fun broadcastState() {
        sockets.keys.forEach { it.send(stateFrame()) }
    }

    private fun stateFrame() = """{"version":2,"type":"pairing_state","session":${session()}}"""

    private fun session(): String {
        val state = when {
            senderConfirmed && receiverConfirmed -> "credential_ready"
            claimed -> "awaiting_confirmation"
            else -> "awaiting_authorization"
        }
        val reservation = if (claimed) ", \"senderId\":\"sender\",\"pairingId\":\"pairing\"" else ""
        return """{"sessionId":"session","receiverId":"receiver","mode":"new_receiver","state":"$state",
            "expiresAt":"$expiry","senderConfirmed":$senderConfirmed,"receiverConfirmed":$receiverConfirmed$reservation}"""
    }

    private fun association() = """{"receiverId":"receiver","pairingId":"pairing","alias":"$alias",
        "presence":"offline","stateChangedAt":"$expiry"}"""

    private fun body(request: RecordedRequest) = checkNotNull(request.body).utf8()

    private fun response(status: Int, body: String) = MockResponse.Builder().code(status)
        .addHeader("Content-Type", "application/json").body(body).build()
}
