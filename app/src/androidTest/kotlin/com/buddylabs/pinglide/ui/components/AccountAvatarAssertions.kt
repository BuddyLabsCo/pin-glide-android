package com.buddylabs.pinglide.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.R
import kotlin.math.abs
import org.junit.Assert.assertTrue

internal fun SemanticsNodeInteraction.assertApprovedAccountPortrait(context: Context) {
    val actual = captureToImage().asAndroidBitmap()
    val expected = Bitmap.createScaledBitmap(
        BitmapFactory.decodeResource(context.resources, R.drawable.account_default_avatar),
        actual.width,
        actual.height,
        true
    )
    val samples = (3..7).flatMap { row ->
        (3..7).map { column ->
            val x = actual.width * column / 10
            val y = actual.height * row / 10
            val observed = actual.getPixel(x, y)
            val reference = expected.getPixel(x, y)
            abs(Color.red(observed) - Color.red(reference)) +
                abs(Color.green(observed) - Color.green(reference)) +
                abs(Color.blue(observed) - Color.blue(reference))
        }
    }
    assertTrue("Approved portrait RGB difference: ${samples.average()}", samples.average() < 35)
}

internal fun ComposeTestRule.assertLargeAccountShadow(
    avatar: SemanticsNodeInteraction,
    root: SemanticsNodeInteraction,
    context: Context
) = with(density) {
    val bounds = avatar.getUnclippedBoundsInRoot()
    val viewport = root.getUnclippedBoundsInRoot()
    val bitmap = root.captureToImage().asAndroidBitmap()
    val x = ((bounds.left + bounds.right) / 2 - viewport.left).roundToPx()
    val y = (bounds.bottom - viewport.top + 6.dp).roundToPx()
    val surface = context.getColor(R.color.surface)
    assertTrue("Portrait shadow must extend beyond its clip", bitmap.getPixel(x, y) != surface)
}
