package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderContext
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProtectedIdentityStoreTest {
    private lateinit var directory: File
    private lateinit var protection: RecordingProtection
    private lateinit var store: ProtectedIdentityStore
    private val json = Json { ignoreUnknownKeys = true }
    private val identity = SenderIdentity(
        accountId = "account",
        senderId = "sender",
        management = ManagementCredential("management", "2030-01-01T01:00:00Z"),
        upload = UploadCredential("upload", "2030-01-01T01:00:00Z"),
        refresh = RefreshCredential("refresh", "2030-01-01T01:00:00Z")
    )

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("pinglide-identity-").toFile()
        protection = RecordingProtection()
        store = ProtectedIdentityStore(directory, protection)
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun loggedOutUnreadableKeyIsRepairedWithoutDroppingOwnerOrUsablePairings() = runBlocking {
        assertTrue(store.accept(0, identity, LoginAttempt()))
        var pairings = store.readPairings()
        val usable = OwnPairing("usable", "receiver-1", "Office", key = ByteArray(32) { 1 })
        val unreadable = OwnPairing("unreadable", "receiver-2", "Home", key = ByteArray(32) { 2 })
        assertTrue(store.saveProvisional(pairings, usable.copy(provisionalSessionId = "session-1")))
        pairings = store.readPairings()
        assertTrue(
            store.saveProvisional(pairings, unreadable.copy(provisionalSessionId = "session-2"))
        )
        pairings = store.readPairings()
        assertTrue(
            store.reconcile(
                pairings,
                listOf(
                    RemotePairing(
                        usable.pairingId,
                        usable.receiverId,
                        usable.alias,
                        Presence.Online,
                        ""
                    ),
                    RemotePairing(
                        unreadable.pairingId,
                        unreadable.receiverId,
                        unreadable.alias,
                        Presence.Offline,
                        ""
                    )
                )
            )
        )
        store.logout()
        protection.unreadableAliases += "fake-unreadable"
        protection.unreadablePairingIds += unreadable.pairingId

        val repaired = store.readPairings()

        assertEquals(SenderContext("account", "sender"), repaired.authority.restoration)
        assertEquals(
            setOf(usable.pairingId, unreadable.pairingId),
            repaired.items.map {
                it.pairingId
            }.toSet()
        )
        assertTrue(repaired.items.single { it.pairingId == usable.pairingId }.keyUsable)
        assertFalse(repaired.items.single { it.pairingId == unreadable.pairingId }.enabled)
        assertTrue(repaired.items.single { it.pairingId == unreadable.pairingId }.keyFailed)

        val persisted = protection.lastDocument
        assertEquals("account", persisted["pairingsAccountId"]?.toString()?.trim('"'))
        assertEquals("sender", persisted["pairingsSenderId"]?.toString()?.trim('"'))
    }

    @Test
    fun canceledConcreteCommitLeavesOriginalSnapshotAndRemovesPendingFile() = runBlocking {
        assertTrue(store.accept(0, identity, LoginAttempt()))
        var pairings = store.readPairings()
        val pairing = OwnPairing(
            "retained",
            "receiver",
            "Office",
            key = ByteArray(32) { 3 }
        )
        assertTrue(store.saveProvisional(pairings, pairing.copy(provisionalSessionId = "session")))
        pairings = store.readPairings()
        assertTrue(
            store.reconcile(
                pairings,
                listOf(
                    RemotePairing(
                        pairing.pairingId,
                        pairing.receiverId,
                        pairing.alias,
                        Presence.Online,
                        ""
                    )
                )
            )
        )
        val originalBytes = Files.readAllBytes(File(directory, "identity.snapshot").toPath())
        val attempt = LoginAttempt()
        attempt.cancel()

        assertFalse(
            store.accept(store.read().generation, identity, attempt)
        )

        assertArrayEquals(
            originalBytes,
            Files.readAllBytes(File(directory, "identity.snapshot").toPath())
        )
        assertFalse(File(directory, "identity.snapshot.new").exists())
        val reloaded = ProtectedIdentityStore(directory, RecordingProtection()).readPairings()
        assertEquals(listOf(pairing.pairingId), reloaded.items.map { it.pairingId })
        assertTrue(reloaded.items.single().keyUsable)
    }

    private inner class RecordingProtection : SnapshotProtection() {
        val unreadableAliases = mutableSetOf<String>()
        val unreadablePairingIds = mutableSetOf<String>()
        var lastDocument: JsonObject = JsonObject(emptyMap())
            private set

        override fun seal(
            plaintext: ByteArray,
            existingAlias: String?,
            context: String
        ): ProtectedSnapshot {
            val pairingId = pairingId(context)
            val alias = existingAlias ?: pairingId?.let { "fake-$it" } ?: "fake-identity"
            if (context == "identity") {
                lastDocument = json.decodeFromString(plaintext.toString(Charsets.UTF_8))
            }
            return ProtectedSnapshot(2, alias, ByteArray(12), plaintext.copyOf())
        }

        override fun open(snapshot: ProtectedSnapshot, context: String): ByteArray {
            val pairingId = pairingId(context)
            if (snapshot.keyAlias in unreadableAliases || pairingId in unreadablePairingIds) {
                error("unreadable test key")
            }
            return snapshot.ciphertext.copyOf()
        }

        private fun pairingId(context: String): String? = runCatching {
            json.parseToJsonElement(context).jsonArray[3].jsonPrimitive.content
        }.getOrNull()
    }
}
