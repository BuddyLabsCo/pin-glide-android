package com.buddylabs.pinglide.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.RestorationState
import com.buddylabs.pinglide.ui.components.AccountAvatar
import com.buddylabs.pinglide.ui.components.LocalAccountState
import com.buddylabs.pinglide.ui.components.RingedEmblem
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.home.HomeActionLabel
import com.buddylabs.pinglide.ui.home.HomeLoginScreen
import com.buddylabs.pinglide.ui.home.HomeViewModel

@Composable
internal fun PairingLoginRecovery(home: HomeViewModel, onBackground: () -> Unit) {
    val restoration by home.loginRestoration.collectAsState()
    if (restoration != RestorationState.Idle && restoration != RestorationState.Restored) {
        HomeLoginScreen(restoration, home::restoreLogin, home::cancelLogin, home::leaveLogin)
        return
    }
    BackHandler(onBack = onBackground)
    ScreenLayout {
        val account = LocalAccountState.current
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(top = 12.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            RingedEmblem(
                CircleShape,
                containerColor = Color.Transparent.takeIf { account.established }
            ) {
                AccountAvatar(if (account.established) 92.dp else 54.dp, account)
            }
            val warning = colorResource(R.color.setup_on_warning)
            Row(
                Modifier.padding(top = 22.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Spacer(Modifier.width(18.dp).height(2.dp).background(warning, CircleShape))
                Text(
                    stringResource(R.string.pairing_login_status),
                    color = warning,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight(800),
                    letterSpacing = 1.21.sp
                )
            }
            Text(
                stringResource(R.string.pairing_login_title),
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
                stringResource(R.string.pairing_login_copy),
                style = MaterialTheme.typography.bodySmall.copy(
                    lineHeight = 18.sp,
                    letterSpacing = 0.sp
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp).widthIn(max = 306.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
            )
        }
        Button(
            onClick = home::restoreLogin,
            modifier = Modifier.fillMaxWidth().imePadding().heightIn(min = 48.dp)
        ) {
            HomeActionLabel(R.drawable.ic_account_circle, R.string.pairing_login_action)
        }
    }
}
