package com.buddylabs.pinglide.domain.identity

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSessionTest {
    @Test
    fun acceptedLoginCompletesBeforeProfileAndPageEntryRefreshesCachedPresentation() = runBlocking {
        withTimeout(5_000) {
            val scope = CoroutineScope(coroutineContext + Job())
            try {
                val store = LogoutRaceStore(IdentitySnapshot())
                val clock = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC)
                val identity = SenderIdentity(
                    "account",
                    "sender",
                    ManagementCredential("management", "2030-01-01T01:00:00Z"),
                    UploadCredential("upload", "2030-01-01T01:00:00Z"),
                    RefreshCredential("refresh", "2030-01-02T00:00:00Z")
                )
                val calls = Channel<CompletableDeferred<AccountPresentation>>(Channel.UNLIMITED)
                lateinit var account: AccountSession
                val renewal = CredentialRenewal(
                    store,
                    { _, _ -> error("Unexpected renewal") },
                    scope,
                    clock,
                    onSessionResumed = { account.refreshSession() }
                )
                account = AccountSession(
                    store,
                    renewal,
                    object : AccountService {
                        override suspend fun profile(
                            identity: SenderIdentity
                        ): AccountPresentation {
                            val response = CompletableDeferred<AccountPresentation>()
                            calls.send(response)
                            return response.await()
                        }

                        override suspend fun logout(credential: RefreshCredential) = Unit
                    },
                    scope
                )
                val login = ExplicitLogin(
                    store,
                    ChallengeAuthorization { error("Unexpected authorization") },
                    LoginService { _, _, _, _ -> identity },
                    renewal,
                    { "Phone" },
                    clock
                )
                login.restore()
                login.login()
                assertEquals(LoginState.FirstDevice, login.state.value)
                val initial = calls.receive()
                assertTrue(account.state.value.loading)
                initial.complete(AccountPresentation("Example"))
                assertEquals("Example", account.state.first { !it.loading }.nickname)

                account.open()
                val refresh = calls.receive()
                assertEquals("Example", account.state.value.nickname)
                refresh.completeExceptionally(AuthorizationCheckException())
                val failure = account.state.first { it.failed }
                assertEquals("Example", failure.nickname)
                assertTrue(failure.failureGeneration != null)
                assertEquals(identity, store.read().identity)

                account.close()
                assertTrue(renewal.resumeSession(renewal.sessionGeneration))
                renewal.recover()
                account.refreshSession()
                val restored = calls.receive()
                assertEquals("Example", account.state.value.nickname)
                restored.completeExceptionally(AuthorizationCheckException())
                val backgroundFailure = account.state.first { it.failed }
                assertEquals("Example", backgroundFailure.nickname)
                assertEquals(
                    backgroundFailure.failureGeneration,
                    account.backgroundFailures.first()
                )

                account.open()
                val outstanding = calls.receive()
                account.logout()
                outstanding.complete(AccountPresentation("Stale"))
                assertNull(account.state.value.presentation)
                assertFalse(account.state.value.established)
                assertEquals(AuthorizationState.LoggedOut, renewal.state.value)
            } finally {
                scope.cancel()
            }
        }
    }
}
