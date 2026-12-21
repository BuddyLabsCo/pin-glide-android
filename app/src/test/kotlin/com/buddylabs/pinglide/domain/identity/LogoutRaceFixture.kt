package com.buddylabs.pinglide.domain.identity

import com.buddylabs.pinglide.data.storage.loggedOut
import kotlinx.coroutines.CompletableDeferred

internal class LogoutRacePause {
    val entered = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()

    suspend fun await() {
        entered.complete(Unit)
        resume.await()
    }
}

internal class LogoutRaceStore(var snapshot: IdentitySnapshot) :
    IdentityStore,
    LogoutStore {
    var readPause: LogoutRacePause? = null
    var writePause: LogoutRacePause? = null
    var logoutPause: LogoutRacePause? = null
    var failLogout = false
    var failReads = 0
    var pairingKeys = listOf("pairing-key")
    var loginCommits = 0

    override suspend fun read(): IdentitySnapshot {
        if (failReads > 0) {
            failReads--
            throw IdentityStorageException()
        }
        val current = snapshot
        readPause?.also { readPause = null }?.await()
        return current
    }

    override suspend fun logout(): RefreshCredential? {
        logoutPause?.also { logoutPause = null }?.await()
        if (failLogout) throw IdentityStorageException()
        if (snapshot.refreshState.closesRegistration) return null
        val credential = snapshot.identity?.refresh
        snapshot = snapshot.loggedOut()
        return credential
    }

    override suspend fun clearAfterAccountSwitch(
        expectedGeneration: Long,
        attempt: LoginAttempt
    ): Boolean {
        if (snapshot.generation != expectedGeneration) return false
        return attempt.commit {
            snapshot =
                IdentitySnapshot(expectedGeneration + 1, refreshState = RefreshState.LoggedOut)
            pairingKeys = emptyList()
        }
    }

    override suspend fun updateRenewal(
        expected: IdentitySnapshot,
        replacement: IdentitySnapshot,
        attempt: LoginAttempt
    ): Boolean {
        if (snapshot != expected) return false
        writePause?.also { writePause = null }?.await()
        return attempt.commit {
            snapshot = replacement
            if (replacement.refreshState.closesRegistration) pairingKeys = emptyList()
        }
    }

    override suspend fun accept(
        expectedGeneration: Long,
        identity: SenderIdentity,
        attempt: LoginAttempt
    ): Boolean {
        if (snapshot.generation != expectedGeneration) return false
        return updateRenewal(
            snapshot,
            IdentitySnapshot(expectedGeneration + 1, identity),
            attempt
        )
            .also { if (it) loginCommits++ }
    }
}
