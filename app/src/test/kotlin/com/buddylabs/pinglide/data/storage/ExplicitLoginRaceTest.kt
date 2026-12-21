package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LoginFailure
import com.buddylabs.pinglide.domain.identity.LoginService
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderContext
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExplicitLoginRaceTest {
    @get:Rule
    val directory = TemporaryFolder()
    private val protection = TestSnapshotProtection()
    private val store by lazy { reopened() }
    private val old = testSenderIdentity("account", "sender", "old")
    private val renewed = testSenderIdentity("account", "sender", "renewed")

    @Test
    fun temporaryFailureCanRetryWithoutPublishingCredentialsBeforeServiceConfirmation() =
        runBlocking {
            withTimeout(5_000) {
                val renewal = loggedOutRenewal(this)
                val original = reopened().read()
                val pending = CompletableDeferred<Unit>()
                val confirm = CompletableDeferred<Unit>()
                var calls = 0
                val failures = ArrayDeque(
                    listOf(
                        IdentityAuthorizationFailure.Unavailable,
                        IdentityAuthorizationFailure.InvalidAuthentication
                    )
                )
                val login = ExplicitLogin(
                    store,
                    {
                        failures.removeFirstOrNull()?.let {
                            throw IdentityAuthorizationException(it)
                        }
                        "signed-id-token"
                    },
                    { _, _, _, authorize ->
                        if (++calls == 1) throw LoginServiceException(LoginFailure.Unavailable)
                        assertEquals("signed-id-token", authorize(challenge()))
                        pending.complete(Unit)
                        confirm.await()
                        renewed
                    },
                    renewal,
                    { "Phone" }
                )
                login.beginRegistration()
                for (expected in listOf(
                    LoginState.Unavailable,
                    LoginState.Unavailable,
                    LoginState.RestorationError
                )) {
                    login.login()
                    assertEquals(expected, login.state.value)
                    assertEquals(original, reopened().read())
                }
                val request = async { login.login() }
                pending.await()
                assertEquals(LoginState.Loading, login.state.value)
                assertEquals(original, reopened().read())
                confirm.complete(Unit)
                request.await()
                assertReadySession(renewal, login)
            }
        }

    @Test
    fun cancelAfterDurableAcceptReconcilesBeforeSuccess() =
        cancelAfterAccept(cancelJob = false, logoutWins = false)

    @Test
    fun cancelledCoroutineAfterDurableAcceptStillReconciles() =
        cancelAfterAccept(cancelJob = true, logoutWins = false)

    @Test
    fun subsequentLogoutWinsOverCancelledAcceptedLogin() =
        cancelAfterAccept(cancelJob = true, logoutWins = true)

    private fun cancelAfterAccept(cancelJob: Boolean, logoutWins: Boolean) = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val committed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val pausedStore = pauseAfterAccept(committed, release)
            val login = preparedLogin(pausedStore, renewal) { _, _, _, _ -> renewed }
            val request = async { login.login() }
            committed.await()
            assertEquals("renewed-management", reopened().read().identity?.management?.token)
            login.cancel()
            assertEquals(LoginState.Loading, login.state.value)
            if (logoutWins) renewal.logout(store).await()
            if (cancelJob) request.cancel()
            release.complete(Unit)
            request.join()

            if (logoutWins) {
                val snapshot = reopened().read()
                assertEquals(RefreshState.LoggedOut, snapshot.refreshState)
                assertNull(snapshot.identity)
                assertEquals(SenderContext("account", "sender"), snapshot.restoration)
                assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
                assertEquals(LoginState.Welcome, login.state.value)
            } else {
                assertReadySession(renewal, login)
            }
        }
    }

    @Test
    fun supersessionAfterCommitReconcilesAcceptedSessionBeforeEitherScreenSettles() = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val committed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val pausedStore = pauseAfterAccept(committed, release)
            val first = preparedLogin(pausedStore, renewal) { _, _, _, _ -> renewed }
            var secondCalls = 0
            val second = preparedLogin(store, renewal) { _, _, _, _ ->
                secondCalls++
                old
            }
            val request = async { first.login() }
            committed.await()
            second.login()
            assertEquals(0, secondCalls)
            assertReadySession(renewal, second)
            assertEquals(LoginState.Loading, first.state.value)
            release.complete(Unit)
            request.await()

            assertReadySession(renewal, first, second)
        }
    }

    @Test
    fun supersededDuringInitialReadCannotStartServiceLogin() = supersededDuringRead(1)

    @Test
    fun supersededDuringChallengeReadCannotLaunchAuthorization() = supersededDuringRead(2)

    @Test
    fun supersededDuringTokenReadCannotCompleteLogin() = supersededDuringRead(3)

    private fun supersededDuringRead(readToPause: Int) = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val pausedStore = pauseRead(entered, release) { ++reads == readToPause }
            var serviceCalls = 0
            var authorizations = 0
            var completions = 0
            val first = ExplicitLogin(
                pausedStore,
                {
                    authorizations++
                    "first-token"
                },
                { _, _, purpose, authorize ->
                    serviceCalls++
                    assertEquals(IdentityPurpose.ExplicitLogin, purpose)
                    authorize(challenge())
                    completions++
                    old
                },
                renewal,
                { "Phone" }
            )
            first.beginRegistration()
            val second = preparedLogin(store, renewal) { _, _, _, _ -> renewed }
            val request = async { first.login() }
            entered.await()
            second.login()
            release.complete(Unit)
            request.await()

            assertEquals(if (readToPause == 1) 0 else 1, serviceCalls)
            assertEquals(if (readToPause == 3) 1 else 0, authorizations)
            assertEquals(0, completions)
            assertReadySession(renewal, first, second)
        }
    }

    @Test
    fun supersessionDuringFinalReadUsesCurrentSessionSnapshot() = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var pauseNextRead = false
            val pausedStore = pauseRead(entered, release) { pauseNextRead }
            val first = preparedLogin(pausedStore, renewal) { _, _, _, _ ->
                pauseNextRead = true
                throw LoginServiceException(LoginFailure.SenderUnavailable)
            }
            val second = preparedLogin(store, renewal) { _, _, _, _ -> renewed }
            val request = async { first.login() }
            entered.await()
            second.login()
            release.complete(Unit)
            request.await()

            assertReadySession(renewal, first, second)
        }
    }

    @Test
    fun newerDurableCommitDuringFinalReadIsReconciledBeforePublication() = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val committed = CompletableDeferred<Unit>()
            val releaseCommit = CompletableDeferred<Unit>()
            var pauseNextRead = false
            val pausedStore = pauseRead(entered, release) { pauseNextRead }
            val first = preparedLogin(pausedStore, renewal) { _, _, _, _ ->
                pauseNextRead = true
                throw LoginServiceException(LoginFailure.SenderUnavailable)
            }
            val second =
                preparedLogin(pauseAfterAccept(committed, releaseCommit), renewal) { _, _, _, _ ->
                    renewed
                }
            val firstRequest = async { first.login() }
            entered.await()
            val secondRequest = async { second.login() }
            committed.await()
            release.complete(Unit)
            firstRequest.await()
            assertReadySession(renewal, first)
            assertEquals(LoginState.Loading, second.state.value)
            releaseCommit.complete(Unit)
            secondRequest.await()
            assertReadySession(renewal, first, second)
        }
    }

    @Test
    fun staleRevocationResponseCannotCloseNewerSession() = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = preparedLogin(store, renewal) { _, _, _, _ ->
                entered.complete(Unit)
                release.await()
                throw LoginServiceException(LoginFailure.RegistrationRevoked)
            }
            val second = preparedLogin(store, renewal) { _, _, _, _ -> renewed }
            val request = async { first.login() }
            entered.await()
            second.login()
            release.complete(Unit)
            request.await()

            assertReadySession(renewal, first, second)
        }
    }

    @Test
    fun staleCompletionCannotChangeNewerAttemptOnSameScreen() = runBlocking {
        withTimeout(5_000) {
            val renewal = loggedOutRenewal(this)
            val firstEntered = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondRelease = CompletableDeferred<Unit>()
            var calls = 0
            val login = preparedLogin(store, renewal) { _, _, _, _ ->
                if (++calls == 1) {
                    firstEntered.complete(Unit)
                    firstRelease.await()
                    old
                } else {
                    secondEntered.complete(Unit)
                    secondRelease.await()
                    renewed
                }
            }
            val first = async { login.login() }
            firstEntered.await()
            login.cancel()
            val second = async { login.login() }
            secondEntered.await()
            firstRelease.complete(Unit)
            first.await()
            assertEquals(LoginState.Loading, login.state.value)
            secondRelease.complete(Unit)
            second.await()
            assertReadySession(renewal, login)
        }
    }

    private suspend fun loggedOutRenewal(scope: CoroutineScope): CredentialRenewal {
        assertTrue(store.accept(0, old, LoginAttempt()))
        val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
        renewal.logout(store).await()
        return renewal
    }

    private fun pauseAfterAccept(
        committed: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>
    ) = object : IdentityStore by store {
        override suspend fun accept(
            expectedGeneration: Long,
            identity: SenderIdentity,
            attempt: LoginAttempt
        ): Boolean {
            val accepted = store.accept(expectedGeneration, identity, attempt)
            if (accepted) {
                committed.complete(Unit)
                release.await()
            }
            return accepted
        }
    }

    private fun pauseRead(
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        shouldPause: () -> Boolean
    ) = object : IdentityStore by store {
        override suspend fun read() = store.read().also {
            if (shouldPause() && entered.complete(Unit)) release.await()
        }
    }

    private suspend fun preparedLogin(
        store: IdentityStore,
        renewal: CredentialRenewal,
        service: LoginService
    ) = ExplicitLogin(store, { error("Unexpected authorization") }, service, renewal, { "Phone" })
        .also { it.beginRegistration() }

    private suspend fun assertReadySession(
        renewal: CredentialRenewal,
        vararg screens: ExplicitLogin
    ) {
        val snapshot = reopened().read()
        assertEquals(RefreshState.Active, snapshot.refreshState)
        assertEquals("renewed-management", snapshot.identity?.management?.token)
        assertTrue(snapshot.closedSenderIds.isEmpty())
        assertEquals(AuthorizationState.Ready, renewal.state.value)
        screens.forEach { assertEquals(LoginState.FirstDevice, it.state.value) }
    }

    private fun reopened() = ProtectedIdentityStore(directory.root, protection)

    private fun challenge() = IdentityChallenge(
        "context",
        "client",
        "https://example.test/discovery",
        "https://example.test",
        "2099-01-01T00:00:00Z",
        "nonce",
        IdentityPurpose.ExplicitLogin
    )
}
