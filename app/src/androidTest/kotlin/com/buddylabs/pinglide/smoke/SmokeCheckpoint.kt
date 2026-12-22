package com.buddylabs.pinglide.smoke

import android.content.Context
import android.util.AtomicFile
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import java.io.File
import java.security.KeyStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Test-only encrypted handoff across the real Sender process stop. */
internal class SmokeCheckpoint(context: Context, private val runId: String) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "smoke-checkpoint"))
    private val alias = "pinglide.snapshot.smoke.$runId"
    private val protection = SnapshotProtection(alias)

    fun exists() = file.baseFile.exists()

    fun save(receiver: ReceiverCheckpoint, processId: Int) {
        check(!exists()) { "Smoke checkpoint already exists" }
        val bytes = Json.encodeToString(RestartCheckpoint(receiver, processId)).encodeToByteArray()
        val sealed = try {
            protection.seal(bytes, null, runId)
        } finally {
            bytes.fill(0)
        }
        val output = file.startWrite()
        try {
            output.write(Json.encodeToString(sealed).encodeToByteArray())
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    fun load(): RestartCheckpoint {
        val sealed = Json.decodeFromString<ProtectedSnapshot>(file.readFully().decodeToString())
        check(sealed.keyAlias == alias) { "Smoke checkpoint belongs to another run" }
        val bytes = protection.open(sealed, runId)
        return try {
            Json.decodeFromString<RestartCheckpoint>(bytes.decodeToString())
        } catch (_: IllegalArgumentException) {
            error("Smoke checkpoint could not be decoded")
        } finally {
            bytes.fill(0)
        }
    }

    fun clear() {
        file.delete()
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry(alias)
        }
    }
}

@Serializable
internal class RestartCheckpoint(val receiver: ReceiverCheckpoint, val processId: Int)
