package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.TestCiphertext
import com.buddylabs.pinglide.domain.forwarding.TestMessageResult
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.PairingEntryException
import com.buddylabs.pinglide.generated.http.infrastructure.Serializer
import com.buddylabs.pinglide.generated.http.model.AccountProfile
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServiceContractWireTest {
    private val serviceJson = Serializer.kotlinxSerializationJson

    @Test
    fun v2PairingStateUsesVersionTwoAndPreservesSessionFields() {
        val frame =
            """{
                "version":2,
                "type":"pairing_state",
                "session":{
                    "sessionId":"session",
                    "receiverId":"receiver",
                    "senderId":"sender",
                    "pairingId":"pairing",
                    "mode":"add_sender",
                    "state":"awaiting_confirmation",
                    "expiresAt":"2030-01-01T00:05:00Z",
                    "senderConfirmed":false,
                    "receiverConfirmed":true
                }
            }"""
        val state = checkNotNull(decodeSessionEvent(frame, "session"))
        assertEquals("session", state.sessionId)
        assertEquals("add_sender", state.mode)
        assertEquals("awaiting_confirmation", state.state)
        assertEquals("pairing", state.pairingId)
        assertThrows(PairingEntryException::class.java) {
            decodeSessionEvent(frame.replace(":2,", ":1,"), "session")
        }
    }

    @Test
    fun v2MessageUploadMapsIndexedOutcomesAndUsesOnlyCiphertextRoutingFields() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(207)
                    .addHeader("Content-Type", "application/json")
                    .body(
                        """{"messageId":"message","requestId":"request","results":[
                          {"index":1,"status":"offline","receiverId":"two",
                           "error":{"code":"receiver_offline","detail":"Offline"}},
                          {"index":0,"status":"received","receiverId":"one"}]}"""
                    ).build()
            )
            val service = TestDeliveryService(server.url("/").toString(), OkHttpClient())
            val results = service.send("upload", "message") {
                listOf(
                    DeliveryItem(OwnPairing("p1", "one", ""), TestCiphertext("n1", "c1")),
                    DeliveryItem(OwnPairing("p2", "two", ""), TestCiphertext("n2", "c2"))
                )
            }
            assertEquals(listOf(TestMessageResult.Received, TestMessageResult.Offline), results)
            val request = server.takeRequest()
            assertEquals("/v2/messages", request.target)
            assertEquals("Bearer upload", request.headers["Authorization"])
            assertEquals(
                serviceJson.parseToJsonElement(
                    """{"messageId":"message","items":[
                       {"ciphertext":"c1","cryptoVersion":1,"nonce":"n1","pairingId":"p1",
                        "receiverId":"one"},
                       {"ciphertext":"c2","cryptoVersion":1,"nonce":"n2","pairingId":"p2",
                        "receiverId":"two"}]}"""
                ),
                serviceJson.parseToJsonElement(checkNotNull(request.body).utf8())
            )
        }
    }

    @Test
    fun accountProfilePrefersCasdoorUsernameThenDisplayName() {
        val profile = AccountProfile(
            email = null,
            emailVerified = null,
            name = "Display Name",
            picture = null,
            preferredUsername = "username",
            sub = "account"
        )
        assertEquals("username", profile.displayName())
        assertEquals("Display Name", profile.copy(preferredUsername = null).displayName())
        assertEquals("Display Name", profile.copy(preferredUsername = "  ").displayName())
        assertEquals(null, profile.copy(preferredUsername = " ", name = null).displayName())
        assertEquals(null, profile.copy(preferredUsername = null, name = " ").displayName())
    }
}
