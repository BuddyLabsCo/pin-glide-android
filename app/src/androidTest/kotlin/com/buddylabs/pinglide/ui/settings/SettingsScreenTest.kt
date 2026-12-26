package com.buddylabs.pinglide.ui.settings

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.app.PinGlideApplication
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.platform.DeviceInfo
import com.buddylabs.pinglide.platform.permissions.SetupPermissions
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.captureSettledUiEvidence
import com.buddylabs.pinglide.ui.components.runUiTestShell
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun approvedSettingsRowsDisplayInstalledVersionAndKeepTheirActions() {
        val context = compose.activity
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName!!
        val destinations = mutableListOf<SettingsDestination>()
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        compose.setContent {
            val systemConfiguration = LocalConfiguration.current
            val referenceConfiguration = remember(systemConfiguration) {
                Configuration(systemConfiguration).apply { fontScale = 1f }
            }
            CompositionLocalProvider(
                LocalConfiguration provides referenceConfiguration,
                LocalDensity provides Density(LocalDensity.current.density, 1f)
            ) {
                LocalizedContent(AppLanguage.SimplifiedChinese) {
                    PinGlideTheme {
                        SettingsScreen(
                            language = AppLanguage.System,
                            installedVersion = DeviceInfo(context).installedVersion(),
                            onNavigate = { destinations.add(it) },
                            onBack = {}
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("隐私与数据").assertHasClickAction()
        compose.onNodeWithText(version).assertHasNoClickAction()
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("外观").assertHasClickAction()
        compose.onNodeWithTag("settings-account-entry").performScrollTo().assertIsDisplayed()
            .assertHasClickAction().assertTextEquals("账户")
        assertApprovedGroups()
        compose.onNodeWithTag("settings-account-entry").performClick()
        listOf("语言", "外观", "设备访问管理", "隐私与数据").forEach { label ->
            compose.onNodeWithText(label).performScrollTo().performClick()
        }
        compose.onNodeWithText("后台优化").performScrollTo().performClick()
        compose.onNodeWithText("短信权限").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    SettingsDestination.Account,
                    SettingsDestination.Language,
                    SettingsDestination.Appearance,
                    SettingsDestination.DeviceAccess,
                    SettingsDestination.Privacy,
                    SettingsDestination.BackgroundOptimization,
                    SettingsDestination.SmsPermission
                ),
                destinations
            )
        }
    }

    private fun assertApprovedGroups() {
        val context = compose.activity
        val container = ContextCompat.getColor(context, R.color.surface_container)
        val divider = ContextCompat.getColor(context, R.color.outline_variant)
        val iconTint = ContextCompat.getColor(context, R.color.on_surface_variant)
        assertTrue("Chevron contrast", ColorUtils.calculateContrast(iconTint, container) >= 3.0)
        val surface = ContextCompat.getColor(context, R.color.surface)
        val groups = listOf("账户" to 76, "显示" to 121, "后台运行" to 121, "安全" to 60, "关于" to 121)
        groups.forEach { (title, height) ->
            compose.onNode(
                hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            ).performScrollTo().assertIsDisplayed()
            val group = compose.onNodeWithTag("settings-group:$title")
                .performScrollTo().assertIsDisplayed()
            val bounds = group.getUnclippedBoundsInRoot()
            assertTrue(
                "$title group height",
                abs((bounds.bottom - bounds.top).value - height) <= 1f
            )
            val image = group.captureToImage().asAndroidBitmap()
            assertEquals("$title outer corner", surface, image.getPixel(0, 0))
            val middleColor = if (height == 121) divider else container
            assertEquals(
                "$title contiguous surface",
                middleColor,
                image.getPixel(
                    4,
                    image.height / 2
                )
            )
            if (height == 76) {
                assertTrue(
                    "$title avatar",
                    with(compose.density) {
                        image.getPixel(38.dp.roundToPx(), 23.dp.roundToPx())
                    } != container
                )
                assertTrue(
                    "$title theme-matched chevron",
                    image.hasTint(
                        with(compose.density) { image.width.toDp().value.toInt() } - 35,
                        with(compose.density) { image.width.toDp().value.toInt() } - 15,
                        38,
                        iconTint
                    )
                )
            } else {
                val glyphs = when (title) {
                    "显示" -> listOf(SettingsGlyph.Language, SettingsGlyph.Appearance)
                    "后台运行" -> listOf(SettingsGlyph.Battery)
                    "安全" -> listOf(SettingsGlyph.Security)
                    else -> listOf(SettingsGlyph.Info, SettingsGlyph.Privacy)
                }
                glyphs.forEachIndexed { index, glyph ->
                    assertGlyph(image, 30 + index * 61, glyph, container, iconTint)
                }
            }
        }
    }

    private fun assertGlyph(
        image: Bitmap,
        center: Int,
        glyph: SettingsGlyph,
        background: Int,
        tint: Int
    ) {
        val mask = glyph.mask.split('/')
        val distances = (-1..1).flatMap { offsetY ->
            (-1..1).map { offsetX ->
                mask.indices.sumOf { row ->
                    mask[row].indices.count { column ->
                        image.hasGlyphInk(
                            14 + column * 2 + offsetX,
                            center - 10 + row * 2 + offsetY,
                            background,
                            tint
                        ) != (mask[row][column] == '#')
                    }
                }
            }
        }
        assertTrue(
            "${glyph.name} glyph mask: ${distances.min()}",
            distances.min() <= glyph.tolerance
        )
    }

    private fun Bitmap.hasGlyphInk(x: Int, y: Int, background: Int, tint: Int): Boolean =
        with(compose.density) {
            val columns = x.dp.roundToPx() until (x + 2).dp.roundToPx()
            val rows = y.dp.roundToPx() until (y + 2).dp.roundToPx()
            val ink = rows.sumOf { row ->
                columns.count { column ->
                    val pixel = Color.red(getPixel(column, row))
                    abs(pixel - Color.red(tint)) < abs(pixel - Color.red(background))
                }
            }
            ink * 2 >= columns.count() * rows.count()
        }

    private enum class SettingsGlyph(val mask: String, val tolerance: Int) {
        Language(
            "........../.######.../..#..#..../...##...../...##..#../..###.##../.##...#.#./.....####./.....#..../..........",
            12
        ),
        Appearance(
            "........../...####.../..#..###../.#...####./.#...####./.#...####./.#...####./..#..###../...####.../..........",
            9
        ),
        Battery(
            "........../....##..../...####.../...####.../...####.../...####.../...#..#.../...####.../...####.../..........",
            12
        ),
        Security(
            "........../...####.../..##...#../..#....#../..#..#.#../..#.#..#../..#....#../...#..#.../....##..../..........",
            10
        ),
        Info(
            "........../..#####.../.##....#../.#......#./.#......#./.#..#...#./.#..#...#./..#....#../...####.../..........",
            9
        ),
        Privacy(
            "....##..../...#..#.../...#..#.../..######../.#######../.#######../.###..##../.#######../..######../..........",
            10
        )
    }

    private fun Bitmap.hasTint(left: Int, right: Int, center: Int, tint: Int): Boolean =
        with(compose.density) {
            val columns = left.dp.roundToPx() until right.dp.roundToPx()
            val rows = (center - 10).dp.roundToPx() until (center + 10).dp.roundToPx()
            rows.any { row -> columns.any { column -> getPixel(column, row) == tint } }
        }

    @Test
    fun compactEnglishWindowWithLargeFontsKeepsPrivacyAndBackReachable() {
        var destination: SettingsDestination? = null
        var back = false
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f)
            ) {
                Box(Modifier.height(300.dp)) {
                    LocalizedContent(AppLanguage.English) {
                        PinGlideTheme {
                            SettingsScreen(
                                language = AppLanguage.English,
                                installedVersion = "7.19.42-review",
                                onNavigate = { destination = it },
                                onBack = { back = true }
                            )
                        }
                    }
                }
            }
        }
        val backControl = compose.onNodeWithContentDescription("Back")
        val initialBackBounds = backControl.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithText("7.19.42-review").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Privacy and data").performScrollTo().assertIsDisplayed()
            .performTouchInput { click() }
        compose.runOnIdle { assertEquals(SettingsDestination.Privacy, destination) }
        assertEquals(initialBackBounds, backControl.assertIsDisplayed().getUnclippedBoundsInRoot())
        backControl.performTouchInput { click() }
        compose.runOnIdle { assertEquals(true, back) }
    }

    @Test
    fun settingsDialogRestoresLanguageFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            instrumentation.setInTouchMode(true)
            renderSettings(AppLanguage.SimplifiedChinese) {
                error("Unexpected app settings launch")
            }
            val languageRow = compose.onNodeWithText("语言").assertIsDisplayed()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            languageRow.performSemanticsAction(SemanticsActions.RequestFocus)
            languageRow.assertIsFocused()
            languageRow.performClick()
            compose.onNodeWithText("应用语言").assertIsDisplayed()
            compose.onNodeWithContentDescription("返回").performClick()
            compose.onNodeWithText("语言").assertIsFocused()
        } finally {
            instrumentation.setInTouchMode(true)
        }
    }

    @Test
    fun permissionGuidesInEnglishOpenAppDetailsAndHandleBack() = verifyGuides(AppLanguage.English)

    @Test
    fun permissionGuidesInChineseOpenAppDetailsAndHandleBack() =
        verifyGuides(AppLanguage.SimplifiedChinese)

    private fun verifyGuides(language: AppLanguage) {
        val chinese = language == AppLanguage.SimplifiedChinese
        val locale = if (chinese) "zh" else "en"
        val background = if (chinese) "后台优化" else "Background optimization"
        val sms = if (chinese) "短信权限" else "SMS permission"
        val group = if (chinese) "后台运行" else "Background operation"
        val back = if (chinese) "返回" else "Back"
        val next = if (chinese) "下一步" else "Next"
        val setup = if (chinese) "完成准备" else "Complete setup"
        val launches = mutableListOf<Intent>()
        renderSettings(language) { launches.add(it) }

        val groupTitle = compose.onNodeWithText(group).assertIsDisplayed()
        val backgroundRow = compose.onNodeWithText(background).assertIsDisplayed()
        val smsRow = compose.onNodeWithText(sms).assertIsDisplayed()
        captureSettledUiEvidence("after-settings-$locale.png", groupTitle)
        backgroundRow.performClick()
        compose.onNodeWithText(background).assertIsDisplayed()
        compose.onNodeWithText(next).assertDoesNotExist()
        compose.onNodeWithText(setup).assertDoesNotExist()
        val illustrations = if (chinese) {
            listOf("省电策略 · 无限制", "后台自启动 · 鹊信 · 开启", "最近使用中的鹊信应用卡片，旁边显示锁定按钮")
        } else {
            listOf(
                "Battery saver · Unrestricted",
                "Background autostart · Pin Glide · On",
                "The Pin Glide card in Recents with the Lock button beside it"
            )
        }
        illustrations.forEach { compose.onNodeWithContentDescription(it).assertIsDisplayed() }
        captureSettledUiEvidence(
            "after-settings-background-$locale.png",
            compose.onNodeWithText(background)
        )
        val backgroundAction = if (chinese) "打开鹊信应用设置" else "Open Pin Glide app settings"
        openAppDetails(backgroundAction, launches)
        compose.onNodeWithText(backgroundAction).assertIsDisplayed()
        compose.onNodeWithContentDescription(back).performClick()
        groupTitle.assertIsDisplayed()
        backgroundRow.performClick()
        runUiTestShell("input keyevent KEYCODE_BACK")
        groupTitle.assertIsDisplayed()

        smsRow.performClick()
        val smsTitle = compose.onNodeWithText(if (chinese) "接收短信" else "Receive SMS")
        smsTitle.assertIsDisplayed()
        compose.onNodeWithText(if (chinese) "通知类短信" else "Notification SMS", substring = true)
            .assertIsDisplayed()
        compose.onNodeWithText(next).assertDoesNotExist()
        compose.onNodeWithText(setup).assertDoesNotExist()
        captureSettledUiEvidence("after-settings-sms-$locale.png", smsTitle)
        openAppDetails(if (chinese) "前往鹊信权限页面" else "Open Pin Glide permissions", launches)
        smsTitle.assertIsDisplayed()
        runUiTestShell("input keyevent KEYCODE_BACK")
        groupTitle.assertIsDisplayed()
        smsRow.performClick()
        compose.onNodeWithContentDescription(back).performClick()
        groupTitle.assertIsDisplayed()
    }

    private fun openAppDetails(action: String, launches: List<Intent>) {
        val started = launches.size
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        compose.onNodeWithText(action).performScrollTo().performClick()
        compose.waitUntil(5_000) {
            automation.rootInActiveWindow?.packageName ==
                "com.android.settings"
        }
        assertEquals(started + 1, launches.size)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launches.last().action)
        assertEquals(
            "package:${instrumentation.targetContext.packageName}",
            launches.last().dataString
        )
        runUiTestShell("input keyevent KEYCODE_BACK")
    }

    private fun renderSettings(language: AppLanguage, record: (Intent) -> Unit) {
        compose.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        val activity = compose.activity
        val app = activity.application as PinGlideApplication
        val permissions = SetupPermissions(activity)
        compose.setContent {
            LocalizedContent(language) {
                PinGlideTheme {
                    SettingsNavigation(
                        language = AppLanguage.System,
                        onLanguage = {},
                        onApplicationSettings = {
                            permissions.openApplicationSettings {
                                record(it)
                                activity.startActivity(it)
                            }
                        },
                        installedVersion = DeviceInfo(activity).installedVersion(),
                        account = app.accountSession,
                        senders = app.accountSenders,
                        revocation = app.senderRevocation,
                        onLogout = {},
                        onDismiss = { error("Back from a guide must return to Settings") }
                    )
                }
            }
        }
    }
}
