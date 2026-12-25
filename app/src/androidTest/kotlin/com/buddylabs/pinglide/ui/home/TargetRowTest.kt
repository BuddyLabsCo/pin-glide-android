package com.buddylabs.pinglide.ui.home

import android.graphics.Color
import android.os.SystemClock
import androidx.activity.ComponentActivity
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
import com.buddylabs.pinglide.ui.components.captureUiEvidence
import com.buddylabs.pinglide.ui.components.uiEvidenceEnabled
import java.time.Instant
import org.junit.Assert.assertEquals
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

    private fun verifyRow(
        appearance: AppAppearance,
        pressedFill: String,
        thumbColor: String,
        focusColor: String
    ) {
        val now = Instant.now()
        val actions = mutableListOf<String>()
        compose.setContent {
            LocalizedContent(AppLanguage.English, appearance) {
                PinGlideTheme {
                    TargetRow(
                        target = TargetDevice(
                            "pairing",
                            "My computer",
                            true,
                            true,
                            Presence.Online,
                            now.toString()
                        ),
                        enabled = true,
                        onOpen = { actions.add("details") },
                        onSelect = { actions.add("receive: $it") },
                        now = now
                    )
                }
            }
        }
        val row = compose.onNodeWithText("My computer")
        val receive = compose.onNodeWithContentDescription("Receive SMS on My computer")
        val resting = row.captureToImage().asAndroidBitmap()
        val restingSwitch = receive.captureToImage().asAndroidBitmap()
        val middle = resting.height / 2
        val thumbX = restingSwitch.width * 3 / 4
        val thumbY = restingSwitch.height / 2
        val badgeX = with(compose.density) { 18.dp.roundToPx() }
        val insideRightEdge = resting.width - with(compose.density) { 4.dp.roundToPx() }
        assertEquals(Color.parseColor(thumbColor), restingSwitch.getPixel(thumbX, thumbY))
        row.performTouchInput { down(center) }
        try {
            compose.mainClock.advanceTimeBy(450)
            if (uiEvidenceEnabled()) SystemClock.sleep(350)
            val pressed = row.captureToImage().asAndroidBitmap()
            assertEquals(resting.getPixel(0, 0), pressed.getPixel(0, 0))
            assertEquals(Color.parseColor(pressedFill), pressed.getPixel(insideRightEdge, middle))
            assertEquals(resting.getPixel(badgeX, middle), pressed.getPixel(badgeX, middle))
            assertEquals(
                Color.parseColor(thumbColor),
                receive.captureToImage().asAndroidBitmap().getPixel(thumbX, thumbY)
            )
            captureUiEvidence("279-review-row-${appearance.name}.png")
        } finally {
            row.performTouchInput { cancel() }
        }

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
}
