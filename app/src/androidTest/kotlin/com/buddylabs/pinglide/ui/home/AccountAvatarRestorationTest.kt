package com.buddylabs.pinglide.ui.home

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.domain.identity.AccountPresentation
import com.buddylabs.pinglide.domain.identity.AccountService
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LoginFailure
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutStore
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.AccountPresentationHost
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.assertApprovedAccountPortrait
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.navigation.PairingLoginRecovery
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AccountAvatarRestorationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun knownAvatarSurvivesTemporaryFailuresAndCancellationButRejectedLoginClearsIt() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val store = HomePairingStore(emptyList(), Instant.now().plusSeconds(3600).toString())
        val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
        val picture = ByteArrayOutputStream().use { output ->
            BitmapFactory.decodeResource(
                compose.activity.resources,
                R.drawable.account_default_avatar
            )
                .compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }
        val account = AccountSession(
            object : LogoutStore {
                override suspend fun logout(): RefreshCredential? = error("Unexpected logout")

                override suspend fun clearAfterAccountSwitch(
                    expectedGeneration: Long,
                    attempt: LoginAttempt
                ): Boolean = error("Unexpected account switch")
            },
            renewal,
            object : AccountService {
                override suspend fun profile(identity: SenderIdentity) =
                    AccountPresentation("Example", picture)

                override suspend fun logout(credential: RefreshCredential): Unit =
                    error("Unexpected logout")
            },
            scope
        )
        val responses = Channel<Exception>(Channel.UNLIMITED)
        val restoration = SenderRestoration(
            store,
            { throw responses.receive() },
            { _, _, _, authorize ->
                authorize(
                    IdentityChallenge(
                        "context",
                        "client",
                        "https://example.invalid/discovery",
                        "https://example.invalid",
                        Instant.now().plusSeconds(60).toString(),
                        "nonce",
                        IdentityPurpose.SenderRestoration,
                        "sender"
                    )
                )
                error("Unexpected successful authorization")
            },
            renewal,
            { "Test Sender" }
        )
        val app = compose.activity.application as PinGlideApplication
        val home = HomeViewModel(app.ownPairings, restoration) { null }
        try {
            establishProfile(account, renewal, store)
            compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
            compose.setContent {
                val state by home.loginRestoration.collectAsState()
                LocalizedContent(AppLanguage.SimplifiedChinese) {
                    PinGlideTheme {
                        AccountPresentationHost(account, LoginState.FirstDevice, state) {
                            PairingLoginRecovery(home, onBackground = {})
                        }
                    }
                }
            }
            assertPortrait("pairing-recovery-known.png")
            click(R.string.pairing_login_action)
            assertPortrait("home-restoration-known-loading.png")
            click(R.string.setup_cancel)
            assertPortrait("home-restoration-cancelled.png")
            click(R.string.home_login_action)
            assertPortrait("home-restoration-retry-loading.png")

            responses.trySend(
                IdentityAuthorizationException(IdentityAuthorizationFailure.Unavailable)
            )
                .getOrThrow()
            awaitState(home, RestorationState.Unavailable)
            assertGeneric("home-restoration-unavailable.png")
            assertTrue(account.state.value.established)
            assertArrayEquals(picture, account.state.value.presentation?.picture)
            click(R.string.home_login_action)
            assertPortrait("home-restoration-after-outage.png")

            responses.trySend(LoginServiceException(LoginFailure.Unavailable)).getOrThrow()
            awaitState(home, RestorationState.Unavailable)
            assertGeneric("home-restoration-service-unavailable.png")
            assertArrayEquals(picture, account.state.value.presentation?.picture)
            click(R.string.home_login_action)
            assertPortrait("home-restoration-after-service-outage.png")

            responses.trySend(IdentityAuthorizationException()).getOrThrow()
            awaitState(home, RestorationState.Error)
            assertGeneric("home-restoration-rejected.png")
            compose.waitUntil(5_000) { !account.state.value.established }
            assertFalse(account.state.value.established)
            assertNull(account.state.value.presentation)
            click(R.string.home_login_action)
            assertGeneric("home-restoration-rejected-retry.png")
            compose.onNodeWithContentDescription("返回").performClick()
            awaitState(home, RestorationState.Idle)
            assertGeneric("pairing-recovery-rejected.png")
        } finally {
            home.viewModelScope.cancel()
            scope.cancel()
            responses.close()
        }
    }

    private fun establishProfile(
        account: AccountSession,
        renewal: CredentialRenewal,
        store: HomePairingStore
    ) = runBlocking {
        withTimeout(5_000) {
            renewal.recover()
            account.refreshSession()
            assertEquals("Example", account.state.first { !it.loading }.nickname)
            try {
                renewal.rejectAccess(
                    checkNotNull(store.read().identity),
                    RefreshState.LoginRequired
                )
            } catch (failure: AuthorizationException) {
                assertEquals(AuthorizationState.LoginRequired, failure.outcome)
            }
        }
    }

    private fun awaitState(home: HomeViewModel, state: RestorationState) {
        compose.waitUntil(5_000) { home.loginRestoration.value == state }
    }

    private fun click(label: Int) {
        val localized = compose.activity.createConfigurationContext(
            Configuration(compose.activity.resources.configuration).apply {
                setLocale(Locale.SIMPLIFIED_CHINESE)
            }
        )
        compose.onNodeWithText(localized.getString(label)).performClick()
        compose.waitForIdle()
    }

    private fun avatar(): SemanticsNodeInteraction =
        compose.onNodeWithTag("account-avatar", useUnmergedTree = true).assertIsDisplayed()

    private fun assertPortrait(evidence: String) {
        val avatar = avatar().assertWidthIsEqualTo(92.dp).assertHeightIsEqualTo(92.dp)
        avatar.assertApprovedAccountPortrait(compose.activity)
        captureSettledUiEvidence(evidence, avatar)
    }

    private fun assertGeneric(evidence: String) {
        val avatar = avatar().assertWidthIsEqualTo(54.dp).assertHeightIsEqualTo(54.dp)
        val bitmap = avatar.captureToImage().asAndroidBitmap()
        val tint = compose.activity.getColor(R.color.on_primary_container)
        assertEquals(tint, bitmap.getPixel(bitmap.width * 5 / 24, bitmap.height / 2))
        assertTrue(bitmap.getPixel(bitmap.width / 2, bitmap.height * 9 / 24) != tint)
        assertTrue(bitmap.getPixel(bitmap.width / 2, bitmap.height * 17 / 24) != tint)
        captureSettledUiEvidence(evidence, avatar)
    }
}
