package com.buddylabs.pinglide.ui.settings

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.AccountNoticeSource
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.AccountState
import com.buddylabs.pinglide.domain.identity.AccountSwitchState
import com.buddylabs.pinglide.ui.components.AccountAvatar
import com.buddylabs.pinglide.ui.components.ConfirmationDialog
import com.buddylabs.pinglide.ui.components.ConfirmationDialogEmblem
import com.buddylabs.pinglide.ui.components.ConfirmationDialogHeading
import kotlinx.coroutines.delay

@Composable
internal fun AccountScreen(account: AccountSession, onBack: () -> Unit, onLogout: () -> Unit) {
    val state by account.state.collectAsState()
    val switchState by account.switchState.collectAsState()
    LaunchedEffect(account) { account.open() }
    val noticeGeneration = rememberFailureNotice(state.notice?.generation)
    val message = if (state.notice?.source == AccountNoticeSource.Switch) {
        R.string.account_switch_failed
    } else {
        R.string.account_error
    }
    AccountPage(noticeGeneration, onBack, noticeText = message) {
        AccountScreenContent(state, switchState, onLogout, account::switchAccount)
    }
}

@Composable
private fun rememberFailureNotice(failureGeneration: Long?): Long? {
    val accessibility = LocalAccessibilityManager.current
    var noticeGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var deadline by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(failureGeneration) {
        if (failureGeneration != noticeGeneration) {
            noticeGeneration = failureGeneration
            val now = SystemClock.elapsedRealtime()
            val timeout = accessibility?.calculateRecommendedTimeoutMillis(
                4_000L,
                containsText = true
            ) ?: 4_000L
            deadline = if (failureGeneration != null) {
                now + timeout.coerceAtMost(Long.MAX_VALUE - now)
            } else {
                0L
            }
        }
        if (failureGeneration != null && deadline != 0L) {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            deadline = 0L
        }
    }
    return failureGeneration?.takeIf {
        it == noticeGeneration && deadline > SystemClock.elapsedRealtime()
    }
}

private enum class AccountExitAction(
    val label: Int,
    val title: Int,
    val description: Int,
    val icon: Int,
    val tag: String
) {
    Logout(
        R.string.account_logout,
        R.string.account_logout_title,
        R.string.account_logout_description,
        R.drawable.ic_logout,
        "settings-account-logout"
    ),
    Switch(
        R.string.account_switch,
        R.string.account_switch_title,
        R.string.account_switch_description,
        R.drawable.ic_account,
        "settings-account-switch"
    )
}

private data class AccountExitSelection(
    val action: AccountExitAction,
    val focus: FocusRequester,
    val confirm: () -> Unit
)

@Composable
private fun AccountScreenContent(
    state: AccountState,
    switchState: AccountSwitchState,
    onLogout: () -> Unit,
    onSwitch: () -> Unit
) {
    var selected by remember { mutableStateOf<AccountExitSelection?>(null) }
    val logoutFocus = remember { FocusRequester() }
    val switchFocus = remember { FocusRequester() }
    val pending = switchState == AccountSwitchState.Pending
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        AccountProfileCard(state)
        AccountExitRow(AccountExitAction.Logout, logoutFocus, pending) {
            selected = AccountExitSelection(AccountExitAction.Logout, logoutFocus, onLogout)
        }
        AccountExitRow(AccountExitAction.Switch, switchFocus, pending) {
            selected = AccountExitSelection(AccountExitAction.Switch, switchFocus, onSwitch)
        }
    }
    selected?.let { selection ->
        AccountExitConfirmationDialog(
            selection.action,
            onCancel = {
                selected = null
                selection.focus.requestFocus()
            },
            onConfirm = {
                selected = null
                selection.confirm()
            }
        )
    }
}

@Composable
private fun AccountExitConfirmationDialog(
    action: AccountExitAction,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    val title = stringResource(action.title)
    val colors = MaterialTheme.colorScheme
    ConfirmationDialog(
        pane = title,
        description = stringResource(action.description),
        onDismiss = onCancel,
        emblem = {
            ConfirmationDialogEmblem(
                painterResource(action.icon),
                colors.primaryContainer,
                colors.primary,
                24.dp
            )
        },
        heading = { ConfirmationDialogHeading(title) }
    ) {
        AccountExitConfirmationActions(stringResource(action.label), onCancel, onConfirm)
    }
}

@Composable
private fun AccountExitConfirmationActions(
    label: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    val cancelFocus = remember { FocusRequester() }
    val padding = PaddingValues(horizontal = 22.dp)
    TextButton(
        onClick = onCancel,
        modifier = Modifier.heightIn(min = 48.dp).focusRequester(cancelFocus),
        contentPadding = padding
    ) {
        Text(stringResource(R.string.setup_cancel), fontWeight = FontWeight.Bold)
    }
    Button(
        onClick = onConfirm,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = padding
    ) {
        Text(label, fontWeight = FontWeight.Bold)
    }
    LaunchedEffect(Unit) { cancelFocus.requestFocus() }
}

@Composable
private fun AccountProfileCard(state: AccountState) {
    SettingsCard(Modifier.testTag("settings-account-profile")) {
        Row(
            Modifier.padding(15.dp),
            horizontalArrangement = Arrangement.spacedBy(13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AccountAvatar(46.dp, state)
            Column(
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                val hasNickname = state.nickname != null
                Text(
                    when {
                        hasNickname -> checkNotNull(state.nickname)
                        state.loading -> stringResource(R.string.account_loading)
                        else -> stringResource(R.string.settings_account)
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 18.sp,
                    letterSpacing = 0.sp,
                    maxLines = if (hasNickname) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis
                )
                if (hasNickname) {
                    val subtitle = if (state.loading) {
                        R.string.account_loading
                    } else {
                        R.string.settings_account
                    }
                    Text(
                        stringResource(subtitle),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountExitRow(
    action: AccountExitAction,
    focus: FocusRequester,
    pending: Boolean,
    onClick: () -> Unit
) {
    val switching = action == AccountExitAction.Switch
    val notice = if (switching) {
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    } else {
        Modifier
    }
    SettingsCard(
        modifier = Modifier.testTag(action.tag),
        contentColor = colorResource(R.color.error_emblem)
    ) {
        SettingsListRow(
            title = stringResource(
                if (switching && pending) R.string.account_switch_pending else action.label
            ),
            modifier = Modifier.focusRequester(focus)
                .clickable(enabled = !pending, role = Role.Button, onClick = onClick).then(notice),
            leading = { Icon(painterResource(action.icon), null, Modifier.size(20.dp)) },
            trailing = { Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(20.dp)) }
        )
    }
}
