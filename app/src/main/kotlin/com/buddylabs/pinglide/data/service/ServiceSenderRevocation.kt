package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AuthorizationCheckException
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.OwnerChallengeProvider
import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRevocationService
import com.buddylabs.pinglide.generated.http.api.IdentityApi
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.DeviceRevocationRequest
import com.buddylabs.pinglide.generated.http.model.OwnerInitRequest
import java.io.IOException
import java.net.URISyntaxException
import kotlinx.serialization.SerializationException
import okhttp3.Call

class ServiceSenderRevocation(private val baseUrl: String, private val client: Call.Factory) :
    SenderRevocationService,
    OwnerChallengeProvider {
    override suspend fun challenge(identity: SenderIdentity, senderId: String): IdentityChallenge =
        requestOwnerChallenge(
            baseUrl,
            client,
            identity,
            OwnerInitRequest(senderId, OwnerInitRequest.Operation.revoke_device),
            senderId
        )

    override suspend fun revoke(
        identity: SenderIdentity,
        senderId: String,
        proof: OwnerProof
    ): RevocationReply {
        if (proof.contextId.isBlank() || proof.contextId.length > 128 ||
            proof.idToken.isBlank() || proof.idToken.length > 65_536
        ) {
            return RevocationReply.ProofFailed
        }
        if (baseUrl.isBlank()) return RevocationReply.Unconfirmed
        val response = try {
            api(identity).postDeviceRevokeWithHttpInfo(
                senderId,
                DeviceRevocationRequest(proof.contextId, proof.idToken)
            )
        } catch (_: IOException) {
            return RevocationReply.Unconfirmed
        } catch (_: SerializationException) {
            return RevocationReply.Unconfirmed
        }
        if (response is Success && response.statusCode == 204) return RevocationReply.Revoked
        val code = (response as? ClientError)?.let {
            serviceProblem(it.statusCode, it.body)?.code
        }
        return rejection(response.statusCode, code, senderId == identity.senderId)
    }

    private fun rejection(status: Int, code: String?, isSelf: Boolean): RevocationReply = when {
        isSelf && status == 409 && code == "device_registration_revoked" ->
            RevocationReply.CurrentSenderRevoked

        status == 401 && code == "credential_invalid" -> RevocationReply.ProofFailed

        // A missing target and one owned by another Account have the same response.
        else -> RevocationReply.Unconfirmed
    }

    private fun api(identity: SenderIdentity) = IdentityApi(baseUrl, identityCalls(client)).apply {
        accessTokenProvider = { identity.management.token }
    }
}

internal suspend fun requestOwnerChallenge(
    baseUrl: String,
    client: Call.Factory,
    identity: SenderIdentity,
    request: OwnerInitRequest,
    senderId: String,
    recovery: RecoveryBinding? = null
): IdentityChallenge {
    if (baseUrl.isBlank()) throw AuthorizationCheckException()
    val response = try {
        IdentityApi(baseUrl, identityCalls(client)).apply {
            accessTokenProvider = { identity.management.token }
        }.postAuthOwnerInitWithHttpInfo(request)
    } catch (_: IOException) {
        throw AuthorizationCheckException()
    } catch (_: SerializationException) {
        throw AuthorizationCheckException()
    } catch (_: URISyntaxException) {
        throw AuthorizationCheckException()
    } catch (_: IllegalArgumentException) {
        throw AuthorizationCheckException()
    }
    if (response is ClientError) requireManagementAccess(response.statusCode, response.body)
    if (response !is Success || response.statusCode != 200) throw AuthorizationCheckException()
    return try {
        response.data?.toIdentityChallenge(IdentityPurpose.OwnerAuthentication, senderId, recovery)
            ?: throw AuthorizationCheckException()
    } catch (_: LoginServiceException) {
        throw AuthorizationCheckException()
    }
}
