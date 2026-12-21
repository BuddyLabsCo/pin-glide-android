package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.OwnerProof
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRevocationService
import com.buddylabs.pinglide.generated.http.api.IdentityApi
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.ServerError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.DeviceRevocationRequest
import com.buddylabs.pinglide.generated.http.model.OwnerInitRequest
import okhttp3.Call

class ServiceSenderRevocation(private val baseUrl: String, private val client: Call.Factory) :
    SenderRevocationService {
    suspend fun challenge(
        identity: SenderIdentity,
        senderId: String
    ): com.buddylabs.pinglide.domain.identity.IdentityChallenge {
        check(baseUrl.isNotBlank())
        val api = IdentityApi(baseUrl, identityCalls(client)).apply {
            accessTokenProvider = { identity.management.token }
        }
        return ownerChallenge(
            api,
            senderId
        ).toServiceLoginChallenge().toIdentityChallenge(fresh = true)
    }

    override suspend fun revoke(
        identity: SenderIdentity,
        senderId: String,
        proof: OwnerProof
    ): RevocationReply {
        check(baseUrl.isNotBlank())
        val api = IdentityApi(baseUrl, identityCalls(client)).apply {
            accessTokenProvider = { identity.management.token }
        }
        val contextId = proof.contextId.takeIf { it.isNotBlank() } ?: ownerContext(api, senderId)
        val response = api.postDeviceRevokeWithHttpInfo(
            senderId,
            DeviceRevocationRequest(contextId, proof.idToken)
        )
        if (response is Success && response.statusCode == 204) return RevocationReply.Revoked
        val body = when (response) {
            is ClientError -> response.body
            is ServerError -> response.body
            else -> null
        }
        return rejection(
            response.statusCode,
            serviceProblem(response.statusCode, body)?.code,
            senderId == identity.senderId
        )
    }

    private suspend fun ownerContext(api: IdentityApi, senderId: String): String =
        ownerChallenge(api, senderId).contextId

    private suspend fun ownerChallenge(
        api: IdentityApi,
        senderId: String
    ): com.buddylabs.pinglide.generated.http.model.LoginChallenge {
        val response = api.postAuthOwnerInitWithHttpInfo(
            OwnerInitRequest(senderId, OwnerInitRequest.Operation.revoke_device)
        )
        if (response is ClientError) {
            throw IllegalStateException("Owner authentication could not start")
        }
        return (response as? Success)?.data
            ?: throw IllegalStateException("Owner authentication could not start")
    }

    private fun rejection(status: Int, code: String?, isSelf: Boolean): RevocationReply = when {
        isSelf && status == 409 && code == "device_registration_revoked" ->
            RevocationReply.CurrentSenderRevoked

        status == 404 && code == "resource_not_found" -> RevocationReply.WrongAccount

        status == 401 && code == "credential_invalid" -> RevocationReply.ProofFailed

        else -> RevocationReply.Unconfirmed
    }
}
