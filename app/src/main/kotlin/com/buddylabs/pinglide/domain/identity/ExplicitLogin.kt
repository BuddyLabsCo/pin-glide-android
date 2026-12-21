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
    Loading,
    Error,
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
        try {
            snapshot = store.read()
            mutableState.value = when {
                snapshot.refreshState == RefreshState.RegistrationRevoked -> LoginState.Revoked

                snapshot.refreshState == RefreshState.RegistrationClosed -> LoginState.Welcome

                snapshot.refreshState == RefreshState.LoggedOut -> LoginState.Welcome

                snapshot.identity != null -> LoginState.FirstDevice

                snapshot.generation == 0L || snapshot.closedSenderIds.isNotEmpty() ->
                    LoginState.Entry

                else -> LoginState.StorageError
            }
        } catch (_: IdentityStorageException) {
            mutableState.value = LoginState.StorageError
        }
    }

    suspend fun beginRegistration() {
        try {
            snapshot = renewal.beginRegistration()
            cancel()
            mutableState.value = LoginState.Entry
        } catch (_: IdentityStorageException) {
            mutableState.value = if (logoutState.value == LogoutState.Failed) {
                LoginState.Welcome
            } else {
                LoginState.StorageError
            }
        }
    }

    suspend fun login(registerNew: Boolean = false) {
        if (logoutState.value != LogoutState.Ready || state.value !in
            listOf(LoginState.Entry, LoginState.Error, LoginState.RestorationError)
        ) {
            return
        }
        val (current, expectedSession) = renewal.beginLoginAttempt()
        attempt = current
        val retained = snapshot.restoration
        mutableState.value = LoginState.Loading
        try {
            require(!registerNew || retained == null)
            val name = senderName()
            check(isCurrent(current, expectedSession))
            check(store.read().generation == snapshot.generation)
            val identity = service.login(name, senderId = retained?.senderId) { challenge ->
                check(isCurrent(current, expectedSession))
                check(store.read().generation == snapshot.generation)
                authorization.authorize(challenge).also {
                    check(isCurrent(current, expectedSession))
                    check(store.read().generation == snapshot.generation)
                }
            }
            acceptLogin(identity, current, retained, expectedSession)
        } catch (cancelled: CancellationException) {
            current.cancel()
            if (isCurrent(current, expectedSession)) {
                mutableState.value =
                    if (current.accepted) LoginState.FirstDevice else LoginState.Entry
            }
            throw cancelled
        } catch (failure: Exception) {
            if (isCurrent(current, expectedSession)) {
                mutableState.value = loginFailure(failure, retained)
            }
        } finally {
            renewal.loginAttempts.finish(current)
        }
    }

    private fun isCurrent(current: LoginAttempt, expectedSession: Long): Boolean =
        attempt === current && renewal.loginAttempts.isCurrent(current) &&
            renewal.sessionGeneration == expectedSession

    private fun loginFailure(failure: Exception, retained: SenderContext?): LoginState = when {
        failure is IdentityStorageException -> LoginState.StorageError
        failure is IdentityAuthorizationException && failure.cancelled -> LoginState.Entry
        retained != null -> LoginState.RestorationError
        else -> LoginState.Error
    }

    private fun senderName(): String = deviceName().also {
        require(it.isNotBlank() && it == it.trim() && it.codePointCount(0, it.length) <= 64)
    }

    private suspend fun acceptLogin(
        identity: SenderIdentity,
        current: LoginAttempt,
        retained: SenderContext?,
        expectedSession: Long
    ) {
        if (!isCurrent(current, expectedSession)) return
        identity.validate(clock.instant(), requireFresh = true)
        require(
            retained == null ||
                (retained.accountId == identity.accountId && retained.senderId == identity.senderId)
        )
        require(identity.senderId !in snapshot.closedSenderIds)
        try {
            check(store.accept(snapshot.generation, identity, current))
        } finally {
            if (current.accepted) {
                withContext(NonCancellable) {
                    if (renewal.resumeSession(expectedSession, current)) {
                        renewal.recover()
                        if (attempt === current && renewal.loginAttempts.isCurrent(current) &&
                            renewal.isSessionCurrent(expectedSession + 1)
                        ) {
                            mutableState.value = LoginState.FirstDevice
                        }
                    }
                }
            }
        }
    }

    fun cancel() {
        val current = attempt
        current?.let(renewal.loginAttempts::finish)
        mutableState.value =
            if (current?.accepted == true) LoginState.FirstDevice else LoginState.Entry
        attempt = null
    }

    fun leaveAccount() {
        cancel()
        snapshot = IdentitySnapshot()
        mutableState.value = LoginState.Welcome
    }
}
