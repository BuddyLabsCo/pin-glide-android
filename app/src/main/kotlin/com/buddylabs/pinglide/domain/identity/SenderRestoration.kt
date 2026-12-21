package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RestorationState {
    Idle,
    Loading,
    Cancelled,
    Error,
    Unavailable,
    CannotRestore,
    Restored
}

class SenderRestoration(
    private val store: IdentityStore,
    private val authorization: ChallengeAuthorization,
    private val service: LoginService,
    private val renewal: CredentialRenewal,
    private val deviceName: () -> String,
    private val clock: Clock = Clock.systemUTC()
) {
    private val mutableState = MutableStateFlow(RestorationState.Idle)
    val state = mutableState.asStateFlow()
    private var attempt: LoginAttempt? = null

    suspend fun restore() {
        if (state.value == RestorationState.Loading) return
        val (current, expectedSession) = renewal.beginLoginAttempt()
        attempt = current
        mutableState.value = RestorationState.Loading
        try {
            val result = try {
                restore(current, expectedSession)
            } finally {
                renewal.reconcileAcceptedLogin()
            }
            finish(current, result)
        } catch (cancelled: CancellationException) {
            current.cancel()
            finish(current, RestorationState.Cancelled)
            throw cancelled
        } catch (failure: Exception) {
            finish(current, restorationFailure(failure))
        } finally {
            renewal.loginAttempts.finish(current)
        }
    }

    private fun restorationFailure(failure: Exception): RestorationState = when (failure) {
        is AuthorizationException -> when (failure.outcome) {
            AuthorizationState.RegistrationRevoked,
            AuthorizationState.RegistrationClosed,
            AuthorizationState.LoggedOut -> RestorationState.Idle

            AuthorizationState.TemporarilyUnavailable,
            AuthorizationState.StorageUnavailable -> RestorationState.Unavailable

            else -> RestorationState.Error
        }

        is IdentityAuthorizationException -> when (failure.reason) {
            IdentityAuthorizationFailure.Cancelled -> RestorationState.Cancelled
            IdentityAuthorizationFailure.Unavailable -> RestorationState.Unavailable
            IdentityAuthorizationFailure.InvalidAuthentication -> RestorationState.Error
        }

        is LoginServiceException -> failure.failure.restorationState()

        is IdentityStorageException -> RestorationState.Unavailable

        else -> RestorationState.Error
    }

    private fun LoginFailure.restorationState(): RestorationState = when (this) {
        LoginFailure.Unavailable -> RestorationState.Unavailable
        LoginFailure.SenderUnavailable -> RestorationState.CannotRestore
        else -> RestorationState.Error
    }

    private suspend fun restore(current: LoginAttempt, expectedSession: Long): RestorationState {
        val original = restorationSnapshot() ?: return RestorationState.Idle
        if (!isCurrent(original, current, expectedSession)) return RestorationState.Idle
        val saved = checkNotNull(original.identity)
        val name = deviceName()
        require(
            name.isNotBlank() && name == name.trim() &&
                name.codePointCount(0, name.length) <= 64
        )
        val identity = try {
            service.login(name, saved.senderId, IdentityPurpose.SenderRestoration) { challenge ->
                check(isCurrent(original, current, expectedSession))
                authorization.authorize(challenge).also {
                    check(isCurrent(original, current, expectedSession))
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (!isCurrent(original, current, expectedSession)) return RestorationState.Idle
            if (failure !is LoginServiceException || !failure.registrationRevoked) throw failure
            renewal.rejectAccess(saved, RefreshState.RegistrationRevoked, expectedSession)
            return RestorationState.Idle
        }
        if (!isCurrent(original, current, expectedSession)) {
            return RestorationState.Idle
        }
        identity.validate(clock.instant(), requireFresh = true)
        if (identity.accountId to identity.senderId != saved.accountId to saved.senderId) {
            return RestorationState.CannotRestore
        }
        if (!store.accept(original.generation, identity, current)) return RestorationState.Idle
        return RestorationState.Restored
    }

    private suspend fun isCurrent(
        expected: IdentitySnapshot,
        current: LoginAttempt,
        session: Long
    ): Boolean {
        if (attempt !== current || !renewal.loginAttempts.isCurrent(current) ||
            !renewal.isSessionCurrent(session)
        ) {
            return false
        }
        val latest = store.read()
        return attempt === current && renewal.loginAttempts.isCurrent(current) &&
            renewal.isSessionCurrent(session) && latest.generation == expected.generation &&
            latest.identity?.accountId == expected.identity?.accountId &&
            latest.identity?.senderId == expected.identity?.senderId &&
            !latest.refreshState.closesRegistration
    }

    private suspend fun restorationSnapshot(): IdentitySnapshot? {
        try {
            renewal.authorize(CredentialAccess.Management)
            return null
        } catch (failure: AuthorizationException) {
            if (failure.outcome != AuthorizationState.LoginRequired &&
                failure.outcome != AuthorizationState.RecoveryRequired
            ) {
                throw failure
            }
        }
        return store.read().also {
            check(it.identity != null && !it.refreshState.closesRegistration)
        }
    }

    fun cancel() {
        val current = attempt ?: return
        current.cancel()
        if (current.accepted) return
        if (state.value != RestorationState.Restored) finish(current, RestorationState.Cancelled)
        attempt = null
    }

    fun leave() {
        cancel()
        attempt = null
        if (state.value != RestorationState.Restored) mutableState.value = RestorationState.Idle
    }

    fun acknowledgeCancellation() {
        mutableState.compareAndSet(RestorationState.Cancelled, RestorationState.Idle)
    }

    fun dismissNotice() {
        if (state.value == RestorationState.Restored) {
            mutableState.value = RestorationState.Idle
            attempt = null
        }
    }

    private fun finish(current: LoginAttempt, result: RestorationState) {
        if (attempt === current) {
            mutableState.value = when {
                !renewal.loginAttempts.isCurrent(current) -> RestorationState.Idle
                current.registrationRevoked -> RestorationState.Idle
                current.accepted -> RestorationState.Restored
                else -> result
            }
        }
    }
}
