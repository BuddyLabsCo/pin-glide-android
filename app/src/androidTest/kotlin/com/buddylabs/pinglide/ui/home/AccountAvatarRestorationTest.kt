package com.buddylabs.pinglide.ui.home

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.identity.AccountPresentation
import com.buddylabs.pinglide.domain.identity.AccountService
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.AuthorizationException
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LoginFailure
import com.buddylabs.pinglide.domain.identity.LoginServiceException
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutStore
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingSession
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.platform.oidc.OIDC_REDIRECT
import com.buddylabs.pinglide.platform.oidc.OidcAuthorization
import com.buddylabs.pinglide.platform.oidc.OidcBrowserSession
import com.buddylabs.pinglide.platform.oidc.RecordingOidcActivity
import com.buddylabs.pinglide.platform.oidc.oidcFixtureConfiguration
import com.buddylabs.pinglide.ui.components.AccountPresentationHost
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.assertAccountFallbackIcon
import com.buddylabs.pinglide.ui.components.assertLargeAccountShadow
import com.buddylabs.pinglide.ui.components.assertSingleNativeToast
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.pairing.HomeSetup
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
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
        val picture = ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.MAGENTA)
                compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            output.toByteArray()
        }
        withFixture(picture) {
            assertPairingRecoveryLayout()
            assertServicePicture("pairing-recovery-known.png")
            click(R.string.pairing_login_action)
            assertServicePicture("home-restoration-known-loading.png")
            cancelBrowser()
            assertServicePicture("home-restoration-cancelled.png")
            click(R.string.pairing_login_action)
            assertServicePicture("home-restoration-retry-loading.png")

            compose.runOnIdle { browser.reject("temporarily_unavailable") }
            awaitState(home, RestorationState.Unavailable)
            assertGeneric("home-restoration-unavailable.png")
            assertTrue(account.state.value.established)
            assertArrayEquals(picture, account.state.value.presentation?.picture)
            val serviceOutage = CompletableDeferred<Unit>()
            compose.runOnIdle { nextServiceOutage = serviceOutage }
            click(R.string.home_login_action)
            assertServicePicture("home-restoration-after-outage.png")
            serviceOutage.complete(Unit)
            awaitState(home, RestorationState.Unavailable)
            assertGeneric("home-restoration-service-unavailable.png")
            assertArrayEquals(picture, account.state.value.presentation?.picture)
            click(R.string.home_login_action)
            assertServicePicture("home-restoration-after-service-outage.png")

            compose.runOnIdle { browser.reject("access_denied") }
            awaitState(home, RestorationState.Error)
            assertGeneric("home-restoration-rejected.png")
            compose.waitUntil(5_000) { !account.state.value.established }
            assertFalse(account.state.value.established)
            assertNull(account.state.value.presentation)
            click(R.string.home_login_action)
            assertGeneric("home-restoration-rejected-retry.png")
            cancelBrowser()
            assertGeneric("pairing-recovery-rejected.png")
        }
    }

    @Test
    fun missingServicePictureUsesApprovedLargePortraitAndShadow() = withFixture(null) {
        assertDefaultPortrait("pairing-recovery-default.png")
        click(R.string.pairing_login_action)
        assertDefaultPortrait("home-restoration-default-loading.png")
        cancelBrowser()
        assertDefaultPortrait("home-restoration-default-cancelled.png")
    }

    private fun withFixture(picture: ByteArray?, scenario: Fixture.() -> Unit) {
        val fixture = Fixture(picture)
        try {
            establishProfile(fixture.account, fixture.renewal, fixture.store)
            compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
            compose.setContent {
                val state by fixture.home.loginRestoration.collectAsState()
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides compose.activity
                ) {
                    LocalizedContent(AppLanguage.SimplifiedChinese) {
                        PinGlideTheme {
                            AccountPresentationHost(
                                fixture.account,
                                LoginState.FirstDevice,
                                state
                            ) {
                                AcceptedNavigation(
                                    fixture.progress, true, { true }, LoginState.FirstDevice,
                                    fixture.home, fixture.pairing, onRestoreSms = {},
                                    onBackground = {}, onNewRegistration = {}, settings = {},
                                    setup = { error("Unexpected setup") }
                                )
                            }
                        }
                    }
                }
            }
            compose.waitUntil(5_000) {
                fixture.home.state.value.authorization == AuthorizationState.LoginRequired
            }
            fixture.scenario()
        } finally {
            fixture.pairing.viewModelScope.cancel()
            fixture.home.viewModelScope.cancel()
            fixture.scope.cancel()
        }
    }

    private inner class Fixture(picture: ByteArray?) {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val store = HomePairingStore(emptyList(), Instant.now().plusSeconds(3600).toString())
        val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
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

                override suspend fun switchAccount(credential: ManagementCredential): Unit =
                    error("Unexpected account switch")

                override suspend fun logout(credential: RefreshCredential): Unit =
                    error("Unexpected logout")
            },
            scope
        )
        val browser = RestorationBrowser()
        var nextServiceOutage: CompletableDeferred<Unit>? = null
        val restoration = SenderRestoration(
            store,
            browser.authorization,
            { _, _, _, authorize ->
                nextServiceOutage?.let { outage ->
                    nextServiceOutage = null
                    outage.await()
                    throw LoginServiceException(LoginFailure.Unavailable)
                }
                authorize(
                    IdentityChallenge(
                        "context",
                        "client",
                        "https://id.example/discovery",
                        "https://id.example",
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
        val pairings = OwnPairings(store, { emptyList() }, renewal, scope)
        val home = HomeViewModel(pairings, restoration) { null }
        val progress = object : SetupProgress by HomeSetup {
            override val state =
                SetupState(started = true, smsCompleted = true, batteryAcknowledged = true)
        }
        private val sessions = object : PairingSessionService {
            override suspend fun authorize(token: String, sessionId: String): PairingSession =
                error("Unexpected Pairing")

            override suspend fun cancel(token: String, sessionId: String) =
                error("Unexpected Pairing")

            override fun watch(token: String, sessionId: String) = error("Unexpected Pairing")
        }
        val pairing = PairingEntryViewModel(
            { entryScope ->
                PairingEntry(
                    store,
                    pairings,
                    sessions,
                    { error("Unexpected scan") },
                    renewal,
                    entryScope,
                    activation = PairingActivation(
                        store,
                        pairings,
                        sessions,
                        { error("Unexpected handshake") },
                        renewal
                    )
                )
            },
            { null }
        )

        fun cancelBrowser() {
            compose.assertSingleNativeToast(localized(R.string.setup_account_cancelled)) {
                compose.runOnIdle { browser.cancel() }
            }
            awaitState(home, RestorationState.Idle)
        }
    }

    private class RestorationBrowser {
        private var current: Pair<String, RecordingOidcActivity>? = null
        val authorization = OidcAuthorization(
            fetchDiscovery = { _, callback ->
                callback.onFetchConfigurationCompleted(oidcFixtureConfiguration(), null)
            },
            browser = { request ->
                OidcBrowserSession(Intent(Intent.ACTION_VIEW, request.toUri())) {}
            },
            launchHost = ::launch,
            exchange = { error("An error callback must not exchange a code") }
        )

        private fun launch(id: String) {
            val activity = RecordingOidcActivity()
            authorization.browserResumed(id, activity)
            current = id to activity
        }

        fun cancel() {
            val (id, activity) = checkNotNull(current)
            authorization.browserClosed(id, activity)
        }

        fun reject(error: String) {
            val (id, activity) = checkNotNull(current)
            val state =
                checkNotNull(activity.launches.single().first.data?.getQueryParameter("state"))
            val callback = "$OIDC_REDIRECT?state=$state&error=$error"
            assertEquals(id, authorization.redirect(callback))
            assertNull(authorization.redirect(callback))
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

    private fun localized(label: Int): String = compose.activity.createConfigurationContext(
        Configuration(compose.activity.resources.configuration).apply {
            setLocale(Locale.SIMPLIFIED_CHINESE)
        }
    ).getString(label)

    private fun click(label: Int) {
        compose.onNodeWithText(localized(label)).performClick()
        compose.waitForIdle()
    }

    private fun assertPairingRecoveryLayout() {
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        val bounds = avatar().getUnclippedBoundsInRoot()
        val expected = (root.top + root.bottom - 16.dp) / 2 - 92.dp
        val center = (bounds.top + bounds.bottom) / 2
        assertTrue(
            "Portrait center $center, expected $expected",
            abs((center - expected).value) <= 3f
        )
        compose.onNodeWithText(localized(R.string.pairing_login_eyebrow)).assertIsDisplayed()
        val label = localized(R.string.pairing_login_action)
        val action = compose.onNodeWithText(label).assertIsDisplayed().assertHeightIsEqualTo(48.dp)
        compose.assertAccountActionIcon(
            action,
            label,
            compose.activity.getColor(R.color.on_primary)
        )
    }

    private fun avatar(): SemanticsNodeInteraction =
        compose.onNodeWithTag("account-avatar", useUnmergedTree = true).assertIsDisplayed()

    private fun assertServicePicture(evidence: String) {
        val avatar = avatar().assertWidthIsEqualTo(92.dp).assertHeightIsEqualTo(92.dp)
        val bitmap = avatar.captureToImage().asAndroidBitmap()
        assertEquals(Color.MAGENTA, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
        assertEquals(Color.MAGENTA, bitmap.getPixel(bitmap.width / 4, bitmap.height / 2))
        compose.assertLargeAccountShadow(avatar, compose.onRoot(), compose.activity)
        captureSettledUiEvidence(evidence, avatar)
    }

    private fun assertDefaultPortrait(evidence: String) {
        val avatar = avatar().assertWidthIsEqualTo(92.dp).assertHeightIsEqualTo(92.dp)
        avatar.assertAccountFallbackIcon(compose.activity)
        compose.assertLargeAccountShadow(avatar, compose.onRoot(), compose.activity)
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
