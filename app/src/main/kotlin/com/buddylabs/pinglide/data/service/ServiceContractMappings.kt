package com.buddylabs.pinglide.data.service

import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RenewalReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.generated.http.model.AccountProfile
import com.buddylabs.pinglide.generated.http.model.CredentialBundle
import com.buddylabs.pinglide.generated.http.model.IssuedCredential
import com.buddylabs.pinglide.generated.http.model.LoginChallenge
import com.buddylabs.pinglide.generated.http.model.RefreshBundle
import java.time.DateTimeException
import java.time.Instant

internal fun LoginChallenge.toIdentityChallenge(
    purpose: IdentityPurpose,
    senderId: String? = null,
    recovery: RecoveryBinding? = null
): IdentityChallenge {
    if (clientId.isBlank() || contextId.isBlank() || contextId.length > 128 || nonce.isBlank() ||
        discoveryUrl.scheme != "https" || discoveryUrl.host.isNullOrBlank() ||
        issuer.scheme != "https" || issuer.host.isNullOrBlank()
    ) {
        throw LoginServiceException()
    }
    try {
        Instant.parse(expiresAt)
    } catch (_: DateTimeException) {
        throw LoginServiceException()
    }
    return IdentityChallenge(
        contextId,
        clientId,
        discoveryUrl.toString(),
        issuer.toString(),
        expiresAt,
        nonce,
        purpose,
        senderId,
        recovery
    )
}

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
