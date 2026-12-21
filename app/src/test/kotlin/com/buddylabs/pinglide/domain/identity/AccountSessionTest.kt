package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSessionTest {
    @Test
    fun acceptedLoginCompletesBeforeProfileAndPageEntryRefreshesCachedPresentation() = withFixture {
        val login = ExplicitLogin(
            store,
            ChallengeAuthorization { error("Unexpected authorization") },
            LoginService { _, _, _, _ -> identity },
            renewal,
            { "Phone" },
            clock
        )
        store.snapshot = IdentitySnapshot()
        login.restore()
        login.login()
        assertEquals(LoginState.FirstDevice, login.state.value)
        val initial = calls.receive()
        assertTrue(account.state.value.loading)
        initial.response.complete(AccountPresentation("Example"))
        initial.job.join()
        assertEquals("Example", account.state.value.nickname)

        account.open()
        val refresh = calls.receive()
        assertEquals("Example", account.state.value.nickname)
        refresh.response.completeExceptionally(AuthorizationCheckException())
        refresh.job.join()
        val failure = account.state.value
        assertEquals(AccountNoticeSource.Profile, failure.notice?.source)
        assertEquals("Example", failure.nickname)
        assertEquals(identity, store.read().identity)

        account.close()
        assertTrue(renewal.resumeSession(renewal.sessionGeneration))
        renewal.recover()
        account.refreshSession()
        val restored = calls.receive()
        assertEquals("Example", account.state.value.nickname)
        restored.response.completeExceptionally(AuthorizationCheckException())
        restored.job.join()
        val backgroundFailure = account.state.value
        assertEquals("Example", backgroundFailure.nickname)
        assertEquals(backgroundFailure.notice?.generation, account.backgroundFailures.first())
        assertNoBackgroundFeedback()
    }

    @Test
    fun latePageFailureAfterBackIsSilent() = withFixture {
        cacheProfile()
        account.open()
        val pending = calls.receive()
        account.close()
        pending.response.completeExceptionally(AuthorizationCheckException())
        pending.job.join()
        assertEquals("Example", account.state.value.nickname)
        assertFalse(account.state.value.loading)
        assertNull(account.state.value.notice)
        assertNoBackgroundFeedback()
    }

    @Test
    fun expiredPagesRetainPresentationWithoutReadingServiceOrShowingNetworkError() = withFixture {
        cacheProfile()
        for (expired in listOf(RefreshState.LoginRequired, RefreshState.RecoveryRequired)) {
            store.snapshot = store.snapshot.copy(refreshState = expired)
            account.open()
            account.state.first { !it.loading }
            assertEquals("Example", account.state.value.nickname)
            assertNull(account.state.value.notice)
            assertTrue(calls.tryReceive().isFailure)
            assertNoBackgroundFeedback()
            account.close()
        }
    }

    @Test
    fun lateProfileCompletionAfterLogoutCannotRepublishPresentationOrFeedback() = withFixture {
        cacheProfile()
        account.open()
        val outstanding = calls.receive()
        account.logout()
        outstanding.response.complete(AccountPresentation("Stale"))
        outstanding.job.join()
        assertNull(account.state.value.presentation)
        assertFalse(account.state.value.established)
        assertNull(account.state.value.notice)
        assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
        assertNoBackgroundFeedback()
    }

    @Test
    fun duplicateLogoutUsesOneCapturedCredentialAndStopsAuthorityBeforeNetworkCompletes() =
        withFixture {
            cacheProfile()
            val local = LogoutRacePause()
            store.logoutPause = local
            val remote = CompletableDeferred<Unit>()
            remoteLogoutWait = remote
            account.logout()
            local.entered.await()
            assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
            account.logout()
            assertTrue(logouts.tryReceive().isFailure)
            local.resume.complete(Unit)
            assertEquals(identity.refresh, logouts.receive())
            assertNull(store.snapshot.identity)
            assertEquals(SenderContext("account", "sender"), store.snapshot.restoration)
            account.logout()
            assertNull(withTimeoutOrNull(100) { logouts.receive() })
            assertEquals(LogoutState.Ready, renewal.logoutState.value)
            val login = ExplicitLogin(
                store,
                { error("Unexpected authorization") },
                { _, _, _, _ -> error("Unexpected sign-in") },
                renewal,
                { "Phone" },
                clock
            )
            login.restore()
            assertEquals(LoginState.Welcome, login.state.value)
            login.beginRegistration()
            assertEquals(LoginState.Entry, login.state.value)
            remote.complete(Unit)
        }

    @Test
    fun switchingWaitsForConfirmedCleanupThenDropsOldContext() = withFixture {
        cacheProfile()
        account.switchAccount()
        val pending = switches.receive()
        assertEquals(identity.management, pending.first)
        assertEquals(identity, store.snapshot.identity)
        assertEquals(listOf("pairing-key"), store.pairingKeys)
        pending.second.complete(Unit)
        account.switchState.first { it == AccountSwitchState.Complete }
        assertEquals(LogoutState.Ready, renewal.logoutState.value)
        assertNull(store.snapshot.identity)
        assertNull(store.snapshot.restoration)
        assertTrue(store.pairingKeys.isEmpty())
        assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
    }

    @Test
    fun unconfirmedSwitchPreservesAccountAndPairings() = withFixture {
        cacheProfile()
        openAccount()
        account.switchAccount()
        switches.receive().second.completeExceptionally(AuthorizationCheckException())
        account.state.first { it.notice?.source == AccountNoticeSource.Switch }
        assertEquals(identity, store.snapshot.identity)
        assertEquals(listOf("pairing-key"), store.pairingKeys)
        assertEquals("Example", account.state.value.nickname)
        assertEquals(AuthorizationState.Ready, renewal.state.value)
    }

    @Test
    fun switchFailureAfterLeavingPageDoesNotHideLaterProfileFailure() = withFixture {
        cacheProfile()
        openAccount()
        account.switchAccount()
        val pending = switches.receive()
        account.close()
        pending.second.completeExceptionally(AuthorizationCheckException())
        account.switchState.first { it == AccountSwitchState.Idle }
        assertNull(account.state.value.notice)
        account.open()
        val refresh = calls.receive()
        refresh.response.completeExceptionally(AuthorizationCheckException())
        refresh.job.join()
        assertEquals(AccountNoticeSource.Profile, account.state.value.notice?.source)
        assertEquals("Example", account.state.value.nickname)
    }

    @Test
    fun ambiguousProfileAndRefreshRejectionRetainsHomeRecovery() {
        for (reason in listOf(
            RenewalFailure.CredentialInvalid,
            RenewalFailure.CredentialExpired,
            RenewalFailure.CredentialRevoked,
            RenewalFailure.RefreshReuseDetected
        )) {
            withFixture {
                cacheProfile()
                renewalFailure = reason
                CurrentSenderAuthorization(renewal, {
                    throw AccountAccessRejectedException()
                }).check()
                assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
                assertEquals(RefreshState.LoginRequired, store.snapshot.refreshState)
                assertEquals(identity, store.snapshot.identity)
                assertEquals(listOf("pairing-key"), store.pairingKeys)
                assertEquals("Example", account.state.value.nickname)
            }
        }
    }

    @Test
    fun laterInconclusiveAccountCheckReportsAgainAfterSuccessWithCachedProfile() = withFixture {
        cacheProfile()
        var available = false
        val check = CurrentSenderAuthorization(
            renewal,
            { if (!available) throw AuthorizationCheckException() },
            account::reportAuthorizationUnavailable,
            account::reportAuthorizationAvailable
        )
        check.check()
        val first = account.backgroundFailures.first()
        assertEquals(AccountNoticeSource.Authorization, account.state.value.notice?.source)
        assertEquals(account.state.value.notice?.generation, first)
        assertEquals("Example", account.state.value.nickname)
        available = true
        check.check()
        assertNull(account.state.value.notice)
        available = false
        check.check()
        val later = account.backgroundFailures.first()
        assertEquals(AccountNoticeSource.Authorization, account.state.value.notice?.source)
        assertTrue(later > first)
        assertEquals(later, account.state.value.notice?.generation)
        assertEquals(AuthorizationState.Ready, renewal.state.value)
        assertEquals(identity, store.snapshot.identity)
        assertEquals(listOf("pairing-key"), store.pairingKeys)
        assertEquals("Example", account.state.value.nickname)
    }

    @Test
    fun concurrentSuccessfulCheckPreservesProfileFailureOnPageAndInBackground() {
        for (fromPage in listOf(true, false)) {
            withFixture {
                cacheProfile()
                if (!fromPage) {
                    assertTrue(renewal.resumeSession(renewal.sessionGeneration))
                    renewal.recover()
                }
                val entered = CompletableDeferred<Unit>()
                val response = CompletableDeferred<Unit>()
                val checking = scope.async {
                    authorizationCheck {
                        entered.complete(Unit)
                        response.await()
                    }.check()
                }
                entered.await()
                if (fromPage) account.open() else account.refreshSession()
                val profile = calls.receive()
                profile.response.completeExceptionally(AuthorizationCheckException())
                profile.job.join()
                val notice = checkNotNull(account.state.value.notice)
                assertEquals(AccountNoticeSource.Profile, notice.source)
                response.complete(Unit)
                checking.await()
                assertEquals(notice, account.state.value.notice)
                assertEquals("Example", account.state.value.nickname)
                if (!fromPage) {
                    assertEquals(notice.generation, account.backgroundFailures.first())
                    assertTrue(account.isBackgroundFailureCurrent(notice.generation))
                }
                assertNoBackgroundFeedback()
                authorizationCheck { throw AuthorizationCheckException() }.check()
                val later = checkNotNull(account.state.value.notice)
                assertEquals(AccountNoticeSource.Authorization, later.source)
                assertTrue(later.generation > notice.generation)
                assertEquals("Example", account.state.value.nickname)
                if (!fromPage) assertEquals(later.generation, account.backgroundFailures.first())
                assertNoBackgroundFeedback()
            }
        }
    }

    @Test
    fun lateForegroundOutageAfterProfileRejectionCannotPublishFeedback() = withFixture {
        cacheProfile()
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val checking = scope.async {
            authorizationCheck {
                entered.complete(Unit)
                response.await()
            }.check()
        }
        entered.await()
        account.open()
        val profile = calls.receive()
        renewalFailure = RenewalFailure.CredentialRevoked
        profile.response.completeExceptionally(AccountAccessRejectedException())
        profile.job.join()
        assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
        response.completeExceptionally(AuthorizationCheckException())
        checking.await()
        assertNull(account.state.value.notice)
        assertEquals("Example", account.state.value.nickname)
        assertNoBackgroundFeedback()
    }

    @Test
    fun lateProfileOutageAfterForegroundRejectionCannotPublishFeedback() = withFixture {
        cacheProfile()
        account.open()
        val profile = calls.receive()
        renewalFailure = RenewalFailure.CredentialRevoked
        authorizationCheck { throw AccountAccessRejectedException() }.check()
        assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
        profile.response.completeExceptionally(AuthorizationCheckException())
        profile.job.join()
        assertNull(account.state.value.notice)
        assertFalse(account.state.value.loading)
        assertEquals("Example", account.state.value.nickname)
        assertNoBackgroundFeedback()
    }

    @Test
    fun queuedBackgroundNoticeIsObsoleteWhenAuthorityEntersHomeRecovery() = withFixture {
        cacheProfile()
        authorizationCheck { throw AuthorizationCheckException() }.check()
        val notice = account.backgroundFailures.first()
        assertTrue(account.isBackgroundFailureCurrent(notice))
        renewalFailure = RenewalFailure.CredentialRevoked
        authorizationCheck { throw AccountAccessRejectedException() }.check()
        assertEquals(AuthorizationState.LoginRequired, renewal.state.value)
        assertFalse(account.isBackgroundFailureCurrent(notice))
        account.state.first { it.notice == null }
        assertEquals("Example", account.state.value.nickname)
        assertNoBackgroundFeedback()
    }

    @Test
    fun restorationDistinguishesTemporaryServiceAndProviderFailuresFromRejectedAuthentication() =
        withFixture {
            store.snapshot = store.snapshot.copy(refreshState = RefreshState.LoginRequired)
            val outcomes = listOf(
                IdentityAuthorizationException(IdentityAuthorizationFailure.Unavailable) to
                    RestorationState.Unavailable,
                LoginServiceException(LoginFailure.Unavailable) to RestorationState.Unavailable,
                IdentityAuthorizationException() to RestorationState.Error,
                LoginServiceException(LoginFailure.InvalidAuthentication) to RestorationState.Error
            )
            for ((failure, expected) in outcomes) {
                val restoration = SenderRestoration(
                    store,
                    { error("Unexpected authorization") },
                    { _, _, _, _ -> throw failure },
                    renewal,
                    { "Phone" },
                    clock
                )
                restoration.restore()
                assertEquals(expected, restoration.state.value)
            }
        }

    private fun withFixture(test: suspend Fixture.() -> Unit) = runBlocking {
        withTimeout(5_000) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                Fixture(scope).test()
            } finally {
                scope.cancel()
            }
        }
    }

    private class PendingRead(val job: Job, val response: CompletableDeferred<AccountPresentation>)

    private class Fixture(val scope: CoroutineScope) {
        val clock = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC)
        val identity = SenderIdentity(
            "account",
            "sender",
            ManagementCredential("management", "2030-01-01T01:00:00Z"),
            UploadCredential("upload", "2030-01-01T01:00:00Z"),
            RefreshCredential("refresh", "2030-01-02T00:00:00Z")
        )
        val store = LogoutRaceStore(IdentitySnapshot(generation = 1, identity = identity))
        val calls = Channel<PendingRead>(Channel.UNLIMITED)
        val switches =
            Channel<Pair<ManagementCredential, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        val logouts = Channel<RefreshCredential>(Channel.UNLIMITED)
        var remoteLogoutWait: CompletableDeferred<Unit>? = null
        val account: AccountSession
        var renewalFailure: RenewalFailure? = null
        val renewal = CredentialRenewal(
            store,
            { _, _ -> throw RenewalServiceException(checkNotNull(renewalFailure)) },
            scope,
            clock,
            onSessionResumed = { account.refreshSession() }
        )

        init {
            account = AccountSession(
                store,
                renewal,
                object : AccountService {
                    override suspend fun profile(identity: SenderIdentity): AccountPresentation {
                        val job = currentCoroutineContext().job
                        val response = CompletableDeferred<AccountPresentation>()
                        return withContext(NonCancellable) {
                            calls.send(PendingRead(job, response))
                            withTimeout(5_000) { response.await() }
                        }
                    }

                    override suspend fun logout(credential: RefreshCredential) {
                        logouts.send(credential)
                        remoteLogoutWait?.await()
                    }

                    override suspend fun switchAccount(credential: ManagementCredential) {
                        val result = CompletableDeferred<Unit>()
                        switches.send(credential to result)
                        result.await()
                    }
                },
                scope
            )
        }

        fun authorizationCheck(work: suspend () -> Unit) = CurrentSenderAuthorization(
            renewal,
            { work() },
            account::reportAuthorizationUnavailable,
            account::reportAuthorizationAvailable
        )

        suspend fun cacheProfile() {
            renewal.recover()
            account.refreshSession()
            val request = calls.receive()
            request.response.complete(AccountPresentation("Example"))
            request.job.join()
            assertEquals("Example", account.state.value.nickname)
        }

        suspend fun openAccount() {
            account.open()
            val request = calls.receive()
            request.response.complete(AccountPresentation("Example"))
            request.job.join()
        }

        suspend fun assertNoBackgroundFeedback() {
            assertNull(withTimeoutOrNull(100) { account.backgroundFailures.first() })
        }
    }
}
