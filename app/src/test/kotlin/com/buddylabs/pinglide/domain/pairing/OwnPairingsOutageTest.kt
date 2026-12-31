package com.buddylabs.pinglide.domain.pairing

import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RenewalFailure
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.RenewalService
import com.buddylabs.pinglide.domain.identity.RenewalServiceException
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnPairingsOutageTest {
    @Test
    fun temporaryRenewalOutagePreservesCachedTargetsClearsPresenceAndRecovers() = runBlocking {
        withTimeout(5_000) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val store = MemoryStore(identity("initial", now.plusSeconds(3_600)))
                var failing = false
                val renewal = CredentialRenewal(
                    store,
                    RenewalService { _, operation ->
                        if (failing) throw RenewalServiceException(RenewalFailure.NotSent)
                        RenewalReply(
                            operation.operationId,
                            operation.attempt.toLong(),
                            identity("recovered", now.plusSeconds(3_600))
                        )
                    },
                    scope,
                    Clock.fixed(now, ZoneOffset.UTC),
                    retransmitBackoff = {}
                )
                val home = OwnPairings(
                    store,
                    PairingService {
                        listOf(
                            RemotePairing(
                                "pairing",
                                "receiver",
                                "Desk",
                                Presence.Online,
                                now.toString()
                            )
                        )
                    },
                    renewal,
                    scope
                )
                home.refresh()
                assertEquals(AuthorizationState.Ready, home.state.value.authorization)
                assertEquals(Presence.Online, home.state.value.targets.single().presence)

                failing = true
                val failure = runCatching {
                    renewal.authorize(CredentialAccess.Management, store.read().generation)
                }.exceptionOrNull()
                assertEquals(
                    AuthorizationState.TemporarilyUnavailable,
                    (failure as AuthorizationException).outcome
                )
                val state = home.state.first {
                    it.authorization == AuthorizationState.TemporarilyUnavailable
                }
                assertEquals(1, state.targets.size)
                assertEquals("Desk", state.targets.single().alias)
                assertTrue(state.targets.single().enabled)
                assertEquals(Presence.Unknown, state.targets.single().presence)
                assertNull(state.targets.single().stateChangedAt)
                assertTrue(state.temporaryFailure)
                assertFalse(state.listRefreshFailed)
                assertEquals(HomeReadiness.Unknown, state.readiness(true))

                failing = false
                renewal.authorize(CredentialAccess.Management, store.read().generation)
                home.refresh()
                assertEquals(AuthorizationState.Ready, home.state.value.authorization)
                assertEquals(Presence.Online, home.state.value.targets.single().presence)
                assertFalse(home.state.value.temporaryFailure)
                assertEquals(2L, store.read().generation)
                assertNull(store.read().renewal)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun temporaryFailureHidesWhileRefreshingAndKeepsAuthoritativeLogins() {
        val unavailable = HomeState(authorization = AuthorizationState.TemporarilyUnavailable)
        assertTrue(unavailable.temporaryFailure)
        assertFalse(unavailable.copy(refreshing = true).temporaryFailure)
        assertFalse(
            unavailable.copy(authorization = AuthorizationState.LoginRequired).temporaryFailure
        )
        assertEquals(
            HomeReadiness.LoginRequired,
            unavailable.copy(authorization = AuthorizationState.RecoveryRequired).readiness(true)
        )
    }

    private class MemoryStore(initial: SenderIdentity) :
        IdentityStore,
        PairingStore {
        private var authority = IdentitySnapshot(1, initial)
        private var revision = 1L
        private var items = listOf(OwnPairing("pairing", "receiver", "Desk", true, ByteArray(32)))

        override suspend fun read(): IdentitySnapshot = authority

        override suspend fun updateRenewal(
            expected: IdentitySnapshot,
            replacement: IdentitySnapshot,
            attempt: LoginAttempt
        ): Boolean {
            if (authority !== expected) return false
            return attempt.commit(
                registrationRevoked = replacement.refreshState == RefreshState.RegistrationRevoked
            ) { authority = replacement }
        }

        override suspend fun accept(
            expectedGeneration: Long,
            identity: SenderIdentity,
            attempt: LoginAttempt
        ): Boolean = false

        override suspend fun readPairings(): PairingSnapshot =
            PairingSnapshot(authority, revision, true, items)

        override suspend fun reconcile(
            expected: PairingSnapshot,
            items: List<RemotePairing>
        ): Boolean {
            if (!matches(expected)) return false
            this.items = items.map { remote ->
                this.items.single { it.pairingId == remote.pairingId }.copy(alias = remote.alias)
            }
            revision++
            return true
        }

        override suspend fun select(
            expected: PairingSnapshot,
            pairingId: String,
            enabled: Boolean
        ): Boolean = false

        private fun matches(expected: PairingSnapshot): Boolean =
            authority.generation == expected.authority.generation &&
                authority.refreshState == expected.authority.refreshState &&
                revision == expected.revision
    }

    private fun identity(token: String, expiresAt: Instant) = SenderIdentity(
        "account",
        "sender",
        ManagementCredential("management-$token", expiresAt.toString()),
        UploadCredential("upload-$token", expiresAt.toString()),
        RefreshCredential("refresh-$token", now.plusSeconds(86_400).toString())
    )

    private val now = Instant.parse("2026-11-09T12:00:00Z")
}
