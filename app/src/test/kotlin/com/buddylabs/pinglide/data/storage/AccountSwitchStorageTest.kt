package com.buddylabs.pinglide.data.storage

import com.buddylabs.pinglide.domain.identity.AccountPresentation
import com.buddylabs.pinglide.domain.identity.AccountService
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.AccountSwitchState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityStorageException
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun interruptedConfirmedSwitchCannotRestoreOldAccountAfterRestart() = runBlocking {
        val directory = folder.newFolder()
        val protection = TestSnapshotProtection()
        val store = ProtectedIdentityStore(directory, protection)
        fun reopened() = ProtectedIdentityStore(directory, protection)
        val identity = testSenderIdentity("account", "sender", "first")
        assertTrue(store.accept(0, identity, LoginAttempt()))
        val previous = store.read()
        protection.failSeal = true
        assertTrue(
            runCatching {
                store.clearAfterAccountSwitch(previous.generation, LoginAttempt())
            }.exceptionOrNull() is IdentityStorageException
        )
        val switched = reopened().read()
        assertNull(switched.identity)
        assertNull(switched.restoration)
        assertEquals(RefreshState.LoggedOut, switched.refreshState)
        protection.failSeal = false
        val cancelled = LoginAttempt().also { it.cancel() }
        val replacement = testSenderIdentity("other", "new-sender", "second")
        assertFalse(reopened().accept(switched.generation, replacement, cancelled))
        assertNull(reopened().read().restoration)
        assertTrue(reopened().clearAfterAccountSwitch(switched.generation, LoginAttempt()))
        assertTrue(reopened().accept(switched.generation, replacement, LoginAttempt()))
        assertTrue(reopened().readPairings().items.isEmpty())
    }
}
