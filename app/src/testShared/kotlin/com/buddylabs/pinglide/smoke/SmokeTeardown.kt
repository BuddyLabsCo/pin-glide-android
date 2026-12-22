package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.data.service.ServiceSenderRevocation
import com.buddylabs.pinglide.data.service.identityCalls
import com.buddylabs.pinglide.data.service.serviceProblem
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.RevocationStep
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingChange
import com.buddylabs.pinglide.generated.http.api.DeliveryApi
import com.buddylabs.pinglide.generated.http.api.PairingApi
import com.buddylabs.pinglide.generated.http.infrastructure.ApiResponse
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.AuthorizeRequest
import com.buddylabs.pinglide.generated.http.model.CreateRequest
import com.buddylabs.pinglide.generated.http.model.CreatedSession
import com.buddylabs.pinglide.generated.http.model.UploadItem
import com.buddylabs.pinglide.generated.http.model.UploadRequest
import com.buddylabs.pinglide.generated.http.model.UploadResponse
import com.buddylabs.pinglide.generated.http.model.UploadResult
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import com.buddylabs.pinglide.platform.crypto.randomBytes
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Run around the disposable Receiver phase, after the smoke has registered its own Sender. */
internal class SmokeTeardown(
    private val baseUrl: String,
    private val client: OkHttpClient,
    private val renewal: CredentialRenewal,
    private val pairings: OwnPairings,
    private val inventory: AccountSenders,
    private val revocation: SenderRevocation,
    private val authorization: ChallengeAuthorization,
    private val onFailure: () -> Unit = {},
    private val authenticate: suspend (String, suspend () -> Unit) -> Unit
) {
    /** The caller supplies the Sender ID created by this run, never an existing registration. */
    suspend fun <T> run(
        senderId: String,
        checkpoint: ReceiverCheckpoint? = null,
        retainOnSuccess: Boolean = false,
        onCheckpoint: (ReceiverCheckpoint) -> Unit = {},
        test: suspend (DisposableReceiver) -> T
    ): T {
        var sender: SenderIdentity? = null
        var receiver = restoreReceiver(senderId, checkpoint)
        var probeCredential = checkpoint?.receiverToken
        var retained = false
        var failure: Throwable? = null
        try {
            withContext(NonCancellable) {
                sender = withTimeout(120_000) { currentSender(senderId) }
            }
            currentCoroutineContext().ensureActive()
            // Keep the created handle even if cancellation races the provisioning response.
            if (receiver == null) {
                withContext(NonCancellable) {
                    receiver = DisposableReceiver.provision(baseUrl, client) {
                        probeCredential = it.receiverToken ?: probeCredential
                        onCheckpoint(it)
                    }
                    onCheckpoint(checkNotNull(receiver).checkpoint())
                }
            }
            val result = test(checkNotNull(receiver))
            retained = retainOnSuccess
            return result
        } catch (problem: Throwable) {
            failure = problem
            runCatching(onFailure)
            throw problem
        } finally {
            try {
                if (retained) {
                    receiver?.close()
                } else {
                    withContext(NonCancellable) {
                        cleanup(senderId, sender, receiver, probeCredential)
                    }
                }
            } catch (problem: ReceiverFixtureFailure) {
                failure?.let(problem::addSuppressed)
                throw problem
            } finally {
                probeCredential = null
            }
        }
    }

    suspend fun cleanupOnly(senderId: String, checkpoint: ReceiverCheckpoint?) {
        withContext(NonCancellable) {
            cleanup(
                senderId,
                null,
                restoreReceiver(senderId, checkpoint),
                checkpoint?.receiverToken
            )
        }
    }

    private fun restoreReceiver(senderId: String, checkpoint: ReceiverCheckpoint?) =
        checkpoint?.let {
            check(it.senderId == null || it.senderId == senderId) { "Smoke Sender changed" }
            DisposableReceiver.restore(baseUrl, client, it)
        }

    private suspend fun currentSender(
        senderId: String,
        access: CredentialAccess = CredentialAccess.Management
    ): SenderIdentity = checkNotNull(renewal.authorize(access).identity).also {
        check(it.senderId == senderId) { "Smoke Sender changed" }
    }

    private suspend fun cleanup(
        senderId: String,
        initial: SenderIdentity?,
        receiver: DisposableReceiver?,
        probeCredential: String?
    ) {
        val failures = mutableListOf<String>()

        // Each step has its own deadline and later revocations still run after earlier failures.
        suspend fun attempt(label: String, action: suspend () -> Unit): Boolean {
            val success = runCatching { withTimeout(120_000) { action() } }.isSuccess
            if (!success) {
                runCatching(onFailure)
                failures.add(label)
            }
            return success
        }
        try {
            val original = initial ?: runCatching {
                withTimeout(120_000) { currentSender(senderId) }
            }.getOrElse { throw ReceiverFixtureFailure("Smoke cleanup failed: Sender authority") }
            var retired = original
            var pairingId = receiver?.pairingId
            if (receiver != null) {
                val delivery = receiver.activeDelivery
                attempt("Pairing removal") {
                    val sender = currentSender(original.senderId)
                    check(sender.accountId == original.accountId)
                    pairingId = removePairing(sender, receiver)
                    if (delivery != null && pairingId != null) delivery.awaitPairingRemoval()
                }
                val revoked = attempt("Receiver revocation") { revokeReceiver(original, receiver) }
                if (!revoked) attempt("Pairing Session cancellation") { cancelSession(receiver) }
                if (delivery != null) {
                    attempt("Receiver policy close") {
                        check(delivery.awaitClosed() == 1008)
                    }
                }
                attempt("Receiver authorization probes") {
                    verifyReceiver(receiver, probeCredential)
                }
                attempt("Receiver delivery rejection") {
                    if (pairingId != null) {
                        verifyRejectedDelivery(
                            currentSender(original.senderId, CredentialAccess.Upload),
                            receiver.receiverId,
                            checkNotNull(pairingId)
                        )
                    }
                }
            }
            attempt("Sender revocation") {
                retired = currentSender(original.senderId)
                check(retired.accountId == original.accountId)
                revokeSender(retired)
            }
            attempt("Sender authorization probes") {
                verifySender(retired, receiver, pairingId)
            }
        } finally {
            receiver?.close()
            revocation.close()
            inventory.close()
        }
        if (failures.isNotEmpty()) {
            throw ReceiverFixtureFailure("Smoke cleanup failed: ${failures.joinToString()}")
        }
    }

    private fun pairingApi(token: String) = PairingApi(baseUrl, identityCalls(client)).apply {
        accessTokenProvider = { token }
    }

    private suspend fun removePairing(
        sender: SenderIdentity,
        receiver: DisposableReceiver
    ): String? {
        val api = pairingApi(sender.management.token)
        val response = api.getSelfReceiversWithHttpInfo()
        check(response is Success && response.statusCode == 200)
        val association = checkNotNull(response.data).items.singleOrNull {
            it.receiverId ==
                receiver.receiverId
        }
        val activated = receiver.activatedPairingId
        check(activated == null || association?.pairingId == activated) {
            "Activated Pairing is missing or mismatched"
        }
        val id = association?.pairingId ?: return receiver.pairingId
        check(receiver.pairingId == null || receiver.pairingId == id)
        pairings.synchronize()
        val state = pairings.state.value
        check(state.owner == (sender.accountId to sender.senderId) && state.listed && !state.failed)
        check(pairings.remove(state, id) == PairingChange.Removed)
        pairings.synchronize()
        check(
            !pairings.state.value.failed && pairings.state.value.targets.none {
                it.pairingId == id
            }
        )
        return id
    }

    private suspend fun revokeReceiver(original: SenderIdentity, receiver: DisposableReceiver) {
        // An early failure can leave the allocated Receiver unowned. Claim its live session so
        // the same Account can close it. A closed session may already have been claimed.
        if (receiver.senderId == null) {
            val sender = currentSender(original.senderId)
            check(sender.accountId == original.accountId)
            pairingApi(sender.management.token).postPairingSessionAuthorizeWithHttpInfo(
                receiver.sessionId,
                AuthorizeRequest()
            )
        }
        val service = ServiceSenderRevocation(baseUrl, client)
        val (sender, challenge) = renewal.withAccess(CredentialAccess.Management) {
            check(it.senderId == original.senderId && it.accountId == original.accountId)
            it to service.challenge(it, receiver.receiverId)
        }
        authenticate(receiver.receiverId) {
            val proof = OwnerProof(challenge.contextId, authorization.authorize(challenge))
            val current = currentSender(original.senderId)
            check(current.management.token == sender.management.token)
            check(service.revoke(sender, receiver.receiverId, proof) == RevocationReply.Revoked)
        }
    }

    private suspend fun revokeSender(sender: SenderIdentity) {
        inventory.open()
        inventory.foreground()
        inventory.refresh()
        val state = inventory.state.first { !it.loading }
        check(state.canSelect && state.owner?.senderId == sender.senderId)
        val selection = checkNotNull(inventory.select(state, sender.senderId))
        revocation.select(selection)
        revocation.confirm()
        check(revocation.state.value?.step == RevocationStep.Proof)
        authenticate(sender.senderId) {
            revocation.verify()
            revocation.state.first {
                it == null || it.step == RevocationStep.Proof ||
                    it.step == RevocationStep.Unconfirmed
            }
            check(renewal.state.value == AuthorizationState.RegistrationClosed)
        }
    }

    private suspend fun verifyReceiver(receiver: DisposableReceiver, token: String?) {
        if (token != null) {
            val response = pairingApi(token).postPairingSessionsWithHttpInfo(
                CreateRequest(CreateRequest.Mode.add_sender, receiver.receiverId)
            )
            rejectSessionCreation(response, 401, "credential_invalid")
            requireUpgradeRejected("/v2/receiver/events", token, 401)
        }
        val recovery = PairingApi(baseUrl, identityCalls(client)).postPairingSessionsWithHttpInfo(
            CreateRequest(CreateRequest.Mode.recover_receiver, receiver.receiverId)
        )
        rejectSessionCreation(recovery, 404, "resource_not_found")
    }

    private suspend fun rejectSessionCreation(
        response: ApiResponse<CreatedSession?>,
        status: Int,
        code: String
    ) {
        // Close an unexpectedly admitted probe before reporting the regression.
        if (response is Success) {
            val session = checkNotNull(response.data)
            pairingApi(
                session.pairingToken
            ).deletePairingSessionWithHttpInfo(session.session.sessionId)
        }
        requireProblem(response, status, code)
    }

    private suspend fun cancelSession(receiver: DisposableReceiver) {
        val token = receiver.pairingToken ?: return
        val response = pairingApi(token).deletePairingSessionWithHttpInfo(receiver.sessionId)
        if (response is Success && response.statusCode == 204) return
        check(
            response is ClientError && response.statusCode == 410 &&
                serviceProblem(410, response.body)?.code in
                setOf("pairing_session_closed", "pairing_session_expired")
        )
    }

    private suspend fun verifyRejectedDelivery(
        sender: SenderIdentity,
        receiverId: String,
        pairingId: String
    ) {
        val response = upload(sender, receiverId, pairingId)
        check(response is Success && response.statusCode == 207)
        val result = checkNotNull(response.data).results.single()
        check(
            result.index == 0L && result.receiverId == receiverId &&
                result.status == UploadResult.Status.rejected &&
                result.error?.code == "receiver_not_authorized"
        )
    }

    private suspend fun verifySender(
        sender: SenderIdentity,
        receiver: DisposableReceiver?,
        pairingId: String?
    ) {
        val sessionId = receiver?.sessionId ?: UUID.randomUUID().toString()
        requireProblem(
            pairingApi(
                sender.management.token
            ).postPairingSessionAuthorizeWithHttpInfo(sessionId, AuthorizeRequest()),
            409,
            "device_registration_revoked"
        )
        requireUpgradeRejected(
            "/v2/pairing-sessions/$sessionId/events",
            sender.management.token,
            409
        )
        requireProblem(
            upload(
                sender,
                receiver?.receiverId ?: "unused-receiver",
                pairingId ?: "unused-pairing"
            ),
            409,
            "device_registration_revoked"
        )
    }

    private suspend fun upload(
        sender: SenderIdentity,
        receiverId: String,
        pairingId: String
    ): ApiResponse<UploadResponse?> {
        val key = randomBytes(32)
        val encrypted = try {
            encryptTestMessage(key, System.currentTimeMillis())
        } finally {
            key.fill(0)
        }
        val api = DeliveryApi(baseUrl, identityCalls(client)).apply {
            accessTokenProvider =
                { sender.upload.token }
        }
        return api.postMessagesWithHttpInfo(
            UploadRequest(
                listOf(UploadItem(encrypted.ciphertext, 1, encrypted.nonce, pairingId, receiverId)),
                UUID.randomUUID().toString()
            )
        )
    }

    private fun requireProblem(response: ApiResponse<*>, status: Int, code: String) {
        check(
            response is ClientError && response.statusCode == status &&
                serviceProblem(status, response.body)?.code == code
        ) { "Expected HTTP $status $code" }
    }

    private suspend fun requireUpgradeRejected(path: String, token: String, status: Int) {
        val result = CompletableDeferred<Int?>()
        val socket = client.newWebSocket(
            Request.Builder().url("$baseUrl$path").header("Authorization", "Bearer $token")
                .header("Sec-WebSocket-Protocol", "pin-glide.v2").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    result.complete(response.code)
                    webSocket.cancel()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    result.complete(response?.code)
                    response?.close()
                }
            }
        )
        try {
            check(
                withTimeout(15_000) {
                    result.await()
                } == status
            ) { "Expected upgrade rejection $status" }
        } finally {
            socket.cancel()
        }
    }
}
