package com.buddylabs.pinglide.ui.onboarding

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.ui.components.BrandIcon
import com.buddylabs.pinglide.ui.components.RingedEmblem
import com.buddylabs.pinglide.ui.components.ScreenHorizontalPadding
import com.buddylabs.pinglide.ui.components.ScreenLayout

@Composable
internal fun SmsPermissionScreen(
    onSettings: () -> Boolean,
    smsGranted: Boolean = false,
    onCheckAgain: (() -> Boolean)? = null,
    onBack: (() -> Unit)? = null
) {
    var permissionStillDenied by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(smsGranted) {
        if (smsGranted) permissionStillDenied = false
    }
    val descriptionStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 14.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp
    )
    CompactSetupStepScreen(
        step = 2,
        title = R.string.setup_sms_title,
        description = R.string.setup_sms_description,
        compactDescription = true,
        descriptionStyle = descriptionStyle,
        descriptionWidth = 252.dp,
        topInset = if (onBack == null) 24.dp else 8.dp,
        headerHeight = 48.dp,
        bodyTopPadding = 6.dp,
        bodyBottomPadding = 10.dp,
        onBack = onBack,
        actionDivider = true,
        emblem = {
            RingedEmblem(RoundedCornerShape(32.dp), size = 148.dp) {
                Icon(
                    painterResource(R.drawable.ic_message_filled),
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        },
        notice = {
            Text(
                AnnotatedString.fromHtml(stringResource(R.string.setup_sms_manufacturer_hint)),
                modifier = Modifier.padding(top = 12.dp).widthIn(max = 268.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainer,
                        RoundedCornerShape(14.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                style = descriptionStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    ) {
        SetupSettingsActions(
            R.string.setup_open_application_settings,
            onSettings = {
                permissionStillDenied = false
                onSettings()
            },
            onNext = onCheckAgain?.let { check ->
                { permissionStillDenied = !check() }
            },
            feedback = {
                if (permissionStillDenied && !smsGranted) {
                    Text(
                        stringResource(R.string.setup_sms_still_denied),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }
        )
    }
}

@Composable
internal fun CompactSetupStepScreen(
    step: Int?,
    @StringRes title: Int,
    @StringRes description: Int,
    emblem: @Composable () -> Unit,
    compactDescription: Boolean = false,
    descriptionStyle: TextStyle = (
        if (compactDescription) {
            MaterialTheme.typography.bodySmall
        } else {
            MaterialTheme.typography.bodyMedium
        }
        ).copy(
        lineHeight = if (compactDescription) 18.sp else 22.sp,
        letterSpacing = 0.sp
    ),
    descriptionWidth: Dp = if (compactDescription) 286.dp else 305.dp,
    topInset: Dp = 32.dp,
    headerHeight: Dp = 64.dp,
    bodyTopPadding: Dp = 12.dp,
    bodyBottomPadding: Dp = 62.dp,
    onBack: (() -> Unit)? = null,
    actionDivider: Boolean = false,
    notice: @Composable () -> Unit = {},
    action: @Composable () -> Unit
) {
    val pane = stringResource(title)
    SetupStepFrame(
        pane = pane,
        modifier = Modifier.windowInsetsPadding(WindowInsets(top = topInset, bottom = 22.dp)),
        actionDivider = actionDivider,
        header = { SetupGuideHeader(step, headerHeight, onBack) },
        body = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(
                    start = 2.dp,
                    top = bodyTopPadding,
                    end = 2.dp,
                    bottom = bodyBottomPadding
                ),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                emblem()
                Text(
                    pane,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontSize = 26.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight(750),
                        letterSpacing = (-0.045).em
                    ),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 7.dp).semantics { heading() }
                )
                Text(
                    stringResource(description),
                    style = descriptionStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = if (compactDescription) 10.dp else 12.dp)
                        .widthIn(max = descriptionWidth)
                )
                notice()
            }
        },
        actions = action
    )
}

@Composable
internal fun CompactSetupButton(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp)
    ) {
        Icon(painterResource(icon), null, Modifier.size(22.dp))
        Spacer(Modifier.size(8.dp))
        Text(
            stringResource(label),
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.14.sp
        )
    }
}

@Composable
internal fun SettingsError(visible: Boolean) {
    if (visible) {
        Text(
            stringResource(R.string.setup_settings_unavailable),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
    }
}

@Composable
internal fun SetupStepScreen(
    step: Int,
    @DrawableRes icon: Int,
    @StringRes title: Int,
    @StringRes description: Int,
    onBack: () -> Unit,
    error: Boolean = false,
    notice: @Composable () -> Unit = {},
    actions: @Composable ColumnScope.() -> Unit
) {
    val pane = stringResource(title)
    SetupStepFrame(
        pane = pane,
        header = { SetupStepHeader(step, onBack) },
        body = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                SetupEmblem(icon, error)
                Text(
                    pane,
                    style = MaterialTheme.typography.headlineLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    stringResource(description),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center
                )
                notice()
            }
        }
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = actions
        )
    }
}

@Composable
internal fun SetupStepFrame(
    pane: String,
    modifier: Modifier = Modifier,
    centerBody: Boolean = true,
    actionDivider: Boolean = false,
    header: @Composable () -> Unit,
    body: @Composable () -> Unit,
    actions: @Composable () -> Unit
) {
    ScreenLayout(horizontalPadding = 0.dp, hasBottomActions = true) {
        BoxWithConstraints(Modifier.weight(1f).then(modifier)) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight).semantics { paneTitle = pane }
            ) {
                val inset = Modifier.padding(horizontal = ScreenHorizontalPadding)
                Box(inset) { header() }
                if (centerBody) Spacer(Modifier.weight(1f))
                Box(inset) { body() }
                Spacer(Modifier.weight(1f))
                if (actionDivider) {
                    HorizontalDivider(
                        Modifier.padding(bottom = 8.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                }
                Box(inset) { actions() }
            }
        }
    }
}

@Composable
internal fun SetupGuideHeader(step: Int?, height: Dp, onBack: (() -> Unit)?) {
    if (onBack != null) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                painterResource(R.drawable.ic_back_chevron),
                contentDescription = stringResource(R.string.setup_back)
            )
        }
    } else if (step != null) {
        CompactSetupStepHeader(step, height)
    }
}

@Composable
private fun CompactSetupStepHeader(step: Int, height: Dp) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(
            top = 8.dp,
            bottom = 8.dp
        ).heightIn(min = height),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        BrandIcon(Modifier.size(34.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                stringResource(R.string.setup_title),
                fontSize = 18.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight(740),
                letterSpacing = (-0.035).em
            )
            Text(
                stringResource(R.string.setup_step_fraction, step),
                modifier = Modifier.clearAndSetSemantics {},
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight(650),
                letterSpacing = 0.08.em
            )
        }
        SetupStepIndicator(
            step,
            label = stringResource(R.string.setup_step, step),
            modifier = Modifier.widthIn(max = 130.dp)
        )
    }
}

@Composable
private fun SetupStepHeader(step: Int, onBack: () -> Unit) {
    val setupTitle = stringResource(R.string.setup_title)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(
                    painterResource(R.drawable.ic_back),
                    contentDescription = stringResource(R.string.setup_back)
                )
            }
            Image(
                painterResource(R.mipmap.ic_launcher),
                contentDescription = null,
                modifier = Modifier.size(34.dp).clip(RoundedCornerShape(11.dp))
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(setupTitle, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.setup_step, step),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        SetupStepIndicator(step, label = setupTitle, modifier = Modifier.padding(vertical = 8.dp))
    }
}

@Composable
private fun SetupStepIndicator(step: Int, label: String, modifier: Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().semantics {
            contentDescription = label
            progressBarRangeInfo = ProgressBarRangeInfo(step.toFloat(), 0f..4f, 3)
        },
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        repeat(4) { index ->
            Box(
                Modifier.weight(1f).height(4.dp).background(
                    if (index < step) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    CircleShape
                )
            )
        }
    }
}

@Composable
private fun SetupEmblem(@DrawableRes icon: Int, error: Boolean) {
    Surface(
        color = if (error) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        shape = CircleShape
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.padding(24.dp).size(40.dp)
        )
    }
}
