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

fun interface OwnerAuthorization {
    suspend fun authorize(): String

    suspend fun authorize(request: OwnerAuthorizationRequest): AuthCompletion =
        AuthCompletion(authorizationCode = authorize())
}

data class AuthCompletion(
    val contextId: String? = null,
    val signedIdToken: String? = null,
    val authorizationCode: String? = null
) {
    fun proof(): String = signedIdToken ?: authorizationCode
        ?: throw OwnerAuthorizationException()
}

fun interface LoginService {
    suspend fun login(code: String, deviceName: String, senderId: String?): SenderIdentity

    suspend fun login(
        contextId: String?,
        signedIdToken: String,
        deviceName: String,
        senderId: String?
    ): SenderIdentity = login(signedIdToken, deviceName, senderId)
}

class IdentityStorageException : Exception("Protected identity is unavailable")

class OwnerAuthorizationException(val cancelled: Boolean = false) :
    Exception("Owner authorization did not complete")

class LoginServiceException(val registrationRevoked: Boolean = false) :
    Exception("Owner login did not complete")

class LoginAttempt {
    private var active = true

    val contextBinding: String = java.util.UUID.randomUUID().toString()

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
