package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RenewalFailure
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.RenewalServiceException
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsForwardingTest {
    @Test
    fun receivedSmsDoesNotInheritConcurrentLoginLoss() =
        assertConcurrentLoginLoss(DeliveryResult.Received)

    @Test
    fun offlineSmsDoesNotInheritConcurrentLoginLoss() =
        assertConcurrentLoginLoss(DeliveryResult.Offline)

    private fun assertConcurrentLoginLoss(result: DeliveryResult) = runTest {
        val fixture = Fixture(this)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val alerts = mutableListOf<String>()
        val forwarding = SmsForwarding(
            fixture.store,
            fixture.renewal,
            DeliveryService { _, messageId, items, canSubmit ->
                assertTrue(canSubmit())
                if (started.complete(Unit)) {
                    finish.await()
                    DeliveryAttempt.Results(
                        messageId,
                        items.mapIndexed { index, item ->
                            IndexedDeliveryResult(index.toLong(), item.receiverId, result)
                        }
                    )
                } else {
                    DeliveryAttempt.AccessRejected(DeliveryAccessFailure.LoginRequired)
                }
            },
            ::encryptMessage,
            { true }
        )
        val session = checkNotNull(forwarding.intakeSession())
        suspend fun receive(body: String) =
            forwarding.forward(body, null, session) { alerts += body }
        val first = async { receive("first") }
        started.await()
        receive("rejected")
        finish.complete(Unit)
        first.await()
        receive("later")
        assertEquals(listOf("rejected", "later"), alerts)
    }

    @Test
    fun rejectedUploadAndEachLaterEligibleSmsRequestSignInOnce() = runTest {
        val fixture = Fixture(this)
        var alerts = 0
        var uploads = 0
        val forwarding = SmsForwarding(
            fixture.store,
            fixture.renewal,
            DeliveryService { _, _, _, _ ->
                uploads++
                DeliveryAttempt.AccessRejected(DeliveryAccessFailure.LoginRequired)
            },
            ::encryptMessage,
            { true }
        )
        val session = checkNotNull(forwarding.intakeSession())
        suspend fun receive() = forwarding.forward("Synthetic SMS", null, session) { alerts++ }
        receive()
        assertEquals(1, alerts)
        receive()
        assertEquals(2, alerts)
        assertEquals(1, uploads)
        val targets = fixture.store.items
        fixture.store.items = listOf(
            targets.first().copy(enabled = false),
            targets.last().copy(key = null)
        )
        receive()
        fixture.store.items = emptyList()
        receive()
        fixture.store.items = targets
        fixture.renewal.logout(fixture.store).await()
        receive()
        assertEquals(2, alerts)
    }

    @Test
    fun expiredRefreshRequestsSignInAndTemporaryNetworkLossStaysSilent() = runTest {
        val now = Instant.parse("2026-12-01T00:00:00Z")
        suspend fun alertCount(age: Long, failure: RenewalFailure) = supervisorScope {
            val store = MessageStore(messageIdentity(now.minusSeconds(age)))
            val renewal = CredentialRenewal(
                store,
                { _, _ -> throw RenewalServiceException(failure) },
                this,
                Clock.fixed(now, ZoneOffset.UTC)
            )
            val forwarding = SmsForwarding(
                store,
                renewal,
                DeliveryService { _, _, _, _ ->
                    check(age == 0L)
                    DeliveryAttempt.AccessRejected(DeliveryAccessFailure.Expired)
                },
                ::encryptMessage,
                { true }
            )
            var alerts = 0
            forwarding.forward("Synthetic SMS", null, renewal.sessionGeneration) { alerts++ }
            alerts
        }
        assertEquals(1, alertCount(90_000L, RenewalFailure.Uncertain))
        assertEquals(0, alertCount(4_000L, RenewalFailure.Uncertain))
        assertEquals(1, alertCount(4_000L, RenewalFailure.CredentialExpired))
        assertEquals(1, alertCount(0L, RenewalFailure.CredentialExpired))
        assertEquals(0, alertCount(0L, RenewalFailure.Uncertain))
    }

    @Test
    fun overlappingBroadcastsHaveIndependentMessagesAndSelectOnlyUsableEnabledTargets() =
        assertOverlappingBroadcasts("Synthetic first message", "Synthetic second message")

    @Test
    fun identicalOverlappingBroadcastsAreNotDeduplicated() =
        assertOverlappingBroadcasts("Synthetic repeated message", "Synthetic repeated message")

    private fun assertOverlappingBroadcasts(firstBody: String, secondBody: String) = runTest {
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
        val receivedAt = 1_794_492_009_123L
        val first = async { forwarding.forward(firstBody, receivedAt, session) }
        firstUpload.await()
        forwarding.forward(secondBody, receivedAt, session)
        release.complete(Unit)
        first.await()

        assertEquals(listOf("pairing-0", "pairing-0"), submissions.map { it.second.pairingId })
        assertNotEquals(submissions[0].first, submissions[1].first)
        assertNotEquals(
            submissions[0].second.encrypted.nonce,
            submissions[1].second.encrypted.nonce
        )
        val payloads = submissions.map { (_, item) ->
            val key = checkNotNull(store.items.single { it.pairingId == item.pairingId }.key)
            decryptDelivery(item.encrypted, key)
        }
        assertEquals(
            listOf(firstBody, secondBody),
            payloads.map {
                it.getValue("smsText").jsonPrimitive.content
            }
        )
        assertEquals(
            List(2) { "2026-11-12T14:00:09.123Z" },
            payloads.map { it.getValue("receivedAt").jsonPrimitive.content }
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

    @Test
    fun temporaryRenewalOutageStaysSilentAndNextSmsRecoversWhenServiceReturns() = runTest {
        supervisorScope {
            val now = Instant.parse("2026-12-01T00:00:00Z")
            val initial = messageIdentity(now, expiry = now.plusSeconds(60))
            val store = MessageStore(initial)
            var failing = true
            val renewed = SenderIdentity(
                initial.accountId,
                initial.senderId,
                ManagementCredential("new-management", now.plusSeconds(3_600).toString()),
                UploadCredential("new-upload", now.plusSeconds(3_600).toString()),
                RefreshCredential("new-refresh", now.plusSeconds(86_400).toString())
            )
            val renewal = CredentialRenewal(
                store,
                { _, operation ->
                    if (failing) throw RenewalServiceException(RenewalFailure.NotSent)
                    RenewalReply(operation.operationId, operation.attempt.toLong(), renewed)
                },
                this,
                Clock.fixed(now, ZoneOffset.UTC),
                retransmitBackoff = {}
            )
            var usedToken: String? = null
            var uploads = 0
            val forwarding = SmsForwarding(
                store,
                renewal,
                DeliveryService { token, messageId, items, _ ->
                    usedToken = token
                    uploads++
                    DeliveryAttempt.Results(
                        messageId,
                        items.mapIndexed { index, item ->
                            IndexedDeliveryResult(
                                index.toLong(),
                                item.receiverId,
                                DeliveryResult.Received
                            )
                        }
                    )
                },
                ::encryptMessage,
                { true }
            )
            val session = checkNotNull(forwarding.intakeSession())
            var alerts = 0
            suspend fun receive(body: String) = forwarding.forward(body, null, session) { alerts++ }

            receive("Synthetic outage one")
            receive("Synthetic outage two")

            assertEquals(0, alerts)
            assertEquals(0, uploads)
            val expired = store.read()
            assertEquals(1L, expired.generation)
            assertEquals(null, expired.renewal)

            failing = false
            receive("Synthetic recovered")

            assertEquals(0, alerts)
            assertEquals(1, uploads)
            assertEquals("new-upload", usedToken)
            assertEquals(2L, store.read().generation)
        }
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
