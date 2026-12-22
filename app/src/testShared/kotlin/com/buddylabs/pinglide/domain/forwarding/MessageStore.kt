package com.buddylabs.pinglide.domain.forwarding

import com.buddylabs.pinglide.data.storage.loggedOut
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LogoutStore
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.PairingSnapshot
import com.buddylabs.pinglide.domain.pairing.PairingStore
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import java.time.Instant

internal class MessageStore(identity: SenderIdentity) :
    IdentityStore,
    LogoutStore,
    PairingStore {
    @Volatile
    private var authority = IdentitySnapshot(1, identity)
    var beforePairingRead: suspend () -> Unit = {}
    var beforeRenewalUpdate: suspend () -> Unit = {}

    @Volatile
    var items = List(2) { index ->
        OwnPairing(
            "pairing-$index",
            "receiver-$index",
            "Target $index",
            key = ByteArray(32) {
                (
                    it +
                        index
                    ).toByte()
            }
        )
    }

    override suspend fun read(): IdentitySnapshot = authority

    override suspend fun logout(): RefreshCredential? {
        val credential = authority.identity?.refresh
        authority = authority.loggedOut()
        return credential
    }

    override suspend fun clearAfterAccountSwitch(
        expectedGeneration: Long,
        attempt: LoginAttempt
    ): Boolean = error("Unexpected account switch")

    override suspend fun readPairings(): PairingSnapshot {
        beforePairingRead()
        return PairingSnapshot(authority, items = items)
    }

    override suspend fun updateRenewal(
        expected: IdentitySnapshot,
        replacement: IdentitySnapshot,
        attempt: LoginAttempt
    ): Boolean {
        beforeRenewalUpdate()
        return authority === expected && attempt.commit { authority = replacement }
    }

    override suspend fun reserveEncryption(expected: PairingSnapshot, pairingId: String): Boolean {
        check(authority === expected.authority)
        items =
            items.map {
                if (it.pairingId ==
                    pairingId
                ) {
                    it.copy(encryptions = it.encryptions + 1)
                } else {
                    it
                }
            }
        return true
    }

    override suspend fun accept(
        expectedGeneration: Long,
        identity: SenderIdentity,
        attempt: LoginAttempt
    ): Boolean = authority.generation == expectedGeneration &&
        attempt.commit { authority = IdentitySnapshot(expectedGeneration + 1, identity) }

    override suspend fun reconcile(expected: PairingSnapshot, items: List<RemotePairing>): Boolean =
        error("Unexpected reconciliation")

    override suspend fun select(
        expected: PairingSnapshot,
        pairingId: String,
        enabled: Boolean
    ): Boolean = error("Unexpected preference change")
}

internal fun messageIdentity(
    now: Instant,
    token: String = "initial",
    expiry: Instant = now.plusSeconds(3_600),
    managementExpiry: Instant = expiry,
    senderId: String = "sender"
) = SenderIdentity(
    "account",
    senderId,
    ManagementCredential("management-$token", managementExpiry.toString()),
    UploadCredential("upload-$token", expiry.toString()),
    RefreshCredential("refresh-$token", now.plusSeconds(86_400).toString())
)
