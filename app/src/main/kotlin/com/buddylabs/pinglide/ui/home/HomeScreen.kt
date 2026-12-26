package com.buddylabs.pinglide.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.forwarding.TestMessageLoginLossNotice
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.pairing.HomeReadiness
import com.buddylabs.pinglide.domain.pairing.HomeState
import com.buddylabs.pinglide.domain.pairing.PairingChange
import com.buddylabs.pinglide.domain.pairing.TargetDevice
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.components.WarningInfoCard
import java.time.Instant
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    state: HomeState,
    smsGranted: Boolean,
    smsRecovery: SmsRecovery,
    home: HomeViewModel,
    onRestoreSms: () -> Unit,
    onAdd: () -> Unit,
    onSettings: () -> Unit,
    highlightedPairingId: String? = null,
    onRecover: (() -> Unit)? = null,
    recoveryNotice: TestMessageLoginLossNotice? = null
) {
    val readiness = state.readiness(smsGranted)
    val action by home.action.collectAsState()
    val restoration by home.loginRestoration.collectAsState()
    val listState = rememberLazyListState()
    val density = LocalDensity.current.density
    val outlineClearance = (TargetOutlineClearance.value * density).roundToInt()
    var selectedId by rememberSaveable(state.owner) { mutableStateOf<String?>(null) }
    var lastSelectedId by rememberSaveable(state.owner) { mutableStateOf<String?>(null) }
    var restoreFocus by remember { mutableStateOf(false) }
    val rowFocus = remember { FocusRequester() }
    val headingFocus = remember { FocusRequester() }
    val loginRequired = readiness == HomeReadiness.LoginRequired
    val selectedPairingId = if (loginRequired) recoveryNotice?.pairingId else selectedId
    val selected = state.targets.find { it.pairingId == selectedPairingId }
    val selectedAction = action.forTarget(selectedPairingId, state.owner)
    val dismiss = {
        home.showTestTarget(null)
        selectedId = null
        restoreFocus = true
    }
    LaunchedEffect(
        selectedPairingId,
        loginRequired,
        state.owner,
        state.generation,
        selected?.alias,
        selected?.keyUsable
    ) {
        if (loginRequired) {
            selectedId = null
            home.clearAction()
            home.hideTestForLoginLoss()
        } else {
            home.showTestTarget(selectedPairingId)
        }
    }
    LaunchedEffect(highlightedPairingId) {
        if (highlightedPairingId != null) {
            selectedId = null
            lastSelectedId = highlightedPairingId
            withFrameNanos { }
            listState.revealTarget(
                state.targets.indexOfFirst { it.pairingId == highlightedPairingId },
                highlightedPairingId,
                outlineClearance
            )
        }
    }
    LaunchedEffect(restoreFocus) {
        if (restoreFocus) {
            listState.revealTarget(
                state.targets.indexOfFirst {
                    it.pairingId == lastSelectedId
                },
                lastSelectedId
            )
            withFrameNanos { }
            val restored = try {
                rowFocus.requestFocus()
            } catch (_: IllegalStateException) {
                false
            }
            if (!restored) headingFocus.requestFocus()
            restoreFocus = false
        }
    }
    LaunchedEffect(selectedAction.result) {
        if (selectedAction.result == PairingChange.Removed) dismiss()
    }
    if (selectedPairingId != null && selected == null && state.listed && !selectedAction.pending &&
        selectedAction.result != PairingChange.Removed
    ) {
        BackHandler(onBack = dismiss)
        TargetGone(onDismiss = dismiss, onAdd = {
            dismiss()
            onAdd()
        })
        return
    }
    val now by rememberPresenceTime(state.targets)
    HomeContent(
        state, readiness, action, smsGranted, smsRecovery, onRestoreSms,
        home::refresh, { pairingId, enabled ->
            home.select(state, pairingId, enabled)
        },
        onOpen = {
            home.clearAction()
            lastSelectedId = it
            selectedId = it
        },
        onAdd,
        home::restoreLogin,
        {
            dismiss()
            onSettings()
        },
        lastSelectedId,
        rowFocus,
        headingFocus,
        listState,
        highlightedPairingId,
        rememberDuplicateNotice(highlightedPairingId, state.owner),
        now,
        restoration,
        home::dismissLoginNotice,
        onRecover
    )
    SmsRecoveryNotice(state, smsGranted, smsRecovery, home::dismissSmsFeedback)
    if (selected != null) {
        TargetDetailsSheet(
            selected,
            presenceLabel = targetPresence(selected, now),
            otherAliases = state.targets.filter {
                it.pairingId != selected.pairingId
            }.map { it.alias },
            action = selectedAction,
            testMessage = home.testMessage,
            onSelect = { home.select(state, selected.pairingId, it) },
            onRename = { home.rename(state, selected.pairingId, it) },
            onRemove = { home.remove(state, selected.pairingId) },
            onClearAction = home::clearAction,
            onDismiss = dismiss,
            recoveryNotice = recoveryNotice?.outcome
        )
    }
}

@Composable
private fun rememberPresenceTime(targets: List<TargetDevice>): State<Instant> =
    produceState(Instant.now(), targets) {
        while (targets.isNotEmpty()) {
            value = Instant.now()
            delay(60_000)
        }
    }

@Composable
private fun HomeContent(
    state: HomeState,
    readiness: HomeReadiness,
    action: TargetAction,
    smsGranted: Boolean,
    smsRecovery: SmsRecovery,
    onRestoreSms: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (String, Boolean) -> Unit,
    onOpen: (String) -> Unit,
    onAdd: () -> Unit,
    onRestoreLogin: () -> Unit,
    onSettings: () -> Unit,
    lastSelectedId: String?,
    rowFocus: FocusRequester,
    headingFocus: FocusRequester,
    listState: LazyListState,
    highlightedPairingId: String?,
    showDuplicateNotice: Boolean,
    now: Instant,
    restoration: RestorationState,
    onDismissRestoration: () -> Unit,
    onRecover: (() -> Unit)?
) {
    LaunchedEffect(Unit) { headingFocus.requestFocus() }
    val showListProgress = readiness == HomeReadiness.Unknown && state.refreshing &&
        !state.listed && !state.listRefreshFailed && state.targets.isEmpty()
    val allowActions = state.canShowPairingActions(readiness)
    val showAdd = allowActions && state.targets.size in 1..4
    val recover = onRecover.takeIf { allowActions }
    ScreenLayout(hasBottomActions = showAdd || recover != null) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val viewportHeight = maxHeight
            val compact = viewportHeight < 320.dp
            val addTop = if (compact) 8.dp else HomeAddTop
            Column(Modifier.fillMaxSize()) {
                HomeHeader(headingFocus, onSettings, compact)
                HomeRefreshContainer(
                    state,
                    showListProgress,
                    listState,
                    onRefresh,
                    Modifier.weight(1f),
                    enabled = readiness != HomeReadiness.LoginRequired
                ) { refreshHint ->
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = TargetOutlineClearance),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item(key = "home-summary") {
                            HomeSummary(
                                state,
                                readiness,
                                showListProgress,
                                smsGranted,
                                smsRecovery,
                                onRestoreSms,
                                onAdd,
                                onRestoreLogin,
                                refreshHint
                            )
                        }
                        items(state.targets, key = { it.pairingId }) { target ->
                            TargetRow(
                                target,
                                enabled = readiness != HomeReadiness.LoginRequired,
                                onOpen = { onOpen(target.pairingId) },
                                onSelect = { onSelect(target.pairingId, it) },
                                highlighted = target.pairingId == highlightedPairingId,
                                now = now,
                                modifier = if (target.pairingId == lastSelectedId) {
                                    Modifier.focusRequester(rowFocus)
                                } else {
                                    Modifier
                                }
                            )
                        }
                    }
                }
                HomeFooterNotice(
                    showDuplicateNotice,
                    action.result == PairingChange.Removed && action.owner == state.owner,
                    showAdd,
                    viewportHeight,
                    addTop,
                    restoration,
                    state,
                    onDismissRestoration
                )
                if (recover != null) {
                    TextButton(
                        onClick = recover,
                        modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp)
                    ) {
                        Text(stringResource(R.string.pairing_recover_receiver))
                    }
                }
                if (showAdd) {
                    AddDeviceAction(
                        onAdd,
                        Modifier.align(Alignment.End).padding(
                            top = addTop,
                            bottom = if (compact) 8.dp else HomeAddBottom
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun AddDeviceAction(onAdd: () -> Unit, modifier: Modifier) {
    FloatingActionButton(
        onClick = onAdd,
        modifier = modifier.heightIn(min = HomeAddHeight),
        shape = RoundedCornerShape(16.dp),
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary
    ) {
        HomeActionLabel(
            R.drawable.ic_add,
            R.string.home_add,
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun HomeSummary(
    state: HomeState,
    readiness: HomeReadiness,
    showListProgress: Boolean,
    smsGranted: Boolean,
    smsRecovery: SmsRecovery,
    onRestoreSms: () -> Unit,
    onAdd: () -> Unit,
    onRestoreLogin: () -> Unit,
    refreshHint: @Composable () -> Unit
) {
    val spacing = summarySpacing(state, readiness, showListProgress)
    val loginRequired = readiness == HomeReadiness.LoginRequired
    Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
        Column {
            Column(
                verticalArrangement = Arrangement.spacedBy(if (loginRequired) 12.dp else spacing)
            ) {
                HomeHero(state, readiness)
                if (loginRequired) {
                    Button(
                        onClick = onRestoreLogin,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) {
                        HomeActionLabel(R.drawable.ic_account_circle, R.string.home_login_action)
                    }
                } else if (!smsGranted) {
                    HomeSmsRecovery(state, smsRecovery == SmsRecovery.Pending, onRestoreSms)
                }
                if (state.hasCachedListFailure && !loginRequired) {
                    WarningInfoCard(R.string.home_cached_notice)
                }
            }
            refreshHint()
        }
        when {
            showListProgress -> HomeLoadingCard()

            readiness == HomeReadiness.Empty -> HomeEmptyCard(onAdd)

            state.listed || state.targets.isNotEmpty() -> {
                DeviceCount(state.targets.size)
                if (state.targets.isEmpty()) EmptyRegion(readiness, onAdd)
            }

            state.hasInitialListFailure(readiness) -> HomeListUnavailable()
        }
    }
}

private fun summarySpacing(state: HomeState, readiness: HomeReadiness, showListProgress: Boolean) =
    when {
        showListProgress || state.hasInitialListFailure(readiness) -> 0.dp

        readiness == HomeReadiness.LoginRequired -> 16.dp

        readiness == HomeReadiness.Empty || readiness == HomeReadiness.SmsRequired ||
            state.hasCachedListFailure -> 14.dp

        else -> 16.dp
    }

@Composable
private fun TargetGone(onDismiss: () -> Unit, onAdd: () -> Unit) {
    ScreenLayout {
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            Text(
                stringResource(R.string.home_gone_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                }
            )
            Text(stringResource(R.string.home_gone_copy))
            Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.home_return_list))
            }
            Button(onClick = onAdd, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.home_add_again))
            }
        }
    }
}

@Composable
private fun DeviceCount(count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            stringResource(R.string.home_devices),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight(730),
            modifier = Modifier.weight(1f).semantics { heading() }
        )
        Text(
            if (count >= 5) {
                stringResource(R.string.home_capacity)
            } else {
                stringResource(R.string.home_count, count)
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (count >= 5) {
                colorResource(R.color.home_capacity)
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun EmptyRegion(readiness: HomeReadiness, onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(stringResource(R.string.home_no_devices), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.home_add_instructions))
        if (canAdd(readiness)) {
            Button(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.home_add_first))
            }
        }
    }
}

private fun HomeState.canShowPairingActions(readiness: HomeReadiness) =
    listed && canAdd(readiness) && !hasCachedListFailure

private fun canAdd(readiness: HomeReadiness): Boolean =
    readiness != HomeReadiness.Revoked && readiness != HomeReadiness.LoginRequired &&
        readiness != HomeReadiness.Unknown
