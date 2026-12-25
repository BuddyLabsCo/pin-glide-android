package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.withAccessSnapshot
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.domain.pairing.PairingSnapshot
import com.buddylabs.pinglide.domain.pairing.PairingStore
import java.util.UUID

class SmsForwarding(
    private val store: PairingStore,
    private val renewal: CredentialRenewal,
    private val service: DeliveryService,
    private val encrypt: (ByteArray, String, Long?) -> DeliveryCiphertext,
    private val permitted: () -> Boolean
) {
    val intakeProcessId: String = UUID.randomUUID().toString()

    fun intakeSession(): Long? {
        val session = renewal.sessionGeneration
        return session.takeIf { permitted() && renewal.isSessionCurrent(it) }
    }

    suspend fun canIntake(session: Long): Boolean {
        if (intakeSession() != session) return false
        return try {
            val authority = store.readPairings().authority
            authority.identity?.let { identity ->
                !authority.refreshState.closesRegistration &&
                    authority.refreshState != RefreshState.LoggedOut &&
                    !renewal.isRegistrationClosed(identity) && intakeSession() == session
            } == true
        } catch (_: IdentityStorageException) {
            false
        }
    }

    suspend fun forward(
        smsText: String,
        receivedAt: Long?,
        session: Long,
        observe: ((pairingId: String, receiverId: String, result: DeliveryResult) -> Unit)? = null
    ) {
        try {
            if (!permitted() || !renewal.isSessionCurrent(session)) return
            val origin = store.readPairings()
            if (!renewal.isSessionCurrent(session)) return
            val targets = origin.items.filter { it.enabled && it.keyUsable }
            if (targets.isEmpty()) return
            if (!permitted() || !renewal.isSessionCurrent(session)) return
            renewal.withAccessSnapshot(CredentialAccess.Upload) { authorized ->
                val identity = checkNotNull(authorized.identity)
                if (identity.accountId == origin.authority.identity?.accountId &&
                    identity.senderId == origin.authority.identity.senderId &&
                    renewal.isSessionCurrent(session)
                ) {
                    deliver(smsText, receivedAt, targets, authorized, session, observe)
                }
            }
        } catch (_: AuthorizationException) {
            return
        } catch (_: IdentityStorageException) {
            return
        } catch (_: PairingServiceException) {
            return
        }
    }

    private suspend fun deliver(
        smsText: String,
        receivedAt: Long?,
        targets: List<OwnPairing>,
        authorized: IdentitySnapshot,
        session: Long,
        observe: ((pairingId: String, receiverId: String, result: DeliveryResult) -> Unit)?
    ) {
        val initial = store.readPairings()
        if (!initial.authority.canSubmitDelivery(authorized, renewal, session)) return
        val identity = checkNotNull(authorized.identity)
        val encrypted = targets.mapNotNull { target ->
            val current = store.readPairings()
            if (!current.authorized(initial, session)) return
            val usable = current.items.find { it.sameTarget(target) }
                ?.takeIf { it.encryptions in 2 until 4294967296L } ?: return@mapNotNull null
            if (!store.reserveEncryption(current, usable.pairingId)) return@mapNotNull null
            val key = checkNotNull(usable.key).copyOf()
            try {
                target to DeliveryItem(
                    target.pairingId,
                    target.receiverId,
                    encrypt(key, smsText, receivedAt)
                )
            } catch (_: IdentityStorageException) {
                null
            } finally {
                key.fill(0)
            }
        }
        if (encrypted.isEmpty()) return
        val messageId = UUID.randomUUID().toString()
        try {
            val result = service.send(identity.upload.token, messageId, observe) {
                val latest = store.readPairings()
                if (latest.authorized(initial, session)) {
                    encrypted.filter { (target, _) ->
                        latest.items.any { it.sameTarget(target) }
                    }.map { it.second }
                } else {
                    emptyList()
                }
            }
            renewal.handleDeliveryAccess(result?.firstOrNull()?.accessFailure, authorized, session)
        } catch (_: AccessExpiredException) {
            return
        }
    }

    private fun PairingSnapshot.authorized(initial: PairingSnapshot, session: Long): Boolean =
        permitted() && authority.canSubmitDelivery(initial.authority, renewal, session)

    private fun OwnPairing.sameTarget(other: OwnPairing): Boolean =
        pairingId == other.pairingId && receiverId == other.receiverId && enabled && keyUsable &&
            key.contentEquals(other.key)
}
