package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.forwarding.DeliveryCiphertext
import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.send
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueuedMessageDeliveryTest {
    @Test
    fun queuedInitialAndRecoveryUploadsAbortWhenSelectionChanges() = runBlocking {
        for (recovery in listOf(false, true)) {
            MockWebServer().use { server ->
                server.start()
                repeat(2) { server.enqueue(deliveryProblem(503, "delivery_status_unavailable")) }
                val selected = AtomicBoolean(true)
                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val dispatcher = Dispatcher().apply { maxRequests = 1 }
                val firstResponse = AtomicBoolean(true)
                lateinit var client: OkHttpClient
                fun blockQueue() {
                    client.newCall(Request.Builder().url(server.url("/block")).build())
                        .enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) = Unit
                            override fun onResponse(call: Call, response: Response) =
                                response.close()
                        })
                }
                client = OkHttpClient.Builder().dispatcher(dispatcher).addInterceptor { chain ->
                    if (chain.request().url.encodedPath == "/block") {
                        started.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                            .code(200).message("Blocked").body("".toResponseBody()).build()
                    } else {
                        chain.proceed(chain.request()).also {
                            if (recovery && firstResponse.getAndSet(false)) blockQueue()
                        }
                    }
                }.build()
                try {
                    if (!recovery) blockQueue()
                    val service = MessageDeliveryService(server.url("/").toString(), client)
                    val result = async {
                        service.send("upload", "message") {
                            if (selected.get()) listOf(item()) else emptyList()
                        }
                    }
                    withTimeout(8_000) {
                        started.await()
                        while (dispatcher.queuedCallsCount() == 0) delay(10)
                    }
                    selected.set(false)
                    release.countDown()
                    assertNull(withTimeout(8_000) { result.await() })
                    assertEquals(if (recovery) 1 else 0, server.requestCount)
                } finally {
                    release.countDown()
                    client.dispatcher.executorService.shutdown()
                    client.connectionPool.evictAll()
                }
            }
        }
    }

    @Test
    fun selectionChangedAfterApplicationDispatchCannotReachNetwork() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(deliveryProblem(503, "delivery_status_unavailable"))
            val selected = AtomicBoolean(true)
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                started.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
                chain.proceed(chain.request())
            }.build()
            try {
                val service = MessageDeliveryService(server.url("/").toString(), client)
                val result = async {
                    service.send("upload", "message") {
                        if (selected.get()) listOf(item()) else emptyList()
                    }
                }
                withTimeout(8_000) { started.await() }
                selected.set(false)
                release.countDown()
                assertNull(withTimeout(8_000) { result.await() })
                assertEquals(0, server.requestCount)
            } finally {
                release.countDown()
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    private fun item() =
        DeliveryItem("pairing", "receiver", DeliveryCiphertext("nonce", "ciphertext"))
}
