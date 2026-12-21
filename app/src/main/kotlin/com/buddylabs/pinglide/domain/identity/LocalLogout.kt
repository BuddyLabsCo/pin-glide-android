package com.buddylabs.pinglide.domain.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class LocalLogout(
    private val identity: IdentityStore,
    private val scope: CoroutineScope,
    private val gate: Mutex
) {
    @Volatile
    var flight: Deferred<RefreshCredential?>? = null

    @Volatile
    private var pendingSwitch = false
    private val mutableState = MutableStateFlow(LogoutState.Ready)
    val state = mutableState.asStateFlow()

    fun start(store: LogoutStore, accountSwitch: Boolean): Deferred<RefreshCredential?> {
        pendingSwitch = pendingSwitch || accountSwitch
        mutableState.value = LogoutState.Pending
        return scope.async(start = CoroutineStart.UNDISPATCHED) {
            gate.withLock {
                try {
                    val credential = if (pendingSwitch) {
                        if (!store.clearAfterAccountSwitch(
                                identity.read().generation,
                                LoginAttempt()
                            )
                        ) {
                            throw IdentityStorageException()
                        }
                        pendingSwitch = false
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
