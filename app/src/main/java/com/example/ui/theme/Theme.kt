package com.example.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

val LocalSkyThemeSpec = staticCompositionLocalOf { SkyThemePalettes.SkyLight }

val SkyShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(16.dp),
    medium = RoundedCornerShape(22.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

object SkyTheme {
    val spec: ThemeSpec
        @Composable
        @ReadOnlyComposable
        get() = LocalSkyThemeSpec.current
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun SkyAssistantTheme(
    preset: SkyThemePreset = SkyThemePreset.SKY,
    mode: SkyThemeMode = SkyThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (mode) {
        SkyThemeMode.SYSTEM -> systemDark
        SkyThemeMode.LIGHT -> false
        SkyThemeMode.DARK -> true
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            // C13: Sync system bar icon appearance whenever theme mode changes inside an Activity.
            val window = view.context.findActivity()?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !useDark
            controller.isAppearanceLightNavigationBars = !useDark
        }
    }

    val targetSpec = SkyThemePalettes.resolve(preset, useDark)
    val colorSpring = spring<Color>(stiffness = Spring.StiffnessMediumLow)

    val animatedBg by animateColorAsState(targetSpec.bg, colorSpring, label = "bg")
    val animatedHi by animateColorAsState(targetSpec.hi, colorSpring, label = "hi")
    val animatedLo by animateColorAsState(targetSpec.lo, colorSpring, label = "lo")
    val animatedText by animateColorAsState(targetSpec.primaryText, colorSpring, label = "text")
    val animatedMuted by animateColorAsState(targetSpec.mutedText, colorSpring, label = "muted")
    val animatedAccent by animateColorAsState(targetSpec.accent, colorSpring, label = "accent")
    val animatedAccentFill by animateColorAsState(targetSpec.accentFill, colorSpring, label = "accentFill")
    val animatedOnAccent by animateColorAsState(targetSpec.onAccentText, colorSpring, label = "onAccent")
    val animatedAccentText by animateColorAsState(targetSpec.accentText, colorSpring, label = "accentText")
    val animatedHairline by animateColorAsState(targetSpec.hairline, colorSpring, label = "hairline")
    // C12: Animate status text/fill colors in lockstep with background instead of snapping.
    val animatedSuccessText by animateColorAsState(targetSpec.successText, colorSpring, label = "successText")
    val animatedWarningText by animateColorAsState(targetSpec.warningText, colorSpring, label = "warningText")
    val animatedErrorText by animateColorAsState(targetSpec.errorText, colorSpring, label = "errorText")
    val animatedErrorFill by animateColorAsState(targetSpec.errorFill, colorSpring, label = "errorFill")

    val activeSpec = targetSpec.copy(
        bg = animatedBg,
        hi = animatedHi,
        lo = animatedLo,
        primaryText = animatedText,
        mutedText = animatedMuted,
        accent = animatedAccent,
        accentFill = animatedAccentFill,
        onAccentText = animatedOnAccent,
        accentText = animatedAccentText,
        hairline = animatedHairline,
        successText = animatedSuccessText,
        warningText = animatedWarningText,
        errorText = animatedErrorText,
        errorFill = animatedErrorFill
    )

    // C11: Ensure M3 surfaceVariant/onSurfaceVariant, secondary/onSecondary, and error/onError
    // all meet WCAG 2.1 >= 4.5:1 across every palette.
    val surfaceVariant = lerp(activeSpec.bg, activeSpec.lo, 0.25f)
    val m3Scheme = if (useDark) {
        darkColorScheme(
            primary = activeSpec.accentFill,
            onPrimary = activeSpec.onAccentText,
            secondary = activeSpec.accentFill,
            onSecondary = activeSpec.onAccentText,
            background = activeSpec.bg,
            onBackground = activeSpec.primaryText,
            surface = activeSpec.bg,
            onSurface = activeSpec.primaryText,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = activeSpec.mutedText,
            outline = activeSpec.hairline,
            error = activeSpec.errorFill,
            onError = activeSpec.onErrorFill
        )
    } else {
        lightColorScheme(
            primary = activeSpec.accentFill,
            onPrimary = activeSpec.onAccentText,
            secondary = activeSpec.accentFill,
            onSecondary = activeSpec.onAccentText,
            background = activeSpec.bg,
            onBackground = activeSpec.primaryText,
            surface = activeSpec.bg,
            onSurface = activeSpec.primaryText,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = activeSpec.mutedText,
            outline = activeSpec.hairline,
            error = activeSpec.errorFill,
            onError = activeSpec.onErrorFill
        )
    }

    CompositionLocalProvider(LocalSkyThemeSpec provides activeSpec) {
        MaterialTheme(
            colorScheme = m3Scheme,
            typography = SkyTypography,
            shapes = SkyShapes,
            content = content
        )
    }
}
