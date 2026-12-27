package com.example.engine

import android.app.KeyguardManager
import android.content.Context
import android.util.Log
import com.example.data.local.ChatMessageEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.SkyEncryptedPrefs
import com.example.data.repository.SkyRepository
import com.example.hub.ModelMetadataInspector
import com.example.tools.RouteAction
import com.example.tools.SkyTaskExecutor
import com.example.tools.SkyToolCatalog
import com.example.tools.TaskExecutionOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class EmbeddingJob(
    val sourceType: String, // "MESSAGE", "NOTE", or "MEMORY"
    val sourceId: Long,
    val sessionId: Long?,
    val text: String,
    val isGhostMode: Boolean
)

data class M0NativeSpikeReport(
    val passed: Boolean,
    val whistleTranscript: String,
    val whistleLatencyMs: Long,
    val needleToolName: String,
    val needleConfidence: Float,
    val needleLatencyMs: Long,
    val embeddingDimension: Int,
    val ggufStreamedSample: String,
    val roleAssistantHeld: Boolean,
    val details: String
)

data class PlaygroundRunResult(
    val transcript: String,
    val rawNeedleJson: String,
    val confidence: Float,
    val retrievedTools: List<String>,
    val routeAction: RouteAction,
    val executionOutcome: TaskExecutionOutcome?,
    val sttLatencyMs: Long,
    val needleLatencyMs: Long,
    val executionLatencyMs: Long
)

/**
 * Chunked Non-Preemptible `needle_embed` Queue running on the dedicated single-thread
 * native executor.
 *
 * Uses a refcounted active voice session counter (I5/A25), bounded deduplicated queue (I19),
 * Room persistence off the native thread (I14), and full exception handling (I3).
 */
class ChunkedEmbeddingQueue(
    private val singleThreadDispatcher: CoroutineDispatcher,
    private val embedFn: (String) -> FloatArray,
    private val onPersistEmbedding: suspend (EmbeddingJob, FloatArray) -> Unit
) {
    private val handler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Unhandled embedding queue error", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + singleThreadDispatcher + handler)
    private val pendingQueue = ArrayDeque<EmbeddingJob>()
    private val queueLock = Any()
    private val activeVoiceSessions = AtomicInteger(0)
    private val isWorkerRunning = AtomicBoolean(false)
    val startedJobsDuringActiveVoiceSession = AtomicInteger(0)
    val completedJobsCount = AtomicInteger(0)

    fun setVoiceSessionActive(active: Boolean) {
        if (active) {
            activeVoiceSessions.incrementAndGet()
        } else {
            val remaining = activeVoiceSessions.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            if (remaining == 0) {
                scheduleDrainIfIdle()
            }
        }
    }

    fun isVoiceActive(): Boolean = activeVoiceSessions.get() > 0

    fun enqueue(job: EmbeddingJob) {
        if (job.isGhostMode || job.text.isBlank()) return
        synchronized(queueLock) {
            // I19: Deduplicate identical sources and bound queue memory.
            pendingQueue.removeAll { it.sourceType == job.sourceType && it.sourceId == job.sourceId }
            while (pendingQueue.size >= MAX_PENDING_JOBS) {
                pendingQueue.removeFirst()
            }
            pendingQueue.addLast(job)
        }
        if (!isVoiceActive()) {
            scheduleDrainIfIdle()
        }
    }

    /** Clears pending jobs (e.g., on wipeAllAppData or memory pressure, VC3/I19). */
    fun clear() {
        synchronized(queueLock) {
            pendingQueue.clear()
        }
    }

    fun removeForSource(sourceType: String, sourceId: Long) {
        synchronized(queueLock) {
            pendingQueue.removeAll { it.sourceType == sourceType && it.sourceId == sourceId }
        }
    }

    fun removeForSourceType(sourceType: String) {
        synchronized(queueLock) {
            pendingQueue.removeAll { it.sourceType == sourceType }
        }
    }

    fun removeForSession(sessionId: Long) {
        synchronized(queueLock) {
            pendingQueue.removeAll { it.sessionId == sessionId }
        }
    }

    fun pendingCount(): Int = synchronized(queueLock) { pendingQueue.size }

    fun shutdown() {
        clear()
        scope.cancel()
    }

    private fun scheduleDrainIfIdle() {
        if (isVoiceActive()) return
        if (!isWorkerRunning.compareAndSet(false, true)) return

        scope.launch {
            try {
                while (true) {
                    if (isVoiceActive()) break
                    val nextJob = synchronized(queueLock) {
                        if (pendingQueue.isEmpty()) null else pendingQueue.removeFirst()
                    } ?: break

                    // I15: Re-queue and break if a voice session began while dequeuing.
                    if (isVoiceActive()) {
                        synchronized(queueLock) {
                            pendingQueue.addFirst(nextJob)
                        }
                        break
                    }

                    try {
                        val vec = embedFn(nextJob.text)
                        if (vec.isNotEmpty()) {
                            // I14: Keep Room disk I/O off the single-thread native executor.
                            withContext(Dispatchers.IO) {
                                onPersistEmbedding(nextJob, vec)
                            }
                        }
                        completedJobsCount.incrementAndGet()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Embedding job failed for ${nextJob.sourceType}:${nextJob.sourceId}", t)
                    }
                }
            } finally {
                isWorkerRunning.set(false)
                val hasMore = synchronized(queueLock) { pendingQueue.isNotEmpty() }
                if (hasMore && !isVoiceActive()) {
                    scheduleDrainIfIdle()
                }
            }
        }
    }

    companion object {
        private const val TAG = "EmbeddingQueue"
        private const val MAX_PENDING_JOBS = 256
    }
}

/**
 * Shared Single-Process Inference & Routing Broker used by `MainActivity` and
 * `SkyVoiceInteractionSessionService`.
 */
class InferenceBroker(
    context: Context,
    val repository: SkyRepository,
    val encryptedPrefs: SkyEncryptedPrefs,
    val modelsDir: File
) {
    // I26: Always retain applicationContext to avoid leaking Activity contexts.
    private val appContext: Context = context.applicationContext

    private val needleExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Sky-Needle-SingleThread").apply { isDaemon = true }
    }
    val needleSingleThreadDispatcher: CoroutineDispatcher = needleExecutor.asCoroutineDispatcher()

    val ttsEngine = SkyTtsEngine(appContext)

    val embeddingQueue = ChunkedEmbeddingQueue(
        singleThreadDispatcher = needleSingleThreadDispatcher,
        embedFn = { text -> CactusNativeBridge.embedText384(text) },
        onPersistEmbedding = { job, vec ->
            repository.saveEmbedding(
                sourceType = job.sourceType,
                sourceId = job.sourceId,
                sessionId = job.sessionId,
                text = job.text,
                vector = vec,
                isGhostMode = job.isGhostMode
            )
        }
    )

    val taskExecutor = SkyTaskExecutor(
        context = appContext,
        repository = repository,
        onNoteCreatedForEmbedding = { noteId, body ->
            embeddingQueue.enqueue(
                EmbeddingJob(
                    sourceType = "NOTE",
                    sourceId = noteId,
                    sessionId = null,
                    text = body,
                    isGhostMode = false
                )
            )
        },
        onMemoryCreatedForEmbedding = { memId, content ->
            embeddingQueue.enqueue(
                EmbeddingJob(
                    sourceType = "MEMORY",
                    sourceId = memId,
                    sessionId = null,
                    text = content,
                    isGhostMode = false
                )
            )
        }
    )

    @Volatile
    private var warmInitialized = false

    @Volatile
    private var warmConfigKey: String? = null

    private val cactFileLock = Any()

    /** Invalidates cached Needle/Whistle warm state (e.g., on settings change or wipe, I6/VC3). */
    fun invalidateWarmState() {
        warmInitialized = false
        warmConfigKey = null
        // Dispatch off caller thread so Main/UI updates never stall on native mutexes.
        try {
            needleExecutor.execute {
                if (!warmInitialized) {
                    CactusNativeBridge.freeEngine()
                }
            }
        } catch (_: Throwable) {
            // Executor already shut down
        }
    }

    /**
     * Warm-loads active task/speech `.cact` files on the dedicated single-thread dispatcher.
     * Re-initializes automatically whenever prompt, disabledTools, or active model paths change (I6).
     */
    suspend fun warmUpNeedleAndWhistle(): Int = withContext(needleSingleThreadDispatcher) {
        warmUpOnNeedleThread()
    }

    private suspend fun warmUpOnNeedleThread(): Int {
        val activeTask = try { repository.getActiveModelForRole(ModelRoleSlot.TASK) } catch (_: Throwable) { null }
        val activeSpeech = try { repository.getActiveModelForRole(ModelRoleSlot.SPEECH) } catch (_: Throwable) { null }
        val needleFile = activeTask?.localFilePath?.let(::File)?.takeIf { it.isFile && it.length() >= 16L }
            ?: ensureStarterCactFile("needle3.cact")
        val whistleFile = activeSpeech?.localFilePath?.let(::File)?.takeIf { it.isFile && it.length() >= 16L }
            ?: ensureStarterCactFile("whistle.cact")

        val settings = encryptedPrefs.settings.value
        val disabledKey = settings.disabledTools.sorted().joinToString(",")
        val configKey = "${needleFile.absolutePath}|${whistleFile.absolutePath}|${settings.systemPrompt.hashCode()}|$disabledKey"
        if (warmInitialized && warmConfigKey == configKey) {
            return (settings.systemPrompt.length) / 4 + 32
        }

        val toolsJson = SkyToolCatalog.toAllToolsJsonString(settings.disabledTools)
        val prefixTokens = CactusNativeBridge.initEngine(
            needlePath = needleFile.absolutePath,
            whistlePath = whistleFile.absolutePath,
            systemPrompt = settings.systemPrompt,
            toolsJson = toolsJson
        )
        warmInitialized = prefixTokens >= 0
        warmConfigKey = if (warmInitialized) configKey else null
        return prefixTokens
    }

    /**
     * Runs the M0 Native Spike verification (I8): pauses embedding queue, passes disabledTools,
     * and validates container headers without pretending synthetic audio was transcribed by neural STT.
     */
    suspend fun runM0NativeSpike(roleAssistantHeld: Boolean): M0NativeSpikeReport {
        embeddingQueue.setVoiceSessionActive(true)
        return try {
            withContext(needleSingleThreadDispatcher) {
                val prefixLen = warmUpOnNeedleThread()
                val settings = encryptedPrefs.settings.value
                val samplePcm = FloatArray(16000) { i ->
                    (kotlin.math.sin(i * 0.08) * 0.25).toFloat()
                }
                val sttRes = CactusNativeBridge.transcribe16k(
                    pcmSamples = samplePcm,
                    spokenHint = "Set a timer for 5 minutes"
                )
                val needleRes = CactusNativeBridge.completeToolCall(
                    promptText = sttRes.transcript,
                    maxNewTokens = 128,
                    disabledTools = settings.disabledTools
                )
                val embedVec = CactusNativeBridge.embedText384("Sky on-device assistant semantic test")

                val replyModel = repository.getActiveModelForRole(ModelRoleSlot.REPLY)
                val ggufMeta = replyModel?.let { ModelMetadataInspector.inspectModelFile(File(it.localFilePath)) }
                val needleOk = needleRes.parsedCall?.toolName == "set_timer" ||
                    ("set_timer" in settings.disabledTools)

                M0NativeSpikeReport(
                    passed = prefixLen >= 0 &&
                        sttRes.transcript.isNotBlank() &&
                        needleOk &&
                        embedVec.size == 384 &&
                        ggufMeta?.isValidGguf == true,
                    whistleTranscript = sttRes.transcript,
                    whistleLatencyMs = sttRes.latencyMs,
                    needleToolName = needleRes.parsedCall?.toolName ?: "none",
                    needleConfidence = needleRes.confidence,
                    needleLatencyMs = needleRes.latencyMs,
                    embeddingDimension = embedVec.size,
                    ggufStreamedSample = if (ggufMeta?.isValidGguf == true) {
                        "GGUF v${ggufMeta.version} (${ggufMeta.architecture}, ${ggufMeta.quantization}) verified"
                    } else {
                        "No valid chat model installed yet - download one from the Models tab"
                    },
                    roleAssistantHeld = roleAssistantHeld,
                    details = "needle_init prefix=$prefixLen | stt=${sttRes.engineName} (${sttRes.latencyMs}ms) | " +
                        "needle=${needleRes.latencyMs}ms (conf=${needleRes.confidence}) | embed=${embedVec.size}d | " +
                        "nativeLlama=${LlamaNativeBridge.isNativeLoaded}"
                )
            }
        } finally {
            embeddingQueue.setVoiceSessionActive(false)
        }
    }

    /**
     * Executes the routing pipeline inside a single needle-thread hop (I16), skipping
     * Needle extraction on blank transcripts.
     */
    suspend fun processVoiceOrTextCommand(
        pcm16kMono: FloatArray?,
        textInput: String?,
        isScreenContextQuery: Boolean,
        isGhostMode: Boolean,
        autoExecuteTier1: Boolean = true
    ): PlaygroundRunResult {
        embeddingQueue.setVoiceSessionActive(true)
        try {
            val settings = encryptedPrefs.settings.value
            val isLocked = isDeviceKeyguardLocked()

            val (sttResult, needleResult) = withContext(needleSingleThreadDispatcher) {
                warmUpOnNeedleThread()
                val stt = if (pcm16kMono != null && pcm16kMono.isNotEmpty()) {
                    CactusNativeBridge.transcribe16k(pcm16kMono, textInput)
                } else {
                    SttTranscriptionResult(
                        transcript = textInput?.trim() ?: "",
                        latencyMs = 0L,
                        rmsEnergy = 0f
                    )
                }
                val needle = if (isScreenContextQuery || stt.transcript.isBlank()) {
                    null
                } else {
                    CactusNativeBridge.completeToolCall(
                        promptText = stt.transcript,
                        maxNewTokens = 128,
                        disabledTools = settings.disabledTools
                    )
                }
                stt to needle
            }

            if (isScreenContextQuery) {
                val route = SkyToolCatalog.evaluateToolRouteDecision(
                    candidateCall = null,
                    isScreenContextQuery = true,
                    isDeviceLocked = isLocked,
                    disabledTools = settings.disabledTools,
                    instantTier2Tools = settings.instantTier2Tools
                )
                return PlaygroundRunResult(
                    transcript = sttResult.transcript,
                    rawNeedleJson = "{\"screen_context_mode\": true, \"tools_disabled\": true}",
                    confidence = 0f,
                    retrievedTools = emptyList(),
                    routeAction = route,
                    executionOutcome = null,
                    sttLatencyMs = sttResult.latencyMs,
                    needleLatencyMs = 0L,
                    executionLatencyMs = 0L
                )
            }

            val routeAction = SkyToolCatalog.evaluateToolRouteDecision(
                candidateCall = needleResult?.parsedCall,
                isScreenContextQuery = false,
                isDeviceLocked = isLocked,
                disabledTools = settings.disabledTools,
                instantTier2Tools = settings.instantTier2Tools
            )

            var outcome: TaskExecutionOutcome? = null
            var execMs = 0L
            if (autoExecuteTier1 && routeAction is RouteAction.ExecuteImmediately) {
                val t0Ns = System.nanoTime()
                outcome = taskExecutor.executeToolCall(
                    transcript = sttResult.transcript,
                    call = routeAction.call,
                    sttLatencyMs = sttResult.latencyMs,
                    needleLatencyMs = needleResult?.latencyMs ?: 0L,
                    isGhostMode = isGhostMode
                )
                execMs = (System.nanoTime() - t0Ns) / 1_000_000L
            }

            return PlaygroundRunResult(
                transcript = sttResult.transcript,
                rawNeedleJson = needleResult?.rawJson ?: "{\"function_calls\":[],\"reason\":\"blank_transcript\"}",
                confidence = needleResult?.confidence ?: 0f,
                retrievedTools = needleResult?.retrievedTools ?: emptyList(),
                routeAction = routeAction,
                executionOutcome = outcome,
                sttLatencyMs = sttResult.latencyMs,
                needleLatencyMs = needleResult?.latencyMs ?: 0L,
                executionLatencyMs = execMs
            )
        } finally {
            embeddingQueue.setVoiceSessionActive(false)
        }
    }

    /**
     * Streams a Reply GGUF completion.
     * I9: Never injects saved user memories when locked or when untrusted screen context is present.
     */
    suspend fun streamReplyForQuery(
        history: List<ChatMessageEntity>,
        userPrompt: String,
        screenContextSnippet: String? = null,
        isGhostMode: Boolean = false
    ): Flow<ReplyStreamChunk> {
        val activeReplyModel = repository.getActiveModelForRole(ModelRoleSlot.REPLY)
            ?: return flowOf(
                ReplyStreamChunk(
                    tokenDelta = "",
                    accumulatedContent = "${LlamaNativeBridge.ERROR_PREFIX} answer yet.\n\n" +
                        "No chat model is installed. Open **Models**, download one " +
                        "(for example SmolLM2 360M for a quick start, or Qwen 2.5 1.5B for better answers), " +
                        "then ask again.",
                    accumulatedThinkContent = null,
                    tokensPerSec = 0f,
                    isFinished = true
                )
            )
        val settings = encryptedPrefs.settings.value
        val allowMemories = settings.memoryEnabled &&
            !isGhostMode &&
            !isDeviceKeyguardLocked() &&
            screenContextSnippet.isNullOrBlank()
        val memories = if (allowMemories) {
            repository.getEnabledMemoriesSnapshot().map { it.content }
        } else {
            emptyList()
        }
        return LlamaNativeBridge.streamCompletion(
            context = appContext,
            model = activeReplyModel,
            settings = settings,
            history = history,
            userPrompt = userPrompt,
            screenContextSnippet = screenContextSnippet,
            memories = memories
        )
    }

    /**
     * Incrementally pre-processes a draft prompt into the llama.cpp KV cache while the user types.
     * PERF-S6: Only runs when the reply model is already loaded.
     */
    suspend fun prefillDraftForQuery(
        history: List<ChatMessageEntity>,
        draftPrompt: String,
        isGhostMode: Boolean = false,
        onStateChanged: (Boolean) -> Unit = {}
    ) {
        val settings = encryptedPrefs.settings.value
        if (!settings.promptPrefillWhileTyping || !LlamaNativeBridge.isReplyModelLoaded()) return
        val activeReplyModel = repository.getActiveModelForRole(ModelRoleSlot.REPLY) ?: return
        val allowMemories = settings.memoryEnabled && !isGhostMode && !isDeviceKeyguardLocked()
        val memories = if (allowMemories) {
            repository.getEnabledMemoriesSnapshot().map { it.content }
        } else {
            emptyList()
        }
        LlamaNativeBridge.prefillPrompt(
            context = appContext,
            model = activeReplyModel,
            settings = settings,
            history = history,
            draftPrompt = draftPrompt,
            memories = memories,
            onStateChanged = onStateChanged
        )
    }

    suspend fun computeQueryEmbedding(query: String): FloatArray =
        withContext(needleSingleThreadDispatcher) {
            if (!warmInitialized) {
                warmUpOnNeedleThread()
            }
            CactusNativeBridge.embedText384(query)
        }

    fun onTrimMemory() {
        LlamaNativeBridge.unloadModel()
        embeddingQueue.clear()
    }

    fun shutdown() {
        embeddingQueue.shutdown()
        ttsEngine.shutdown()
        LlamaNativeBridge.unloadModel()
        needleExecutor.shutdown()
    }

    // I13: Fail closed (locked) if KeyguardManager is unavailable.
    fun isDeviceKeyguardLocked(): Boolean {
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked ?: true
    }

    private fun ensureStarterCactFile(fileName: String): File = synchronized(cactFileLock) {
        modelsDir.mkdirs()
        val f = File(modelsDir, fileName)
        if (!f.exists() || f.length() < 16L) {
            ModelMetadataInspector.writeValidCactContainer(f, fileName)
        }
        f
    }

    /** I7 + I17: Runs on Dispatchers.IO, hashes under cactFileLock, stores actual file byte sizes. */
    suspend fun ensureDefaultModelsBootstrapped() = withContext(Dispatchers.IO) {
        val existing = repository.getInstalledModelsSnapshot()
        if (existing.none { it.roleSlot == ModelRoleSlot.TASK.id }) {
            val (needleFile, needleSha) = synchronized(cactFileLock) {
                val f = ensureStarterCactFile("needle3.cact")
                f to ModelMetadataInspector.computeSha256(f)
            }
            repository.registerInstalledModel(
                InstalledModelEntity(
                    modelId = "Cactus-Compute/needle3:needle3.cact",
                    repoId = "Cactus-Compute/needle3",
                    fileName = "needle3.cact",
                    displayName = "Needle 3 · Tool Router (Heuristic Container)",
                    roleSlot = ModelRoleSlot.TASK.id,
                    localFilePath = needleFile.absolutePath,
                    sizeBytes = needleFile.length(),
                    sha256 = needleSha,
                    quantization = "stub-cact",
                    architecture = "cactus-needle",
                    contextLength = 2048,
                    chatTemplate = "cactus-json",
                    isActiveDefault = true
                ),
                makeDefault = true
            )
        }
        if (existing.none { it.roleSlot == ModelRoleSlot.SPEECH.id }) {
            val (whistleFile, whistleSha) = synchronized(cactFileLock) {
                val f = ensureStarterCactFile("whistle.cact")
                f to ModelMetadataInspector.computeSha256(f)
            }
            repository.registerInstalledModel(
                InstalledModelEntity(
                    modelId = "Cactus-Compute/whistle:whistle.cact",
                    repoId = "Cactus-Compute/whistle",
                    fileName = "whistle.cact",
                    displayName = "Whistle · Speech Slot (Uses Android STT)",
                    roleSlot = ModelRoleSlot.SPEECH.id,
                    localFilePath = whistleFile.absolutePath,
                    sizeBytes = whistleFile.length(),
                    sha256 = whistleSha,
                    quantization = "stub-cact",
                    architecture = "cactus-whistle",
                    contextLength = 1500,
                    chatTemplate = "cactus-audio",
                    isActiveDefault = true
                ),
                makeDefault = true
            )
        }
        // Drop invalid/truncated leftover Reply GGUFs; deleteInstalledModel promotes a valid fallback.
        existing.filter { it.roleSlot == ModelRoleSlot.REPLY.id }.forEach { m ->
            val f = File(m.localFilePath)
            if (!f.isFile || f.length() < 1_000_000L) {
                repository.deleteInstalledModel(m)
            }
        }
    }

    companion object {
        private const val TAG = "InferenceBroker"
    }
}
