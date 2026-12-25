package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.domain.forwarding.DeliveryAttempt
import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.IndexedDeliveryResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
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
        val other = push.encrypt(ByteArray(32), "other SMS", null)
        val marked = push.encrypt(ByteArray(32), "smoke SMS", null)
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
        val push = SmokeSmsPush("smoke SMS", pairingId = "pairing", receiverId = "receiver")
        val marked = push.encrypt(ByteArray(32), "smoke SMS", null)
        val service = push.observe(repliesWith(DeliveryResult.Offline))
        service.upload("token", "message", listOf(DeliveryItem("pairing", "receiver", marked))) {
            true
        }

        var reported: DeliveryResult? = null
        val checked = runCatching { push.requireReceived { reported = it } }
        assertEquals(DeliveryResult.Offline, reported)
        assertTrue(checked.exceptionOrNull() is IllegalStateException)
    }

    private fun repliesWith(status: DeliveryResult) = DeliveryService { _, id, items, _ ->
        DeliveryAttempt.Results(
            id,
            listOf(IndexedDeliveryResult(0, items.single().receiverId, status))
        )
    }
}
