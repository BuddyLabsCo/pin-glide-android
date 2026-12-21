package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.RefreshState

class TestCiphertext(val nonce: String, val ciphertext: String)

enum class TestMessageResult {
    Received,
    Offline,
    Rejected,
    SendFailed,
    AckTimeout,
    Interrupted,
    RequestError,
    InvalidPairing,
    InvalidPayload,
    UnsupportedEncryption,
    DuplicateTarget,
    Uncertain,
    NoKey,
    LoginRequired
}

class DeliveryItem(val pairingId: String, val receiverId: String, val encrypted: TestCiphertext)

fun interface TestDeliveryService {
    suspend fun send(
        token: String,
        messageId: String,
        selectItems: suspend () -> List<DeliveryItem>
    ): List<TestMessageResult>?
}

internal fun IdentitySnapshot.canSubmitDelivery(
    authorized: IdentitySnapshot,
    credentialRenewal: CredentialRenewal,
    session: Long
): Boolean {
    val sender = identity ?: return false
    return generation == authorized.generation &&
        renewal == null && refreshState == RefreshState.Active &&
        sender.accountId == authorized.identity?.accountId &&
        sender.senderId == authorized.identity.senderId &&
        sender.upload.token == authorized.identity.upload.token &&
        !credentialRenewal.isRegistrationClosed(sender) &&
        credentialRenewal.isSessionCurrent(session)
}
