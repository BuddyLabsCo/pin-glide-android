package com.buddylabs.pinglide.ui.pairing

import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingConnection
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingEntryException
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import com.buddylabs.pinglide.domain.pairing.PairingEvent
import com.buddylabs.pinglide.domain.pairing.PairingFailure
import com.buddylabs.pinglide.domain.pairing.PairingHandshake
import com.buddylabs.pinglide.domain.pairing.PairingQr
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.domain.pairing.PairingSession
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.pairing.PairingStore
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.ReceiverRecovery
import com.buddylabs.pinglide.domain.pairing.ReceiverRecoveryService
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.ui.home.HomePairingStore
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.home.restorationChallenge
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue

internal enum class RecoveryResult {
    Success,
    Expired,
    Mismatch,
    Cancelled,
    Rejected,
    SessionExpired,
    Unconfirmed
}

internal class PairingRecoveryFixture(
    val fullAfterRestoration: Boolean = false,
    private var failReadAfterRestoration: Boolean = false,
    private val activationCommitted: Boolean? = null,
    private val recoveryResult: RecoveryResult? = null,
    private val homeRecovery: Boolean = false
) {
    val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val now = Instant.now()
    private val expiry = now.plusSeconds(3600).toString()
    private val targets = if (fullAfterRestoration) {
        (1..4).map { remote("pairing-$it", "receiver-$it", "Device $it") }
    } else if (homeRecovery) {
        listOf(remote("retained", "retained-receiver", "Retained"))
    } else {
        emptyList()
    }
    private val store = HomePairingStore(targets, expiry)
    private val renewal =
        CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
    var cancelRestoration = false
    var logins = 0
        private set
    var confirmations = 0
        private set
    var readFailures = 0
        private set
    private val initial = PairingSession(
        "session", "receiver", "sender", "pairing", "new_receiver",
        "awaiting_confirmation", now.plusSeconds(240), false, false
    )
    private val active = PairingSession(
        "session", "receiver", "sender", "pairing", "new_receiver",
        "credential_ready", initial.expiresAt, true, true
    )
    private val pairings = OwnPairings(store, {
        when {
            logins > 0 && fullAfterRestoration ->
                targets +
                    remote("fifth", "receiver-5", "Device 5")

            logins > 0 && activationCommitted == true && confirmations > 0 ->
                listOf(remote("pairing", "receiver", "Office"))

            else -> targets
        }
    }, renewal, scope)
    private val entryStore = object : PairingStore by store {
        override suspend fun readPairings() = store.readPairings().also {
            if (failReadAfterRestoration && logins > 0 &&
                pairings.state.value.generation == it.authority.generation
            ) {
                failReadAfterRestoration = false
                readFailures++
                throw IdentityStorageException()
            }
        }
    }
    val home = HomeViewModel(
        pairings,
        SenderRestoration(
            store,
            {
                if (cancelRestoration) {
                    throw IdentityAuthorizationException(
                        IdentityAuthorizationFailure.Cancelled
                    )
                }
                "test-id-token"
            },
            { _, _, _, authorize ->
                authorize(restorationChallenge())
                logins++
                SenderIdentity(
                    "account",
                    "sender",
                    ManagementCredential("m-$logins", expiry),
                    UploadCredential("u-$logins", expiry),
                    RefreshCredential("f-$logins", expiry)
                )
            },
            renewal,
            { "Phone" }
        )
    ) { null }
    val progress = if (fullAfterRestoration || homeRecovery) {
        HomeSetup
    } else {
        object : SetupProgress by HomeSetup {
            override var state =
                SetupState(started = true, smsCompleted = true, batteryAcknowledged = true)
            override fun complete() {
                state = state.copy(completed = true)
            }
        }
    }
    var recoveryChallenges = 0
        private set
    var browserCalls = 0
        private set
    var recoveryClaims = 0
        private set
    var recoveryReports = 0
        private set
    private val sessions = object : PairingSessionService, ReceiverRecoveryService {
        override suspend fun challenge(
            identity: SenderIdentity,
            binding: RecoveryBinding
        ): IdentityChallenge {
            recoveryChallenges++
            return IdentityChallenge(
                "owner-context", "client", "https://id.invalid/discovery", "https://id.invalid",
                if (recoveryResult == RecoveryResult.Expired) {
                    Instant.EPOCH.toString()
                } else {
                    initial.expiresAt.toString()
                },
                "nonce", IdentityPurpose.OwnerAuthentication, binding.senderId,
                if (recoveryResult == RecoveryResult.Mismatch) {
                    binding.copy(receiverId = "other")
                } else {
                    binding
                }
            )
        }

        override suspend fun authorizeRecovery(
            token: String,
            sessionId: String,
            proof: OwnerProof
        ): PairingSession {
            recoveryClaims++
            if (recoveryResult == RecoveryResult.SessionExpired) {
                throw PairingEntryException(PairingEntryProblem.Closed)
            }
            if (recoveryResult == RecoveryResult.Rejected) {
                throw PairingEntryException(PairingEntryProblem.Unavailable)
            }
            return PairingSession(
                sessionId, "receiver", "sender", null, "recover_receiver",
                "awaiting_confirmation", initial.expiresAt, false, false
            )
        }

        override suspend fun completeRecovery(
            token: String,
            sessionId: String,
            keyAvailable: Boolean
        ): PairingSession {
            recoveryReports++
            assertTrue(!keyAvailable)
            if (recoveryResult == RecoveryResult.Unconfirmed) {
                throw PairingEntryException(PairingEntryProblem.Unavailable)
            }
            return PairingSession(
                sessionId, "receiver", "sender", null, "recover_receiver",
                "credential_ready", initial.expiresAt, true, true
            )
        }

        override suspend fun authorize(token: String, sessionId: String) =
            if (sessionId == "fresh-ordinary-session") {
                PairingSession(
                    sessionId, "ordinary-receiver", "sender", "ordinary-pairing", "new_receiver",
                    "awaiting_confirmation", Instant.now().plusSeconds(240), false, false
                )
            } else {
                initial
            }
        override suspend fun cancel(token: String, sessionId: String) = Unit
        override fun watch(token: String, sessionId: String) = when {
            sessionId == "fresh-ordinary-session" -> emptyFlow()

            recoveryResult != null -> flow {
                emit(
                    PairingSession(
                        sessionId, "receiver", "sender", null, "recover_receiver",
                        "awaiting_confirmation", initial.expiresAt, false, false
                    )
                )
                awaitCancellation()
            }

            confirmations == 0 -> emptyFlow()

            activationCommitted == true -> flowOf(active)

            else -> flowOf(
                PairingSession(
                    "session", "receiver", "sender", "pairing", "new_receiver",
                    "awaiting_confirmation", initial.expiresAt, false, true
                )
            )
        }
        override fun connect(token: String, sessionId: String) = object : PairingConnection {
            override val events =
                flowOf(PairingEvent.State(initial), PairingEvent.Relay(byteArrayOf(1)))
            override fun send(payload: ByteArray) = Unit
            override fun close() = Unit
        }
        override suspend fun complete(token: String, sessionId: String): PairingSession {
            confirmations++
            throw PairingServiceException(PairingFailure.LoginRequired)
        }
    }
    val pairing = PairingEntryViewModel(
        { entryScope ->
            PairingEntry(
                entryStore,
                pairings,
                sessions,
                {
                    val receiver = when (it) {
                        "fresh-recovery-session" -> "fresh-receiver"
                        "fresh-ordinary-session" -> "ordinary-receiver"
                        else -> "receiver"
                    }
                    PairingQr(it, receiver, ByteArray(65), ByteArray(32))
                },
                renewal,
                entryScope,
                activation = PairingActivation(
                    store,
                    pairings,
                    sessions,
                    {
                        object : PairingHandshake {
                            override val init = byteArrayOf(1)
                            override val messageKey = ByteArray(32) { 7 }
                            override fun confirm(payload: ByteArray) = byteArrayOf(2)
                            override fun close() = Unit
                        }
                    },
                    renewal
                ),
                recovery = recoveryResult?.let {
                    ReceiverRecovery(entryStore, sessions, sessions, renewal, {
                        browserCalls++
                        if (recoveryResult == RecoveryResult.Cancelled) {
                            throw IdentityAuthorizationException(
                                IdentityAuthorizationFailure.Cancelled
                            )
                        }
                        "signed-owner-token"
                    })
                }
            )
        },
        { null }
    )
    init {
        if (fullAfterRestoration) {
            runBlocking {
                assertTrue(
                    store.saveProvisional(
                        store.readPairings(),
                        OwnPairing(
                            "fifth",
                            "receiver-5",
                            "Device 5",
                            key = ByteArray(32),
                            provisionalSessionId = "other-session"
                        )
                    )
                )
            }
        }
    }

    fun expire() = runBlocking {
        runCatching {
            renewal.rejectAccess(
                checkNotNull(store.read().identity),
                RefreshState.LoginRequired
            )
        }
        Unit
    }

    private fun remote(id: String, receiver: String, alias: String) =
        RemotePairing(id, receiver, alias, Presence.Online, now.toString())
}
