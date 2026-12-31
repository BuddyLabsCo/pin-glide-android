package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.CurrentSenderRevokedException
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RenewalFailure
import com.buddylabs.pinglide.domain.identity.RenewalOperation
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.RenewalService
import com.buddylabs.pinglide.domain.identity.RenewalServiceException
import com.buddylabs.pinglide.generated.http.api.IdentityApi
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.ServerError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.Problem
import com.buddylabs.pinglide.generated.http.model.RefreshRequest
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient

private val problemJson = Json { ignoreUnknownKeys = true }

class CredentialRenewalService(private val baseUrl: String, client: OkHttpClient) : RenewalService {
    private val client = client.newBuilder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build()

    override suspend fun renew(
        credential: RefreshCredential,
        operation: RenewalOperation
    ): RenewalReply {
        val transmitted = AtomicBoolean(false)
        val listener = object : EventListener() {
            override fun requestHeadersStart(call: Call) {
                transmitted.set(true)
            }

            override fun requestBodyStart(call: Call) {
                transmitted.set(true)
            }
        }
        val observed = client.newBuilder().eventListener(listener).build()
        val api = IdentityApi(baseUrl, identityCalls(observed))
        val response = try {
            api.postAuthRefreshWithHttpInfo(
                RefreshRequest(operation.attempt.toLong(), operation.operationId, credential.token)
            )
        } catch (failure: Exception) {
            when (failure) {
                is IOException -> {
                    currentCoroutineContext().ensureActive()
                    val outcome = if (transmitted.get()) {
                        RenewalFailure.Uncertain
                    } else {
                        RenewalFailure.NotSent
                    }
                    throw RenewalServiceException(outcome)
                }

                is SerializationException ->
                    throw RenewalServiceException(RenewalFailure.Uncertain)

                else -> throw failure
            }
        }
        val bundle = when {
            response is Success && response.statusCode == 200 -> response.data

            response is ServerError -> throw RenewalServiceException(RenewalFailure.Uncertain)

            response is ClientError -> throw RenewalServiceException(
                renewalFailure(response.statusCode, response.body)
            )

            else -> throw RenewalServiceException(RenewalFailure.Uncertain)
        } ?: throw RenewalServiceException(RenewalFailure.Uncertain)
        return bundle.toRenewalReply()
    }
}

internal fun requireCurrentSenderAccess(status: Int, body: Any?) {
    val code = serviceProblem(status, body)?.code
    if (status == 409 && code == "device_registration_revoked") {
        throw CurrentSenderRevokedException()
    }
    if (status == 401 && code == "credential_expired") {
        throw AccessExpiredException()
    }
}

internal fun requireManagementAccess(status: Int, body: Any?) {
    requireCurrentSenderAccess(status, body)
    if (status == 401 && serviceProblem(status, body)?.code == "credential_invalid") {
        throw AccessExpiredException()
    }
}

private fun renewalFailure(status: Int, body: Any?): RenewalFailure {
    val code = serviceProblem(status, body)?.code
    return when {
        status == 401 && code == "credential_invalid" -> RenewalFailure.CredentialInvalid

        status == 401 && code == "credential_expired" -> RenewalFailure.CredentialExpired

        status == 401 && code == "credential_revoked" -> RenewalFailure.CredentialRevoked

        status == 401 && code == "refresh_reuse_detected" -> RenewalFailure.RefreshReuseDetected

        status == 409 && code == "device_registration_revoked" -> RenewalFailure.Revoked

        status == 409 && code in setOf("operation_superseded", "operation_mismatch") ->
            RenewalFailure.RecoveryRequired

        else -> RenewalFailure.Uncertain
    }
}

internal fun serviceProblem(status: Int, body: Any?): Problem? = try {
    (body as? String)?.let { problemJson.decodeFromString<Problem>(it) }?.takeIf {
        it.status ==
            status.toLong()
    }
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
