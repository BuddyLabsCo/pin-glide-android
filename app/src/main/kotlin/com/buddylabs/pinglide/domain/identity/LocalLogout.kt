package com.buddylabs.pinglide.domain.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class LocalLogout(private val scope: CoroutineScope, private val gate: Mutex) {
    @Volatile
    var flight: Deferred<RefreshCredential?>? = null

    @Volatile
    private var pendingSwitch: Long? = null
    private val mutableState = MutableStateFlow(LogoutState.Ready)
    val state = mutableState.asStateFlow()

    fun failRecovery() {
        if (state.value != LogoutState.Pending) mutableState.value = LogoutState.Failed
    }

    fun start(store: LogoutStore, switchGeneration: Long?): Deferred<RefreshCredential?> {
        pendingSwitch = switchGeneration ?: pendingSwitch
        mutableState.value = LogoutState.Pending
        return scope.async(start = CoroutineStart.UNDISPATCHED) {
            gate.withLock {
                try {
                    val confirmed = pendingSwitch
                    val credential = if (confirmed != null) {
                        if (!store.clearAfterAccountSwitch(confirmed, LoginAttempt())) {
                            throw IdentityStorageException()
                        }
                        pendingSwitch = null
                        null
                    } else {
                        store.logout()
                    }
                    mutableState.value = LogoutState.Ready
                    credential
                } catch (_: IdentityStorageException) {
                    mutableState.value = LogoutState.Failed
                    null
                }
            }
        }.also { flight = it }
    }
}
