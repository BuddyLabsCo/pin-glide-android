package com.buddylabs.pinglide.ui.settings

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.MainActivity
import com.buddylabs.pinglide.data.storage.InstallationPreferences
import com.buddylabs.pinglide.data.storage.ProtectedIdentityStore
import com.buddylabs.pinglide.data.storage.SetupPreferences
import com.buddylabs.pinglide.domain.identity.LoginAttempt
import com.buddylabs.pinglide.domain.identity.ManagementCredential
import com.buddylabs.pinglide.domain.identity.RefreshCredential
import com.buddylabs.pinglide.domain.identity.RefreshState
import com.buddylabs.pinglide.domain.identity.SenderIdentity
import com.buddylabs.pinglide.domain.identity.UploadCredential
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.platform.crypto.SnapshotProtection
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.runUiTestShell
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsAppearanceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun appearanceAppliesImmediatelyAndPersistsIndependentlyOfLanguage() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val directory = app.noBackupFilesDir
        val snapshot = File(directory, "identity.snapshot")
        check(!snapshot.exists() && !File(directory, "identity.logged-out").exists()) {
            "Appearance test requires a fresh Sender installation"
        }
        val alias = "pinglide.snapshot.settings-appearance-${UUID.randomUUID()}"
        val preferences = InstallationPreferences(app)
        val savedAppearance = preferences.appearance
        val savedLanguage = preferences.language
        val setup = app.getSharedPreferences("setup", Context.MODE_PRIVATE)
        val savedCompletion = setup.all["setup_completed"] as Boolean?
        val systemMode = runUiTestShell("cmd uimode night").trim().substringAfterLast(' ')
        try {
            seedSender(ProtectedIdentityStore(directory, SnapshotProtection(alias)))
            SetupPreferences(app).complete()
            preferences.appearance = AppAppearance.System
            preferences.language = AppLanguage.SimplifiedChinese
            runUiTestShell("cmd uimode night no")

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                openSettings()
                val row = compose.onNodeWithText("外观")
                row.performScrollTo().performClick()
                compose.onNodeWithText("跟随系统").assertIsSelected()
                captureSettledUiEvidence(
                    "279-appearance-picker.png",
                    compose.onNodeWithText("跟随系统")
                )

                compose.onNodeWithText("黑暗").performClick()
                assertSelectedAppearance("黑暗", "#11221F")
                captureSettledUiEvidence("279-appearance-dark.png", row)
                compose.onNodeWithContentDescription("返回").performClick()

                scenario.recreate()
                scenario.onActivity { activity ->
                    assertEquals(
                        Configuration.UI_MODE_NIGHT_NO,
                        activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    )
                }
                openSettings()
                assertSelectedAppearance("黑暗", "#11221F")

                row.performClick()
                compose.onNodeWithText("黑暗").assertIsSelected()
                compose.onNodeWithText("明亮").performClick()
                assertSelectedAppearance("明亮", "#EEF6F2")
                captureSettledUiEvidence("279-appearance-light.png", row)

                row.performClick()
                compose.onNodeWithText("跟随系统").performClick()
                assertSelectedAppearance("跟随系统", "#EEF6F2")
                assertEquals(AppAppearance.System, InstallationPreferences(app).appearance)
            }
        } finally {
            runUiTestShell("cmd uimode night $systemMode")
            preferences.appearance = savedAppearance
            preferences.language = savedLanguage
            setup.edit().apply {
                if (savedCompletion == null) {
                    remove("setup_completed")
                } else {
                    putBoolean("setup_completed", savedCompletion)
                }
            }.apply()
            check(!snapshot.exists() || snapshot.delete())
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    private fun seedSender(store: ProtectedIdentityStore) = runBlocking {
        val expiry = Instant.now().plusSeconds(3600).toString()
        val identity = SenderIdentity(
            "appearance-account",
            "appearance-sender",
            ManagementCredential("appearance-management", expiry),
            UploadCredential("appearance-upload", expiry),
            RefreshCredential("appearance-refresh", expiry)
        )
        check(store.accept(store.read().generation, identity, LoginAttempt()))
        val current = store.read()
        check(store.updateRenewal(current, current.copy(refreshState = RefreshState.LoginRequired)))
    }

    private fun openSettings() {
        val settings = compose.onNodeWithContentDescription("设置")
        compose.waitUntil(10_000) { settings.isDisplayed() }
        settings.performClick()
    }

    private fun assertSelectedAppearance(label: String, container: String) {
        val row = compose.onNode(hasText("外观") and hasText(label)).assertIsDisplayed()
        val bitmap = row.captureToImage().asAndroidBitmap()
        assertEquals(
            Color.parseColor(container),
            bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        )
        compose.onNode(hasText("语言") and hasText("简体中文")).assertIsDisplayed()
    }
}
