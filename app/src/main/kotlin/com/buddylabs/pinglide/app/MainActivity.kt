package com.buddylabs.pinglide.app

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.buddylabs.pinglide.data.storage.InstallationPreferences
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.identity.AccountSwitchState
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutState
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.platform.DeviceInfo
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import com.buddylabs.pinglide.ui.components.AccountPresentationHost
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.navigation.AcceptedNavigation
import com.buddylabs.pinglide.ui.navigation.SetupNavigation
import com.buddylabs.pinglide.ui.onboarding.LoginViewModel
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import com.buddylabs.pinglide.ui.settings.SettingsDestination
import com.buddylabs.pinglide.ui.settings.SettingsNavigation
import java.io.Serializable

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
                    var guide by rememberSettingsGuide(loginState, logoutState, progress, home)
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
                                    onApplicationSettings = permissions::openApplicationSettings,
                                    installedVersion = DeviceInfo(this).installedVersion(),
                                    account = app.accountSession,
                                    senders = app.accountSenders,
                                    revocation = app.senderRevocation,
                                    onLogout = {
                                        guide = null
                                        app.accountSession.logout()
                                        login.leaveAccount()
                                        home.leaveLogin()
                                        pairing.close()
                                    },
                                    onDismiss = {
                                        guide = null
                                        onDismiss()
                                    },
                                    initialDestination = guide?.takeIf {
                                        it.owner == home.state.value.owner
                                    }?.destination ?: SettingsDestination.Root,
                                    onDestinationChanged = { destination ->
                                        guide = destination.takeIf { it.isPermissionGuide }
                                            ?.let { SavedSettingsGuide(it, home.state.value.owner) }
                                    }
                                )
                            }
                        ) {
                            SetupNavigation(
                                progress = progress,
                                smsGranted = smsGranted,
                                onCheckSms = ::checkSmsPermission,
                                onApplicationSettings = { permissions.openApplicationSettings() },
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

private data class SavedSettingsGuide(
    val destination: SettingsDestination,
    val owner: Pair<String, String>?
) : Serializable

@Composable
private fun rememberSettingsGuide(
    login: LoginState,
    logout: LogoutState,
    progress: SetupProgress,
    home: HomeViewModel
): MutableState<SavedSettingsGuide?> {
    val guide = rememberSaveable(
        stateSaver = Saver(
            save = { it?.takeIf { visit -> visit.owner != null } },
            restore = { it }
        )
    ) { mutableStateOf<SavedSettingsGuide?>(null) }
    val state by home.state.collectAsState()
    val owner = state.owner
    val authorization = state.authorization
    LaunchedEffect(login, logout, owner, authorization, guide.value) {
        val saved = guide.value ?: return@LaunchedEffect
        when {
            logout != LogoutState.Ready ||
                login !in setOf(LoginState.Restoring, LoginState.FirstDevice) ||
                authorization in setOf(
                    AuthorizationState.LoggedOut,
                    AuthorizationState.RegistrationClosed,
                    AuthorizationState.RegistrationRevoked
                ) ||
                (owner != null && saved.owner != null && owner != saved.owner) -> guide.value = null

            login == LoginState.FirstDevice && progress.state.completed && owner != null -> {
                if (saved.owner == null) {
                    guide.value = saved.copy(owner = owner)
                } else {
                    home.showSettings(true)
                }
            }
        }
    }
    return guide
}
