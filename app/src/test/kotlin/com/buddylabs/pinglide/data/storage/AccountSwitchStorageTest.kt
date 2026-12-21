package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.AccountPresentation
import com.buddylabs.pinglide.domain.identity.AccountService
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.AccountSwitchCleanupPendingException
import com.buddylabs.pinglide.domain.identity.AccountSwitchState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutState
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.pairing.OwnPairing
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.platform.crypto.ProtectedSnapshot
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AccountSwitchStorageTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun switchCoordinatorClearsProtectedIdentityAfterServiceConfirmation() = runBlocking {
        val directory = folder.newFolder()
        val protection = TestSnapshotProtection()
        val store = ProtectedIdentityStore(directory, protection)
        val identity = testSenderIdentity("account", "sender", "first")
        assertTrue(store.accept(0, identity, LoginAttempt()))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
            val service = object : AccountService {
                override suspend fun profile(identity: SenderIdentity) = AccountPresentation(null)

                override suspend fun switchAccount(credential: ManagementCredential) {
                    assertEquals("first-management", credential.token)
                    assertEquals("account", store.read().identity?.accountId)
                }

                override suspend fun logout(credential: RefreshCredential): Unit =
                    error("Unexpected logout")
            }
            val account = AccountSession(store, renewal, service, scope)
            account.switchAccount()
            withTimeout(5_000) { account.switchState.first { it == AccountSwitchState.Complete } }
            val after = ProtectedIdentityStore(directory, protection).read()
            assertEquals(RefreshState.LoggedOut, after.refreshState)
            assertNull(after.identity)
            assertNull(after.restoration)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun interruptedConfirmedSwitchRequiresDurableCleanupBeforeRegistrationAfterRestart() =
        runBlocking {
            val directory = folder.newFolder()
            val protection = TestSnapshotProtection()
            val store = ProtectedIdentityStore(directory, protection)
            val identity = testSenderIdentity("account", "sender", "first")
            assertTrue(store.accept(0, identity, LoginAttempt()))
            val key = ByteArray(32) { 7 }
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
                    listOf(
                        RemotePairing("pairing", "receiver", "Office", Presence.Online, "")
                    )
                )
            )
            assertArrayEquals(key, store.readPairings().items.single().key)
            val file = File(directory, "identity.snapshot")
            val previous = store.read()
            val originalBytes = file.readBytes()
            protection.failSeal = true
            assertTrue(
                runCatching {
                    store.clearAfterAccountSwitch(previous.generation, LoginAttempt())
                }.exceptionOrNull() is IdentityStorageException
            )
            val reopened = ProtectedIdentityStore(directory, protection)
            assertTrue(
                runCatching {
                    reopened.read()
                }.exceptionOrNull() is AccountSwitchCleanupPendingException
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val renewal =
                    CredentialRenewal(reopened, { _, _ -> error("Unexpected renewal") }, scope)
                val replacement = testSenderIdentity("other", "new-sender", "second")
                val login = ExplicitLogin(
                    reopened,
                    { error("Unexpected authorization") },
                    { _, retained, _, _ ->
                        assertNull(retained)
                        replacement
                    },
                    renewal,
                    { "Phone" }
                )
                login.restore()
                assertEquals(LoginState.Welcome, login.state.value)
                assertEquals(LogoutState.Failed, renewal.logoutState.value)
                login.beginRegistration()
                assertEquals(LoginState.Welcome, login.state.value)
                assertArrayEquals(originalBytes, file.readBytes())
                assertNull(renewal.logout(reopened).await())
                assertEquals(LogoutState.Failed, renewal.logoutState.value)
                assertArrayEquals(originalBytes, file.readBytes())

                protection.failSeal = false
                assertNull(renewal.logout(reopened).await())
                assertEquals(LogoutState.Ready, renewal.logoutState.value)
                val cleared = Json.decodeFromString<ProtectedSnapshot>(file.readText())
                val document = Json.parseToJsonElement(
                    cleared.ciphertext.toString(Charsets.UTF_8)
                ).jsonObject
                assertEquals(JsonNull, document["identity"])
                assertTrue(document["pairings"]?.jsonArray.orEmpty().isEmpty())
                assertNull(document["pairingsAccountId"])
                assertNull(document["pairingsSenderId"])
                val switched = ProtectedIdentityStore(directory, protection).read()
                assertEquals(previous.generation + 1, switched.generation)
                assertEquals(RefreshState.LoggedOut, switched.refreshState)
                assertNull(switched.identity)
                assertNull(switched.restoration)
                login.beginRegistration()
                assertEquals(LoginState.Entry, login.state.value)
                login.login()
                assertEquals(LoginState.FirstDevice, login.state.value)
                assertEquals("new-sender", reopened.read().identity?.senderId)
                assertTrue(reopened.readPairings().items.isEmpty())
            } finally {
                scope.cancel()
            }
        }
}
