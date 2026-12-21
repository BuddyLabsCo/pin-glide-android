package com.buddylabs.pinglide.ui.home

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationException
import com.buddylabs.pinglide.domain.identity.IdentityAuthorizationFailure
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingQr
import com.buddylabs.pinglide.domain.pairing.PairingSession
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.RemotePairing
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.assertSingleNativeToast
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.pairing.HomeSetup
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class HomeLoginScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun configureWindow() {
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
    }

    @Test
    fun unavailableRestorationShowsPairingRetentionAndRetryInSimplifiedChinese() {
        verifyUnavailableRestoration(
            AppLanguage.SimplifiedChinese,
            "暂时无法登录",
            "网络或服务暂时不可用。原有配对仍保留，请稍后重新登录。",
            "重新登录"
        )
    }

    @Test
    fun unavailableRestorationShowsPairingRetentionAndRetryInEnglish() {
        verifyUnavailableRestoration(
            AppLanguage.English,
            "Unable to sign in right now",
            "The network or service is temporarily unavailable. " +
                "Your existing Pairings are retained. Try signing in again later.",
            "Sign in again"
        )
    }

    private fun verifyUnavailableRestoration(
        language: AppLanguage,
        title: String,
        approvedCopy: String,
        retryLabel: String
    ) {
        var retries = 0
        compose.setContent {
            LocalizedContent(language) {
                PinGlideTheme {
                    HomeLoginScreen(
                        state = RestorationState.Unavailable,
                        onRetry = { retries++ },
                        onBack = { error("Retry must stay in the restoration flow") }
                    )
                }
            }
        }

        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(approvedCopy).assertIsDisplayed()
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        ).assertDoesNotExist()
        val action = compose.onNodeWithText(retryLabel)
        action.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.assertAccountActionIcon(action, retryLabel, context.getColor(R.color.on_primary))
        captureSettledUiEvidence("239-unavailable-${language.name}.png", compose.onRoot())
        action.performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun mismatchedAccountShowsOriginalAccountGuidanceAndRetriesAuthorization() {
        verifyMismatch(
            AppLanguage.SimplifiedChinese,
            "无法恢复当前设备",
            "本次登录无法恢复当前设备的原注册。若要切换账户，请返回设置操作。",
            "重新登录",
            "返回"
        )
    }

    @Test
    fun mismatchedAccountShowsOriginalAccountGuidanceInEnglish() {
        verifyMismatch(
            AppLanguage.English,
            "Unable to restore this device",
            "This sign-in cannot restore this device’s original registration. To switch accounts, return to Settings.",
            "Sign in again",
            "Back"
        )
    }

    private fun verifyMismatch(
        language: AppLanguage,
        title: String,
        copy: String,
        retryLabel: String,
        back: String
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = checkNotNull(context.applicationContext as? PinGlideApplication)
        val renewalScope = CoroutineScope(Dispatchers.Main)
        var authorizations = 0
        val restoration = SenderRestoration(
            store = LoginRequiredStore,
            authorization = { "id-token-${++authorizations}" },
            service = { _, _, _, authorize ->
                authorize(restorationChallenge())
                LoginRequiredStore.identity("other-account")
            },
            renewal = CredentialRenewal(
                LoginRequiredStore,
                { _, _ -> error("Restoration requires OIDC authentication") },
                renewalScope
            ),
            deviceName = { "Test Sender" }
        )
        val home = HomeViewModel(app.ownPairings, restoration) { null }
        try {
            compose.setContent {
                val state by home.loginRestoration.collectAsState()
                LaunchedEffect(Unit) { home.restoreLogin() }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    LocalizedContent(language) {
                        PinGlideTheme {
                            HomeLoginScreen(
                                state,
                                home::restoreLogin,
                                home::leaveLogin
                            )
                        }
                    }
                }
            }

            val heading = compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
                    hasText(title)
            )
            heading.assertIsDisplayed()
            compose.onNodeWithTag("account-avatar", useUnmergedTree = true)
                .assertWidthIsEqualTo(54.dp).assertHeightIsEqualTo(54.dp)
            compose.onNodeWithText(copy).assertIsDisplayed()
            val retry = compose.onNodeWithText(retryLabel).assertIsDisplayed()
            compose.assertAccountActionIcon(retry, retryLabel, context.getColor(R.color.on_primary))
            captureSettledUiEvidence("239-mismatch-${language.name}.png", compose.onRoot())
            retry.assertHeightIsEqualTo(48.dp).performClick()
            heading.assertIsDisplayed()
            compose.runOnIdle { assertEquals(2, authorizations) }
            compose.onNodeWithContentDescription(back).performClick()
            compose.runOnIdle { assertEquals(RestorationState.Idle, home.loginRestoration.value) }
        } finally {
            home.viewModelScope.cancel()
            renewalScope.cancel()
        }
    }

    @Test
    fun pendingRestorationShowsProgressAndReportsBrowserCancellation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = checkNotNull(context.applicationContext as? PinGlideApplication)
        val browserResult = CompletableDeferred<Unit>()
        val waitingForBrowser = CompletableDeferred<Unit>()
        val renewalScope = CoroutineScope(Dispatchers.Main)
        val restoration = SenderRestoration(
            store = LoginRequiredStore,
            authorization = {
                waitingForBrowser.complete(Unit)
                browserResult.await()
                throw IdentityAuthorizationException(IdentityAuthorizationFailure.Cancelled)
            },
            service = { _, _, _, authorize ->
                authorize(restorationChallenge())
                error("Authorization is still pending")
            },
            renewal = CredentialRenewal(
                LoginRequiredStore,
                { _, _ -> error("Restoration requires OIDC authentication") },
                renewalScope
            ),
            deviceName = { "Test Sender" }
        )
        val home = HomeViewModel(app.ownPairings, restoration) { null }
        try {
            compose.setContent {
                val state by home.loginRestoration.collectAsState()
                LaunchedEffect(Unit) { home.restoreLogin() }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    LocalizedContent(AppLanguage.SimplifiedChinese) {
                        PinGlideTheme {
                            HomeLoginScreen(state, home::restoreLogin, home::leaveLogin)
                        }
                    }
                }
            }

            compose.waitUntil { waitingForBrowser.isCompleted }
            compose.onNodeWithText(
                "正在完成登录"
            ).assertIsDisplayed()
            compose.onNodeWithText(
                "请稍候，原有配对会保留。"
            ).assertIsDisplayed()
            compose.onNode(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo.Indeterminate
                )
            ).assertWidthIsEqualTo(196.dp)
            compose.onNodeWithText("取消").assertDoesNotExist()
            compose.onNodeWithContentDescription("返回").assertIsNotEnabled()
            captureSettledUiEvidence("239-loading.png", compose.onRoot())
            browserResult.complete(Unit)
            compose.waitUntil { home.loginRestoration.value == RestorationState.Cancelled }
        } finally {
            home.viewModelScope.cancel()
            renewalScope.cancel()
        }
    }

    @Test
    fun homeRestorationRetainsTargetsAndReturnsInterruptedPairingToFreshScan() {
        val now = Instant.now()
        val expiry = now.plusSeconds(3600).toString()
        val targets = listOf(
            RemotePairing("home", "receiver-home", "我的电脑", Presence.Online, now.toString()),
            RemotePairing("office", "receiver-office", "办公电脑", Presence.Offline, now.toString())
        )
        val store = HomePairingStore(targets, expiry)
        val scope = CoroutineScope(Dispatchers.Main)
        val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
        val pairings = OwnPairings(store, { targets }, renewal, scope)
        var cancel = true
        var logins = 0
        val home = HomeViewModel(
            pairings,
            SenderRestoration(
                store,
                {
                    if (cancel) {
                        throw IdentityAuthorizationException(
                            IdentityAuthorizationFailure.Cancelled
                        )
                    }
                    "test-id-token"
                },
                { _, senderId, _, authorize ->
                    assertEquals("sender", senderId)
                    authorize(restorationChallenge())
                    val previous = checkNotNull(store.read().identity)
                    logins++
                    SenderIdentity(
                        previous.accountId,
                        previous.senderId,
                        ManagementCredential("management-$logins", expiry),
                        UploadCredential("upload-$logins", expiry),
                        RefreshCredential("refresh-$logins", expiry)
                    )
                },
                renewal,
                { "Test Sender" }
            )
        ) { null }
        val sessions = object : PairingSessionService {
            override suspend fun authorize(token: String, sessionId: String) = PairingSession(
                sessionId, "new-receiver", "sender", "new-pairing", "new_receiver",
                "awaiting_confirmation", now.plusSeconds(240), false, false
            )
            override suspend fun cancel(token: String, sessionId: String) = Unit
            override fun watch(token: String, sessionId: String) = emptyFlow<PairingSession>()
        }
        val pairing = PairingEntryViewModel(
            { entryScope ->
                PairingEntry(
                    store,
                    pairings,
                    sessions,
                    { PairingQr(it, "new-receiver", ByteArray(0), ByteArray(0)) },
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
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName,
            Manifest.permission.CAMERA
        )
        try {
            compose.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides compose.activity
                ) {
                    LocalizedContent(AppLanguage.SimplifiedChinese) {
                        PinGlideTheme {
                            AcceptedNavigation(
                                HomeSetup, true, { true }, LoginState.FirstDevice, home, pairing,
                                onRestoreSms = {}, onBackground = {}, onNewRegistration = {},
                                settings = { close ->
                                    androidx.compose.material3.TextButton(onClick = close) {
                                        androidx.compose.material3.Text("关闭设置")
                                    }
                                }, setup = { error("Unexpected setup") }
                            )
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { home.state.value.authorization == AuthorizationState.Ready }
            fun expire() {
                runBlocking {
                    runCatching {
                        renewal.rejectAccess(
                            checkNotNull(store.read().identity),
                            RefreshState.LoginRequired
                        )
                    }
                }
            }
            expire()
            val retry = compose.onNodeWithText("重新登录")
            retry.assertIsDisplayed()
            compose.assertSingleNativeToast("登录取消") { retry.performClick() }
            retry.assertIsDisplayed()
            compose.onNodeWithText("我的电脑").assertIsDisplayed().assertIsNotEnabled()
            cancel = false
            retry.performClick()
            val notice = compose.onNodeWithText("登录已恢复，原有配对已保留")
            notice.assertIsDisplayed()
            val add = compose.onNodeWithText("添加设备")
            val gap = add.getUnclippedBoundsInRoot().top - notice.getUnclippedBoundsInRoot().bottom
            assertTrue("Restored notice must clear the Add device action: $gap", gap >= 84.dp)
            captureSettledUiEvidence("239-restored.png", notice)
            compose.onNodeWithText("我的电脑").assertIsDisplayed()
            add.performClick()
            compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
            compose.runOnIdle { pairing.scan("old-session", "旧名称") }
            compose.onNodeWithText("确认配对").assertIsDisplayed()
            expire()
            fun assertExpiredHome() {
                retry.assertIsDisplayed()
                compose.onNodeWithText("我的电脑").assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithText("办公电脑").assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithContentDescription("设置").assertIsDisplayed().assertIsEnabled()
                compose.onNodeWithTag("pairing-scanner").assertDoesNotExist()
            }
            assertExpiredHome()
            compose.onNodeWithContentDescription("设置").performClick()
            compose.onNodeWithText("关闭设置").assertIsDisplayed().performClick()
            cancel = true
            compose.assertSingleNativeToast("登录取消") { retry.performClick() }
            assertExpiredHome()
            cancel = false
            retry.performClick()
            compose.onNodeWithTag("pairing-scanner").assertIsDisplayed()
            compose.runOnIdle { pairing.scan("old-session", "旧名称") }
            compose.onNodeWithText("扫描新二维码").assertIsDisplayed().performClick()
            compose.onNodeWithText("确认配对").assertDoesNotExist()
            compose.runOnIdle { pairing.scan("fresh-session", "新名称") }
            compose.onNodeWithText("确认配对").assertIsDisplayed()
            compose.onNodeWithText("新名称").assertIsDisplayed()
            compose.onNodeWithText("旧名称").assertDoesNotExist()
            compose.runOnIdle { assertEquals(2, logins) }
        } finally {
            pairing.viewModelScope.cancel()
            home.viewModelScope.cancel()
            scope.cancel()
        }
    }

    @Test
    fun authenticationFailureUsesGenericRetryState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            LocalizedContent(AppLanguage.SimplifiedChinese) {
                PinGlideTheme {
                    HomeLoginScreen(RestorationState.Error, {}, {})
                }
            }
        }
        compose.onNodeWithText("登录失败").assertIsDisplayed()
        compose.onNodeWithText("暂时无法完成登录，请重新登录。原有配对和名称未改变。").assertIsDisplayed()
        val retry = compose.onNodeWithText("重新登录")
        retry.assertHeightIsAtLeast(48.dp)
        compose.assertAccountActionIcon(retry, "重新登录", context.getColor(R.color.on_primary))
        captureSettledUiEvidence("239-failed.png", compose.onRoot())
    }
}
