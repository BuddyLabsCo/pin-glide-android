package com.buddylabs.pinglide.domain.identity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

interface LogoutStore {
    suspend fun logout(): RefreshCredential?

    /** Called after the Service confirms switch_account cleanup. */
    suspend fun clearAfterAccountSwitch(expectedGeneration: Long, attempt: LoginAttempt): Boolean
}

enum class LogoutState { Ready, Pending, Failed }

enum class AccountSwitchState { Idle, Pending, Failed, Complete }

interface AccountService {
    suspend fun profile(identity: SenderIdentity): AccountPresentation

    suspend fun logout(credential: RefreshCredential)

    suspend fun switchAccount(credential: ManagementCredential): Unit =
        throw AuthorizationCheckException()
}

data class AccountPresentation(val nickname: String?, val picture: ByteArray? = null)

data class AccountState(
    val loading: Boolean = true,
    val presentation: AccountPresentation? = null,
    val established: Boolean = false,
    val failed: Boolean = false,
    val failureGeneration: Long? = null
) {
    val nickname: String? get() = presentation?.nickname
}

class AccountSession(
    private val store: LogoutStore,
    private val renewal: CredentialRenewal,
    private val service: AccountService,
    private val scope: CoroutineScope
) {
    private val mutableState = MutableStateFlow(AccountState())
    val state = mutableState.asStateFlow()
    private val backgroundFailure = Channel<Long>(Channel.CONFLATED)
    val backgroundFailures = backgroundFailure.receiveAsFlow()
    private var profile: Job? = null
    private var logoutOperation: Job? = null
    private var logoutSession: Long? = null
    private val mutableSwitchState = MutableStateFlow(AccountSwitchState.Idle)
    val switchState = mutableSwitchState.asStateFlow()
    private var generation = 0L
    private var cachedSession: Long? = null
    private var cachedProfile: Pair<String, AccountPresentation>? = null
    private var pageOpen = false
    private var pageRead = false

    init {
        scope.launch {
            renewal.state.collect {
                if (renewal.state.value in setOf(
                        AuthorizationState.LoggedOut,
                        AuthorizationState.RegistrationRevoked,
                        AuthorizationState.RegistrationClosed
                    )
                ) {
                    clearPresentation()
                }
            }
        }
    }

    @Synchronized
    fun refreshSession() {
        if (renewal.state.value == AuthorizationState.Ready &&
            cachedSession != renewal.sessionGeneration
        ) {
            refresh(fromPage = false)
        }
    }

    @Synchronized
    fun open() {
        if (pageOpen && cachedSession == renewal.sessionGeneration) return
        pageOpen = true
        refresh(fromPage = true)
    }

    private fun refresh(fromPage: Boolean) {
        pageRead = fromPage
        val session = renewal.sessionGeneration
        profile?.cancel()
        val expected = ++generation
        if (cachedSession != session) mutableState.value = AccountState()
        cachedSession = session
        mutableState.value = mutableState.value.copy(
            loading = true,
            failed = false,
            failureGeneration = null
        )
        profile = scope.launch {
            var reportFailure = true
            val result = try {
                renewal.withAccountAccess(store) { identity ->
                    synchronized(this@AccountSession) {
                        if (generation == expected && renewal.isSessionCurrent(session)) {
                            cachedProfile = cachedProfile?.takeIf { it.first == identity.accountId }
                            mutableState.value = mutableState.value.copy(
                                established = true,
                                presentation = cachedProfile?.second
                            )
                        }
                    }
                    identity.accountId to service.profile(identity)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: AuthorizationException) {
                reportFailure = failure.outcome !in setOf(
                    AuthorizationState.LoginRequired,
                    AuthorizationState.RecoveryRequired,
                    AuthorizationState.LoggedOut
                )
                null
            } catch (_: AccessExpiredException) {
                reportFailure = false
                null
            } catch (_: Exception) {
                null
            }
            completeProfile(expected, session, fromPage, result, reportFailure)
        }
    }

    @Synchronized
    private fun completeProfile(
        expected: Long,
        session: Long,
        fromPage: Boolean,
        result: Pair<String, AccountPresentation>?,
        reportFailure: Boolean
    ) {
        if (generation != expected || !renewal.isSessionCurrent(session) ||
            renewal.state.value in setOf(
                AuthorizationState.RegistrationRevoked,
                AuthorizationState.RegistrationClosed
            )
        ) {
            return
        }
        if (result != null) cachedProfile = result
        val failed = result == null && reportFailure
        mutableState.value = mutableState.value.copy(
            loading = false,
            presentation = result?.second ?: mutableState.value.presentation,
            failed = failed,
            failureGeneration = expected.takeIf { failed }
        )
        if (failed && !fromPage && !pageOpen) backgroundFailure.trySend(expected)
    }

    @Synchronized
    fun reportAuthorizationUnavailable(session: Long) {
        if (!renewal.isSessionCurrent(session) || mutableState.value.loading ||
            mutableState.value.failed
        ) {
            return
        }
        val failure = ++generation
        mutableState.value = mutableState.value.copy(failed = true, failureGeneration = failure)
        if (!pageOpen) backgroundFailure.trySend(failure)
    }

    @Synchronized
    fun close() {
        if (pageOpen) {
            if (pageRead) {
                generation++
                profile?.cancel()
                profile = null
                mutableState.value = mutableState.value.copy(loading = false, failed = false)
            }
            mutableState.value = mutableState.value.copy(failureGeneration = null)
        }
        pageOpen = false
    }

    @Synchronized
    fun clearPresentation() {
        generation++
        profile?.cancel()
        profile = null
        cachedSession = null
        cachedProfile = null
        mutableSwitchState.compareAndSet(AccountSwitchState.Failed, AccountSwitchState.Idle)
        pageOpen = false
        mutableState.value = AccountState(loading = false)
    }

    @Synchronized
    fun switchAccount() {
        if (switchState.value == AccountSwitchState.Pending || logoutInProgress()) return
        val session = renewal.sessionGeneration
        mutableSwitchState.value = AccountSwitchState.Pending
        scope.launch {
            try {
                if (renewal.switchAccount(store, session, service)) {
                    mutableSwitchState.value = AccountSwitchState.Complete
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (renewal.isSessionCurrent(session)) {
                    mutableSwitchState.value = AccountSwitchState.Failed
                }
            } finally {
                mutableSwitchState.compareAndSet(
                    AccountSwitchState.Pending,
                    AccountSwitchState.Idle
                )
            }
        }
    }

    fun acknowledgeSwitch() {
        mutableSwitchState.compareAndSet(AccountSwitchState.Complete, AccountSwitchState.Idle)
    }

    private fun logoutInProgress() = logoutSession == renewal.sessionGeneration &&
        logoutOperation?.isActive == true

    @Synchronized
    fun logout() {
        if (switchState.value == AccountSwitchState.Pending || logoutInProgress()) return
        clearPresentation()
        val local = renewal.logout(store)
        logoutSession = renewal.sessionGeneration
        logoutOperation = scope.launch {
            try {
                local.await()?.let { service.logout(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            } finally {
                renewal.finishLogout(local)
            }
        }
    }
}
