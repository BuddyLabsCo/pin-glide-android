package com.buddylabs.pinglide.ui.pairing

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.identity.AccountState
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import com.buddylabs.pinglide.domain.pairing.PairingEntryState
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.LocalAccountState
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.navigation.PairingLoginExpiredScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PairingLoginRecoveryScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onboardingRecoveryMatchesLightTheme() = verifyRecovery(Configuration.UI_MODE_NIGHT_NO)

    @Test
    fun onboardingRecoveryMatchesDarkTheme() = verifyRecovery(Configuration.UI_MODE_NIGHT_YES)

    @Test
    fun receiverRecoveryFailureMatchesLightTheme() =
        verifyRecovery(Configuration.UI_MODE_NIGHT_NO, failure = true)

    @Test
    fun receiverRecoveryFailureMatchesDarkTheme() =
        verifyRecovery(Configuration.UI_MODE_NIGHT_YES, failure = true)

    @Test
    fun expiredRecoveryEnglishLargeTextLight() =
        verifyRecovery(Configuration.UI_MODE_NIGHT_NO, large = true)

    @Test
    fun expiredRecoveryEnglishLargeTextDark() =
        verifyRecovery(Configuration.UI_MODE_NIGHT_YES, large = true)

    @Test
    fun failedRecoveryEnglishLargeTextLight() =
        verifyRecovery(Configuration.UI_MODE_NIGHT_NO, failure = true, large = true)

    @Test
    fun failedRecoveryEnglishLargeTextDark() =
        verifyRecovery(Configuration.UI_MODE_NIGHT_YES, failure = true, large = true)

    private fun verifyRecovery(nightMode: Int, failure: Boolean = false, large: Boolean = false) {
        val dark = nightMode == Configuration.UI_MODE_NIGHT_YES
        val bars = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge(bars, bars) }
        var retries = 0
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
            }
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, if (large) 2f else 1f),
                LocalAccountState provides AccountState(established = true, loading = false)
            ) {
                LocalizedContent(
                    if (large) AppLanguage.English else AppLanguage.SimplifiedChinese
                ) {
                    PinGlideTheme {
                        if (failure) {
                            PairingFailureScreen(
                                PairingEntryState(
                                    page = PairingEntryPage.Progress,
                                    host = PairingHost.Onboarding,
                                    problem = PairingEntryProblem.Unavailable,
                                    recoveringReceiver = true
                                ),
                                onRetry = { retries++ },
                                onLeave = {}
                            )
                        } else {
                            PairingLoginExpiredScreen { retries++ }
                        }
                    }
                }
            }
        }
        assertVisualState(nightMode, failure, large)
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun assertVisualState(nightMode: Int, failure: Boolean, large: Boolean) {
        val (title, label, copy) = labels(failure, large)
        val heading = compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText(title)
        )
        if (large) heading.performScrollTo()
        heading.assertIsDisplayed()
        compose.onNodeWithText(copy).assertIsDisplayed()
        assertTrue(
            compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion),
                useUnmergedTree = true
            ).fetchSemanticsNodes().isNotEmpty()
        )
        val retry = compose.onNode(
            hasText(label) and androidx.compose.ui.test.hasClickAction()
        )
        if (large && failure) retry.performScrollTo()
        retry.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val stateName = if (failure) "failed" else "expired"
        captureSettledUiEvidence(
            "242-$stateName-$nightMode-${if (large) "en-2" else "zh-1"}.png",
            compose.onRoot()
        )
        retry.performClick()
    }
    private fun labels(failure: Boolean, large: Boolean): Triple<String, String, String> = when {
        failure && large -> Triple(
            "Pairing incomplete",
            "Scan again",
            "The connection was interrupted or confirmation timed out. " +
                "Existing Pairings and keys remain valid, " +
                "and no incomplete Pairing is left behind."
        )

        failure -> Triple(
            "配对未完成",
            "重新扫描",
            "连接中断或确认超时。原来的配对与密钥仍然有效，不会留下半完成的关联。"
        )

        large -> Triple(
            "Sign in again",
            "Sign in again",
            "Pairing has not been established. Sign in again, then scan a new QR code."
        )

        else -> Triple("需要重新登录", "重新登录", "配对尚未建立。重新登录后，从扫描二维码重新开始。")
    }
}
