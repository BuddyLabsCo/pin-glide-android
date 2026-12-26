package com.buddylabs.pinglide.ui.pairing

import android.Manifest
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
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
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.home.HomePairingStore
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import java.util.Locale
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

@Composable
internal fun PairingTestTheme(notificationsGranted: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val permissions = remember(context, notificationsGranted) {
        object : ContextWrapper(context) {
            override fun checkSelfPermission(permission: String): Int = when {
                permission != Manifest.permission.POST_NOTIFICATIONS -> super.checkSelfPermission(
                    permission
                )

                notificationsGranted -> PackageManager.PERMISSION_GRANTED

                else -> PackageManager.PERMISSION_DENIED
            }
        }
    }
    CompositionLocalProvider(LocalContext provides permissions) {
        PinGlideTheme { content() }
    }
}

internal fun AndroidComposeTestRule<*, ComponentActivity>.withPairingSuccessNavigation(
    model: PairingEntryViewModel,
    pairings: OwnPairings,
    store: HomePairingStore,
    renewal: CredentialRenewal,
    host: PairingHost,
    testMessages: PairingTestMessage,
    recovery: Boolean,
    notificationsGranted: Boolean,
    verifyActivation: (Resources) -> Unit
) {
    val onboarding = host == PairingHost.Onboarding
    val recoveryEnglish = recovery &&
        InstrumentationRegistry.getArguments().getString("recoveryLanguage") == "en"
    val language = if (recoveryEnglish) AppLanguage.English else AppLanguage.SimplifiedChinese
    val resources = activity.createConfigurationContext(
        Configuration(activity.resources.configuration).apply {
            setLocale(if (recoveryEnglish) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE)
        }
    ).resources
    val progress = SuccessSetupProgress(completed = !onboarding)
    val home = HomeViewModel(
        pairings,
        SenderRestoration(
            store,
            { error("Unexpected identity authorization") },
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
                LocalizedContent(language) {
                    PairingTestTheme(notificationsGranted) {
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
        onNodeWithText(
            resources.getString(
                if (onboarding) R.string.pairing_scan_title else R.string.home_add_first
            )
        ).performClick()
        waitUntil(5_000) { model.state.value.page == PairingEntryPage.Scanner }
        runOnIdle { model.scan("session", "My device") }
        waitUntil(5_000) { model.state.value.page == PairingEntryPage.Consent }
        assertEquals(host, model.state.value.host)
        onNodeWithText(
            resources.getString(
                if (onboarding) R.string.pairing_confirm_first else R.string.pairing_confirm
            )
        ).performClick()
        onNodeWithText(resources.getString(R.string.pairing_progress_identity)).assertIsDisplayed()
        verifyActivation(resources)
        if (!recovery) {
            val title = onNodeWithText(resources.getString(R.string.sms_alert_title))
            if (onboarding && !notificationsGranted &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ) {
                title.assertIsDisplayed()
                captureSettledUiEvidence("285-after-pairing.png", title)
                onNodeWithText(resources.getString(R.string.sms_alert_later)).performClick()
            }
            title.assertDoesNotExist()
        }
        onNodeWithText(resources.getString(R.string.home_devices)).assertIsDisplayed()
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

internal fun ComposeContentTestRule.assertConfirmationVisible(resources: Resources) {
    onNodeWithText(resources.getString(R.string.pairing_progress_confirm)).assertIsDisplayed()
    onNodeWithText(resources.getString(R.string.pairing_progress_opening)).assertDoesNotExist()
    onNodeWithText(resources.getString(R.string.pairing_progress_identity)).assertDoesNotExist()
    onNodeWithText(resources.getString(R.string.pairing_progress_key)).assertDoesNotExist()
    onNodeWithText(resources.getString(R.string.pairing_success)).assertDoesNotExist()
    onNodeWithText(resources.getString(R.string.pairing_progress_instruction)).assertIsDisplayed()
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
    resources: Resources,
    definitive: Boolean = false
) {
    if (!fromSuccess) {
        onNodeWithText(resources.getString(R.string.pairing_home)).performClick()
        onNodeWithText("My device").performClick()
    }
    onNodeWithText(resources.getString(R.string.pairing_test_send)).performClick()
    waitUntil(5_000) {
        renewal.state.value == AuthorizationState.LoginRequired &&
            model.state.value.page == PairingEntryPage.Idle
    }
    onNode(
        hasText(resources.getString(R.string.home_login_action)) and hasClickAction()
    ).assertIsDisplayed().assertIsEnabled()
    onNodeWithText(resources.getString(R.string.pairing_test_send)).assertDoesNotExist()
    val message = resources.getString(
        if (definitive) R.string.home_test_login_notice else R.string.home_test_uncertain_notice
    )
    waitUntil(5_000) { onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
    onAllNodesWithText(message).assertCountEquals(1)
    val notice = onNode(
        hasText(message) and
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    ).assertIsDisplayed()
    val config = resources.configuration
    val theme = if (config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    ) {
        "dark"
    } else {
        "light"
    }
    val suffix = "$theme-${config.locales[0].language}-${config.fontScale}"
    val filename = if (definitive) {
        "245-review2-pairing-auth-expired-$suffix.png"
    } else {
        "245-review2-auth-uncertain-${if (fromSuccess) "pairing" else "home"}-$suffix.png"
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
