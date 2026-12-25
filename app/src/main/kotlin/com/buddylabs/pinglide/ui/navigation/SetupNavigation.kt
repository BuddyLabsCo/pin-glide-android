package com.buddylabs.pinglide.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.LogoutState
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.domain.settings.SetupState
import com.buddylabs.pinglide.ui.components.FullScreenDialog
import com.buddylabs.pinglide.ui.components.PrivacyScreen
import com.buddylabs.pinglide.ui.onboarding.AccountLoginScreen
import com.buddylabs.pinglide.ui.onboarding.BatterySetupScreen
import com.buddylabs.pinglide.ui.onboarding.SmsPermissionScreen
import com.buddylabs.pinglide.ui.onboarding.WelcomeScreen

private enum class SetupDestination { Welcome, Sms, Battery, AccountLogin }

private fun SetupState.destination(
    smsGranted: Boolean,
    identityAccepted: Boolean,
    registrationClosed: Boolean
): SetupDestination = when {
    registrationClosed -> SetupDestination.Welcome
    !started && !identityAccepted -> SetupDestination.Welcome
    !smsGranted -> SetupDestination.Sms
    !smsCompleted && !batteryAcknowledged && !identityAccepted -> SetupDestination.Sms
    !batteryAcknowledged && !identityAccepted -> SetupDestination.Battery
    else -> SetupDestination.AccountLogin
}

@Composable
fun SetupNavigation(
    progress: SetupProgress,
    smsGranted: Boolean,
    onCheckSms: () -> Boolean,
    onApplicationSettings: () -> Boolean,
    onBatterySettings: () -> Boolean,
    loginState: LoginState,
    onLogin: () -> Unit,
    logoutState: LogoutState,
    onRetryLogout: () -> Unit,
    onCancelLogin: () -> Unit,
    onRetryIdentity: () -> Unit,
    onNewRegistration: () -> Unit,
    onBackground: () -> Unit,
    onLoginCancellationShown: () -> Unit = {}
) {
    var setup by remember { mutableStateOf(progress.state) }
    var privacyOpen by rememberSaveable { mutableStateOf(false) }
    val destination = setup.destination(
        smsGranted,
        loginState == LoginState.FirstDevice,
        loginState == LoginState.Welcome
    )
    val leaveLogin = {
        if (loginState !in setOf(
                LoginState.Loading,
                LoginState.Error,
                LoginState.Unavailable,
                LoginState.RestorationError
            )
        ) {
            onBackground()
        }
    }
    LaunchedEffect(destination) {
        if (destination != SetupDestination.AccountLogin &&
            loginState == LoginState.Loading
        ) {
            onCancelLogin()
        }
    }
    BackHandler(
        onBack = if (destination ==
            SetupDestination.AccountLogin
        ) {
            leaveLogin
        } else {
            onBackground
        }
    )
    when (destination) {
        SetupDestination.Welcome -> WelcomeScreen(
            onStartSetup = {
                if (logoutState == LogoutState.Ready) {
                    onCheckSms()
                    onNewRegistration()
                    progress.start()
                    setup = progress.state
                }
            },
            onPrivacy = { privacyOpen = true },
            logoutState = logoutState,
            onRetryLogout = onRetryLogout
        )

        SetupDestination.Sms -> SmsPermissionScreen(
            smsGranted = smsGranted,
            onSettings = onApplicationSettings,
            onCheckAgain = {
                onCheckSms().also { granted ->
                    if (granted) progress.completeSmsPrerequisite()
                    setup = progress.state
                }
            }
        )

        SetupDestination.Battery -> BatterySetupScreen(
            onSettings = onBatterySettings,
            onNext = {
                onCheckSms()
                progress.acknowledgeBattery()
                setup = progress.state
            }
        )

        SetupDestination.AccountLogin -> AccountLoginScreen(
            state = loginState,
            onLogin = onLogin,
            onRetryStorage = onRetryIdentity,
            onBack = leaveLogin,
            onCancellationShown = onLoginCancellationShown
        )
    }
    if (privacyOpen) {
        FullScreenDialog(onDismissRequest = { privacyOpen = false }) {
            PrivacyScreen(onDismiss = { privacyOpen = false })
        }
    }
}
