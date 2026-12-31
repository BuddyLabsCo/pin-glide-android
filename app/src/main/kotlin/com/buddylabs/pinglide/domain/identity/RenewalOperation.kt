package com.buddylabs.pinglide.domain.identity

import java.time.DateTimeException
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable

enum class CredentialAccess { Management, Upload }

internal fun IdentitySnapshot.needsRenewal(
    access: CredentialAccess,
    rejectedGeneration: Long?,
    now: Instant
): Boolean {
    val sender = checkNotNull(identity)
    val expiresAt = when (access) {
        CredentialAccess.Management -> sender.management.expiresAt
        CredentialAccess.Upload -> sender.upload.expiresAt
    }
    return generation == rejectedGeneration ||
        !Instant.parse(expiresAt).isAfter(now.plusSeconds(300))
}

internal fun IdentitySnapshot.nextRenewalOperation(now: Instant): RenewalOperation {
    val existing = renewal
    if (existing != null && existing.withinRecoveryWindow(now)) {
        return existing.copy(attempt = 1)
    }
    return RenewalOperation(
        UUID.randomUUID().toString(),
        0,
        generation,
        now.toString(),
        checkNotNull(identity).refresh.expiresAt
    )
}

enum class AuthorizationState {
    Checking,
    Ready,
    Renewing,
    LoginRequired,
    RecoveryRequired,
    TemporarilyUnavailable,
    StorageUnavailable,
    RegistrationRevoked,
    RegistrationClosed,
    LoggedOut
}

internal val AuthorizationState.allowsAccountFeedback: Boolean
    get() = when (this) {
        AuthorizationState.LoginRequired,
        AuthorizationState.RecoveryRequired,
        AuthorizationState.RegistrationRevoked,
        AuthorizationState.RegistrationClosed,
        AuthorizationState.LoggedOut -> false

        else -> true
    }

internal fun CredentialRenewal.canReportAccountFeedback(session: Long): Boolean =
    isSessionCurrent(session) && state.value.allowsAccountFeedback

internal fun IdentitySnapshot.authorizationFailure(
    loggedOut: Boolean,
    registrationClosed: Boolean
): AuthorizationState? = when {
    loggedOut || refreshState == RefreshState.LoggedOut -> AuthorizationState.LoggedOut

    refreshState == RefreshState.RegistrationClosed -> AuthorizationState.RegistrationClosed

    refreshState == RefreshState.RegistrationRevoked || registrationClosed ->
        AuthorizationState.RegistrationRevoked

    refreshState == RefreshState.RecoveryRequired -> AuthorizationState.RecoveryRequired

    identity == null || refreshState == RefreshState.LoginRequired ->
        AuthorizationState.LoginRequired

    else -> null
}

@Serializable
enum class RefreshState {
    Active,
    LoginRequired,
    RecoveryRequired,
    RegistrationRevoked,
    RegistrationClosed,
    LoggedOut;

    val closesRegistration: Boolean
        get() = this == RegistrationRevoked || this == RegistrationClosed
}

@Serializable
data class RenewalOperation(
    val operationId: String,
    val attempt: Int,
    val generation: Long,
    val startedAt: String,
    val originalExpiresAt: String
) {
    fun validate(identity: SenderIdentity, identityGeneration: Long) {
        require(operationId.isNotBlank() && operationId.length <= 128)
        require(attempt in 0..1 && generation == identityGeneration)
        require(originalExpiresAt == identity.refresh.expiresAt)
        require(Instant.parse(startedAt).isBefore(Instant.parse(originalExpiresAt)))
    }

    fun canRetransmit(now: Instant): Boolean = attempt == 0 && withinRecoveryWindow(now)

    // Server overlap is 30s from commit time; the extra 10s covers the client call timeout.
    fun withinRecoveryWindow(now: Instant): Boolean {
        val started = Instant.parse(startedAt)
        return !now.isBefore(started) &&
            now.isBefore(started.plusSeconds(40)) && now.isBefore(Instant.parse(originalExpiresAt))
    }
}

class RenewalReply(val operationId: String, val attempt: Long, val identity: SenderIdentity)

internal fun RenewalReply.validate(
    operation: RenewalOperation,
    predecessor: SenderIdentity,
    now: Instant
) {
    try {
        require(operationId == operation.operationId && attempt == operation.attempt.toLong())
        require(
            identity.accountId == predecessor.accountId && identity.senderId == predecessor.senderId
        )
        identity.validate(now.plusSeconds(300), requireFresh = true)
        require(identity.refresh.token != predecessor.refresh.token)
    } catch (_: IllegalArgumentException) {
        throw RenewalServiceException(RenewalFailure.Uncertain)
    } catch (_: DateTimeException) {
        throw RenewalServiceException(RenewalFailure.Uncertain)
    }
}

fun interface RenewalService {
    suspend fun renew(credential: RefreshCredential, operation: RenewalOperation): RenewalReply
}

enum class RenewalFailure {
    NotSent,
    Uncertain,
    CredentialInvalid,
    CredentialExpired,
    CredentialRevoked,
    RefreshReuseDetected,
    RecoveryRequired,
    Revoked;

    internal val terminalRefreshState: RefreshState?
        get() = when (this) {
            RecoveryRequired -> RefreshState.RecoveryRequired

            CredentialInvalid, CredentialExpired, CredentialRevoked, RefreshReuseDetected ->
                RefreshState.LoginRequired

            NotSent, Uncertain, Revoked -> null
        }
}

class RenewalServiceException(val failure: RenewalFailure) : Exception("Credential renewal failed")

class AuthorizationException(val outcome: AuthorizationState) :
    Exception("Authorization unavailable")

open class AccessExpiredException : Exception("Required access expired")

class AccountAccessRejectedException : AccessExpiredException()

class CurrentSenderRevokedException : Exception("Current Sender registration is closed")
