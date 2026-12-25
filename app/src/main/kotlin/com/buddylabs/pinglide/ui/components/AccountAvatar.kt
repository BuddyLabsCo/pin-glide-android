package com.buddylabs.pinglide.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.buddylabs.pinglide.R
import com.buddylabs.pinglide.domain.identity.AccountState

internal val LocalAccountState = compositionLocalOf { AccountState(loading = false) }

@Composable
internal fun AccountAvatar(
    size: Dp,
    state: AccountState = LocalAccountState.current,
    shape: Shape = CircleShape
) {
    val modifier = Modifier.size(size).testTag("account-avatar")
    val picture = state.presentation?.picture.takeIf { state.established }
    val image = remember(picture) {
        picture?.let {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(it, 0, it.size, bounds)
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            if (longest !in 1..4096) {
                null
            } else {
                val options = BitmapFactory.Options().apply {
                    inSampleSize = (longest / 256).coerceAtLeast(1)
                }
                BitmapFactory.decodeByteArray(it, 0, it.size, options)?.asImageBitmap()
            }
        }
    }
    val portraitModifier = if (size == 92.dp && state.established) {
        modifier.dropShadow(
            shape,
            Shadow(
                radius = 24.dp,
                color = MaterialTheme.colorScheme.primary,
                offset = DpOffset(0.dp, 10.dp),
                alpha = 0.18f
            )
        )
    } else {
        modifier
    }.clip(shape)
    if (image == null) {
        val colors = MaterialTheme.colorScheme
        Icon(
            painterResource(R.drawable.ic_account_circle),
            contentDescription = null,
            modifier = portraitModifier,
            tint = if (state.established) colors.primary else colors.onPrimaryContainer
        )
    } else {
        Image(
            image,
            contentDescription = null,
            modifier = portraitModifier,
            contentScale = ContentScale.Crop
        )
    }
}
