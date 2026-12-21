package com.buddylabs.pinglide.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalAccessibilityManager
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
import com.buddylabs.pinglide.ui.components.FeedbackPill
import com.buddylabs.pinglide.ui.components.LoadingEmblem
import com.buddylabs.pinglide.ui.components.RingedEmblem
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.components.TEST_NOTICE_MILLIS
import kotlinx.coroutines.delay

@Composable
internal fun HomeLoginScreen(state: RestorationState, onRetry: () -> Unit, onBack: () -> Unit) {
    val loading = state == RestorationState.Loading
    val strings = when (state) {
        RestorationState.Loading -> R.string.home_login_loading to R.string.home_login_loading_copy

        RestorationState.Unavailable ->
            R.string.home_login_unavailable to R.string.home_login_unavailable_copy

        RestorationState.AccountMismatch ->
            R.string.home_login_mismatch to R.string.home_login_mismatch_copy

        else -> R.string.home_login_error to R.string.home_login_error_copy
    }
    val title = stringResource(strings.first)
    val titleFocus = remember { FocusRequester() }
    BackHandler { if (!loading) onBack() }
    LaunchedEffect(state) { titleFocus.requestFocus() }
    ScreenLayout {
        HomeLoginHeader(onBack, loading)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(
                    when (state) {
                        RestorationState.Loading -> PaddingValues(top = 12.dp, bottom = 53.dp)
                        else -> PaddingValues(top = 12.dp, bottom = 63.dp)
                    }
                ).semantics {
                    paneTitle = title
                    liveRegion = LiveRegionMode.Polite
                },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            HomeLoginEmblem(loading)
            HomeLoginText(
                title,
                stringResource(strings.second),
                titleFocus,
                state
            )
        }
        if (!loading) HomeLoginAction(onRetry)
    }
}

@Composable
private fun HomeLoginAction(onRetry: () -> Unit) {
    Button(
        onClick = onRetry,
        modifier = Modifier.fillMaxWidth().imePadding().heightIn(min = 48.dp)
    ) {
        HomeActionLabel(R.drawable.ic_account_circle, R.string.home_login_action)
    }
}

@Composable
private fun HomeLoginHeader(onBack: () -> Unit, loading: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp).heightIn(min = 64.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onBack,
            enabled = !loading,
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Icon(
                painterResource(R.drawable.ic_back_chevron),
                stringResource(R.string.setup_back),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = 20.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight(740),
                letterSpacing = (-0.7).sp
            )
        )
    }
}

@Composable
private fun HomeLoginEmblem(loading: Boolean) {
    if (!loading) {
        RingedEmblem(RoundedCornerShape(44.dp)) {
            Icon(
                painterResource(R.drawable.ic_account_circle),
                null,
                Modifier.size(54.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(222.dp).border(1.dp, colors.primary.copy(alpha = 0.22f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        LoadingEmblem(Modifier.size(196.dp)) {
            Box(
                Modifier.size(92.dp).background(
                    colors.surfaceContainerHigh,
                    RoundedCornerShape(28.dp)
                ),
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
    }
}

@Composable
private fun HomeLoginText(
    title: String,
    description: String,
    titleFocus: FocusRequester,
    state: RestorationState
) {
    val typography = MaterialTheme.typography
    val titleSpacing = when (state) {
        RestorationState.Loading -> 17.dp
        else -> 7.dp
    }
    Text(
        title,
        style = typography.headlineMedium.copy(
            fontSize = 26.sp,
            lineHeight = 30.sp,
            fontWeight = FontWeight(750),
            letterSpacing = (-1.17).sp
        ),
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = titleSpacing)
            .focusRequester(titleFocus).focusable().semantics { heading() }
    )
    Text(
        description,
        modifier = Modifier.padding(top = 12.dp).widthIn(max = 305.dp),
        style = typography.bodyMedium.copy(
            lineHeight = 22.sp
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
}

@Composable
internal fun LoginRestorationNotice(
    state: RestorationState,
    ready: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (state != RestorationState.Restored || !ready) return
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(state) {
        delay(
            accessibility?.calculateRecommendedTimeoutMillis(
                TEST_NOTICE_MILLIS,
                containsText = true
            ) ?: TEST_NOTICE_MILLIS
        )
        onDismiss()
    }
    FeedbackPill(
        stringResource(R.string.home_login_restored),
        accessible = true,
        modifier = modifier.widthIn(max = 280.dp)
    )
}
