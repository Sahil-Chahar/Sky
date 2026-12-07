package com.example.ui.components

import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.R
import kotlin.math.roundToInt

/**
 * Sky brand emblem: the embossed "S + wing" logo (same artwork as the launcher icon),
 * with a gentle float / breathe animation. Honors Android reduced motion
 * (ANIMATOR_DURATION_SCALE == 0f).
 */
@Composable
fun SkyEmblem(
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    animateFloat: Boolean = true
) {
    val context = LocalContext.current
    val reducedMotion = remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: Throwable) {
            false
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "skyEmblemFloat")
    val floatOffsetPx by infiniteTransition.animateFloat(
        initialValue = -6f,
        targetValue = 6f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "floatY"
    )
    val breatheScale by infiniteTransition.animateFloat(
        initialValue = 0.98f,
        targetValue = 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "breathe"
    )

    val animated = animateFloat && !reducedMotion
    val effectiveOffsetY = if (animated) floatOffsetPx.roundToInt() else 0
    val effectiveScale = if (animated) breatheScale else 1f

    Image(
        painter = painterResource(id = R.drawable.sky_logo),
        contentDescription = "Sky AI logo",
        contentScale = ContentScale.Fit,
        modifier = modifier
            .size(size)
            .offset { IntOffset(0, effectiveOffsetY) }
            .graphicsLayer {
                scaleX = effectiveScale
                scaleY = effectiveScale
            }
    )
}
