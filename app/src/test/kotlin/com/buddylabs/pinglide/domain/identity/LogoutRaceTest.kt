package com.buddylabs.pinglide.domain.identity

import com.buddylabs.pinglide.data.storage.loggedOut
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogoutRaceTest {
    @Test
    fun ownerChallengePrecedesIdTokenAuthorizationAndSubmission() = withSession {
        val events = mutableListOf<String>()
        val inventory = AccountSenders(
            store,
            renewal,
            SenderInventoryService { listOf(AccountSender("sender", "Phone")) },
            scope
        )
        val revocation = SenderRevocation(
            store,
            inventory,
            renewal,
            ChallengeAuthorization {
                events += "authorize:${it.contextId}"
                "signed-id-token"
            },
            SenderRevocationService { _, _, proof ->
                events += "submit:${proof.contextId}:${proof.idToken}"
                RevocationReply.CurrentSenderRevoked
            },
            scope,
            ownerChallenges = OwnerChallengeProvider { _, _ ->
                events += "challenge"
                IdentityChallenge(
                    "context",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    "2030-01-01T00:05:00Z",
                    "nonce",
                    fresh = true
                )
            }
        )
        inventory.open()
        val available = inventory.state.first { it.canSelect }
        revocation.select(checkNotNull(inventory.select(available, "sender")))
        revocation.confirm()
        revocation.verify()
        renewal.state.first { it == AuthorizationState.RegistrationRevoked }

        assertEquals(
            listOf("challenge", "authorize:context", "submit:context:signed-id-token"),
            events
        )
    }

    @Test
    fun discoveredSelfRevocationClosesAuthorityAndRestartsOnRevoked() = withSession {
        var submissions = 0
        val inventory = AccountSenders(
            store,
            renewal,
            SenderInventoryService { listOf(AccountSender("sender", "Phone")) },
            scope
        )
        val revocation = SenderRevocation(
            store,
            inventory,
            renewal,
            ChallengeAuthorization { "fresh-proof" },
            SenderRevocationService { _, _, _ ->
                submissions++
                RevocationReply.CurrentSenderRevoked
            },
            scope,
            ownerChallenges = { _, _ ->
                IdentityChallenge(
                    "context",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    "2030-01-01T00:05:00Z",
                    "nonce",
                    fresh = true
                )
            }
        )
        inventory.open()
        val available = inventory.state.first { it.canSelect }
        revocation.select(checkNotNull(inventory.select(available, "sender")))
        revocation.confirm()
        revocation.verify()
        renewal.state.first { it == AuthorizationState.RegistrationRevoked }

        assertEquals(RefreshState.RegistrationRevoked, store.read().refreshState)
        assertEquals(null, store.read().identity)
        assertEquals(setOf("sender"), store.read().closedSenderIds)
        assertEquals(emptyList<String>(), store.pairingKeys)
        assertEquals(1, submissions)
        val restarted = login()
        restarted.restore()
        assertEquals(LoginState.Revoked, restarted.state.value)
    }

    @Test
    fun selfRevocationReadFailureRetainsClosureAndRetriesWelcomePersistence() = withSession {
        store.failReads = 1

        val failure = runCatching {
            renewal.confirmSelfRevocation(identity, renewal.sessionGeneration)
        }.exceptionOrNull()

        assertTrue(failure is IdentityStorageException)
        assertTrue(renewal.isRegistrationClosed(identity))
        val authorization = runCatching {
            renewal.authorize(CredentialAccess.Management)
        }.exceptionOrNull() as AuthorizationException
        assertEquals(AuthorizationState.RegistrationClosed, authorization.outcome)
        assertEquals(RefreshState.RegistrationClosed, store.read().refreshState)
        assertEquals(null, store.read().identity)
        assertEquals(setOf("sender"), store.read().closedSenderIds)
        assertEquals(emptyList<String>(), store.pairingKeys)
        val restarted = login()
        restarted.restore()
        assertEquals(LoginState.Welcome, restarted.state.value)
    }

    @Test
    fun pendingSelfRevocationRetainsProofButLogoutStillWins() = withSession {
        val paused = Pause()
        store.readPause = paused
        val confirmation = scope.async(start = CoroutineStart.UNDISPATCHED) {
            renewal.confirmSelfRevocation(identity, renewal.sessionGeneration)
        }
        paused.entered.await()
        assertTrue(renewal.isRegistrationClosed(identity))

        val local = renewal.logout(store)
        paused.resume.complete(Unit)
        confirmation.await()
        local.await()

        assertLoggedOut()
    }

    @Test
    fun selfConfirmationReadFailurePromotesTheRetainedRevokedSnapshot() = withSession {
        runCatching { renewal.rejectAccess(identity, RefreshState.RegistrationRevoked) }
        store.failReads = 1
        runCatching { renewal.confirmSelfRevocation(identity, renewal.sessionGeneration) }

        val failure = runCatching {
            renewal.authorize(CredentialAccess.Management)
        }.exceptionOrNull() as AuthorizationException

        assertEquals(AuthorizationState.RegistrationClosed, failure.outcome)
        assertEquals(RefreshState.RegistrationClosed, store.read().refreshState)
        val restarted = login()
        restarted.restore()
        assertEquals(LoginState.Welcome, restarted.state.value)
    }

    @Test
    fun selfConfirmationCannotPromoteALaterTerminalSnapshot() = withSession {
        runCatching { renewal.rejectAccess(identity, RefreshState.RegistrationRevoked) }
        store.snapshot = store.snapshot.copy(
            generation = store.snapshot.generation + 1,
            closedSenderIds = setOf("sender", "later-sender")
        )
        store.failReads = 1
        runCatching { renewal.confirmSelfRevocation(identity, renewal.sessionGeneration) }

        val failure = runCatching {
            renewal.authorize(CredentialAccess.Management)
        }.exceptionOrNull() as AuthorizationException

        assertEquals(AuthorizationState.RegistrationRevoked, failure.outcome)
        assertEquals(RefreshState.RegistrationRevoked, store.read().refreshState)
    }

    @Test
    fun delayedSelfConfirmationLeavesADifferentSenderAuthorized() = withSession {
        val replacement = SenderIdentity(
            identity.accountId,
            "different-sender",
            identity.management,
            identity.upload,
            identity.refresh
        )
        store.snapshot = IdentitySnapshot(generation = 2, identity = replacement)

        renewal.confirmSelfRevocation(identity, renewal.sessionGeneration)

        assertEquals(replacement, renewal.authorize(CredentialAccess.Management).identity)
        assertEquals(AuthorizationState.Ready, renewal.state.value)
        assertEquals(listOf("pairing-key"), store.pairingKeys)
    }

    @Test
    fun discoveredRevocationReadFailureRetainsProofAndRetriesRevokedPersistence() = withSession {
        store.failReads = 1
        val failure = runCatching {
            renewal.rejectAccess(identity, RefreshState.RegistrationRevoked)
        }.exceptionOrNull()
        assertTrue(failure is IdentityStorageException)
        assertTrue(renewal.isRegistrationClosed(identity))

        val authorization = runCatching {
            renewal.authorize(CredentialAccess.Management)
        }.exceptionOrNull() as AuthorizationException

        assertEquals(AuthorizationState.RegistrationRevoked, authorization.outcome)
        assertEquals(RefreshState.RegistrationRevoked, store.read().refreshState)
        assertEquals(null, store.read().identity)
        assertEquals(emptyList<String>(), store.pairingKeys)
    }

    @Test
    fun currentSessionRevocationStillClosesTheSender() = withSession {
        runCatching { renewal.rejectAccess(identity, RefreshState.RegistrationRevoked) }

        assertEquals(RefreshState.RegistrationRevoked, store.read().refreshState)
        assertEquals(setOf("sender"), store.read().closedSenderIds)
        assertEquals(emptyList<String>(), store.pairingKeys)
        assertEquals(AuthorizationState.RegistrationRevoked, renewal.state.value)
        val restarted = login()
        restarted.restore()
        assertEquals(LoginState.Revoked, restarted.state.value)
    }

    @Test
    fun logoutDuringRevocationReadPreservesRestorationAndWelcome() = withSession {
        val paused = Pause()
        store.readPause = paused
        val rejection = scope.async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { renewal.rejectAccess(identity, RefreshState.RegistrationRevoked) }
        }
        paused.entered.await()

        val local = renewal.logout(store)
        assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
        paused.resume.complete(Unit)
        rejection.await()
        local.await()

        assertLoggedOut()
    }

    @Test
    fun logoutBeforeRevocationCommitPreservesRestorationAndWelcome() = withSession {
        val paused = Pause()
        store.writePause = paused
        val rejection = scope.async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { renewal.rejectAccess(identity, RefreshState.RegistrationRevoked) }
        }
        paused.entered.await()

        val local = renewal.logout(store)
        assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
        paused.resume.complete(Unit)
        rejection.await()
        local.await()

        assertLoggedOut()
    }

    @Test
    fun immediateSetupDuringFailedLogoutStaysOnWelcomeUntilRetrySucceeds() = withSession {
        val login = login()
        login.restore()
        val paused = Pause()
        store.logoutPause = paused
        store.failLogout = true
        val local = renewal.logout(store)
        login.leaveAccount()
        assertEquals(LogoutState.Pending, renewal.logoutState.value)

        val setup = scope.async(start = CoroutineStart.UNDISPATCHED) {
            login.beginRegistration()
        }
        paused.entered.await()
        assertEquals(LoginState.Welcome, login.state.value)
        paused.resume.complete(Unit)
        local.await()
        setup.await()
        assertEquals(LoginState.Welcome, login.state.value)
        assertEquals(LogoutState.Failed, renewal.logoutState.value)

        store.failLogout = false
        renewal.logout(store).await()
        assertEquals(LoginState.Welcome, login.state.value)
        assertEquals(LogoutState.Ready, renewal.logoutState.value)
        login.beginRegistration()
        assertEquals(LoginState.Entry, login.state.value)
        assertEquals(listOf("pairing-key"), store.pairingKeys)
    }

    @Test
    fun logoutInvalidatesLoginAlreadyWaitingToCommit() = withSession {
        renewal.logout(store).await()
        val login = login(identity).also { it.beginRegistration() }
        val pending = Pause()
        store.writePause = pending
        val request = scope.async(start = CoroutineStart.UNDISPATCHED) { login.login() }
        pending.entered.await()
        val logout = Pause()
        store.logoutPause = logout
        val local = renewal.logout(store)
        logout.entered.await()
        pending.resume.complete(Unit)
        request.await()
        logout.resume.complete(Unit)
        local.await()

        assertEquals(0, store.loginCommits)
        assertTrue(login.state.value != LoginState.FirstDevice)
        assertLoggedOut()
    }

    @Test
    fun newerLoginInvalidatesOlderAttemptBeforeEitherCommits() = withSession {
        renewal.logout(store).await()
        val first = login(identity).also { it.beginRegistration() }
        val second = login(identity).also { it.beginRegistration() }
        val pending = Pause()
        store.writePause = pending
        val request = scope.async(start = CoroutineStart.UNDISPATCHED) { first.login() }
        pending.entered.await()
        second.login()
        pending.resume.complete(Unit)
        request.await()

        assertEquals(1, store.loginCommits)
        assertEquals(LoginState.FirstDevice, second.state.value)
        assertTrue(first.state.value != LoginState.FirstDevice)
    }

    @Test
    fun logoutCancelsRenewalWaitingToCommit() = withSession {
        val pending = Pause()
        renew = RenewalService { _, operation ->
            store.writePause = pending
            val replacement = SenderIdentity(
                identity.accountId,
                identity.senderId,
                identity.management,
                identity.upload,
                RefreshCredential("new-refresh", identity.refresh.expiresAt)
            )
            RenewalReply(operation.operationId, operation.attempt.toLong(), replacement)
        }
        val request = scope.async {
            runCatching { renewal.authorize(CredentialAccess.Management, rejectedGeneration = 1) }
        }
        pending.entered.await()
        val local = renewal.logout(store)
        pending.resume.complete(Unit)
        assertEquals("refresh", local.await()?.token)
        request.await()
        assertLoggedOut()
    }

    private fun withSession(test: suspend Session.() -> Unit) = runBlocking {
        withTimeout(5_000) {
            val session = Session(CoroutineScope(coroutineContext + Job()))
            try {
                session.test()
            } finally {
                session.scope.cancel()
            }
        }
    }

    private class Session(val scope: CoroutineScope) {
        val now: Instant = Instant.parse("2030-01-01T00:00:00Z")
        val identity = SenderIdentity(
            "account",
            "sender",
            ManagementCredential("management", now.plusSeconds(3_600).toString()),
            UploadCredential("upload", now.plusSeconds(3_600).toString()),
            RefreshCredential("refresh", now.plusSeconds(86_400).toString())
        )
        val store = MemoryStore(IdentitySnapshot(generation = 1, identity = identity))
        var renew = RenewalService { _, _ -> error("Unexpected renewal") }
        val renewal = CredentialRenewal(
            store,
            RenewalService { credential, operation -> renew.renew(credential, operation) },
            scope,
            Clock.fixed(now, ZoneOffset.UTC)
        )

        fun login(reply: SenderIdentity? = null) = ExplicitLogin(
            store,
            ChallengeAuthorization { error("Unexpected authorization") },
            LoginService { _, _, _ -> reply ?: error("Unexpected login") },
            renewal,
            { "Phone" },
            Clock.fixed(now, ZoneOffset.UTC)
        )

        suspend fun assertLoggedOut() {
            val restored = store.read()
            assertEquals(RefreshState.LoggedOut, restored.refreshState)
            assertEquals(null, restored.identity)
            assertEquals(SenderContext("account", "sender"), restored.restoration)
            assertEquals(emptySet<String>(), restored.closedSenderIds)
            assertEquals(listOf("pairing-key"), store.pairingKeys)
            assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
            val restarted = login()
            restarted.restore()
            assertEquals(LoginState.Welcome, restarted.state.value)
        }
    }

    private class Pause {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        suspend fun await() {
            entered.complete(Unit)
            resume.await()
        }
    }

    private class MemoryStore(var snapshot: IdentitySnapshot) :
        IdentityStore,
        LogoutStore {
        var readPause: Pause? = null
        var writePause: Pause? = null
        var logoutPause: Pause? = null
        var failLogout = false
        var failReads = 0
        var pairingKeys = listOf("pairing-key")
        var loginCommits = 0

        override suspend fun read(): IdentitySnapshot {
            if (failReads > 0) {
                failReads--
                throw IdentityStorageException()
            }
            val current = snapshot
            readPause?.also { readPause = null }?.await()
            return current
        }

        override suspend fun logout(): RefreshCredential? {
            logoutPause?.also { logoutPause = null }?.await()
            if (failLogout) throw IdentityStorageException()
            if (snapshot.refreshState.closesRegistration) return null
            val credential = snapshot.identity?.refresh
            snapshot = snapshot.loggedOut()
            return credential
        }

        override suspend fun clearAfterAccountSwitch(
            expectedGeneration: Long,
            attempt: LoginAttempt
        ): Boolean = error("Unexpected account switch")

        override suspend fun updateRenewal(
            expected: IdentitySnapshot,
            replacement: IdentitySnapshot,
            attempt: LoginAttempt
        ): Boolean {
            if (snapshot != expected) return false
            writePause?.also { writePause = null }?.await()
            return attempt.commit {
                snapshot = replacement
                if (replacement.refreshState.closesRegistration) pairingKeys = emptyList()
            }
        }

        override suspend fun accept(
            expectedGeneration: Long,
            identity: SenderIdentity,
            attempt: LoginAttempt
        ): Boolean {
            if (snapshot.generation != expectedGeneration) return false
            return updateRenewal(
                snapshot,
                IdentitySnapshot(expectedGeneration + 1, identity),
                attempt
            )
                .also { if (it) loginCommits++ }
        }
    }
}
