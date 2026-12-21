package com.buddylabs.pinglide.domain.pairing

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

enum class PairingHost { Onboarding, Home }

enum class PairingEntryPage { Idle, Scanner, Consent, Recovery, Progress, Success }

enum class PairingStage { Opening, Identity, Key, Confirm }

enum class PairingEntryProblem {
    InvalidQr,
    Closed,
    Unsupported,
    Capacity,
    Unavailable,
    Unconfirmed,
    Camera
}

data class PairingEntryState(
    val page: PairingEntryPage = PairingEntryPage.Idle,
    val host: PairingHost = PairingHost.Home,
    val pending: Boolean = false,
    val problem: PairingEntryProblem? = null,
    val alias: String = "",
    val aliasError: PairingAliasError? = null,
    val remainingSeconds: Long = 0,
    val confirmed: Boolean = false,
    val duplicatePairingId: String? = null,
    val highlightUntil: Long = 0,
    val stage: PairingStage = PairingStage.Opening,
    val activatedPairingId: String? = null,
    val awaitingRestoration: Boolean = false,
    val restorationNeedsRetry: Boolean = false,
    val restoredScanGeneration: Long? = null,
    val recoveringReceiver: Boolean = false,
    val recoveryReceiverId: String? = null
)

class PairingQr(
    val sessionId: String,
    val receiverId: String,
    val publicKey: ByteArray,
    val psk: ByteArray
) {
    fun matches(other: PairingQr): Boolean = sessionId == other.sessionId &&
        receiverId == other.receiverId && publicKey.contentEquals(other.publicKey) &&
        psk.contentEquals(other.psk)

    fun clear() {
        publicKey.fill(0)
        psk.fill(0)
    }
}

fun interface PairingQrDecoder {
    fun decode(text: String): PairingQr
}

class InvalidPairingQrException : Exception("Invalid Pairing QR")

class PairingSession(
    val sessionId: String,
    val receiverId: String,
    val senderId: String?,
    val pairingId: String?,
    val mode: String,
    val state: String,
    val expiresAt: Instant,
    val senderConfirmed: Boolean,
    val receiverConfirmed: Boolean
)

internal fun PairingSession.remainingSeconds(now: Instant): Long =
    ((expiresAt.toEpochMilli() - now.toEpochMilli() + 999) / 1000).coerceAtLeast(0)

internal fun PairingQr.requireReusable(
    previous: PairingQr?,
    session: PairingSession?,
    releasedSessions: Set<String>,
    now: Instant
) {
    if (sessionId in releasedSessions) throw PairingEntryException(PairingEntryProblem.Closed)
    if (previous == null || previous.sessionId != sessionId) return
    if (!previous.matches(this)) throw PairingEntryException(PairingEntryProblem.InvalidQr)
    if (session?.expiresAt?.isAfter(now) !=
        true
    ) {
        throw PairingEntryException(PairingEntryProblem.Closed)
    }
}

internal fun PairingSession.validateConsent(
    scanned: PairingQr,
    expectedSenderId: String?,
    previous: PairingSession?,
    now: Instant
) {
    if (sessionId != scanned.sessionId || receiverId != scanned.receiverId ||
        senderId != expectedSenderId || pairingId.isNullOrBlank()
    ) {
        throw PairingEntryException(PairingEntryProblem.InvalidQr)
    }
    if (mode !in setOf("new_receiver", "add_sender")) {
        throw PairingEntryException(PairingEntryProblem.Unsupported)
    }
    if (previous?.sessionId == sessionId && !sameReservation(previous)) {
        throw PairingEntryException(PairingEntryProblem.Closed)
    }
    if (senderConfirmed || receiverConfirmed || state != "awaiting_confirmation" ||
        !expiresAt.isAfter(now) || expiresAt.isAfter(now.plusSeconds(300))
    ) {
        throw PairingEntryException(PairingEntryProblem.Closed)
    }
}

private fun PairingSession.sameReservation(other: PairingSession): Boolean =
    pairingId == other.pairingId && mode == other.mode && expiresAt == other.expiresAt

interface PairingSessionService {
    suspend fun authorize(token: String, sessionId: String): PairingSession

    suspend fun cancel(token: String, sessionId: String)

    fun watch(token: String, sessionId: String): Flow<PairingSession>

    fun connect(token: String, sessionId: String): PairingConnection =
        throw PairingEntryException(PairingEntryProblem.Unavailable)

    suspend fun complete(token: String, sessionId: String): PairingSession =
        throw PairingEntryException(PairingEntryProblem.Unavailable)
}

class PairingEntryException(val problem: PairingEntryProblem) : Exception("Pairing unavailable")

internal suspend fun PairingSessionService.releaseSession(
    sessionId: String,
    previousOwner: Pair<String, String>?,
    store: PairingStore,
    renewal: CredentialRenewal
) {
    try {
        renewal.withAccess(CredentialAccess.Management) { identity ->
            if (previousOwner == identity.accountId to identity.senderId) {
                if (store.readPairings().provisional.any { it.provisionalSessionId == sessionId }) {
                    return@withAccess
                }
                try {
                    cancel(identity.management.token, sessionId)
                } catch (failure: PairingServiceException) {
                    if (failure.failure == PairingFailure.LoginRequired) {
                        renewal.rejectAccess(identity, RefreshState.LoginRequired)
                    }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: PairingEntryException) {
        return
    } catch (_: AuthorizationException) {
        return
    } catch (_: IdentityStorageException) {
        return
    } catch (_: AccessExpiredException) {
        return
    }
}

internal suspend fun PairingSessionService.authorizeForOwner(
    sessionId: String,
    owner: Pair<String, String>?,
    renewal: CredentialRenewal
): PairingSession = withContext(NonCancellable) {
    try {
        renewal.withAccess(CredentialAccess.Management) { identity ->
            if (owner != identity.accountId to identity.senderId) {
                throw PairingEntryException(PairingEntryProblem.Closed)
            }
            try {
                authorize(identity.management.token, sessionId)
            } catch (failure: PairingServiceException) {
                if (failure.failure == PairingFailure.LoginRequired) {
                    renewal.rejectAccess(identity, RefreshState.LoginRequired)
                }
                throw PairingEntryException(PairingEntryProblem.Unavailable)
            }
        }
    } catch (_: AccessExpiredException) {
        throw PairingEntryException(PairingEntryProblem.Unavailable)
    }
}

internal suspend fun PairingSessionService.watchForSender(
    identity: SenderIdentity,
    sessionId: String,
    renewal: CredentialRenewal,
    onSession: suspend (PairingSession) -> Unit
) {
    try {
        watch(identity.management.token, sessionId).collect { onSession(it) }
    } catch (failure: PairingServiceException) {
        if (failure.failure == PairingFailure.LoginRequired) {
            renewal.rejectAccess(identity, RefreshState.LoginRequired)
        }
        throw PairingEntryException(PairingEntryProblem.Unavailable)
    }
}

internal fun PairingEntryState.failed(problem: PairingEntryProblem): PairingEntryState = copy(
    pending = false,
    problem = problem,
    remainingSeconds = if (problem == PairingEntryProblem.Closed) 0 else remainingSeconds,
    page = if (problem == PairingEntryProblem.Capacity) PairingEntryPage.Idle else page
)

internal fun PairingEntryState.activated(pairingId: String) = copy(
    page = PairingEntryPage.Success,
    pending = false,
    problem = null,
    activatedPairingId = pairingId,
    awaitingRestoration = false
)

internal fun PairingEntryState.freshScanner() = PairingEntryState(
    page = PairingEntryPage.Scanner,
    host = host,
    recoveringReceiver = recoveringReceiver
)

internal fun PairingEntryState.consent(
    alias: String,
    aliasError: PairingAliasError?,
    remainingSeconds: Long
) = copy(
    page = PairingEntryPage.Consent,
    pending = false,
    problem = null,
    alias = alias,
    aliasError = aliasError,
    confirmed = false,
    remainingSeconds = remainingSeconds
)

internal suspend fun PairingSessionService.observeSession(
    renewal: CredentialRenewal,
    sessionId: String,
    onRead: suspend (PairingSession) -> Unit,
    onProblem: (PairingEntryProblem) -> Unit,
    onLoginRequired: () -> Unit
) {
    try {
        renewal.withAccess(CredentialAccess.Management) { identity ->
            watchForSender(identity, sessionId, renewal, onRead)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: PairingEntryException) {
        onProblem(failure.problem)
    } catch (_: AuthorizationException) {
        onLoginRequired()
    } catch (_: IdentityStorageException) {
        onProblem(PairingEntryProblem.Unavailable)
    } catch (_: AccessExpiredException) {
        onProblem(PairingEntryProblem.Unavailable)
    }
}

internal suspend fun PairingSession.countdown(clock: Clock, update: (Long) -> Boolean) {
    while (update(remainingSeconds(clock.instant()))) {
        delay(250)
    }
}

internal fun PairingEntryState.restoredScanner(generation: Long) = PairingEntryState(
    host = host,
    restoredScanGeneration = generation,
    recoveringReceiver = recoveringReceiver
)

internal fun pairingCapacityReached(count: Int, recoveringReceiver: Boolean = false) =
    count >= 5 && !recoveringReceiver

internal fun PairingEntryState.returnedToScanner() = copy(
    page = PairingEntryPage.Scanner,
    pending = false,
    problem = null,
    confirmed = false
)

internal fun PairingEntryState.restorationFailed() = copy(
    pending = false,
    problem = if (page == PairingEntryPage.Progress) {
        PairingEntryProblem.Unconfirmed
    } else {
        PairingEntryProblem.Unavailable
    },
    restorationNeedsRetry = true
)
