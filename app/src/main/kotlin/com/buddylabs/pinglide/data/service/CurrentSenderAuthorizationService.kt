package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.CurrentSenderAuthorizationCheck
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import okhttp3.Call

class CurrentSenderAuthorizationService(baseUrl: String, client: Call.Factory) :
    CurrentSenderAuthorizationCheck {
    private val account = ServiceAccount(baseUrl, client)

    override suspend fun check(identity: SenderIdentity) {
        account.profile(identity)
    }
}
