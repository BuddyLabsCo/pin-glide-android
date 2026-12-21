package com.buddylabs.pinglide.ui.pairing

import com.buddylabs.pinglide.domain.identity.CredentialRenewal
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
import com.buddylabs.pinglide.ui.home.HomePairingStore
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
import org.junit.Test

class PairingRestorationTest {
    @Test
    fun lostConfirmationThenLoginExpiryReconcilesEstablishedPairingWithoutRescan() = runBlocking {
        withTimeout(10_000) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val now = Instant.now()
                val expiry = now.plusSeconds(3600).toString()
                val store = HomePairingStore(emptyList(), expiry)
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
                var inventoryUnavailable = true
                var confirmations = 0
                val key = ByteArray(32) { 7 }
                val sessions = object : PairingSessionService {
                    override suspend fun authorize(token: String, sessionId: String) = initial
                    override suspend fun cancel(token: String, sessionId: String) =
                        error("An uncertain activation must not be cancelled")

                    override fun watch(token: String, sessionId: String) =
                        if (committed) flowOf(active) else emptyFlow()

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
                        committed = true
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
                assertTrue(committed)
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
                entry.foreground()
                assertFalse(entry.state.value.awaitingRestoration)
                assertEquals(PairingEntryPage.Progress, entry.state.value.page)
                assertEquals(PairingEntryProblem.Unconfirmed, entry.state.value.problem)
                inventoryUnavailable = false
                entry.foreground()
                assertEquals(PairingEntryPage.Success, entry.state.value.page)
                assertEquals("pairing", entry.state.value.activatedPairingId)
                assertEquals(1, confirmations)
                val pairing = store.readPairings().items.single()
                assertEquals("Office", pairing.alias)
                assertArrayEquals(key, pairing.key)
                assertTrue(store.readPairings().provisional.isEmpty())
            } finally {
                scope.cancel()
            }
        }
    }
}
