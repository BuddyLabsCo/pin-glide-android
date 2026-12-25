package com.buddylabs.pinglide.ui.home

import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.app.LocalizedContent
import com.buddylabs.pinglide.domain.pairing.Presence
import com.buddylabs.pinglide.domain.pairing.TargetDevice
import com.buddylabs.pinglide.domain.settings.AppLanguage
import com.buddylabs.pinglide.ui.components.PinGlideTheme
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test

class TargetRowTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun heldPressStaysInsideTheRowAndTheSwitchActsIndependently() {
        val now = Instant.now()
        val actions = mutableListOf<String>()
        compose.setContent {
            LocalizedContent(AppLanguage.English) {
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
        val resting = row.captureToImage().asAndroidBitmap()
        row.performTouchInput { down(center) }
        try {
            compose.mainClock.advanceTimeBy(450)
            val pressed = row.captureToImage().asAndroidBitmap()
            val insideRightEdge = resting.width - with(compose.density) { 4.dp.roundToPx() }
            val middle = resting.height / 2
            assertEquals(resting.getPixel(0, 0), pressed.getPixel(0, 0))
            assertNotEquals(
                resting.getPixel(insideRightEdge, middle),
                pressed.getPixel(insideRightEdge, middle)
            )
        } finally {
            row.performTouchInput { cancel() }
        }

        compose.onNodeWithContentDescription("Receive SMS on My computer")
            .performTouchInput { click() }
        row.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("receive: false", "details"), actions) }
    }
}
