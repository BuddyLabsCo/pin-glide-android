package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RestorationState { Idle, Loading, Cancelled, Error, AccountMismatch, Restored }

class SenderRestoration(
    private val store: IdentityStore,
    private val authorization: ChallengeAuthorization,
    private val service: LoginService,
    private val renewal: CredentialRenewal,
    private val deviceName: () -> String,
    private val clock: Clock = Clock.systemUTC()
) {
    private val mutableState = MutableStateFlow(RestorationState.Idle)
    val state = mutableState.asStateFlow()
    private var attempt: LoginAttempt? = null

    suspend fun restore() {
        if (state.value == RestorationState.Loading) return
        val (current, expectedSession) = renewal.beginLoginAttempt()
        attempt = current
        mutableState.value = RestorationState.Loading
        try {
            val result = try {
                restore(current, expectedSession)
            } finally {
                renewal.reconcileAcceptedLogin()
            }
            finish(current, result)
        } catch (cancelled: CancellationException) {
            current.cancel()
            finish(current, RestorationState.Cancelled)
            throw cancelled
        } catch (failure: AuthorizationException) {
            finish(
                current,
                if (failure.outcome == AuthorizationState.RegistrationRevoked ||
                    failure.outcome == AuthorizationState.RegistrationClosed
                ) {
                    RestorationState.Idle
                } else {
                    RestorationState.Error
                }
            )
        } catch (failure: IdentityAuthorizationException) {
            finish(
                current,
                if (failure.reason ==
                    IdentityAuthorizationFailure.Cancelled
                ) {
                    RestorationState.Cancelled
                } else {
                    RestorationState.Error
                }
            )
        } catch (_: Exception) {
            finish(current, RestorationState.Error)
        } finally {
            renewal.loginAttempts.finish(current)
        }
    }

    private suspend fun restore(current: LoginAttempt, expectedSession: Long): RestorationState {
        val original = restorationSnapshot() ?: return RestorationState.Idle
        if (!isCurrent(original, current, expectedSession)) return RestorationState.Idle
        val saved = checkNotNull(original.identity)
        val name = deviceName()
        require(
            name.isNotBlank() && name == name.trim() &&
                name.codePointCount(0, name.length) <= 64
        )
        val identity = try {
            service.login(name, saved.senderId, IdentityPurpose.SenderRestoration) { challenge ->
                check(isCurrent(original, current, expectedSession))
                authorization.authorize(challenge).also {
                    check(isCurrent(original, current, expectedSession))
                }
            }
        } catch (failure: LoginServiceException) {
            if (!failure.registrationRevoked) throw failure
            if (!isCurrent(original, current, expectedSession)) {
                return RestorationState.Idle
            }
            renewal.rejectAccess(saved, RefreshState.RegistrationRevoked, expectedSession)
            return RestorationState.Idle
        }
        if (!isCurrent(original, current, expectedSession)) {
            return RestorationState.Idle
        }
        identity.validate(clock.instant(), requireFresh = true)
        if (identity.accountId != saved.accountId) return RestorationState.AccountMismatch
        require(identity.senderId == saved.senderId)
        check(store.accept(original.generation, identity, current))
        return RestorationState.Restored
    }

    private suspend fun isCurrent(
        expected: IdentitySnapshot,
        current: LoginAttempt,
        session: Long
    ): Boolean {
        if (attempt !== current || !renewal.loginAttempts.isCurrent(current) ||
            !renewal.isSessionCurrent(session)
        ) {
            return false
        }
        val latest = store.read()
        return attempt === current && renewal.loginAttempts.isCurrent(current) &&
            renewal.isSessionCurrent(session) && latest.generation == expected.generation &&
            latest.identity?.accountId == expected.identity?.accountId &&
            latest.identity?.senderId == expected.identity?.senderId &&
            !latest.refreshState.closesRegistration
    }

    private suspend fun restorationSnapshot(): IdentitySnapshot? {
        try {
            renewal.authorize(CredentialAccess.Management)
            return null
        } catch (failure: AuthorizationException) {
            check(
                failure.outcome == AuthorizationState.LoginRequired ||
                    failure.outcome == AuthorizationState.RecoveryRequired
            )
        }
        return store.read().also {
            check(it.identity != null && !it.refreshState.closesRegistration)
        }
    }

    fun cancel() {
        val current = attempt ?: return
        current.cancel()
        if (current.accepted) return
        if (state.value != RestorationState.Restored) finish(current, RestorationState.Cancelled)
        attempt = null
    }

    fun leave() {
        cancel()
        attempt = null
        if (state.value != RestorationState.Restored) mutableState.value = RestorationState.Idle
    }

    fun dismissNotice() {
        if (state.value == RestorationState.Restored) {
            mutableState.value = RestorationState.Idle
            attempt = null
        }
    }

    private fun finish(current: LoginAttempt, result: RestorationState) {
        if (attempt === current) {
            mutableState.value = when {
                !renewal.loginAttempts.isCurrent(current) -> RestorationState.Idle
                current.registrationRevoked -> RestorationState.Idle
                current.accepted -> RestorationState.Restored
                else -> result
            }
        }
    }
}
