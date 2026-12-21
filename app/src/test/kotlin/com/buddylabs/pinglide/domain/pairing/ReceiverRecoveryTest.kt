package com.buddylabs.pinglide.domain.pairing

import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.TestSnapshotProtection
import com.buddylabs.pinglide.data.storage.testSenderIdentity
import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReceiverRecoveryTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun confirmedRecoveryAtCapacityReportsRetainedKeyAndReturnsToFreshScan() =
        verify(Scenario.Success, claims = 1, reports = 1)

    @Test
    fun expiredChallengeNeverOpensBrowser() =
        verify(Scenario.Expired, claims = 0, reports = 0, browserCalls = 0)

    @Test
    fun proofForOrdinaryLoginCannotRecoverReceiver() =
        verify(Scenario.Login, claims = 0, reports = 0, browserCalls = 0)

    @Test
    fun ownerProofForRevocationCannotRecoverReceiver() =
        verify(Scenario.Revocation, claims = 0, reports = 0, browserCalls = 0)

    @Test
    fun proofForAnotherAccountCannotRecoverReceiver() =
        verify(Scenario.Account, claims = 0, reports = 0, browserCalls = 0)

    @Test
    fun proofForAnotherReceiverCannotRecoverReceiver() =
        verify(Scenario.Receiver, claims = 0, reports = 0, browserCalls = 0)

    @Test
    fun proofForAnotherSessionCannotRecoverReceiver() =
        verify(Scenario.Session, claims = 0, reports = 0, browserCalls = 0)

    @Test
    fun proofForSupersededGenerationCannotRecoverReceiver() =
        verify(Scenario.Superseded, claims = 0, reports = 0, renewals = 1)

    @Test
    fun generationChangedDuringPostCompletionSyncDiscardsTheOldSuccess() =
        verify(Scenario.SupersededOnSync, claims = 1, reports = 1, renewals = 1)

    @Test
    fun cancelledBrowserPreservesPairings() = verify(Scenario.Cancelled, claims = 0, reports = 0)

    @Test
    fun rejectedProofPreservesPairings() = verify(Scenario.Rejected, claims = 1, reports = 0)

    @Test
    fun mismatchedClaimNeverCompletesRecovery() =
        verify(Scenario.ClaimMismatch, claims = 1, reports = 0)

    @Test
    fun sessionExpiresDuringBrowserAuthorizationWithoutCompleting() =
        verify(Scenario.SessionExpired, claims = 1, reports = 0)

    @Test
    fun authorizationExpiryRenewsWithoutReplayingProof() =
        verify(Scenario.AuthorizeExpired, claims = 1, reports = 0, renewals = 1)

    @Test
    fun completionExpiryRenewsWithoutReplayingReportAndRemainsUnconfirmed() =
        verify(Scenario.CompleteExpired, claims = 1, reports = 1, renewals = 1)

    private fun verify(
        scenario: Scenario,
        claims: Int,
        reports: Int,
        browserCalls: Int = 1,
        renewals: Int = 0
    ) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val store = ProtectedIdentityStore(directory.newFolder(), TestSnapshotProtection())
            assertTrue(
                store.accept(0, testSenderIdentity("account", "sender", "original"), LoginAttempt())
            )
            val retainedKey = ByteArray(32) { 7 }
            val deviceCount = if (scenario == Scenario.SupersededOnSync) 4 else 5
            val devices = (1..deviceCount).map {
                RemotePairing("pairing-$it", "receiver-$it", "Device $it", Presence.Online, "")
            }
            for (device in devices) {
                assertTrue(
                    store.saveProvisional(
                        store.readPairings(),
                        OwnPairing(
                            device.pairingId,
                            device.receiverId,
                            device.alias,
                            key = retainedKey.copyOf(),
                            provisionalSessionId = "original-${device.pairingId}"
                        )
                    )
                )
            }
            assertTrue(store.reconcile(store.readPairings(), devices))
            var renewalCalls = 0
            val renewal = CredentialRenewal(store, { _, operation ->
                renewalCalls++
                RenewalReply(
                    operation.operationId,
                    operation.attempt.toLong(),
                    testSenderIdentity("account", "sender", "renewed")
                )
            }, scope)
            renewal.recover()
            val sessions = Sessions(scenario)
            val pairings = OwnPairings(store, {
                if (scenario == Scenario.SupersededOnSync && sessions.reports == 1 &&
                    renewalCalls == 0
                ) {
                    renewal.authorize(CredentialAccess.Management, store.read().generation)
                }
                devices
            }, renewal, scope)
            var browserRequests = 0
            val recovery = ReceiverRecovery(store, sessions, sessions, renewal, { challenge ->
                browserRequests++
                assertEquals(IdentityPurpose.OwnerAuthentication, challenge.purpose)
                assertEquals("receiver-1", challenge.recovery?.receiverId)
                when (scenario) {
                    Scenario.Expired, Scenario.Login, Scenario.Revocation,
                    Scenario.Account, Scenario.Receiver, Scenario.Session ->
                        error("Invalid challenge reached browser")

                    Scenario.Cancelled -> throw IdentityAuthorizationException(
                        IdentityAuthorizationFailure.Cancelled
                    )

                    Scenario.Superseded -> {
                        val generation = store.read().generation
                        val newer = renewal.authorize(CredentialAccess.Management, generation)
                        assertTrue(newer.generation > generation)
                    }

                    else -> Unit
                }
                "signed-owner-token"
            })
            val entry = PairingEntry(
                store,
                pairings,
                sessions,
                {
                    PairingQr(it, "receiver-1", ByteArray(65), ByteArray(32))
                },
                renewal,
                scope,
                activation = PairingActivation(store, pairings, sessions, {
                    error("Unexpected handshake")
                }, renewal),
                recovery = recovery
            )
            entry.start(PairingHost.Home, recoveringReceiver = true)
            entry.scan("recovery-session", "")
            assertEquals(PairingEntryPage.Recovery, entry.state.value.page)
            assertEquals(0, sessions.challenges)
            // Dismiss before consent and scan the same untouched QR.
            entry.leave()
            entry.start(PairingHost.Home, recoveringReceiver = true)
            entry.scan("recovery-session", "")
            assertEquals(PairingEntryPage.Recovery, entry.state.value.page)
            assertEquals(0, sessions.challenges)
            entry.confirm()
            assertEquals(1, sessions.challenges)
            assertEquals(browserCalls, browserRequests)
            assertEquals(renewals, renewalCalls)
            assertEquals(claims, sessions.claims)
            assertEquals(reports, sessions.reports)
            val retained = store.readPairings().items
            assertEquals(deviceCount, retained.size)
            retained.forEach { assertArrayEquals(retainedKey, it.key) }
            assertFalse(entry.state.value.pending)
            assertResult(entry, scenario)
            entry.freshScan()
            entry.scan("fresh-recovery-session", "")
            assertEquals(PairingEntryPage.Recovery, entry.state.value.page)
            assertEquals("receiver-1", entry.state.value.recoveryReceiverId)
            assertEquals(1, sessions.challenges)
            assertEquals(claims, sessions.claims)
            assertEquals(reports, sessions.reports)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun assertResult(entry: PairingEntry, scenario: Scenario) {
        when (scenario) {
            Scenario.Success -> {
                assertEquals(PairingEntryPage.Scanner, entry.state.value.page)
                entry.scan("recovery-session", "")
                assertEquals(PairingEntryProblem.Closed, entry.state.value.problem)
            }

            Scenario.Superseded, Scenario.SupersededOnSync -> {
                assertEquals(PairingEntryPage.Scanner, entry.state.value.page)
                assertTrue(entry.state.value.recoveringReceiver)
                assertNull(entry.state.value.problem)
            }

            Scenario.SessionExpired -> assertEquals(
                PairingEntryProblem.Closed,
                entry.state.value.problem
            )

            Scenario.CompleteExpired -> assertEquals(
                PairingEntryProblem.Unconfirmed,
                entry.state.value.problem
            )

            else -> assertEquals(PairingEntryProblem.Unavailable, entry.state.value.problem)
        }
    }

    private enum class Scenario {
        Success,
        Expired,
        Login,
        Revocation,
        Account,
        Receiver,
        Session,
        Superseded,
        SupersededOnSync,
        Cancelled,
        Rejected,
        ClaimMismatch,
        SessionExpired,
        AuthorizeExpired,
        CompleteExpired
    }

    private class Sessions(private val scenario: Scenario) :
        PairingSessionService,
        ReceiverRecoveryService {
        private val deadline = Instant.now().plusSeconds(200)
        var challenges = 0
        var claims = 0
        var reports = 0
        private val reportReceived = CompletableDeferred<Unit>()

        override suspend fun challenge(
            identity: SenderIdentity,
            binding: RecoveryBinding
        ): IdentityChallenge {
            challenges++
            assertEquals("account", binding.accountId)
            assertEquals("sender", binding.senderId)
            assertEquals("receiver-1", binding.receiverId)
            assertEquals("recovery-session", binding.sessionId)
            val challengeBinding = when (scenario) {
                Scenario.Revocation -> null
                Scenario.Account -> binding.copy(accountId = "other")
                Scenario.Receiver -> binding.copy(receiverId = "receiver-2")
                Scenario.Session -> binding.copy(sessionId = "another-session")
                else -> binding
            }
            return IdentityChallenge(
                "owner-context", "client", "https://id.invalid/discovery", "https://id.invalid",
                if (scenario == Scenario.Expired) Instant.EPOCH.toString() else deadline.toString(),
                "nonce",
                if (scenario ==
                    Scenario.Login
                ) {
                    IdentityPurpose.ExplicitLogin
                } else {
                    IdentityPurpose.OwnerAuthentication
                },
                binding.senderId, challengeBinding
            )
        }

        override suspend fun authorizeRecovery(
            token: String,
            sessionId: String,
            proof: OwnerProof
        ): PairingSession {
            claims++
            if (scenario == Scenario.AuthorizeExpired) throw AccessExpiredException()
            if (scenario ==
                Scenario.SessionExpired
            ) {
                throw PairingEntryException(PairingEntryProblem.Closed)
            }
            assertEquals("recovery-session", sessionId)
            assertEquals("owner-context", proof.contextId)
            assertEquals("signed-owner-token", proof.idToken)
            if (scenario ==
                Scenario.Rejected
            ) {
                throw PairingEntryException(PairingEntryProblem.Unavailable)
            }
            return session(
                "awaiting_confirmation",
                false,
                false,
                if (scenario == Scenario.ClaimMismatch) "receiver-2" else "receiver-1"
            )
        }

        override suspend fun completeRecovery(
            token: String,
            sessionId: String,
            keyAvailable: Boolean
        ): PairingSession {
            reports++
            assertTrue(keyAvailable)
            if (scenario == Scenario.CompleteExpired) throw AccessExpiredException()
            reportReceived.complete(Unit)
            return session("awaiting_confirmation", true, false)
        }

        override fun watch(token: String, sessionId: String) = flow {
            emit(session("awaiting_confirmation", false, false))
            reportReceived.await()
            emit(session("credential_ready", true, true))
        }

        private fun session(
            state: String,
            senderConfirmed: Boolean,
            receiverConfirmed: Boolean,
            receiver: String = "receiver-1"
        ) = PairingSession(
            "recovery-session", receiver, "sender", null, "recover_receiver",
            state, deadline, senderConfirmed, receiverConfirmed
        )

        override suspend fun authorize(token: String, sessionId: String): PairingSession =
            error("Unexpected ordinary authorization")

        override suspend fun cancel(token: String, sessionId: String) =
            error("Unexpected cancellation")
    }
}
