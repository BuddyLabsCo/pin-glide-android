package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.RenewalService
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryGuardTest {
    private val now = Instant.parse("2026-11-12T14:00:09.123Z")

    @Test
    fun bothDeliveryPathsRejectAGenerationSupersededAfterAuthorization() = runTest {
        for (explicitTest in listOf(false, true)) {
            val fixture = Fixture(this)
            val store = fixture.store
            var reads = 0
            var generationChanged = false
            store.beforePairingRead = {
                if (++reads == 2) {
                    val current = store.read()
                    generationChanged = store.updateRenewal(
                        current,
                        current.copy(generation = current.generation + 1)
                    )
                }
            }
            var submissions = 0
            val delivery = DeliveryService { _, _, _, _ ->
                submissions++
                DeliveryAttempt.Uncertain
            }
            assertNull(fixture.send(explicitTest, delivery))
            assertTrue(generationChanged)
            assertEquals(2L, store.read().generation)
            assertEquals(0, submissions)
            assertEquals(listOf(2L, 2L), store.items.map { it.encryptions })
        }
    }

    @Test
    fun bothDeliveryPathsRecheckPairingKeysBeforeRecovery() = runTest {
        for (explicitTest in listOf(false, true)) {
            val fixture = Fixture(this)
            val batches = mutableListOf<List<String>>()
            val checks = mutableListOf<Boolean>()
            val delivery = DeliveryService { _, _, items, canSubmit ->
                batches.add(items.map { it.pairingId })
                checks.add(canSubmit())
                fixture.store.items = fixture.store.items.map { target ->
                    if (target.pairingId == "pairing-0") {
                        target.copy(key = ByteArray(32) { 99 })
                    } else {
                        target
                    }
                }
                checks.add(canSubmit())
                DeliveryAttempt.Recoverable
            }
            assertNull(fixture.send(explicitTest, delivery))
            val expected = if (explicitTest) {
                listOf(
                    "pairing-0"
                )
            } else {
                listOf("pairing-0", "pairing-1")
            }
            assertEquals(listOf(expected), batches)
            assertEquals(listOf(true, false), checks)
        }
    }

    @Test
    fun testFeedbackKeepsUncertaintyAndRefreshesExpiredAccessWithoutAnotherUpload() = runTest {
        var renewals = 0
        val fixture = Fixture(
            this,
            RenewalService { _, operation ->
                renewals++
                RenewalReply(
                    operation.operationId,
                    operation.attempt.toLong(),
                    messageIdentity(now, "renewed")
                )
            }
        )
        var submissions = 0
        val delivery = DeliveryService { token, _, _, canSubmit ->
            assertEquals("upload-initial", token)
            assertTrue(canSubmit())
            when (++submissions) {
                1 -> DeliveryAttempt.Recoverable
                2 -> DeliveryAttempt.AccessRejected(DeliveryAccessFailure.Expired)
                else -> error("Unexpected delivery replay")
            }
        }
        val outcome = checkNotNull(fixture.send(true, delivery))
        assertEquals(DeliveryResult.LoginRequired, outcome.result)
        assertTrue(outcome.priorUncertainty)
        assertEquals(DeliveryResult.Uncertain, outcome.feedbackResult)
        assertEquals(2, submissions)
        assertEquals(1, renewals)
        assertEquals("upload-renewed", fixture.store.read().identity?.upload?.token)
    }

    @Test
    fun negativeRecoveryResultsRetainUnconfirmedTestFeedback() = runTest {
        for (result in listOf(DeliveryResult.Offline, DeliveryResult.InvalidPairing)) {
            val fixture = Fixture(this)
            var submissions = 0
            val delivery = DeliveryService { _, messageId, items, canSubmit ->
                assertTrue(canSubmit())
                when (++submissions) {
                    1 -> DeliveryAttempt.Recoverable

                    2 -> DeliveryAttempt.Results(
                        messageId,
                        listOf(
                            IndexedDeliveryResult(
                                0,
                                items.single().receiverId,
                                result
                            )
                        )
                    )

                    else -> error("Unexpected delivery replay")
                }
            }
            val outcome = checkNotNull(fixture.send(true, delivery))
            assertEquals(result, outcome.result)
            assertTrue(outcome.priorUncertainty)
            assertEquals(DeliveryResult.Uncertain, outcome.feedbackResult)
            assertEquals(2, submissions)
        }
    }

    @Test
    fun loginRejectionDuringRecoveryPublishesLoginLossAndKeepsUnconfirmedFeedback() = runTest {
        val fixture = Fixture(this)
        var submissions = 0
        val delivery = DeliveryService { _, _, _, canSubmit ->
            assertTrue(canSubmit())
            when (++submissions) {
                1 -> DeliveryAttempt.Recoverable
                2 -> DeliveryAttempt.AccessRejected(DeliveryAccessFailure.LoginRequired)
                else -> error("Unexpected delivery replay")
            }
        }
        val outcome = checkNotNull(fixture.send(true, delivery))
        assertEquals(DeliveryResult.LoginRequired, outcome.result)
        assertTrue(outcome.priorUncertainty)
        assertEquals(DeliveryResult.Uncertain, outcome.feedbackResult)
        assertEquals(RefreshState.LoginRequired, fixture.store.read().refreshState)
        assertEquals(2, submissions)
    }

    private inner class Fixture(
        scope: CoroutineScope,
        service: RenewalService = RenewalService { _, _ -> error("Unexpected renewal") }
    ) {
        val store = MessageStore(messageIdentity(now))
        val renewal = CredentialRenewal(store, service, scope, Clock.fixed(now, ZoneOffset.UTC))

        suspend fun send(explicitTest: Boolean, delivery: DeliveryService): TestMessageOutcome? {
            if (explicitTest) {
                return PairingTestMessage(
                    store,
                    renewal,
                    ::encryptTestMessage,
                    delivery
                ).send("pairing-0")
            }
            SmsForwarding(
                store,
                renewal,
                delivery,
                ::encryptMessage,
                { true },
                OtpExtraction { _, _ -> null }
            ).forward("Original message", now.toEpochMilli())
            return null
        }
    }
}
