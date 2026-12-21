package com.buddylabs.pinglide.domain.pairing

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.CurrentSenderRevokedException
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.withAccessSnapshot
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeout

interface ReceiverRecoveryService {
    suspend fun challenge(identity: SenderIdentity, binding: RecoveryBinding): IdentityChallenge

    suspend fun authorizeRecovery(
        token: String,
        sessionId: String,
        proof: OwnerProof
    ): PairingSession

    suspend fun completeRecovery(
        token: String,
        sessionId: String,
        keyAvailable: Boolean
    ): PairingSession
}

class ReceiverRecovery(
    private val store: PairingStore,
    private val sessions: PairingSessionService,
    private val service: ReceiverRecoveryService,
    private val renewal: CredentialRenewal,
    private val authorization: ChallengeAuthorization,
    private val clock: Clock = Clock.systemUTC()
) {
    internal suspend fun attempt(binding: RecoveryBinding): RecoveryAttempt = try {
        recover(binding)
    } catch (_: TimeoutCancellationException) {
        RecoveryAttempt(PairingEntryProblem.Unavailable, binding.generation)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: PairingEntryException) {
        RecoveryAttempt(failure.problem, binding.generation)
    } catch (_: Exception) {
        RecoveryAttempt(PairingEntryProblem.Unavailable, binding.generation)
    }

    private suspend fun recover(binding: RecoveryBinding): RecoveryAttempt {
        val session = renewal.sessionGeneration
        val (authority, challenge) = withTimeout(30_000) {
            renewal.withAccessSnapshot(CredentialAccess.Management) { snapshot ->
                checkAuthority(binding, snapshot, session)
                snapshot to service.challenge(checkNotNull(snapshot.identity), binding)
            }
        }
        val expiry = validateChallenge(challenge, binding)
        checkAuthority(binding, authority, session)
        val token = withTimeout(expiry.toEpochMilli() - clock.millis()) {
            authorization.authorize(challenge)
        }
        requireRecovery(
            token.isNotBlank() && token.length <= 65_536 && expiry.isAfter(clock.instant())
        )
        return try {
            submit(binding, authority, session, expiry, OwnerProof(challenge.contextId, token))
            RecoveryAttempt(null, binding.generation)
        } catch (expired: AccessExpiredException) {
            renewAfterExpiry(binding, authority, session, expired)
        }
    }

    private suspend fun submit(
        binding: RecoveryBinding,
        authority: IdentitySnapshot,
        session: Long,
        expiry: Instant,
        proof: OwnerProof
    ) {
        // A proof is submitted once under its original authority, even if M expires.
        renewal.execute(authority, session) {
            checkAuthority(binding, authority, session)
            requireRecovery(expiry.isAfter(clock.instant()))
            val management = checkNotNull(authority.identity).management.token
            val claimed = withTimeout(30_000) {
                service.authorizeRecovery(
                    management,
                    binding.sessionId,
                    proof
                )
            }
            validateSession(claimed, binding)
            requireRecovery(
                claimed.state == "awaiting_confirmation" && !claimed.senderConfirmed &&
                    claimed.expiresAt.isAfter(clock.instant()) && !expiry.isAfter(claimed.expiresAt)
            )
            completeClaim(binding, authority, session, claimed.expiresAt)
        }
    }

    private suspend fun renewAfterExpiry(
        binding: RecoveryBinding,
        authority: IdentitySnapshot,
        session: Long,
        expired: AccessExpiredException
    ): RecoveryAttempt {
        // Only replenish access. The consumed challenge and report are never submitted again.
        checkAuthority(binding, authority, session)
        val problem = if (expired is RecoveryCompletionExpired) {
            PairingEntryProblem.Unconfirmed
        } else {
            PairingEntryProblem.Unavailable
        }
        val renewed = try {
            renewal.authorize(CredentialAccess.Management, authority.generation)
        } catch (_: AuthorizationException) {
            return RecoveryAttempt(problem, binding.generation)
        }
        checkAuthority(binding.copy(generation = renewed.generation), renewed, session)
        return RecoveryAttempt(problem, renewed.generation)
    }

    private fun validateChallenge(challenge: IdentityChallenge, binding: RecoveryBinding): Instant {
        val expiry = Instant.parse(challenge.expiresAt)
        requireRecovery(
            challenge.purpose == IdentityPurpose.OwnerAuthentication &&
                challenge.senderId == binding.senderId && challenge.recovery == binding &&
                challenge.contextId.isNotBlank() && challenge.contextId.length <= 128 &&
                expiry.isAfter(clock.instant()) && !expiry.isAfter(clock.instant().plusSeconds(300))
        )
        return expiry
    }

    private suspend fun completeClaim(
        binding: RecoveryBinding,
        authority: IdentitySnapshot,
        session: Long,
        expiresAt: Instant
    ) {
        try {
            complete(binding, authority, session, expiresAt)
        } catch (cancelled: CancellationException) {
            if (cancelled !is TimeoutCancellationException) throw cancelled
            throw PairingEntryException(PairingEntryProblem.Unconfirmed)
        } catch (_: AccessExpiredException) {
            throw RecoveryCompletionExpired()
        } catch (revoked: CurrentSenderRevokedException) {
            throw revoked
        } catch (failure: PairingServiceException) {
            if (failure.failure == PairingFailure.LoginRequired) {
                renewal.rejectAccess(
                    checkNotNull(authority.identity),
                    RefreshState.LoginRequired,
                    session,
                    expectedGeneration = authority.generation
                )
            }
            throw PairingEntryException(PairingEntryProblem.Unconfirmed)
        } catch (_: Exception) {
            throw PairingEntryException(PairingEntryProblem.Unconfirmed)
        }
    }

    private suspend fun complete(
        binding: RecoveryBinding,
        authority: IdentitySnapshot,
        session: Long,
        expiresAt: Instant
    ) {
        val management = checkNotNull(authority.identity).management.token
        val remaining = expiresAt.toEpochMilli() - clock.millis()
        requireRecovery(remaining > 0)
        withTimeout(remaining) {
            // Subscribe before the report so that a fast peer's terminal state cannot be lost.
            val events = sessions.watch(management, binding.sessionId).transformWhile {
                emit(it)
                it.state == "awaiting_confirmation"
            }.produceIn(this)
            try {
                val initial = events.receive()
                validateSession(initial, binding)
                requireRecovery(
                    initial.state == "awaiting_confirmation" && !initial.senderConfirmed &&
                        initial.expiresAt == expiresAt
                )
                val latest = checkAuthority(binding, authority, session)
                val keyAvailable = latest.items.any {
                    it.receiverId == binding.receiverId && it.keyUsable
                }
                val report = service.completeRecovery(management, binding.sessionId, keyAvailable)
                validateSession(report, binding)
                requireRecovery(report.senderConfirmed && report.expiresAt == expiresAt)
                if (!finished(report)) {
                    for (updated in events) {
                        checkAuthority(binding, authority, session)
                        validateSession(updated, binding)
                        requireRecovery(updated.expiresAt == expiresAt)
                        if (finished(updated)) return@withTimeout
                    }
                    throw PairingEntryException(PairingEntryProblem.Unconfirmed)
                }
            } finally {
                events.cancel()
            }
        }
    }

    private fun finished(session: PairingSession): Boolean {
        if (session.state == "awaiting_confirmation") return false
        requireRecovery(
            session.state in setOf("credential_ready", "credential_issued", "completed")
        )
        requireRecovery(session.senderConfirmed && session.receiverConfirmed)
        return true
    }

    private suspend fun checkAuthority(
        binding: RecoveryBinding,
        authority: IdentitySnapshot,
        session: Long
    ): PairingSnapshot {
        val snapshot = store.readPairings()
        currentCoroutineContext().ensureActive()
        val current = snapshot.authority
        val identity = current.identity
        requireRecovery(
            renewal.isSessionCurrent(session) && current.refreshState == RefreshState.Active &&
                current.renewal == null && current.generation == binding.generation &&
                current.generation == authority.generation &&
                identity?.accountId == binding.accountId &&
                identity.senderId == binding.senderId && !renewal.isRegistrationClosed(identity) &&
                identity.management.token == authority.identity?.management?.token
        )
        return snapshot
    }

    private fun validateSession(session: PairingSession, binding: RecoveryBinding) {
        requireRecovery(
            session.mode == "recover_receiver" && session.sessionId == binding.sessionId &&
                session.receiverId == binding.receiverId && session.senderId == binding.senderId &&
                session.pairingId == null
        )
    }
}

private fun requireRecovery(valid: Boolean) {
    if (!valid) throw PairingEntryException(PairingEntryProblem.Unavailable)
}

internal data class RecoveryAttempt(val problem: PairingEntryProblem?, val generation: Long)

private class RecoveryCompletionExpired : AccessExpiredException()

internal fun PairingSnapshot.recoveryBinding(qr: PairingQr): RecoveryBinding {
    val identity = checkNotNull(authority.identity)
    return RecoveryBinding(
        identity.accountId,
        identity.senderId,
        qr.receiverId,
        qr.sessionId,
        authority.generation
    )
}

internal fun PairingEntryState.recoveryConsent(receiverId: String) = copy(
    page = PairingEntryPage.Recovery,
    pending = false,
    recoveryReceiverId = receiverId
)

internal fun PairingEntryState.recoveryFailed(problem: PairingEntryProblem) = copy(
    page = PairingEntryPage.Progress,
    pending = false,
    problem = problem,
    recoveryReceiverId = null
)
