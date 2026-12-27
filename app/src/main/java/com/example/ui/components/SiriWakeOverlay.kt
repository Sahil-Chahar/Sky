package com.example.ui.components

import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.provider.Settings
import android.view.RoundedCorner
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.ui.theme.SkyThemePalettes
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

enum class SiriWakeStyle(val id: String, val displayName: String, val subtitle: String) {
    SIRI_GLOW(
        "siri_glow",
        "Siri Glow (Default)",
        "Apple-Intelligence light that climbs the screen edges and follows the display corners"
    ),
    SIRI_ORB(
        "siri_orb",
        "Siri Orb",
        "Dynamic-Island style pill with a living colour halo and voice bars"
    ),
    SIRI_WAVE(
        "siri_wave",
        "Siri Wave",
        "Classic Siri waveform that rises and falls with your voice"
    )
}

enum class AssistantOverlayPhase {
    IDLE,
    LISTENING,
    THINKING,
    EXECUTING_TASK,
    COUNTDOWN_TIER2,
    STREAMING_REPLY
}

private fun readReducedMotion(context: android.content.Context): Boolean {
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
 * Siri-style wake animation rendered on Canvas.
 *
 *  - One frame-clock loop drives everything, stopping automatically when IDLE and settled or when
 *    reduced motion is enabled (C3).
 *  - Zero allocations per frame: shaders, paints, matrices, comet arrays and paths are created once.
 *  - Honors reduced-motion (animator scale 0), refreshed on ON_RESUME (C27).
 */
private class SiriRenderer(private val dp: Float, palette: List<androidx.compose.ui.graphics.Color>) {

    private val base = palette.map { it.toArgb() }
    private val colorsA = (base + base.first()).toIntArray()
    private val colorsB = run {
        val rot = base.drop(3) + base.take(3)
        (rot.reversed() + rot.last()).toIntArray()
    }
    private val posA = FloatArray(colorsA.size) { it.toFloat() / (colorsA.size - 1) }
    private val posB = FloatArray(colorsB.size) { it.toFloat() / (colorsB.size - 1) }

    // C26: Hoisted arrays avoid per-frame allocations while thinking.
    private val cometWidths = floatArrayOf(2.5f, 7f, 16f)
    private val cometAlphas = floatArrayOf(0.95f, 0.40f, 0.16f)

    private val shaderA = SweepGradient(0f, 0f, colorsA, posA)
    private val shaderB = SweepGradient(0f, 0f, colorsB, posB)
    private val shaderComet = SweepGradient(
        0f, 0f,
        intArrayOf(0x00FFFFFF, 0x00FFFFFF, 0x99FFFFFF.toInt(), 0xF0FFFFFF.toInt(), 0x00FFFFFF, 0x00FFFFFF),
        floatArrayOf(0f, 0.52f, 0.64f, 0.70f, 0.78f, 1f)
    )

    private val matrix = Matrix()
    private val rect = RectF()
    private val wavePath = Path()

    private val paintA = strokePaint().apply { shader = shaderA }
    private val paintB = strokePaint().apply {
        shader = shaderB
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val paintComet = strokePaint().apply {
        shader = shaderComet
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val revealShader = LinearGradient(
        0f, 0f, 0f, 1f, 0x00000000, 0xFF000000.toInt(), Shader.TileMode.CLAMP
    )
    private val revealPaint = Paint().apply {
        shader = revealShader
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }

    private fun strokePaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }

    private fun rotate(shader: SweepGradient, degrees: Float, cx: Float, cy: Float) {
        matrix.setRotate(degrees)
        matrix.postTranslate(cx, cy)
        shader.setLocalMatrix(matrix)
    }

    private fun smooth(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun drawGlow(
        nc: android.graphics.Canvas,
        w: Float,
        h: Float,
        cornerPx: Float,
        entry: Float,
        level: Float,
        thinking: Float,
        clock: Float
    ) {
        // C9: Guard zero/negative bounds so RectF and scale matrix never become singular.
        if (w <= 1f || h <= 1f) return
        val maxInset = min(w, h) * 0.49f
        val cx = w * 0.5f
        val cy = h * 0.5f
        val gain = (1f + level * 0.8f) * (1f + 0.05f * sin(clock * 2.1f))
        val intensity = 0.62f + 0.38f * level
        val entryAlpha = smooth(entry)

        // Single offscreen layer scoped solely to drawGlow so DST_IN reveal works accurately (C10).
        val layerToken = nc.saveLayer(0f, 0f, w, h, null)

        rotate(shaderA, clock * 34f, cx, cy)
        val layersA = 26
        for (i in layersA - 1 downTo 0) {
            val t = i / (layersA - 1).toFloat()
            val sw = (2.0f + 26f * t.pow(1.5f)) * dp * gain
            val rim = if (i < 4) 0.22f * (1f - i / 4f) else 0f
            val a = (0.075f + rim) * intensity * entryAlpha
            paintA.strokeWidth = sw
            paintA.alpha = (a * 255f).toInt().coerceIn(0, 255)
            val inset = (sw * 0.5f).coerceAtMost(maxInset)
            rect.set(inset, inset, w - inset, h - inset)
            val r = max(cornerPx - inset, 10f * dp)
            nc.drawRoundRect(rect, r, r, paintA)
        }

        rotate(shaderB, -clock * 23f + 140f, cx, cy)
        val layersB = 14
        for (i in layersB - 1 downTo 0) {
            val t = i / (layersB - 1).toFloat()
            val sw = (2.0f + 20f * t.pow(1.5f)) * dp * gain
            val a = 0.05f * intensity * entryAlpha
            paintB.strokeWidth = sw
            paintB.alpha = (a * 255f).toInt().coerceIn(0, 255)
            val inset = (sw * 0.5f).coerceAtMost(maxInset)
            rect.set(inset, inset, w - inset, h - inset)
            val r = max(cornerPx - inset, 10f * dp)
            nc.drawRoundRect(rect, r, r, paintB)
        }

        if (thinking > 0.02f) {
            rotate(shaderComet, clock * 150f, cx, cy)
            for (i in 2 downTo 0) {
                val sw = cometWidths[i] * dp * (1f + level * 0.4f)
                paintComet.strokeWidth = sw
                paintComet.alpha = (cometAlphas[i] * thinking * entryAlpha * 255f).toInt().coerceIn(0, 255)
                val inset = (sw * 0.5f).coerceAtMost(maxInset)
                rect.set(inset, inset, w - inset, h - inset)
                val r = max(cornerPx - inset, 10f * dp)
                nc.drawRoundRect(rect, r, r, paintComet)
            }
        }

        val e = entry.coerceIn(0f, 1f)
        val y0 = h * (1f - 1.3f * e)
        matrix.setScale(1f, (h * 0.3f).coerceAtLeast(1f))
        matrix.postTranslate(0f, y0)
        revealShader.setLocalMatrix(matrix)
        nc.drawRect(0f, 0f, w, h, revealPaint)

        nc.restoreToCount(layerToken)
    }

    fun drawOrb(
        nc: android.graphics.Canvas,
        w: Float,
        topInsetPx: Float,
        entry: Float,
        level: Float,
        thinking: Float,
        clock: Float
    ) {
        if (w <= 1f) return
        val e = smooth(entry)
        val pillW = (118f + 118f * level) * dp * e
        val pillH = (34f + 22f * level) * dp * e
        if (pillW < 2f || pillH < 2f) return
        val cx = w * 0.5f
        // C14: Clear status bar / display cutout inside full-bleed overlays.
        val top = topInsetPx + 12f * dp
        val cy = top + pillH * 0.5f
        val radius = pillH * 0.5f

        rotate(shaderA, clock * 60f, cx, cy)
        val layers = 20
        for (i in layers - 1 downTo 0) {
            val t = i / (layers - 1).toFloat()
            val sw = (2f + 24f * t.pow(1.5f)) * dp * (1f + level * 0.6f)
            val rim = if (i < 3) 0.25f * (1f - i / 3f) else 0f
            val a = (0.085f + rim) * (0.7f + 0.3f * level) * e
            paintA.strokeWidth = sw
            paintA.alpha = (a * 255f).toInt().coerceIn(0, 255)
            rect.set(cx - pillW * 0.5f, top, cx + pillW * 0.5f, top + pillH)
            nc.drawRoundRect(rect, radius, radius, paintA)
        }
        if (thinking > 0.02f) {
            rotate(shaderComet, clock * 200f, cx, cy)
            paintComet.strokeWidth = 3f * dp
            paintComet.alpha = (0.95f * thinking * e * 255f).toInt().coerceIn(0, 255)
            rect.set(cx - pillW * 0.5f, top, cx + pillW * 0.5f, top + pillH)
            nc.drawRoundRect(rect, radius, radius, paintComet)
        }

        paintFill.shader = null
        paintFill.xfermode = null
        paintFill.color = 0xF2050507.toInt()
        rect.set(cx - pillW * 0.5f, top, cx + pillW * 0.5f, top + pillH)
        nc.drawRoundRect(rect, radius, radius, paintFill)

        val bars = 5
        val barW = 3.2f * dp
        val gap = 4.6f * dp
        val totalW = bars * barW + (bars - 1) * gap
        val maxBar = pillH * 0.62f
        paintFill.color = 0xFFFFFFFF.toInt()
        for (i in 0 until bars) {
            val wave = abs(sin(clock * (3.4f + i * 0.9f) + i * 1.3f))
            val travelling = 0.5f + 0.5f * sin(clock * 5f - i * 0.9f)
            val amp = (1f - thinking) * (0.18f + 0.82f * level * wave) + thinking * (0.25f + 0.55f * travelling)
            val bh = max(barW, maxBar * amp.coerceIn(0f, 1f)) * e
            val bx = cx - totalW * 0.5f + i * (barW + gap)
            paintFill.alpha = (0.92f * 255f * e).toInt().coerceIn(0, 255)
            rect.set(bx, cy - bh * 0.5f, bx + barW, cy + bh * 0.5f)
            nc.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, paintFill)
        }
        paintFill.alpha = 255
    }

    private val waveColors = intArrayOf(
        0xFFFF6778.toInt(), 0xFF8D99FF.toInt(), 0xFFBC82F3.toInt(), 0xFFFFBA71.toInt(), 0xFF7FE3FF.toInt()
    )
    private val waveFreq = floatArrayOf(1.9f, 2.7f, 3.5f, 2.3f, 4.2f)
    private val waveSpeed = floatArrayOf(2.2f, -2.9f, 3.6f, -1.7f, 4.4f)
    private val waveAmp = floatArrayOf(1.0f, 0.82f, 0.64f, 0.5f, 0.34f)

    fun drawWave(
        nc: android.graphics.Canvas,
        w: Float,
        h: Float,
        entry: Float,
        level: Float,
        thinking: Float,
        clock: Float
    ) {
        if (w <= 1f || h <= 1f) return
        val e = smooth(entry)
        if (e < 0.01f) return
        val bandH = 210f * dp
        val cy = h - bandH * 0.52f
        val maxAmp = bandH * 0.46f
        val amp = maxAmp * (0.05f + 0.95f * max(level, thinking * 0.5f)) * e
        val step = max(3f * dp, 2f)
        val points = (w / step).toInt() + 1

        for (pass in 0..1) {
            for (i in waveColors.indices) {
                wavePath.reset()
                val k = waveFreq[i]
                val phase = clock * waveSpeed[i] * (1f + thinking * 0.9f)
                for (p in 0..points) {
                    val x = min(p * step, w)
                    val xn = (x / w) * 4f - 2f
                    val att = (4f / (4f + xn.pow(4))).pow(4)
                    val y = cy - amp * waveAmp[i] * att * sin(k * xn * PI.toFloat() * 0.5f - phase)
                    if (p == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
                }
                paintWave.color = waveColors[i]
                if (pass == 0) {
                    paintWave.strokeWidth = 11f * dp
                    paintWave.alpha = (0.14f * 255f * e).toInt().coerceIn(0, 255)
                } else {
                    paintWave.strokeWidth = 2.6f * dp
                    paintWave.alpha = (0.95f * 255f * e).toInt().coerceIn(0, 255)
                }
                nc.drawPath(wavePath, paintWave)
            }
        }
        paintWave.color = 0xFFFFFFFF.toInt()
        paintWave.strokeWidth = 1.2f * dp
        paintWave.alpha = (0.35f * 255f * e).toInt().coerceIn(0, 255)
        nc.drawLine(w * 0.08f, cy, w * 0.92f, cy, paintWave)
    }
}

@Composable
fun SiriWakeOverlay(
    style: SiriWakeStyle,
    phase: AssistantOverlayPhase,
    micRms: Float,
    ttsPulse: Float,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val topInsetPx = WindowInsets.statusBars.getTop(density).toFloat()

    // C27: Re-read reduced motion preference whenever the host resumes.
    var reducedMotion by remember(context) { mutableStateOf(readReducedMotion(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reducedMotion = readReducedMotion(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // C8: Refresh rounded corner radius on layout changes / attach / rotation / fold.
    val fallbackCornerPx = with(density) { 28.dp.toPx() }
    var cornerPx by remember(fallbackCornerPx) { mutableFloatStateOf(fallbackCornerPx) }
    DisposableEffect(view, fallbackCornerPx) {
        fun updateCorner() {
            cornerPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val r = view.rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius
                if (r != null && r > 0) r.toFloat() else fallbackCornerPx
            } else {
                fallbackCornerPx
            }
        }
        updateCorner()
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateCorner() }
        view.addOnLayoutChangeListener(listener)
        onDispose { view.removeOnLayoutChangeListener(listener) }
    }

    val renderer = remember(density.density) {
        SiriRenderer(density.density, SkyThemePalettes.SiriGlowPalette)
    }

    val phaseState = rememberUpdatedState(phase)
    val micState = rememberUpdatedState(micRms)
    val ttsState = rememberUpdatedState(ttsPulse)

    var clock by remember { mutableFloatStateOf(0f) }
    var level by remember { mutableFloatStateOf(0f) }
    var entry by remember { mutableFloatStateOf(0f) }
    var thinking by remember { mutableFloatStateOf(0f) }

    // C3: Stop frame-clock loop when reducedMotion is on or when IDLE animation has settled.
    LaunchedEffect(reducedMotion, phase) {
        if (reducedMotion) {
            val targetEntry = if (phase == AssistantOverlayPhase.IDLE) 0f else 1f
            val targetLevel = when (phase) {
                AssistantOverlayPhase.LISTENING -> 0.25f
                AssistantOverlayPhase.THINKING -> 0.35f
                AssistantOverlayPhase.STREAMING_REPLY -> 0.30f
                AssistantOverlayPhase.COUNTDOWN_TIER2 -> 0.40f
                AssistantOverlayPhase.EXECUTING_TASK -> 0.30f
                AssistantOverlayPhase.IDLE -> 0f
            }
            entry = targetEntry
            level = targetLevel
            thinking = 0f
            return@LaunchedEffect
        }

        if (phase == AssistantOverlayPhase.IDLE &&
            entry <= 0.003f && level <= 0.003f && thinking <= 0.003f
        ) {
            entry = 0f
            level = 0f
            thinking = 0f
            clock = 0f // C28: Reset clock while invisible to preserve Float precision forever.
            return@LaunchedEffect
        }

        var last = withFrameNanos { it }
        var speed = 1f
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1_000_000_000f).coerceIn(0f, 0.05f)
            last = now
            val p = phaseState.value

            val levelTarget = when (p) {
                AssistantOverlayPhase.LISTENING -> (micState.value * 1.3f).coerceIn(0.08f, 1f)
                AssistantOverlayPhase.THINKING -> 0.50f + 0.12f * sin(clock * 3.2f)
                AssistantOverlayPhase.STREAMING_REPLY -> (0.28f + ttsState.value * 0.72f).coerceIn(0.2f, 1f)
                AssistantOverlayPhase.COUNTDOWN_TIER2 -> 0.65f
                AssistantOverlayPhase.EXECUTING_TASK -> 0.45f
                AssistantOverlayPhase.IDLE -> 0f
            }
            val speedTarget = when (p) {
                AssistantOverlayPhase.THINKING -> 2.6f
                AssistantOverlayPhase.STREAMING_REPLY -> 1.5f
                AssistantOverlayPhase.IDLE -> 0.6f
                else -> 1.0f
            }
            val thinkingTarget = if (p == AssistantOverlayPhase.THINKING) 1f else 0f
            val entryTarget = if (p == AssistantOverlayPhase.IDLE) 0f else 1f

            val rate = if (levelTarget > level) 16f else 5f
            level += (levelTarget - level) * (1f - exp(-dt * rate))
            entry += (entryTarget - entry) * (1f - exp(-dt * 4.2f))
            thinking += (thinkingTarget - thinking) * (1f - exp(-dt * 5f))
            speed += (speedTarget - speed) * (1f - exp(-dt * 3.5f))
            clock += dt * speed

            if (p == AssistantOverlayPhase.IDLE &&
                entry <= 0.003f && level <= 0.003f && thinking <= 0.003f
            ) {
                entry = 0f
                level = 0f
                thinking = 0f
                clock = 0f
                break
            }
        }
    }

    // C10: Do not wrap the Canvas in an extra Offscreen layer (breaks SCREEN blend on SIRI_WAVE
    // and doubles GPU allocations for SIRI_GLOW).
    Canvas(modifier = modifier) {
        val e = entry
        if (e <= 0.003f || size.width <= 1f || size.height <= 1f) return@Canvas
        drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            when (style) {
                SiriWakeStyle.SIRI_GLOW ->
                    renderer.drawGlow(nc, size.width, size.height, cornerPx, e, level, thinking, clock)
                SiriWakeStyle.SIRI_ORB ->
                    renderer.drawOrb(nc, size.width, topInsetPx, e, level, thinking, clock)
                SiriWakeStyle.SIRI_WAVE ->
                    renderer.drawWave(nc, size.width, size.height, e, level, thinking, clock)
            }
        }
    }
}
