package com.buddylabs.pinglide.ui.onboarding

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R

@Composable
internal fun BackgroundOptimizationScreen(
    onSettings: () -> Boolean,
    onNext: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null
) {
    val title = stringResource(R.string.background_optimization)
    SetupStepFrame(
        pane = title,
        modifier = Modifier.windowInsetsPadding(WindowInsets(top = 8.dp, bottom = 12.dp)),
        centerBody = false,
        header = { SetupGuideHeader(step = 3, height = 48.dp, onBack = onBack) },
        body = { BackgroundInstructions(title) },
        actions = { SetupSettingsActions(R.string.background_open_settings, onSettings, onNext) }
    )
}

@Composable
private fun BackgroundInstructions(title: String) {
    Column(Modifier.padding(top = 8.dp, bottom = 12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() }
        )
        Text(
            stringResource(R.string.background_intro),
            Modifier.padding(top = 7.dp, bottom = 13.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BackgroundInstruction(
                1,
                R.string.background_battery,
                R.string.background_battery_help,
                R.string.background_battery_illustration
            ) { BatteryIllustration() }
            BackgroundInstruction(
                2,
                R.string.background_autostart,
                R.string.background_autostart_help,
                R.string.background_autostart_illustration
            ) { AutostartIllustration() }
            BackgroundInstruction(
                3,
                R.string.background_recents,
                R.string.background_recents_help,
                R.string.background_recents_illustration
            ) { RecentsIllustration() }
        }
        Text(
            stringResource(R.string.background_device_note),
            Modifier.padding(top = 9.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun BackgroundInstruction(
    step: Int,
    @StringRes title: Int,
    @StringRes help: Int,
    @StringRes illustrationDescription: Int,
    illustration: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(illustrationDescription)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
        val instructions: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(
                        Modifier.defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                            .background(colors.surfaceContainerHighest, CircleShape)
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .clearAndSetSemantics {},
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            step.toString(),
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            color = colors.primary
                        )
                    }
                    Text(
                        stringResource(title),
                        fontSize = 14.sp,
                        lineHeight = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() }
                    )
                }
                Text(
                    stringResource(help),
                    Modifier.padding(start = 2.dp),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = colors.onSurfaceVariant
                )
            }
        }
        val diagram: @Composable (Modifier) -> Unit = { modifier ->
            Surface(
                modifier = modifier.clearAndSetSemantics {
                    contentDescription = description
                    role = Role.Image
                },
                shape = RoundedCornerShape(12.dp),
                color = colors.surfaceContainerHigh,
                border = BorderStroke(1.dp, colors.outlineVariant)
            ) {
                Box(
                    Modifier.heightIn(min = 100.dp).padding(7.dp),
                    contentAlignment = Alignment.Center
                ) { illustration() }
            }
        }
        val card = Modifier.fillMaxWidth().padding(8.dp)
        if (LocalDensity.current.fontScale >= 1.5f) {
            Column(card, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                instructions(Modifier.fillMaxWidth())
                diagram(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                card,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                instructions(Modifier.weight(1f))
                diagram(Modifier.weight(0.92f))
            }
        }
    }
}

@Composable
internal fun SetupSettingsActions(
    @StringRes settingsLabel: Int,
    onSettings: () -> Boolean,
    onNext: (() -> Unit)?,
    feedback: @Composable () -> Unit = {}
) {
    var settingsUnavailable by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SettingsError(settingsUnavailable)
        feedback()
        Button(
            onClick = { settingsUnavailable = !onSettings() },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp)
        ) {
            Text(
                stringResource(settingsLabel),
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.14.sp,
                textAlign = TextAlign.Center
            )
        }
        if (onNext != null) {
            OutlinedButton(
                onClick = {
                    settingsUnavailable = false
                    onNext()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.primary
                ),
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.34f)
                ),
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 8.dp)
            ) {
                Text(
                    stringResource(R.string.setup_next),
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.14.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
