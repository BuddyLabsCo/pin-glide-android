package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.generated.http.model.AccountProfile
import com.buddylabs.pinglide.generated.http.model.CredentialBundle
import com.buddylabs.pinglide.generated.http.model.IssuedCredential
import com.buddylabs.pinglide.generated.http.model.LoginChallenge
import com.buddylabs.pinglide.generated.http.model.RefreshBundle

internal data class ServiceLoginChallenge(
    val clientId: String,
    val contextId: String,
    val discoveryUrl: String,
    val expiresAt: String,
    val issuer: String,
    val nonce: String
)

internal fun LoginChallenge.toServiceLoginChallenge(): ServiceLoginChallenge {
    require(
        clientId.isNotBlank() && contextId.isNotBlank() && expiresAt.isNotBlank() &&
            nonce.isNotBlank()
    )
    return ServiceLoginChallenge(
        clientId,
        contextId,
        discoveryUrl.toString(),
        expiresAt,
        issuer.toString(),
        nonce
    )
}

internal fun ServiceLoginChallenge.toIdentityChallenge(fresh: Boolean = false) = IdentityChallenge(
    contextId,
    clientId,
    discoveryUrl,
    issuer,
    expiresAt,
    nonce,
    fresh
)

private fun senderIdentity(
    accountId: String,
    senderId: String,
    userSession: IssuedCredential,
    uploader: IssuedCredential,
    refresh: IssuedCredential
): SenderIdentity = SenderIdentity(
    accountId,
    senderId,
    ManagementCredential(userSession.token, userSession.expiresAt),
    UploadCredential(uploader.token, uploader.expiresAt),
    RefreshCredential(refresh.token, refresh.expiresAt)
)

internal fun CredentialBundle.toSenderIdentity(): SenderIdentity = senderIdentity(
    accountId,
    senderId,
    userSession,
    uploader,
    refresh
)

internal fun RefreshBundle.toRenewalReply(): RenewalReply = RenewalReply(
    operationId,
    attempt,
    senderIdentity(accountId, senderId, userSession, uploader, refresh)
)

internal fun AccountProfile.displayName(): String? = preferredUsername?.takeIf { it.isNotBlank() }
    ?: name?.takeIf { it.isNotBlank() }
