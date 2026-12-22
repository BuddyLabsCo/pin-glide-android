package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.data.service.AccountSenderService
import com.buddylabs.pinglide.data.service.OwnPairingService
import com.buddylabs.pinglide.data.service.PairingSessionService
import com.buddylabs.pinglide.data.service.ServiceSenderRevocation
import com.buddylabs.pinglide.data.service.serviceHttpClient
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.testSenderIdentity
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.IdentityStore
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
import javax.crypto.Cipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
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
        check(service.receiverRevocationAttempts == 1)
        check(failure.message.orEmpty().contains("Receiver revocation"))
        check(service.removed && !service.receiverRevoked && service.senderRevoked) {
            failure.message.orEmpty()
        }
    }

    @Test
    fun failedInitialAuthorityReadStillRevokesTheRegisteredSender() {
        val service = TeardownProtocol()
        val failure = runCatching {
            withSender(service, cleanup = true, failedAuthorityReads = 1) { _, _, _ ->
                error("Receiver phase must not start")
            }
        }.exceptionOrNull()
        check(
            failure is AuthorizationException &&
                failure.outcome == AuthorizationState.StorageUnavailable
        )
        check(!service.receiverProvisioned && service.senderRevoked && service.senderProbed)
    }

    @Test
    fun unavailableAuthorityDuringCleanupReportsFailure() {
        val service = TeardownProtocol()
        val failure = runCatching {
            withSender(service, cleanup = true, failedAuthorityReads = 2) { _, _, _ ->
                error("Receiver phase must not start")
            }
        }.exceptionOrNull()
        check(
            failure is ReceiverFixtureFailure &&
                failure.message.orEmpty().contains("Sender authority")
        )
        check(!service.receiverProvisioned && !service.senderRevoked)
    }

    @Test
    fun missingActivatedPairingFailsRemovalButStillRevokesBothRegistrations() {
        val service = TeardownProtocol()
        val failure = runCatching {
            withSender(service, cleanup = true) { receiver, entry, _ ->
                receiver.pairWith(entry, "Smoke target")
                receiver.connectDelivery().disconnect()
                service.hidePairing = true
            }
        }.exceptionOrNull()
        check(
            failure is ReceiverFixtureFailure &&
                failure.message.orEmpty().contains("Pairing removal")
        )
        check(!service.removed && service.receiverRevoked && service.senderRevoked)
        check(service.receiverProbed && service.senderProbed)
    }

    @Test
    fun closingPairedReceiverDoesNotDiscardTeardownProbeCredential() {
        val service = TeardownProtocol()
        withSender(service, cleanup = true) { receiver, entry, _ ->
            receiver.pairWith(entry, "Smoke target")
            receiver.close()
            check(receiver.receiverToken == null)
        }
        check(service.removed && service.receiverRevoked && service.senderRevoked)
        check(service.receiverProbed && service.senderProbed)
    }

    @Test
    fun reconstructedReceiverReconnectsAndIsCleanedUpAfterCheckpointRoundTrip() {
        val service = TeardownProtocol()
        withFixture(service) { fixture ->
            val codec = checkpointCodec()
            var envelope = codec.encode(RestartCheckpoint(1, "sender"))
            fixture.teardown.run(
                "sender",
                retainOnSuccess = true,
                onCheckpoint = { envelope = codec.encode(RestartCheckpoint(1, "sender", it)) }
            ) { it.pairWith(fixture.entry, "Smoke target") }
            val saved = codec.decode(envelope)
            val checkpoint = checkNotNull(saved.receiver)
            check(saved.senderId == "sender" && saved.processId == 1)
            val pairing = fixture.store.readPairings().items.single()
            checkpoint.verifyKey(pairing)
            val substituted = checkNotNull(pairing.key).copyOf().apply {
                this[0] =
                    (this[0].toInt() xor 1).toByte()
            }
            try {
                val failure = runCatching { checkpoint.verifyKey(pairing.copy(key = substituted)) }
                check(failure.exceptionOrNull()?.message == "Smoke Pairing key changed")
            } finally {
                substituted.fill(0)
            }
            check(!service.removed && !service.receiverRevoked && !service.senderRevoked)
            fixture.teardown.run("sender", checkpoint) { receiver ->
                check(receiver.pairingId == "pairing" && receiver.senderId == "sender")
                check(
                    receiver.pairingToken == null && receiver.receiverToken == "receiver-credential"
                )
                fixture.pairings.synchronize()
                check(fixture.pairings.state.value.targets.single().keyUsable)
                receiver.connectDelivery()
            }
        }
        check(service.removed && service.receiverRevoked && service.senderRevoked)
        check(service.receiverProbed && service.senderProbed)
        check(service.redemptionRequests == 1 && service.receiverProvisionRequests == 1)
    }

    @Test
    fun interruptedAfterActivationRecoversAndRevokesBothRegistrations() {
        val service = TeardownProtocol()
        withFixture(service) { fixture ->
            val codec = checkpointCodec()
            var activationEnvelope: ByteArray? = null
            lateinit var interrupted: ByteArray
            fixture.teardown.run(
                "sender",
                retainOnSuccess = true,
                onCheckpoint = {
                    if (activationEnvelope == null && it.activatedPairingId != null &&
                        it.receiverToken == null
                    ) {
                        activationEnvelope = codec.encode(RestartCheckpoint(1, "sender", it))
                    }
                }
            ) {
                it.pairWith(fixture.entry, "Smoke target")
                interrupted = checkNotNull(activationEnvelope)
            }
            check(!service.removed && !service.senderRevoked && !service.receiverRevoked)
            recoverSmokeRun(
                codec.decode(interrupted),
                fixture.store::read,
                fixture.teardown::cleanupOnly
            )
        }
        check(service.removed && service.receiverRevoked && service.senderRevoked)
        check(service.senderProbed && service.receiverProvisionRequests == 1)
    }

    @Test
    fun interruptedAfterProvisioningClaimsAndRevokesTheUnpairedReceiver() {
        val service = TeardownProtocol()
        withFixture(service) { fixture ->
            val codec = checkpointCodec()
            var envelope: ByteArray? = null
            lateinit var interrupted: ByteArray
            fixture.teardown.run(
                "sender",
                retainOnSuccess = true,
                onCheckpoint = { envelope = codec.encode(RestartCheckpoint(1, "sender", it)) }
            ) {
                check(it.senderId == null)
                interrupted = checkNotNull(envelope)
            }
            recoverSmokeRun(
                codec.decode(interrupted),
                fixture.store::read,
                fixture.teardown::cleanupOnly
            )
        }
        check(!service.removed && service.receiverRevoked && service.senderRevoked)
        check(service.senderProbed && service.receiverProvisionRequests == 1)
    }

    @Test
    fun failedFirstProtectedReadAfterLoginRevokesSenderWithoutProvisioningReceiver() {
        val service = TeardownProtocol()
        withFixture(service, failedAuthorityReads = 1) { fixture ->
            val codec = checkpointCodec()
            val marker = codec.decode(codec.encode(RestartCheckpoint(1)))
            var original: IdentityStorageException? = null
            val failure = runCatching {
                withSmokeFailureCleanup({
                    recoverSmokeRun(marker, fixture.authority::read, fixture.teardown::cleanupOnly)
                }) {
                    try {
                        fixture.authority.read()
                    } catch (failure: IdentityStorageException) {
                        original = failure
                        throw failure
                    }
                    error("Receiver phase must not start")
                }
            }.exceptionOrNull()
            check(failure is IdentityStorageException && failure === original)
            check(failure.suppressed.isEmpty())
        }
        check(!service.receiverProvisioned && service.senderRevoked && service.senderProbed)
    }

    @Test
    fun malformedCheckpointEnvelopeDoesNotExposeCiphertextInFailure() {
        val failure = runCatching {
            checkpointCodec().decode(
                """{"version":2,"keyAlias":"test-key","nonce":[],"ciphertext":[1,"CIPHERTEXT_SENTINEL""""
                    .encodeToByteArray()
            )
        }.exceptionOrNull()
        check(failure?.message == "Smoke checkpoint could not be decoded")
        check(!failure.stackTraceToString().contains("CIPHERTEXT_SENTINEL"))
    }

    @Test
    fun failureBeforePairingStillClaimsAndRevokesTheAllocatedReceiver() {
        val service = TeardownProtocol()
        var observedBeforeCleanup = false
        val failure = runCatching {
            withFixture(service, onFailure = { observedBeforeCleanup = !service.receiverRevoked }) {
                it.teardown.run("sender") { error("Synthetic failure before Pairing") }
            }
        }.exceptionOrNull()
        check(observedBeforeCleanup && failure?.message == "Synthetic failure before Pairing")
        check(service.receiverRevoked && service.senderRevoked && !service.removed)
        check(service.senderProbed)
    }

    private fun withSender(
        service: PairingProtocol,
        cleanup: Boolean = false,
        failedAuthorityReads: Int = 0,
        test: suspend (DisposableReceiver, PairingEntry, OwnPairings) -> Unit
    ) = withFixture(service, failedAuthorityReads) { fixture ->
        if (cleanup) {
            fixture.teardown.run("sender") { test(it, fixture.entry, fixture.pairings) }
        } else {
            DisposableReceiver.provision(fixture.url, fixture.client).use { receiver ->
                test(receiver, fixture.entry, fixture.pairings)
            }
        }
    }

    private fun checkpointCodec() =
        SmokeCheckpointCodec(SmokeSnapshotProtection(), "test-key", "run")

    private fun withFixture(
        service: PairingProtocol,
        failedAuthorityReads: Int = 0,
        onFailure: () -> Unit = {},
        test: suspend (SmokeFixture) -> Unit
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
                    val authority = object : IdentityStore by store {
                        private var failuresRemaining = failedAuthorityReads

                        override suspend fun read(): IdentitySnapshot {
                            if (failuresRemaining > 0) {
                                failuresRemaining--
                                throw IdentityStorageException()
                            }
                            return store.read()
                        }
                    }
                    val renewal =
                        CredentialRenewal(authority, { _, _ -> error("Unexpected renewal") }, scope)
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
                    val inventory =
                        AccountSenders(store, renewal, AccountSenderService(url, client), scope)
                    val owner = ServiceSenderRevocation(url, client)
                    var authenticationTarget: String? = null
                    val authorization = ChallengeAuthorization { challenge ->
                        check(challenge.senderId == authenticationTarget)
                        "proof-${challenge.contextId}"
                    }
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
                    val teardown = SmokeTeardown(
                        url,
                        client,
                        renewal,
                        pairings,
                        inventory,
                        revocation,
                        authorization,
                        onFailure
                    ) { target, authenticate ->
                        check(authenticationTarget == null)
                        authenticationTarget = target
                        try {
                            authenticate()
                        } finally {
                            authenticationTarget = null
                        }
                    }
                    test(SmokeFixture(url, client, store, authority, entry, pairings, teardown))
                } finally {
                    scope.cancel()
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                }
            }
        }
    }
}

private class SmokeFixture(
    val url: String,
    val client: OkHttpClient,
    val store: ProtectedIdentityStore,
    val authority: IdentityStore,
    val entry: PairingEntry,
    val pairings: OwnPairings,
    val teardown: SmokeTeardown
)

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
