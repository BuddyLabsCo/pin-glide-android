package com.buddylabs.pinglide.domain.identity

import kotlinx.coroutines.sync.Mutex

class CurrentSenderAuthorization(
    private val renewal: CredentialRenewal,
    private val service: CurrentSenderAuthorizationCheck,
    private val onUnavailable: (Long) -> Unit = {},
    private val onAvailable: (Long) -> Unit = {}
) {
    private val gate = Mutex()

    suspend fun check() {
        if (!gate.tryLock()) return
        val session = renewal.sessionGeneration
        try {
            // v1.0.3 conflates inactive Accounts and unusable M; retain Home recovery.
            renewal.withAccess(CredentialAccess.Management, service::check)
            if (renewal.canReportAccountFeedback(session)) onAvailable(session)
        } catch (_: AccessExpiredException) {
            return
        } catch (_: AuthorizationException) {
            return
        } catch (_: IdentityStorageException) {
            return
        } catch (_: AuthorizationCheckException) {
            if (renewal.canReportAccountFeedback(session)) onUnavailable(session)
        } finally {
            gate.unlock()
        }
    }
}

fun interface CurrentSenderAuthorizationCheck {
    suspend fun check(identity: SenderIdentity)
}

class AuthorizationCheckException : Exception("Own authorization is unavailable")
