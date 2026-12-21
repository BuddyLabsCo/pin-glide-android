package com.buddylabs.pinglide.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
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
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.ui.components.RingedEmblem
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.home.HomeLoginScreen
import com.buddylabs.pinglide.ui.home.HomeViewModel
import com.buddylabs.pinglide.ui.onboarding.CompactSetupButton

internal fun RestorationState.showsLoginScreen(): Boolean = when (this) {
    RestorationState.Loading, RestorationState.Error, RestorationState.Unavailable,
    RestorationState.CannotRestore -> true

    else -> false
}

@Composable
internal fun PairingLoginRecovery(home: HomeViewModel, onBackground: () -> Unit) {
    val restoration by home.loginRestoration.collectAsState()
    if (restoration.showsLoginScreen()) {
        HomeLoginScreen(restoration, home::restoreLogin, home::leaveLogin)
        return
    }
    BackHandler(onBack = onBackground)
    PairingLoginExpiredScreen(home::restoreLogin)
}

@Composable
internal fun PairingLoginExpiredScreen(onLogin: () -> Unit) {
    val title = stringResource(R.string.pairing_login_title)
    val warning = colorResource(R.color.setup_on_warning)
    val colors = MaterialTheme.colorScheme
    ScreenLayout {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(top = 12.dp, bottom = 53.dp)
                .semantics {
                    paneTitle = title
                    liveRegion = LiveRegionMode.Polite
                },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            RingedEmblem(CircleShape, containerColor = Color.Transparent) {
                Box(
                    Modifier.size(92.dp).background(colors.surfaceContainerHigh, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painterResource(R.drawable.ic_account),
                        null,
                        Modifier.size(54.dp),
                        tint = colors.onSurfaceVariant
                    )
                }
            }
            Row(
                Modifier.padding(top = 21.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(Modifier.size(18.dp, 2.dp).background(warning, CircleShape))
                Text(
                    stringResource(R.string.pairing_login_eyebrow),
                    color = warning,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight(800),
                    letterSpacing = 1.21.sp
                )
            }
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontSize = 26.sp,
                    lineHeight = 30.sp,
                    fontWeight = FontWeight(750),
                    letterSpacing = (-1.17).sp
                ),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                stringResource(R.string.pairing_login_copy),
                modifier = Modifier.padding(top = 8.dp).widthIn(max = 306.dp),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    letterSpacing = 0.sp
                ),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
        CompactSetupButton(R.string.pairing_login_action, R.drawable.ic_account_circle, onLogin)
    }
}
