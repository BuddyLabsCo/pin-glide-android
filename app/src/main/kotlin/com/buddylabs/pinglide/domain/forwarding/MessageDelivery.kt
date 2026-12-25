package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.RefreshState

data class DeliveryCiphertext(val nonce: String, val ciphertext: String) {
    override fun toString(): String = "DeliveryCiphertext"
}

enum class DeliveryResult {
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
    LoginRequired,
    AccessRefreshed
}

data class DeliveryItem(
    val pairingId: String,
    val receiverId: String,
    val encrypted: DeliveryCiphertext
)

data class IndexedDeliveryResult(
    val index: Long,
    val receiverId: String?,
    val result: DeliveryResult
)

enum class DeliveryAccessFailure { Expired, LoginRequired }

sealed interface DeliveryAttempt {
    data class Results(val messageId: String, val entries: List<IndexedDeliveryResult>) :
        DeliveryAttempt
    data class AccessRejected(val failure: DeliveryAccessFailure) : DeliveryAttempt
    data object Recoverable : DeliveryAttempt
    data object Uncertain : DeliveryAttempt
    data object RequestRejected : DeliveryAttempt
    data object Aborted : DeliveryAttempt
    data object SelectionUnavailable : DeliveryAttempt
}

data class DeliveryOutcome(
    val result: DeliveryResult,
    val priorUncertainty: Boolean = false,
    val accessFailure: DeliveryAccessFailure? = null
)

fun interface DeliveryService {
    suspend fun upload(
        token: String,
        messageId: String,
        items: List<DeliveryItem>,
        canSubmit: suspend () -> Boolean
    ): DeliveryAttempt
}

internal suspend fun DeliveryService.send(
    token: String,
    messageId: String,
    observe: ((pairingId: String, receiverId: String, result: DeliveryResult) -> Unit)? = null,
    selectItems: suspend () -> List<DeliveryItem>
): List<DeliveryOutcome>? {
    val items = selectItems().toList()
    if (items.isEmpty()) return emptyList()
    val current: suspend () -> Boolean = { selectItems() == items }
    val first = upload(token, messageId, items, current)
    val outcomes = if (first == DeliveryAttempt.Recoverable) {
        recoverDelivery(token, messageId, items, current)
    } else {
        first.outcomes(messageId, items, false)
    }
    if (observe != null) {
        outcomes?.forEachIndexed { index, outcome ->
            val item = items[index]
            observe(item.pairingId, item.receiverId, outcome.result)
        }
    }
    return outcomes
}

private suspend fun DeliveryService.recoverDelivery(
    token: String,
    messageId: String,
    items: List<DeliveryItem>,
    current: suspend () -> Boolean
): List<DeliveryOutcome>? {
    val currentForRecovery = try {
        current()
    } catch (_: IdentityStorageException) {
        return DeliveryAttempt.SelectionUnavailable.outcomes(messageId, items, true)
    }
    if (!currentForRecovery) return null
    return upload(token, messageId, items, current).outcomes(messageId, items, true)
}

private fun DeliveryAttempt.outcomes(
    messageId: String,
    items: List<DeliveryItem>,
    recovered: Boolean
): List<DeliveryOutcome>? {
    val results = when (this) {
        is DeliveryAttempt.Results -> indexedResults(messageId, items)
        is DeliveryAttempt.AccessRejected -> List(items.size) { DeliveryResult.LoginRequired }
        DeliveryAttempt.RequestRejected -> List(items.size) { DeliveryResult.RequestError }
        DeliveryAttempt.Aborted -> return null
        else -> List(items.size) { DeliveryResult.Uncertain }
    }
    return results.map {
        DeliveryOutcome(it, recovered, (this as? DeliveryAttempt.AccessRejected)?.failure)
    }
}

private fun DeliveryAttempt.Results.indexedResults(
    messageId: String,
    items: List<DeliveryItem>
): List<DeliveryResult> {
    if (this.messageId != messageId) return List(items.size) { DeliveryResult.Uncertain }
    val indexed = entries.groupBy { it.index }
    return items.mapIndexed { index, item ->
        val entry = indexed[index.toLong()]?.singleOrNull()
        if (entry != null &&
            entry.receiverId == item.receiverId
        ) {
            entry.result
        } else {
            DeliveryResult.Uncertain
        }
    }
}

internal suspend fun CredentialRenewal.handleDeliveryAccess(
    failure: DeliveryAccessFailure?,
    authorized: IdentitySnapshot,
    session: Long
): AuthorizationState? {
    if (failure == null || !isSessionCurrent(session)) return null
    try {
        when (failure) {
            DeliveryAccessFailure.Expired -> authorize(
                CredentialAccess.Upload,
                authorized.generation
            )

            DeliveryAccessFailure.LoginRequired -> rejectAccess(
                checkNotNull(authorized.identity),
                RefreshState.LoginRequired,
                session,
                expectedGeneration = authorized.generation
            )
        }
    } catch (rejected: AuthorizationException) {
        return rejected.outcome
    } catch (_: IdentityStorageException) {
        return null
    }
    return state.value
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
