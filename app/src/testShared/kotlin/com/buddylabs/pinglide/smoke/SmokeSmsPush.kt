package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.domain.forwarding.DeliveryAttempt
import com.buddylabs.pinglide.domain.forwarding.DeliveryCiphertext
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.indexedResults
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import kotlinx.coroutines.CompletableDeferred

internal class SmokeSmsPush(
    private val expectedBody: String,
    private val pairingId: String,
    private val receiverId: String
) {
    private val outcome = CompletableDeferred<DeliveryResult>()

    @Volatile
    private var markedCiphertext: DeliveryCiphertext? = null

    fun encrypt(key: ByteArray, body: String, receivedAt: Long?): DeliveryCiphertext =
        encryptMessage(key, body, receivedAt).also {
            // The smoke verifies one eligible target before injecting the marked SMS.
            if (body == expectedBody) markedCiphertext = it
        }

    fun observe(service: DeliveryService) = DeliveryService { token, messageId, items, canSubmit ->
        service.upload(token, messageId, items, canSubmit).also { attempt ->
            if (attempt is DeliveryAttempt.Results) {
                val index = items.indexOfFirst {
                    it.encrypted === markedCiphertext &&
                        it.pairingId == pairingId && it.receiverId == receiverId
                }
                if (index >= 0) outcome.complete(attempt.indexedResults(messageId, items)[index])
            }
        }
    }

    suspend fun requireReceived(report: (DeliveryResult) -> Unit) {
        val result = outcome.await()
        report(result)
        check(result == DeliveryResult.Received) { "System SMS push failed" }
    }
}
