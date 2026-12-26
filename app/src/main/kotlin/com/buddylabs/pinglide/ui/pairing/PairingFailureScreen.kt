package com.buddylabs.pinglide.ui.pairing

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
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
import com.buddylabs.pinglide.domain.pairing.PairingEntryProblem
import com.buddylabs.pinglide.domain.pairing.PairingEntryState
import com.buddylabs.pinglide.domain.pairing.PairingHost
import com.buddylabs.pinglide.ui.components.RingedEmblem

@Composable
internal fun PairingFailureScreen(
    state: PairingEntryState,
    onRetry: () -> Unit,
    onLeave: () -> Unit
) {
    val onboarding = state.host == PairingHost.Onboarding
    val (heading, eyebrow, description) = when {
        state.recoveringReceiver && state.problem == PairingEntryProblem.Unconfirmed -> Triple(
            R.string.receiver_unconfirmed,
            R.string.pairing_recover_receiver,
            R.string.pairing_recovery_unconfirmed_copy
        )

        state.recoveringReceiver -> Triple(
            R.string.receiver_failed,
            R.string.pairing_recover_receiver,
            R.string.receiver_failed_copy
        )

        onboarding -> Triple(
            R.string.pairing_failed_title,
            R.string.pairing_failure_uncommitted,
            R.string.pairing_failure_onboarding_copy
        )

        else -> Triple(
            R.string.pairing_failed_title,
            R.string.pairing_failure_inactive,
            R.string.pairing_failure_home_copy
        )
    }
    val title = stringResource(heading)
    PairingResultLayout(
        title,
        bodyBottomPadding = 44.dp,
        body = { PairingFailureContent(title, eyebrow, description) },
        actions = { PairingFailureActions(state.pending, onboarding, onRetry, onLeave) }
    )
}

@Composable
private fun PairingFailureActions(
    pending: Boolean,
    onboarding: Boolean,
    onRetry: () -> Unit,
    onLeave: () -> Unit
) {
    Button(
        onClick = onRetry,
        enabled = !pending,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp)
    ) {
        Icon(painterResource(R.drawable.ic_refresh), null, Modifier.size(20.dp))
        Spacer(Modifier.size(8.dp))
        Text(stringResource(R.string.pairing_failure_retry), fontWeight = FontWeight.Bold)
    }
    TextButton(
        onClick = onLeave,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) {
        Text(
            stringResource(
                if (onboarding) R.string.pairing_later else R.string.pairing_home_return
            ),
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun PairingFailureContent(
    title: String,
    @StringRes eyebrow: Int,
    @StringRes description: Int
) {
    val warning = colorResource(R.color.setup_on_warning)
    val titleFocus = remember { FocusRequester() }
    LaunchedEffect(title) { titleFocus.requestFocus() }
    RingedEmblem(
        RoundedCornerShape(44.dp),
        containerColor = colorResource(R.color.setup_warning_container)
    ) {
        Icon(painterResource(R.drawable.ic_cloud_off), null, Modifier.size(54.dp), tint = warning)
    }
    Row(
        modifier = Modifier.padding(top = 22.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(Modifier.size(18.dp, 2.dp).background(warning, RoundedCornerShape(1.dp)))
        Text(
            stringResource(eyebrow),
            color = warning,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.21.sp
            )
        )
    }
    Text(
        title,
        modifier = Modifier.focusRequester(titleFocus).focusable().semantics { heading() },
        style = MaterialTheme.typography.headlineSmall.copy(
            fontSize = 26.sp,
            lineHeight = 30.sp,
            fontWeight = FontWeight(750),
            letterSpacing = (-1.17).sp,
            textAlign = TextAlign.Center
        )
    )
    Text(
        stringResource(description),
        modifier = Modifier.padding(top = 4.dp).widthIn(max = 306.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = 12.sp,
            lineHeight = 18.sp,
            letterSpacing = 0.sp,
            textAlign = TextAlign.Center
        )
    )
}
