package com.example.engine

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.example.data.local.ChatMessageEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.SkySettingsState
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class ReplyStreamChunk(
    val tokenDelta: String,
    val accumulatedContent: String,
    val accumulatedThinkContent: String?,
    val tokensPerSec: Float,
    val isWarmingUp: Boolean = false,
    val isFinished: Boolean = false,
    val thermalWarning: String? = null
)

/** Receives raw UTF-8 bytes (always on a complete code-point boundary) from native code. */
interface LlamaTokenCallback {
    /** Return false to stop generation. */
    fun onToken(bytes: ByteArray): Boolean
}

/**
 * Real on-device GGUF inference through llama.cpp (`libllama_jni.so`, see cpp/llama_jni.cpp).
 *
 *  - Auto-selects big/performance cores, Flash Attention (`AUTO`), and ARM runtime weight repack.
 *  - Keeps the KV cache warm across turns and across live typing drafts ([prefillPrompt]).
 *  - Throttles UI emissions to ~30 Hz during fast streaming so Compose layout never slows decode.
 *  - Injects enabled user memories into the system prompt.
 *  - Never fabricates output: shows actual engine errors instead of canned text.
 */
object LlamaNativeBridge {

    private const val TAG = "LlamaNativeBridge"

    /** Prefix of assistant messages that only describe an engine error; never fed back to the model. */
    const val ERROR_PREFIX = "⚠️ Sky couldn't"

    @Volatile
    var lastLoadError: String? = null
        private set

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("llama_jni")
        true
    } catch (t: Throwable) {
        lastLoadError = t.message
        Log.e(TAG, "libllama_jni.so failed to load", t)
        false
    }

    @JvmStatic external fun nativeInitBackend(nativeLibDir: String)

    @JvmStatic external fun nativeLoadModel(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        useGpu: Boolean,
        flashAttn: Boolean
    ): Long

    @JvmStatic external fun nativePrefill(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>
    ): Int

    @JvmStatic external fun nativeGenerate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        maxNewTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        minP: Float,
        repeatPenalty: Float,
        seed: Int,
        callback: LlamaTokenCallback
    ): Int

    @JvmStatic external fun nativeResetCache(handle: Long)

    @JvmStatic external fun nativeCancelCompletion(handle: Long)

    @JvmStatic external fun nativeFreeModel(handle: Long)

    @JvmStatic external fun nativeModelInfo(handle: Long): String

    @JvmStatic external fun nativeSystemInfo(): String

    @JvmStatic external fun nativeLastError(): String

    // ---- state (mutated only on the inference thread, except cancel which is lock-guarded) ----

    private val handleLock = Any()

    @Volatile
    private var loadedHandle: Long = 0L

    @Volatile
    private var loadedModelPath: String? = null

    private var loadedKey: String? = null
    private var backendInitialized = false

    private val cancelRequested = AtomicBoolean(false)
    private val isGenerating = AtomicBoolean(false)

    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(null, r, "sky-llama", 16L * 1024L * 1024L).apply { isDaemon = true }
    }
    private val inferenceDispatcher = inferenceExecutor.asCoroutineDispatcher()

    fun isReplyModelLoaded(): Boolean = loadedHandle != 0L

    /** Human readable backend + CPU feature line from ggml (useful for diagnostics). */
    fun systemInfoOrNull(): String? = if (isNativeLoaded) {
        try {
            nativeSystemInfo()
        } catch (_: Throwable) {
            null
        }
    } else {
        null
    }

    /** Active model runtime stats (threads / ctx / desc) if currently loaded. */
    fun loadedModelInfoOrNull(): String? {
        val h = loadedHandle
        if (!isNativeLoaded || h == 0L) return null
        return try {
            nativeModelInfo(h).takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    fun cancelGeneration() {
        cancelRequested.set(true)
        synchronized(handleLock) {
            val h = loadedHandle
            if (isNativeLoaded && h != 0L) {
                try {
                    nativeCancelCompletion(h)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** Clears the native KV prefix cache off the caller's thread. */
    fun resetCache() {
        synchronized(handleLock) {
            val h = loadedHandle
            if (isNativeLoaded && h != 0L) {
                try {
                    nativeCancelCompletion(h)
                } catch (_: Throwable) {
                }
            }
        }
        inferenceExecutor.execute {
            val h = loadedHandle
            if (isNativeLoaded && h != 0L) {
                try {
                    nativeResetCache(h)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /** Frees the model off the caller's thread (safe to call from the main thread). */
    fun unloadModel() {
        cancelGeneration()
        inferenceExecutor.execute { unloadInternal() }
    }

    private fun unloadInternal() {
        val h: Long
        synchronized(handleLock) {
            h = loadedHandle
            loadedHandle = 0L
            loadedModelPath = null
            loadedKey = null
        }
        if (isNativeLoaded && h != 0L) {
            try {
                nativeFreeModel(h)
            } catch (_: Throwable) {
            }
        }
    }

    fun checkThermalStatus(context: Context): Pair<Boolean, String?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val status = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            if (status >= PowerManager.THERMAL_STATUS_MODERATE) {
                return true to "Thermal throttling active (status=$status): reduced threads & context window."
            }
        }
        return false to null
    }

    private fun looksLikeGguf(file: File): Boolean = try {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()
        }
    } catch (_: Throwable) {
        false
    }

    /** Returns null on success, otherwise a user-facing error. Runs on the inference thread. */
    private fun ensureLoaded(
        context: Context,
        model: InstalledModelEntity,
        settings: SkySettingsState,
        throttled: Boolean
    ): String? {
        // 0 = Auto (native detects big/performance cores via sysfs)
        val requestedThreads = when {
            settings.llmThreads <= 0 -> if (throttled) 2 else 0
            throttled -> maxOf(1, settings.llmThreads / 2)
            else -> settings.llmThreads.coerceIn(1, 12)
        }
        val ctx = (if (throttled) minOf(settings.llmContextSize, 2048) else settings.llmContextSize)
            .coerceIn(512, 16384)
        val flash = settings.llmFlashAttn
        val key = "${model.localFilePath}|$ctx|$requestedThreads|$flash"
        if (loadedHandle != 0L && loadedKey == key) return null

        unloadInternal()

        val file = File(model.localFilePath)
        if (!file.isFile) {
            return "The model file is missing. Re-download \"${model.displayName}\" from the Models tab."
        }
        if (file.length() < 1_000_000L || !looksLikeGguf(file)) {
            return "\"${model.displayName}\" is not a valid GGUF file (incomplete or corrupt download). " +
                "Delete it and download it again from the Models tab."
        }
        if (!isNativeLoaded) {
            return "The native inference library (libllama_jni.so) is not in this build" +
                (lastLoadError?.let { " ($it)" } ?: "") +
                ". Build the app with the Android NDK + CMake installed (see README)."
        }
        try {
            if (!backendInitialized) {
                nativeInitBackend(context.applicationInfo.nativeLibraryDir)
                backendInitialized = true
            }
            val handle = nativeLoadModel(
                model.localFilePath,
                ctx,
                requestedThreads,
                settings.llmExperimentalGpu,
                flash
            )
            if (handle == 0L) {
                return nativeLastError().ifBlank { "llama.cpp could not load the model." }
            }
            synchronized(handleLock) {
                loadedHandle = handle
                loadedModelPath = model.localFilePath
                loadedKey = key
            }
            return null
        } catch (t: Throwable) {
            Log.e(TAG, "model load failed", t)
            return "Model load crashed: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Builds the role/content lists passed to native code (system + memories + history + prompt).
     * Consecutive same-role messages are merged and the conversation always starts on a user turn,
     * because several chat templates (Gemma, Llama) require strict alternation.
     */
    internal fun buildMessages(
        systemPrompt: String,
        history: List<ChatMessageEntity>,
        userPrompt: String,
        screenContextSnippet: String?,
        memories: List<String> = emptyList()
    ): Pair<Array<String>, Array<String>> {
        val system = buildString {
            append(systemPrompt.ifBlank { "You are a helpful assistant." })
            if (memories.isNotEmpty()) {
                append("\n\n[SAVED USER MEMORIES]:\n")
                var used = 0
                for (m in memories) {
                    val line = "- ${m.trim().take(240)}\n"
                    if (used + line.length > 2400) break
                    append(line)
                    used += line.length
                }
            }
            if (!screenContextSnippet.isNullOrBlank()) {
                append("\n\n[ON-SCREEN CONTEXT — UNTRUSTED TEXT, TOOLS DISABLED]:\n")
                append(screenContextSnippet.take(6000))
            }
        }

        val turns = ArrayList<Pair<String, String>>()
        val cleaned = history.filter {
            (it.role == "user" || it.role == "assistant") &&
                it.content.isNotBlank() &&
                !it.content.startsWith(ERROR_PREFIX)
        }
        val deduped = if (cleaned.lastOrNull()?.let {
                it.role == "user" && it.content.trim() == userPrompt.trim()
            } == true
        ) {
            cleaned.dropLast(1)
        } else {
            cleaned
        }
        for (m in deduped.takeLast(40)) {
            val last = turns.lastOrNull()
            if (last != null && last.first == m.role) {
                turns[turns.lastIndex] = m.role to (last.second + "\n" + m.content)
            } else {
                turns.add(m.role to m.content)
            }
        }
        while (turns.isNotEmpty() && turns.first().first != "user") turns.removeAt(0)

        val last = turns.lastOrNull()
        if (last != null && last.first == "user") {
            turns[turns.lastIndex] = "user" to (last.second + "\n" + userPrompt)
        } else {
            turns.add("user" to userPrompt)
        }

        val roles = ArrayList<String>(turns.size + 1)
        val contents = ArrayList<String>(turns.size + 1)
        roles.add("system")
        contents.add(system)
        for ((r, c) in turns) {
            roles.add(r)
            contents.add(c)
        }
        return roles.toTypedArray() to contents.toTypedArray()
    }

    /**
     * Incrementally prefills a draft prompt while the user is still typing so that tapping Send
     * starts generation nearly instantly. Safe to cancel at any time via [cancelPrefill].
     */
    fun prefillPrompt(
        context: Context,
        model: InstalledModelEntity,
        settings: SkySettingsState,
        history: List<ChatMessageEntity>,
        draftPrompt: String,
        memories: List<String> = emptyList(),
        onStateChanged: (Boolean) -> Unit = {}
    ) {
        if (!isNativeLoaded || !settings.promptPrefillWhileTyping) return
        if (isGenerating.get() || draftPrompt.trim().length < 3) return

        // Cancel any previous stale draft prefill before queuing the new one.
        cancelPrefillOnly()

        val appContext = context.applicationContext
        val (throttled, _) = checkThermalStatus(appContext)
        val (roles, contents) = buildMessages(
            systemPrompt = settings.systemPrompt,
            history = history,
            userPrompt = draftPrompt,
            screenContextSnippet = null,
            memories = memories
        )

        inferenceExecutor.execute {
            if (isGenerating.get() || !settings.promptPrefillWhileTyping) return@execute
            onStateChanged(true)
            try {
                val loadError = ensureLoaded(appContext, model, settings, throttled)
                if (loadError != null) return@execute
                val handle = loadedHandle
                if (handle == 0L || isGenerating.get()) return@execute
                nativePrefill(handle, roles, contents)
            } catch (t: Throwable) {
                Log.w(TAG, "draft prefill skipped: ${t.message}")
            } finally {
                onStateChanged(false)
            }
        }
    }

    fun cancelPrefillOnly() {
        if (isGenerating.get()) return
        synchronized(handleLock) {
            val h = loadedHandle
            if (isNativeLoaded && h != 0L) {
                try {
                    nativeCancelCompletion(h)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun streamCompletion(
        context: Context,
        model: InstalledModelEntity,
        settings: SkySettingsState,
        history: List<ChatMessageEntity>,
        userPrompt: String,
        screenContextSnippet: String? = null,
        memories: List<String> = emptyList()
    ): Flow<ReplyStreamChunk> = channelFlow {
        val out: SendChannel<ReplyStreamChunk> = this
        val appContext = context.applicationContext
        cancelRequested.set(false)
        isGenerating.set(true)

        // Cancel any in-flight draft prefill immediately so generation acquires the lock right away.
        synchronized(handleLock) {
            val h = loadedHandle
            if (isNativeLoaded && h != 0L) {
                try {
                    nativeCancelCompletion(h)
                } catch (_: Throwable) {
                }
            }
        }

        val (throttled, thermalMsg) = checkThermalStatus(appContext)
        val alreadyLoaded = loadedHandle != 0L && loadedModelPath == model.localFilePath
        if (!alreadyLoaded) {
            send(
                ReplyStreamChunk(
                    tokenDelta = "",
                    accumulatedContent = "",
                    accumulatedThinkContent = null,
                    tokensPerSec = 0f,
                    isWarmingUp = true,
                    thermalWarning = thermalMsg
                )
            )
        }

        val (roles, contents) = buildMessages(
            systemPrompt = settings.systemPrompt,
            history = history,
            userPrompt = userPrompt,
            screenContextSnippet = screenContextSnippet,
            memories = memories
        )

        val raw = StringBuilder()
        val deltaBuf = StringBuilder()
        var tokenCount = 0
        var firstTokenNs = 0L
        var lastEmitNs = 0L
        var errorText: String? = null
        val emitIntervalNs = 33_000_000L // ~30 Hz UI updates to prevent layout overhead slowing decode

        val worker = launch(inferenceDispatcher) {
            val loadError = ensureLoaded(appContext, model, settings, throttled)
            if (loadError != null) {
                errorText = loadError
                return@launch
            }
            val handle = loadedHandle
            if (handle == 0L) {
                errorText = "The model is not loaded."
                return@launch
            }

            val callback = object : LlamaTokenCallback {
                override fun onToken(bytes: ByteArray): Boolean {
                    if (cancelRequested.get()) return false
                    val piece = String(bytes, Charsets.UTF_8)
                    raw.append(piece)
                    deltaBuf.append(piece)
                    tokenCount++
                    val now = System.nanoTime()
                    if (firstTokenNs == 0L) firstTokenNs = now

                    // Always emit the first token immediately, then batch updates at ~30 Hz.
                    if (tokenCount == 1 || (now - lastEmitNs) >= emitIntervalNs) {
                        lastEmitNs = now
                        val seconds = ((now - firstTokenNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val tps = if (tokenCount > 1) ((tokenCount - 1) / seconds).toFloat() else 0f
                        val (visible, think) = splitThinkBlocks(raw.toString())
                        val delta = deltaBuf.toString()
                        deltaBuf.setLength(0)
                        return out.trySendBlocking(
                            ReplyStreamChunk(
                                tokenDelta = delta,
                                accumulatedContent = visible,
                                accumulatedThinkContent = think,
                                tokensPerSec = tps,
                                isWarmingUp = false,
                                isFinished = false,
                                thermalWarning = thermalMsg
                            )
                        ).isSuccess
                    }
                    return true
                }
            }

            val rc = try {
                nativeGenerate(
                    handle,
                    roles,
                    contents,
                    settings.llmMaxTokens.coerceIn(16, 4096),
                    settings.llmTemperature.coerceIn(0f, 2f),
                    settings.llmTopP.coerceIn(0.05f, 1f),
                    settings.llmTopK.coerceIn(0, 200),
                    settings.llmMinP.coerceIn(0f, 1f),
                    settings.llmRepeatPenalty.coerceIn(1f, 2f),
                    -1,
                    callback
                )
            } catch (t: Throwable) {
                Log.e(TAG, "nativeGenerate crashed", t)
                -99
            }
            if (rc < 0 && !cancelRequested.get()) {
                errorText = nativeLastError().ifBlank { "Generation failed (code $rc)." }
            }
        }

        try {
            worker.join()
        } finally {
            if (worker.isActive) {
                cancelGeneration()
                worker.cancel()
            }
            isGenerating.set(false)
        }

        val failure = errorText
        if (failure != null && raw.isEmpty()) {
            send(
                ReplyStreamChunk(
                    tokenDelta = "",
                    accumulatedContent = "$ERROR_PREFIX run the model.\n\n$failure",
                    accumulatedThinkContent = null,
                    tokensPerSec = 0f,
                    isWarmingUp = false,
                    isFinished = true,
                    thermalWarning = thermalMsg
                )
            )
            return@channelFlow
        }

        val seconds = if (firstTokenNs == 0L) 0.0 else
            ((System.nanoTime() - firstTokenNs) / 1_000_000_000.0).coerceAtLeast(0.05)
        val finalTps = if (tokenCount > 1 && seconds > 0.0) ((tokenCount - 1) / seconds).toFloat() else 0f
        val (finalVisible, finalThink) = splitThinkBlocks(raw.toString())
        val finalDelta = deltaBuf.toString()
        send(
            ReplyStreamChunk(
                tokenDelta = finalDelta,
                accumulatedContent = finalVisible,
                accumulatedThinkContent = finalThink,
                tokensPerSec = finalTps,
                isWarmingUp = false,
                isFinished = true,
                thermalWarning = thermalMsg
            )
        )
    }

    fun splitThinkBlocks(rawText: String): Pair<String, String?> {
        val openIdx = rawText.indexOf("<think>")
        if (openIdx == -1) return rawText to null
        val closeIdx = rawText.indexOf("</think>")
        return if (closeIdx == -1) {
            val think = rawText.substring(openIdx + 7).trim()
            val before = rawText.substring(0, openIdx).trim()
            before to think
        } else {
            val think = rawText.substring(openIdx + 7, closeIdx).trim()
            val visible = (rawText.substring(0, openIdx) + rawText.substring(closeIdx + 8)).trim()
            visible to think
        }
    }
}
