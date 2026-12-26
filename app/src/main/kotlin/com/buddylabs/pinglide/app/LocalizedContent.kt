package com.buddylabs.pinglide.app

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage

internal fun Configuration.localized(language: AppLanguage): Configuration {
    val english = language == AppLanguage.English ||
        (language == AppLanguage.System && locales[0]?.language == "en")
    return Configuration(this).apply {
        setLocales(LocaleList.forLanguageTags(if (english) "en" else "zh-Hans"))
    }
}

@Composable
internal fun LocalizedContent(
    language: AppLanguage,
    appearance: AppAppearance = AppAppearance.System,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val resultOwner = LocalActivityResultRegistryOwner.current
    val systemConfiguration = LocalConfiguration.current
    val configuration = remember(systemConfiguration, language, appearance) {
        systemConfiguration.localized(language).apply {
            val night = when (appearance) {
                AppAppearance.System -> uiMode and Configuration.UI_MODE_NIGHT_MASK
                AppAppearance.Light -> Configuration.UI_MODE_NIGHT_NO
                AppAppearance.Dark -> Configuration.UI_MODE_NIGHT_YES
            }
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        }
    }
    val localizedContext = remember(context, configuration) {
        context.createConfigurationContext(configuration)
    }
    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides configuration,
        LocalResources provides localizedContext.resources
    ) {
        if (resultOwner == null) {
            content()
        } else {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides resultOwner, content)
        }
    }
}
