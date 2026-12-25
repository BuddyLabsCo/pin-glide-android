package com.buddylabs.pinglide.data.storage

import android.content.Context
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage

class InstallationPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("installation", Context.MODE_PRIVATE)

    var language: AppLanguage
        get() = AppLanguage.entries.find { it.name == preferences.getString("language", null) }
            ?: AppLanguage.System
        set(value) {
            preferences.edit().putString("language", value.name).apply()
        }

    var appearance: AppAppearance
        get() = AppAppearance.entries.find { it.name == preferences.getString("appearance", null) }
            ?: AppAppearance.System
        set(value) {
            preferences.edit().putString("appearance", value.name).apply()
        }
}
