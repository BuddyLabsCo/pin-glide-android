package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.data.service.MessageDeliveryService
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.RenewalService
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardingTimestampTest {
    private val now = Instant.parse("2026-11-12T14:00:09.123Z")

    @Test
    fun smsKeepsOriginalTextAndTimeAcrossTargetsAndIdenticalHttpRecovery() = runBlocking {
        withTimeout(5_000) {
            val store = MessageStore(messageIdentity(now))
            val renewal =
                CredentialRenewal(
                    store,
                    RenewalService { _, _ ->
                        error("Unexpected renewal")
                    },
                    this,
                    Clock.fixed(now, ZoneOffset.UTC)
                )
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val body = Buffer().also {
                    checkNotNull(chain.request().body).writeTo(it)
                }.readUtf8()
                requests.add(body)
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(503).message("Unavailable")
                    .body(
                        """{"code":"delivery_status_unavailable","status":503,
                            "detail":"Unavailable","requestId":"request-64",
                            "title":"Unavailable","type":"/problems/delivery_status_unavailable"}
                        """.toResponseBody(
                            "application/json".toMediaType()
                        )
                    )
                    .build()
            }.build()
            try {
                val forwarding = SmsForwarding(
                    store,
                    renewal,
                    com.buddylabs.pinglide.data.service.MessageDeliveryService(
                        "https://delivery.test",
                        client
                    ),
                    ::encryptMessage,
                    { true }
                )
                forwarding.forward(
                    " Code 482913 ",
                    1_794_492_009_123L,
                    checkNotNull(forwarding.intakeSession())
                )

                assertEquals(2, requests.size)
                assertEquals(requests[0], requests[1])
                val request = Json.parseToJsonElement(requests[0]).jsonObject
                assertFalse(request.containsKey("receivedAt"))
                val items = request.getValue("items").jsonArray
                assertEquals(2, items.size)
                for ((index, item) in items.withIndex()) {
                    val envelope = item.jsonObject
                    val payload = decryptDelivery(
                        DeliveryCiphertext(
                            envelope.getValue("nonce").jsonPrimitive.content,
                            envelope.getValue("ciphertext").jsonPrimitive.content
                        ),
                        checkNotNull(store.items[index].key)
                    )
                    assertEquals(" Code 482913 ", payload.getValue("smsText").jsonPrimitive.content)
                    assertFalse(payload.containsKey("otp"))
                    assertEquals(
                        "2026-11-12T14:00:09.123Z",
                        payload.getValue("receivedAt").jsonPrimitive.content
                    )
                }
                assertNotEquals(items[0].jsonObject["nonce"], items[1].jsonObject["nonce"])
                assertEquals(listOf(3L, 3L), store.items.map { it.encryptions })
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun missingOrInvalidSmsTimeStillDeliversTheOriginalText() = runBlocking {
        val store = MessageStore(messageIdentity(now))
        val renewal =
            CredentialRenewal(
                store,
                RenewalService { _, _ ->
                    error("Unexpected renewal")
                },
                this,
                Clock.fixed(now, ZoneOffset.UTC)
            )
        val delivered = mutableListOf<JsonObject>()
        val forwarding = SmsForwarding(
            store,
            renewal,
            recordingDelivery(store, delivered),
            ::encryptMessage,
            { true }
        )
        for (timestamp in listOf(null, 0L, -1L, Long.MAX_VALUE)) {
            forwarding.forward(
                "Original non-OTP message",
                timestamp,
                checkNotNull(forwarding.intakeSession())
            )
        }

        assertEquals(8, delivered.size)
        for (payload in delivered) {
            assertEquals(
                "Original non-OTP message",
                payload.getValue("smsText").jsonPrimitive.content
            )
            assertFalse(payload.containsKey("otp"))
            assertFalse(payload.containsKey("receivedAt"))
        }
    }

    @Test
    fun explicitTestUsesV2ForOnlyTheDisabledTargetAndPreservesItsPairingOnFailure() = runBlocking {
        val store = MessageStore(messageIdentity(now))
        store.items = store.items.map { it.copy(enabled = it.pairingId != "pairing-1") }
        val original = store.items
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            this,
            Clock.fixed(now, ZoneOffset.UTC)
        )
        val requests = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/v2/messages", request.url.encodedPath)
            assertEquals("Bearer upload-initial", request.header("Authorization"))
            val upload = Json.parseToJsonElement(
                Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8()
            ).jsonObject
            requests.add(upload)
            val messageId = upload.getValue("messageId").jsonPrimitive.content
            val body = """{"messageId":"$messageId","requestId":"request","results":[
                {"index":0,"receiverId":"receiver-1","status":"send_failed",
                 "error":{"code":"send_failed","detail":"Connection failed"}}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(207).message("Multi-Status")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val sender = PairingTestMessage(
            store,
            renewal,
            ::encryptTestMessage,
            MessageDeliveryService("https://delivery.test", client),
            Clock.fixed(now, ZoneOffset.UTC)
        )
        assertEquals(DeliveryResult.SendFailed, sender.send("pairing-1")?.feedbackResult)
        val item = requests.single().getValue("items").jsonArray.single().jsonObject
        assertEquals(
            setOf("pairingId", "receiverId", "cryptoVersion", "nonce", "ciphertext"),
            item.keys
        )
        assertEquals("pairing-1", item.getValue("pairingId").jsonPrimitive.content)
        assertEquals("receiver-1", item.getValue("receiverId").jsonPrimitive.content)
        val payload = decryptDelivery(
            DeliveryCiphertext(
                item.getValue("nonce").jsonPrimitive.content,
                item.getValue("ciphertext").jsonPrimitive.content
            ),
            checkNotNull(original[1].key)
        )
        assertEquals(
            Json.parseToJsonElement(
                """{"type":"verification_message","smsText":"【鹊信】这是一条测试短信，验证码 482913。请勿用于真实登录。","receivedAt":"2026-11-12T14:00:09.123Z"}"""
            ),
            payload
        )
        assertEquals(listOf(original[0], original[1].copy(encryptions = 3)), store.items)
    }

    @Test
    fun testCreationTimePrecedesCredentialWorkAndChangesOnTheNextDeliberateSend() = runBlocking {
        withTimeout(5_000) {
            val clock = MessageClock(now)
            val store = MessageStore(messageIdentity(now, expiry = now.minusSeconds(1)))
            val renewing = CompletableDeferred<Unit>()
            val renewed = CompletableDeferred<Unit>()
            val renewal = CredentialRenewal(
                store,
                RenewalService { _, operation ->
                    renewing.complete(Unit)
                    renewed.await()
                    RenewalReply(
                        operation.operationId,
                        operation.attempt.toLong(),
                        messageIdentity(now, "renewed")
                    )
                },
                this,
                clock
            )
            val delivered = mutableListOf<JsonObject>()
            val sender = PairingTestMessage(
                store,
                renewal,
                ::encryptTestMessage,
                recordingDelivery(store, delivered),
                clock
            )
            val first = async { sender.send("pairing-0") }
            renewing.await()
            clock.current = now.plusSeconds(120)
            renewed.complete(Unit)
            assertEquals(DeliveryResult.Received, first.await()?.result)
            assertEquals(DeliveryResult.Received, sender.send("pairing-0")?.result)

            assertEquals(
                listOf("2026-11-12T14:00:09.123Z", "2026-11-12T14:02:09.123Z"),
                delivered.map { it.getValue("receivedAt").jsonPrimitive.content }
            )
        }
    }

    @Test
    fun homeConfirmsRemovalWithTheManagementCredentialRenewedAfterUpload() = runTest {
        val clock = MessageClock(now)
        val store = MessageStore(messageIdentity(now, managementExpiry = now.plusSeconds(301)))
        val renewal = CredentialRenewal(
            store,
            RenewalService { _, operation ->
                RenewalReply(
                    operation.operationId,
                    operation.attempt.toLong(),
                    messageIdentity(now, "renewed")
                )
            },
            this,
            clock
        )
        var uploads = 0
        val message = PairingTestMessage(
            store,
            renewal,
            ::encryptTestMessage,
            DeliveryService { token, messageId, items, canSubmit ->
                assertTrue(canSubmit())
                assertEquals("upload-initial", token)
                assertEquals("pairing-0", items.single().pairingId)
                uploads++
                clock.current = now.plusSeconds(2)
                deliveryResults(messageId, items, DeliveryResult.InvalidPairing)
            },
            clock
        )
        val outcome = message.sendFromHome("pairing-0") { token ->
            assertEquals("management-renewed", token)
            emptyList()
        }

        assertEquals(
            TestMessageOutcome("Target 0", DeliveryResult.InvalidPairing, true),
            outcome
        )
        assertEquals(1, uploads)
    }

    @Test
    fun switchingAuthorityDuringInventoryDiscardsTheRejectedOutcome() = runTest {
        val store = MessageStore(messageIdentity(now))
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            this,
            MessageClock(now)
        )
        val message = PairingTestMessage(store, renewal, ::encryptTestMessage, rejectedDelivery())
        var inventoryReads = 0

        val outcome = message.sendFromHome("pairing-0") {
            inventoryReads++
            val generation = store.read().generation
            assertTrue(
                store.accept(
                    generation,
                    messageIdentity(now, senderId = "replacement"),
                    LoginAttempt()
                )
            )
            assertTrue(renewal.resumeSession(renewal.sessionGeneration))
            emptyList()
        }

        assertNull(outcome)
        assertEquals(1, inventoryReads)
    }

    @Test
    fun aPresentPairingRetainsTheAuthorizationError() = runTest {
        val store = MessageStore(messageIdentity(now))
        val clock = MessageClock(now)
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            this,
            clock
        )
        val message = PairingTestMessage(store, renewal, ::encryptTestMessage, rejectedDelivery())
        val outcome = message.sendFromHome("pairing-0") {
            listOf(
                RemotePairing(
                    "pairing-0",
                    "receiver-0",
                    "Target 0",
                    Presence.Online,
                    now.toString()
                )
            )
        }

        assertEquals(TestMessageOutcome("Target 0", DeliveryResult.InvalidPairing), outcome)
    }

    @Test
    fun removalCannotBeConfirmedByAnInventoryResponseFromASupersededGeneration() = runTest {
        val store = MessageStore(messageIdentity(now))
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            this,
            MessageClock(now)
        )
        val message = PairingTestMessage(store, renewal, ::encryptTestMessage, rejectedDelivery())

        val outcome = message.sendFromHome("pairing-0") {
            val authorized = store.read()
            assertTrue(
                store.updateRenewal(
                    authorized,
                    authorized.copy(
                        generation = authorized.generation + 1,
                        identity = messageIdentity(now, "new")
                    )
                )
            )
            emptyList()
        }

        assertEquals(TestMessageOutcome("Target 0", DeliveryResult.InvalidPairing), outcome)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stalledInventoryReturnsTheSpecificErrorAtTheLookupDeadline() = runTest {
        val store = MessageStore(messageIdentity(now))
        val clock = MessageClock(now)
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            this,
            clock
        )
        var uploads = 0
        val message = PairingTestMessage(
            store,
            renewal,
            ::encryptTestMessage,
            rejectedDelivery { uploads++ }
        )
        val feedback = async {
            message.sendFromHome("pairing-0") { awaitCancellation() }
        }

        advanceTimeBy(1_999L)
        assertFalse(feedback.isCompleted)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(feedback.isCompleted)
        assertEquals(
            TestMessageOutcome("Target 0", DeliveryResult.InvalidPairing),
            feedback.await()
        )
        assertEquals(1, uploads)
    }

    private fun rejectedDelivery(
        onUpload: () -> Unit = {
        }
    ) = DeliveryService { _, messageId, items, canSubmit ->
        assertTrue(canSubmit())
        assertEquals("pairing-0", items.single().pairingId)
        onUpload()
        deliveryResults(messageId, items, DeliveryResult.InvalidPairing)
    }

    private fun recordingDelivery(store: MessageStore, delivered: MutableList<JsonObject>) =
        DeliveryService { _, messageId, items, canSubmit ->
            assertTrue(canSubmit())
            delivered.addAll(items.map { decrypt(it, store) })
            deliveryResults(messageId, items, DeliveryResult.Received)
        }

    private fun decrypt(item: DeliveryItem, store: MessageStore): JsonObject {
        val key = checkNotNull(store.items.single { it.pairingId == item.pairingId }.key)
        return decryptDelivery(item.encrypted, key)
    }

    private fun deliveryResults(
        messageId: String,
        items: List<DeliveryItem>,
        result: DeliveryResult
    ) = DeliveryAttempt.Results(
        messageId,
        items.mapIndexed { index, item ->
            IndexedDeliveryResult(index.toLong(), item.receiverId, result)
        }
    )

    private class MessageClock(var current: Instant) : Clock() {
        override fun instant(): Instant = current

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = Clock.fixed(current, zone)
    }
}
