package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val SWITCH_PREFIX = "switch:"

internal fun File.markLogout(snapshot: IdentitySnapshot, accountSwitch: Boolean = false) {
    require(snapshot.generation > 0)
    val pending = File(parentFile, "$name.new")
    FileOutputStream(pending).use { stream ->
        val prefix = if (accountSwitch) SWITCH_PREFIX else ""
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

private data class LogoutMarker(val generation: Long, val accountSwitch: Boolean)

private fun File.readLogoutMarker(): LogoutMarker? {
    if (!exists()) return null
    val bytes = readBytes()
    if (bytes.contentEquals(byteArrayOf(1))) return LogoutMarker(Long.MAX_VALUE, false)
    val marker = bytes.toString(Charsets.UTF_8)
    val generation = marker.removePrefix(SWITCH_PREFIX).toLong().also { require(it > 0) }
    return LogoutMarker(generation, marker.startsWith(SWITCH_PREFIX))
}

internal fun File.appliesTo(snapshot: IdentitySnapshot): Boolean =
    readLogoutMarker()?.let { snapshot.generation <= it.generation } == true

internal fun File.appliesSwitchTo(snapshot: IdentitySnapshot): Boolean =
    readLogoutMarker()?.let { it.accountSwitch && snapshot.generation <= it.generation } == true
