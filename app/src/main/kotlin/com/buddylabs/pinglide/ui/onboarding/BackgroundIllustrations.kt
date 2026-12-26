package com.buddylabs.pinglide.ui.onboarding

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.buddylabs.pinglide.R

@Composable
internal fun BatteryIllustration() {
    MiniMenu(R.string.background_menu_battery) {
        MiniBatteryOption(R.string.background_menu_balanced, selected = false)
        MiniBatteryOption(R.string.background_menu_unrestricted, selected = true)
    }
}

@Composable
internal fun AutostartIllustration() {
    val colors = MaterialTheme.colorScheme
    MiniMenu(R.string.background_menu_autostart) {
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 1.dp).padding(bottom = 1.dp)
                .background(colorResource(R.color.guide_illustration_highlight))
                .border(1.dp, colorResource(R.color.guide_illustration_outline))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MiniAppLabel(Modifier.weight(1f))
            Box(
                Modifier.size(width = 22.dp, height = 13.dp).background(colors.primary, CircleShape)
                    .padding(2.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Box(Modifier.size(9.dp).background(colors.onPrimary, CircleShape))
            }
        }
    }
}

@Composable
internal fun RecentsIllustration() {
    val colors = MaterialTheme.colorScheme
    val cardWidth = 70.dp * LocalDensity.current.fontScale
    Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
        MiniLabel(R.string.background_menu_recents, emphasized = true)
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier.weight(1f, fill = false).widthIn(max = cardWidth),
                shape = RoundedCornerShape(6.dp),
                color = colors.surface,
                border = BorderStroke(1.dp, colorResource(R.color.guide_recents_card_outline)),
                shadowElevation = 2.dp
            ) {
                Column(Modifier.padding(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    MiniAppLabel()
                    Column(Modifier.clip(RoundedCornerShape(3.dp))) {
                        repeat(4) {
                            Box(
                                Modifier.fillMaxWidth().height(4.dp)
                                    .background(colors.surfaceContainerHigh)
                            )
                            Box(Modifier.fillMaxWidth().height(3.dp).background(colors.surface))
                        }
                    }
                }
            }
            Column(
                Modifier.weight(0.5f, fill = false),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Box(
                    Modifier.size(25.dp)
                        .background(
                            colorResource(R.color.guide_illustration_highlight),
                            CircleShape
                        )
                        .border(
                            1.dp,
                            colorResource(R.color.guide_illustration_outline),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painterResource(R.drawable.ic_lock),
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = colors.onPrimaryContainer
                    )
                }
                MiniLabel(R.string.background_menu_lock, emphasized = true)
            }
        }
    }
}

@Composable
private fun MiniMenu(@StringRes title: Int, options: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.widthIn(max = 158.dp).fillMaxWidth(),
        shape = RoundedCornerShape(9.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 2.dp
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 21.dp).background(colors.surfaceContainerLow)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(painterResource(R.drawable.ic_back_chevron), null, Modifier.size(10.dp))
                MiniLabel(title, emphasized = true)
            }
            options()
        }
    }
}

@Composable
private fun MiniBatteryOption(@StringRes label: Int, selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val indicator = if (selected) colors.primary else colors.outline
    val highlight = if (selected) {
        Modifier.padding(horizontal = 1.dp).padding(bottom = 1.dp)
            .background(colorResource(R.color.guide_illustration_highlight))
            .border(1.dp, colorResource(R.color.guide_illustration_outline))
    } else {
        Modifier
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 22.dp).then(highlight)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(9.dp).border(1.dp, indicator, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (selected) Box(Modifier.size(5.dp).background(indicator, CircleShape))
        }
        MiniLabel(label, emphasized = selected)
    }
}

@Composable
private fun MiniAppLabel(modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painterResource(R.mipmap.ic_launcher),
            contentDescription = null,
            modifier = Modifier.size(16.dp).clip(RoundedCornerShape(4.dp))
        )
        MiniLabel(R.string.app_name, emphasized = true)
    }
}

@Composable
private fun MiniLabel(@StringRes label: Int, emphasized: Boolean = false) {
    Text(
        stringResource(label),
        fontSize = 10.sp,
        lineHeight = 12.sp,
        letterSpacing = 0.sp,
        fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Normal
    )
}
