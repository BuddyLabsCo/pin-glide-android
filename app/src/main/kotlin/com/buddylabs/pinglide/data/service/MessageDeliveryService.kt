package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.forwarding.DeliveryAccessFailure
import com.buddylabs.pinglide.domain.forwarding.DeliveryAttempt
import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.IndexedDeliveryResult
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.generated.http.api.DeliveryApi
import com.buddylabs.pinglide.generated.http.infrastructure.ApiResponse
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.Serializer
import com.buddylabs.pinglide.generated.http.infrastructure.ServerError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.UploadItem
import com.buddylabs.pinglide.generated.http.model.UploadRequest
import com.buddylabs.pinglide.generated.http.model.UploadResult
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient

class MessageDeliveryService(private val baseUrl: String, client: OkHttpClient) : DeliveryService {
    private val client = client.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build()

    override suspend fun upload(
        token: String,
        messageId: String,
        items: List<DeliveryItem>,
        canSubmit: suspend () -> Boolean
    ): DeliveryAttempt {
        val received = AtomicBoolean(false)
        val aborted = AtomicBoolean(false)
        val readFailed = AtomicBoolean(false)
        val parent = currentCoroutineContext()[Job] ?: EmptyCoroutineContext
        val guard = Interceptor { chain ->
            val current = try {
                runBlocking(parent) { canSubmit() }
            } catch (_: IdentityStorageException) {
                readFailed.set(true)
                false
            } catch (_: CancellationException) {
                false
            }
            if (!current) {
                aborted.set(true)
                throw IOException("Delivery selection expired")
            }
            chain.proceed(chain.request())
        }
        val observed = client.newBuilder().apply {
            interceptors().add(0, guard)
            addNetworkInterceptor(guard)
            addNetworkInterceptor { chain ->
                chain.proceed(chain.request()).also { received.set(true) }
            }
        }.build()
        val calls = identityCalls(observed) { received.set(true) }
        val api = IndexedDeliveryApi(baseUrl, calls).apply {
            accessTokenProvider = { token }
        }
        val request = UploadRequest(items.map(::uploadItem), messageId)
        val response = try {
            api.upload(request)
        } catch (_: IOException) {
            return when {
                readFailed.get() -> DeliveryAttempt.SelectionUnavailable
                aborted.get() -> DeliveryAttempt.Aborted
                received.get() -> DeliveryAttempt.Uncertain
                else -> DeliveryAttempt.Recoverable
            }
        } catch (_: SerializationException) {
            return DeliveryAttempt.Uncertain
        }
        return mapResponse(response)
    }

    private fun uploadItem(item: DeliveryItem) = UploadItem(
        ciphertext = item.encrypted.ciphertext,
        cryptoVersion = 1,
        nonce = item.encrypted.nonce,
        pairingId = item.pairingId,
        receiverId = item.receiverId
    )

    private fun mapResponse(response: ApiResponse<JsonObject?>): DeliveryAttempt {
        val body = when (response) {
            is ClientError -> response.body
            is ServerError -> response.body
            else -> null
        }
        val status = response.statusCode
        val code = serviceProblem(status, body)?.code
        val access = accessFailure(status, code)
        if (access != null) return DeliveryAttempt.AccessRejected(access)
        requireCurrentSenderAccess(status, body)
        return when {
            status == 503 && code == "delivery_status_unavailable" -> DeliveryAttempt.Recoverable

            status in setOf(400, 422) && code in setOf("invalid_request", "validation_failed") ->
                DeliveryAttempt.RequestRejected

            response is Success && status == 207 -> decodeResults(response.data)

            else -> DeliveryAttempt.Uncertain
        }
    }

    private fun accessFailure(status: Int, code: String?): DeliveryAccessFailure? {
        if (status != 401) return null
        return when (code) {
            "credential_expired" -> DeliveryAccessFailure.Expired

            "credential_missing", "credential_invalid", "credential_revoked" ->
                DeliveryAccessFailure.LoginRequired

            else -> null
        }
    }

    private fun decodeResults(body: JsonObject?): DeliveryAttempt {
        val messageId = body?.stringField("messageId") ?: return DeliveryAttempt.Uncertain
        if (body.stringField("requestId") == null) return DeliveryAttempt.Uncertain
        val results = body["results"] as? JsonArray ?: return DeliveryAttempt.Uncertain
        val json = Serializer.kotlinxSerializationJson
        return DeliveryAttempt.Results(
            messageId,
            results.mapNotNull { entry ->
                val objectEntry = entry as? JsonObject ?: return@mapNotNull null
                val index = (objectEntry["index"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.longOrNull ?: return@mapNotNull null
                val decoded = try {
                    json.decodeFromJsonElement<UploadResult>(objectEntry)
                } catch (_: SerializationException) {
                    null
                }
                IndexedDeliveryResult(
                    index,
                    objectEntry.stringField("receiverId"),
                    decoded?.let(::status) ?: DeliveryResult.Uncertain
                )
            }
        )
    }

    private fun JsonObject.stringField(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun rejection(code: String?): DeliveryResult = when (code) {
        "receiver_not_authorized" -> DeliveryResult.InvalidPairing
        "invalid_delivery_item" -> DeliveryResult.InvalidPayload
        "unsupported_crypto_version" -> DeliveryResult.UnsupportedEncryption
        "duplicate_receiver" -> DeliveryResult.DuplicateTarget
        else -> DeliveryResult.Rejected
    }

    private fun status(item: UploadResult): DeliveryResult = when (item.status) {
        UploadResult.Status.received -> if (item.error == null) {
            DeliveryResult.Received
        } else {
            DeliveryResult.Uncertain
        }

        UploadResult.Status.offline -> DeliveryResult.Offline

        UploadResult.Status.rejected -> rejection(item.error?.code)

        UploadResult.Status.send_failed -> DeliveryResult.SendFailed

        UploadResult.Status.ack_timeout -> DeliveryResult.AckTimeout

        UploadResult.Status.interrupted -> DeliveryResult.Interrupted

        UploadResult.Status.unknown_default_open_api -> DeliveryResult.Uncertain
    }
}

private class IndexedDeliveryApi(baseUrl: String, client: Call.Factory) :
    DeliveryApi(baseUrl, client) {
    // Decode the envelope independently so a malformed result cannot discard other indexes.
    suspend fun upload(upload: UploadRequest): ApiResponse<JsonObject?> =
        withContext(Dispatchers.IO) {
            request<UploadRequest, JsonObject>(postMessagesRequestConfig(upload))
        }
}
