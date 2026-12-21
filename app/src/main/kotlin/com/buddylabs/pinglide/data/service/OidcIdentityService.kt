package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AuthCompletion
import com.buddylabs.pinglide.domain.identity.AuthorizationPurpose
import com.buddylabs.pinglide.domain.identity.LoginService
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.OidcChallengeProvider
import com.buddylabs.pinglide.domain.identity.OidcServiceChallenge
import com.buddylabs.pinglide.domain.identity.OwnerAuthorizationRequest
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRevocationService
import com.buddylabs.pinglide.domain.identity.UploadCredential
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

private val oidcJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}
private val jsonMediaType = "application/json".toMediaType()

private const val LOGIN_INIT_PATH = "/v2/auth/login/init"
private const val OWNER_INIT_PATH = "/v2/auth/owner/init"
private const val LOGIN_COMPLETE_PATH = "/v2/auth/login/complete"

class ServiceOidcChallengeProvider(private val baseUrl: String, private val client: Call.Factory) :
    OidcChallengeProvider {
    override suspend fun challenge(request: OwnerAuthorizationRequest): OidcServiceChallenge = try {
        if (baseUrl.isBlank()) throw LoginServiceException()
        val ownerProof = request.purpose == AuthorizationPurpose.OwnerProof
        val path = if (ownerProof) OWNER_INIT_PATH else LOGIN_INIT_PATH
        val payload = if (ownerProof) {
            val token = request.managementToken ?: throw LoginServiceException()
            oidcJson.encodeToString(
                OwnerInitRequest("revoke", request.contextBinding, request.senderBinding)
            ) to token
        } else {
            oidcJson.encodeToString(
                LoginInitRequest(
                    purpose = request.purpose.name.replaceFirstChar { it.lowercase() },
                    contextBinding = request.contextBinding,
                    senderId = request.senderBinding
                )
            ) to null
        }
        val builder = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .post(payload.first.toRequestBody(jsonMediaType))
        payload.second?.let { builder.header("Authorization", "Bearer $it") }
        val response = execute(client, builder.build())
        response.use {
            val source = it.body.string()
            if (!it.isSuccessful) throw LoginServiceException()
            val challenge = oidcJson.decodeFromString<LoginInitResponse>(source)
            OidcServiceChallenge(
                issuer = challenge.issuer,
                clientId = challenge.clientId,
                discoveryUrl = challenge.discoveryUrl,
                contextId = challenge.contextId,
                nonce = challenge.nonce,
                redirectUri = challenge.redirectUri,
                scopes = challenge.scopes.toSet(),
                expiresAt = Instant.parse(challenge.expiresAt)
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw LoginServiceException()
    }
}

class ServiceOidcLoginService(private val baseUrl: String, private val client: Call.Factory) :
    LoginService {
    override suspend fun login(
        code: String,
        deviceName: String,
        senderId: String?
    ): SenderIdentity = throw LoginServiceException()

    override suspend fun login(
        contextId: String?,
        signedIdToken: String,
        deviceName: String,
        senderId: String?
    ): SenderIdentity = try {
        val context = contextId ?: throw LoginServiceException()
        val idToken = signedIdToken
        val response = execute(
            client,
            Request.Builder()
                .url(baseUrl.trimEnd('/') + LOGIN_COMPLETE_PATH)
                .post(
                    oidcJson.encodeToString(
                        LoginCompleteRequest(context, idToken, deviceName, senderId)
                    ).toRequestBody(jsonMediaType)
                )
                .build()
        )
        response.use {
            val source = it.body.string()
            if (!it.isSuccessful) {
                throw LoginServiceException(
                    registrationRevoked = it.code == 409 &&
                        serviceProblem(it.code, source)?.code == "device_registration_revoked"
                )
            }
            val bundle = oidcJson.decodeFromString<
                com.buddylabs.pinglide.generated.http.model.CredentialBundle
                >(source)
            return bundle.toIdentity()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: LoginServiceException) {
        throw failure
    } catch (_: Exception) {
        throw LoginServiceException()
    }
}

class ServiceOidcSenderRevocation(private val baseUrl: String, private val client: Call.Factory) :
    SenderRevocationService {
    override suspend fun revoke(
        identity: SenderIdentity,
        senderId: String,
        code: String
    ): RevocationReply = RevocationReply.Unconfirmed

    override suspend fun revoke(
        identity: SenderIdentity,
        senderId: String,
        contextId: String?,
        signedIdToken: String
    ): RevocationReply = try {
        val idToken = signedIdToken
        val response = execute(
            client,
            Request.Builder()
                .url(baseUrl.trimEnd('/') + "/v2/devices/$senderId/revoke")
                .header("Authorization", "Bearer ${identity.management.token}")
                .post(
                    oidcJson.encodeToString(
                        OwnerProofRequest(contextId, idToken)
                    ).toRequestBody(jsonMediaType)
                )
                .build()
        )
        response.use {
            val source = it.body.string()
            if (it.code == 204) return RevocationReply.Revoked
            val problem = serviceProblem(it.code, source)?.code
            return mapRevocationReply(it.code, problem, senderId == identity.senderId)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        RevocationReply.Unconfirmed
    }
}

private fun mapRevocationReply(status: Int, problem: String?, isSelf: Boolean): RevocationReply =
    when {
        isSelf && status == 409 && problem == "device_registration_revoked" ->
            RevocationReply.CurrentSenderRevoked

        status == 403 && problem == "fresh_identity_required" -> RevocationReply.WrongAccount

        (status == 401 && problem == "oidc_authorization_invalid") ||
            (status == 502 && problem == "identity_provider_error") ->
            RevocationReply.ProofFailed

        else -> RevocationReply.Unconfirmed
    }

@Serializable
private data class LoginInitRequest(
    val purpose: String,
    val contextBinding: String,
    val senderId: String?
)

@Serializable
private data class OwnerInitRequest(
    val operation: String,
    val contextBinding: String,
    val senderId: String?
)

@Serializable
private data class LoginInitResponse(
    val issuer: String,
    val clientId: String,
    val discoveryUrl: String,
    val contextId: String,
    val nonce: String,
    val redirectUri: String,
    val scopes: List<String> = listOf("openid"),
    val expiresAt: String
)

@Serializable
private data class LoginCompleteRequest(
    val contextId: String,
    @SerialName("idToken") val idToken: String,
    val deviceName: String,
    val senderId: String?
)

@Serializable
private data class OwnerProofRequest(
    val contextId: String?,
    @SerialName("idToken") val idToken: String
)

private fun com.buddylabs.pinglide.generated.http.model.CredentialBundle.toIdentity() =
    SenderIdentity(
        accountId = accountId,
        senderId = senderId,
        management = ManagementCredential(userSession.token, userSession.expiresAt),
        upload = UploadCredential(uploader.token, uploader.expiresAt),
        refresh = RefreshCredential(refresh.token, refresh.expiresAt)
    )

private suspend fun execute(client: Call.Factory, request: Request): Response =
    suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response)
            }
        })
    }
