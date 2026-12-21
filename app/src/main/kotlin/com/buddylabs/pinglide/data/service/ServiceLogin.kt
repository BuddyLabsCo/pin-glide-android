package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginFailure
import com.buddylabs.pinglide.domain.identity.LoginService
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.generated.http.api.IdentityApi
import com.buddylabs.pinglide.generated.http.infrastructure.ApiResponse
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.LoginCompleteRequest
import java.io.IOException
import java.net.URISyntaxException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import okhttp3.Call

class ServiceLogin(private val baseUrl: String, client: Call.Factory) : LoginService {
    private val api = IdentityApi(baseUrl, identityCalls(client))

    override suspend fun login(
        deviceName: String,
        senderId: String?,
        purpose: IdentityPurpose,
        authorize: suspend (IdentityChallenge) -> String
    ): SenderIdentity {
        if (baseUrl.isBlank()) throw LoginServiceException()
        val challenge = try {
            request { api.postAuthLoginInitWithHttpInfo() }.toIdentityChallenge(purpose, senderId)
        } catch (_: LoginServiceException) {
            throw LoginServiceException()
        }
        val idToken = authorize(challenge)
        currentCoroutineContext().ensureActive()
        if (idToken.isBlank() || idToken.length > 65_536) {
            throw LoginServiceException(LoginFailure.InvalidAuthentication)
        }
        return request {
            api.postAuthLoginCompleteWithHttpInfo(
                LoginCompleteRequest(challenge.contextId, deviceName, idToken, senderId)
            )
        }.toSenderIdentity()
    }

    private suspend fun <T : Any> request(action: suspend () -> ApiResponse<T?>): T {
        val response = try {
            action()
        } catch (_: IOException) {
            throw LoginServiceException()
        } catch (_: SerializationException) {
            throw LoginServiceException()
        } catch (_: URISyntaxException) {
            throw LoginServiceException()
        } catch (_: IllegalArgumentException) {
            throw LoginServiceException()
        }
        if (response is Success && response.statusCode == 200) {
            return response.data ?: throw LoginServiceException()
        }
        val code = (response as? ClientError)?.let {
            serviceProblem(it.statusCode, it.body)?.code
        }
        throw LoginServiceException(rejection(response.statusCode, code))
    }

    private fun rejection(status: Int, code: String?): LoginFailure = when {
        status == 401 && code == "credential_invalid" -> LoginFailure.InvalidAuthentication
        status == 404 && code == "resource_not_found" -> LoginFailure.SenderUnavailable
        status == 409 && code == "device_registration_revoked" -> LoginFailure.RegistrationRevoked
        else -> LoginFailure.Unavailable
    }
}
