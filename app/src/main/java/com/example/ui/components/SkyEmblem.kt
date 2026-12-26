package com.example.ui.components

import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R

private fun readEmblemReducedMotion(context: android.content.Context): Boolean {
    return try {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    } catch (_: Throwable) {
        false
    }
}

/**
 * Sky brand emblem: the embossed "S + wing" logo (same artwork as the launcher icon),
 * with a gentle float / breathe animation. Honors Android reduced motion
 * (ANIMATOR_DURATION_SCALE == 0f), refreshed on ON_RESUME (C27).
 */
@Composable
fun SkyEmblem(
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    animateFloat: Boolean = true
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    var reducedMotion by remember(context) { mutableStateOf(readEmblemReducedMotion(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reducedMotion = readEmblemReducedMotion(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val animated = animateFloat && !reducedMotion
    // C2: Only instantiate infinite transition when animation is actually enabled.
    val animModifier = if (animated) {
        val infiniteTransition = rememberInfiniteTransition(label = "skyEmblemFloat")
        val floatOffsetDp = infiniteTransition.animateFloat(
            initialValue = -3f,
            targetValue = 3f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "floatY"
        )
        val breatheScale = infiniteTransition.animateFloat(
            initialValue = 0.98f,
            targetValue = 1.03f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "breathe"
        )
        // C2/C29: Read animated dp/scale strictly in graphicsLayer draw phase (no relayout).
        Modifier.graphicsLayer {
            translationY = floatOffsetDp.value * density.density
            scaleX = breatheScale.value
            scaleY = breatheScale.value
        }
    } else {
        Modifier
    }

    Image(
        painter = painterResource(id = R.drawable.sky_logo),
        contentDescription = "Sky AI logo",
        contentScale = ContentScale.Fit,
        modifier = modifier
            .size(size)
            .then(animModifier)
    )
}
