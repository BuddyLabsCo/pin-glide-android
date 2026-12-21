package com.buddylabs.pinglide.domain.identity

import kotlinx.coroutines.sync.Mutex

class CurrentSenderAuthorization(
    private val renewal: CredentialRenewal,
    private val service: CurrentSenderAuthorizationCheck,
    private val store: LogoutStore,
    private val onUnavailable: (Long) -> Unit = {}
) {
    private val gate = Mutex()

    suspend fun check() {
        if (!gate.tryLock()) return
        val session = renewal.sessionGeneration
        try {
            renewal.withAccountAccess(store, service::check)
        } catch (_: AccessExpiredException) {
            return
        } catch (_: AuthorizationException) {
            return
        } catch (_: IdentityStorageException) {
            return
        } catch (_: AuthorizationCheckException) {
            if (renewal.isSessionCurrent(session)) onUnavailable(session)
        } finally {
            gate.unlock()
        }
    }
}

fun interface CurrentSenderAuthorizationCheck {
    suspend fun check(identity: SenderIdentity)
}

class AuthorizationCheckException : Exception("Own authorization is unavailable")

// The profile endpoint uses credential_invalid for both unusable M and Account inactivity.
// Try renewal first; only a terminal rejection invalidates the local session.
internal suspend fun <Result> CredentialRenewal.withAccountAccess(
    store: LogoutStore,
    work: suspend (SenderIdentity) -> Result
): Result {
    val session = sessionGeneration
    var rejected = false
    try {
        return withAccess(CredentialAccess.Management) { identity ->
            try {
                work(identity)
            } catch (failure: AccountAccessRejectedException) {
                rejected = true
                throw failure
            }
        }
    } catch (failure: Exception) {
        val terminal = failure is AccountAccessRejectedException ||
            (
                failure is AuthorizationException &&
                    failure.outcome == AuthorizationState.LoginRequired
                )
        if (rejected && state.value == AuthorizationState.LoginRequired && terminal) {
            logoutIfCurrent(store, session)?.await()
        }
        throw failure
    }
}
