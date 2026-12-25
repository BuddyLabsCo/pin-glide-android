package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.domain.forwarding.DeliveryAccessFailure
import com.buddylabs.pinglide.domain.forwarding.DeliveryAttempt
import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.IndexedDeliveryResult
import com.buddylabs.pinglide.domain.forwarding.send
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmokeSmsPushTest {
    @Test
    fun receivedOnlyCompletesForTheMarkedSmsAndBothTargetIds() = runTest {
        val push = SmokeSmsPush("smoke SMS", pairingId = "pairing", receiverId = "receiver")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            var reported: DeliveryResult? = null
            push.requireReceived { reported = it }
            reported
        }
        val marked = push.encrypt(ByteArray(32), "smoke SMS", null)
        val other = push.encrypt(ByteArray(32), "other SMS", null)
        val matching = DeliveryItem("pairing", "receiver", marked)
        val service = push.observe(repliesWith(DeliveryResult.Received))

        for (item in listOf(
            matching.copy(encrypted = other),
            matching.copy(pairingId = "different pairing"),
            matching.copy(receiverId = "different receiver")
        )) {
            service.upload("token", "message", listOf(item)) { true }
            yield()
            assertFalse(result.isCompleted)
        }

        service.upload("token", "message", listOf(matching)) { true }
        assertEquals(DeliveryResult.Received, result.await())
    }

    @Test
    fun matchingOfflineFailsTheActualPushCheck() = runTest {
        assertMatchingFailure(DeliveryResult.Offline, repliesWith(DeliveryResult.Offline))
    }

    @Test
    fun terminalFailuresReportTheMappedCategory() = runTest {
        val failures = listOf(
            DeliveryAttempt.RequestRejected to DeliveryResult.RequestError,
            DeliveryAttempt.AccessRejected(DeliveryAccessFailure.LoginRequired) to
                DeliveryResult.LoginRequired,
            DeliveryAttempt.Uncertain to DeliveryResult.Uncertain,
            DeliveryAttempt.Recoverable to DeliveryResult.Uncertain
        )
        for ((attempt, expected) in failures) {
            assertMatchingFailure(expected, DeliveryService { _, _, _, _ -> attempt })
        }
    }

    @Test
    fun firstRecoverableAttemptWaitsForTheSuccessfulRetry() = runTest {
        val push = SmokeSmsPush("smoke SMS", pairingId = "pairing", receiverId = "receiver")
        val marked = push.encrypt(ByteArray(32), "smoke SMS", null)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            var reported: DeliveryResult? = null
            push.requireReceived { reported = it }
            reported
        }
        var uploads = 0
        val service = push.observe(
            DeliveryService { _, id, items, _ ->
                if (++uploads == 1) {
                    DeliveryAttempt.Recoverable
                } else {
                    yield()
                    assertFalse(result.isCompleted)
                    DeliveryAttempt.Results(
                        id,
                        listOf(
                            IndexedDeliveryResult(
                                0,
                                items.single().receiverId,
                                DeliveryResult.Received
                            )
                        )
                    )
                }
            }
        )

        service.send("token", "message") { listOf(DeliveryItem("pairing", "receiver", marked)) }

        assertEquals(2, uploads)
        assertEquals(DeliveryResult.Received, withTimeout(1_000) { result.await() })
    }

    private suspend fun assertMatchingFailure(expected: DeliveryResult, service: DeliveryService) {
        val push = SmokeSmsPush("smoke SMS", pairingId = "pairing", receiverId = "receiver")
        val marked = push.encrypt(ByteArray(32), "smoke SMS", null)
        push.observe(service).send("token", "message") {
            listOf(DeliveryItem("pairing", "receiver", marked))
        }

        var reported: DeliveryResult? = null
        val checked = runCatching { withTimeout(1_000) { push.requireReceived { reported = it } } }
        assertEquals(expected, reported)
        assertTrue(checked.exceptionOrNull() is IllegalStateException)
    }

    private fun repliesWith(status: DeliveryResult) = DeliveryService { _, id, items, _ ->
        DeliveryAttempt.Results(
            id,
            listOf(IndexedDeliveryResult(0, items.single().receiverId, status))
        )
    }
}
