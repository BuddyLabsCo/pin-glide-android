package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class CredentialRenewal(
    private val store: IdentityStore,
    private val service: RenewalService,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
    private val onAuthorityReset: () -> Unit = {},
    private val onSessionResumed: () -> Unit = {}
) {
    private val gate = Mutex()
    private var flight: Deferred<IdentitySnapshot>? = null
    private val localLogout = LocalLogout(scope, gate)
    private val authorityCommits = CommitAttempts()
    internal val loginAttempts = CommitAttempts()
    private val loginReconciliation = Mutex()

    @Volatile
    private var loggedOut = false

    @Volatile
    var sessionGeneration: Long = 0
        private set

    private val closures = RegistrationClosures()
    private val mutableState = MutableStateFlow(AuthorizationState.Checking)
    val state = mutableState.asStateFlow()
    val logoutState = localLogout.state

    @Synchronized
    fun logout(store: LogoutStore): Deferred<RefreshCredential?> = logout(store, null)

    private fun logout(store: LogoutStore, switchGeneration: Long?): Deferred<RefreshCredential?> {
        localLogout.flight?.takeUnless { it.isCompleted }?.let { return it }
        stopAuthority()
        return localLogout.start(store, switchGeneration)
    }
    private fun stopAuthority() {
        authorityCommits.cancel()
        loginAttempts.cancel()
        loggedOut = true
        closures.clear()
        sessionGeneration++
        onAuthorityReset()
        flight = null
        publish(AuthorizationState.LoggedOut)
    }

    @Synchronized
    internal fun switchCleanupFailed(session: Long) {
        if (sessionGeneration != session) return
        if (!loggedOut) stopAuthority()
        localLogout.failRecovery()
    }

    internal suspend fun switchAccount(
        store: LogoutStore,
        session: Long,
        service: AccountService
    ): Boolean {
        val authorized = authorize(CredentialAccess.Management)
        val identity = checkNotNull(authorized.identity)
        val local = try {
            gate.withLock {
                requireSession(session)
                val current = readAuthority()
                requireAuthority(current)
                if (current.generation != authorized.generation || current.renewal != null) {
                    throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
                }
                service.switchAccount(identity.management)
                synchronized(this) {
                    if (isSessionCurrent(session)) logout(store, current.generation) else null
                }
            }
        } catch (_: CurrentSenderRevokedException) {
            rejectAccess(identity, RefreshState.RegistrationRevoked, session)
            return false
        }
        if (local == null) return false
        try {
            local.await()
            return true
        } finally {
            finishLogout(local)
        }
    }

    @Synchronized
    fun resumeSession(expectedSession: Long, attempt: LoginAttempt? = null): Boolean {
        if (sessionGeneration != expectedSession) return false
        if (attempt != null && !loginAttempts.isCurrent(attempt)) return false
        if (attempt == null) loginAttempts.cancel()
        authorityCommits.cancel()
        sessionGeneration++
        onAuthorityReset()
        flight = null
        loggedOut = false
        localLogout.flight = null
        publish(AuthorizationState.Checking)
        return true
    }

    internal suspend fun reconcileAcceptedLogin() = withContext(NonCancellable) {
        loginReconciliation.withLock {
            val (attempt, session) = loginAttempts.acceptedLogin() ?: return@withLock
            if (resumeSession(session, attempt)) recover().also { onSessionResumed() }
            loginAttempts.reconciled(attempt)
        }
    }

    @Synchronized
    internal fun beginLoginAttempt() = loginAttempts.beginLogin(sessionGeneration)

    @Synchronized
    private fun authorityCommit() = authorityCommits.begin().also { if (loggedOut) it.cancel() }
    private suspend fun updateAuthority(expected: IdentitySnapshot, replacement: IdentitySnapshot) =
        store.updateRenewal(expected, replacement, authorityCommit())

    @Synchronized
    fun finishLogout(operation: Deferred<RefreshCredential?>) {
        if (localLogout.flight === operation) localLogout.flight = null
    }

    fun isSessionCurrent(generation: Long): Boolean = !loggedOut && generation == sessionGeneration
    internal fun requireSession(session: Long) {
        if (!isSessionCurrent(session)) throw AuthorizationException(AuthorizationState.LoggedOut)
    }

    suspend fun recover() {
        try {
            authorize(CredentialAccess.Management)
        } catch (_: AuthorizationException) {
            return
        }
    }

    suspend fun rejectAccess(
        identity: SenderIdentity,
        failure: RefreshState,
        session: Long = sessionGeneration,
        expectedGeneration: Long? = null
    ) {
        withContext(NonCancellable) {
            gate.withLock {
                if (!isSessionCurrent(session)) return@withLock
                retainRevocation(identity, failure, session = session)
                val current = store.read()
                if (!isSessionCurrent(session)) return@withLock
                if (expectedGeneration != null &&
                    (current.generation != expectedGeneration || current.renewal != null)
                ) {
                    return@withLock
                }
                if (current.identity?.accountId != identity.accountId ||
                    current.identity.senderId != identity.senderId
                ) {
                    return@withLock
                }
                if (failure == RefreshState.RegistrationRevoked) {
                    closeRegistration(current, identity)
                    requireAuthority(store.read())
                    return@withLock
                }
                if (current.identity.management.token != identity.management.token) {
                    return@withLock
                }
                requireAuthority(current)
                require(failure == RefreshState.LoginRequired)
                val replacement = current.copy(refreshState = failure)
                val saved = updateAuthority(current, replacement)
                requireAuthority(if (saved) replacement else store.read())
            }
        }
    }

    suspend fun <Result> withAccess(
        access: CredentialAccess,
        work: suspend (SenderIdentity) -> Result
    ): Result = withAccessSnapshot(access) { work(checkNotNull(it.identity)) }

    internal suspend fun <Result> execute(
        authorized: IdentitySnapshot,
        session: Long,
        work: suspend (IdentitySnapshot) -> Result
    ): Result {
        requireSession(session)
        val identity = checkNotNull(authorized.identity)
        val result = try {
            work(authorized)
        } catch (_: CurrentSenderRevokedException) {
            requireSession(session)
            rejectAccess(identity, RefreshState.RegistrationRevoked, session)
            throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
        }
        gate.withLock {
            val current = store.read()
            requireAuthority(current)
            if (!isSessionCurrent(session) || current.generation != authorized.generation ||
                current.identity?.senderId != identity.senderId ||
                current.identity.accountId != identity.accountId
            ) {
                throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
            }
        }
        return result
    }

    suspend fun confirmSelfRevocation(identity: SenderIdentity, session: Long) {
        withContext(NonCancellable) {
            gate.withLock {
                if (!isSessionCurrent(session)) return@withLock
                retainRevocation(identity, RefreshState.RegistrationClosed, session = session)
                val current = store.read()
                if (!isSessionCurrent(session)) return@withLock
                retainRevocation(
                    identity,
                    RefreshState.RegistrationClosed,
                    current.takeIf {
                        it.refreshState == RefreshState.RegistrationRevoked &&
                            identity.senderId in it.closedSenderIds
                    }
                )
                readAuthority()
            }
        }
    }

    suspend fun beginRegistration(): IdentitySnapshot {
        localLogout.flight?.await()
        if (logoutState.value == LogoutState.Failed) throw IdentityStorageException()
        return gate.withLock {
            val next = store.prepareRegistration(readAuthority())
            publish(AuthorizationState.LoginRequired)
            next
        }
    }

    fun isRegistrationClosed(identity: SenderIdentity): Boolean = closures[identity] != null

    @Synchronized
    fun retrySelfRevocation(selection: SenderSelection) {
        if (isSessionCurrent(selection.owner.session)) closures.retry(selection)
    }

    fun finishSelfRevocation(selection: SenderSelection) = closures.finish(selection)

    @Synchronized
    private fun retainRevocation(
        identity: SenderIdentity,
        destination: RefreshState,
        terminalSnapshot: IdentitySnapshot? = null,
        session: Long = sessionGeneration
    ) {
        if (!isSessionCurrent(session) || !destination.closesRegistration) return
        loginAttempts.cancel()
        authorityCommits.cancel()
        closures.retain(identity, destination, terminalSnapshot, session)
        onAuthorityReset()
    }
    private suspend fun readAuthority(): IdentitySnapshot {
        val session = sessionGeneration
        val current = try {
            store.read()
        } catch (failure: AccountSwitchCleanupPendingException) {
            switchCleanupFailed(session)
            throw failure
        }
        if (loggedOut) return current
        if (current.refreshState == RefreshState.RegistrationRevoked &&
            closures.retainsSelfSnapshot(current)
        ) {
            return withContext(NonCancellable) {
                val next = current.copy(
                    generation = Math.addExact(current.generation, 1),
                    refreshState = RefreshState.RegistrationClosed
                )
                if (!updateAuthority(current, next)) throw IdentityStorageException()
                publish(AuthorizationState.RegistrationClosed)
                next
            }
        }
        val identity = current.identity ?: return current
        if (!isRegistrationClosed(identity)) return current
        withContext(NonCancellable) { closeRegistration(current, identity) }
        return store.read()
    }
    private suspend fun closeRegistration(current: IdentitySnapshot, expected: SenderIdentity) {
        if (loggedOut || current.identity?.senderId != expected.senderId ||
            current.identity.accountId != expected.accountId
        ) {
            return
        }
        val closure = closures[expected] ?: return
        val destination = closure.destination
        val outcome = if (destination == RefreshState.RegistrationClosed) {
            AuthorizationState.RegistrationClosed
        } else {
            AuthorizationState.RegistrationRevoked
        }
        if (outcome == AuthorizationState.RegistrationRevoked) publish(outcome)
        val next = IdentitySnapshot(
            generation = Math.addExact(current.generation, 1),
            refreshState = destination,
            closedSenderIds = current.closedSenderIds + expected.senderId
        )
        retainRevocation(expected, destination, next)
        val saved = updateAuthority(current, next)
        if (loggedOut) return
        if (!saved) {
            requireAuthority(store.read())
            throw AuthorizationException(AuthorizationState.StorageUnavailable)
        }
        publish(outcome)
    }

    suspend fun authorize(
        access: CredentialAccess,
        rejectedGeneration: Long? = null
    ): IdentitySnapshot {
        val session = sessionGeneration
        try {
            while (true) {
                val pending = gate.withLock {
                    requireSession(session)
                    val current = readAuthority()
                    requireSession(session)
                    requireAuthority(current)
                    if (current.renewal == null &&
                        !current.needsRenewal(access, rejectedGeneration, clock.instant())
                    ) {
                        publish(AuthorizationState.Ready)
                        return current
                    }
                    publish(AuthorizationState.Renewing)
                    flight?.takeUnless { it.isCompleted } ?: scope.async {
                        runRenewal(current, session)
                    }.also { flight = it }
                }
                pending.await()
            }
        } catch (_: AccountSwitchCleanupPendingException) {
            throw AuthorizationException(AuthorizationState.LoggedOut)
        } catch (_: IdentityStorageException) {
            unavailable(AuthorizationState.StorageUnavailable)
        }
    }
    private fun requireAuthority(snapshot: IdentitySnapshot) {
        snapshot.authorizationFailure(
            loggedOut,
            snapshot.identity?.let(::isRegistrationClosed) == true
        )
            ?.let { unavailable(it) }
    }
    private suspend fun runRenewal(original: IdentitySnapshot, session: Long): IdentitySnapshot {
        val failure = try {
            val result = renew(original, session)
            gate.withLock {
                requireSession(session)
                val current = store.read()
                requireAuthority(current)
                if (current.renewal == null) publish(AuthorizationState.Ready)
            }
            return result
        } catch (unavailable: AuthorizationException) {
            unavailable.outcome
        } catch (_: IdentityStorageException) {
            AuthorizationState.StorageUnavailable
        }
        return gate.withLock {
            // Obsolete flights wake their waiters without cancelling the shared process scope.
            if (!isSessionCurrent(session)) return@withLock original
            val current = try {
                store.read()
            } catch (_: IdentityStorageException) {
                unavailable(AuthorizationState.StorageUnavailable)
            }
            if (current.generation != original.generation) return@withLock current
            requireAuthority(current)
            unavailable(failure)
        }
    }
    private suspend fun renew(original: IdentitySnapshot, session: Long): IdentitySnapshot {
        val identity = checkNotNull(original.identity)
        if (!Instant.parse(identity.refresh.expiresAt).isAfter(clock.instant())) {
            return invalidate(original, RefreshState.LoginRequired, session)
        }
        val operation = original.nextRenewalOperation(clock.instant())
        val pending = original.copy(renewal = operation)
        val saved = gate.withLock {
            requireSession(session)
            requireAuthority(store.read())
            updateAuthority(original, pending)
        }
        if (!saved) return store.read()
        return send(pending, session)
    }
    private suspend fun send(pending: IdentitySnapshot, session: Long): IdentitySnapshot {
        val operation = checkNotNull(pending.renewal)
        val identity = checkNotNull(pending.identity)
        gate.withLock {
            requireSession(session)
            val current = store.read()
            requireAuthority(current)
            if (current.generation != pending.generation || current.renewal != operation) {
                return current
            }
        }
        val now = clock.instant()
        if (!Instant.parse(operation.originalExpiresAt).isAfter(now)) {
            return invalidate(pending, RefreshState.LoginRequired, session)
        }
        if (operation.attempt == 1 && !operation.withinRecoveryWindow(now)) {
            throw AuthorizationException(AuthorizationState.RecoveryRequired)
        }
        return try {
            val reply = service.renew(identity.refresh, operation)
            requireSession(session)
            reply.validate(operation, identity, clock.instant())
            val accepted = pending.copy(
                generation = Math.addExact(pending.generation, 1),
                identity = reply.identity,
                renewal = null
            )
            gate.withLock {
                requireSession(session)
                requireAuthority(store.read())
                onAuthorityReset()
                if (updateAuthority(pending, accepted)) accepted else store.read()
            }
        } catch (failure: RenewalServiceException) {
            requireSession(session)
            handleFailure(pending, failure.failure, session)
        }
    }
    private suspend fun handleFailure(
        pending: IdentitySnapshot,
        failure: RenewalFailure,
        session: Long
    ): IdentitySnapshot {
        if (failure != RenewalFailure.Revoked) {
            val current = store.read()
            if (current.generation != pending.generation || current.renewal != pending.renewal ||
                current.refreshState != pending.refreshState
            ) {
                return current
            }
        }
        return when (failure) {
            RenewalFailure.Uncertain -> {
                if (checkNotNull(pending.renewal).canRetransmit(clock.instant())) {
                    renew(pending, session)
                } else {
                    throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
                }
            }

            RenewalFailure.Revoked -> {
                rejectAccess(
                    checkNotNull(pending.identity),
                    RefreshState.RegistrationRevoked,
                    session
                )
                store.read()
            }

            else -> invalidate(pending, checkNotNull(failure.terminalRefreshState), session)
        }
    }
    private suspend fun invalidate(
        original: IdentitySnapshot,
        refreshState: RefreshState,
        session: Long
    ): IdentitySnapshot = gate.withLock {
        requireSession(session)
        requireAuthority(store.read())
        val replacement = original.copy(refreshState = refreshState)
        val current = if (updateAuthority(original, replacement)) replacement else store.read()
        requireAuthority(current)
        current
    }

    @Synchronized
    private fun publish(outcome: AuthorizationState): AuthorizationState =
        (if (loggedOut) AuthorizationState.LoggedOut else outcome).also { mutableState.value = it }
    private fun unavailable(outcome: AuthorizationState): Nothing =
        throw AuthorizationException(publish(outcome)).also { onAuthorityReset() }
}
