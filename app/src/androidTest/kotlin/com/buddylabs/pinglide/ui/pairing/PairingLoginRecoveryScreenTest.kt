package com.buddylabs.pinglide.ui.pairing

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.navigation.PairingLoginExpiredScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PairingLoginRecoveryScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onboardingRecoveryMatchesLightTheme() = verifyRecovery(Configuration.UI_MODE_NIGHT_NO)

    @Test
    fun onboardingRecoveryMatchesDarkTheme() = verifyRecovery(Configuration.UI_MODE_NIGHT_YES)

    private fun verifyRecovery(nightMode: Int) {
        val dark = nightMode == Configuration.UI_MODE_NIGHT_YES
        val bars = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge(bars, bars) }
        var retries = 0
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                LocalizedContent(AppLanguage.SimplifiedChinese) {
                    PinGlideTheme { PairingLoginExpiredScreen { retries++ } }
                }
            }
        }
        compose.onNodeWithText("登录状态已失效").assertIsDisplayed()
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("需要重新登录")
        ).assertIsDisplayed()
        compose.onNodeWithText("配对尚未建立。重新登录后，从扫描二维码重新开始。").assertIsDisplayed()
        val retry = compose.onNodeWithText("重新登录").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        captureSettledUiEvidence("239-onboarding-recovery-$nightMode.png", compose.onRoot())
        retry.performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }
}
