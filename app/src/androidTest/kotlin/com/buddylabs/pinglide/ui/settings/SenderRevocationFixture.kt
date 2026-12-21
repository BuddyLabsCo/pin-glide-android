package com.buddylabs.pinglide.ui.settings

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.domain.identity.AccountSender
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.AccountState
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.SenderRestoration
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.identity.SenderRevocationService
import com.buddylabs.pinglide.domain.pairing.OwnPairings
import com.buddylabs.pinglide.domain.pairing.PairingActivation
import com.buddylabs.pinglide.domain.pairing.PairingEntry
import com.buddylabs.pinglide.domain.pairing.PairingSessionService
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.ui.components.LocalAccountState
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.home.HomePairingStore
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.navigation.SetupNavigation
import com.buddylabs.pinglide.ui.onboarding.LoginViewModel
import com.buddylabs.pinglide.ui.pairing.HomeSetup
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import kotlinx.coroutines.CoroutineScope

internal fun AndroidComposeTestRule<*, ComponentActivity>.renderRevocationInventory(
    scope: CoroutineScope,
    language: AppLanguage,
    authorization: ChallengeAuthorization = { error("Confirmation must not open the browser") },
    service: SenderRevocationService = { _, _, _ ->
        error("Confirmation must not submit revocation")
    },
    navigateFromHome: Boolean = false
): IdentityStore {
    val expiry = "2099-01-01T00:00:00Z"
    val store = HomePairingStore(emptyList(), expiry)
    val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
    var revokedSenderId: String? = null
    val inventory = AccountSenders(
        store,
        renewal,
        {
            listOf(
                AccountSender("sender", "小米 15"),
                AccountSender("pixel", "Pixel 9"),
                AccountSender("samsung", "Galaxy S25")
            ).filterNot { it.senderId == revokedSenderId }
        },
        scope
    )
    var challengeCount = 0
    val revocation = SenderRevocation(
        store,
        inventory,
        renewal,
        authorization,
        { owner, senderId, proof ->
            service.revoke(owner, senderId, proof).also {
                if (it == RevocationReply.Revoked) revokedSenderId = senderId
            }
        },
        scope,
        ownerChallenges = { _, target ->
            IdentityChallenge(
                "owner-context-${++challengeCount}",
                "client",
                "https://id.example/discovery",
                "https://id.example",
                expiry,
                "nonce",
                purpose = IdentityPurpose.OwnerAuthentication,
                senderId = target
            )
        }
    )
    val app = activity.application as PinGlideApplication
    InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
    runOnUiThread { activity.enableEdgeToEdge() }
    val settings: @Composable (() -> Unit) -> Unit = { onDismiss ->
        SettingsNavigation(
            language = language,
            onLanguage = {},
            onBatterySettings = { false },
            installedVersion = "0.1.0",
            account = app.accountSession,
            senders = inventory,
            revocation = revocation,
            onLogout = { error("Unexpected logout") },
            onDismiss = onDismiss
        )
    }
    if (navigateFromHome) {
        renderProductionHost(scope, language, store, renewal, authorization, settings)
    } else {
        setRevocationContent(language) { settings {} }
    }
    onNodeWithText(
        if (language == AppLanguage.English) "Device access management" else "设备访问管理"
    ).performScrollTo().performClick()
    onNodeWithText("Pixel 9").performScrollTo().assertIsDisplayed()
    return store
}

private fun AndroidComposeTestRule<*, ComponentActivity>.renderProductionHost(
    scope: CoroutineScope,
    language: AppLanguage,
    store: HomePairingStore,
    renewal: CredentialRenewal,
    authorization: ChallengeAuthorization,
    settings: @Composable (() -> Unit) -> Unit
) {
    val pairings = OwnPairings(store, { emptyList() }, renewal, scope)
    val sessions = object : PairingSessionService {
        override suspend fun authorize(token: String, sessionId: String) = error("Unexpected scan")
        override suspend fun cancel(token: String, sessionId: String) = error("Unexpected cancel")
        override fun watch(token: String, sessionId: String) = error("Unexpected watch")
    }
    lateinit var login: LoginViewModel
    lateinit var home: HomeViewModel
    lateinit var pairing: PairingEntryViewModel
    runOnUiThread {
        val models = ViewModelProvider(
            activity,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = when (modelClass) {
                    LoginViewModel::class.java -> LoginViewModel(
                        ExplicitLogin(
                            store,
                            authorization,
                            { _, _, _, _ -> error("Unexpected login") },
                            renewal,
                            { "Phone" }
                        )
                    )

                    HomeViewModel::class.java -> HomeViewModel(
                        pairings,
                        SenderRestoration(
                            store,
                            authorization,
                            { _, _, _, _ -> error("Unexpected restoration") },
                            renewal,
                            { "Phone" }
                        )
                    ) { error("Unexpected test message") }

                    PairingEntryViewModel::class.java -> PairingEntryViewModel(
                        { entryScope ->
                            PairingEntry(
                                store,
                                pairings,
                                sessions,
                                { error("Unexpected QR") },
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
                        { error("Unexpected test message") }
                    )

                    else -> error("Unexpected ViewModel")
                } as T
            }
        )
        login = models[LoginViewModel::class.java]
        home = models[HomeViewModel::class.java]
        pairing = models[PairingEntryViewModel::class.java]
    }
    val progress = object : SetupProgress by HomeSetup {
        override val state = SetupState(
            started = true,
            smsCompleted = true,
            batteryAcknowledged = true,
            completed = true
        )
    }
    setRevocationContent(language) {
        val loginState by login.state.collectAsState()
        val logoutState by renewal.logoutState.collectAsState()
        AcceptedNavigation(
            progress = progress,
            smsGranted = true,
            onCheckSms = { true },
            loginState = loginState,
            home = home,
            pairing = pairing,
            onRestoreSms = { error("Unexpected SMS recovery") },
            onBackground = {},
            onNewRegistration = login::beginRegistration,
            settings = settings
        ) {
            SetupNavigation(
                progress = progress,
                smsGranted = true,
                smsRequestPending = false,
                onRequestSms = { error("Unexpected SMS request") },
                onCheckSms = { true },
                onApplicationSettings = { false },
                onBatterySettings = { false },
                loginState = loginState,
                onLogin = login::signIn,
                logoutState = logoutState,
                onRetryLogout = { error("Unexpected logout") },
                onCancelLogin = login::cancel,
                onRetryIdentity = login::restore,
                onNewRegistration = login::beginRegistration,
                onBackground = {}
            )
        }
    }
    waitUntil(5_000) {
        home.state.value.authorization == AuthorizationState.Ready &&
            home.state.value.listed && !home.state.value.refreshing
    }
    onNodeWithContentDescription(
        if (language == AppLanguage.English) "Settings" else "设置"
    ).performClick()
}

private fun AndroidComposeTestRule<*, ComponentActivity>.setRevocationContent(
    language: AppLanguage,
    content: @Composable () -> Unit
) {
    val owner = activity
    setContent {
        LocalizedContent(language) {
            PinGlideTheme {
                CompositionLocalProvider(
                    LocalAccountState provides AccountState(established = true),
                    LocalActivityResultRegistryOwner provides owner,
                    content = content
                )
            }
        }
    }
}
