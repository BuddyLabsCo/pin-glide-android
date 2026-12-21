package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsForwardingTest {
    @Test
    fun overlappingBroadcastsHaveIndependentMessagesAndSelectOnlyUsableEnabledTargets() = runTest {
        val fixture = Fixture(this)
        val store = fixture.store
        store.items = listOf(
            store.items[0],
            store.items[1].copy(enabled = false),
            store.items[1].copy(pairingId = "missing-key", receiverId = "receiver-2", key = null)
        )
        val firstUpload = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val submissions = mutableListOf<Pair<String, DeliveryItem>>()
        val forwarding = SmsForwarding(
            store,
            fixture.renewal,
            DeliveryService { _, messageId, items, canSubmit ->
                assertTrue(canSubmit())
                submissions += messageId to items.single()
                if (submissions.size == 1) {
                    firstUpload.complete(Unit)
                    release.await()
                    assertTrue(canSubmit())
                }
                DeliveryAttempt.Uncertain
            },
            ::encryptMessage,
            { true }
        )
        val session = checkNotNull(forwarding.intakeSession())
        val first = async { forwarding.forward("Synthetic first message", null, session) }
        firstUpload.await()
        forwarding.forward("Synthetic second message", null, session)
        release.complete(Unit)
        first.await()

        assertEquals(listOf("pairing-0", "pairing-0"), submissions.map { it.second.pairingId })
        assertNotEquals(submissions[0].first, submissions[1].first)
        assertNotEquals(
            submissions[0].second.encrypted.nonce,
            submissions[1].second.encrypted.nonce
        )
        assertEquals(listOf(4L, 2L, 2L), store.items.map { it.encryptions })
        assertFalse(store.items[1].enabled)
        assertFalse(store.items[2].keyUsable)
    }

    @Test
    fun revocationDuringUploadPreventsRecoveryAndLaterBroadcasts() = runTest {
        val fixture = Fixture(this)
        val firstUpload = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var submissions = 0
        val forwarding = SmsForwarding(
            fixture.store,
            fixture.renewal,
            DeliveryService { _, _, _, canSubmit ->
                assertTrue(canSubmit())
                submissions++
                firstUpload.complete(Unit)
                release.await()
                assertFalse(canSubmit())
                DeliveryAttempt.Recoverable
            },
            ::encryptMessage,
            { true }
        )
        val session = checkNotNull(forwarding.intakeSession())
        val operation = async { forwarding.forward("Synthetic pending message", null, session) }
        firstUpload.await()
        val identity = checkNotNull(fixture.store.read().identity)
        assertTrue(
            runCatching {
                fixture.renewal.rejectAccess(identity, RefreshState.RegistrationRevoked)
            }.exceptionOrNull() is AuthorizationException
        )
        assertFalse(forwarding.canIntake(session))
        release.complete(Unit)
        operation.await()
        forwarding.forward("Synthetic late message", null, session)

        assertEquals(1, submissions)
        assertEquals(RefreshState.RegistrationRevoked, fixture.store.read().refreshState)
    }

    private class Fixture(scope: CoroutineScope) {
        private val now = Instant.parse("2026-11-12T14:00:09.123Z")
        val store = MessageStore(messageIdentity(now))
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            scope,
            Clock.fixed(now, ZoneOffset.UTC)
        )
    }
}
