package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.platform.crypto.encryptMessage
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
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
            val store = MessageStore(messageIdentity(now))
            val renewal = CredentialRenewal(
                store,
                { _, _ -> error("Unexpected renewal") },
                this,
                Clock.fixed(now, ZoneOffset.UTC)
            )
            var reads = 0
            store.beforePairingRead = {
                if (++reads == 2) {
                    val current = store.read()
                    assertTrue(
                        store.updateRenewal(
                            current,
                            current.copy(
                                generation =
                                    current.generation + 1
                            )
                        )
                    )
                }
            }
            var submissions = 0
            val delivery = TestDeliveryService { _, _, select ->
                select().map {
                    submissions++
                    TestMessageResult.Received
                }
            }
            if (explicitTest) {
                val sender = PairingTestMessage(store, renewal, ::encryptTestMessage, delivery)
                assertNull(sender.send("pairing-0"))
            } else {
                SmsForwarding(
                    store,
                    renewal,
                    delivery,
                    ::encryptMessage,
                    {
                        true
                    },
                    OtpExtraction { _, _ -> null }
                ).forward("Original message", now.toEpochMilli())
            }
            assertEquals(0, submissions)
            assertEquals(listOf(2L, 2L), store.items.map { it.encryptions })
        }
    }

    @Test
    fun bothDeliveryPathsRecheckPairingKeysBeforeRecovery() = runTest {
        for (explicitTest in listOf(false, true)) {
            val store = MessageStore(messageIdentity(now))
            val renewal = CredentialRenewal(
                store,
                { _, _ -> error("Unexpected renewal") },
                this,
                Clock.fixed(now, ZoneOffset.UTC)
            )
            val delivery = TestDeliveryService { _, _, select ->
                val initial = select()
                assertEquals(
                    if (explicitTest) listOf("pairing-0") else listOf("pairing-0", "pairing-1"),
                    initial.map { it.pairingId }
                )
                store.items = store.items.map { target ->
                    if (target.pairingId == "pairing-0") {
                        target.copy(key = ByteArray(32) { 99 })
                    } else {
                        target
                    }
                }
                assertEquals(
                    if (explicitTest) emptyList<String>() else listOf("pairing-1"),
                    select().map { it.pairingId }
                )
                // Even a late valid receipt must not produce feedback for the replaced Pairing.
                initial.map { TestMessageResult.Received }
            }
            if (explicitTest) {
                val sender = PairingTestMessage(store, renewal, ::encryptTestMessage, delivery)
                assertNull(sender.send("pairing-0"))
            } else {
                SmsForwarding(
                    store,
                    renewal,
                    delivery,
                    ::encryptMessage,
                    {
                        true
                    },
                    OtpExtraction { _, _ -> null }
                ).forward("Original message", now.toEpochMilli())
            }
        }
    }
}
