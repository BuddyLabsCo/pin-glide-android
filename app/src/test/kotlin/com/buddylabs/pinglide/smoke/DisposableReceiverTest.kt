package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.data.service.AccountSenderService
import com.buddylabs.pinglide.data.service.OwnPairingService
import com.buddylabs.pinglide.data.service.PairingSessionService
import com.buddylabs.pinglide.data.service.ServiceSenderRevocation
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.testSenderIdentity
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.platform.crypto.PairingCryptography
import com.buddylabs.pinglide.platform.crypto.PairingQrReader
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import com.buddylabs.pinglide.platform.crypto.pairingCipher
import com.buddylabs.pinglide.platform.crypto.randomBytes
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DisposableReceiverTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun freshReceiverPairsThroughSenderDomainAndRedeemsOnlyAfterBothReports() {
        val service = PairingProtocol()
        withSender(service) { receiver, entry, pairings ->
            check(receiver.receiverId == "receiver" && receiver.receiverToken == null)
            check(receiver.pairingToken == "pairing-credential")
            receiver.pairWith(entry, "Smoke target")
            check(receiver.pairingId == "pairing" && receiver.senderId == "sender")
            check(receiver.receiverToken == "receiver-credential")
            check(receiver.pairingToken == null)
            val target = pairings.state.value.targets.single()
            check(target.pairingId == receiver.pairingId && target.keyUsable)
            check(target.alias == "Smoke target")
            check(service.redeemed)
            check(service.redemptionRequests == 1)
            val delivery = receiver.connectDelivery()
            val socket = service.deliverySocket.await()
            check(
                runCatching {
                    receiver.connectDelivery()
                }.exceptionOrNull() is IllegalStateException
            )
            check(service.deliveryUpgradeRequests == 1)
            // Revocation control is best effort; a policy close also withdraws credential use.
            check(socket.close(1008, "policy_violation"))
            check(delivery.awaitClosed() == 1008)
            check(receiver.receiverToken == null)
        }
    }

    @Test
    fun blankAliasReleasesClaimedSessionWhileSenderScopeRemainsActive() {
        val service = PairingProtocol()
        withSender(service) { receiver, entry, _ ->
            val failure = runCatching { receiver.pairWith(entry, "") }.exceptionOrNull()
            check(failure is IllegalStateException && failure !is CancellationException)
            check(entry.state.value.page == PairingEntryPage.Idle)
            service.cancelled.await()
        }
    }

    @Test
    fun receiverNeverRequestsCredentialWhenRelayClosesBeforeActivation() {
        val service = PairingProtocol(closeReceiverBeforeActivation = true)
        withSender(service) { receiver, entry, _ ->
            val failure = runCatching { receiver.pairWith(entry, "Smoke target") }.exceptionOrNull()
            check(service.receiverReported)
            check(service.redemptionRequests == 0) {
                "Receiver requested redemption without activation"
            }
            check(failure is IllegalStateException && failure !is CancellationException)
            check(receiver.receiverToken == null)
            check(
                entry.state.value.page in setOf(PairingEntryPage.Progress, PairingEntryPage.Success)
            )
        }
    }

    @Test
    fun cancelledSmokeRemovesPairingAndPermanentlyRevokesBothRegistrations() {
        val service = TeardownProtocol()
        val failure = runCatching {
            withSender(service, cleanup = true) { receiver, entry, _ ->
                receiver.pairWith(entry, "Smoke target")
                receiver.connectDelivery()
                currentCoroutineContext().cancel(
                    CancellationException("Synthetic smoke cancellation")
                )
                currentCoroutineContext().ensureActive()
            }
        }.exceptionOrNull()
        check(failure is CancellationException && failure.suppressed.isEmpty())
        check(service.removed && service.receiverRevoked && service.senderRevoked) {
            "removed=${service.removed}, receiver=${service.receiverRevoked}, sender=${service.senderRevoked}; ${failure.message}"
        }
        check(service.receiverProbed && service.senderProbed)
    }

    @Test
    fun failedReceiverRevocationFailsSmokeButStillRevokesSender() {
        val service = TeardownProtocol(failReceiverRevocation = true)
        val failure = runCatching {
            withSender(service, cleanup = true) { receiver, entry, _ ->
                receiver.pairWith(entry, "Smoke target")
            }
        }.exceptionOrNull()
        check(failure is ReceiverFixtureFailure)
        check(service.removed && !service.receiverRevoked && service.senderRevoked) {
            failure.message.orEmpty()
        }
    }

    @Test
    fun failureBeforePairingStillClaimsAndRevokesTheAllocatedReceiver() {
        val service = TeardownProtocol()
        val failure = runCatching {
            withSender(service, cleanup = true) { _, _, _ ->
                error("Synthetic failure before Pairing")
            }
        }.exceptionOrNull()
        check(failure?.message == "Synthetic failure before Pairing")
        check(service.receiverRevoked && service.senderRevoked && !service.removed)
        check(service.senderProbed)
    }

    private fun withSender(
        service: PairingProtocol,
        cleanup: Boolean = false,
        test: suspend (DisposableReceiver, PairingEntry, OwnPairings) -> Unit
    ) = runBlocking {
        withTimeout(20_000) {
            MockWebServer().use { server ->
                server.dispatcher = service
                server.start()
                val url = server.url("/").toString().removeSuffix("/")
                val client = serviceHttpClient(debug = true)
                val scope = CoroutineScope(coroutineContext + SupervisorJob())
                try {
                    val store =
                        ProtectedIdentityStore(directory.newFolder(), SmokeSnapshotProtection())
                    check(
                        store.accept(
                            0,
                            testSenderIdentity("account", "sender", "test"),
                            LoginAttempt()
                        )
                    )
                    val renewal =
                        CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
                    val pairings =
                        OwnPairings(store, OwnPairingService(url, client), renewal, scope)
                    val sessions = PairingSessionService(url, client)
                    val crypto = PairingCryptography()
                    val activation = PairingActivation(store, pairings, sessions, crypto, renewal)
                    val entry = PairingEntry(
                        store,
                        pairings,
                        sessions,
                        PairingQrReader(),
                        renewal,
                        scope,
                        activation = activation
                    )
                    if (cleanup) {
                        val inventory =
                            AccountSenders(store, renewal, AccountSenderService(url, client), scope)
                        val owner = ServiceSenderRevocation(url, client)
                        val authorization =
                            ChallengeAuthorization { challenge -> "proof-${challenge.contextId}" }
                        val revocation =
                            SenderRevocation(
                                store,
                                inventory,
                                renewal,
                                authorization,
                                owner,
                                scope,
                                owner
                            )
                        SmokeTeardown(
                            url,
                            client,
                            renewal,
                            pairings,
                            inventory,
                            revocation,
                            authorization
                        ) { authenticate ->
                            authenticate()
                        }.run("sender") { receiver -> test(receiver, entry, pairings) }
                    } else {
                        DisposableReceiver.provision(url, client).use { receiver ->
                            test(receiver, entry, pairings)
                        }
                    }
                } finally {
                    scope.cancel()
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                }
            }
        }
    }
}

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
                            deliverySocket.complete(webSocket)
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

// Keep the generated Sender key encrypted even in the host-side integration test's temporary files.
private class SmokeSnapshotProtection : SnapshotProtection() {
    private val key = randomBytes(32)

    override fun seal(
        plaintext: ByteArray,
        existingAlias: String?,
        context: String
    ): ProtectedSnapshot {
        val nonce = randomBytes(12)
        return ProtectedSnapshot(
            2,
            existingAlias ?: "test-key",
            nonce,
            pairingCipher(Cipher.ENCRYPT_MODE, key, nonce, plaintext)
        )
    }

    override fun open(snapshot: ProtectedSnapshot, context: String): ByteArray =
        pairingCipher(Cipher.DECRYPT_MODE, key, snapshot.nonce, snapshot.ciphertext)
}
