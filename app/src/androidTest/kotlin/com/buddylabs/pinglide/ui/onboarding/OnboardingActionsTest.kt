package com.buddylabs.pinglide.ui.onboarding

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutState
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.withSystemFontScale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OnboardingActionsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun loggedOutWelcomeGatesSetupOnLocalPersistence() = assertLogoutWelcome(
        AppLanguage.SimplifiedChinese,
        "开始设置",
        "重新检查",
        "本机转发已停止，但无法保存退出状态。请重试后再关闭应用。",
        ""
    )

    @Test
    fun englishLoggedOutWelcomeKeepsRetryAndSetupReachableAtDoubleFontScale() =
        compose.withSystemFontScale(2f) {
            assertLogoutWelcome(
                AppLanguage.English,
                "Start setup",
                "Check again",
                "Forwarding has stopped, but the logout state could not be saved. " +
                    "Retry before closing the app.",
                "-large"
            )
        }

    private fun assertLogoutWelcome(
        language: AppLanguage,
        startLabel: String,
        retryLabel: String,
        failureText: String,
        evidenceSuffix: String
    ) {
        val logout = mutableStateOf(LogoutState.Pending)
        var starts = 0
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        compose.setContent {
            LocalizedContent(language) {
                PinGlideTheme {
                    WelcomeScreen(
                        onStartSetup = { starts++ },
                        onPrivacy = {},
                        logoutState = logout.value,
                        onRetryLogout = { logout.value = LogoutState.Ready }
                    )
                }
            }
        }
        val start = compose.onNodeWithText(startLabel)
        start.assertIsNotEnabled()
        compose.runOnIdle { logout.value = LogoutState.Failed }
        val message = compose.onNodeWithText(failureText)
        message.assertIsDisplayed()
        captureSettledUiEvidence("logout-storage-failed$evidenceSuffix.png", message)
        start.assertIsNotEnabled()
        compose.onNodeWithText(retryLabel).performClick()
        start.assertIsEnabled()
        captureSettledUiEvidence("logged-out-welcome$evidenceSuffix.png", start)
        start.performClick()
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test
    fun tappingAccountSignInRequestsLogin() {
        var loginRequests = 0
        compose.setContent {
            PinGlideTheme {
                AccountLoginScreen(
                    state = LoginState.Entry,
                    onLogin = { loginRequests++ },
                    onRetryStorage = {},
                    onBack = {}
                )
            }
        }

        compose.onNodeWithText(text(R.string.setup_account_title)).assertExists()
        compose.onNodeWithText(text(R.string.setup_account_description)).assertExists()
        compose.onNodeWithContentDescription(textStep(3)).assertExists()
        captureSettledUiEvidence("setup-login-entry.png", compose.onRoot())
        compose.runOnIdle { assertEquals(0, loginRequests) }
        compose.onNodeWithText(text(R.string.setup_account_sign_in))
            .performScrollTo()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, loginRequests) }
    }

    @Test
    fun signInFailureOffersOnlyRetry() = assertLoginFailure(LoginState.Error, AppLanguage.English)

    @Test
    fun restorationFailureOffersOnlyRetry() =
        assertLoginFailure(LoginState.RestorationError, AppLanguage.SimplifiedChinese)

    @Test
    fun temporaryFailureOffersOnlyRetry() =
        assertLoginFailure(LoginState.Unavailable, AppLanguage.SimplifiedChinese)

    private fun assertLoginFailure(state: LoginState, language: AppLanguage) {
        var loginRequests = 0
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        compose.setContent {
            LocalizedContent(language) {
                PinGlideTheme {
                    AccountLoginScreen(
                        state = state,
                        onLogin = { loginRequests++ },
                        onRetryStorage = { error("Sign-in failure cannot retry storage") },
                        onBack = { error("Authentication failure has no Back action") }
                    )
                }
            }
        }

        val chinese = language == AppLanguage.SimplifiedChinese
        val title = if (chinese) "登录失败" else "Sign-in failed"
        val description = if (chinese) {
            "暂时无法完成登录，请重新登录。"
        } else {
            "Could not complete sign-in right now. Please sign in again."
        }
        val back = if (chinese) "返回" else "Back"
        val retry = if (chinese) "重新登录" else "Sign in again"
        compose.onNodeWithText(title).assertExists()
        compose.onNodeWithText(description).assertExists()
        compose.onNodeWithText(if (chinese) "完成准备" else "Complete setup").assertExists()
        compose.onNodeWithText(back).assertDoesNotExist()
        compose.onNodeWithContentDescription(back).assertDoesNotExist()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        captureSettledUiEvidence("setup-login-${state.name.lowercase()}.png", compose.onRoot())
        compose.onNodeWithText(retry).performScrollTo().performTouchInput {
            click()
        }
        compose.runOnIdle { assertEquals(1, loginRequests) }
    }

    @Test
    fun storageFailureOffersStorageRetryAndBack() {
        var retries = 0
        var backs = 0
        compose.setContent {
            PinGlideTheme {
                AccountLoginScreen(
                    state = LoginState.StorageError,
                    onLogin = { error("Unexpected sign-in") },
                    onRetryStorage = { retries++ },
                    onBack = { backs++ }
                )
            }
        }
        compose.onNodeWithText(text(R.string.setup_identity_unavailable_title)).assertExists()
        compose.onNodeWithText(text(R.string.setup_identity_unavailable_description)).assertExists()
        compose.onAllNodes(hasClickAction()).assertCountEquals(2)
        compose.onNodeWithText(
            text(R.string.setup_check_again)
        ).performScrollTo().performTouchInput {
            click()
        }
        compose.onNodeWithContentDescription(text(R.string.setup_back)).performTouchInput {
            click()
        }
        compose.runOnIdle { assertEquals(listOf(1, 1), listOf(retries, backs)) }
    }

    @Test
    fun smsPermissionCannotBeRequestedAgainWhilePending() {
        val pending = mutableStateOf(false)
        var permissionRequests = 0
        compose.setContent {
            PinGlideTheme {
                SmsPermissionScreen(
                    denied = false,
                    requestPending = pending.value,
                    onRequest = {
                        permissionRequests++
                        pending.value = true
                    },
                    onSettings = { false },
                    onCheckAgain = { false }
                )
            }
        }

        val action = compose.onNodeWithText(text(R.string.setup_allow_sms)).performScrollTo()
        action.performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, permissionRequests) }
        action.assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, permissionRequests) }
    }

    @Test
    fun deniedSmsPermissionShowsRecoveryFeedback() {
        compose.setContent {
            PinGlideTheme {
                SmsPermissionScreen(
                    denied = true,
                    requestPending = false,
                    onRequest = { error("Denied SMS permission must use recovery actions") },
                    onSettings = { false },
                    onCheckAgain = { false }
                )
            }
        }

        compose.onNodeWithText(text(R.string.setup_sms_denied_hint)).assertExists()
        compose.onNodeWithText(text(R.string.setup_open_application_settings))
            .performScrollTo()
            .performTouchInput { click() }
        compose.onNodeWithText(text(R.string.setup_settings_unavailable)).assertExists()
        compose.onNodeWithText(text(R.string.setup_check_again))
            .performScrollTo()
            .performTouchInput { click() }
        compose.onNodeWithText(text(R.string.setup_settings_unavailable)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.setup_sms_still_denied)).assertExists()
    }

    @Test
    fun firstDeviceAnnouncesStepFourAndOffersScanOrSetupLater() {
        val actions = mutableListOf<String>()
        compose.setContent {
            PinGlideTheme {
                FirstDeviceScreen(
                    onLeave = { actions.add("later") },
                    onScan = { actions.add("scan") }
                )
            }
        }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithContentDescription(context.getString(R.string.setup_step, 4))
            .assert(!hasClickAction())
        val backLabel = text(R.string.setup_back)
        compose.onAllNodes(
            hasClickAction() and (hasText(backLabel) or hasContentDescription(backLabel))
        ).assertCountEquals(0)
        compose.onNodeWithText(text(R.string.pairing_scan_title))
            .performScrollTo()
            .performTouchInput { click() }
        compose.onNodeWithText(text(R.string.setup_later))
            .performScrollTo()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("scan", "later"), actions) }
    }

    private fun textStep(step: Int) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(
            R.string.setup_step,
            step
        )

    private fun text(resource: Int) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(resource)
}
