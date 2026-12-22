package com.buddylabs.pinglide.ui.home

import android.content.res.Configuration
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingService
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.withSystemFontScale
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.pairing.HomeSetup
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import com.buddylabs.pinglide.ui.pairing.pairingTestMessageWithLoginLoss
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class TestMessageLoginLossNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @After
    fun stopFixture() = scope.cancel()

    @Test
    fun lightChineseLoginLoss() = verifyLoginLoss(false, false)

    @Test
    fun darkChineseLoginLoss() = verifyLoginLoss(true, false)

    @Test
    fun lightLargeEnglishLoginLoss() = verifyLoginLoss(false, true)

    @Test
    fun darkLargeEnglishLoginLoss() = verifyLoginLoss(true, true)

    private fun verifyLoginLoss(dark: Boolean, large: Boolean) {
        compose.withSystemFontScale(if (large) 2f else 1f) {
            val language = if (large) AppLanguage.English else AppLanguage.SimplifiedChinese
            val configuration = Configuration(compose.activity.resources.configuration).apply {
                setLocale(if (large) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
            }
            val resources = compose.activity.createConfigurationContext(configuration).resources
            val target = if (large) "My computer" else "我的电脑"
            val now = Instant.now()
            val targets = listOf(
                RemotePairing("home", "receiver-home", target, Presence.Online, now.toString()),
                RemotePairing(
                    "office",
                    "receiver-office",
                    "Office",
                    Presence.Offline,
                    now.toString()
                )
            )
            val store = HomePairingStore(targets, now.plusSeconds(3_600).toString())
            val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
            val service = PairingService { targets }
            val pairings = OwnPairings(store, service, renewal, scope)
            val submitted = ConcurrentLinkedQueue<String>()
            val messages =
                pairingTestMessageWithLoginLoss(store, renewal, submitted, recoverFirst = false)
            val home = HomeViewModel(
                pairings,
                SenderRestoration(
                    store,
                    {
                        error("Unexpected login")
                    },
                    { _, _, _, _ -> error("Unexpected login") },
                    renewal,
                    { "Sender" }
                )
            ) { id -> messages.sendFromHome(id, service) }
            val pairing = idlePairingModel(store, pairings, renewal)
            val suffix = "${if (dark) "dark" else "light"}-${if (large) "en-2" else "zh-1"}"
            try {
                compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
                val owner = compose.activity
                compose.setContent {
                    val config = Configuration(LocalConfiguration.current).apply {
                        val mode = if (dark) {
                            Configuration.UI_MODE_NIGHT_YES
                        } else {
                            Configuration.UI_MODE_NIGHT_NO
                        }
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                    }
                    CompositionLocalProvider(
                        LocalConfiguration provides config,
                        LocalActivityResultRegistryOwner provides owner,
                        LocalAccessibilityManager provides textTimeoutAccessibility(120_000)
                    ) {
                        LocalizedContent(language) {
                            PinGlideTheme {
                                AcceptedNavigation(
                                    HomeSetup, true, {
                                        true
                                    }, LoginState.FirstDevice, home, pairing,
                                    onRestoreSms = {}, onBackground = {}, onNewRegistration = {},
                                    settings = {
                                    }, testMessages = messages, setup = {
                                        error("Unexpected setup")
                                    }
                                )
                            }
                        }
                    }
                }
                compose.waitUntil(5_000) {
                    home.state.value.authorization == AuthorizationState.Ready &&
                        home.state.value.listed
                }
                compose.onNodeWithText(target).performClick()
                val send = compose.onNodeWithText(resources.getString(R.string.pairing_test_send))
                send.assertIsEnabled().performClick()
                val message = resources.getString(R.string.home_test_login_notice)
                compose.waitUntil(5_000) {
                    renewal.state.value == AuthorizationState.LoginRequired &&
                        compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
                }
                val notice = compose.onNodeWithText(message).assertIsDisplayed()
                compose.onAllNodesWithText(message).assertCountEquals(1)
                send.assertIsNotEnabled()
                compose.onNodeWithText(
                    resources.getString(R.string.home_rename)
                ).assertIsNotEnabled()
                compose.onNodeWithText(
                    resources.getString(R.string.home_remove)
                ).assertIsNotEnabled()
                compose.onNode(
                    hasAnyAncestor(
                        SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, target)
                    ) and
                        hasContentDescription(resources.getString(R.string.home_receive, target))
                ).assertIsNotEnabled()
                val accessibleMessage = resources.getString(
                    R.string.pairing_test_target_result,
                    target,
                    message
                )
                val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                compose.waitUntil(5_000) {
                    automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(
                        accessibleMessage
                    )
                        ?.count { it.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE } == 1
                }
                captureSettledUiEvidence("245-review-auth-expired-$suffix.png", notice)
                compose.onNodeWithText(resources.getString(R.string.close)).performClick()
                compose.onNode(
                    hasText(resources.getString(R.string.home_login_action)) and hasClickAction()
                ).assertIsDisplayed().assertIsEnabled()
                send.assertDoesNotExist()
                assertEquals(listOf("home"), submitted.toList())
            } finally {
                home.viewModelScope.cancel()
                pairing.viewModelScope.cancel()
            }
        }
    }

    private fun idlePairingModel(
        store: HomePairingStore,
        pairings: OwnPairings,
        renewal: CredentialRenewal
    ): PairingEntryViewModel {
        val sessions = object : PairingSessionService {
            override suspend fun authorize(token: String, sessionId: String) =
                error("Unexpected pairing")
            override suspend fun cancel(token: String, sessionId: String) =
                error("Unexpected pairing")
            override fun watch(token: String, sessionId: String) = error("Unexpected pairing")
        }
        return PairingEntryViewModel(
            { entryScope ->
                PairingEntry(
                    store,
                    pairings,
                    sessions,
                    { error("Unexpected scan") },
                    renewal,
                    entryScope,
                    activation = PairingActivation(store, pairings, sessions, {
                        error("Unexpected handshake")
                    }, renewal)
                )
            },
            { null }
        )
    }
}
