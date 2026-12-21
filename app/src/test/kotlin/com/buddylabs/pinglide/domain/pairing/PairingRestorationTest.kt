package com.buddylabs.pinglide.domain.pairing

import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.TestSnapshotProtection
import com.buddylabs.pinglide.data.storage.testSenderIdentity
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingConnection
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import com.buddylabs.pinglide.domain.pairing.PairingEvent
import com.buddylabs.pinglide.domain.pairing.PairingFailure
import com.buddylabs.pinglide.domain.pairing.PairingHandshake
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.domain.pairing.PairingQr
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.domain.pairing.PairingSession
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PairingRestorationTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun lostConfirmationThenLoginExpiryReconcilesEstablishedPairingWithoutRescan() =
        verifyInterrupted(activationCommitted = true)

    @Test
    fun unfinishedSessionAfterLoginRequiresFreshScanAndNeverCompletesAgain() =
        verifyInterrupted(activationCommitted = false)

    private fun verifyInterrupted(activationCommitted: Boolean) = runBlocking {
        withTimeout(10_000) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val now = Instant.now()
                val expiry = now.plusSeconds(3600).toString()
                val protection = TestSnapshotProtection()
                val store = ProtectedIdentityStore(directory.newFolder(), protection)
                assertTrue(
                    store.accept(
                        0,
                        testSenderIdentity("account", "sender", "first"),
                        LoginAttempt()
                    )
                )
                val renewal =
                    CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
                val initial = PairingSession(
                    "session", "receiver", "sender", "pairing", "new_receiver",
                    "awaiting_confirmation", now.plusSeconds(240), false, false
                )
                val active = PairingSession(
                    "session", "receiver", "sender", "pairing", "new_receiver",
                    "credential_ready", initial.expiresAt, true, true
                )
                var committed = false
                var inventoryUnavailable = activationCommitted
                var confirmations = 0
                val key = ByteArray(32) { 7 }
                val sessions = object : PairingSessionService {
                    override suspend fun authorize(token: String, sessionId: String) = initial
                    override suspend fun cancel(token: String, sessionId: String) =
                        error("An uncertain activation must not be cancelled")

                    override fun watch(token: String, sessionId: String) = if (confirmations == 0) {
                        emptyFlow()
                    } else if (committed) {
                        flowOf(active)
                    } else {
                        flowOf(
                            PairingSession(
                                "session", "receiver", "sender", "pairing", "new_receiver",
                                "awaiting_confirmation", initial.expiresAt, false, true
                            )
                        )
                    }

                    override fun connect(token: String, sessionId: String) =
                        object : PairingConnection {
                            override val events = flowOf(
                                PairingEvent.State(initial),
                                PairingEvent.Relay(byteArrayOf(1))
                            )
                            override fun send(payload: ByteArray) = Unit
                            override fun close() = Unit
                        }

                    override suspend fun complete(
                        token: String,
                        sessionId: String
                    ): PairingSession {
                        confirmations++
                        committed = activationCommitted
                        throw PairingServiceException(PairingFailure.LoginRequired)
                    }
                }
                val pairings = OwnPairings(store, {
                    if (!committed) {
                        emptyList()
                    } else {
                        if (inventoryUnavailable) {
                            throw PairingServiceException(
                                PairingFailure.Unavailable
                            )
                        }
                        listOf(
                            RemotePairing(
                                "pairing",
                                "receiver",
                                "Office",
                                Presence.Online,
                                now.toString()
                            )
                        )
                    }
                }, renewal, scope)
                val activation = PairingActivation(
                    store,
                    pairings,
                    sessions,
                    {
                        object : PairingHandshake {
                            override val init = byteArrayOf(1)
                            override val messageKey = key
                            override fun confirm(payload: ByteArray) = byteArrayOf(2)
                            override fun close() = Unit
                        }
                    },
                    renewal
                )
                val entry = PairingEntry(
                    store,
                    pairings,
                    sessions,
                    { PairingQr(it, "receiver", ByteArray(65), ByteArray(32)) },
                    renewal,
                    scope,
                    activation = activation
                )
                entry.start(PairingHost.Home)
                entry.scan("session", "Office")
                entry.confirm()
                assertEquals(activationCommitted, committed)
                assertEquals(PairingEntryProblem.Unconfirmed, entry.state.value.problem)
                assertArrayEquals(key, store.readPairings().provisional.single().key)
                entry.pauseForLogin()
                assertTrue(entry.state.value.awaitingRestoration)

                val restoration = SenderRestoration(
                    store,
                    { error("No browser in this fixture") },
                    { _, _, _, _ ->
                        SenderIdentity(
                            "account",
                            "sender",
                            ManagementCredential("new-m", expiry),
                            UploadCredential("new-u", expiry),
                            RefreshCredential("new-f", expiry)
                        )
                    },
                    renewal,
                    { "Phone" }
                )
                restoration.restore()
                assertEquals(RestorationState.Restored, restoration.state.value)
                // This is also called independently by process startup and foreground authorization.
                activation.recover()
                assertEquals(1, confirmations)
                if (activationCommitted) {
                    protection.failOpen = true
                    entry.foreground()
                    protection.failOpen = false
                    assertTrue(entry.state.value.awaitingRestoration)
                    assertTrue(entry.state.value.restorationNeedsRetry)
                    assertFalse(entry.state.value.pending)
                    assertEquals(PairingEntryProblem.Unconfirmed, entry.state.value.problem)
                    assertArrayEquals(key, store.readPairings().provisional.single().key)
                    entry.foreground(retryRestoration = true)
                } else {
                    entry.foreground()
                }
                if (activationCommitted) {
                    assertTrue(entry.state.value.awaitingRestoration)
                    assertEquals(PairingEntryPage.Progress, entry.state.value.page)
                    assertEquals(PairingEntryProblem.Unconfirmed, entry.state.value.problem)
                    inventoryUnavailable = false
                    entry.foreground(retryRestoration = true)
                    assertFalse(entry.state.value.awaitingRestoration)
                    assertEquals(PairingEntryPage.Success, entry.state.value.page)
                    assertEquals("pairing", entry.state.value.activatedPairingId)
                    val pairing = store.readPairings().items.single()
                    assertEquals("Office", pairing.alias)
                    assertArrayEquals(key, pairing.key)
                    assertTrue(store.readPairings().provisional.isEmpty())
                } else {
                    assertFalse(entry.state.value.awaitingRestoration)
                    assertEquals(PairingEntryPage.Idle, entry.state.value.page)
                    assertEquals(store.read().generation, entry.state.value.restoredScanGeneration)
                    assertTrue(store.readPairings().items.isEmpty())
                    // The key stays recoverable if the earlier request eventually commits.
                    assertArrayEquals(key, store.readPairings().provisional.single().key)
                    activation.recover()
                    entry.start(PairingHost.Home)
                    entry.scan("session", "Old session")
                    assertEquals(PairingEntryProblem.Closed, entry.state.value.problem)
                }
                assertEquals(1, confirmations)
            } finally {
                scope.cancel()
            }
        }
    }
}
