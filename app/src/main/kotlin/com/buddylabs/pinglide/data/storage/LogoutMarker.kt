package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal fun File.markLogout(snapshot: IdentitySnapshot, accountSwitch: Boolean = false) {
    require(snapshot.generation > 0)
    val pending = File(parentFile, "$name.new")
    FileOutputStream(pending).use { stream ->
        val prefix = if (accountSwitch) "switch:" else ""
        stream.write("$prefix${snapshot.generation}".toByteArray(Charsets.UTF_8))
        stream.fd.sync()
    }
    Files.move(
        pending.toPath(),
        toPath(),
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING
    )
}

internal fun File.appliesTo(snapshot: IdentitySnapshot): Boolean {
    if (!exists()) return false
    val bytes = readBytes()
    val generation = if (bytes.contentEquals(byteArrayOf(1))) {
        Long.MAX_VALUE
    } else {
        bytes.toString(Charsets.UTF_8).removePrefix("switch:").toLong().also { require(it > 0) }
    }
    return snapshot.generation <= generation
}

internal fun File.appliesSwitchTo(snapshot: IdentitySnapshot): Boolean =
    exists() && readText(Charsets.UTF_8).startsWith("switch:") && appliesTo(snapshot)
