package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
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
            assertTrue(store.accept(0, old, LoginAttempt()))
            val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, this)
            renewal.logout(store).await()
            val committed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val pausedStore = object : IdentityStore by store {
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
            val login = login(pausedStore, renewal) { _, _, _ -> renewed }
            login.beginRegistration()
            val request = async { login.login() }
            committed.await()
            assertEquals("renewed-management", reopened().read().identity?.management?.token)
            login.cancel()
            assertEquals(LoginState.Loading, login.state.value)
            if (logoutWins) renewal.logout(store).await()
            if (cancelJob) request.cancel()
            release.complete(Unit)
            request.join()

            val snapshot = reopened().read()
            if (logoutWins) {
                assertEquals(RefreshState.LoggedOut, snapshot.refreshState)
                assertNull(snapshot.identity)
                assertEquals(SenderContext("account", "sender"), snapshot.restoration)
                assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
                assertEquals(LoginState.Welcome, login.state.value)
            } else {
                assertEquals(RefreshState.Active, snapshot.refreshState)
                assertEquals("renewed-management", snapshot.identity?.management?.token)
                assertEquals(AuthorizationState.Ready, renewal.state.value)
                assertEquals(LoginState.FirstDevice, login.state.value)
            }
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
            assertTrue(store.accept(0, old, LoginAttempt()))
            val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, this)
            renewal.logout(store).await()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val pausedStore = object : IdentityStore by store {
                override suspend fun read() = store.read().also {
                    if (++reads == readToPause) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            }
            var serviceCalls = 0
            var authorizations = 0
            var completions = 0
            val first = ExplicitLogin(
                pausedStore,
                {
                    authorizations++
                    "first-token"
                },
                { _, _, authorize ->
                    serviceCalls++
                    authorize(challenge())
                    completions++
                    old
                },
                renewal,
                { "Phone" }
            )
            val second = login(store, renewal) { _, _, _ -> renewed }
            first.beginRegistration()
            second.beginRegistration()
            val request = async { first.login() }
            entered.await()
            second.login()
            release.complete(Unit)
            request.await()

            assertEquals(if (readToPause == 1) 0 else 1, serviceCalls)
            assertEquals(if (readToPause == 3) 1 else 0, authorizations)
            assertEquals(0, completions)
            assertEquals("renewed-management", reopened().read().identity?.management?.token)
            assertEquals(LoginState.FirstDevice, first.state.value)
            assertEquals(LoginState.FirstDevice, second.state.value)
        }
    }

    @Test
    fun staleRevocationResponseCannotCloseNewerSession() = runBlocking {
        withTimeout(5_000) {
            assertTrue(store.accept(0, old, LoginAttempt()))
            val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, this)
            renewal.logout(store).await()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val first = login(store, renewal) { _, _, _ ->
                entered.complete(Unit)
                release.await()
                throw LoginServiceException(LoginFailure.RegistrationRevoked)
            }
            val second = login(store, renewal) { _, _, _ -> renewed }
            first.beginRegistration()
            second.beginRegistration()
            val request = async { first.login() }
            entered.await()
            second.login()
            release.complete(Unit)
            request.await()

            val snapshot = reopened().read()
            assertEquals(RefreshState.Active, snapshot.refreshState)
            assertEquals("renewed-management", snapshot.identity?.management?.token)
            assertTrue(snapshot.closedSenderIds.isEmpty())
            assertEquals(LoginState.FirstDevice, first.state.value)
            assertEquals(LoginState.FirstDevice, second.state.value)
        }
    }

    @Test
    fun staleCompletionCannotChangeNewerAttemptOnSameScreen() = runBlocking {
        withTimeout(5_000) {
            assertTrue(store.accept(0, old, LoginAttempt()))
            val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, this)
            renewal.logout(store).await()
            val firstEntered = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondRelease = CompletableDeferred<Unit>()
            var calls = 0
            val login = login(store, renewal) { _, _, _ ->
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
            login.beginRegistration()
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
            assertEquals(LoginState.FirstDevice, login.state.value)
            assertEquals("renewed-management", reopened().read().identity?.management?.token)
        }
    }

    private fun login(store: IdentityStore, renewal: CredentialRenewal, service: LoginService) =
        ExplicitLogin(store, { error("Unexpected authorization") }, service, renewal, { "Phone" })

    private fun reopened() = ProtectedIdentityStore(directory.root, protection)

    private fun challenge() = IdentityChallenge(
        "context",
        "client",
        "https://example.test/discovery",
        "https://example.test",
        "2099-01-01T00:00:00Z",
        "nonce"
    )
}
