package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.data.service.MessageDeliveryService
import com.buddylabs.pinglide.data.service.deliveryProblem
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.RenewalService
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeliveryRecoveryReadTest {
    private val now = Instant.parse("2026-11-12T14:00:09.123Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun recoveryReadFailuresKeepUnconfirmedFeedbackWithoutReplay() = runBlocking {
        // Recovery selection, application dispatch and network dispatch each revalidate the batch.
        for (failedRead in 1..3) {
            MockWebServer().use { server ->
                server.start()
                repeat(2) { server.enqueue(deliveryProblem(503, "delivery_status_unavailable")) }
                val store = MessageStore(messageIdentity(now))
                val renewal = CredentialRenewal(
                    store,
                    { _, _ -> error("Unexpected renewal") },
                    this,
                    clock
                )
                val armed = AtomicBoolean(false)
                val failed = AtomicBoolean(false)
                val reads = AtomicInteger()
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    chain.proceed(chain.request()).also {
                        if (armed.compareAndSet(false, true)) {
                            store.beforePairingRead = {
                                if (reads.incrementAndGet() == failedRead) {
                                    failed.set(true)
                                    throw IdentityStorageException()
                                }
                            }
                        }
                    }
                }.build()
                val sender = PairingTestMessage(
                    store,
                    renewal,
                    ::encryptTestMessage,
                    MessageDeliveryService(server.url("/").toString(), client),
                    clock
                )
                val result = checkNotNull(sender.send("pairing-0"))
                assertTrue(failed.get())
                assertEquals(DeliveryResult.Uncertain, result.feedbackResult)
                assertTrue(result.priorUncertainty)
                assertEquals(1, server.requestCount)
                assertNull(sender.loginLossNotice.value)
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun initialExpiredUploadRefreshesAccessAndReportsRejectedUploadWithoutReplay() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(deliveryProblem(401, "credential_expired"))
            val store = MessageStore(messageIdentity(now))
            var renewals = 0
            val renewal = CredentialRenewal(
                store,
                RenewalService { _, operation ->
                    renewals++
                    RenewalReply(
                        operation.operationId,
                        operation.attempt.toLong(),
                        messageIdentity(now, "renewed")
                    )
                },
                this,
                clock
            )
            val sender = PairingTestMessage(
                store,
                renewal,
                ::encryptTestMessage,
                MessageDeliveryService(server.url("/").toString(), OkHttpClient()),
                clock
            )
            val outcome = checkNotNull(sender.send("pairing-0"))
            assertEquals(DeliveryResult.AccessRefreshed, outcome.feedbackResult)
            assertFalse(outcome.priorUncertainty)
            assertEquals(AuthorizationState.Ready, renewal.state.value)
            assertEquals("upload-renewed", store.read().identity?.upload?.token)
            assertEquals(1, renewals)
            assertEquals(1, server.requestCount)
            assertNull(sender.loginLossNotice.value)
        }
    }
}
