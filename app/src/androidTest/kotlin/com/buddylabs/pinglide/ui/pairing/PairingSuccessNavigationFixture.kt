package com.buddylabs.pinglide.ui.pairing

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.data.service.MessageDeliveryService
import com.buddylabs.pinglide.domain.forwarding.DeliveryAttempt
import com.buddylabs.pinglide.domain.forwarding.DeliveryResult
import com.buddylabs.pinglide.domain.forwarding.DeliveryService
import com.buddylabs.pinglide.domain.forwarding.IndexedDeliveryResult
import com.buddylabs.pinglide.domain.forwarding.PairingTestMessage
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.pairing.HomeState
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.domain.pairing.PairingService
import com.buddylabs.pinglide.domain.pairing.PairingStore
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.generated.http.model.UploadRequest
import com.buddylabs.pinglide.platform.crypto.encryptTestMessage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.home.HomePairingStore
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal fun pairingTestMessageWithSimulatedReceipt(
    store: PairingStore,
    renewal: CredentialRenewal,
    testedPairings: ConcurrentLinkedQueue<String>
) = PairingTestMessage(
    store,
    renewal,
    ::encryptTestMessage,
    DeliveryService { _, messageId, items, canSubmit ->
        check(canSubmit())
        testedPairings.addAll(items.map { it.pairingId })
        DeliveryAttempt.Results(
            messageId,
            items.mapIndexed { index, item ->
                IndexedDeliveryResult(index.toLong(), item.receiverId, DeliveryResult.Received)
            }
        )
    }
)

internal fun AndroidComposeTestRule<*, ComponentActivity>.withPairingSuccessNavigation(
    model: PairingEntryViewModel,
    pairings: OwnPairings,
    store: HomePairingStore,
    renewal: CredentialRenewal,
    host: PairingHost,
    testMessages: PairingTestMessage,
    verifyActivation: () -> Unit
) {
    val onboarding = host == PairingHost.Onboarding
    val progress = SuccessSetupProgress(completed = !onboarding)
    val home = HomeViewModel(
        pairings,
        SenderRestoration(
            store,
            { error("Unexpected QQ authorization") },
            { _, _, _, _ -> error("Unexpected login") },
            renewal,
            { "Sender" }
        )
    ) { pairingId ->
        testMessages.sendFromHome(
            pairingId,
            PairingService {
                error("Unexpected inventory lookup")
            }
        )
    }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.grantRuntimePermission(
        instrumentation.targetContext.packageName,
        Manifest.permission.CAMERA
    )
    runOnUiThread { activity.enableEdgeToEdge() }
    val owner = activity
    try {
        setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                LocalizedContent(AppLanguage.SimplifiedChinese) {
                    PinGlideTheme {
                        AcceptedNavigation(
                            progress, true, { true }, LoginState.FirstDevice, home, model,
                            onRestoreSms = {}, onBackground = {}, onNewRegistration = {},
                            settings = {
                            }, testMessages = testMessages, setup = {
                                error("Unexpected setup")
                            }
                        )
                    }
                }
            }
        }
        waitUntil(5_000) {
            home.state.value.authorization == AuthorizationState.Ready &&
                home.state.value.listed && !home.state.value.refreshing
        }
        onNodeWithText(if (onboarding) "扫描二维码" else "添加第一台设备").performClick()
        waitUntil(5_000) { model.state.value.page == PairingEntryPage.Scanner }
        runOnIdle { model.scan("session", "My device") }
        waitUntil(5_000) { model.state.value.page == PairingEntryPage.Consent }
        assertEquals(host, model.state.value.host)
        onNodeWithText(if (onboarding) "确认并建立密钥" else "确认添加设备").performClick()
        onNodeWithText("正在生成设备身份").assertIsDisplayed()
        verifyActivation()
        onNodeWithText("我的设备").assertIsDisplayed()
        onNodeWithText("My device").assertIsDisplayed()
        assertTrue(progress.state.completed)
        assertEquals(PairingEntryPage.Idle, model.state.value.page)
    } finally {
        home.viewModelScope.cancel()
    }
}

private class SuccessSetupProgress(completed: Boolean) : SetupProgress {
    override var state = SetupState(
        started = true,
        smsCompleted = true,
        batteryAcknowledged = true,
        completed = completed
    )
        private set

    override fun start() = error("Unexpected setup")
    override fun recordSmsRequest() = error("Unexpected SMS request")
    override fun completeSmsPrerequisite() = error("Unexpected SMS prerequisite")
    override fun acknowledgeBattery() = error("Unexpected battery setup")
    override fun complete() {
        state = state.copy(completed = true)
    }
}

internal fun ComposeContentTestRule.assertExpiredResult() {
    onNode(
        hasText("QR code expired") and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    ).assertIsDisplayed()
    onNodeWithText("Pairing incomplete").assertDoesNotExist()
    onNodeWithText("Exchanging encryption keys").assertDoesNotExist()
    onNodeWithText("Pair later").assertIsDisplayed()
}

internal fun ComposeContentTestRule.assertConfirmationVisible() {
    onNodeWithText("正在确认配对信息").assertIsDisplayed()
    onNodeWithText("正在打开配对通道").assertDoesNotExist()
    onNodeWithText("正在生成设备身份").assertDoesNotExist()
    onNodeWithText("正在交换加密密钥").assertDoesNotExist()
    onNodeWithText("配对完成").assertDoesNotExist()
    onNodeWithText("保持接收端上的鹊信窗口打开。完成后会自动进入配对完成页面。").assertIsDisplayed()
    assertAccessiblePairingProgress()
}

internal fun AndroidComposeTestRule<*, ComponentActivity>.startPairing(
    model: PairingEntryViewModel,
    sessionId: String,
    host: PairingHost,
    language: AppLanguage
) {
    runOnIdle {
        val home = HomeState()
        model.cameraGranted(model.requestCamera(host, home), home)
    }
    waitUntil(5_000) { model.state.value.page == PairingEntryPage.Scanner }
    runOnIdle { model.scan(sessionId, "My device") }
    waitUntil(5_000) { model.state.value.page == PairingEntryPage.Consent }
    onNodeWithText(
        when {
            language == AppLanguage.English && host == PairingHost.Home -> "Confirm target"
            language == AppLanguage.English -> "Confirm and establish key"
            host == PairingHost.Onboarding -> "确认并建立密钥"
            else -> "确认添加设备"
        }
    ).performClick()
}

internal fun pairingTestMessageWithLoginLoss(
    store: PairingStore,
    renewal: CredentialRenewal,
    testedPairings: ConcurrentLinkedQueue<String>,
    recoverFirst: Boolean = true
): PairingTestMessage {
    val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.encodedPath == "/v2/messages")
        val json = Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8()
        val upload = Json.decodeFromString<UploadRequest>(json)
        testedPairings.add(upload.items.single().pairingId)
        val (status, code) = when {
            recoverFirst && testedPairings.size == 1 -> 503 to "delivery_status_unavailable"
            testedPairings.size == if (recoverFirst) 2 else 1 -> 401 to "credential_invalid"
            else -> error("Unexpected upload replay")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(status).message("Problem")
            .body(
                """{"status":$status,"code":"$code","requestId":"request",
                    "title":"Problem","detail":"Problem","type":"/problems/problem"}"""
                    .toResponseBody("application/problem+json".toMediaType())
            ).build()
    }.build()
    return PairingTestMessage(
        store,
        renewal,
        ::encryptTestMessage,
        MessageDeliveryService("https://delivery.test", client)
    )
}

internal fun AndroidComposeTestRule<*, ComponentActivity>.assertLoginLossNotice(
    fromSuccess: Boolean,
    model: PairingEntryViewModel,
    renewal: CredentialRenewal,
    testedPairings: ConcurrentLinkedQueue<String>,
    definitive: Boolean = false
) {
    if (!fromSuccess) {
        onNodeWithText("进入首页").performClick()
        onNodeWithText("My device").performClick()
    }
    onNodeWithText("发送测试消息").performClick()
    waitUntil(5_000) {
        renewal.state.value == AuthorizationState.LoginRequired &&
            model.state.value.page == PairingEntryPage.Idle
    }
    onNodeWithText("重新登录").assertIsDisplayed()
    onNodeWithText("发送测试消息").assertDoesNotExist()
    val message = if (definitive) "测试消息未发送：登录已失效，请重新登录" else "投递未确认：无法获取投递结果"
    waitUntil(5_000) { onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
    onAllNodesWithText(message).assertCountEquals(1)
    val notice = onNode(
        hasText(message) and
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    ).assertIsDisplayed()
    val filename = if (definitive) {
        "245-review-pairing-auth-expired-zh-1.png"
    } else {
        "245-review-auth-uncertain-${if (fromSuccess) "pairing" else "home"}.png"
    }
    com.buddylabs.pinglide.ui.components.captureSettledUiEvidence(filename, notice)
    assertEquals(List(if (definitive) 1 else 2) { "pairing" }, testedPairings.toList())
}

internal fun AndroidComposeTestRule<*, ComponentActivity>.renderPairing(
    model: PairingEntryViewModel,
    language: AppLanguage,
    onLeave: () -> Unit = {}
) {
    runOnUiThread { activity.enableEdgeToEdge() }
    setContent {
        val state by model.state.collectAsState()
        LocalizedContent(language) {
            PinGlideTheme {
                if (state.page == PairingEntryPage.Consent ||
                    state.page == PairingEntryPage.Progress ||
                    state.page == PairingEntryPage.Success ||
                    state.problem == PairingEntryProblem.Closed
                ) {
                    PairingScreen(state, model, onLeave)
                }
            }
        }
    }
}
