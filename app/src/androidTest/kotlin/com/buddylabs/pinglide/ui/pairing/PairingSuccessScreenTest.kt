package com.buddylabs.pinglide.ui.pairing

import android.content.res.Configuration
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.TestMessageOutcome
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.TestMessageAction
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.runUiTestShell
import com.buddylabs.pinglide.ui.home.PendingTargetTestMessageTest.TestMessageFeedbackEvents
import com.buddylabs.pinglide.ui.home.textTimeoutAccessibility
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PairingSuccessScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var sends = 0
    private var leaves = 0
    private val response = CompletableDeferred<TestMessageOutcome>()
    private var bottom = 0.dp

    @Test
    fun compactEnglishWindowWithLargeFontsCanReachBothActions() {
        render(120.dp)
        heading().performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Send test message").performScrollTo().assertIsDisplayed()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, sends) }
        compose.onNodeWithText(
            "Sending…"
        ).performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        response.complete(TestMessageOutcome("My device", DeliveryResult.Rejected))
        val notice = rejectionNotice().performScrollTo().assertIsDisplayed()
        val noticeBounds = notice.getUnclippedBoundsInRoot()
        assertTrue("Notice top: $noticeBounds", noticeBounds.top >= bottom - 120.dp - 1.dp)
        assertTrue("Notice bottom: $noticeBounds", noticeBounds.bottom <= bottom + 1.dp)
        val send = compose.onNodeWithText("Send test message")
        assertTrue(noticeBounds.bottom <= send.getUnclippedBoundsInRoot().top)
        send.performScrollTo().assertIsDisplayed().assertIsEnabled()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(2, sends) }
        compose.onNodeWithText("Go to Home").performScrollTo().assertIsDisplayed()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, leaves) }
        heading().performScrollTo().assertIsDisplayed()
    }

    @Test
    fun fittingLargeFontWindowKeepsActionsAtBottomDuringTransientFailureFeedback() {
        render(650.dp)
        heading().assertIsDisplayed()
        val send = compose.onNodeWithText("Send test message").assertIsDisplayed()
        val home = compose.onNodeWithText("Go to Home").assertIsDisplayed()
        val sendBounds = send.getUnclippedBoundsInRoot()
        val homeBounds = home.getUnclippedBoundsInRoot()
        assertTrue("Actions must reach the bottom", homeBounds.bottom >= bottom - 12.dp)
        send.performClick()
        compose.onNodeWithText("Sending…").assertIsNotEnabled()
        response.complete(TestMessageOutcome("My device", DeliveryResult.Rejected))
        val notice = rejectionNotice().assertIsDisplayed()
        assertTrue(notice.getUnclippedBoundsInRoot().bottom < sendBounds.top)
        assertEquals(sendBounds, send.assertIsEnabled().getUnclippedBoundsInRoot())
        assertEquals(homeBounds, home.getUnclippedBoundsInRoot())
        compose.mainClock.advanceTimeBy(4_100)
        notice.assertDoesNotExist()
        assertEquals(sendBounds, send.getUnclippedBoundsInRoot())
        assertEquals(homeBounds, home.getUnclippedBoundsInRoot())
    }

    @Test
    fun lightPairingSuccessShowsPendingAndReceived() = verifyChineseFeedback(dark = false)

    @Test
    fun darkPairingSuccessShowsPendingAndReceived() = verifyChineseFeedback(dark = true)

    private fun verifyChineseFeedback(dark: Boolean) {
        val originalMode = runUiTestShell("cmd uimode night").trim().substringAfterLast(' ')
        val mode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        try {
            runUiTestShell("cmd uimode night ${if (dark) "yes" else "no"}")
            compose.waitUntil(5_000) {
                compose.activity.resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK == mode
            }
            verifyPendingAndReceived(dark)
        } finally {
            runUiTestShell("cmd uimode night $originalMode")
        }
    }

    private fun verifyPendingAndReceived(dark: Boolean) {
        render(null, AppLanguage.SimplifiedChinese, fontScale = 1f, dark = dark)
        val suffix = if (dark) "dark" else "light"
        val send = compose.onNodeWithText("发送测试消息").assertIsDisplayed()
        val home = compose.onNodeWithText("进入首页").assertIsDisplayed()
        val activeButton = send.captureToImage().asAndroidBitmap()
        val root = compose.onRoot().captureToImage().asAndroidBitmap()
        val background = Color(root.getPixel(8, root.height / 2))
        val expected = Color(activeButton.getPixel(activeButton.width / 6, activeButton.height / 2))
            .copy(alpha = 0.38f).compositeOver(background)
        send.performClick()
        val pending = compose.onNodeWithText("正在发送…").assertIsNotEnabled()
        val button = pending.captureToImage().asAndroidBitmap()
        val actual = Color(button.getPixel(button.width / 6, button.height / 2))
        assertTrue(
            "Expected faded primary $expected, got $actual",
            listOf(
                abs(expected.red - actual.red),
                abs(expected.green - actual.green),
                abs(expected.blue - actual.blue)
            ).all { it <= 2f / 255f }
        )
        captureSettledUiEvidence("245-pairing-pending-$suffix-zh-1.png", pending)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val events = TestMessageFeedbackEvents("测试消息已发送")
        automation.setOnAccessibilityEventListener(events)
        try {
            response.complete(TestMessageOutcome("我的电脑", DeliveryResult.Received))
            val received = compose.onNode(
                hasText("测试消息已发送") and
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite
                    )
            ).assertIsDisplayed()
            captureSettledUiEvidence("245-pairing-received-$suffix-zh-1.png", received)
            SystemClock.sleep(1_000)
            assertTrue(events.announcementsOrToasts.isEmpty())
        } finally {
            automation.setOnAccessibilityEventListener(null)
        }
        send.assertIsEnabled()
        home.assertIsEnabled()
        compose.runOnIdle { assertEquals(1, sends) }
    }

    private fun heading() = compose.onNode(
        hasText(
            "Pairing complete"
        ) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    )

    private fun rejectionNotice() = compose.onNode(
        hasText("My device: Test message was not sent: delivery was rejected") and
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    )

    private fun render(
        usableHeight: Dp?,
        language: AppLanguage = AppLanguage.English,
        fontScale: Float = 2f,
        dark: Boolean = false
    ) {
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                val night = if (dark) {
                    Configuration.UI_MODE_NIGHT_YES
                } else {
                    Configuration.UI_MODE_NIGHT_NO
                }
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            }
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
                LocalAccessibilityManager provides textTimeoutAccessibility(4_000)
            ) {
                val insets = WindowInsets.safeDrawing.asPaddingValues()
                if (usableHeight != null) bottom = usableHeight + insets.calculateTopPadding()
                val scope = rememberCoroutineScope()
                val action = remember {
                    TestMessageAction(scope) {
                        sends++
                        response.await()
                    }.apply { enter("fixture") }
                }
                val modifier = if (usableHeight == null) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.height(bottom + insets.calculateBottomPadding())
                }
                Box(modifier) {
                    LocalizedContent(language) {
                        PinGlideTheme {
                            PairingSuccessScreen(action) { leaves++ }
                        }
                    }
                }
            }
        }
    }
}
