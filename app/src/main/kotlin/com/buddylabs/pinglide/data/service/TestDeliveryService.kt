package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.forwarding.DeliveryItem
import com.buddylabs.pinglide.domain.forwarding.TestMessageResult
import com.buddylabs.pinglide.domain.pairing.PairingFailure
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.generated.http.api.DeliveryApi
import com.buddylabs.pinglide.generated.http.infrastructure.ApiResponse
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.ServerError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.UploadItem
import com.buddylabs.pinglide.generated.http.model.UploadRequest
import com.buddylabs.pinglide.generated.http.model.UploadResponse
import com.buddylabs.pinglide.generated.http.model.UploadResult
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient

class TestDeliveryService(private val baseUrl: String, client: OkHttpClient) :
    com.buddylabs.pinglide.domain.forwarding.TestDeliveryService {
    private val client = client.newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build()

    override suspend fun send(
        token: String,
        messageId: String,
        selectItems: suspend () -> List<DeliveryItem>
    ): List<TestMessageResult>? {
        val received = AtomicBoolean(false)
        val observed = client.newBuilder().addNetworkInterceptor { chain ->
            chain.proceed(chain.request()).also { received.set(true) }
        }.build()
        val api = DeliveryApi(baseUrl, identityCalls(observed) { received.set(true) }).apply {
            accessTokenProvider =
                { token }
        }
        val request = UploadRequest(selectItems().map(::uploadItem), messageId)
        if (request.items.isEmpty()) return emptyList()
        val uncertain = List(request.items.size) { TestMessageResult.Uncertain }
        repeat(2) { attempt ->
            if (attempt > 0 && selectItems().map(::uploadItem) != request.items) return null
            received.set(false)
            val response = try {
                api.postMessagesWithHttpInfo(request)
            } catch (_: IOException) {
                if (attempt == 0 && !received.get()) return@repeat
                return uncertain
            } catch (_: SerializationException) {
                return uncertain
            }
            val code = responseCode(response)
            if (attempt == 0 && response.statusCode == 503 &&
                code == "delivery_status_unavailable"
            ) {
                return@repeat
            }
            return result(response, request, code, recovered = attempt > 0)
        }
        return uncertain
    }

    private fun uploadItem(item: DeliveryItem) = UploadItem(
        ciphertext = item.encrypted.ciphertext,
        cryptoVersion = 1,
        nonce = item.encrypted.nonce,
        pairingId = item.pairingId,
        receiverId = item.receiverId
    )

    private fun requestError(status: Int, code: String?): Boolean =
        status in setOf(400, 422) && code in setOf("invalid_request", "validation_failed")

    private fun responseCode(response: ApiResponse<UploadResponse?>): String? {
        val body = when (response) {
            is ClientError -> response.body
            is ServerError -> response.body
            else -> null
        }
        requireCurrentSenderAccess(response.statusCode, body)
        val code = serviceProblem(response.statusCode, body)?.code
        if (response.statusCode == 401 &&
            code in setOf("credential_missing", "credential_invalid", "credential_revoked")
        ) {
            throw PairingServiceException(PairingFailure.LoginRequired)
        }
        return code
    }

    private fun rejection(code: String?): TestMessageResult = when (code) {
        "receiver_not_authorized" -> TestMessageResult.InvalidPairing
        "invalid_delivery_item" -> TestMessageResult.InvalidPayload
        "unsupported_crypto_version" -> TestMessageResult.UnsupportedEncryption
        "duplicate_receiver" -> TestMessageResult.DuplicateTarget
        else -> TestMessageResult.Rejected
    }

    private fun result(
        response: ApiResponse<UploadResponse?>,
        request: UploadRequest,
        code: String?,
        recovered: Boolean
    ): List<TestMessageResult> {
        val uncertain = List(request.items.size) { TestMessageResult.Uncertain }
        if (requestError(response.statusCode, code)) {
            return if (recovered) {
                uncertain
            } else {
                List(request.items.size) {
                    TestMessageResult.RequestError
                }
            }
        }
        if (response !is Success || response.statusCode != 207) return uncertain
        val result = response.data ?: return uncertain
        if (result.messageId != request.messageId) return uncertain
        val indexed = result.results.groupBy { it.index }
        return request.items.mapIndexed { index, item ->
            val outcome = indexed[index.toLong()]?.singleOrNull()
            if (outcome != null && outcome.receiverId == item.receiverId) {
                status(outcome)
            } else {
                TestMessageResult.Uncertain
            }
        }
    }

    private fun status(item: UploadResult): TestMessageResult = when (item.status) {
        UploadResult.Status.received -> if (item.error ==
            null
        ) {
            TestMessageResult.Received
        } else {
            TestMessageResult.Uncertain
        }

        UploadResult.Status.offline -> TestMessageResult.Offline

        UploadResult.Status.rejected -> rejection(item.error?.code)

        UploadResult.Status.send_failed -> TestMessageResult.SendFailed

        UploadResult.Status.ack_timeout -> TestMessageResult.AckTimeout

        UploadResult.Status.interrupted -> TestMessageResult.Interrupted

        UploadResult.Status.unknown_default_open_api -> TestMessageResult.Uncertain
    }
}
