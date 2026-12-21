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

enum class AccountSwitchState { Idle, Pending, Complete }

interface AccountService {
    suspend fun profile(identity: SenderIdentity): AccountPresentation

    suspend fun logout(credential: RefreshCredential)

    suspend fun switchAccount(credential: ManagementCredential)
}

data class AccountPresentation(val nickname: String?, val picture: ByteArray? = null)

enum class AccountNoticeSource { Profile, Authorization, Switch }

data class AccountNotice(val source: AccountNoticeSource, val generation: Long, val session: Long)

data class AccountState(
    val loading: Boolean = true,
    val presentation: AccountPresentation? = null,
    val established: Boolean = false,
    val notice: AccountNotice? = null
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
    private var noticeSequence = 0L
    private var pageGeneration = 0L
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
                } else if (!renewal.state.value.allowsAccountFeedback) {
                    clearAccessNotice()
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
        pageGeneration++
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
            notice = null
        )
        profile = scope.launch {
            var reportFailure = true
            val result = try {
                renewal.withAccess(CredentialAccess.Management) { identity ->
                    synchronized(this@AccountSession) {
                        if (generation == expected && renewal.canReportAccountFeedback(session)) {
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
        val current = mutableState.value
        if (!renewal.canReportAccountFeedback(session)) {
            mutableState.value = current.copy(
                loading = false,
                notice = current.notice?.takeIf { it.source == AccountNoticeSource.Switch }
            )
            return
        }
        if (result != null) cachedProfile = result
        val failure = if (result == null && reportFailure) {
            AccountNotice(AccountNoticeSource.Profile, ++noticeSequence, session)
        } else {
            null
        }
        mutableState.value = current.copy(
            loading = false,
            presentation = result?.second ?: current.presentation,
            notice =
                failure ?: current.notice?.takeUnless { it.source == AccountNoticeSource.Profile }
        )
        if (failure != null && !fromPage && !pageOpen) backgroundFailure.trySend(failure.generation)
    }

    @Synchronized
    fun reportAuthorizationUnavailable(session: Long) {
        val current = mutableState.value
        if (!renewal.canReportAccountFeedback(session) || current.loading ||
            (
                current.notice?.source == AccountNoticeSource.Authorization &&
                    current.notice.session == session
                )
        ) {
            return
        }
        val failure = AccountNotice(AccountNoticeSource.Authorization, ++noticeSequence, session)
        mutableState.value = current.copy(notice = failure)
        if (!pageOpen) backgroundFailure.trySend(failure.generation)
    }

    @Synchronized
    fun reportAuthorizationAvailable(session: Long) {
        if (!renewal.canReportAccountFeedback(session)) return
        val current = mutableState.value
        if (current.notice?.source == AccountNoticeSource.Authorization &&
            current.notice.session == session
        ) {
            mutableState.value = current.copy(notice = null)
        }
    }

    fun isBackgroundFailureCurrent(generation: Long): Boolean = state.value.notice?.let {
        it.generation == generation && renewal.canReportAccountFeedback(it.session)
    } == true

    @Synchronized
    private fun clearAccessNotice() {
        if (renewal.state.value.allowsAccountFeedback) return
        val current = mutableState.value
        mutableState.value = current.copy(
            loading = false,
            notice = current.notice?.takeIf { it.source == AccountNoticeSource.Switch }
        )
    }

    @Synchronized
    fun close() {
        if (pageOpen) {
            if (pageRead) {
                generation++
                profile?.cancel()
                profile = null
                mutableState.value = mutableState.value.copy(loading = false)
            }
            mutableState.value = mutableState.value.copy(notice = null)
            pageGeneration++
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
        pageGeneration++
        pageOpen = false
        mutableState.value = AccountState(loading = false)
    }

    @Synchronized
    fun switchAccount() {
        if (switchState.value == AccountSwitchState.Pending || logoutInProgress()) return
        val session = renewal.sessionGeneration
        val page = pageGeneration
        if (mutableState.value.notice?.source == AccountNoticeSource.Switch) {
            mutableState.value = mutableState.value.copy(notice = null)
        }
        mutableSwitchState.value = AccountSwitchState.Pending
        scope.launch {
            try {
                if (renewal.switchAccount(store, session, service)) {
                    mutableSwitchState.value = AccountSwitchState.Complete
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                reportSwitchFailure(session, page)
            } finally {
                mutableSwitchState.compareAndSet(
                    AccountSwitchState.Pending,
                    AccountSwitchState.Idle
                )
            }
        }
    }

    @Synchronized
    private fun reportSwitchFailure(session: Long, page: Long) {
        if (!renewal.isSessionCurrent(session) || !pageOpen || pageGeneration != page) return
        mutableState.value = mutableState.value.copy(
            notice = AccountNotice(AccountNoticeSource.Switch, ++noticeSequence, session)
        )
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
