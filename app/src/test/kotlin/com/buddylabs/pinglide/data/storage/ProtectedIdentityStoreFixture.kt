package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun testSenderIdentity(account: String, sender: String, token: String): SenderIdentity {
    val expiry = "2099-01-01T00:00:00Z"
    return SenderIdentity(
        account,
        sender,
        ManagementCredential("$token-management", expiry),
        UploadCredential("$token-upload", expiry),
        RefreshCredential("$token-refresh", expiry)
    )
}

internal class TestSnapshotProtection : SnapshotProtection() {
    var failSeal = false
    var failPairingSeal = false
    var failOpen = false
    var document = JsonObject(emptyMap())
        private set

    override fun seal(
        plaintext: ByteArray,
        existingAlias: String?,
        context: String
    ): ProtectedSnapshot {
        check(!failSeal || context != "identity")
        check(!failPairingSeal || context == "identity")
        if (context == "identity") {
            document = Json.parseToJsonElement(plaintext.toString(Charsets.UTF_8)).jsonObject
        }
        return ProtectedSnapshot(
            2,
            existingAlias ?: "test-key",
            ByteArray(12),
            plaintext.copyOf()
        )
    }

    override fun open(snapshot: ProtectedSnapshot, context: String): ByteArray {
        check(!failOpen || context != "identity")
        return snapshot.ciphertext.copyOf()
    }
}
