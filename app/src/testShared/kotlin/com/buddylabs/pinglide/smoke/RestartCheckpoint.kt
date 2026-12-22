package com.buddylabs.pinglide.smoke

import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class RestartCheckpoint(
    val processId: Int,
    val senderId: String? = null,
    val receiver: ReceiverCheckpoint? = null
)

internal class SmokeCheckpointCodec(
    private val protection: SnapshotProtection,
    private val alias: String,
    private val runId: String
) {
    fun encode(checkpoint: RestartCheckpoint): ByteArray {
        val bytes = Json.encodeToString(checkpoint).encodeToByteArray()
        val sealed = try {
            protection.seal(bytes, null, runId)
        } finally {
            bytes.fill(0)
        }
        check(sealed.keyAlias == alias)
        return Json.encodeToString(sealed).encodeToByteArray()
    }

    fun decode(envelope: ByteArray): RestartCheckpoint {
        val sealed = decodeCheckpoint<ProtectedSnapshot>(envelope)
        check(sealed.keyAlias == alias) { "Smoke checkpoint belongs to another run" }
        val bytes = protection.open(sealed, runId)
        return try {
            decodeCheckpoint<RestartCheckpoint>(bytes)
        } finally {
            bytes.fill(0)
        }
    }
}

private inline fun <reified T> decodeCheckpoint(bytes: ByteArray): T = try {
    Json.decodeFromString(bytes.decodeToString())
} catch (_: IllegalArgumentException) {
    error("Smoke checkpoint could not be decoded")
}

/** A marker written while the installation is empty establishes ownership even before login returns. */
internal suspend fun recoverSmokeRun(
    saved: RestartCheckpoint,
    readIdentity: suspend () -> IdentitySnapshot,
    cleanup: suspend (String, ReceiverCheckpoint?) -> Unit
) {
    val snapshot = readIdentity()
    val expected = saved.senderId
    if (expected != null && expected in snapshot.closedSenderIds) return
    val sender = snapshot.identity
    if (sender == null) {
        check(expected == null && saved.receiver == null && snapshot.restoration == null) {
            "Smoke Sender authority is unavailable"
        }
        return
    }
    check(expected == null || expected == sender.senderId) { "Smoke Sender changed" }
    cleanup(sender.senderId, saved.receiver)
}

internal suspend fun <T> withSmokeFailureCleanup(
    cleanup: suspend () -> Unit,
    action: suspend () -> T
): T = try {
    action()
} catch (failure: Throwable) {
    withContext(NonCancellable) {
        runCatching { cleanup() }.exceptionOrNull()?.let(failure::addSuppressed)
    }
    throw failure
}
