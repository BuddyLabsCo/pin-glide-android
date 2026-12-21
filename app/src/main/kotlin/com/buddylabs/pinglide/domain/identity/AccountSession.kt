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

interface AccountService {
    suspend fun profile(identity: SenderIdentity): AccountPresentation

    suspend fun logout(credential: RefreshCredential)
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
    private var generation = 0L
    private var cachedSession: Long? = null
    private var cachedProfile: Pair<String, AccountPresentation>? = null
    private var pageOpen = false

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
            refresh()
        }
    }

    @Synchronized
    fun open() {
        if (pageOpen && cachedSession == renewal.sessionGeneration) return
        pageOpen = true
        refresh()
    }

    private fun refresh() {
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
            val result = try {
                renewal.withAccess(CredentialAccess.Management) { identity ->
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
            } catch (_: Exception) {
                null
            }
            synchronized(this@AccountSession) {
                if (generation == expected && renewal.isSessionCurrent(session) &&
                    renewal.state.value !in setOf(
                        AuthorizationState.RegistrationRevoked,
                        AuthorizationState.RegistrationClosed
                    )
                ) {
                    if (result != null) cachedProfile = result
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        presentation = result?.second ?: mutableState.value.presentation,
                        failed = result == null,
                        failureGeneration = expected.takeIf { result == null }
                    )
                    if (result == null && !pageOpen) backgroundFailure.trySend(expected)
                }
            }
        }
    }

    @Synchronized
    fun close() {
        if (pageOpen) mutableState.value = mutableState.value.copy(failureGeneration = null)
        pageOpen = false
    }

    @Synchronized
    fun clearPresentation() {
        generation++
        profile?.cancel()
        profile = null
        cachedSession = null
        cachedProfile = null
        pageOpen = false
        mutableState.value = AccountState(loading = false)
    }

    fun logout() {
        clearPresentation()
        val local = renewal.logout(store)
        scope.launch {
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
