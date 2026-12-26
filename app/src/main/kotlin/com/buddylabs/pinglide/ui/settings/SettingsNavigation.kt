package com.buddylabs.pinglide.ui.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.AccountSenders
import com.buddylabs.pinglide.domain.identity.AccountSession
import com.buddylabs.pinglide.domain.identity.RevocationStep
import com.buddylabs.pinglide.domain.identity.SenderRevocation
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.FullScreenDialog
import com.buddylabs.pinglide.ui.components.PrivacyContent
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.onboarding.BackgroundOptimizationScreen
import com.buddylabs.pinglide.ui.onboarding.SmsPermissionScreen

internal enum class SettingsDestination {
    Root,
    Language,
    Appearance,
    BackgroundOptimization,
    SmsPermission,
    Privacy,
    Account,
    DeviceAccess;

    val isPermissionGuide: Boolean
        get() = this == BackgroundOptimization || this == SmsPermission
}

@Composable
internal fun SettingsNavigation(
    language: AppLanguage,
    onLanguage: (AppLanguage) -> Unit,
    onApplicationSettings: () -> Boolean,
    installedVersion: String,
    account: AccountSession,
    senders: AccountSenders,
    revocation: SenderRevocation,
    onLogout: () -> Unit,
    onDismiss: () -> Unit,
    appearance: AppAppearance = AppAppearance.System,
    onAppearance: (AppAppearance) -> Unit = {},
    initialDestination: SettingsDestination = SettingsDestination.Root,
    onDestinationChanged: (SettingsDestination) -> Unit = {}
) {
    var destination by rememberSaveable(
        stateSaver = Saver(
            save = { it.takeUnless(SettingsDestination::isPermissionGuide)?.name },
            restore = SettingsDestination::valueOf
        )
    ) { mutableStateOf(initialDestination) }
    val navigate: (SettingsDestination) -> Unit = {
        destination = it
        onDestinationChanged(it)
    }
    val operation = revocation.state.collectAsState().value
    val activity = LocalActivity.current
    DisposableEffect(revocation, senders, activity) {
        onDispose {
            if (activity?.isChangingConfigurations != true) {
                revocation.close()
                senders.close()
            }
        }
    }
    LaunchedEffect(destination) {
        if (destination != SettingsDestination.Account) account.close()
        if (destination != SettingsDestination.DeviceAccess) {
            revocation.close()
            senders.close()
        }
    }
    val stateHolder = rememberSaveableStateHolder()
    val back = {
        if (destination == SettingsDestination.DeviceAccess && operation != null) {
            revocation.dismiss(operation)
        } else if (destination == SettingsDestination.Root) {
            onDismiss()
        } else {
            if (destination == SettingsDestination.Account) account.close()
            navigate(SettingsDestination.Root)
        }
    }
    BackHandler(onBack = back)
    FullScreenDialog(onDismissRequest = back) {
        stateHolder.SaveableStateProvider(destination.name) {
            SettingsDestinationContent(
                destination,
                language,
                installedVersion,
                onApplicationSettings,
                back,
                onNavigate = navigate,
                onLanguage = {
                    navigate(SettingsDestination.Root)
                    onLanguage(it)
                },
                appearance = appearance,
                onAppearance = {
                    navigate(SettingsDestination.Root)
                    onAppearance(it)
                },
                account = account,
                senders = senders,
                revocation = revocation,
                onLogout = onLogout
            )
        }
    }
}

@Composable
private fun SettingsDestinationContent(
    destination: SettingsDestination,
    language: AppLanguage,
    installedVersion: String,
    onApplicationSettings: () -> Boolean,
    onBack: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
    onLanguage: (AppLanguage) -> Unit,
    appearance: AppAppearance,
    onAppearance: (AppAppearance) -> Unit,
    account: AccountSession,
    senders: AccountSenders,
    revocation: SenderRevocation,
    onLogout: () -> Unit
) {
    val operation by revocation.state.collectAsState()
    val accountState by account.state.collectAsState()
    if (destination == SettingsDestination.DeviceAccess && operation != null &&
        operation?.step != RevocationStep.Confirmation
    ) {
        SenderRevocationScreen(checkNotNull(operation), revocation)
        return
    }
    when (destination) {
        SettingsDestination.Root ->
            SettingsScreen(
                language,
                installedVersion,
                onNavigate,
                onBack,
                accountState,
                appearance
            )

        SettingsDestination.BackgroundOptimization -> BackgroundOptimizationScreen(
            onSettings = onApplicationSettings,
            onBack = onBack
        )

        SettingsDestination.SmsPermission -> SmsPermissionScreen(
            onSettings = onApplicationSettings,
            onBack = onBack
        )

        SettingsDestination.Privacy -> SettingsPage(
            stringResource(R.string.settings_title),
            onBack,
            rootLayout = true,
            contentTopPadding = 4.dp
        ) {
            Column { PrivacyContent() }
        }

        SettingsDestination.Account -> AccountScreen(account, onBack, onLogout)

        SettingsDestination.Language -> SettingsPage(
            stringResource(R.string.settings_title),
            onBack,
            rootLayout = true,
            contentTopPadding = 10.dp
        ) {
            LanguageScreen(language, onLanguage)
        }

        SettingsDestination.Appearance -> SettingsPage(
            stringResource(R.string.settings_title),
            onBack,
            rootLayout = true,
            contentTopPadding = 10.dp
        ) {
            SettingsChoiceList(
                R.string.settings_appearance,
                AppAppearance.entries,
                appearance,
                onAppearance
            ) { appearanceLabel(it) }
        }

        SettingsDestination.DeviceAccess -> SettingsPage(
            stringResource(R.string.settings_device_access),
            onBack,
            rootLayout = true,
            contentTopPadding = 14.dp
        ) {
            SenderInventoryScreen(senders, revocation)
        }
    }
}

@Composable
internal fun SettingsPage(
    title: String,
    onBack: () -> Unit,
    backModifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    rootLayout: Boolean = false,
    contentTopPadding: Dp = if (rootLayout) 20.dp else 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    ScreenLayout {
        SettingsPageHeader(title, onBack, backModifier, backEnabled, rootLayout)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(
                top = contentTopPadding,
                bottom = if (rootLayout) 28.dp else 16.dp
            ),
            verticalArrangement = Arrangement.spacedBy(if (rootLayout) 20.dp else 16.dp),
            content = content
        )
    }
}

@Composable
internal fun SettingsPageHeader(
    title: String,
    onBack: () -> Unit,
    backModifier: Modifier = Modifier,
    backEnabled: Boolean = true,
    rootLayout: Boolean = false
) {
    val headerModifier = if (rootLayout) {
        Modifier.padding(top = 16.dp).heightIn(min = 64.dp)
    } else {
        Modifier.padding(vertical = 8.dp)
    }
    Row(
        Modifier.fillMaxWidth().then(headerModifier).semantics { paneTitle = title },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (rootLayout) 12.dp else 0.dp)
    ) {
        IconButton(
            onClick = onBack,
            modifier = if (rootLayout) backModifier.size(48.dp) else backModifier,
            enabled = backEnabled
        ) {
            Icon(
                painterResource(
                    if (rootLayout) R.drawable.ic_back_chevron else R.drawable.ic_back
                ),
                stringResource(R.string.setup_back),
                tint = if (rootLayout) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    LocalContentColor.current
                }
            )
        }
        Text(
            title,
            style = if (rootLayout) {
                LocalTextStyle.current.copy(
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.7).sp
                )
            } else {
                MaterialTheme.typography.titleLarge
            },
            modifier = Modifier.semantics { heading() }
        )
    }
}
