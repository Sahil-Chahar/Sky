package com.example.assistant

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.MainActivity
import com.example.R
import com.example.SkyApplication
import com.example.data.local.safeTake
import com.example.engine.EmbeddingJob
import com.example.engine.SkySpeechToText
import com.example.engine.SttOutcome
import com.example.tools.ParsedToolCall
import com.example.tools.RouteAction
import com.example.tools.TaskExecutionOutcome
import com.example.ui.components.AssistantOverlayPhase
import com.example.ui.components.NeuSurface
import com.example.ui.components.SiriWakeOverlay
import com.example.ui.theme.SkyAssistantTheme
import com.example.ui.theme.SkyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG_ASSIST = "SkyAssistActivity"

/** A23: Process-scoped IO scope so "Save Note" completes even if the user immediately dismisses. */
private val overlayPersistScope = CoroutineScope(
    SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
        Log.w(TAG_ASSIST, "Overlay note persistence failed", t)
    }
)

private fun isUndoSucceeded(msg: String): Boolean =
    msg.startsWith("Undid ") ||
        msg.startsWith("Restored ") ||
        msg.startsWith("Removed ") ||
        msg.startsWith("Marked ") ||
        msg.startsWith("Deleted ") ||
        msg == "Memory is already saved." ||
        msg == "This action has already been undone."

private fun openAppDetailsSettings(context: Context) {
    try {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (t: Throwable) {
        Log.w(TAG_ASSIST, "Could not open app settings", t)
    }
}

private fun extractSafeScreenContext(intent: Intent?): String? {
    if (intent == null) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    return try {
        intent.getStringExtra("screen_context")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.safeTake(SkyVoiceInteractionSession.MAX_SCREEN_CONTEXT_CHARS)
    } catch (t: Throwable) {
        Log.w(TAG_ASSIST, "Rejected malformed screen_context extra", t)
        null
    }
}

/**
 * Translucent Assistant Activity launched via `ACTION_ASSIST`, Quick Settings Tile,
 * Homescreen Widget, or App Shortcut.
 * Applies `Window.setBackgroundBlurRadius` on API 31+ where supported.
 */
class SkyAssistActivity : ComponentActivity() {

    private val screenContextState = MutableStateFlow<String?>(null)
    private val launchGeneration = MutableStateFlow(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // B10+A39: Modern lockscreen wake APIs (API 27+) replacing deprecated manifest flag.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes.blurBehindRadius = 36
                window.setBackgroundBlurRadius(42)
            } catch (t: Throwable) {
                Log.w(TAG_ASSIST, "Window blur setup failed", t)
            }
        }

        screenContextState.value = extractSafeScreenContext(intent)

        setContent {
            val screenCtx by screenContextState.collectAsState()
            val resetKey by launchGeneration.collectAsState()
            SkyAssistantOverlayHost(
                initialScreenContext = screenCtx,
                resetKey = resetKey,
                onDismissOverlay = { finish() }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A14: Refresh screen context and reset transient overlay state on singleInstance relaunch.
        screenContextState.value = extractSafeScreenContext(intent)
        launchGeneration.value = launchGeneration.value + 1
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SkyAssistantOverlayHost(
    initialScreenContext: String? = null,
    resetKey: Int = 0,
    onDismissOverlay: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val app = remember(context) { SkyApplication.from(context) }
    val broker = app.inferenceBroker
    val settings by app.encryptedPrefs.settings.collectAsState()
    val ttsPulse by broker.ttsEngine.ttsPulse.collectAsState()
    val scope = rememberCoroutineScope()

    var phase by remember { mutableStateOf(AssistantOverlayPhase.LISTENING) }
    var micRms by remember { mutableFloatStateOf(0.15f) }
    var liveTranscript by rememberSaveable { mutableStateOf("") }
    var showKeyboardInput by rememberSaveable { mutableStateOf(false) }
    var typedQuery by rememberSaveable { mutableStateOf("") }
    var screenContext by remember { mutableStateOf(initialScreenContext) }
    var isScreenContextMode by rememberSaveable { mutableStateOf(!initialScreenContext.isNullOrBlank()) }

    var pendingTier2Call by remember { mutableStateOf<ParsedToolCall?>(null) }
    var pendingTier2Transcript by remember { mutableStateOf("") }
    var pendingTier2SttMs by remember { mutableStateOf(0L) }
    var pendingTier2NeedleMs by remember { mutableStateOf(0L) }
    var tier2CountdownRemaining by remember { mutableIntStateOf(3) }
    var tier2CountdownJob by remember { mutableStateOf<Job?>(null) }
    var runNowJob by remember { mutableStateOf<Job?>(null) }

    var taskOutcome by remember { mutableStateOf<TaskExecutionOutcome?>(null) }
    var undoStatusMessage by remember { mutableStateOf<String?>(null) }
    var undoSucceeded by remember { mutableStateOf(false) }
    var streamedReplyText by remember { mutableStateOf("") }
    var isReplyWarmingUp by remember { mutableStateOf(false) }
    var isSavingNote by remember { mutableStateOf(false) }
    var noteSaved by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var listeningJob by remember { mutableStateOf<Job?>(null) }
    var activeStt by remember { mutableStateOf<SkySpeechToText?>(null) }
    var pendingPermFixAction by remember { mutableStateOf<String?>(null) }
    var lastHandledResetKey by rememberSaveable { mutableIntStateOf(resetKey) }
    var hasStartedCurrentResetKey by rememberSaveable { mutableStateOf(false) }

    fun cancelInFlightWork() {
        listeningJob?.cancel()
        listeningJob = null
        activeStt?.cancel()
        activeStt = null
        tier2CountdownJob?.cancel()
        tier2CountdownJob = null
        runNowJob?.cancel()
        runNowJob = null
        activeJob?.cancel()
        activeJob = null
        broker.ttsEngine.stop()
    }

    fun executeTier2Now(
        call: ParsedToolCall,
        transcript: String,
        sttMs: Long,
        needleMs: Long
    ) {
        tier2CountdownJob?.cancel()
        tier2CountdownJob = null
        pendingTier2Call = null
        runNowJob?.cancel()
        runNowJob = scope.launch {
            try {
                // A24: Re-verify keyguard lock state immediately before executing Tier 2 action.
                if (broker.isDeviceKeyguardLocked()) {
                    val lockedMsg = "Device is locked. Unlock your phone to run this action."
                    phase = AssistantOverlayPhase.EXECUTING_TASK
                    taskOutcome = TaskExecutionOutcome(
                        toolName = call.toolName,
                        title = "Unlock Required",
                        spokenSummary = lockedMsg,
                        executionPathUsed = "Lockscreen Gate (Tier 2 Blocked)",
                        isReversible = false
                    )
                    broker.ttsEngine.speakImmediate(
                        text = lockedMsg,
                        speechRate = settings.ttsSpeechRate,
                        pitch = settings.ttsPitch,
                        enabled = settings.ttsEnabled
                    )
                    return@launch
                }

                phase = AssistantOverlayPhase.EXECUTING_TASK
                val outcome = broker.taskExecutor.executeToolCall(
                    transcript = transcript,
                    call = call,
                    sttLatencyMs = sttMs,
                    needleLatencyMs = needleMs,
                    isGhostMode = false
                )
                taskOutcome = outcome
                broker.ttsEngine.speakImmediate(
                    text = outcome.spokenSummary,
                    speechRate = settings.ttsSpeechRate,
                    pitch = settings.ttsPitch,
                    enabled = settings.ttsEnabled
                )
                if (!settings.ttsEnabled) {
                    AudioVadRecorder.playEarcon(isWake = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG_ASSIST, "Tier 2 execution failed", t)
                phase = AssistantOverlayPhase.IDLE
                liveTranscript = "Action failed: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    fun submitQuery(
        queryText: String,
        pcmSamples: FloatArray? = null,
        useScreenCtx: Boolean = isScreenContextMode
    ) {
        // A4: Cancel any pending countdown, dictation, or TTS before submitting a new query.
        cancelInFlightWork()
        pendingTier2Call = null
        taskOutcome = null
        undoStatusMessage = null
        undoSucceeded = false
        noteSaved = false
        isSavingNote = false

        // A8: Consume screen-context mode for a single turn so subsequent commands can use tools.
        val ctxForTurn = if (useScreenCtx) screenContext else null
        if (useScreenCtx) {
            isScreenContextMode = false
        }

        activeJob = scope.launch {
            try {
                phase = AssistantOverlayPhase.THINKING
                val result = broker.processVoiceOrTextCommand(
                    pcm16kMono = pcmSamples,
                    textInput = queryText,
                    isScreenContextQuery = useScreenCtx,
                    isGhostMode = false,
                    autoExecuteTier1 = true
                )
                liveTranscript = result.transcript

                when (val route = result.routeAction) {
                    is RouteAction.ExecuteImmediately -> {
                        phase = AssistantOverlayPhase.EXECUTING_TASK
                        taskOutcome = result.executionOutcome
                        result.executionOutcome?.spokenSummary?.let { summary ->
                            broker.ttsEngine.speakImmediate(
                                text = summary,
                                speechRate = settings.ttsSpeechRate,
                                pitch = settings.ttsPitch,
                                enabled = settings.ttsEnabled
                            )
                        }
                        if (!settings.ttsEnabled) {
                            AudioVadRecorder.playEarcon(isWake = false)
                        }
                    }

                    is RouteAction.StartTier2Countdown -> {
                        phase = AssistantOverlayPhase.COUNTDOWN_TIER2
                        pendingTier2Call = route.call
                        pendingTier2Transcript = result.transcript
                        pendingTier2SttMs = result.sttLatencyMs
                        pendingTier2NeedleMs = result.needleLatencyMs
                        tier2CountdownRemaining = route.countdownSeconds
                        tier2CountdownJob?.cancel()
                        tier2CountdownJob = scope.launch {
                            try {
                                while (tier2CountdownRemaining > 0) {
                                    delay(1000L)
                                    tier2CountdownRemaining--
                                }
                                val callToRun = pendingTier2Call
                                if (callToRun != null) {
                                    executeTier2Now(
                                        call = callToRun,
                                        transcript = pendingTier2Transcript,
                                        sttMs = pendingTier2SttMs,
                                        needleMs = pendingTier2NeedleMs
                                    )
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Log.w(TAG_ASSIST, "Tier 2 countdown failed", t)
                                pendingTier2Call = null
                                phase = AssistantOverlayPhase.IDLE
                            }
                        }
                    }

                    is RouteAction.RequireUnlockForTier2 -> {
                        phase = AssistantOverlayPhase.EXECUTING_TASK
                        val msg = "Unlock your phone first to run ${route.tool.title}."
                        taskOutcome = TaskExecutionOutcome(
                            toolName = route.tool.name,
                            title = "Unlock Required · ${route.tool.title}",
                            spokenSummary = msg,
                            executionPathUsed = "Lockscreen Gate (Tier 2 Blocked)",
                            isReversible = false
                        )
                        broker.ttsEngine.speakImmediate(
                            text = msg,
                            speechRate = settings.ttsSpeechRate,
                            pitch = settings.ttsPitch,
                            enabled = settings.ttsEnabled
                        )
                    }

                    is RouteAction.RouteToReplyModel -> {
                        // Only load Reply GGUF AFTER router returns "no tool"
                        phase = AssistantOverlayPhase.STREAMING_REPLY
                        streamedReplyText = ""
                        isReplyWarmingUp = true
                        broker.streamReplyForQuery(
                            history = emptyList(),
                            userPrompt = result.transcript.ifBlank { queryText },
                            screenContextSnippet = ctxForTurn
                        ).catch { err ->
                            Log.w(TAG_ASSIST, "Reply stream error", err)
                            isReplyWarmingUp = false
                            streamedReplyText = streamedReplyText.ifBlank {
                                "Sorry, I couldn't generate a reply: ${err.message ?: err.javaClass.simpleName}"
                            }
                        }.collect { chunk ->
                            isReplyWarmingUp = chunk.isWarmingUp
                            streamedReplyText = chunk.accumulatedContent
                            if (chunk.tokenDelta.isNotEmpty()) {
                                broker.ttsEngine.feedStreamingToken(
                                    tokenDelta = chunk.tokenDelta,
                                    speechRate = settings.ttsSpeechRate,
                                    pitch = settings.ttsPitch,
                                    enabled = settings.ttsEnabled
                                )
                            }
                            if (chunk.isFinished) {
                                broker.ttsEngine.flushStreamingSentences(
                                    speechRate = settings.ttsSpeechRate,
                                    pitch = settings.ttsPitch,
                                    enabled = settings.ttsEnabled
                                )
                                if (!settings.ttsEnabled) {
                                    AudioVadRecorder.playEarcon(isWake = false)
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG_ASSIST, "submitQuery failed", t)
                isReplyWarmingUp = false
                phase = AssistantOverlayPhase.IDLE
                liveTranscript = "Something went wrong: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    fun startListening() {
        // A4/A33: Cancel prior generation/countdown/TTS and clear stale cards on mic retry.
        cancelInFlightWork()
        pendingTier2Call = null
        taskOutcome = null
        undoStatusMessage = null
        undoSucceeded = false
        noteSaved = false
        isSavingNote = false

        listeningJob = scope.launch {
            val stt = SkySpeechToText(context)
            activeStt = stt
            try {
                phase = AssistantOverlayPhase.LISTENING
                liveTranscript = ""
                // A34: Brief delay so wake earcon does not bleed into SpeechRecognizer start.
                delay(120L)
                when (val outcome = stt.listenOnce(
                    onRms = { rms -> micRms = rms },
                    onPartial = { partial -> liveTranscript = partial }
                )) {
                    is SttOutcome.Text -> {
                        if (!showKeyboardInput) {
                            submitQuery(queryText = outcome.text, useScreenCtx = isScreenContextMode)
                        }
                    }
                    SttOutcome.NoSpeech -> {
                        phase = AssistantOverlayPhase.IDLE
                        liveTranscript = "I didn't catch that. Tap mic to retry or keyboard to type."
                    }
                    is SttOutcome.Failure -> {
                        phase = AssistantOverlayPhase.IDLE
                        liveTranscript = outcome.message
                        showKeyboardInput = true
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG_ASSIST, "STT listening failed", t)
                phase = AssistantOverlayPhase.IDLE
                liveTranscript = "Voice capture failed. Tap keyboard to type."
                showKeyboardInput = true
            } finally {
                if (activeStt === stt) activeStt = null
            }
        }
    }

    // A1: Only attach Activity-scoped launchers / BackHandler when hosted inside a ComponentActivity.
    val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
    val hasBackDispatcher = LocalOnBackPressedDispatcherOwner.current != null

    val micPermissionLauncher = if (hasActivityResultRegistry) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startListening()
            } else {
                phase = AssistantOverlayPhase.IDLE
                liveTranscript = "Microphone permission is needed for voice. You can type instead."
                showKeyboardInput = true
            }
        }
    } else null

    val toolPermLauncher = if (hasActivityResultRegistry) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingPermFixAction
            pendingPermFixAction = null
            liveTranscript = if (granted) {
                "Permission granted. Please repeat your command."
            } else {
                "Permission denied (${action ?: "required"}). You can enable it in Android Settings."
            }
        }
    } else null

    LaunchedEffect(initialScreenContext) {
        screenContext = initialScreenContext
    }

    LaunchedEffect(resetKey) {
        if (resetKey != lastHandledResetKey) {
            cancelInFlightWork()
            lastHandledResetKey = resetKey
            hasStartedCurrentResetKey = false
            pendingTier2Call = null
            taskOutcome = null
            undoStatusMessage = null
            undoSucceeded = false
            streamedReplyText = ""
            isReplyWarmingUp = false
            noteSaved = false
            isSavingNote = false
            typedQuery = ""
            showKeyboardInput = false
            liveTranscript = ""
            screenContext = initialScreenContext
            isScreenContextMode = !initialScreenContext.isNullOrBlank()
        }

        if (!hasStartedCurrentResetKey) {
            hasStartedCurrentResetKey = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            AudioVadRecorder.playEarcon(isWake = true)

            val micOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (micOk) {
                startListening()
            } else if (micPermissionLauncher != null) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                phase = AssistantOverlayPhase.IDLE
                liveTranscript = "Microphone permission is needed. Enable it in Settings or type below."
                showKeyboardInput = true
            }
        }
    }

    // A3/A4: Cancel active jobs, listening, TTS, and any 3s Tier 2 countdown immediately when hidden.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                cancelInFlightWork()
                pendingTier2Call = null
                isReplyWarmingUp = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // A25: Balanced refcounted voice-session activation paired with onDispose cleanup.
    DisposableEffect(Unit) {
        broker.embeddingQueue.setVoiceSessionActive(true)
        onDispose {
            cancelInFlightWork()
            broker.embeddingQueue.setVoiceSessionActive(false)
        }
    }

    if (hasBackDispatcher) {
        BackHandler {
            onDismissOverlay()
        }
    }

    SkyAssistantTheme(preset = settings.themePreset, mode = settings.themeMode) {
        val spec = SkyTheme.spec

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.44f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    onDismissOverlay()
                }
        ) {
            // Perimeter Siri Glow or Top-Center Siri Orb
            SiriWakeOverlay(
                style = settings.siriWakeStyle,
                phase = phase,
                micRms = micRms,
                ttsPulse = ttsPulse,
                modifier = Modifier.fillMaxSize()
            )

            // A5: Do not put a consuming clickable on the full-screen Column so empty space dismisses.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Top Row: Screen Context chip + Close button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NeuSurface(
                        depth = 1,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        contentAlignment = Alignment.Center,
                        onClick = {
                            if (screenContext.isNullOrBlank()) {
                                // A8: Report honestly instead of fabricating a fake screen hierarchy.
                                liveTranscript = "No screen text is available from the current app."
                                phase = AssistantOverlayPhase.IDLE
                                return@NeuSurface
                            }
                            submitQuery(
                                queryText = "Summarize what is on my screen right now",
                                useScreenCtx = true
                            )
                        },
                        modifier = Modifier.testTag("overlay_ask_screen_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Visibility,
                                contentDescription = "Ask about this screen",
                                tint = spec.accent,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Ask about this screen",
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    NeuSurface(
                        depth = 1,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        onClick = onDismissOverlay,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("overlay_close_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss Sky overlay",
                            tint = spec.primaryText
                        )
                    }
                }

                // Bottom Region: Result cards + Live Transcript + Keyboard / Quick Actions
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { /* consume taps inside bottom card stack */ },
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 1. Tier 2 3-Second Cancelable Countdown Card
                    AnimatedVisibility(
                        visible = phase == AssistantOverlayPhase.COUNTDOWN_TIER2 && pendingTier2Call != null,
                        enter = fadeIn() + slideInVertically { it / 2 },
                        exit = fadeOut()
                    ) {
                        val call = pendingTier2Call
                        if (call != null) {
                            NeuSurface(
                                depth = 2,
                                shape = RoundedCornerShape(24.dp),
                                cornerRadiusDp = 24.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("tier2_countdown_card")
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    // A36: Dynamic headline per Tier 2 tool instead of hardcoded "Calling".
                                    val headline = when (call.toolName) {
                                        "send_sms" -> "Texting ${call.arguments["recipient"] ?: "Contact"} in ${tier2CountdownRemaining}s…"
                                        "place_call" -> "Calling ${call.arguments["recipient"] ?: "Contact"} in ${tier2CountdownRemaining}s…"
                                        else -> "Running ${call.toolName.replace('_', ' ')} in ${tier2CountdownRemaining}s…"
                                    }
                                    Text(
                                        text = headline,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = spec.primaryText
                                    )
                                    call.arguments["message"]?.let { body ->
                                        Text(
                                            text = "\"$body\"",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = spec.mutedText
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        NeuSurface(
                                            depth = 1,
                                            shape = CircleShape,
                                            cornerRadiusDp = 24.dp,
                                            onClick = {
                                                tier2CountdownJob?.cancel()
                                                tier2CountdownJob = null
                                                pendingTier2Call = null
                                                phase = AssistantOverlayPhase.IDLE
                                                onDismissOverlay()
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .testTag("tier2_cancel_button"),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "Cancel",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.errorText,
                                                maxLines = 1,
                                                modifier = Modifier.padding(vertical = 12.dp)
                                            )
                                        }

                                        NeuSurface(
                                            depth = 1,
                                            accentFill = true,
                                            shape = CircleShape,
                                            cornerRadiusDp = 24.dp,
                                            onClick = {
                                                executeTier2Now(
                                                    call = call,
                                                    transcript = pendingTier2Transcript.ifBlank { liveTranscript },
                                                    sttMs = pendingTier2SttMs,
                                                    needleMs = pendingTier2NeedleMs
                                                )
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .testTag("tier2_send_now_button"),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "Run Now",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.onAccentText,
                                                maxLines = 1,
                                                modifier = Modifier.padding(vertical = 12.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2. Executed Task Result Card (with Undo + one-tap Permission Fix)
                    AnimatedVisibility(
                        visible = taskOutcome != null,
                        enter = fadeIn() + slideInVertically { it / 2 },
                        exit = fadeOut()
                    ) {
                        val outcome = taskOutcome
                        if (outcome != null) {
                            NeuSurface(
                                depth = 2,
                                shape = RoundedCornerShape(24.dp),
                                cornerRadiusDp = 24.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("overlay_task_result_card")
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = outcome.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = spec.primaryText
                                    )
                                    Text(
                                        text = undoStatusMessage ?: outcome.spokenSummary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = spec.mutedText
                                    )
                                    Text(
                                        text = "Path: ${outcome.executionPathUsed}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.accentText
                                    )

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (outcome.isReversible && outcome.logId > 0L && !undoSucceeded) {
                                            NeuSurface(
                                                depth = 1,
                                                shape = CircleShape,
                                                cornerRadiusDp = 20.dp,
                                                contentAlignment = Alignment.Center,
                                                onClick = {
                                                    scope.launch {
                                                        try {
                                                            val msg = broker.taskExecutor.undoExecutedTask(
                                                                logId = outcome.logId,
                                                                isGhostMode = false
                                                            )
                                                            undoStatusMessage = msg
                                                            undoSucceeded = isUndoSucceeded(msg)
                                                        } catch (ce: CancellationException) {
                                                            throw ce
                                                        } catch (t: Throwable) {
                                                            Log.w(TAG_ASSIST, "Undo failed", t)
                                                            undoStatusMessage = "Undo failed: ${t.message ?: t.javaClass.simpleName}"
                                                        }
                                                    }
                                                },
                                                modifier = Modifier.testTag("overlay_undo_button")
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                                                        contentDescription = "Undo action",
                                                        tint = spec.accentText,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                    Text(
                                                        text = "Undo",
                                                        style = MaterialTheme.typography.labelLarge,
                                                        color = spec.accentText,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }

                                        outcome.missingPermissionFixAction?.let { fixAction ->
                                            NeuSurface(
                                                depth = 1,
                                                accentFill = true,
                                                shape = CircleShape,
                                                cornerRadiusDp = 20.dp,
                                                contentAlignment = Alignment.Center,
                                                onClick = {
                                                    val runtimePerm = when (fixAction) {
                                                        "READ_CONTACTS" -> Manifest.permission.READ_CONTACTS
                                                        "CALL_PHONE" -> Manifest.permission.CALL_PHONE
                                                        "SEND_SMS" -> Manifest.permission.SEND_SMS
                                                        "WRITE_CALENDAR" -> Manifest.permission.WRITE_CALENDAR
                                                        else -> null
                                                    }
                                                    if (runtimePerm != null && toolPermLauncher != null) {
                                                        pendingPermFixAction = fixAction
                                                        toolPermLauncher.launch(runtimePerm)
                                                    } else if (runtimePerm != null) {
                                                        openAppDetailsSettings(context)
                                                    } else {
                                                        // A15: Route ACCESSIBILITY to Accessibility Settings.
                                                        val settingsIntent = when (fixAction) {
                                                            "ACCESSIBILITY" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                                            "WRITE_SETTINGS" -> Intent(
                                                                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                                                Uri.parse("package:${context.packageName}")
                                                            )
                                                            "DND_POLICY" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                                            else -> Intent(
                                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                                Uri.parse("package:${context.packageName}")
                                                            )
                                                        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        try {
                                                            context.startActivity(settingsIntent)
                                                        } catch (t: Throwable) {
                                                            Log.w(TAG_ASSIST, "Could not open settings for $fixAction", t)
                                                        }
                                                    }
                                                }
                                            ) {
                                                Text(
                                                    text = "Grant Permission",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = spec.onAccentText,
                                                    maxLines = 1,
                                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                                )
                                            }
                                        }

                                        outcome.shortcutActionLabel?.let { label ->
                                            NeuSurface(
                                                depth = 1,
                                                shape = CircleShape,
                                                cornerRadiusDp = 20.dp,
                                                contentAlignment = Alignment.Center,
                                                onClick = {
                                                    broker.taskExecutor.launchShortcutAction(outcome.toolName)
                                                }
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                                        contentDescription = label,
                                                        tint = spec.primaryText,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.labelLarge,
                                                        color = spec.primaryText,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 3. Translucent Glass Streaming Reply Card (Copy / Share / Continue in Chat / Save Note)
                    AnimatedVisibility(
                        visible = phase == AssistantOverlayPhase.STREAMING_REPLY,
                        enter = fadeIn() + slideInVertically { it / 2 },
                        exit = fadeOut()
                    ) {
                        NeuSurface(
                            depth = 2,
                            shape = RoundedCornerShape(24.dp),
                            cornerRadiusDp = 24.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("overlay_reply_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (isReplyWarmingUp && streamedReplyText.isEmpty()) {
                                    Text(
                                        text = "Warming up local Reply GGUF model…",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.accentText
                                    )
                                } else {
                                    Text(
                                        text = streamedReplyText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = spec.primaryText
                                    )
                                }

                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    NeuSurface(
                                        depth = 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        contentAlignment = Alignment.Center,
                                        enabled = streamedReplyText.isNotBlank(),
                                        onClick = {
                                            // A32: Guard against blank reply copies.
                                            if (streamedReplyText.isBlank()) return@NeuSurface
                                            try {
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                cm?.setPrimaryClip(ClipData.newPlainText("Sky Reply", streamedReplyText))
                                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                                    Toast.makeText(context, "Copied reply", Toast.LENGTH_SHORT).show()
                                                }
                                            } catch (t: Throwable) {
                                                Log.w(TAG_ASSIST, "Copy reply failed", t)
                                            }
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ContentCopy,
                                                contentDescription = "Copy reply",
                                                tint = spec.primaryText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text("Copy", style = MaterialTheme.typography.labelMedium, color = spec.primaryText, maxLines = 1)
                                        }
                                    }

                                    NeuSurface(
                                        depth = 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        contentAlignment = Alignment.Center,
                                        enabled = streamedReplyText.isNotBlank(),
                                        onClick = {
                                            if (streamedReplyText.isBlank()) return@NeuSurface
                                            try {
                                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/plain"
                                                    putExtra(Intent.EXTRA_TEXT, streamedReplyText)
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                                context.startActivity(
                                                    Intent.createChooser(shareIntent, "Share Sky Reply")
                                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                )
                                            } catch (t: Throwable) {
                                                Log.w(TAG_ASSIST, "Share reply failed", t)
                                            }
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Share,
                                                contentDescription = "Share reply",
                                                tint = spec.primaryText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text("Share", style = MaterialTheme.typography.labelMedium, color = spec.primaryText, maxLines = 1)
                                        }
                                    }

                                    NeuSurface(
                                        depth = 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        contentAlignment = Alignment.Center,
                                        enabled = streamedReplyText.isNotBlank() && !isSavingNote && !noteSaved,
                                        onClick = {
                                            // A23: Blank check, debounce, process-scoped IO save + embedding enqueue.
                                            val body = streamedReplyText.trim()
                                            if (body.isEmpty() || isSavingNote || noteSaved) return@NeuSurface
                                            val title = liveTranscript.trim().ifBlank { "Sky Voice Note" }.safeTake(36)
                                            isSavingNote = true
                                            overlayPersistScope.launch {
                                                var savedId = -1L
                                                try {
                                                    savedId = app.repository.addNote(title = title, body = body)
                                                    if (savedId > 0L) {
                                                        broker.embeddingQueue.enqueue(
                                                            EmbeddingJob(
                                                                sourceType = "NOTE",
                                                                sourceId = savedId,
                                                                sessionId = null,
                                                                text = body,
                                                                isGhostMode = false
                                                            )
                                                        )
                                                    }
                                                } finally {
                                                    withContext(Dispatchers.Main) {
                                                        isSavingNote = false
                                                        if (savedId > 0L) noteSaved = true
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.BookmarkAdd,
                                                contentDescription = "Save as note",
                                                tint = spec.primaryText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = if (noteSaved) "Saved" else if (isSavingNote) "Saving…" else "Save Note",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = spec.primaryText,
                                                maxLines = 1
                                            )
                                        }
                                    }

                                    NeuSurface(
                                        depth = 1,
                                        accentFill = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = {
                                            // A13: MainActivity treats initial_prompt as a safe composer draft (never auto-executes).
                                            val draft = liveTranscript.trim().ifBlank {
                                                streamedReplyText.trim().safeTake(500)
                                            }
                                            try {
                                                val chatIntent = Intent(context, MainActivity::class.java).apply {
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    if (draft.isNotEmpty()) {
                                                        putExtra("initial_prompt", draft)
                                                    }
                                                }
                                                context.startActivity(chatIntent)
                                            } catch (t: Throwable) {
                                                Log.w(TAG_ASSIST, "Continue in chat failed", t)
                                            }
                                            onDismissOverlay()
                                        }
                                    ) {
                                        Text(
                                            text = "Continue",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = spec.onAccentText,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 4. Bottom Live Transcript + Keyboard Input Pill
                    NeuSurface(
                        depth = 2,
                        shape = RoundedCornerShape(28.dp),
                        cornerRadiusDp = 28.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = when (phase) {
                                            AssistantOverlayPhase.LISTENING -> "Listening…"
                                            AssistantOverlayPhase.THINKING -> "Thinking…"
                                            AssistantOverlayPhase.COUNTDOWN_TIER2 -> "Confirming Tier 2 Action…"
                                            AssistantOverlayPhase.EXECUTING_TASK -> "Executed"
                                            AssistantOverlayPhase.STREAMING_REPLY -> "Sky Reply"
                                            else -> "Ready"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.accentText,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = liveTranscript.ifBlank {
                                            "Say \"Set a timer for 5 minutes\", \"Call Mom\", or ask anything…"
                                        },
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = spec.primaryText
                                    )
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    NeuSurface(
                                        depth = if (showKeyboardInput) -1 else 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 24.dp,
                                        onClick = {
                                            val next = !showKeyboardInput
                                            showKeyboardInput = next
                                            if (next) {
                                                // A31: Cancel active voice capture when switching to keyboard input.
                                                listeningJob?.cancel()
                                                listeningJob = null
                                                activeStt?.cancel()
                                                activeStt = null
                                                if (phase == AssistantOverlayPhase.LISTENING) {
                                                    phase = AssistantOverlayPhase.IDLE
                                                }
                                            }
                                        },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("overlay_keyboard_toggle"),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Keyboard,
                                            contentDescription = "Type command instead of speaking",
                                            tint = spec.primaryText
                                        )
                                    }

                                    NeuSurface(
                                        depth = 1,
                                        accentFill = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 24.dp,
                                        onClick = {
                                            showKeyboardInput = false
                                            val micOk = ContextCompat.checkSelfPermission(
                                                context,
                                                Manifest.permission.RECORD_AUDIO
                                            ) == PackageManager.PERMISSION_GRANTED
                                            if (micOk) {
                                                startListening()
                                            } else if (micPermissionLauncher != null) {
                                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            } else {
                                                openAppDetailsSettings(context)
                                            }
                                        },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("overlay_mic_retry_button"),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Mic,
                                            contentDescription = "Speak command",
                                            tint = spec.onAccentText
                                        )
                                    }
                                }
                            }

                            if (showKeyboardInput) {
                                val sendTypedQuery: () -> Unit = {
                                    if (typedQuery.isNotBlank()) {
                                        val q = typedQuery.trim()
                                        typedQuery = ""
                                        submitQuery(queryText = q)
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    NeuSurface(
                                        depth = -1,
                                        shape = RoundedCornerShape(18.dp),
                                        cornerRadiusDp = 18.dp,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        BasicTextField(
                                            value = typedQuery,
                                            onValueChange = { typedQuery = it },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                            keyboardActions = KeyboardActions(onSend = { sendTypedQuery() }),
                                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                                color = spec.primaryText
                                            ),
                                            cursorBrush = SolidColor(spec.accent),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                                .testTag("overlay_text_input"),
                                            decorationBox = { inner ->
                                                if (typedQuery.isEmpty()) {
                                                    Text(
                                                        text = "Type a task or question…",
                                                        style = MaterialTheme.typography.bodyLarge,
                                                        color = spec.mutedText
                                                    )
                                                }
                                                inner()
                                            }
                                        )
                                    }

                                    NeuSurface(
                                        depth = 1,
                                        accentFill = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 24.dp,
                                        onClick = sendTypedQuery,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("overlay_send_button"),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.Send,
                                            contentDescription = "Send command",
                                            tint = spec.onAccentText
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Quick Settings Tile (`SkyQuickSettingsTileService`) launching the translucent Sky Voice overlay.
 */
class SkyQuickSettingsTileService : TileService() {
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, SkyAssistActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    101,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
            Log.w(TAG_ASSIST, "Quick Settings tile launch failed", t)
        }
    }
}

/**
 * Homescreen Widget (`SkyWidgetProvider`) with one-tap launch into Sky Chat or Sky Voice Overlay.
 */
class SkyWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (widgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.sky_widget_layout)

            val chatIntent = Intent(context, MainActivity::class.java)
            val chatPi = PendingIntent.getActivity(
                context,
                201,
                chatIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_prompt_text, chatPi)

            val voiceIntent = Intent(context, SkyAssistActivity::class.java)
            val voicePi = PendingIntent.getActivity(
                context,
                202,
                voiceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_voice_btn, voicePi)

            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }
}
