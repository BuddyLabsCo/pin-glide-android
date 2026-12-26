package com.buddylabs.pinglide.ui.onboarding

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.LoginState
import com.buddylabs.pinglide.ui.components.BrandIcon
import com.buddylabs.pinglide.ui.components.LoadingEmblem
import com.buddylabs.pinglide.ui.components.RingedEmblem
import com.buddylabs.pinglide.ui.components.ScreenLayout

@Composable
fun AccountLoginScreen(
    state: LoginState,
    onLogin: () -> Unit,
    onRetryStorage: () -> Unit,
    onBack: () -> Unit,
    onCancellationShown: () -> Unit = {}
) {
    when (state) {
        LoginState.Entry, LoginState.Cancelled -> {
            val context = LocalContext.current
            LaunchedEffect(state) {
                if (state == LoginState.Cancelled) {
                    Toast.makeText(
                        context,
                        R.string.setup_account_cancelled,
                        Toast.LENGTH_SHORT
                    ).show()
                    onCancellationShown()
                }
            }
            AccountSignInScreen(onLogin)
        }

        LoginState.Loading -> {
            val title = stringResource(R.string.setup_account_loading)
            LoginStatusLayout(
                title = title,
                spacing = 44.dp,
                action = {}
            ) {
                LoadingEmblem(Modifier.size(168.dp).rotate(180f)) {
                    BrandIcon(Modifier.size(92.dp), RoundedCornerShape(28.dp))
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LoginStatusHeading(
                        title,
                        MaterialTheme.typography.headlineMedium.copy(
                            fontSize = 26.sp,
                            lineHeight = 30.sp,
                            fontWeight = FontWeight(750),
                            letterSpacing = (-1.17).sp
                        )
                    )
                    Text(
                        stringResource(R.string.setup_account_loading_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }

        LoginState.Restoring -> {
            val title = stringResource(R.string.setup_identity_loading)
            LoginStatusLayout(
                title = title,
                spacing = 24.dp,
                action = {
                    LoginBusyAction(
                        label = stringResource(R.string.setup_back),
                        onClick = onBack,
                        verticalPadding = 16.dp
                    )
                }
            ) {
                CircularProgressIndicator()
                LoginStatusHeading(title, MaterialTheme.typography.headlineLarge)
            }
        }

        LoginState.Error, LoginState.Unavailable, LoginState.RestorationError ->
            AccountSignInFailureScreen(onLogin)

        LoginState.StorageError -> LoginStorageErrorScreen(onRetryStorage, onBack)

        LoginState.FirstDevice, LoginState.Welcome, LoginState.Revoked -> Unit
    }
}

@Composable
private fun AccountSignInScreen(onLogin: () -> Unit) {
    CompactSetupStepScreen(
        step = 4,
        title = R.string.setup_account_title,
        description = R.string.setup_account_description,
        emblem = {
            RingedEmblem(RoundedCornerShape(44.dp)) {
                Icon(
                    painterResource(R.drawable.ic_account_circle),
                    contentDescription = null,
                    modifier = Modifier.size(54.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    ) {
        CompactSetupButton(R.string.setup_account_sign_in, R.drawable.ic_chevron, onLogin)
    }
}

@Composable
private fun AccountSignInFailureScreen(onRetry: () -> Unit) {
    CompactSetupStepScreen(
        step = 4,
        title = R.string.setup_account_error_title,
        description = R.string.setup_account_error_description,
        emblem = {
            RingedEmblem(RoundedCornerShape(44.dp), error = true) {
                Icon(
                    painterResource(R.drawable.ic_error_filled),
                    contentDescription = null,
                    modifier = Modifier.size(54.dp),
                    tint = colorResource(R.color.error_emblem)
                )
            }
        },
        compactDescription = true
    ) {
        CompactSetupButton(R.string.setup_account_retry, R.drawable.ic_refresh, onRetry)
    }
}

@Composable
private fun LoginStorageErrorScreen(onRetryStorage: () -> Unit, onBack: () -> Unit) {
    SetupStepScreen(
        step = 4,
        icon = R.drawable.ic_info,
        title = R.string.setup_identity_unavailable_title,
        description = R.string.setup_identity_unavailable_description,
        onBack = onBack,
        error = true
    ) {
        Button(
            onClick = onRetryStorage,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
        ) {
            Text(stringResource(R.string.setup_check_again))
        }
    }
}

@Composable
private fun LoginStatusLayout(
    title: String,
    spacing: Dp,
    action: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    ScreenLayout(hasBottomActions = true) {
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .semantics {
                    paneTitle = title
                    liveRegion = LiveRegionMode.Polite
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterVertically),
            content = { content() }
        )
        action()
    }
}

@Composable
private fun LoginStatusHeading(title: String, style: TextStyle) {
    Text(
        title,
        modifier = Modifier.semantics { heading() },
        style = style.copy(textAlign = TextAlign.Center)
    )
}

@Composable
private fun LoginBusyAction(
    label: String,
    onClick: () -> Unit,
    style: TextStyle = MaterialTheme.typography.labelLarge,
    verticalPadding: Dp = 0.dp
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(vertical = verticalPadding)
            .heightIn(min = 48.dp)
    ) {
        Text(label, style = style)
    }
}
