package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.AccountAccessRejectedException
import com.buddylabs.pinglide.domain.identity.AccountPresentation
import com.buddylabs.pinglide.domain.identity.AccountService
import com.buddylabs.pinglide.domain.identity.AuthorizationCheckException
import com.buddylabs.pinglide.domain.identity.CurrentSenderAuthorizationCheck
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.generated.http.api.IdentityApi
import com.buddylabs.pinglide.generated.http.infrastructure.ClientError
import com.buddylabs.pinglide.generated.http.infrastructure.Success
import com.buddylabs.pinglide.generated.http.model.AccountProfile
import com.buddylabs.pinglide.generated.http.model.LogoutRequest
import java.io.IOException
import kotlinx.serialization.SerializationException
import okhttp3.Call

class ServiceAccount(
    private val baseUrl: String,
    private val client: Call.Factory,
    private val pictureClient: Call.Factory = accountPictureClient
) : AccountService,
    CurrentSenderAuthorizationCheck {
    override suspend fun check(identity: SenderIdentity) {
        readProfile(identity)
    }

    override suspend fun profile(identity: SenderIdentity): AccountPresentation {
        val profile = readProfile(identity)
        return AccountPresentation(
            profile.displayName(),
            readAccountPicture(profile.picture, pictureClient)
        )
    }

    private suspend fun readProfile(identity: SenderIdentity): AccountProfile {
        if (baseUrl.isBlank()) throw AuthorizationCheckException()
        val api = IdentityApi(baseUrl, identityCalls(client)).apply {
            accessTokenProvider = { identity.management.token }
        }
        val response = try {
            api.getSelfAccountWithHttpInfo()
        } catch (_: IOException) {
            throw AuthorizationCheckException()
        } catch (_: SerializationException) {
            throw AuthorizationCheckException()
        }
        if (response is ClientError) {
            if (response.statusCode == 401 &&
                serviceProblem(401, response.body)?.code == "credential_invalid"
            ) {
                throw AccountAccessRejectedException()
            }
            requireManagementAccess(response.statusCode, response.body)
        }
        // The authenticated subject is an OIDC UUID, distinct from the internal Account ID.
        if (response !is Success || response.statusCode != 200 ||
            response.data?.sub.isNullOrBlank()
        ) {
            throw AuthorizationCheckException()
        }
        return checkNotNull(response.data)
    }

    override suspend fun logout(credential: RefreshCredential) = logout(
        LogoutRequest(mode = LogoutRequest.Mode.logout, refreshToken = credential.token)
    )

    override suspend fun switchAccount(credential: ManagementCredential) = logout(
        LogoutRequest(mode = LogoutRequest.Mode.switch_account),
        credential
    )

    private suspend fun logout(request: LogoutRequest, management: ManagementCredential? = null) {
        if (baseUrl.isBlank()) throw AuthorizationCheckException()
        val response = try {
            IdentityApi(baseUrl, identityCalls(client)).apply {
                accessTokenProvider = { management?.token }
            }.postAuthLogoutWithHttpInfo(request)
        } catch (_: IOException) {
            throw AuthorizationCheckException()
        } catch (_: SerializationException) {
            throw AuthorizationCheckException()
        }
        if (response is ClientError) requireCurrentSenderAccess(response.statusCode, response.body)
        if (response !is Success || response.statusCode != 204) throw AuthorizationCheckException()
    }
}
