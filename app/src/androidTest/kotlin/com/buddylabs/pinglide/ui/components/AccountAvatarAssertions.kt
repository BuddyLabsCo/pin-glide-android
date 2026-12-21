package com.buddylabs.pinglide.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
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
