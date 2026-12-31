package com.buddylabs.pinglide.domain.identity

import java.time.Instant
import kotlinx.coroutines.sync.withLock

internal const val RETRANSMIT_BACKOFF_MILLIS = 750L

internal suspend fun CredentialRenewal.renew(
    original: IdentitySnapshot,
    session: Long
): IdentitySnapshot {
    val identity = checkNotNull(original.identity)
    val now = clock.instant()
    if (!Instant.parse(identity.refresh.expiresAt).isAfter(now)) {
        return invalidate(original, RefreshState.LoginRequired, session)
    }
    val operation = original.nextRenewalOperation(now)
    val pending = original.copy(renewal = operation)
    val saved = if (pending == original) {
        true
    } else {
        gate.withLock {
            requireSession(session)
            requireAuthority(store.read())
            updateAuthority(original, pending)
        }
    }
    if (!saved) return store.read()
    return send(pending, session)
}

internal suspend fun CredentialRenewal.send(
    pending: IdentitySnapshot,
    session: Long
): IdentitySnapshot {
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
        throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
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

private suspend fun CredentialRenewal.handleFailure(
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
        RenewalFailure.NotSent -> handleNotSent(pending, session)

        RenewalFailure.Uncertain -> handleUncertain(pending, session)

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

private suspend fun CredentialRenewal.handleNotSent(
    pending: IdentitySnapshot,
    session: Long
): IdentitySnapshot {
    val operation = checkNotNull(pending.renewal)
    val renewal = if (operation.attempt == 0) null else operation.copy(attempt = 0)
    val saved = gate.withLock {
        requireSession(session)
        val current = store.read()
        requireAuthority(current)
        if (current.generation != pending.generation || current.renewal != pending.renewal ||
            current.refreshState != pending.refreshState
        ) {
            return current
        }
        val replacement = current.copy(
            renewal = renewal,
            refreshState = if (renewal == null) RefreshState.Active else current.refreshState
        )
        updateAuthority(current, replacement)
    }
    if (!saved) return store.read()
    throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
}

private suspend fun CredentialRenewal.handleUncertain(
    pending: IdentitySnapshot,
    session: Long
): IdentitySnapshot {
    val operation = checkNotNull(pending.renewal)
    if (!operation.canRetransmit(clock.instant())) {
        throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
    }
    retransmitBackoff()
    gate.withLock {
        requireSession(session)
        val current = store.read()
        requireAuthority(current)
        if (current.generation != pending.generation || current.renewal != pending.renewal ||
            current.refreshState != pending.refreshState
        ) {
            return current
        }
    }
    if (!operation.canRetransmit(clock.instant())) {
        throw AuthorizationException(AuthorizationState.TemporarilyUnavailable)
    }
    return renew(pending, session)
}

internal suspend fun CredentialRenewal.invalidate(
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
