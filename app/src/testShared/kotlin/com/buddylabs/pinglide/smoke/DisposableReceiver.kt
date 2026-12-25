package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.data.service.decodeSessionEvent
import com.buddylabs.pinglide.data.service.identityCalls
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.data.service.sessionView
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.domain.pairing.PairingSession
import com.buddylabs.pinglide.generated.http.api.PairingApi
import com.buddylabs.pinglide.generated.http.infrastructure.ApiResponse
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.CompleteRequest
import com.buddylabs.pinglide.generated.http.model.CreateRequest
import com.buddylabs.pinglide.generated.http.model.PairingSessionView
import com.buddylabs.pinglide.generated.http.model.RedeemRequest
import com.buddylabs.pinglide.generated.wss.CredentialReady
import com.buddylabs.pinglide.generated.wss.PairingRelayOut
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient

/** One test run's Receiver. Retain this handle for owner-authorized teardown, even on failure. */
internal class DisposableReceiver private constructor(
    private val baseUrl: String,
    private val client: OkHttpClient,
    val receiverId: String,
    val sessionId: String,
    private val expiresAt: Instant,
    initialPairingToken: String?,
    private val onCheckpoint: (ReceiverCheckpoint) -> Unit
) : AutoCloseable {
    var pairingToken: String? = initialPairingToken
        private set
    private val exchange = initialPairingToken?.let { ReceiverKeyExchange(sessionId, receiverId) }
    private var started = false
    var senderId: String? = null
        private set
    var pairingId: String? = null
        private set
    var activatedPairingId: String? = null
        private set
    private var keyFingerprint: ByteArray? = null

    @Volatile
    var receiverToken: String? = null
        private set

    private var delivery: ReceiverDelivery? = null
    val activeDelivery: ReceiverDelivery? get() = delivery?.takeUnless { it.isClosed }

    /** Called with a logged-in Sender's real PairingEntry on its owning coroutine context. */
    suspend fun pairWith(entry: PairingEntry, alias: String, host: PairingHost = PairingHost.Home) =
        participate { qr, finish ->
            entry.start(host)
            try {
                entry.scan(qr, alias)
                requirePage(entry, PairingEntryPage.Consent)
                check(entry.state.value.problem == null && entry.state.value.aliasError == null)
                coroutineScope {
                    val receiver = async { finish() }
                    entry.confirm()
                    requirePage(entry, PairingEntryPage.Success)
                    val activated = checkNotNull(entry.state.value.activatedPairingId)
                    check(activated == pairingId)
                    receiver.await()
                    check(activatedPairingId == activated)
                }
                check(entry.state.value.activatedPairingId == pairingId)
            } finally {
                if (entry.state.value.page == PairingEntryPage.Consent) entry.leave()
            }
        }

    /** Keep the Receiver live while the real Sender UI scans and confirms the QR. */
    suspend fun pairThroughUi(driveSender: suspend (String) -> Unit) = participate { qr, finish ->
        coroutineScope {
            val receiver = async { finish() }
            driveSender(qr)
            receiver.await()
        }
    }

    private suspend fun participate(pair: suspend (String, suspend () -> Unit) -> Unit) {
        check(!started && pairingToken != null) { "Receiver session already used or closed" }
        started = true
        val token = checkNotNull(pairingToken)
        safeReceiverOperation("Pairing") {
            withTimeout(120_000) {
                ReceiverRelay(baseUrl, client, token, sessionId).use { relay ->
                    // Relay traffic is live-only. Subscribe before the Sender can send its init.
                    val initial = checkNotNull(decodeSessionEvent(relay.receive(), sessionId))
                    observe(initial)
                    check(initial.state == "awaiting_authorization")
                    pair(checkNotNull(exchange).qrPayload()) { finishPairing(relay, token) }
                }
            }
        }
    }

    private suspend fun finishPairing(relay: ReceiverRelay, token: String) {
        val exchange = checkNotNull(exchange)
        val init = nextSenderRelay(relay)
        val reply = try {
            exchange.acceptInit(init)
        } finally {
            init.fill(0)
        }
        try {
            relay.send(reply)
        } finally {
            reply.fill(0)
        }
        val confirmation = nextSenderRelay(relay)
        try {
            exchange.acceptConfirmation(confirmation)
        } finally {
            confirmation.fill(0)
        }
        check(exchange.confirmed)
        keyFingerprint = pairingKeyFingerprint(exchange.messageKey)
        onCheckpoint(checkpoint())
        val api = PairingApi(baseUrl, identityCalls(client)).apply {
            accessTokenProvider = { token }
        }
        val report = api.postPairingSessionCompleteWithHttpInfo(
            sessionId,
            CompleteRequest(CompleteRequest.KeyConfirmation.confirmed)
        ).requireSuccess(200)
        val completed = sessionView(
            report.sessionId, report.receiverId, report.senderId, report.pairingId,
            report.mode.value, report.state.value, report.expiresAt,
            report.senderConfirmed, report.receiverConfirmed
        )
        observe(completed)
        check(completed.receiverConfirmed)
        if (!active(completed)) awaitActivation(relay)
        val issued = api.postPairingSessionReceiverTokenWithHttpInfo(
            sessionId,
            RedeemRequest(0, UUID.randomUUID().toString())
        ).requireSuccess(200)
        check(issued.receiverId == receiverId && issued.receiverToken.isNotBlank())
        receiverToken = issued.receiverToken
        pairingToken = null
        onCheckpoint(checkpoint())
    }

    private suspend fun nextSenderRelay(relay: ReceiverRelay): ByteArray {
        while (true) {
            val text = relay.receive()
            if (messageType(text) == "pairing_relay") {
                val frame = Json.decodeFromString<PairingRelayOut>(text)
                check(frame.version == 2L && frame.side == "sender" && frame.sessionId == sessionId)
                check(pairingId != null && senderId != null)
                return Base64.getDecoder().decode(frame.payload).also {
                    check(
                        it.size <= 8192 && Base64.getEncoder().encodeToString(it) == frame.payload
                    )
                }
            }
            val state = checkNotNull(decodeSessionEvent(text, sessionId))
            observe(state)
            check(state.state == "awaiting_confirmation")
        }
    }

    private suspend fun awaitActivation(relay: ReceiverRelay) {
        while (true) {
            val text = relay.receive()
            if (messageType(text) == "credential_ready") {
                // The contract emits this event only after both authenticated reports activate.
                val ready = Json.decodeFromString<CredentialReady>(text)
                check(
                    ready.version == 2L && ready.sessionId == sessionId &&
                        ready.receiverId == receiverId
                )
                check(Instant.parse(ready.expiresAt) == expiresAt)
                activatedPairingId = checkNotNull(pairingId)
                onCheckpoint(checkpoint())
                return
            }
            val state = checkNotNull(decodeSessionEvent(text, sessionId))
            observe(state)
            if (active(state)) return
            check(state.state == "awaiting_confirmation")
        }
    }

    private fun observe(session: PairingSession) {
        check(session.sessionId == sessionId && session.receiverId == receiverId)
        check(session.mode == "new_receiver" && session.expiresAt == expiresAt)
        check(pairingId == null || pairingId == session.pairingId)
        check(senderId == null || senderId == session.senderId)
        pairingId = session.pairingId
        senderId = session.senderId
        if (active(session)) activatedPairingId = checkNotNull(session.pairingId)
        onCheckpoint(checkpoint())
    }

    private fun active(session: PairingSession) =
        session.state == "credential_ready" && session.senderConfirmed && session.receiverConfirmed

    /** Await the committed delivery connection. Owns the socket until close. */
    suspend fun connectDelivery(): ReceiverDelivery = safeReceiverOperation("delivery") {
        val connection = synchronized(this) {
            check(delivery?.isClosed != false) { "Receiver delivery already connected" }
            ReceiverDelivery(
                baseUrl,
                client,
                checkNotNull(receiverToken),
                receiverId,
                checkNotNull(senderId),
                checkNotNull(pairingId)
            ) { receiverToken = null }.also { delivery = it }
        }
        try {
            connection.awaitReady()
            connection
        } catch (failure: Exception) {
            connection.close()
            throw failure
        }
    }

    @Synchronized
    override fun close() {
        delivery?.close()
        exchange?.close()
        receiverToken = null
        pairingToken = null
    }

    fun checkpoint(): ReceiverCheckpoint = ReceiverCheckpoint(
        receiverId,
        sessionId,
        expiresAt.toString(),
        senderId,
        pairingId,
        activatedPairingId,
        pairingToken,
        receiverToken,
        keyFingerprint
    )

    companion object {
        suspend fun provision(
            baseUrl: String,
            client: OkHttpClient = serviceHttpClient(debug = false),
            onCheckpoint: (ReceiverCheckpoint) -> Unit = {}
        ): DisposableReceiver = safeReceiverOperation("provisioning") {
            val created = PairingApi(baseUrl, identityCalls(client))
                .postPairingSessionsWithHttpInfo(CreateRequest(CreateRequest.Mode.new_receiver))
                .requireSuccess(201)
            check(created.session.mode == PairingSessionView.Mode.new_receiver)
            check(created.session.state.value == "awaiting_authorization")
            check(created.session.senderId == null && created.session.pairingId == null)
            check(!created.session.senderConfirmed && !created.session.receiverConfirmed)
            check(created.pairingToken.isNotBlank())
            DisposableReceiver(
                baseUrl,
                client,
                created.session.receiverId,
                created.session.sessionId,
                Instant.parse(created.session.expiresAt),
                created.pairingToken,
                onCheckpoint
            )
        }

        fun restore(baseUrl: String, client: OkHttpClient, checkpoint: ReceiverCheckpoint) =
            DisposableReceiver(
                baseUrl,
                client,
                checkpoint.receiverId,
                checkpoint.sessionId,
                Instant.parse(checkpoint.expiresAt),
                null,
                {}
            ).apply {
                started = true
                senderId = checkpoint.senderId
                pairingId = checkpoint.pairingId
                activatedPairingId = checkpoint.activatedPairingId
                pairingToken = checkpoint.pairingToken
                receiverToken = checkpoint.receiverToken
                keyFingerprint = checkpoint.keyFingerprint
            }
    }
}

@Serializable
internal class ReceiverCheckpoint(
    val receiverId: String,
    val sessionId: String,
    val expiresAt: String,
    val senderId: String?,
    val pairingId: String?,
    val activatedPairingId: String?,
    val pairingToken: String?,
    val receiverToken: String?,
    val keyFingerprint: ByteArray?
) {
    fun verifyKey(pairing: OwnPairing) {
        check(
            pairing.pairingId == activatedPairingId && pairing.receiverId == receiverId &&
                pairing.keyUsable
        ) { "Smoke Pairing was not restored" }
        val fingerprint = pairingKeyFingerprint(checkNotNull(pairing.key))
        try {
            check(MessageDigest.isEqual(checkNotNull(keyFingerprint), fingerprint)) {
                "Smoke Pairing key changed"
            }
        } finally {
            fingerprint.fill(0)
        }
    }
}

private fun pairingKeyFingerprint(key: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(key)

private fun messageType(text: String) = Json.parseToJsonElement(text).jsonObject
    .getValue("type").jsonPrimitive.content

internal class ReceiverFixtureFailure(message: String) : IllegalStateException(message)

private fun requirePage(entry: PairingEntry, page: PairingEntryPage) {
    val state = entry.state.value
    if (state.page != page || state.problem != null) {
        throw ReceiverFixtureFailure(
            "Sender Pairing expected $page, got ${state.page} (${state.problem})"
        )
    }
}

private fun <T> ApiResponse<T?>.requireSuccess(status: Int): T {
    check(this is Success && statusCode == status) { "Receiver HTTP operation failed" }
    return checkNotNull(data)
}

// Preserve the failure type and stack without secret-bearing messages.
@Suppress("SwallowedException")
private suspend fun <T> safeReceiverOperation(operation: String, block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: ReceiverFixtureFailure) {
    throw failure
} catch (failure: Exception) {
    // Serialization errors can contain the original secret-bearing response.
    throw IllegalStateException(
        "Receiver $operation failed (${failure.javaClass.simpleName})"
    ).apply {
        stackTrace = failure.stackTrace
    }
}
