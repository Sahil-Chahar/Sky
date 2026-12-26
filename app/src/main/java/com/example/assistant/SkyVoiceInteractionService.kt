package com.example.assistant

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.text.InputType
import android.util.Log
import android.view.View
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.SkyApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * System-wide Digital Assistant Service (`BIND_VOICE_INTERACTION`).
 * Warm-loads `needle3.cact` + `whistle.cact` in `onReady()` so power-button long-press
 * launches with target < 300 ms to overlay visible when the service is warm.
 */
class SkyVoiceInteractionService : VoiceInteractionService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onReady() {
        super.onReady()
        serviceScope.launch {
            try {
                SkyApplication.from(this@SkyVoiceInteractionService)
                    .inferenceBroker
                    .warmUpNeedleAndWhistle()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Assistant warm-up failed", t)
            }
        }
    }

    override fun onShutdown() {
        // A27: Cancel background warm-up work when assistant service shuts down.
        serviceScope.cancel()
        super.onShutdown()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SkyVoiceInteractionSvc"
    }
}

class SkyVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return SkyVoiceInteractionSession(this)
    }
}

/**
 * `VoiceInteractionSession` hosting a translucent Jetpack Compose overlay directly over the
 * current foreground application or lockscreen.
 *
 * Manually wires `ViewTreeLifecycleOwner`, `ViewTreeViewModelStoreOwner`, and
 * `ViewTreeSavedStateRegistryOwner` on the session window's decor view so Compose works
 * outside `ComponentActivity` (SkyAssistantOverlayHost also guards missing Activity owners, A1).
 *
 * Captures `AssistStructure` in `onHandleAssist` for "Ask about this screen" (which is
 * routed strictly to the Reply GGUF path with all tools disabled), skipping password and
 * sensitive autofill fields (A7).
 */
class SkyVoiceInteractionSession(context: Context) :
    VoiceInteractionSession(context),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateController = SavedStateRegistryController.create(this)
    private val screenContextState = MutableStateFlow<String?>(null)
    private val sessionGeneration = MutableStateFlow(0)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    private fun moveToState(target: Lifecycle.State) {
        // A29: Prevent redundant or invalid lifecycle event churn on repeated onShow/onHide calls.
        val current = lifecycleRegistry.currentState
        if (current == target || current == Lifecycle.State.DESTROYED) return
        if (target == Lifecycle.State.CREATED && current == Lifecycle.State.INITIALIZED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        } else if (target == Lifecycle.State.RESUMED) {
            if (current == Lifecycle.State.INITIALIZED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            }
            if (lifecycleRegistry.currentState == Lifecycle.State.CREATED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            }
            if (lifecycleRegistry.currentState == Lifecycle.State.STARTED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
        } else if (target == Lifecycle.State.CREATED) {
            if (current == Lifecycle.State.RESUMED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            }
            if (lifecycleRegistry.currentState == Lifecycle.State.STARTED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
        } else if (target == Lifecycle.State.DESTROYED) {
            if (current == Lifecycle.State.RESUMED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            }
            if (lifecycleRegistry.currentState == Lifecycle.State.STARTED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
            if (lifecycleRegistry.currentState != Lifecycle.State.INITIALIZED) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        moveToState(Lifecycle.State.CREATED)
    }

    override fun onCreateContentView(): View {
        val decorView = window?.window?.decorView
        if (decorView != null) {
            decorView.setViewTreeLifecycleOwner(this)
            decorView.setViewTreeViewModelStoreOwner(this)
            decorView.setViewTreeSavedStateRegistryOwner(this)
        }

        return ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@SkyVoiceInteractionSession)
            setViewTreeViewModelStoreOwner(this@SkyVoiceInteractionSession)
            setViewTreeSavedStateRegistryOwner(this@SkyVoiceInteractionSession)
            setContent {
                val screenCtx by screenContextState.collectAsState()
                val resetKey by sessionGeneration.collectAsState()
                // A3: Reactive StateFlows ensure fresh assist context and clean state on every show.
                SkyAssistantOverlayHost(
                    initialScreenContext = screenCtx,
                    resetKey = resetKey,
                    onDismissOverlay = { hide() }
                )
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        sessionGeneration.value = sessionGeneration.value + 1
        moveToState(Lifecycle.State.RESUMED)
    }

    override fun onHide() {
        moveToState(Lifecycle.State.CREATED)
        screenContextState.value = null
        sessionGeneration.value = sessionGeneration.value + 1
        super.onHide()
    }

    override fun onDestroy() {
        moveToState(Lifecycle.State.DESTROYED)
        screenContextState.value = null
        store.clear()
        super.onDestroy()
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    override fun onHandleAssist(state: AssistState) {
        // A20: Do not call super.onHandleAssist(state), which re-invokes the deprecated overload
        // for index 0 and duplicates extraction. Extract only the primary assist window (index 0).
        if (state.index != 0) return
        val structure = state.assistStructure
        screenContextState.value = structure?.let { extractVisibleTextFromAssistStructure(it) }
    }

    @Deprecated("Deprecated in Java")
    override fun onHandleAssist(
        data: Bundle?,
        structure: AssistStructure?,
        content: AssistContent?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        super.onHandleAssist(data, structure, content)
        screenContextState.value = structure?.let { extractVisibleTextFromAssistStructure(it) }
    }

    companion object {
        const val MAX_SCREEN_CONTEXT_CHARS = 1200
        private const val MAX_TRAVERSE_DEPTH = 32

        private val SENSITIVE_AUTOFILL_HINTS = listOf(
            "password", "passcode", "pin", "cvv", "cvc",
            "creditcard", "cardnumber", "cc-", "ssn", "bank"
        )

        fun extractVisibleTextFromAssistStructure(
            structure: AssistStructure,
            maxChars: Int = MAX_SCREEN_CONTEXT_CHARS
        ): String {
            val sb = StringBuilder()
            val windowCount = structure.windowNodeCount
            for (i in 0 until windowCount) {
                if (sb.length >= maxChars) break
                val winNode = structure.getWindowNodeAt(i)
                val title = winNode.title?.toString()?.trim()
                if (!title.isNullOrBlank()) {
                    appendBounded(sb, "Window: $title\n", maxChars)
                }
                if (sb.length < maxChars) {
                    traverseViewNode(winNode.rootViewNode, sb, maxChars, depth = 0)
                }
            }
            return sb.toString().trim()
        }

        private fun appendBounded(sb: StringBuilder, piece: String, maxChars: Int) {
            val remaining = maxChars - sb.length
            if (remaining <= 0 || piece.isEmpty()) return
            if (piece.length <= remaining) {
                sb.append(piece)
            } else {
                sb.append(piece, 0, remaining)
            }
        }

        private fun isPasswordOrSensitiveNode(node: AssistStructure.ViewNode): Boolean {
            val inputType = node.inputType
            val inputClass = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            if (inputClass == InputType.TYPE_CLASS_TEXT && (
                    variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    )
            ) {
                return true
            }
            if (inputClass == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            ) {
                return true
            }
            val hints = node.autofillHints
            if (hints != null) {
                for (hint in hints) {
                    val lower = hint.lowercase(Locale.ROOT)
                    if (SENSITIVE_AUTOFILL_HINTS.any { lower.contains(it) }) {
                        return true
                    }
                }
            }
            return false
        }

        private fun traverseViewNode(
            node: AssistStructure.ViewNode?,
            sb: StringBuilder,
            maxChars: Int,
            depth: Int
        ) {
            // A21: Cap recursion depth and enforce maxChars strictly before every append.
            if (node == null || depth > MAX_TRAVERSE_DEPTH || sb.length >= maxChars) return
            // A7: Skip hidden/invisible views and password/sensitive autofill inputs.
            if (node.visibility != View.VISIBLE || node.alpha <= 0.01f) return
            if (isPasswordOrSensitiveNode(node)) return

            val text = node.text?.toString()?.trim()
            val desc = node.contentDescription?.toString()?.trim()
            // A37: Keep valid single-character text/labels (digits, icons, choices).
            if (!text.isNullOrEmpty()) {
                appendBounded(sb, text, maxChars)
                appendBounded(sb, " ", maxChars)
            } else if (!desc.isNullOrEmpty()) {
                appendBounded(sb, desc, maxChars)
                appendBounded(sb, " ", maxChars)
            }
            for (i in 0 until node.childCount) {
                if (sb.length >= maxChars) break
                traverseViewNode(node.getChildAt(i), sb, maxChars, depth + 1)
            }
        }
    }
}

/**
 * Required by Android's VoiceInteractionService validation on several OEM builds.
 * Sky performs speech capture directly through `SkySpeechToText`, so this stub fails fast
 * instead of hanging external callers (A22).
 */
class SkyRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, listener: Callback?) {
        try {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to report RecognitionService error", t)
        }
    }

    override fun onCancel(listener: Callback?) {
    }

    override fun onStopListening(listener: Callback?) {
        try {
            listener?.endOfSpeech()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to signal endOfSpeech", t)
        }
    }

    companion object {
        private const val TAG = "SkyRecognitionSvc"
    }
}
