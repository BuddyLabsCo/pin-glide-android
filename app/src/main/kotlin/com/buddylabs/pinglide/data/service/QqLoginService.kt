package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.LoginService
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import okhttp3.Call

class QqLoginService(baseUrl: String, client: Call.Factory) : LoginService {
    override suspend fun login(code: String, deviceName: String, senderId: String?) =
        throw LoginServiceException()
}
