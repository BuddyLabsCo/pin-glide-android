package com.buddylabs.pinglide.domain.identity

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

enum class RevocationReply { Revoked, CurrentSenderRevoked, WrongAccount, ProofFailed, Unconfirmed }

fun interface SenderRevocationService {
    suspend fun revoke(
        identity: SenderIdentity,
        senderId: String,
        proof: OwnerProof
    ): RevocationReply
}

enum class RevocationStep {
    Confirmation,
    Proof,
    Verifying,
    Submitting,
    Unconfirmed,
    Retrying,
    Revoked
}

enum class OwnerProofNotice { None, Cancelled, Failed, WrongAccount }

fun interface OwnerChallengeProvider {
    suspend fun challenge(identity: SenderIdentity, senderId: String): IdentityChallenge
}

data class SenderRevocationState(
    val selection: SenderSelection,
    val step: RevocationStep = RevocationStep.Confirmation,
    val notice: OwnerProofNotice = OwnerProofNotice.None
)

class SenderRevocation(
    private val store: IdentityStore,
    private val inventory: AccountSenders,
    private val renewal: CredentialRenewal,
    private val authorization: ChallengeAuthorization,
    private val service: SenderRevocationService,
    private val scope: CoroutineScope,
    private val ownerChallenges: OwnerChallengeProvider,
    private val now: () -> Instant = Instant::now
) {
    private val mutableState = MutableStateFlow<SenderRevocationState?>(null)
    val state = mutableState.asStateFlow()
    private var request: Job? = null

    init {
        scope.launch {
            renewal.state.collect {
                synchronized(this@SenderRevocation) {
                    val selection = state.value?.selection ?: return@collect
                    if (!renewal.isSessionCurrent(selection.owner.session)) clear()
                }
            }
        }
    }

    @Synchronized
    fun select(selection: SenderSelection) {
        if (state.value != null || inventory.state.value.selection !== selection ||
            !renewal.isSessionCurrent(selection.owner.session)
        ) {
            return
        }
        mutableState.value = SenderRevocationState(selection)
    }

    @Synchronized
    fun confirm(expected: SenderRevocationState? = state.value) {
        val current = state.value ?: return
        if (current !== expected) return
        if (current.step == RevocationStep.Confirmation) {
            mutableState.value = current.copy(step = RevocationStep.Proof)
        }
    }

    @Synchronized
    fun verify(expected: SenderRevocationState? = state.value) {
        val current = state.value ?: return
        if (current !== expected) return
        if (current.step != RevocationStep.Proof) return
        mutableState.value = current.copy(
            step = RevocationStep.Verifying,
            notice = OwnerProofNotice.None
        )
        request = scope.launch { verifyAndSubmit(current.selection) }
    }

    private suspend fun verifyAndSubmit(selection: SenderSelection) {
        try {
            val (snapshot, challenge) = withTimeout(30_000) {
                renewal.withAccess(CredentialAccess.Management) { identity ->
                    val authority = store.read()
                    checkOwner(selection, authority, identity)
                    authority to ownerChallenges.challenge(identity, selection.senderId)
                }
            }
            val identity = checkNotNull(snapshot.identity)
            checkChallengeAuthority(selection, snapshot, identity)
            require(
                challenge.purpose == IdentityPurpose.OwnerAuthentication &&
                    challenge.senderId == selection.senderId &&
                    challenge.contextId.isNotBlank() && challenge.contextId.length <= 128
            )
            val expiresAt = Instant.parse(challenge.expiresAt)
            require(now().isBefore(expiresAt))
            val idToken = authorization.authorize(challenge)
            require(idToken.isNotBlank() && idToken.length <= 65_536)
            submitAuthenticated(
                selection,
                snapshot,
                OwnerProof(challenge.contextId, idToken),
                expiresAt
            )
        } catch (_: TimeoutCancellationException) {
            failed(selection)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IdentityAuthorizationException) {
            proofFailed(
                selection,
                if (failure.reason ==
                    IdentityAuthorizationFailure.Cancelled
                ) {
                    OwnerProofNotice.Cancelled
                } else {
                    OwnerProofNotice.Failed
                }
            )
        } catch (_: Exception) {
            failed(selection)
        }
    }

    private suspend fun submitAuthenticated(
        selection: SenderSelection,
        authorized: IdentitySnapshot,
        proof: OwnerProof,
        expiresAt: Instant
    ) {
        val read = withTimeout(30_000) { inventory.awaitCurrentRead(selection) }
            ?: error("Sender inventory unavailable")
        val current = store.read()
        val absent = checkNotNull(read.senders).none { it.senderId == selection.senderId }
        val identity = if (absent) {
            checkNotNull(current.identity)
        } else {
            check(current.generation == authorized.generation)
            checkNotNull(authorized.identity)
        }
        checkOwner(selection, current, identity)
        synchronized(this) {
            if (!isCurrent(selection)) return
            check(inventory.isCurrentRead(selection, read, current))
            if (!absent) check(now().isBefore(expiresAt))
            if (!absent && state.value?.step != RevocationStep.Retrying &&
                !transition(selection, RevocationStep.Submitting)
            ) {
                return
            }
        }
        if (absent) {
            complete(selection, identity)
            return
        }
        currentCoroutineContext().ensureActive()
        val reply = withTimeout(30_000) {
            service.revoke(identity, selection.senderId, proof)
        }
        acceptReply(selection, identity, reply)
    }

    private suspend fun checkChallengeAuthority(
        selection: SenderSelection,
        authorized: IdentitySnapshot,
        identity: SenderIdentity
    ) {
        val current = store.read()
        check(current.generation == authorized.generation)
        checkOwner(selection, current, identity)
    }

    private fun checkOwner(
        selection: SenderSelection,
        snapshot: IdentitySnapshot,
        identity: SenderIdentity
    ) {
        check(isCurrent(selection))
        check(inventory.state.value.selection === selection)
        check(identity.accountId == selection.owner.accountId)
        check(identity.senderId == selection.owner.senderId)
        val current = checkNotNull(snapshot.identity)
        check(current.accountId == identity.accountId && current.senderId == identity.senderId)
        check(current.management.token == identity.management.token)
        check(snapshot.refreshState == RefreshState.Active)
        check(!renewal.isRegistrationClosed(identity))
    }

    @Synchronized
    fun retry(expected: SenderRevocationState) {
        if (state.value !== expected || expected.step != RevocationStep.Unconfirmed) return
        if (!transition(expected.selection, RevocationStep.Retrying)) return
        renewal.retrySelfRevocation(expected.selection)
        request = scope.launch { retryAndSubmit(expected.selection) }
    }

    private suspend fun retryAndSubmit(selection: SenderSelection) {
        try {
            val read = withTimeout(30_000) { inventory.reload(selection) }
            if (!isCurrent(selection)) return
            if (read == null) {
                transition(selection, RevocationStep.Unconfirmed)
                return
            }
            val snapshot = store.read()
            val identity = checkNotNull(snapshot.identity)
            check(snapshot.generation == read.owner?.generation)
            check(identity.accountId == selection.owner.accountId)
            check(identity.senderId == selection.owner.senderId)
            check(inventory.reconciled(selection) === read)
            if (!isCurrent(selection)) return
            if (checkNotNull(read.senders).none { it.senderId == selection.senderId }) {
                complete(selection, identity)
            } else {
                verifyAndSubmit(selection)
            }
        } catch (_: TimeoutCancellationException) {
            transition(selection, RevocationStep.Unconfirmed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            transition(selection, RevocationStep.Unconfirmed)
        }
    }

    private suspend fun acceptReply(
        selection: SenderSelection,
        identity: SenderIdentity,
        reply: RevocationReply
    ) {
        if (!isCurrent(selection)) return
        val retrying = state.value?.step == RevocationStep.Retrying
        when (reply) {
            RevocationReply.Revoked -> complete(selection, identity)

            RevocationReply.CurrentSenderRevoked -> try {
                if (retrying && selection.senderId == selection.owner.senderId) {
                    renewal.confirmSelfRevocation(identity, selection.owner.session)
                } else {
                    renewal.rejectAccess(
                        identity,
                        RefreshState.RegistrationRevoked,
                        selection.owner.session
                    )
                }
            } finally {
                synchronized(this) {
                    if (isCurrent(selection)) clear()
                }
            }

            RevocationReply.WrongAccount -> proofFailed(selection, OwnerProofNotice.WrongAccount)

            RevocationReply.ProofFailed -> proofFailed(selection, OwnerProofNotice.Failed)

            RevocationReply.Unconfirmed -> transition(selection, RevocationStep.Unconfirmed)
        }
    }

    private suspend fun complete(selection: SenderSelection, identity: SenderIdentity) {
        if (selection.senderId == selection.owner.senderId) {
            renewal.confirmSelfRevocation(identity, selection.owner.session)
            synchronized(this) {
                if (isCurrent(selection)) clear()
            }
        } else {
            synchronized(this) {
                if (!transition(selection, RevocationStep.Revoked)) return
                inventory.refresh()
            }
        }
    }

    @Synchronized
    private fun failed(selection: SenderSelection) {
        if (!isCurrent(selection)) return
        if (state.value?.step in setOf(RevocationStep.Submitting, RevocationStep.Retrying)) {
            transition(selection, RevocationStep.Unconfirmed)
        } else {
            proofFailed(selection, OwnerProofNotice.Failed)
        }
    }

    @Synchronized
    private fun proofFailed(selection: SenderSelection, notice: OwnerProofNotice) {
        if (!isCurrent(selection)) return
        if (state.value?.step == RevocationStep.Retrying) {
            transition(selection, RevocationStep.Unconfirmed)
        } else {
            mutableState.value = SenderRevocationState(selection, RevocationStep.Proof, notice)
        }
    }

    @Synchronized
    private fun isCurrent(selection: SenderSelection): Boolean =
        state.value?.selection === selection && renewal.isSessionCurrent(selection.owner.session)

    @Synchronized
    private fun transition(selection: SenderSelection, step: RevocationStep): Boolean {
        if (!isCurrent(selection)) return false
        if (step != RevocationStep.Retrying) renewal.finishSelfRevocation(selection)
        mutableState.value = SenderRevocationState(selection, step)
        return true
    }

    @Synchronized
    fun dismiss(expected: SenderRevocationState? = state.value) {
        if (state.value !== expected) return
        if (state.value?.step == RevocationStep.Submitting ||
            state.value?.step == RevocationStep.Retrying
        ) {
            return
        }
        clear()
        inventory.refresh()
    }

    @Synchronized
    fun close() {
        clear()
    }

    @Synchronized
    private fun clear() {
        state.value?.selection?.let(renewal::finishSelfRevocation)
        mutableState.value = null
        request?.cancel()
        request = null
        inventory.clearSelection()
    }
}
