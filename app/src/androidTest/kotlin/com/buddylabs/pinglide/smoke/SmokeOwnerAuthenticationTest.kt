package com.buddylabs.pinglide.smoke

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.domain.identity.AccountSender
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.RecoveryBinding
import com.buddylabs.pinglide.domain.identity.RevocationStep
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.platform.oidc.OidcAuthorization
import com.buddylabs.pinglide.platform.oidc.OidcBrowserSession
import com.buddylabs.pinglide.platform.oidc.RecordingOidcActivity
import com.buddylabs.pinglide.platform.oidc.oidcFixtureConfiguration
import com.buddylabs.pinglide.ui.home.HomePairingStore
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SmokeOwnerAuthenticationTest {
    @Test
    fun competingRevocationWhileSenderChallengeIsPendingCannotEnterCredentials() =
        rejectCompetingOperation(IdentityPurpose.OwnerAuthentication, "other-device")

    @Test
    fun restorationOfSameSenderCannotEnterOwnerCredentials() =
        rejectCompetingOperation(IdentityPurpose.SenderRestoration, "sender")

    @Test
    fun receiverRecoveryForSameSenderCannotEnterRevocationCredentials() = rejectCompetingOperation(
        IdentityPurpose.OwnerAuthentication,
        "sender",
        RecoveryBinding("account", "sender", "receiver", "session", 1)
    )

    private fun rejectCompetingOperation(
        purpose: IdentityPurpose,
        targetId: String,
        recovery: RecoveryBinding? = null
    ) = runTest {
        var hostId: String? = null
        val authorization = OidcAuthorization(
            fetchDiscovery = { _, callback ->
                callback.onFetchConfigurationCompleted(oidcFixtureConfiguration(), null)
            },
            browser = { request ->
                OidcBrowserSession(
                    Intent(Intent.ACTION_VIEW, request.toUri()).setPackage("com.android.chrome")
                ) {}
            },
            launchHost = { hostId = it },
            exchange = { error("Unexpected token exchange") },
            now = { Instant.parse("2030-01-01T00:00:00Z") },
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val store = HomePairingStore(emptyList(), "2099-01-01T00:00:00Z")
        val renewal = CredentialRenewal(
            store,
            { _, _ -> error("Unexpected renewal") },
            backgroundScope
        )
        val inventory = AccountSenders(
            store,
            renewal,
            { listOf(AccountSender("sender", "Smoke Sender")) },
            backgroundScope
        )
        val challengeRequested = CompletableDeferred<Unit>()
        val challenge = CompletableDeferred<IdentityChallenge>()
        val revocation = SenderRevocation(
            store,
            inventory,
            renewal,
            authorization,
            { _, _, _ -> error("Unexpected revocation") },
            backgroundScope,
            ownerChallenges = { _, target ->
                assertEquals("sender", target)
                challengeRequested.complete(Unit)
                challenge.await()
            }
        )
        renewal.recover()
        inventory.open()
        runCurrent()
        revocation.select(checkNotNull(inventory.select(inventory.state.value, "sender")))
        revocation.confirm()
        val operation = async {
            revocation.verify()
            revocation.state.first { it == null || it.step != RevocationStep.Verifying }
        }
        var enteredCredentials = false
        val driver = async {
            runCatching {
                awaitOwnerSignIn(authorization, "sender", operation) {
                    enteredCredentials = true
                    true
                }
            }
        }
        try {
            runCurrent()
            assertTrue(challengeRequested.isCompleted)
            assertFalse(challenge.isCompleted)
            assertNull(authorization.currentBrowserTransaction())
            val competitor = async {
                authorization.authorize(
                    IdentityChallenge(
                        "other-context",
                        "client",
                        "https://id.example/discovery",
                        "https://id.example",
                        "2030-01-01T00:05:00Z",
                        "nonce",
                        purpose,
                        targetId,
                        recovery
                    )
                )
            }
            try {
                runCurrent()
                lateinit var activity: RecordingOidcActivity
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    activity = RecordingOidcActivity()
                }
                authorization.browserResumed(checkNotNull(hostId), activity)
                val browser = checkNotNull(authorization.currentBrowserTransaction())
                assertTrue(browser.matches("com.android.chrome", "https://id.example/login"))
                advanceTimeBy(250)
                runCurrent()
                assertTrue(driver.isCompleted)
                assertEquals(
                    "Smoke sign-in operation changed",
                    driver.await().exceptionOrNull()?.message
                )
                assertFalse(enteredCredentials)
                assertFalse(competitor.isCompleted)
                assertEquals(RevocationStep.Verifying, revocation.state.value?.step)
            } finally {
                competitor.cancelAndJoin()
            }
        } finally {
            revocation.close()
            inventory.close()
            driver.cancelAndJoin()
            operation.cancelAndJoin()
        }
    }
}
