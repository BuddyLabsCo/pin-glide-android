package com.buddylabs.pinglide.ui.components

import android.content.Context
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

internal fun SemanticsNodeInteraction.assertAccountFallbackIcon(context: Context) {
    val actual = captureToImage().asAndroidBitmap()
    val tint = context.getColor(R.color.primary)
    val middle = actual.width / 2
    assertEquals("Circle uses the theme tint", tint, actual.getPixel(middle, actual.height / 6))
    assertTrue("Person outline is visible", actual.getPixel(middle, actual.height / 2) != tint)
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
