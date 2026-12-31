package com.buddylabs.pinglide.ui.home

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.pairing.HomeState
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.TargetDevice
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import org.junit.Rule
import org.junit.Test

class HomeTemporaryUnavailableScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cachedTargetsShowTemporaryFailureWithoutLoginOrLoading() {
        val state = HomeState(
            targets = listOf(TargetDevice("home", "我的电脑", true, true, Presence.Unknown, null)),
            listed = true,
            refreshing = false,
            listRefreshFailed = false,
            authorization = AuthorizationState.TemporarilyUnavailable
        )
        renderHome { state }

        compose.onNodeWithText("设备状态未更新").assertIsDisplayed()
        compose.onNodeWithText("已有配对仍保留。当前无法确认设备是否在线。").assertIsDisplayed()
        compose.onNodeWithText("我的电脑").assertIsDisplayed()
        compose.onNodeWithText("正在准备转发").assertDoesNotExist()
        compose.onNodeWithText("重新登录").assertDoesNotExist()
        compose.onNodeWithText("添加设备").assertDoesNotExist()
        compose.onNodeWithContentDescription("设备列表，可下拉刷新或按 Enter 刷新")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        compose.onNode(hasScrollAction()).assertIsDisplayed()
    }

    @Test
    fun emptyTargetsShowListUnavailableInsteadOfLoading() {
        val state = mutableStateOf(emptyTemporarilyUnavailable(listed = false))
        renderHome { state.value }

        compose.onNodeWithText("暂时无法获取设备").assertIsDisplayed()
        compose.onNodeWithText("设备列表暂不可用").assertIsDisplayed()
        compose.onNodeWithText("正在准备转发").assertDoesNotExist()
        compose.onNodeWithText("重新登录").assertDoesNotExist()

        compose.runOnIdle { state.value = emptyTemporarilyUnavailable(listed = true) }
        compose.onNodeWithText("设备列表暂不可用").assertIsDisplayed()
        compose.onNodeWithText("正在准备转发").assertDoesNotExist()
        compose.onNodeWithText("添加第一台设备").assertDoesNotExist()
    }

    private fun emptyTemporarilyUnavailable(listed: Boolean) = HomeState(
        listed = listed,
        refreshing = false,
        listRefreshFailed = false,
        authorization = AuthorizationState.TemporarilyUnavailable
    )

    private fun renderHome(state: () -> HomeState) {
        val app = InstrumentationRegistry.getInstrumentation()
            .targetContext.applicationContext as PinGlideApplication
        val home = HomeViewModel(app.ownPairings, app.senderRestoration()) { null }
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        compose.setContent {
            val density = Density(LocalDensity.current.density, 1f)
            CompositionLocalProvider(LocalDensity provides density) {
                LocalizedContent(AppLanguage.SimplifiedChinese) {
                    PinGlideTheme {
                        HomeScreen(
                            state(),
                            smsGranted = true,
                            smsRecovery = SmsRecovery.Idle,
                            home = home,
                            onRestoreSms = {},
                            onAdd = {},
                            onSettings = {}
                        )
                    }
                }
            }
        }
    }
}
