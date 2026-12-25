package com.buddylabs.pinglide.ui.home

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.TargetDevice
import com.buddylabs.pinglide.domain.settings.AppAppearance
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import com.buddylabs.pinglide.ui.components.ScreenLayout
import com.buddylabs.pinglide.ui.components.captureUiEvidence
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test

class TargetRowTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lightPressMatchesThePrototypeAndKeepsFocusAndSwitchControls() {
        verifyRow(AppAppearance.Light, "#C7DFDB", "#FFFFFF", "#006B63")
    }

    @Test
    fun darkPressMatchesThePrototypeAndKeepsFocusAndSwitchControls() {
        verifyRow(AppAppearance.Dark, "#2F4743", "#003832", "#78D8CA")
    }

    @Test
    fun quickTapInListShowsBriefFillAndScrollDoesNotFlash() {
        val actions = mutableListOf<String>()
        renderList(AppAppearance.Light, actions)
        val row = compose.onNodeWithText("My computer")
        val resting = edgeColor(row.captureToImage().asAndroidBitmap())

        compose.mainClock.autoAdvance = false
        try {
            row.performTouchInput { click() }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(
                Color.parseColor("#C7DFDB"),
                edgeColor(row.captureToImage().asAndroidBitmap())
            )
            compose.mainClock.advanceTimeBy(200)
            assertEquals(resting, edgeColor(row.captureToImage().asAndroidBitmap()))

            row.performTouchInput {
                down(center)
                moveBy(Offset(0f, 30.dp.toPx()))
                up()
            }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(resting, edgeColor(row.captureToImage().asAndroidBitmap()))
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { assertEquals(listOf("details"), actions) }
    }

    private fun verifyRow(
        appearance: AppAppearance,
        pressedFill: String,
        thumbColor: String,
        focusColor: String
    ) {
        val actions = mutableListOf<String>()
        renderList(appearance, actions)
        val row = compose.onNodeWithText("My computer")
        val receive = compose.onNodeWithContentDescription("Receive SMS on My computer")
        val resting = row.captureToImage().asAndroidBitmap()
        val restingSwitch = receive.captureToImage().asAndroidBitmap()
        val middle = resting.height / 2
        val thumbX = restingSwitch.width * 3 / 4
        val thumbY = restingSwitch.height / 2
        val badgeX = with(compose.density) { 18.dp.roundToPx() }
        val restingFill = edgeColor(resting)
        assertEquals(Color.parseColor(thumbColor), restingSwitch.getPixel(thumbX, thumbY))
        row.performTouchInput { down(center) }
        try {
            compose.mainClock.advanceTimeBy(450)
            val pressed = row.captureToImage().asAndroidBitmap()
            assertEquals(resting.getPixel(0, 0), pressed.getPixel(0, 0))
            assertEquals(Color.parseColor(pressedFill), edgeColor(pressed))
            assertNotEquals(restingFill, edgeColor(pressed))
            assertEquals(resting.getPixel(badgeX, middle), pressed.getPixel(badgeX, middle))
            assertEquals(
                Color.parseColor(thumbColor),
                receive.captureToImage().asAndroidBitmap().getPixel(thumbX, thumbY)
            )
            captureUiEvidence("279-review-row-${appearance.name}.png")
        } finally {
            row.performTouchInput { cancel() }
        }
        assertEquals(restingFill, edgeColor(row.captureToImage().asAndroidBitmap()))

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val focused = row.captureToImage().asAndroidBitmap()
            assertEquals(Color.parseColor(focusColor), focused.getPixel(focused.width / 2, 1))
        } finally {
            instrumentation.setInTouchMode(true)
        }

        receive.performTouchInput { click() }
        row.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("receive: false", "details"), actions) }
    }

    private fun renderList(appearance: AppAppearance, actions: MutableList<String>) {
        val now = Instant.now()
        val target =
            TargetDevice("pairing", "My computer", true, true, Presence.Online, now.toString())
        compose.setContent {
            LocalizedContent(AppLanguage.English, appearance) {
                PinGlideTheme {
                    ScreenLayout {
                        LazyColumn(Modifier.height(180.dp)) {
                            item {
                                TargetRow(
                                    target = target,
                                    enabled = true,
                                    onOpen = { actions.add("details") },
                                    onSelect = { actions.add("receive: $it") },
                                    now = now
                                )
                            }
                            item { Spacer(Modifier.height(180.dp)) }
                        }
                    }
                }
            }
        }
    }

    private fun edgeColor(bitmap: Bitmap): Int = with(compose.density) {
        bitmap.getPixel(bitmap.width - 4.dp.roundToPx(), bitmap.height / 2)
    }
}
