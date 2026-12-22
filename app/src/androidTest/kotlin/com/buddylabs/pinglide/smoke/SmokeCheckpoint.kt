package com.buddylabs.pinglide.smoke

import android.content.Context
import android.util.AtomicFile
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import java.io.File
import java.security.KeyStore

/** Test-only encrypted handoff across the real Sender process stop. */
internal class SmokeCheckpoint(context: Context, runId: String) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "smoke-checkpoint"))
    private val alias = "pinglide.snapshot.smoke.$runId"
    private val codec = SmokeCheckpointCodec(SnapshotProtection(alias), alias, runId)

    fun exists() = file.baseFile.exists()

    fun save(checkpoint: RestartCheckpoint) {
        val envelope = codec.encode(checkpoint)
        val output = file.startWrite()
        try {
            output.write(envelope)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    fun load(): RestartCheckpoint = codec.decode(file.readFully())

    fun clear() {
        file.delete()
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry(alias)
        }
    }
}
