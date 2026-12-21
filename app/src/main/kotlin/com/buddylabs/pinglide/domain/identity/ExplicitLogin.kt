package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

enum class LoginState {
    Restoring,
    Entry,
    Cancelled,
    Loading,
    Error,
    Unavailable,
    RestorationError,
    StorageError,
    FirstDevice,
    Revoked,
    Welcome
}

class ExplicitLogin(
    private val store: IdentityStore,
    private val authorization: ChallengeAuthorization,
    private val service: LoginService,
    private val renewal: CredentialRenewal,
    private val deviceName: () -> String,
    private val clock: Clock = Clock.systemUTC()
) {
    private val mutableState = MutableStateFlow(LoginState.Restoring)
    val state = mutableState.asStateFlow()
    val authorizationState = renewal.state
    val logoutState = renewal.logoutState
    private var snapshot = IdentitySnapshot()
    private var attempt: LoginAttempt? = null

    suspend fun restore() {
        mutableState.value = LoginState.Restoring
        val session = renewal.sessionGeneration
        try {
            val current = store.read()
            snapshot = current.withoutCredentials()
            mutableState.value = current.loginState()
        } catch (_: AccountSwitchCleanupPendingException) {
            renewal.switchCleanupFailed(session)
            snapshot = IdentitySnapshot()
            mutableState.value = LoginState.Welcome
        } catch (_: IdentityStorageException) {
            mutableState.value = LoginState.StorageError
        }
    }

    suspend fun beginRegistration() {
        try {
            snapshot = renewal.beginRegistration()
            cancel()
            attempt = null
            mutableState.value = LoginState.Entry
        } catch (_: IdentityStorageException) {
            mutableState.value = if (logoutState.value == LogoutState.Failed) {
                LoginState.Welcome
            } else {
                LoginState.StorageError
            }
        }
    }

    suspend fun login() {
        if (logoutState.value != LogoutState.Ready || state.value !in
            listOf(
                LoginState.Entry,
                LoginState.Cancelled,
                LoginState.Error,
                LoginState.Unavailable,
                LoginState.RestorationError
            )
        ) {
            return
        }
        val (current, expectedSession) = renewal.beginLoginAttempt()
        attempt = current
        val original = snapshot
        mutableState.value = LoginState.Loading
        var result = LoginState.Entry
        try {
            acceptLogin(original, current, expectedSession)
        } catch (cancelled: CancellationException) {
            current.cancel()
            throw cancelled
        } catch (failure: Exception) {
            result = loginFailure(failure, original.restoration)
        } finally {
            finishLogin(original, current, expectedSession, result)
        }
    }

    private fun isCurrent(current: LoginAttempt, expectedSession: Long): Boolean =
        attempt === current && renewal.loginAttempts.isCurrent(current) &&
            renewal.sessionGeneration == expectedSession

    private suspend fun requireCurrent(
        original: IdentitySnapshot,
        current: LoginAttempt,
        session: Long
    ) {
        check(isCurrent(current, session))
        val latest = store.read()
        check(isCurrent(current, session) && latest.generation == original.generation)
    }

    private fun loginFailure(failure: Exception, retained: SenderContext?): LoginState = when {
        failure is IdentityStorageException -> LoginState.StorageError

        failure is IdentityAuthorizationException &&
            failure.reason == IdentityAuthorizationFailure.Cancelled -> LoginState.Cancelled

        failure is IdentityAuthorizationException &&
            failure.reason == IdentityAuthorizationFailure.Unavailable -> LoginState.Unavailable

        failure is LoginServiceException && failure.failure == LoginFailure.Unavailable ->
            LoginState.Unavailable

        retained != null -> LoginState.RestorationError

        else -> LoginState.Error
    }

    private fun senderName(): String = deviceName().also {
        require(it.isNotBlank() && it == it.trim() && it.codePointCount(0, it.length) <= 64)
    }

    private suspend fun acceptLogin(
        original: IdentitySnapshot,
        current: LoginAttempt,
        expectedSession: Long
    ) {
        val retained = original.restoration
        val name = senderName()
        requireCurrent(original, current, expectedSession)
        val identity = try {
            service.login(name, retained?.senderId, IdentityPurpose.ExplicitLogin) { challenge ->
                requireCurrent(original, current, expectedSession)
                authorization.authorize(challenge).also {
                    requireCurrent(original, current, expectedSession)
                }
            }
        } catch (failure: LoginServiceException) {
            if (!failure.registrationRevoked || retained == null) throw failure
            requireCurrent(original, current, expectedSession)
            val revoked = IdentitySnapshot(
                generation = Math.addExact(original.generation, 1),
                refreshState = RefreshState.RegistrationRevoked,
                closedSenderIds = original.closedSenderIds + retained.senderId
            )
            check(store.updateRenewal(original, revoked, current))
            return
        }
        check(isCurrent(current, expectedSession))
        identity.validate(clock.instant(), requireFresh = true)
        require(
            retained == null ||
                (retained.accountId == identity.accountId && retained.senderId == identity.senderId)
        )
        require(identity.senderId !in original.closedSenderIds)
        check(store.accept(original.generation, identity, current))
    }

    private suspend fun finishLogin(
        original: IdentitySnapshot,
        current: LoginAttempt,
        expectedSession: Long,
        result: LoginState
    ) = withContext(NonCancellable) {
        try {
            val latest = readForLoginCompletion(current)
            if (attempt !== current) return@withContext
            if (latest != null) snapshot = latest.withoutCredentials()
            mutableState.value = when {
                logoutState.value != LogoutState.Ready -> LoginState.Welcome

                !current.accepted && isCurrent(current, expectedSession) &&
                    (latest == null || latest.generation == original.generation) ->
                    if (latest == null) LoginState.StorageError else result

                else -> settledState(latest, authorizationState.value)
            }
        } finally {
            renewal.loginAttempts.finish(current)
            if (attempt === current) attempt = null
        }
    }

    private suspend fun readForLoginCompletion(current: LoginAttempt): IdentitySnapshot? {
        while (true) {
            renewal.reconcileAcceptedLogin()
            if (attempt !== current) return null
            val session = renewal.sessionGeneration
            val authorization = authorizationState.value
            val logout = logoutState.value
            val latest = try {
                store.read()
            } catch (_: IdentityStorageException) {
                null
            }
            if (attempt !== current) return null
            if (session == renewal.sessionGeneration && authorization == authorizationState.value &&
                logout == logoutState.value && renewal.loginAttempts.acceptedLogin() == null
            ) {
                return latest
            }
        }
    }

    private fun settledState(
        latest: IdentitySnapshot?,
        authorization: AuthorizationState
    ): LoginState = when (authorization) {
        AuthorizationState.RegistrationRevoked -> LoginState.Revoked

        AuthorizationState.RegistrationClosed -> LoginState.Welcome

        AuthorizationState.LoggedOut -> if (latest?.refreshState?.closesRegistration == true) {
            latest.loginState()
        } else {
            LoginState.Welcome
        }

        else -> latest?.loginState() ?: LoginState.StorageError
    }

    fun acknowledgeCancellation() {
        mutableState.compareAndSet(LoginState.Cancelled, LoginState.Entry)
    }

    fun cancel() {
        val current = attempt
        current?.cancel()
        if (current?.accepted == true) return
        attempt = null
        if (state.value !in setOf(LoginState.FirstDevice, LoginState.Revoked, LoginState.Welcome)) {
            mutableState.value = LoginState.Entry
        }
    }

    fun leaveAccount() {
        attempt?.cancel()
        attempt = null
        snapshot = IdentitySnapshot()
        mutableState.value = LoginState.Welcome
    }
}

private fun IdentitySnapshot.loginState(): LoginState = when {
    refreshState == RefreshState.RegistrationRevoked -> LoginState.Revoked

    refreshState == RefreshState.RegistrationClosed || refreshState == RefreshState.LoggedOut ->
        LoginState.Welcome

    identity != null -> LoginState.FirstDevice

    generation == 0L || closedSenderIds.isNotEmpty() -> LoginState.Entry

    else -> LoginState.StorageError
}

private fun IdentitySnapshot.withoutCredentials() = copy(identity = null, renewal = null)
