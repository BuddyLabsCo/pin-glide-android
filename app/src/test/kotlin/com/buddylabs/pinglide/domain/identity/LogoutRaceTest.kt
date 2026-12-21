package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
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
    fun sameSenderLoginAndRestorationCarryTheirInitiatingPurpose() = withSession {
        val seen = mutableListOf<Pair<IdentityPurpose, String?>>()
        val authorization = ChallengeAuthorization {
            seen += it.purpose to it.senderId
            throw IdentityAuthorizationException(IdentityAuthorizationFailure.Cancelled)
        }
        val service = LoginService { _, senderId, purpose, authorize ->
            authorize(
                IdentityChallenge(
                    "context",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    now.plusSeconds(300).toString(),
                    "nonce",
                    purpose,
                    senderId
                )
            )
            error("Cancelled browser cannot complete login")
        }
        store.snapshot = store.snapshot.copy(refreshState = RefreshState.LoginRequired)
        val clock = Clock.fixed(now, ZoneOffset.UTC)
        val restoration =
            SenderRestoration(store, authorization, service, renewal, { "Phone" }, clock)
        restoration.restore()
        assertEquals(RestorationState.Cancelled, restoration.state.value)

        renewal.logout(store).await()
        val login = ExplicitLogin(store, authorization, service, renewal, { "Phone" }, clock)
        login.beginRegistration()
        login.login()
        assertEquals(LoginState.Cancelled, login.state.value)
        login.acknowledgeCancellation()
        assertEquals(LoginState.Entry, login.state.value)
        assertEquals(
            listOf(
                IdentityPurpose.SenderRestoration to "sender",
                IdentityPurpose.ExplicitLogin to "sender"
            ),
            seen
        )
    }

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
                assertEquals(IdentityPurpose.OwnerAuthentication, it.purpose)
                events += "authorize:${it.contextId}"
                "signed-id-token"
            },
            SenderRevocationService { _, _, proof ->
                events += "submit:${proof.contextId}:${proof.idToken}"
                RevocationReply.CurrentSenderRevoked
            },
            scope,
            ownerChallenges = OwnerChallengeProvider { _, target ->
                events += "challenge"
                IdentityChallenge(
                    "context",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    "2030-01-01T00:05:00Z",
                    "nonce",
                    purpose = IdentityPurpose.OwnerAuthentication,
                    senderId = target
                )
            },
            now = { now }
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
            ownerChallenges = { _, target ->
                IdentityChallenge(
                    "context",
                    "client",
                    "https://id.example/discovery",
                    "https://id.example",
                    "2030-01-01T00:05:00Z",
                    "nonce",
                    purpose = IdentityPurpose.OwnerAuthentication,
                    senderId = target
                )
            },
            now = { now }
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
        val paused = LogoutRacePause()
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
        val paused = LogoutRacePause()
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
        val paused = LogoutRacePause()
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
        val paused = LogoutRacePause()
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
        val pending = LogoutRacePause()
        store.writePause = pending
        val request = scope.async(start = CoroutineStart.UNDISPATCHED) { login.login() }
        pending.entered.await()
        val logout = LogoutRacePause()
        store.logoutPause = logout
        val local = renewal.logout(store)
        logout.entered.await()
        pending.resume.complete(Unit)
        request.await()
        logout.resume.complete(Unit)
        local.await()

        assertEquals(0, store.loginCommits)
        assertEquals(LoginState.Welcome, login.state.value)
        assertLoggedOut()
    }

    @Test
    fun newerLoginInvalidatesOlderAttemptBeforeEitherCommits() = withSession {
        renewal.logout(store).await()
        val first = login(identity).also { it.beginRegistration() }
        val second = login(identity).also { it.beginRegistration() }
        val pending = LogoutRacePause()
        store.writePause = pending
        val request = scope.async(start = CoroutineStart.UNDISPATCHED) { first.login() }
        pending.entered.await()
        second.login()
        pending.resume.complete(Unit)
        request.await()

        assertEquals(1, store.loginCommits)
        assertEquals(LoginState.FirstDevice, second.state.value)
        assertEquals(LoginState.FirstDevice, first.state.value)
    }

    @Test
    fun logoutCancelsRenewalWaitingToCommit() = withSession {
        val pending = LogoutRacePause()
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
        val store = LogoutRaceStore(IdentitySnapshot(generation = 1, identity = identity))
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
            LoginService { _, _, _, _ -> reply ?: error("Unexpected login") },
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
}
