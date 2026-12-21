package com.buddylabs.pinglide.ui.settings

import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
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
import com.buddylabs.pinglide.domain.identity.ChallengeAuthorization
import com.buddylabs.pinglide.domain.identity.CredentialRenewal
import com.buddylabs.pinglide.domain.identity.ExplicitLogin
import com.buddylabs.pinglide.domain.identity.IdentityChallenge
import com.buddylabs.pinglide.domain.identity.IdentityPurpose
import com.buddylabs.pinglide.domain.identity.IdentitySnapshot
import com.buddylabs.pinglide.domain.identity.IdentityStore
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutState
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RevocationReply
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.identity.SenderRevocationService
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.ui.components.LocalAccountState
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.navigation.SetupNavigation
import com.buddylabs.pinglide.ui.onboarding.LoginViewModel
import com.buddylabs.pinglide.ui.pairing.HomeSetup
import kotlinx.coroutines.CoroutineScope

internal fun AndroidComposeTestRule<*, ComponentActivity>.renderRevocationInventory(
    scope: CoroutineScope,
    language: AppLanguage,
    authorization: ChallengeAuthorization = { error("Confirmation must not open the browser") },
    service: SenderRevocationService = { _, _, _ ->
        error("Confirmation must not submit revocation")
    }
): IdentityStore {
    val expiry = "2099-01-01T00:00:00Z"
    val identity = SenderIdentity(
        "example-account",
        "example-sender",
        ManagementCredential("example-management", expiry),
        UploadCredential("example-upload", expiry),
        RefreshCredential("example-refresh", expiry)
    )
    val store = object : IdentityStore {
        private var snapshot = IdentitySnapshot(identity = identity)

        override suspend fun read() = snapshot

        override suspend fun updateRenewal(
            expected: IdentitySnapshot,
            replacement: IdentitySnapshot,
            attempt: LoginAttempt
        ): Boolean {
            if (snapshot != expected) return false
            return attempt.commit { snapshot = replacement }
        }

        override suspend fun accept(
            expectedGeneration: Long,
            identity: SenderIdentity,
            attempt: LoginAttempt
        ): Boolean = error("Unexpected login")
    }
    val renewal = CredentialRenewal(store, { _, _ -> error("Unexpected renewal") }, scope)
    var revokedSenderId: String? = null
    val inventory = AccountSenders(
        store,
        renewal,
        {
            listOf(
                AccountSender("example-sender", "小米 15"),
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
    lateinit var login: LoginViewModel
    runOnUiThread {
        activity.enableEdgeToEdge()
        login = ViewModelProvider(
            activity,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = LoginViewModel(
                    ExplicitLogin(
                        store,
                        authorization,
                        { _, _, _, _ -> error("Unexpected login") },
                        renewal,
                        { "Phone" }
                    )
                ) as T
            }
        )[LoginViewModel::class.java]
    }
    val progress = object : SetupProgress by HomeSetup {
        override val state = SetupState(
            started = true,
            smsCompleted = true,
            batteryAcknowledged = true,
            completed = true
        )
    }
    setContent {
        LocalizedContent(language) {
            PinGlideTheme {
                CompositionLocalProvider(
                    LocalAccountState provides AccountState(established = true)
                ) {
                    val loginState by login.state.collectAsState()
                    if (loginState == LoginState.Welcome) {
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
                            logoutState = LogoutState.Ready,
                            onRetryLogout = { error("Unexpected logout") },
                            onCancelLogin = login::cancel,
                            onRetryIdentity = login::restore,
                            onNewRegistration = login::beginRegistration,
                            onBackground = {}
                        )
                    } else {
                        SettingsNavigation(
                            language = language,
                            onLanguage = {},
                            onBatterySettings = { false },
                            installedVersion = "0.1.0",
                            account = app.accountSession,
                            senders = inventory,
                            revocation = revocation,
                            onLogout = { error("Unexpected logout") },
                            onDismiss = {}
                        )
                    }
                }
            }
        }
    }
    onNodeWithText(
        if (language == AppLanguage.English) "Device access management" else "设备访问管理"
    ).performScrollTo().performClick()
    onNodeWithText("Pixel 9").performScrollTo().assertIsDisplayed()
    return store
}
