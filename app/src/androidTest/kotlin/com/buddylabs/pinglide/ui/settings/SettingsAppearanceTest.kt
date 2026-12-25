package com.buddylabs.pinglide.ui.settings

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.WindowCompat
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.data.storage.InstallationPreferences
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsAppearanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun appearanceAppliesImmediatelyAndPersistsIndependentlyOfLanguage() {
        val activity = compose.activity
        val app = activity.application as PinGlideApplication
        val preferences = InstallationPreferences(app)
        val savedAppearance = preferences.appearance
        val savedLanguage = preferences.language
        try {
            preferences.appearance = AppAppearance.System
            preferences.language = AppLanguage.English
            var appearance by mutableStateOf(preferences.appearance)
            compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
            compose.setContent {
                LocalizedContent(preferences.language, appearance) {
                    val lightBars = !isSystemInDarkTheme()
                    SideEffect {
                        val window = activity.window
                        WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = lightBars
                            isAppearanceLightNavigationBars = lightBars
                        }
                    }
                    PinGlideTheme {
                        SettingsNavigation(
                            language = preferences.language,
                            onLanguage = { error("Language was not selected") },
                            appearance = appearance,
                            onAppearance = {
                                preferences.appearance = it
                                appearance = it
                            },
                            onBatterySettings = { false },
                            installedVersion = "0.1.0",
                            account = app.accountSession,
                            senders = app.accountSenders,
                            revocation = app.senderRevocation,
                            onLogout = {},
                            onDismiss = {}
                        )
                    }
                }
            }

            val row = compose.onNodeWithText("Appearance")
            row.performScrollTo().performClick()
            compose.onNodeWithText("Follow system").assertIsSelected()
            captureSettledUiEvidence(
                "279-appearance-picker.png",
                compose.onNodeWithText("Follow system")
            )

            compose.onNodeWithText("Dark").performClick()
            assertSelectedAppearance("Dark", "#11221F")
            captureSettledUiEvidence("279-appearance-dark.png", row)
            assertEquals(AppAppearance.Dark, InstallationPreferences(app).appearance)
            assertEquals(AppLanguage.English, InstallationPreferences(app).language)

            row.performClick()
            compose.onNodeWithText("Dark").assertIsSelected()
            compose.onNodeWithText("Light").performClick()
            assertSelectedAppearance("Light", "#EEF6F2")
            captureSettledUiEvidence("279-appearance-light.png", row)

            row.performClick()
            compose.onNodeWithText("Follow system").performClick()
            compose.onNode(hasText("Appearance") and hasText("Follow system")).assertIsDisplayed()
            assertEquals(AppAppearance.System, InstallationPreferences(app).appearance)
        } finally {
            preferences.appearance = savedAppearance
            preferences.language = savedLanguage
        }
    }

    private fun assertSelectedAppearance(label: String, container: String) {
        val row = compose.onNode(hasText("Appearance") and hasText(label)).assertIsDisplayed()
        val bitmap = row.captureToImage().asAndroidBitmap()
        assertEquals(
            Color.parseColor(container),
            bitmap.getPixel(
                bitmap.width / 2,
                bitmap.height / 2
            )
        )
        compose.onNode(hasText("Language") and hasText("English")).assertIsDisplayed()
    }
}
