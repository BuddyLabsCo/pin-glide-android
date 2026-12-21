package com.buddylabs.pinglide.domain.identity

import java.time.Instant
import kotlinx.serialization.Serializable

@Serializable
class ManagementCredential(val token: String, val expiresAt: String)

@Serializable
class UploadCredential(val token: String, val expiresAt: String)

@Serializable
class RefreshCredential(val token: String, val expiresAt: String)

@Serializable
class SenderIdentity(
    val accountId: String,
    val senderId: String,
    val management: ManagementCredential,
    val upload: UploadCredential,
    val refresh: RefreshCredential
) {
    fun validate(now: Instant, requireFresh: Boolean) {
        require(accountId.isNotBlank() && senderId.isNotBlank())
        validateCredential(management.token, management.expiresAt, now, requireFresh)
        validateCredential(upload.token, upload.expiresAt, now, requireFresh)
        validateCredential(refresh.token, refresh.expiresAt, now, requireFresh)
        require(setOf(management.token, upload.token, refresh.token).size == 3)
    }

    private fun validateCredential(token: String, expiry: String, now: Instant, fresh: Boolean) {
        require(token.isNotBlank())
        val expiresAt = Instant.parse(expiry)
        require(!fresh || expiresAt.isAfter(now))
    }
}

data class IdentitySnapshot(
    val generation: Long = 0,
    val identity: SenderIdentity? = null,
    val renewal: RenewalOperation? = null,
    val refreshState: RefreshState = RefreshState.Active,
    val closedSenderIds: Set<String> = emptySet(),
    val restoration: SenderContext? = null
)

@Serializable
data class SenderContext(val accountId: String, val senderId: String)

enum class IdentityPurpose { ExplicitLogin, SenderRestoration, OwnerAuthentication }

class IdentityChallenge(
    val contextId: String,
    val clientId: String,
    val discoveryUrl: String,
    val issuer: String,
    val expiresAt: String,
    val nonce: String,
    val purpose: IdentityPurpose,
    val senderId: String? = null,
    val recovery: RecoveryBinding? = null
)

data class RecoveryBinding(
    val accountId: String,
    val senderId: String,
    val receiverId: String,
    val sessionId: String,
    val generation: Long
)

fun interface ChallengeAuthorization {
    suspend fun authorize(challenge: IdentityChallenge): String
}

class OwnerProof(val contextId: String, val idToken: String)

interface IdentityStore {
    suspend fun read(): IdentitySnapshot

    suspend fun updateRenewal(
        expected: IdentitySnapshot,
        replacement: IdentitySnapshot,
        attempt: LoginAttempt = LoginAttempt()
    ): Boolean

    suspend fun accept(
        expectedGeneration: Long,
        identity: SenderIdentity,
        attempt: LoginAttempt
    ): Boolean
}

internal suspend fun IdentityStore.prepareRegistration(
    current: IdentitySnapshot
): IdentitySnapshot {
    if (current.refreshState == RefreshState.LoggedOut) return current
    if (!current.refreshState.closesRegistration) throw IdentityStorageException()
    val next = current.copy(
        generation = Math.addExact(current.generation, 1),
        refreshState = RefreshState.Active
    )
    if (!updateRenewal(current, next)) throw IdentityStorageException()
    return next
}

fun interface QqAuthorization {
    suspend fun authorize(): String
}

fun interface LoginService {
    suspend fun login(
        deviceName: String,
        senderId: String?,
        purpose: IdentityPurpose,
        authorize: suspend (IdentityChallenge) -> String
    ): SenderIdentity
}

open class IdentityStorageException : Exception("Protected identity is unavailable")

class AccountSwitchCleanupPendingException : IdentityStorageException()

enum class IdentityAuthorizationFailure {
    InvalidAuthentication,
    Cancelled,
    Unavailable
}

class IdentityAuthorizationException(
    val reason: IdentityAuthorizationFailure = IdentityAuthorizationFailure.InvalidAuthentication
) : Exception("Identity authorization did not complete")

enum class LoginFailure {
    Unavailable,
    InvalidAuthentication,
    SenderUnavailable,
    RegistrationRevoked
}

class LoginServiceException(val failure: LoginFailure = LoginFailure.Unavailable) :
    Exception("Service login did not complete") {
    val registrationRevoked: Boolean get() = failure == LoginFailure.RegistrationRevoked
}

class LoginAttempt {
    private var active = true

    @Volatile
    var accepted: Boolean = false
        private set

    @Volatile
    var registrationRevoked: Boolean = false
        private set

    @Synchronized
    fun cancel() {
        active = false
    }

    @Synchronized
    fun commit(registrationRevoked: Boolean = false, write: () -> Unit): Boolean {
        if (!active) return false
        write()
        this.registrationRevoked = registrationRevoked
        accepted = true
        active = false
        return true
    }
}

internal class CommitAttempts {
    @Volatile
    private var current: LoginAttempt? = null
    private var loginSession: Long? = null

    @Synchronized
    fun begin(): LoginAttempt {
        cancel()
        return LoginAttempt().also { current = it }
    }

    @Synchronized
    fun beginLogin(session: Long): Pair<LoginAttempt, Long> {
        current?.cancel()
        val next = LoginAttempt()
        // Keep a durable commit eligible until its authorization session has recovered.
        if (current?.accepted == true && loginSession != null) {
            next.cancel()
        } else {
            current = next
            loginSession = session
        }
        return next to session
    }

    @Synchronized
    fun acceptedLogin(): Pair<LoginAttempt, Long>? {
        val session = loginSession ?: return null
        return current?.takeIf { it.accepted }?.let { it to session }
    }

    @Synchronized
    fun reconciled(attempt: LoginAttempt) {
        if (current === attempt) loginSession = null
    }

    fun isCurrent(attempt: LoginAttempt): Boolean = current === attempt

    @Synchronized
    fun finish(attempt: LoginAttempt) {
        attempt.cancel()
        if (current === attempt) {
            current = null
            loginSession = null
        }
    }

    @Synchronized
    fun cancel() {
        current?.cancel()
        current = null
        loginSession = null
    }
}
