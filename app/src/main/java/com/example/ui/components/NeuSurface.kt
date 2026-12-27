package com.example.ui.components

import android.graphics.BlurMaskFilter
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.ui.theme.SkyTheme
import kotlin.math.min

/**
 * Reusable Neo 3D Neumorphic Surface (`NeuSurface`).
 *
 * Depths:
 *  -1 : Inset (text fields, toggle tracks, selected tab, pressed button)
 *   0 : Flat (flush surface with 1dp hairline)
 *   1 : Raised (cards, chat bubbles, buttons)
 *   2 : Floating (bottom input card, primary voice button, drawer)
 *
 * Performance optimization (PERF-S9 / C22):
 *  When [useCachedShadowForList] is true (for repeated list items such as chat bubbles,
 *  history rows, and model cards), skips the expensive `BlurMaskFilter` `drawBehind` pass and
 *  relies on the subtle diagonal gradient + hairline border for crisp 60fps scrolling.
 *  Note (C6): Hardware `BlurMaskFilter` is ignored on API 26-27 where surfaces gracefully fall
 *  back to the sculpted border and gradient.
 */
private class CachedShadowPaints {
    val lightPaint = Paint().apply { isAntiAlias = true }
    val darkPaint = Paint().apply { isAntiAlias = true }
    var lastBlurPx: Float = -1f
    var lastLightArgb: Int = 0
    var lastDarkArgb: Int = 0

    fun updateIfNeeded(blurPx: Float, lightColor: Color, darkColor: Color) {
        val safeBlur = if (blurPx.isFinite()) blurPx.coerceAtLeast(1f) else 1f
        val lArgb = lightColor.toArgb()
        val dArgb = darkColor.toArgb()
        if (safeBlur != lastBlurPx) {
            val mask = BlurMaskFilter(safeBlur, BlurMaskFilter.Blur.NORMAL)
            lightPaint.asFrameworkPaint().maskFilter = mask
            darkPaint.asFrameworkPaint().maskFilter = mask
            lastBlurPx = safeBlur
        }
        if (lArgb != lastLightArgb) {
            lightPaint.asFrameworkPaint().color = lArgb
            lastLightArgb = lArgb
        }
        if (dArgb != lastDarkArgb) {
            darkPaint.asFrameworkPaint().color = dArgb
            lastDarkArgb = dArgb
        }
    }
}

@Composable
fun NeuSurface(
    modifier: Modifier = Modifier,
    depth: Int = 1,
    shape: Shape = RoundedCornerShape(24.dp),
    pressed: Boolean = false,
    enabled: Boolean = true,
    useCachedShadowForList: Boolean = false,
    accentFill: Boolean = false,
    cornerRadiusDp: Dp = 24.dp,
    onClick: (() -> Unit)? = null,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.() -> Unit
) {
    val spec = SkyTheme.spec
    val view = LocalView.current
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressedInteraction by interactionSource.collectIsPressedAsState()
    val effectivePressed = pressed || (enabled && isPressedInteraction)
    // C25: Allow depth 0 buttons to show pressed inset state as well.
    val effectiveDepth = if (effectivePressed && depth >= 0) -1 else depth.coerceIn(-1, 2)

    val scale by animateFloatAsState(
        targetValue = if (enabled && isPressedInteraction && onClick != null) 0.97f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "neuPressScale"
    )

    val cachedPaints = remember { CachedShadowPaints() }
    val cornerPx = with(density) { cornerRadiusDp.toPx().coerceAtLeast(0f) }
    val offsetDp = when (effectiveDepth) {
        2 -> 10.dp
        1 -> 8.dp
        else -> 4.dp
    }
    val blurDp = when (effectiveDepth) {
        2 -> 22.dp
        1 -> 16.dp
        else -> 8.dp
    }
    val offsetPx = with(density) { offsetDp.toPx() }
    val blurPx = with(density) { blurDp.toPx() }

    val baseFill = if (accentFill) spec.accentFill else spec.bg
    // C5: Keep accentFill gradient subtle (+/- 6%) so onAccentText stays >= 4.5:1 across all stops.
    val topLeftTint = if (accentFill) {
        if (effectiveDepth == -1) lerpColor(baseFill, spec.lo, 0.06f)
        else lerpColor(baseFill, spec.hi, 0.06f)
    } else if (effectiveDepth == -1) {
        lerpColor(baseFill, spec.lo, if (spec.isDark) 0.35f else 0.25f)
    } else {
        lerpColor(baseFill, spec.hi, if (spec.isDark) 0.18f else 0.28f)
    }
    val bottomRightTint = if (accentFill) {
        if (effectiveDepth == -1) lerpColor(baseFill, spec.hi, 0.06f)
        else lerpColor(baseFill, spec.lo, 0.06f)
    } else if (effectiveDepth == -1) {
        lerpColor(baseFill, spec.hi, if (spec.isDark) 0.12f else 0.20f)
    } else {
        lerpColor(baseFill, spec.lo, if (spec.isDark) 0.22f else 0.16f)
    }

    val borderColor = when {
        accentFill -> spec.hi.copy(alpha = 0.32f)
        effectiveDepth == -1 -> spec.lo.copy(alpha = if (spec.isDark) 0.75f else 0.65f)
        effectiveDepth >= 1 -> spec.hi.copy(alpha = if (spec.isDark) 0.55f else 0.85f)
        else -> spec.hairline
    }

    // PERF-S9: Skip BlurMaskFilter drawBehind pass inside dense scrollable lists.
    val shadowModifier = if (effectiveDepth >= 1 && !useCachedShadowForList) {
        Modifier.drawBehind {
            if (size.width <= 0f || size.height <= 0f) return@drawBehind
            val clampedCorner = min(cornerPx, min(size.width, size.height) * 0.5f)
            val lightShadow = spec.hi.copy(alpha = if (spec.isDark) 0.48f else 0.88f)
            val darkShadow = spec.lo.copy(alpha = if (spec.isDark) 0.85f else 0.72f)
            cachedPaints.updateIfNeeded(blurPx, lightShadow, darkShadow)

            drawIntoCanvas { canvas ->
                // Top-left light highlight shadow
                canvas.drawRoundRect(
                    left = -offsetPx * 0.65f,
                    top = -offsetPx * 0.65f,
                    right = size.width - offsetPx * 0.35f,
                    bottom = size.height - offsetPx * 0.35f,
                    radiusX = clampedCorner,
                    radiusY = clampedCorner,
                    paint = cachedPaints.lightPaint
                )
                // Bottom-right dark drop shadow
                canvas.drawRoundRect(
                    left = offsetPx * 0.45f,
                    top = offsetPx * 0.45f,
                    right = size.width + offsetPx * 0.75f,
                    bottom = size.height + offsetPx * 0.75f,
                    radiusX = clampedCorner,
                    radiusY = clampedCorner,
                    paint = cachedPaints.darkPaint
                )
            }
        }
    } else {
        Modifier
    }

    val insetOverlayModifier = if (effectiveDepth == -1) {
        Modifier.drawWithContent {
            drawContent()
            // C24: Avoid degenerate 0-length linearGradient brushes when measured size is empty.
            if (size.width <= 0f || size.height <= 0f) return@drawWithContent
            val clampedCorner = min(cornerPx, min(size.width, size.height) * 0.5f)
            val strokeW = 3.dp.toPx()
            // Top-left inner shadow
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        spec.lo.copy(alpha = if (spec.isDark) 0.9f else 0.75f),
                        Color.Transparent
                    ),
                    start = Offset.Zero,
                    end = Offset((size.width * 0.45f).coerceAtLeast(1f), (size.height * 0.45f).coerceAtLeast(1f))
                ),
                cornerRadius = CornerRadius(clampedCorner, clampedCorner),
                size = Size(size.width, size.height),
                style = Stroke(width = strokeW)
            )
            // Bottom-right inner highlight
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.Transparent,
                        spec.hi.copy(alpha = if (spec.isDark) 0.35f else 0.75f)
                    ),
                    start = Offset(size.width * 0.55f, size.height * 0.55f),
                    end = Offset(size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
                ),
                cornerRadius = CornerRadius(clampedCorner, clampedCorner),
                size = Size(size.width, size.height),
                style = Stroke(width = 1.5.dp.toPx())
            )
        }
    } else {
        Modifier
    }

    val clickModifier = if (onClick != null) {
        Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button
            ) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .scale(scale)
            .then(
                if (!enabled && onClick != null) {
                    Modifier.graphicsLayer { alpha = 0.55f }
                } else {
                    Modifier
                }
            )
            .then(shadowModifier)
            .clip(shape)
            .background(
                brush = Brush.linearGradient(
                    colors = listOf(topLeftTint, baseFill, bottomRightTint),
                    start = Offset.Zero,
                    end = Offset.Infinite
                ),
                shape = shape
            )
            .border(BorderStroke(1.dp, borderColor), shape)
            .then(insetOverlayModifier)
            .then(clickModifier),
        contentAlignment = contentAlignment,
        content = content
    )
}

private fun lerpColor(start: Color, stop: Color, fraction: Float): Color {
    val f = fraction.coerceIn(0f, 1f)
    return Color(
        red = start.red + (stop.red - start.red) * f,
        green = start.green + (stop.green - start.green) * f,
        blue = start.blue + (stop.blue - start.blue) * f,
        alpha = start.alpha + (stop.alpha - start.alpha) * f
    )
}
