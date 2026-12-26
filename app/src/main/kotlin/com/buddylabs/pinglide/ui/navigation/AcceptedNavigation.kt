package com.buddylabs.pinglide.ui.navigation

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.PairingTestMessage
import com.buddylabs.pinglide.domain.forwarding.TestMessageLoginLossNotice
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.pairing.HomeState
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.domain.pairing.PairingEntryState
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.domain.settings.SetupProgress
import com.buddylabs.pinglide.ui.components.FeedbackPill
import com.buddylabs.pinglide.ui.components.TEST_NOTICE_MILLIS
import com.buddylabs.pinglide.ui.home.HomeLoginScreen
import com.buddylabs.pinglide.ui.home.HomeScreen
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.home.RegistrationRevokedScreen
import com.buddylabs.pinglide.ui.home.SmsRecovery
import com.buddylabs.pinglide.ui.onboarding.FirstDeviceScreen
import com.buddylabs.pinglide.ui.pairing.PairingCameraGate
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import com.buddylabs.pinglide.ui.pairing.PairingScreen
import com.buddylabs.pinglide.ui.pairing.pairingProblemText
import kotlinx.coroutines.delay

@Composable
internal fun AcceptedNavigation(
    progress: SetupProgress,
    smsGranted: Boolean,
    onCheckSms: () -> Boolean,
    loginState: LoginState,
    home: HomeViewModel,
    pairing: PairingEntryViewModel,
    onRestoreSms: () -> Unit,
    onBackground: () -> Unit,
    onNewRegistration: () -> Unit,
    settings: @Composable (onDismiss: () -> Unit) -> Unit,
    testMessages: PairingTestMessage? = null,
    setup: @Composable () -> Unit
) {
    LaunchedEffect(loginState) {
        if (loginState != LoginState.FirstDevice) pairing.abandon()
    }
    if (loginState == LoginState.Revoked) {
        BackHandler(onBack = onBackground)
        RegistrationRevokedScreen {
            progress.start()
            onNewRegistration()
        }
        return
    }
    if (loginState != LoginState.FirstDevice) {
        setup()
        return
    }
    val state by home.state.collectAsState()
    val smsRecovery by home.smsRecovery.collectAsState()
    var completed by remember { mutableStateOf(progress.state.completed) }
    var requestAlerts by remember { mutableStateOf(false) }
    val entry by pairing.state.collectAsState()
    RestorationNavigationNotices(home, entry, state)
    val revoked = state.authorization == AuthorizationState.RegistrationRevoked
    LaunchedEffect(Unit) { home.refresh() }
    val completeEntry = {
        if (onCheckSms()) {
            progress.complete()
            completed = true
        }
    }
    PairingEntryNotices(entry, state, pairing, completeEntry)
    val onboarding = !completed && !revoked
    PairingCompletion(entry, state, completeEntry)
    if (onboarding && !smsGranted) {
        setup()
        return
    }
    val leaveEntry = {
        val finishingSetup = entry.finishesSetup(onboarding)
        pairing.close()
        completeEntry()
        requestAlerts = finishingSetup && completed
    }
    val cameraHost = if (onboarding) PairingHost.Onboarding else PairingHost.Home
    LoginLossNoticeHost(testMessages, state, entry, onboarding) { recoveryNotice ->
        key(cameraHost) {
            PairingCameraGate(pairing, state, cameraHost) { onScan, onRecover ->
                when {
                    state.needsPairingLogin(onboarding, entry) ->
                        PairingRecoveryDestination(
                            entry,
                            state,
                            home,
                            pairing,
                            onBackground,
                            leaveEntry
                        )

                    entry.isVisible(state) ->
                        PairingScreen(entry, pairing, onLeave = leaveEntry)

                    onboarding -> {
                        BackHandler(onBack = leaveEntry)
                        FirstDeviceScreen(onLeave = leaveEntry, onScan = onScan)
                    }

                    else -> {
                        BackHandler(onBack = onBackground)
                        HomeDestination(
                            state,
                            smsGranted,
                            smsRecovery,
                            home,
                            onRestoreSms,
                            onAdd = {
                                home.beginPairing()
                                onScan()
                            },
                            onRecover = {
                                home.beginPairing()
                                onRecover()
                            }.takeIf { pairing.supportsRecovery },
                            highlightedPairingId = entry.duplicatePairingId,
                            settings = settings,
                            recoveryNotice = recoveryNotice
                        )
                        NotificationPermissionSheet(requestAlerts) { requestAlerts = false }
                    }
                }
            }
        }
    }
}

@Composable
private fun RestorationNavigationNotices(
    home: HomeViewModel,
    entry: PairingEntryState,
    state: HomeState
) {
    val restoration by home.loginRestoration.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(restoration, entry.page, state.authorization) {
        when {
            restoration == RestorationState.Cancelled -> {
                Toast.makeText(context, R.string.setup_account_cancelled, Toast.LENGTH_SHORT).show()
                home.acknowledgeLoginCancellation()
            }

            restoration == RestorationState.Restored &&
                state.authorization == AuthorizationState.Ready &&
                entry.page != PairingEntryPage.Idle -> home.dismissLoginNotice()
        }
    }
}

@Composable
private fun LoginLossNoticeHost(
    testMessages: PairingTestMessage?,
    state: HomeState,
    entry: PairingEntryState,
    onboarding: Boolean,
    content: @Composable (TestMessageLoginLossNotice?) -> Unit
) {
    if (testMessages == null) {
        Box(Modifier.fillMaxSize()) { content(null) }
        return
    }
    val notice by testMessages.loginLossNotice.collectAsState()
    val details = notice?.takeIf {
        state.needsLogin() && !onboarding && it.fromHome && !it.priorUncertainty &&
            testMessages.isLoginLossNoticeCurrent(it.session) &&
            state.targets.any { target -> target.pairingId == it.pairingId }
    }
    Box(Modifier.fillMaxSize()) {
        content(details)
        LoginLossDeliveryNotice(
            testMessages,
            notice,
            state,
            !entry.isVisible(state) || state.needsPairingLogin(onboarding, entry),
            Modifier.align(Alignment.BottomCenter),
            insideDetails = details != null
        )
    }
}

@Composable
private fun LoginLossDeliveryNotice(
    testMessages: PairingTestMessage,
    notice: TestMessageLoginLossNotice?,
    state: HomeState,
    destinationVisible: Boolean,
    modifier: Modifier,
    insideDetails: Boolean
) {
    notice ?: return
    val session = notice.session
    val current = testMessages.isLoginLossNoticeCurrent(session)
    LaunchedEffect(notice, current, state.generation, state.owner, state.authorization) {
        if (!current) testMessages.dismissLoginLossNotice(notice)
    }
    if (!current || !destinationVisible || !state.needsLogin()) return
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(notice) {
        delay(
            accessibility?.calculateRecommendedTimeoutMillis(
                TEST_NOTICE_MILLIS,
                containsText = true
            ) ?: TEST_NOTICE_MILLIS
        )
        testMessages.dismissLoginLossNotice(notice)
    }
    if (insideDetails) return
    FeedbackPill(
        stringResource(
            if (notice.priorUncertainty) {
                R.string.home_test_uncertain_notice
            } else {
                R.string.home_test_login_notice
            }
        ),
        accessible = true,
        modifier = modifier.navigationBarsPadding().padding(
            bottom = 24.dp,
            start = 24.dp,
            end = 24.dp
        )
            .widthIn(max = 280.dp)
    )
}

@Composable
private fun PairingCompletion(entry: PairingEntryState, state: HomeState, complete: () -> Unit) {
    LaunchedEffect(entry.activatedPairingId, state.targets) {
        if (entry.activatedPairingId != null || state.targets.any { it.keyUsable }) {
            complete()
        }
    }
}

private fun PairingEntryState.finishesSetup(onboarding: Boolean) =
    onboarding || (host == PairingHost.Onboarding && page == PairingEntryPage.Success)

private fun HomeState.needsPairingLogin(onboarding: Boolean, entry: PairingEntryState): Boolean =
    (onboarding && (needsLogin() || entry.awaitingRestoration)) ||
        (authorization == AuthorizationState.Ready && entry.awaitingRestoration)

private fun PairingEntryState.isVisible(state: HomeState): Boolean =
    page != PairingEntryPage.Idle && !awaitingRestoration && !state.needsLogin() &&
        state.authorization != AuthorizationState.RegistrationRevoked

private fun HomeState.needsLogin(): Boolean = authorization == AuthorizationState.LoginRequired ||
    authorization == AuthorizationState.RecoveryRequired

@Composable
private fun PairingEntryNotices(
    entry: PairingEntryState,
    state: HomeState,
    pairing: PairingEntryViewModel,
    onDuplicate: () -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(state.authorization, state.owner, state.generation) {
        when {
            state.authorization == AuthorizationState.RegistrationRevoked -> pairing.abandon()
            state.needsLogin() -> pairing.pauseForLogin()
            else -> pairing.foreground(state)
        }
    }
    LaunchedEffect(entry.highlightUntil) {
        if (entry.duplicatePairingId != null) {
            onDuplicate()
        }
    }
    LaunchedEffect(entry.page, entry.problem) {
        if (entry.page == PairingEntryPage.Idle && entry.problem != null) {
            Toast.makeText(
                context,
                pairingProblemText(checkNotNull(entry.problem)),
                Toast.LENGTH_LONG
            ).show()
            pairing.dismissNotice()
        }
    }
}

@Composable
private fun HomeDestination(
    state: HomeState,
    smsGranted: Boolean,
    smsRecovery: SmsRecovery,
    home: HomeViewModel,
    onRestoreSms: () -> Unit,
    onAdd: () -> Unit,
    highlightedPairingId: String?,
    onRecover: (() -> Unit)?,
    settings: @Composable (onDismiss: () -> Unit) -> Unit,
    recoveryNotice: TestMessageLoginLossNotice?
) {
    val settingsOpen by home.settingsOpen.collectAsState()
    val restoration by home.loginRestoration.collectAsState()
    if (restoration.showsLoginScreen()) {
        HomeLoginScreen(
            restoration,
            onRetry = home::restoreLogin,
            onBack = home::leaveLogin
        )
    } else {
        HomeScreen(
            state,
            smsGranted,
            smsRecovery,
            home = home,
            onRestoreSms = onRestoreSms,
            onAdd = onAdd,
            highlightedPairingId = highlightedPairingId,
            onRecover = onRecover,
            onSettings = { home.showSettings(true) },
            recoveryNotice = recoveryNotice
        )
    }
    if (settingsOpen && state.authorization != AuthorizationState.RegistrationRevoked) {
        settings { home.showSettings(false) }
    }
}
