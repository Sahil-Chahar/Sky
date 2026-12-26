package com.example.engine

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.example.data.local.ChatMessageEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.SkySettingsState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

    // ---- state ----
    private val handleLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var loadedHandle: Long = 0L

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var loadedKey: String? = null

    @Volatile
    private var backendDirInitialized = false

    private val cancelRequested = AtomicBoolean(false)
    private val isGenerating = AtomicBoolean(false)
    private val prefillEpoch = AtomicLong(0L)
    private val streamEpoch = AtomicLong(0L)

    @Volatile
    private var activeStreamCancel: AtomicBoolean? = null

    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(null, r, "sky-llama", 16L * 1024L * 1024L).apply { isDaemon = true }
    }
    private val inferenceDispatcher = inferenceExecutor.asCoroutineDispatcher()

    fun isReplyModelLoaded(): Boolean = synchronized(handleLock) { loadedHandle != 0L }

    /** Human readable backend + CPU feature line from ggml (safe to call before model load, N6+E3). */
    fun systemInfoOrNull(): String? = if (isNativeLoaded) {
        try {
            nativeSystemInfo().takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    } else {
        null
    }

    /** Active model runtime stats (threads / ctx / desc) if currently loaded (lock-guarded, N1+E1). */
    fun loadedModelInfoOrNull(): String? {
        if (!isNativeLoaded) return null
        val h = synchronized(handleLock) { loadedHandle }
        if (h == 0L) return null
        return try {
            nativeModelInfo(h).takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    fun cancelGeneration() {
        cancelRequested.set(true)
        activeStreamCancel?.set(true)
        prefillEpoch.incrementAndGet()
        val h = synchronized(handleLock) { loadedHandle }
        if (isNativeLoaded && h != 0L) {
            try {
                nativeCancelCompletion(h)
            } catch (_: Throwable) {
            }
        }
    }

    /** Clears the native KV prefix cache off the caller's thread (E12: marks cancelRequested). */
    fun resetCache() {
        cancelGeneration()
        inferenceExecutor.execute {
            val h = synchronized(handleLock) { loadedHandle }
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

    /** Suspends until any active generation stops and the model is completely unloaded (V2, V12). */
    suspend fun awaitUnloadModel() {
        cancelGeneration()
        withContext(inferenceDispatcher) {
            unloadInternal()
        }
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

    /** PERF-S3: Report thermal warmth without cutting threads or reloading the model. */
    fun checkThermalStatus(context: Context): Pair<Boolean, String?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val status = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            if (status >= PowerManager.THERMAL_STATUS_MODERATE) {
                return true to "Phone is warm; replies may slow down."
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

    private fun buildCacheKey(model: InstalledModelEntity, settings: SkySettingsState): String {
        val requestedThreads = settings.llmThreads.coerceIn(0, 12)
        val ctx = settings.llmContextSize.coerceIn(512, 16384)
        return "${model.localFilePath}|$ctx|$requestedThreads|${settings.llmFlashAttn}|${settings.llmExperimentalGpu}"
    }

    /** Returns null on success, otherwise a user-facing error. Runs on the inference thread. */
    private fun ensureLoaded(
        context: Context,
        model: InstalledModelEntity,
        settings: SkySettingsState
    ): String? {
        // PERF-S3: Keep user-configured threads/context even when warm so the model never reloads.
        val requestedThreads = settings.llmThreads.coerceIn(0, 12) // 0 = auto
        val ctx = settings.llmContextSize.coerceIn(512, 16384)
        val flash = settings.llmFlashAttn
        val key = buildCacheKey(model, settings)
        synchronized(handleLock) {
            if (loadedHandle != 0L && loadedKey == key) return null
        }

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
            // N6+E3: Always pass nativeLibraryDir once even if systemInfoOrNull() ran earlier.
            if (!backendDirInitialized) {
                nativeInitBackend(context.applicationInfo.nativeLibraryDir)
                backendDirInitialized = true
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
     * PERF-S4: Drops history in 20-message blocks so KV prefix survives ~10 turns.
     * PERF-B1: Keeps tool summaries as assistant messages and drops failed user+error pairs so old
     *          commands do not fuse into the next user prompt.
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
        val usable = history.map { if (it.role == "tool") it.copy(role = "assistant") else it }
        val cleaned = usable.filterIndexed { i, m ->
            val failed = m.role == "user" &&
                usable.getOrNull(i + 1)?.content?.startsWith(ERROR_PREFIX) == true
            !failed && (m.role == "user" || m.role == "assistant") &&
                m.content.isNotBlank() && !m.content.startsWith(ERROR_PREFIX)
        }
        val deduped = if (cleaned.lastOrNull()?.let {
                it.role == "user" && it.content.trim() == userPrompt.trim()
            } == true
        ) {
            cleaned.dropLast(1)
        } else {
            cleaned
        }
        // PERF-S4: Move the window in blocks so the cached prefix survives about 10 turns.
        val drop = ((deduped.size - 40 + 19).coerceAtLeast(0) / 20) * 20
        for (m in deduped.drop(drop)) {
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
     * Incrementally prefills a draft prompt while the user is still typing.
     * PERF-S6: Never loads a model solely from typing.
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
        if (!isReplyModelLoaded()) return

        val myEpoch = prefillEpoch.incrementAndGet()
        cancelPrefillOnly()

        val (roles, contents) = buildMessages(
            systemPrompt = settings.systemPrompt,
            history = history,
            userPrompt = draftPrompt,
            screenContextSnippet = null,
            memories = memories
        )

        val notify: (Boolean) -> Unit = { busy ->
            mainHandler.post { onStateChanged(busy) }
        }

        inferenceExecutor.execute {
            if (loadedHandle == 0L) return@execute // PERF-S6: never load a model from typing
            if (myEpoch != prefillEpoch.get() || isGenerating.get() || !settings.promptPrefillWhileTyping) {
                return@execute
            }
            val handle = synchronized(handleLock) { loadedHandle }
            if (handle == 0L) return@execute
            notify(true)
            try {
                val rc = nativePrefill(handle, roles, contents)
                if (rc < 0) {
                    Log.w(TAG, "draft prefill failed rc=$rc: ${nativeLastError()}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "draft prefill skipped: ${t.message}")
            } finally {
                notify(false)
            }
        }
    }

    fun cancelPrefillOnly() {
        prefillEpoch.incrementAndGet()
        if (isGenerating.get()) return
        val h = synchronized(handleLock) { loadedHandle }
        if (isNativeLoaded && h != 0L) {
            try {
                nativeCancelCompletion(h)
            } catch (_: Throwable) {
            }
        }
    }

    private fun safeFloat(v: Float, min: Float, max: Float, default: Float): Float =
        if (v.isFinite()) v.coerceIn(min, max) else default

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
        val myStreamId = streamEpoch.incrementAndGet()
        val myCancel = AtomicBoolean(false)
        activeStreamCancel?.set(true)
        cancelRequested.set(false)
        activeStreamCancel = myCancel
        isGenerating.set(true)

        // Cancel any in-flight draft prefill immediately so generation acquires the lock right away.
        prefillEpoch.incrementAndGet()
        val prefillHandle = synchronized(handleLock) { loadedHandle }
        if (isNativeLoaded && prefillHandle != 0L) {
            try {
                nativeCancelCompletion(prefillHandle)
            } catch (_: Throwable) {
            }
        }

        val (_, thermalMsg) = checkThermalStatus(appContext)
        val expectedKey = buildCacheKey(model, settings)
        val alreadyLoaded = synchronized(handleLock) {
            loadedHandle != 0L && loadedKey == expectedKey
        }

        val raw = StringBuilder()
        var lastVisibleLen = 0
        var tokenCount = 0
        var firstTokenNs = 0L
        var lastEmitNs = 0L
        var errorText: String? = null
        // PERF-S8: Emit ~8 updates per second so Compose never stalls decode.
        val emitIntervalNs = 125_000_000L

        val worker = try {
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

            launch(inferenceDispatcher) {
                // E11: Honor cancellation before expensive model load / generate.
                if (myCancel.get() || cancelRequested.get() || myStreamId != streamEpoch.get()) {
                    return@launch
                }
                val loadError = ensureLoaded(appContext, model, settings)
                if (loadError != null) {
                    errorText = loadError
                    return@launch
                }
                if (myCancel.get() || cancelRequested.get() || myStreamId != streamEpoch.get()) {
                    return@launch
                }
                val handle = synchronized(handleLock) { loadedHandle }
                if (handle == 0L) {
                    errorText = "The model is not loaded."
                    return@launch
                }

                val callback = object : LlamaTokenCallback {
                    override fun onToken(bytes: ByteArray): Boolean {
                        if (myCancel.get() || cancelRequested.get()) return false
                        val piece = String(bytes, Charsets.UTF_8)
                        raw.append(piece)
                        tokenCount++
                        val now = System.nanoTime()
                        if (firstTokenNs == 0L) firstTokenNs = now

                        if (tokenCount == 1 || (now - lastEmitNs) >= emitIntervalNs) {
                            lastEmitNs = now
                            val seconds = ((now - firstTokenNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                            val tps = if (tokenCount > 1) ((tokenCount - 1) / seconds).toFloat() else 0f
                            val (visible, think) = splitThinkBlocks(raw.toString())
                            // E13 + VA1: Only emit new VISIBLE text in tokenDelta (never partial <think> tags).
                            val safeVisibleEnd = trimPartialOpenThinkPrefix(visible)
                            val safeDelta = if (safeVisibleEnd > lastVisibleLen) {
                                visible.substring(lastVisibleLen, safeVisibleEnd).also {
                                    lastVisibleLen = safeVisibleEnd
                                }
                            } else {
                                ""
                            }
                            return out.trySendBlocking(
                                ReplyStreamChunk(
                                    tokenDelta = safeDelta,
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
                        safeFloat(settings.llmTemperature, 0f, 2f, 0.7f),
                        safeFloat(settings.llmTopP, 0.05f, 1f, 0.9f),
                        settings.llmTopK.coerceIn(0, 200),
                        safeFloat(settings.llmMinP, 0f, 1f, 0.05f),
                        safeFloat(settings.llmRepeatPenalty, 1f, 2f, 1.1f),
                        -1,
                        callback
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "nativeGenerate crashed", t)
                    -99
                }
                if (rc < 0 && !myCancel.get() && !cancelRequested.get()) {
                    errorText = nativeLastError().ifBlank { "Generation failed (code $rc)." }
                }
            }
        } catch (t: Throwable) {
            if (activeStreamCancel === myCancel) {
                activeStreamCancel = null
                isGenerating.set(false)
            }
            throw t
        }

        try {
            worker.join()
        } finally {
            // E4 + VC2: Always wait for worker unwind under NonCancellable before clearing isGenerating.
            withContext(NonCancellable) {
                if (worker.isActive) {
                    myCancel.set(true)
                    cancelRequested.set(true)
                    val h = synchronized(handleLock) { loadedHandle }
                    if (isNativeLoaded && h != 0L) {
                        try {
                            nativeCancelCompletion(h)
                        } catch (_: Throwable) {
                        }
                    }
                    worker.cancel()
                    worker.join()
                }
                if (activeStreamCancel === myCancel) {
                    activeStreamCancel = null
                    isGenerating.set(false)
                }
            }
        }

        val seconds = if (firstTokenNs == 0L) 0.0 else
            ((System.nanoTime() - firstTokenNs) / 1_000_000_000.0).coerceAtLeast(0.05)
        val finalTps = if (tokenCount > 1 && seconds > 0.0) ((tokenCount - 1) / seconds).toFloat() else 0f
        val (finalVisible, finalThink) = splitThinkBlocks(raw.toString())
        val failure = errorText

        // E5: Never hide mid-generation errors when raw is non-empty.
        val finalContent = when {
            failure != null && finalVisible.isBlank() ->
                "$ERROR_PREFIX run the model.\n\n$failure"
            failure != null ->
                "$finalVisible\n\n$ERROR_PREFIX finish generating.\n\n$failure"
            else -> finalVisible
        }
        val finalDelta = if (finalVisible.length > lastVisibleLen && failure == null) {
            finalVisible.substring(lastVisibleLen)
        } else {
            ""
        }

        send(
            ReplyStreamChunk(
                tokenDelta = finalDelta,
                accumulatedContent = finalContent,
                accumulatedThinkContent = finalThink,
                tokensPerSec = finalTps,
                isWarmingUp = false,
                isFinished = true,
                thermalWarning = thermalMsg
            )
        )
    }

    /** E2 + E13: Extracts all `<think>...</think>` blocks safely without out-of-bounds crashes. */
    fun splitThinkBlocks(rawText: String): Pair<String, String?> {
        if (!rawText.contains("<think>")) return rawText to null
        val visible = StringBuilder()
        val thoughts = StringBuilder()
        var pos = 0
        while (pos < rawText.length) {
            val openIdx = rawText.indexOf("<think>", startIndex = pos)
            if (openIdx == -1) {
                visible.append(rawText.substring(pos))
                break
            }
            visible.append(rawText.substring(pos, openIdx))
            val contentStart = openIdx + 7
            val closeIdx = rawText.indexOf("</think>", startIndex = contentStart)
            if (closeIdx == -1) {
                if (thoughts.isNotEmpty()) thoughts.append("\n\n")
                thoughts.append(rawText.substring(contentStart).trim())
                break
            }
            val block = rawText.substring(contentStart, closeIdx).trim()
            if (block.isNotEmpty()) {
                if (thoughts.isNotEmpty()) thoughts.append("\n\n")
                thoughts.append(block)
            }
            pos = closeIdx + 8
        }
        return visible.toString().trim() to thoughts.toString().takeIf { it.isNotEmpty() }
    }

    /** Returns the index up to which [visible] cannot end with a partial `<think>` opening tag. */
    private fun trimPartialOpenThinkPrefix(visible: String): Int {
        val openTag = "<think>"
        val maxCheck = minOf(openTag.length - 1, visible.length)
        for (len in maxCheck downTo 1) {
            if (visible.endsWith(openTag.substring(0, len))) {
                return visible.length - len
            }
        }
        return visible.length
    }
}
