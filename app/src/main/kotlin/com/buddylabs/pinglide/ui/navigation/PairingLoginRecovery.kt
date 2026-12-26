package com.buddylabs.pinglide.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.AuthorizationState
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.domain.pairing.HomeState
import com.buddylabs.pinglide.domain.pairing.PairingEntryPage
import com.buddylabs.pinglide.domain.pairing.PairingEntryState
import com.buddylabs.pinglide.ui.components.AccountAvatar
import com.buddylabs.pinglide.ui.components.LocalAccountState
import com.buddylabs.pinglide.ui.components.RingedEmblem
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.home.HomeActionLabel
import com.buddylabs.pinglide.ui.home.HomeLoginScreen
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.pairing.PairingEntryViewModel
import com.buddylabs.pinglide.ui.pairing.PairingScreen

internal fun RestorationState.showsLoginScreen(): Boolean = when (this) {
    RestorationState.Loading, RestorationState.Error, RestorationState.Unavailable,
    RestorationState.CannotRestore -> true

    else -> false
}

@Composable
internal fun PairingRecoveryDestination(
    entry: PairingEntryState,
    state: HomeState,
    home: HomeViewModel,
    pairing: PairingEntryViewModel,
    onBackground: () -> Unit,
    onLeave: () -> Unit
) {
    val uncertain = entry.page == PairingEntryPage.Progress && !entry.recoveringReceiver
    if (state.authorization == AuthorizationState.Ready && entry.awaitingRestoration) {
        if (uncertain) {
            PairingScreen(entry, pairing, onLeave)
        } else {
            BackHandler(onBack = pairing::abandon)
            PairingRecoveryContent(
                R.string.pairing_recovery_title,
                if (entry.pending) {
                    R.string.pairing_recovery_checking
                } else {
                    R.string.pairing_recovery_retry
                },
                eyebrow = null,
                actionLabel = R.string.pairing_recheck,
                icon = R.drawable.ic_refresh,
                onAction = pairing::recheck,
                enabled = !entry.pending,
                onLeave = pairing::abandon
            )
        }
        return
    }
    val restoration by home.loginRestoration.collectAsState()
    if (restoration.showsLoginScreen()) {
        HomeLoginScreen(restoration, home::restoreLogin, home::leaveLogin)
        return
    }
    BackHandler(onBack = onBackground)
    PairingLoginExpiredScreen(uncertain, home::restoreLogin)
}

@Composable
internal fun PairingLoginExpiredScreen(uncertain: Boolean = false, onLogin: () -> Unit) {
    PairingRecoveryContent(
        R.string.pairing_login_title,
        if (uncertain) R.string.pairing_login_uncertain_copy else R.string.pairing_login_copy,
        R.string.pairing_login_eyebrow,
        R.string.pairing_login_action,
        R.drawable.ic_account_circle,
        onLogin
    )
}

@Composable
private fun PairingRecoveryContent(
    @StringRes titleId: Int,
    @StringRes copyId: Int,
    @StringRes eyebrow: Int?,
    @StringRes actionLabel: Int,
    @DrawableRes icon: Int,
    onAction: () -> Unit,
    enabled: Boolean = true,
    onLeave: (() -> Unit)? = null
) {
    val title = stringResource(titleId)
    val warning = colorResource(R.color.setup_on_warning)
    val colors = MaterialTheme.colorScheme
    ScreenLayout(hasBottomActions = true) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(top = 12.dp, bottom = 48.dp)
                .semantics {
                    paneTitle = title
                    liveRegion = LiveRegionMode.Polite
                },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val account = LocalAccountState.current
            RingedEmblem(
                CircleShape,
                containerColor = Color.Transparent.takeIf { account.established }
            ) {
                AccountAvatar(if (account.established) 92.dp else 54.dp, account)
            }
            if (eyebrow != null) {
                Row(
                    Modifier.padding(top = 22.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Spacer(Modifier.size(18.dp, 2.dp).background(warning, CircleShape))
                    Text(
                        stringResource(eyebrow),
                        color = warning,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight(800),
                        letterSpacing = 1.21.sp
                    )
                }
            }
            Text(
                title,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontSize = 26.sp,
                    lineHeight = 30.sp,
                    fontWeight = FontWeight(750),
                    letterSpacing = (-1.17).sp
                ),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                stringResource(copyId),
                modifier = Modifier.padding(top = 4.dp).widthIn(max = 306.dp),
                style = MaterialTheme.typography.bodySmall.copy(
                    lineHeight = 18.sp,
                    letterSpacing = 0.sp
                ),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
        Button(
            onClick = onAction,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().imePadding().heightIn(min = 48.dp)
        ) {
            HomeActionLabel(icon, actionLabel)
        }
        if (onLeave != null) {
            TextButton(onClick = onLeave, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pairing_return))
            }
        }
    }
}
