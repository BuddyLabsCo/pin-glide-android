package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RenewalOperation
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.identity.SenderContext
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProtectedIdentityStoreTest {
    private lateinit var directory: File
    private lateinit var protection: TestProtection
    private lateinit var store: ProtectedIdentityStore
    private val file get() = File(directory, "identity.snapshot")
    private val identity = identity("account", "sender", "first")
    private val key = ByteArray(32) { 7 }

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("pinglide-identity-").toFile()
        protection = TestProtection()
        store = ProtectedIdentityStore(directory, protection)
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun logoutRetainsPairingsForVerifiedRestorationAndRejectsOldWrites() = runBlocking {
        seedPairing()
        val before = store.readPairings()
        assertEquals("first-refresh", store.logout()?.token)
        val loggedOut = reopened().read()
        assertEquals(before.authority.generation + 1, loggedOut.generation)
        assertEquals(RefreshState.LoggedOut, loggedOut.refreshState)
        assertEquals(SenderContext("account", "sender"), loggedOut.restoration)
        assertNull(loggedOut.identity)
        assertNull(loggedOut.renewal)
        assertTrue(reopened().readPairings().items.isEmpty())
        assertFalse(protection.document.toString().contains("first-"))

        assertFalse(store.select(before, "pairing", true))
        assertFalse(store.accept(before.authority.generation, identity, LoginAttempt()))
        assertFalse(
            store.accept(
                loggedOut.generation,
                identity("other", "new-sender", "other"),
                LoginAttempt()
            )
        )
        val restored = identity("account", "sender", "new")
        assertTrue(reopened().accept(loggedOut.generation, restored, LoginAttempt()))

        val after = reopened().readPairings()
        assertEquals(loggedOut.generation + 1, after.authority.generation)
        assertEquals("new-management", after.authority.identity?.management?.token)
        assertNull(after.authority.restoration)
        val pairing = after.items.single()
        assertEquals("Office", pairing.alias)
        assertFalse(pairing.enabled)
        assertArrayEquals(key, pairing.key)
        assertFalse(store.select(before, "pairing", true))
    }

    @Test
    fun confirmedSwitchClearsOldContextAndRejectsStaleCommits() = runBlocking {
        seedPairing()
        val before = store.readPairings()
        val original = file.readBytes()
        val cancelled = LoginAttempt().also { it.cancel() }
        assertFalse(store.clearAfterAccountSwitch(before.authority.generation, cancelled))
        assertArrayEquals(original, file.readBytes())
        assertFalse(store.clearAfterAccountSwitch(before.authority.generation - 1, LoginAttempt()))
        assertTrue(store.clearAfterAccountSwitch(before.authority.generation, LoginAttempt()))

        val switched = reopened().read()
        assertEquals(RefreshState.LoggedOut, switched.refreshState)
        assertNull(switched.identity)
        assertNull(switched.restoration)
        assertEquals(before.authority.generation + 1, switched.generation)
        assertFalse(store.accept(before.authority.generation, identity, LoginAttempt()))
        val replacement = identity("other", "other-sender", "second")
        assertTrue(store.accept(switched.generation, replacement, LoginAttempt()))
        assertTrue(reopened().readPairings().items.isEmpty())
        assertFalse(store.select(before, "pairing", true))
        assertFalse(protection.document.toString().contains("first-"))
        assertEquals("other", reopened().read().identity?.accountId)
    }

    @Test
    fun renewalAndRevocationAdvanceAuthorityAndRejectObsoleteSnapshots() = runBlocking {
        seedPairing()
        val before = store.read()
        val operation = RenewalOperation(
            "operation",
            0,
            before.generation,
            "2026-01-01T00:00:00Z",
            identity.refresh.expiresAt
        )
        val pending = before.copy(renewal = operation)
        assertTrue(store.updateRenewal(before, pending))
        val renewed = pending.copy(
            generation = before.generation + 1,
            identity = identity("account", "sender", "renewed"),
            renewal = null
        )
        assertTrue(store.updateRenewal(pending, renewed))
        assertFalse(store.updateRenewal(pending, renewed))
        assertArrayEquals(key, reopened().readPairings().items.single().key)
        val closed = IdentitySnapshot(
            generation = renewed.generation + 1,
            refreshState = RefreshState.RegistrationRevoked,
            closedSenderIds = setOf("sender")
        )
        assertTrue(store.updateRenewal(reopened().read(), closed))
        assertEquals(closed, reopened().read())
        assertFalse(store.accept(renewed.generation, identity, LoginAttempt()))
        assertTrue(reopened().readPairings().items.isEmpty())
    }

    @Test
    fun cancelledCommitPreservesSnapshotAndRemovesPendingFile() = runBlocking {
        seedPairing()
        val original = file.readBytes()
        val attempt = LoginAttempt().also { it.cancel() }
        assertFalse(store.accept(store.read().generation, identity, attempt))
        assertArrayEquals(original, file.readBytes())
        assertFalse(File(directory, "identity.snapshot.new").exists())
        assertArrayEquals(key, reopened().readPairings().items.single().key)
    }

    @Test
    fun sameSenderRestorationInvalidatesOldSessionAndPreservesPairing() = runBlocking {
        seedPairing()
        val before = store.read()
        assertTrue(
            store.updateRenewal(before, before.copy(refreshState = RefreshState.LoginRequired))
        )
        val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, this)
        val restoration = SenderRestoration(
            store,
            { error("Unexpected authorization") },
            { _, senderId, _ ->
                assertEquals("sender", senderId)
                identity("account", "sender", "restored")
            },
            renewal,
            { "Phone" }
        )
        val oldSession = renewal.sessionGeneration
        restoration.restore()

        assertEquals(RestorationState.Restored, restoration.state.value)
        assertFalse(renewal.isSessionCurrent(oldSession))
        assertEquals(before.generation + 1, reopened().read().generation)
        val pairing = reopened().readPairings().items.single()
        assertArrayEquals(key, pairing.key)
        assertFalse(pairing.enabled)
    }

    @Test
    fun failedProtectionPreservesOriginalAndLogoutMarkerPreventsResurrection() = runBlocking {
        seedPairing()
        val original = file.readBytes()
        protection.failSeal = true
        assertTrue(runCatching { store.logout() }.exceptionOrNull() is IdentityStorageException)
        assertArrayEquals(original, file.readBytes())
        assertEquals(RefreshState.LoggedOut, reopened().read().refreshState)
        protection.failSeal = false
        val loggedOut = reopened().read()
        assertTrue(reopened().accept(loggedOut.generation, identity, LoginAttempt()))
        assertArrayEquals(key, reopened().readPairings().items.single().key)
    }

    @Test
    fun unreadableAndFutureSnapshotsAreNeverOverwritten() = runBlocking {
        seedPairing()
        val original = file.readBytes()
        protection.failOpen = true
        assertUnreadablePreserved(original)
        protection.failOpen = false

        val future = JsonObject(protection.document + ("version" to JsonPrimitive(99)))
        file.writeText(
            Json.encodeToString(protection.seal(future.toString().toByteArray(), null, "identity"))
        )
        assertUnreadablePreserved(file.readBytes())

        file.writeText("corrupt snapshot")
        assertUnreadablePreserved(file.readBytes())
    }

    @Test
    fun failedMigrationPreservesOriginalProtectedSnapshot() = runBlocking {
        seedPairing()
        val legacy = JsonObject(protection.document + ("version" to JsonPrimitive(2)))
        file.writeText(
            Json.encodeToString(protection.seal(legacy.toString().toByteArray(), null, "identity"))
        )
        val original = file.readBytes()
        protection.failSeal = true
        assertUnreadablePreserved(original)
        protection.failSeal = false
        assertArrayEquals(key, reopened().readPairings().items.single().key)
    }

    private suspend fun assertUnreadablePreserved(original: ByteArray) {
        assertTrue(runCatching { reopened().read() }.exceptionOrNull() is IdentityStorageException)
        assertTrue(
            runCatching {
                reopened().logout()
            }.exceptionOrNull() is IdentityStorageException
        )
        assertTrue(
            runCatching { reopened().accept(1, identity, LoginAttempt()) }.exceptionOrNull()
                is IdentityStorageException
        )
        assertArrayEquals(original, file.readBytes())
    }

    private suspend fun seedPairing() {
        assertTrue(store.accept(0, identity, LoginAttempt()))
        assertTrue(
            store.saveProvisional(
                store.readPairings(),
                OwnPairing(
                    "pairing",
                    "receiver",
                    "Office",
                    key = key,
                    provisionalSessionId = "session"
                )
            )
        )
        assertTrue(
            store.reconcile(
                store.readPairings(),
                listOf(RemotePairing("pairing", "receiver", "Office", Presence.Online, ""))
            )
        )
        assertTrue(store.select(store.readPairings(), "pairing", false))
    }

    private fun reopened() = ProtectedIdentityStore(directory, protection)

    private fun identity(account: String, sender: String, token: String): SenderIdentity {
        val expiry = "2099-01-01T00:00:00Z"
        return SenderIdentity(
            account,
            sender,
            ManagementCredential("$token-management", expiry),
            UploadCredential("$token-upload", expiry),
            RefreshCredential("$token-refresh", expiry)
        )
    }

    private class TestProtection : SnapshotProtection() {
        var failSeal = false
        var failOpen = false
        var document = JsonObject(emptyMap())
            private set

        override fun seal(
            plaintext: ByteArray,
            existingAlias: String?,
            context: String
        ): ProtectedSnapshot {
            check(!failSeal || context != "identity")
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
}
