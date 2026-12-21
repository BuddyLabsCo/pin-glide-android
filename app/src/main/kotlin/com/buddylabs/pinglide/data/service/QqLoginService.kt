package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.LoginService
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.generated.http.api.IdentityApi
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.LoginCompleteRequest
import java.io.IOException
import kotlinx.serialization.SerializationException
import okhttp3.Call

class QqLoginService(baseUrl: String, client: Call.Factory) : LoginService {
    private val api = IdentityApi(baseUrl, identityCalls(client))

    override suspend fun login(
        deviceName: String,
        senderId: String?,
        authorize: suspend (com.buddylabs.pinglide.domain.identity.IdentityChallenge) -> String
    ) = try {
        val challenge = when (val response = api.postAuthLoginInitWithHttpInfo()) {
            is Success -> response.data ?: throw LoginServiceException()

            is ClientError -> throw LoginServiceException(
                registrationRevoked = response.statusCode == 409 &&
                    serviceProblem(response.statusCode, response.body)?.code ==
                    "device_registration_revoked"
            )

            else -> throw LoginServiceException()
        }
        val serviceChallenge = challenge.toServiceLoginChallenge()
        val idToken = authorize(serviceChallenge.toIdentityChallenge())
        when (
            val response = api.postAuthLoginCompleteWithHttpInfo(
                LoginCompleteRequest(challenge.contextId, deviceName, idToken, senderId)
            )
        ) {
            is Success -> response.data?.toSenderIdentity() ?: throw LoginServiceException()

            is ClientError -> throw LoginServiceException(
                registrationRevoked = response.statusCode == 409 &&
                    serviceProblem(response.statusCode, response.body)?.code ==
                    "device_registration_revoked"
            )

            else -> throw LoginServiceException()
        }
    } catch (_: IOException) {
        throw LoginServiceException()
    } catch (_: SerializationException) {
        throw LoginServiceException()
    }
}
