package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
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
        assertTrue(failure.failed)
        assertEquals("Example", failure.nickname)
        assertTrue(failure.failureGeneration != null)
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
        assertEquals(backgroundFailure.failureGeneration, account.backgroundFailures.first())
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
        assertFalse(account.state.value.failed)
        assertNull(account.state.value.failureGeneration)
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
            assertFalse(account.state.value.failed)
            assertNull(account.state.value.failureGeneration)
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
        assertNull(account.state.value.failureGeneration)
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
        account.state.first { it.switchFailure }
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
        assertFalse(account.state.value.switchFailure)
        assertNull(account.state.value.failureGeneration)
        account.open()
        val refresh = calls.receive()
        refresh.response.completeExceptionally(AuthorizationCheckException())
        refresh.job.join()
        assertFalse(account.state.value.switchFailure)
        assertTrue(account.state.value.failed)
        assertTrue(account.state.value.failureGeneration != null)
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
        assertEquals(account.state.value.failureGeneration, first)
        assertEquals("Example", account.state.value.nickname)
        available = true
        check.check()
        assertFalse(account.state.value.failed)
        assertNull(account.state.value.failureGeneration)
        available = false
        check.check()
        val later = account.backgroundFailures.first()
        assertTrue(later > first)
        assertEquals(later, account.state.value.failureGeneration)
        assertEquals(AuthorizationState.Ready, renewal.state.value)
        assertEquals(identity, store.snapshot.identity)
        assertEquals(listOf("pairing-key"), store.pairingKeys)
        assertEquals("Example", account.state.value.nickname)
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

    private class Fixture(scope: CoroutineScope) {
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
