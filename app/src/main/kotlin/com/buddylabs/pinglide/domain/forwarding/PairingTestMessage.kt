package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.domain.identity.AccessExpiredException
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialAccess
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.withAccessSnapshot
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.PairingFailure
import com.buddylabs.pinglide.domain.pairing.PairingService
import com.buddylabs.pinglide.domain.pairing.PairingServiceException
import com.buddylabs.pinglide.domain.pairing.PairingSnapshot
import com.buddylabs.pinglide.domain.pairing.PairingStore
import java.time.Clock
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val REMOVAL_LOOKUP_TIMEOUT_MILLIS = 2_000L

data class TestMessageOutcome(
    val targetAlias: String,
    val result: DeliveryResult,
    val pairingRemoved: Boolean = false,
    val priorUncertainty: Boolean = false
) {
    val feedbackResult: DeliveryResult
        get() = when {
            !priorUncertainty -> result

            result in setOf(
                DeliveryResult.Received,
                DeliveryResult.SendFailed,
                DeliveryResult.AckTimeout,
                DeliveryResult.Interrupted
            ) -> result

            else -> DeliveryResult.Uncertain
        }
}

class TestMessageLoginLossNotice(
    val session: Long,
    val priorUncertainty: Boolean,
    val pairingId: String,
    val targetAlias: String,
    val fromHome: Boolean
) {
    val outcome: TestMessageOutcome
        get() = TestMessageOutcome(
            targetAlias,
            DeliveryResult.LoginRequired,
            priorUncertainty = priorUncertainty
        )
}

internal class TestMessageAttempt : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TestMessageAttempt>

    private var invalidated = false
    private var clearNotice: (() -> Unit)? = null

    @Synchronized
    fun publish(
        notice: TestMessageLoginLossNotice,
        notices: MutableStateFlow<TestMessageLoginLossNotice?>
    ) {
        if (invalidated) return
        clearNotice = { notices.compareAndSet(notice, null) }
        notices.value = notice
    }

    @Synchronized
    fun invalidate() {
        invalidated = true
        clearNotice?.invoke()
        clearNotice = null
    }
}

class PairingTestMessage(
    private val store: PairingStore,
    private val renewal: CredentialRenewal,
    private val encrypt: (ByteArray, Long) -> DeliveryCiphertext,
    private val service: DeliveryService,
    private val clock: Clock = Clock.systemUTC()
) {
    private val mutableLoginLossNotice = MutableStateFlow<TestMessageLoginLossNotice?>(null)
    val loginLossNotice = mutableLoginLossNotice.asStateFlow()

    fun isLoginLossNoticeCurrent(session: Long): Boolean =
        renewal.isSessionCurrent(session) && renewal.state.value in setOf(
            AuthorizationState.LoginRequired,
            AuthorizationState.RecoveryRequired
        )

    fun dismissLoginLossNotice(notice: TestMessageLoginLossNotice) {
        mutableLoginLossNotice.compareAndSet(notice, null)
    }

    suspend fun send(pairingId: String): TestMessageOutcome? = sendTest(pairingId, inventory = null)

    internal suspend fun sendFromHome(
        pairingId: String,
        inventory: PairingService
    ): TestMessageOutcome? = sendTest(pairingId, inventory)

    private suspend fun sendTest(
        pairingId: String,
        inventory: PairingService?
    ): TestMessageOutcome? {
        val receivedAt = clock.millis()
        val session = renewal.sessionGeneration
        var alias = ""
        var authorizedSnapshot: IdentitySnapshot? = null
        var originalTarget: OwnPairing? = null
        var preUploadSender: SenderIdentity? = null
        val result = try {
            val origin = store.readPairings()
            preUploadSender = origin.authority.identity
            originalTarget = origin.items.find { it.pairingId == pairingId }
            alias = originalTarget?.alias.orEmpty()
            renewal.withAccessSnapshot(CredentialAccess.Upload) { authorized ->
                val identity = checkNotNull(authorized.identity)
                if (!renewal.isSessionCurrent(session) ||
                    origin.authority.identity?.sameSender(identity) != true
                ) {
                    return@withAccessSnapshot null
                }
                authorizedSnapshot = authorized
                preUploadSender = null
                sendAuthorized(origin, pairingId, authorized, session, receivedAt)
            }
        } catch (failure: AuthorizationException) {
            when {
                authorizedSnapshot != null || !renewal.isSessionCurrent(session) -> null

                failure.outcome in
                    setOf(AuthorizationState.LoginRequired, AuthorizationState.RecoveryRequired) ->
                    DeliveryOutcome(DeliveryResult.LoginRequired)

                else -> DeliveryOutcome(DeliveryResult.Uncertain)
            }
        } catch (_: AccessExpiredException) {
            DeliveryOutcome(DeliveryResult.LoginRequired)
        } catch (_: IdentityStorageException) {
            DeliveryOutcome(DeliveryResult.Uncertain)
        } catch (failure: PairingServiceException) {
            if (failure.failure == PairingFailure.LoginRequired) {
                DeliveryOutcome(DeliveryResult.LoginRequired)
            } else {
                DeliveryOutcome(DeliveryResult.Uncertain)
            }
        } finally {
            publishLoginLossNotice(
                originalTarget,
                preUploadSender,
                session,
                false,
                inventory != null
            )
        }
        val completed = completeAccess(
            result ?: return null,
            authorizedSnapshot,
            originalTarget,
            session,
            inventory != null
        ) ?: return null
        return verifyOutcome(
            TestMessageOutcome(
                alias,
                completed.result,
                priorUncertainty = completed.priorUncertainty
            ),
            inventory,
            pairingId,
            authorizedSnapshot?.identity,
            session
        )
    }

    private suspend fun completeAccess(
        result: DeliveryOutcome,
        authorized: IdentitySnapshot?,
        target: OwnPairing?,
        session: Long,
        fromHome: Boolean
    ): DeliveryOutcome? {
        if (!renewal.isSessionCurrent(session)) return null
        val failure = result.accessFailure ?: return result
        val snapshot = checkNotNull(authorized)
        val original = checkNotNull(target)
        val sender = checkNotNull(snapshot.identity)
        val access = try {
            renewal.handleDeliveryAccess(failure, snapshot, session)
        } finally {
            publishLoginLossNotice(original, sender, session, result.priorUncertainty, fromHome)
        }
        if (!renewal.isSessionCurrent(session) || !stillSelected(original, sender)) return null
        if (result.priorUncertainty) return result
        return when (access) {
            AuthorizationState.Ready -> result.copy(
                result = if (failure == DeliveryAccessFailure.Expired) {
                    DeliveryResult.AccessRefreshed
                } else {
                    DeliveryResult.Uncertain
                }
            )

            AuthorizationState.LoginRequired, AuthorizationState.RecoveryRequired -> result

            else -> result.copy(result = DeliveryResult.Uncertain)
        }
    }

    private suspend fun publishLoginLossNotice(
        target: OwnPairing?,
        sender: SenderIdentity?,
        session: Long,
        priorUncertainty: Boolean,
        fromHome: Boolean
    ) {
        if (target == null || sender == null || !isLoginLossNoticeCurrent(session)) return
        val attempt = currentCoroutineContext()[TestMessageAttempt] ?: TestMessageAttempt()
        withContext(NonCancellable) {
            if (stillSelected(target, sender) && isLoginLossNoticeCurrent(session)) {
                attempt.publish(
                    TestMessageLoginLossNotice(
                        session,
                        priorUncertainty,
                        target.pairingId,
                        target.alias,
                        fromHome
                    ),
                    mutableLoginLossNotice
                )
            }
        }
    }

    private suspend fun stillSelected(target: OwnPairing, sender: SenderIdentity): Boolean = try {
        val latest = store.readPairings()
        latest.authority.identity?.sameSender(sender) == true &&
            latest.items.any { it.sameTarget(target) }
    } catch (_: IdentityStorageException) {
        false
    }

    private suspend fun verifyOutcome(
        outcome: TestMessageOutcome,
        inventory: PairingService?,
        pairingId: String,
        authorizedSender: SenderIdentity?,
        session: Long
    ): TestMessageOutcome? {
        if (outcome.result != DeliveryResult.InvalidPairing || inventory == null) return outcome
        val sender = checkNotNull(authorizedSender)
        val removed = withTimeoutOrNull(REMOVAL_LOOKUP_TIMEOUT_MILLIS) {
            isRemovalConfirmed(pairingId, inventory, sender, session)
        } == true
        return outcome.copy(pairingRemoved = removed).takeIf {
            isCurrentSender(sender, session)
        }
    }

    private suspend fun isRemovalConfirmed(
        pairingId: String,
        inventory: PairingService,
        sender: SenderIdentity,
        session: Long
    ): Boolean = try {
        renewal.withAccess(CredentialAccess.Management) { identity ->
            renewal.isSessionCurrent(session) && identity.sameSender(sender) &&
                inventory.list(identity.management.token).none { it.pairingId == pairingId }
        }
    } catch (_: PairingServiceException) {
        false
    } catch (_: AccessExpiredException) {
        false
    } catch (_: AuthorizationException) {
        false
    } catch (_: IdentityStorageException) {
        false
    }

    private suspend fun isCurrentSender(sender: SenderIdentity, session: Long): Boolean = try {
        val authority = store.readPairings().authority
        authority.refreshState == RefreshState.Active &&
            authority.identity?.sameSender(sender) == true &&
            !renewal.isRegistrationClosed(sender) && renewal.isSessionCurrent(session)
    } catch (_: IdentityStorageException) {
        false
    }

    private fun SenderIdentity.sameSender(other: SenderIdentity): Boolean =
        accountId == other.accountId && senderId == other.senderId

    private suspend fun sendAuthorized(
        origin: PairingSnapshot,
        pairingId: String,
        authorized: IdentitySnapshot,
        session: Long,
        receivedAt: Long
    ): DeliveryOutcome? {
        val initial = store.readPairings()
        if (!initial.authority.canSubmitDelivery(authorized, renewal, session)) return null
        val target = initial.items.find { it.pairingId == pairingId && it.keyUsable }
        if (target == null || target.encryptions !in 2 until 4294967296L) {
            return DeliveryOutcome(DeliveryResult.NoKey)
        }
        if (origin.items.none { it.sameTarget(target) }) return null
        if (!store.reserveEncryption(initial, pairingId)) {
            return if (current(
                    initial,
                    target,
                    session
                )
            ) {
                DeliveryOutcome(DeliveryResult.Uncertain)
            } else {
                null
            }
        }
        val key = checkNotNull(target.key).copyOf()
        val encrypted = try {
            encrypt(key, receivedAt)
        } finally {
            key.fill(0)
        }
        return upload(
            initial,
            target,
            encrypted,
            checkNotNull(authorized.identity).upload.token,
            session
        )
    }

    private suspend fun upload(
        initial: PairingSnapshot,
        target: OwnPairing,
        encrypted: DeliveryCiphertext,
        token: String,
        session: Long
    ): DeliveryOutcome? {
        val messageId = UUID.randomUUID().toString()
        if (!current(initial, target, session)) return null
        val result = try {
            val item = DeliveryItem(target.pairingId, target.receiverId, encrypted)
            service.send(token, messageId) {
                if (current(initial, target, session)) listOf(item) else emptyList()
            }?.singleOrNull()
        } catch (_: AccessExpiredException) {
            DeliveryOutcome(DeliveryResult.LoginRequired)
        }
        val selected = try {
            current(initial, target, session)
        } catch (failure: IdentityStorageException) {
            if (result?.accessFailure == null) throw failure
            false
        }
        return result.takeIf { selected || it?.accessFailure != null }
    }

    private suspend fun current(
        initial: PairingSnapshot,
        target: OwnPairing,
        session: Long
    ): Boolean {
        val current = store.readPairings()
        return current.authority.canSubmitDelivery(initial.authority, renewal, session) &&
            current.items.any { it.sameTarget(target) }
    }

    private fun OwnPairing.sameTarget(other: OwnPairing): Boolean =
        pairingId == other.pairingId && receiverId == other.receiverId && alias == other.alias &&
            keyUsable && key.contentEquals(other.key)
}
