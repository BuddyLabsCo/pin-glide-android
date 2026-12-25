package com.buddylabs.pinglide.app

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.buddylabs.pinglide.data.storage.InstallationPreferences
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.identity.AccountSwitchState
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutState
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.platform.DeviceInfo
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import com.buddylabs.pinglide.ui.components.AccountPresentationHost
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.navigation.SetupNavigation
import com.buddylabs.pinglide.ui.onboarding.LoginViewModel
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import com.buddylabs.pinglide.ui.settings.SettingsNavigation

class MainActivity : ComponentActivity() {
    private val installation by lazy { InstallationPreferences(applicationContext) }
    private var language by mutableStateOf(AppLanguage.System)
    private var appearance by mutableStateOf(AppAppearance.System)
    private val permissions by lazy { SetupPermissions(this) }
    private val login by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <Model : ViewModel> create(modelClass: Class<Model>): Model =
                    modelClass.cast(
                        LoginViewModel((application as PinGlideApplication).explicitLogin())
                    )!!
            }
        )[LoginViewModel::class.java]
    }
    private var smsGranted by mutableStateOf(false)
    private val pairing by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <Model : ViewModel> create(modelClass: Class<Model>): Model =
                    modelClass.cast(
                        (application as PinGlideApplication).let {
                            PairingEntryViewModel(it::pairingEntry, it.pairingTestMessage::send)
                        }
                    )!!
            }
        )[PairingEntryViewModel::class.java]
    }
    private val home by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <Model : ViewModel> create(modelClass: Class<Model>): Model =
                    modelClass.cast(
                        (application as PinGlideApplication).let {
                            HomeViewModel(
                                it.ownPairings,
                                it.senderRestoration(),
                                it::sendHomeTestMessage
                            )
                        }
                    )!!
            }
        )[HomeViewModel::class.java]
    }
    private var smsRequestPending by mutableStateOf(false)
    private val smsPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        smsRequestPending = false
        val granted = checkSmsPermission()
        permissions.recordSmsRequestResult(
            !granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECEIVE_SMS)
        )
        home.finishSmsRecovery(granted)
    }
    private val smsSettingsRequest = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        home.finishSmsRecovery(checkSmsPermission())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        smsRequestPending = savedInstanceState?.getBoolean("sms_request_pending") ?: false
        checkSmsPermission()
        val progress = SetupPreferences(applicationContext)
        language = installation.language
        appearance = installation.appearance
        setContent {
            LocalizedContent(language, appearance) {
                val lightBars = !isSystemInDarkTheme()
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightBars
                        isAppearanceLightNavigationBars = lightBars
                    }
                }
                PinGlideTheme {
                    val loginState by login.state.collectAsState()
                    val app = application as PinGlideApplication
                    val logoutState by app.credentialRenewal.logoutState.collectAsState()
                    val accountSwitch by app.accountSession.switchState.collectAsState()
                    LaunchedEffect(loginState, accountSwitch, logoutState) {
                        if (accountSwitch == AccountSwitchState.Complete &&
                            loginState == LoginState.Welcome && logoutState == LogoutState.Ready
                        ) {
                            home.leaveLogin()
                            pairing.close()
                            progress.start()
                            login.beginRegistration()
                            app.accountSession.acknowledgeSwitch()
                        }
                    }
                    LaunchedEffect(loginState) {
                        if (loginState == LoginState.FirstDevice) {
                            (application as PinGlideApplication).checkCurrentSenderAuthorization()
                        }
                    }
                    val restoration by home.loginRestoration.collectAsState()
                    AccountPresentationHost(app.accountSession, loginState, restoration) {
                        AcceptedNavigation(
                            progress = progress,
                            smsGranted = smsGranted,
                            onCheckSms = ::checkSmsPermission,
                            loginState = loginState,
                            home = home,
                            pairing = pairing,
                            onRestoreSms = ::restoreSmsPermission,
                            onBackground = { moveTaskToBack(true) },
                            onNewRegistration = login::beginRegistration,
                            testMessages = app.pairingTestMessage,
                            settings = { onDismiss ->
                                SettingsNavigation(
                                    language = language,
                                    onLanguage = {
                                        installation.language = it
                                        language = it
                                    },
                                    appearance = appearance,
                                    onAppearance = {
                                        installation.appearance = it
                                        appearance = it
                                    },
                                    onBatterySettings = permissions::openBatterySettings,
                                    installedVersion = DeviceInfo(this).installedVersion(),
                                    account = app.accountSession,
                                    senders = app.accountSenders,
                                    revocation = app.senderRevocation,
                                    onLogout = {
                                        app.accountSession.logout()
                                        login.leaveAccount()
                                        home.leaveLogin()
                                        pairing.close()
                                    },
                                    onDismiss = onDismiss
                                )
                            }
                        ) {
                            SetupNavigation(
                                progress = progress,
                                smsGranted = smsGranted,
                                onCheckSms = ::checkSmsPermission,
                                onApplicationSettings = { permissions.openApplicationSettings() },
                                onBatterySettings = permissions::openBatterySettings,
                                loginState = loginState,
                                onLogin = login::signIn,
                                logoutState = logoutState,
                                onRetryLogout = app.accountSession::logout,
                                onCancelLogin = login::cancel,
                                onLoginCancellationShown = login::acknowledgeCancellation,
                                onRetryIdentity = login::restore,
                                onNewRegistration = login::beginRegistration,
                                onBackground = { moveTaskToBack(true) }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as PinGlideApplication).accountSenders.foreground()
        checkSmsPermission()
        (application as PinGlideApplication).checkCurrentSenderAuthorization()
        if (login.state.value == LoginState.FirstDevice) home.refresh()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            (application as PinGlideApplication).accountSenders.background()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("sms_request_pending", smsRequestPending)
        super.onSaveInstanceState(outState)
    }

    private fun checkSmsPermission(): Boolean {
        smsGranted = permissions.smsGranted
        if (smsGranted && permissions.smsRequestBlocked) permissions.recordSmsRequestResult(false)
        return smsGranted
    }

    private fun restoreSmsPermission() {
        if (smsRequestPending || !home.beginSmsRecovery()) return
        if (checkSmsPermission()) {
            home.finishSmsRecovery(true)
        } else if (!permissions.smsRequestBlocked ||
            shouldShowRequestPermissionRationale(Manifest.permission.RECEIVE_SMS)
        ) {
            smsRequestPending = true
            smsPermissionRequest.launch(Manifest.permission.RECEIVE_SMS)
        } else if (!permissions.openApplicationSettings { smsSettingsRequest.launch(it) }) {
            home.smsSettingsUnavailable()
        }
    }
}
