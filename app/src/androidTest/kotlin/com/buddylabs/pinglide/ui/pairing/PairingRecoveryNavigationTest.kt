package com.buddylabs.pinglide.ui.pairing

import android.Manifest
import android.content.res.Configuration
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.assertSingleNativeToast
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.withSystemFontScale
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.settings.assertDp
import com.buddylabs.pinglide.ui.settings.textLayout
import java.util.Locale
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PairingRecoveryNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun authorizedOnboardingRetriesSnapshotReadWithoutAnotherLogin() =
        withFixture(PairingRecoveryFixture(failReadAfterRestoration = true)) { fixture ->
            startConsent(fixture)
            fixture.expire()
            compose.onNodeWithText("配对尚未建立。重新登录后，从扫描二维码重新开始。").assertIsDisplayed()
            compose.onNodeWithText("重新登录").performClick()
            compose.onNodeWithText("暂时无法检查配对设备，请重试。").assertIsDisplayed()
            captureSettledUiEvidence("239-recovery-retry.png", compose.onRoot())
            compose.onNodeWithText("重新检查").performClick()
            compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(1, fixture.readFailures)
                assertEquals(1, fixture.logins)
            }
        }

    @Test
    fun restoredFifthTargetPreventsStandaloneScannerFromOpening() =
        withFixture(PairingRecoveryFixture(fullAfterRestoration = true)) { fixture ->
            startConsent(fixture)
            fixture.expire()
            compose.onNodeWithText("需要重新登录").assertIsDisplayed()
            compose.assertSingleNativeToast("最多可配对五台目标设备，请先移除一台。") {
                compose.onNodeWithText("重新登录").performClick()
            }
            compose.onNodeWithText("已满5台").assertIsDisplayed()
            compose.onNodeWithTag("pairing-scanner").assertDoesNotExist()
            compose.runOnIdle { assertEquals(5, fixture.home.state.value.targets.size) }
        }

    @Test
    fun onboardingChecksUncertainActivationAndDisplaysEstablishedPairing() =
        verifyActivationRecovery(activationCommitted = true)

    @Test
    fun onboardingChecksUncertainActivationAndScansFreshWhenUnfinished() =
        verifyActivationRecovery(activationCommitted = false)

    private fun verifyActivationRecovery(activationCommitted: Boolean) =
        withFixture(PairingRecoveryFixture(activationCommitted = activationCommitted)) { fixture ->
            startConsent(fixture)
            compose.onNodeWithText("确认并建立密钥").performClick()
            compose.onNodeWithText("重新登录后，检查当前配对结果。").assertIsDisplayed()
            compose.onNodeWithText("配对尚未建立。重新登录后，从扫描二维码重新开始。")
                .assertDoesNotExist()
            captureSettledUiEvidence("239-onboarding-uncertain.png", compose.onRoot())
            compose.onNodeWithText("重新登录").performClick()
            if (activationCommitted) {
                compose.onNodeWithText("配对完成").assertIsDisplayed()
                compose.onNodeWithTag("pairing-scanner").assertDoesNotExist()
            } else {
                compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
                compose.onNodeWithText("配对完成").assertDoesNotExist()
            }
            compose.runOnIdle { assertEquals(1, fixture.confirmations) }
        }

    @Test
    fun firstDeviceOffersPairLaterAndOnlyHomeOffersRecovery() = verifyPairLater(false)

    @Test
    fun pairLaterSkipsPromptWhenNotificationsGranted() = verifyPairLater(true)

    private fun verifyPairLater(notificationsGranted: Boolean) = withFixture(
        PairingRecoveryFixture(recoveryResult = RecoveryResult.Success),
        notificationsGranted = notificationsGranted
    ) {
        compose.onNodeWithText("恢复接收设备").assertDoesNotExist()
        captureSettledUiEvidence("285-first-device.png", compose.onRoot())
        compose.onNodeWithText("稍后配对").performClick()
        val title = compose.onNodeWithText("开启登录失效提醒")
        if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            title.assertIsDisplayed()
            captureSettledUiEvidence("285-after-skip.png", title)
            compose.onNodeWithText("暂不开启").performClick()
        }
        title.assertDoesNotExist()
        compose.onNodeWithText("恢复接收设备").assertIsDisplayed()
    }

    @Test
    fun successfulReceiverRecoveryOpensFreshScanner() = verifyRecovery(RecoveryResult.Success)

    @Test
    fun expiredReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Expired)

    @Test
    fun mismatchedReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Mismatch)

    @Test
    fun cancelledReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Cancelled)

    @Test
    fun rejectedReceiverRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Rejected)

    @Test
    fun homeFailureDark() = verifyRecovery(RecoveryResult.Rejected, dark = true)

    @Test
    fun homeFailureEnglishLarge() = verifyRecovery(RecoveryResult.Rejected, large = true)

    @Test
    fun homeFailureEnglishLargeDark() =
        verifyRecovery(RecoveryResult.Rejected, dark = true, large = true)

    @Test
    fun uncertainRecoveryOffersRescan() = verifyRecovery(RecoveryResult.Unconfirmed)

    @Test
    fun uncertainRecoveryDark() = verifyRecovery(RecoveryResult.Unconfirmed, dark = true)

    @Test
    fun uncertainRecoveryEnglishLarge() = verifyRecovery(RecoveryResult.Unconfirmed, large = true)

    @Test
    fun uncertainRecoveryEnglishLargeDark() =
        verifyRecovery(RecoveryResult.Unconfirmed, dark = true, large = true)

    @Test
    fun sessionExpiresDuringAuthorizationOffersFreshScan() =
        verifyRecovery(RecoveryResult.SessionExpired)

    @Test
    fun sessionExpiresDuringAuthorizationDark() =
        verifyRecovery(RecoveryResult.SessionExpired, dark = true)

    @Test
    fun sessionExpiresDuringAuthorizationEnglishLarge() =
        verifyRecovery(RecoveryResult.SessionExpired, large = true)

    @Test
    fun sessionExpiresDuringAuthorizationEnglishLargeDark() =
        verifyRecovery(RecoveryResult.SessionExpired, dark = true, large = true)

    @Test
    fun dismissingRecoveryConsentAllowsSameQrWithoutOwnerChallenge() = withFixture(
        PairingRecoveryFixture(recoveryResult = RecoveryResult.Success, homeRecovery = true)
    ) { fixture ->
        startRecovery(fixture, false)
        compose.onNodeWithText(label(R.string.pairing_cancel, false)).performClick()
        startRecovery(fixture, false)
        compose.runOnIdle {
            assertEquals(0, fixture.recoveryChallenges)
            assertEquals(0, fixture.browserCalls)
        }
    }

    @Test
    fun standaloneRecoveryUsesHomeReloginAndRetainsRecoveryIntent() = withFixture(
        PairingRecoveryFixture(recoveryResult = RecoveryResult.Success, homeRecovery = true)
    ) { fixture ->
        startRecovery(fixture, false)
        fixture.expire()
        fun assertExpiredHome() {
            compose.onNodeWithText(
                label(R.string.pairing_login_action, false)
            ).assertIsDisplayed()
            compose.onNodeWithText("Retained").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithContentDescription("设置").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("pairing-scanner").assertDoesNotExist()
        }
        assertExpiredHome()
        captureSettledUiEvidence("242-fix-home-login-expired-light-zh-1.png", compose.onRoot())
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("关闭设置").assertIsDisplayed().performClick()
        fixture.cancelRestoration = true
        val retry = compose.onNodeWithText(label(R.string.pairing_login_action, false))
        compose.assertSingleNativeToast("登录取消") { retry.performClick() }
        assertExpiredHome()
        fixture.cancelRestoration = false
        retry.performClick()
        assertFreshRecoveryConsent(fixture, false, 0)
        compose.runOnIdle { assertEquals(1, fixture.logins) }
    }

    private fun verifyRecovery(
        result: RecoveryResult,
        dark: Boolean = false,
        large: Boolean = false
    ) = withFixture(
        PairingRecoveryFixture(recoveryResult = result, homeRecovery = true),
        dark,
        large
    ) { fixture ->
        if (result == RecoveryResult.Rejected) {
            captureSettledUiEvidence(evidenceName("home", dark, large), compose.onRoot())
        }
        startRecovery(fixture, large, capture = result == RecoveryResult.Rejected, dark = dark)
        compose.runOnIdle { assertEquals(0, fixture.recoveryChallenges) }
        compose.onNodeWithText(label(R.string.pairing_recover_confirm, large)).performClick()
        if (result != RecoveryResult.Success) {
            assertFailureAndRescan(result, dark, large)
        }
        compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
        if (result == RecoveryResult.Success) {
            assertFreshOrdinaryConsent(fixture, large)
        } else {
            assertFreshRecoveryConsent(fixture, large, 1)
        }
        val (claims, reports, browsers) = when (result) {
            RecoveryResult.Success, RecoveryResult.Unconfirmed -> Triple(1, 1, 1)
            RecoveryResult.Rejected, RecoveryResult.SessionExpired -> Triple(1, 0, 1)
            RecoveryResult.Expired, RecoveryResult.Mismatch -> Triple(0, 0, 0)
            RecoveryResult.Cancelled -> Triple(0, 0, 1)
        }
        compose.runOnIdle {
            assertEquals(1, fixture.recoveryChallenges)
            assertEquals(claims, fixture.recoveryClaims)
            assertEquals(reports, fixture.recoveryReports)
            assertEquals(browsers, fixture.browserCalls)
            assertEquals(listOf("Retained"), fixture.home.state.value.targets.map { it.alias })
        }
    }

    private fun assertFreshOrdinaryConsent(fixture: PairingRecoveryFixture, large: Boolean) {
        compose.onNodeWithText(label(R.string.pairing_scan_title, large)).assertIsDisplayed()
        compose.runOnIdle { fixture.pairing.scan("fresh-ordinary-session", "Fresh target") }
        compose.onNodeWithText(label(R.string.pairing_consent_title, large)).assertIsDisplayed()
        compose.onNodeWithText("Fresh target").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.pairing_confirm, large)).assertIsEnabled()
        compose.onNodeWithText(label(R.string.pairing_recover_confirm, large)).assertDoesNotExist()
    }

    private fun startRecovery(
        fixture: PairingRecoveryFixture,
        large: Boolean,
        capture: Boolean = false,
        dark: Boolean = false
    ) {
        val title = label(R.string.pairing_recover_receiver, large)
        compose.onNodeWithText(title).performClick()
        val scanner = compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.receiver_scan_help, large)).assertExists()
        compose.onNode(
            hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        ).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.pairing_cancel, large))
            .assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        if (capture) captureSettledUiEvidence(evidenceName("scanner", dark, large), scanner)
        compose.runOnIdle { fixture.pairing.scan("recovery-session", "Office") }
        assertRecoveryConsent("receiver", large)
        if (capture) {
            captureSettledUiEvidence(
                evidenceName("confirmation", dark, large),
                compose.onNodeWithText(label(R.string.pairing_recover_confirm, large))
            )
        }
    }

    private fun assertRecoveryConsent(receiverId: String, large: Boolean) {
        val title = label(R.string.receiver_confirm_title, large)
        compose.onNode(
            hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        ).assertIsDisplayed()
        val message = label(R.string.pairing_recover_confirm_copy, large)
        compose.onNodeWithText(
            label(R.string.receiver_identifier, large, receiverId)
        ).assertExists()
        val confirm = label(R.string.pairing_recover_confirm, large)
        val cancel = label(R.string.pairing_cancel, large)
        listOf(title, message, confirm, cancel).forEach { text ->
            assertReadableConfirmationText(text, if (large) 2f else 1f)
        }
        compose.onNodeWithText(
            confirm
        ).assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText(
            cancel
        ).assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
    }

    private fun assertReadableConfirmationText(text: String, fontScale: Float) {
        val node = compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
        val layout = compose.textLayout(text)
        assertEquals(fontScale, layout.layoutInput.density.fontScale)
        assertEquals(text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        for (line in 0 until layout.lineCount) {
            assertFalse("Confirmation line $line is ellipsized", layout.isLineEllipsized(line))
            assertTrue(
                "Confirmation line $line extends outside ${layout.size}: $text",
                layout.getLineLeft(line) >= -1f &&
                    layout.getLineRight(line) <= layout.size.width + 1f &&
                    layout.getLineTop(line) >= -1f &&
                    layout.getLineBottom(line) <= layout.size.height + 1f
            )
        }
        val bounds = node.getUnclippedBoundsInRoot()
        val clipped = node.fetchSemanticsNode().boundsInRoot
        with(compose.density) {
            assertDp(
                "Unclipped confirmation text width",
                clipped.width.toDp(),
                bounds.right - bounds.left
            )
            assertDp(
                "Unclipped confirmation text height",
                clipped.height.toDp(),
                bounds.bottom - bounds.top
            )
        }
    }

    private fun assertFreshRecoveryConsent(
        fixture: PairingRecoveryFixture,
        large: Boolean,
        challenges: Int
    ) {
        compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
        compose.runOnIdle { fixture.pairing.scan("fresh-recovery-session", "Office") }
        assertRecoveryConsent("fresh-receiver", large)
        compose.runOnIdle { assertEquals(challenges, fixture.recoveryChallenges) }
    }

    private fun assertFailureAndRescan(result: RecoveryResult, dark: Boolean, large: Boolean) {
        val expired = result == RecoveryResult.SessionExpired
        val title = when (result) {
            RecoveryResult.SessionExpired -> R.string.receiver_expired
            RecoveryResult.Unconfirmed -> R.string.receiver_unconfirmed
            else -> R.string.receiver_failed
        }
        compose.onNodeWithText(label(title, large)).assertIsDisplayed()
        if (!expired) {
            val copy = label(
                if (result == RecoveryResult.Unconfirmed) {
                    R.string.pairing_recovery_unconfirmed_copy
                } else {
                    R.string.receiver_failed_copy
                },
                large
            )
            val message = compose.onNode(
                hasText(copy) and SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite
                )
            )
            if (large) message.performScrollTo()
            message.assertIsDisplayed()
        }
        val retry = compose.onNodeWithText(
            label(
                if (expired) R.string.pairing_rescan else R.string.pairing_failure_retry,
                large
            )
        )
        if (large) retry.performScrollTo()
        retry.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val name = when (result) {
            RecoveryResult.SessionExpired -> "session-expired"
            RecoveryResult.Unconfirmed -> "unconfirmed"
            RecoveryResult.Rejected -> "home-failure"
            else -> null
        }
        if (name != null) captureSettledUiEvidence(evidenceName(name, dark, large), retry)
        retry.performClick()
    }

    private fun evidenceName(state: String, dark: Boolean, large: Boolean) =
        "242-fix-$state-${if (dark) "dark" else "light"}-${if (large) "en-2" else "zh-1"}.png"

    private fun label(id: Int, large: Boolean, vararg args: Any): String {
        val config = Configuration(compose.activity.resources.configuration).apply {
            setLocale(if (large) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
        }
        return compose.activity.createConfigurationContext(config).getString(id, *args)
    }

    private fun startConsent(fixture: PairingRecoveryFixture) {
        val addLabel = if (fixture.fullAfterRestoration) "添加设备" else "扫描二维码"
        compose.onNodeWithText(addLabel).performClick()
        compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
        compose.runOnIdle { fixture.pairing.scan("session", "Office") }
        compose.onNodeWithText("确认配对").assertIsDisplayed()
    }

    private fun withFixture(
        fixture: PairingRecoveryFixture,
        dark: Boolean = false,
        large: Boolean = false,
        notificationsGranted: Boolean = false,
        verify: (PairingRecoveryFixture) -> Unit
    ) = compose.withSystemFontScale(if (large) 2f else 1f) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            Manifest.permission.CAMERA
        )
        val bars = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge(bars, bars) }
        try {
            compose.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides compose.activity
                ) {
                    RecoveryNavigationContent(fixture, dark, large, notificationsGranted)
                }
            }
            compose.waitUntil(5_000) { fixture.home.state.value.listed }
            verify(fixture)
        } finally {
            fixture.pairing.viewModelScope.cancel()
            fixture.home.viewModelScope.cancel()
            fixture.scope.cancel()
        }
    }
}

@Composable
private fun RecoveryNavigationContent(
    fixture: PairingRecoveryFixture,
    dark: Boolean,
    large: Boolean,
    notificationsGranted: Boolean
) {
    val language = if (large) AppLanguage.English else AppLanguage.SimplifiedChinese
    val nightMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    val configuration = Configuration(LocalConfiguration.current).apply {
        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
    }
    CompositionLocalProvider(LocalConfiguration provides configuration) {
        LocalizedContent(language) {
            PairingTestTheme(notificationsGranted) {
                AcceptedNavigation(
                    fixture.progress,
                    true,
                    { true },
                    LoginState.FirstDevice,
                    fixture.home,
                    fixture.pairing,
                    onRestoreSms = {},
                    onBackground = {},
                    onNewRegistration = {},
                    settings = { close -> SettingsPlaceholder(close) },
                    setup = { error("Unexpected setup") }
                )
            }
        }
    }
}

@Composable
private fun SettingsPlaceholder(close: () -> Unit) {
    TextButton(onClick = close) { Text("关闭设置") }
}
