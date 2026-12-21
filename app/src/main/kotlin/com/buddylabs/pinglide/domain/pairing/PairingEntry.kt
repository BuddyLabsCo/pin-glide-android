package com.buddylabs.pinglide.domain.pairing

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class PairingEntry(
    private val store: PairingStore,
    private val pairings: OwnPairings,
    private val service: PairingSessionService,
    private val decoder: PairingQrDecoder,
    private val renewal: CredentialRenewal,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
    private val activation: PairingActivation
) {
    private val mutableState = MutableStateFlow(PairingEntryState())
    val state = mutableState.asStateFlow()
    private var epoch = 0L
    private var owner: Pair<String, String>? = null
    private var qr: PairingQr? = null
    private var session: PairingSession? = null
    private var aliases = emptyList<String>()
    private var watcher: Job? = null
    private var ticker: Job? = null
    private val releasedSessions = mutableSetOf<String>()

    suspend fun start(host: PairingHost) {
        leave()
        val snapshot = store.readPairings()
        if (snapshot.authority.identity == null) return
        if (snapshot.items.size >= 5) {
            mutableState.value =
                PairingEntryState(host = host, problem = PairingEntryProblem.Capacity)
            return
        }
        owner = snapshot.authority.identity.accountId to snapshot.authority.identity.senderId
        aliases = snapshot.items.map { it.alias }
        mutableState.value = PairingEntryState(page = PairingEntryPage.Scanner, host = host)
    }

    suspend fun scan(text: String, defaultAlias: String) {
        if (state.value.page != PairingEntryPage.Scanner || state.value.pending ||
            state.value.awaitingRestoration
        ) {
            return
        }
        val scanned = try {
            decoder.decode(text)
        } catch (_: InvalidPairingQrException) {
            mutableState.value = state.value.copy(problem = PairingEntryProblem.InvalidQr)
            return
        }
        val expected = ++epoch
        mutableState.value = state.value.copy(pending = true, problem = null)
        try {
            admit(scanned, defaultAlias, expected)
        } catch (failure: PairingEntryException) {
            if (expected == epoch) fail(failure.problem)
        } catch (_: AuthorizationException) {
            if (expected == epoch) pauseForLogin()
        } catch (_: IdentityStorageException) {
            if (expected == epoch) fail(PairingEntryProblem.Unavailable)
        } finally {
            scanned.clear()
        }
    }

    private suspend fun admit(scanned: PairingQr, defaultAlias: String, expected: Long) {
        pairings.synchronize()
        if (pairings.state.value.failed || !pairings.state.value.listed) {
            throw PairingEntryException(PairingEntryProblem.Unavailable)
        }
        val snapshot = currentSnapshot() ?: return
        if (expected != epoch) return
        if (!admitTarget(snapshot, scanned.receiverId)) return
        scanned.requireReusable(qr, session, releasedSessions, clock.instant())
        val same = qr?.matches(scanned) == true
        if (!same) releaseCurrent()
        authorizeScan(scanned, defaultAlias, expected, same)
    }

    private fun admitTarget(snapshot: PairingSnapshot, receiverId: String): Boolean {
        val duplicate = snapshot.items.find { it.receiverId == receiverId }
        if (duplicate != null) {
            leave()
            mutableState.value = state.value.copy(
                duplicatePairingId = duplicate.pairingId,
                highlightUntil = clock.millis() + 3000
            )
            return false
        }
        if (snapshot.items.size >= 5) {
            fail(PairingEntryProblem.Capacity)
            return false
        }
        return true
    }

    private suspend fun authorizeScan(
        scanned: PairingQr,
        defaultAlias: String,
        expected: Long,
        same: Boolean
    ) {
        val scannedOwner = owner
        var accepted = false
        try {
            val result = service.authorizeForOwner(scanned.sessionId, owner, renewal)
            val latest = currentSnapshot() ?: return
            if (expected != epoch) return
            result.validateConsent(scanned, owner?.second, session, clock.instant())
            aliases = latest.items.map { it.alias }
            if (!same) {
                qr = PairingQr(
                    scanned.sessionId,
                    scanned.receiverId,
                    scanned.publicKey.copyOf(),
                    scanned.psk.copyOf()
                )
            }
            session = result
            accepted = true
            val alias = if (same) state.value.alias else defaultAlias
            mutableState.value = state.value.copy(
                page = PairingEntryPage.Consent,
                pending = false,
                problem = null,
                alias = alias,
                aliasError = pairingAliasError(alias, aliases),
                confirmed = false,
                remainingSeconds = result.remainingSeconds(clock.instant())
            )
            observe(expected)
        } finally {
            if (!accepted) releaseSession(scanned.sessionId, scannedOwner)
        }
    }

    fun editAlias(alias: String) {
        if (state.value.pending || state.value.confirmed) return
        mutableState.value =
            state.value.copy(alias = alias, aliasError = pairingAliasError(alias, aliases))
    }

    suspend fun confirm() {
        val current = qr ?: return
        if (state.value.pending || state.value.confirmed) return
        val observed = epoch
        pairings.synchronize()
        if (observed != epoch) return
        if (pairings.state.value.failed) {
            fail(PairingEntryProblem.Unavailable)
            return
        }
        val snapshot = currentSnapshot() ?: return
        if (observed != epoch || !admitTarget(snapshot, current.receiverId)) return
        aliases = snapshot.items.map { it.alias }
        val alias = state.value.alias.trim()
        val error = pairingAliasError(alias, aliases)
        mutableState.value = state.value.copy(aliasError = error)
        if (error != null) return
        val expected = ++epoch
        watcher?.cancel()
        mutableState.value = state.value.copy(pending = true)
        confirmSession(current, alias, expected)
    }

    private suspend fun confirmSession(current: PairingQr, alias: String, expected: Long) {
        try {
            val result = service.authorizeForOwner(current.sessionId, owner, renewal)
            if (expected != epoch) return
            val snapshot = currentSnapshot() ?: return
            if (expected != epoch || !admitTarget(snapshot, current.receiverId)) return
            result.validateConsent(current, owner?.second, session, clock.instant())
            session = result
            aliases = snapshot.items.map { it.alias }
            val error = pairingAliasError(alias, aliases)
            if (error != null) {
                mutableState.value = state.value.copy(pending = false, aliasError = error)
                observe(expected)
                return
            }
            ticker?.cancel()
            mutableState.value = state.value.copy(
                page = PairingEntryPage.Progress,
                alias = alias,
                confirmed = true,
                stage = PairingStage.Opening
            )
            val pairingId = activation.activate(current, result, alias) { stage ->
                if (expected == epoch) mutableState.value = state.value.copy(stage = stage)
            }
            activated(pairingId, expected)
        } catch (failure: PairingEntryException) {
            failCurrent(expected, failure.problem)
        } catch (_: AuthorizationException) {
            if (expected == epoch) pauseForLogin()
        } catch (_: IdentityStorageException) {
            failCurrent(expected, PairingEntryProblem.Unavailable)
        } catch (_: AccessExpiredException) {
            failCurrent(expected, PairingEntryProblem.Unavailable)
        } catch (_: PairingServiceException) {
            failCurrent(expected, PairingEntryProblem.Unavailable)
        }
    }

    private suspend fun activated(pairingId: String, expected: Long) {
        if (expected != epoch || currentSnapshot() == null) return
        qr?.clear()
        qr = null
        session = null
        mutableState.value = state.value.copy(
            page = PairingEntryPage.Success,
            pending = false,
            problem = null,
            activatedPairingId = pairingId,
            awaitingRestoration = false
        )
    }

    private fun failCurrent(expected: Long, problem: PairingEntryProblem) {
        if (expected == epoch) fail(problem)
    }

    fun returnToScanner() {
        epoch++
        watcher?.cancel()
        ticker?.cancel()
        mutableState.value = state.value.copy(
            page = PairingEntryPage.Scanner,
            pending = false,
            problem = null,
            confirmed = false
        )
    }

    fun freshScan() {
        epoch++
        releaseCurrent()
        mutableState.value =
            PairingEntryState(page = PairingEntryPage.Scanner, host = state.value.host)
    }

    fun pauseForLogin() {
        if (renewal.state.value !in
            setOf(AuthorizationState.LoginRequired, AuthorizationState.RecoveryRequired) ||
            owner == null ||
            state.value.page in setOf(PairingEntryPage.Idle, PairingEntryPage.Success)
        ) {
            leave()
            return
        }
        if (state.value.awaitingRestoration) {
            mutableState.value = state.value.copy(pending = false, restorationNeedsRetry = false)
            return
        }
        if (state.value.page == PairingEntryPage.Progress && session?.pairingId != null) {
            // Confirmation may already have committed. Retain its session for reconciliation.
            epoch++
            fail(PairingEntryProblem.Unconfirmed)
        } else {
            freshScan()
        }
        mutableState.value = state.value.copy(awaitingRestoration = true)
    }

    fun leave() {
        epoch++
        releaseCurrent()
        mutableState.value = PairingEntryState()
        owner = null
    }

    fun cameraFailed() {
        if (state.value.page == PairingEntryPage.Scanner) fail(PairingEntryProblem.Camera)
    }

    fun dismissNotice() {
        if (state.value.page == PairingEntryPage.Idle) {
            mutableState.value = state.value.copy(problem = null)
        }
    }

    fun clearHighlight() {
        mutableState.value = state.value.copy(duplicatePairingId = null, highlightUntil = 0)
    }

    suspend fun foreground(retryRestoration: Boolean = false) {
        if (state.value.page == PairingEntryPage.Idle) return
        if (state.value.awaitingRestoration) {
            resumeAfterLogin(retryRestoration)
            return
        }
        if (state.value.page == PairingEntryPage.Progress) {
            recheckActivation()
            return
        }
        if (state.value.page == PairingEntryPage.Success) {
            currentSnapshot()
            return
        }
        val snapshot = currentSnapshot() ?: return
        aliases = snapshot.items.map { it.alias }
        mutableState.value =
            state.value.copy(aliasError = pairingAliasError(state.value.alias, aliases))
        val current = session ?: return
        if (!current.expiresAt.isAfter(clock.instant())) {
            fail(PairingEntryProblem.Closed)
        } else if (state.value.page == PairingEntryPage.Consent && !state.value.pending) {
            observe(epoch)
        }
    }

    private suspend fun recheckActivation() {
        if (state.value.problem != PairingEntryProblem.Unconfirmed || state.value.pending) return
        val pairingId = session?.pairingId ?: return
        val expected = epoch
        mutableState.value = state.value.copy(pending = true)
        try {
            activated(activation.resume(pairingId), expected)
        } catch (failure: PairingEntryException) {
            failCurrent(expected, failure.problem)
        }
    }

    private suspend fun resumeAfterLogin(retry: Boolean) {
        if (renewal.state.value != AuthorizationState.Ready ||
            (state.value.restorationNeedsRetry && !retry)
        ) {
            return
        }
        val expected = epoch
        val authority = renewal.sessionGeneration
        mutableState.value = state.value.copy(pending = true, restorationNeedsRetry = false)
        try {
            val snapshot = currentSnapshot() ?: return
            val pairingId = activation.reconcileInterrupted(snapshot, session)
            if (!recoveryCurrent(expected, authority)) return
            if (pairingId != null) {
                activated(pairingId, expected)
            } else {
                val current = currentSnapshot() ?: return
                if (!recoveryCurrent(expected, authority)) return
                session?.let { releaseSession(it.sessionId, owner) }
                val host = state.value.host
                leave()
                mutableState.value = PairingEntryState(
                    host = host,
                    restoredScanGeneration = current.authority.generation
                )
            }
        } catch (_: IdentityStorageException) {
            recoveryFailed(expected)
        } catch (_: PairingEntryException) {
            recoveryFailed(expected)
        } finally {
            if (expected == epoch && state.value.awaitingRestoration) {
                mutableState.value = state.value.copy(pending = false)
            }
        }
    }

    private fun recoveryCurrent(expected: Long, authority: Long): Boolean =
        expected == epoch && renewal.isSessionCurrent(authority)

    fun recoveryFailed(expected: Long = epoch) {
        if (expected != epoch) return
        val problem = when (state.value.page) {
            PairingEntryPage.Progress -> PairingEntryProblem.Unconfirmed
            else -> PairingEntryProblem.Unavailable
        }
        mutableState.value =
            state.value.copy(pending = false, problem = problem, restorationNeedsRetry = true)
    }

    private suspend fun currentSnapshot(): PairingSnapshot? {
        val current = store.readPairings()
        val identity = current.authority.identity
        val sameOwner = identity != null && owner == identity.accountId to identity.senderId
        val refresh = current.authority.refreshState
        val loggedOut = renewal.state.value == AuthorizationState.LoggedOut
        if (sameOwner && !loggedOut && refresh == RefreshState.Active) return current
        if (sameOwner &&
            refresh in setOf(RefreshState.LoginRequired, RefreshState.RecoveryRequired)
        ) {
            pauseForLogin()
        } else {
            leave()
        }
        return null
    }

    private fun observe(expected: Long) {
        watcher?.cancel()
        ticker?.cancel()
        val current = session ?: return
        watcher = scope.launch {
            try {
                renewal.withAccess(CredentialAccess.Management) { identity ->
                    watch(identity, current, expected)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: PairingEntryException) {
                if (expected == epoch) fail(failure.problem)
            } catch (_: AuthorizationException) {
                if (expected == epoch) pauseForLogin()
            } catch (_: IdentityStorageException) {
                if (expected == epoch) fail(PairingEntryProblem.Unavailable)
            } catch (_: AccessExpiredException) {
                if (expected == epoch) fail(PairingEntryProblem.Unavailable)
            }
        }
        ticker = scope.launch {
            while (expected == epoch && state.value.page == PairingEntryPage.Consent) {
                val seconds = current.remainingSeconds(clock.instant())
                mutableState.value = state.value.copy(remainingSeconds = seconds)
                if (seconds <= 0) {
                    fail(PairingEntryProblem.Closed)
                    return@launch
                }
                delay(250)
            }
        }
    }

    private suspend fun watch(identity: SenderIdentity, current: PairingSession, expected: Long) {
        service.watchForSender(identity, current.sessionId, renewal) { updated ->
            if (expected == epoch) {
                val scanned = qr ?: return@watchForSender
                if (currentSnapshot() != null) {
                    updated.validateConsent(scanned, owner?.second, session, clock.instant())
                }
            }
        }
    }

    private fun fail(problem: PairingEntryProblem) {
        watcher?.cancel()
        ticker?.cancel()
        if (problem == PairingEntryProblem.Unconfirmed) {
            qr?.clear()
            qr = null
        } else if (problem != PairingEntryProblem.InvalidQr) {
            releaseCurrent()
        }
        val previous = state.value
        mutableState.value = previous.copy(
            pending = false,
            problem = problem,
            remainingSeconds = if (problem ==
                PairingEntryProblem.Closed
            ) {
                0
            } else {
                previous.remainingSeconds
            },
            page = if (problem ==
                PairingEntryProblem.Capacity
            ) {
                PairingEntryPage.Idle
            } else {
                previous.page
            }
        )
    }

    private fun releaseCurrent() {
        watcher?.cancel()
        ticker?.cancel()
        val previous = session
        qr?.clear()
        qr = null
        session = null
        if (previous != null && state.value.problem != PairingEntryProblem.Unconfirmed) {
            releaseSession(previous.sessionId, owner)
        }
    }

    private fun releaseSession(sessionId: String, previousOwner: Pair<String, String>?) {
        if (!releasedSessions.add(sessionId)) return
        scope.launch { service.releaseSession(sessionId, previousOwner, store, renewal) }
    }
}
