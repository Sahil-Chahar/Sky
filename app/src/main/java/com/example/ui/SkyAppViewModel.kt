package com.example.ui

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.SkyApplication
import com.example.assistant.SkyAccessibilityService
import com.example.data.local.ChatMessageEntity
import com.example.data.local.ChatSessionEntity
import com.example.data.local.DownloadTaskEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.MemoryEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.NoteEntity
import com.example.data.local.SkySettingsState
import com.example.data.local.TaskExecutionLogEntity
import com.example.data.local.TodoItemEntity
import com.example.data.local.safeTake
import com.example.data.repository.SemanticSearchResult
import com.example.engine.EmbeddingJob
import com.example.engine.LlamaNativeBridge
import com.example.engine.M0NativeSpikeReport
import com.example.engine.PlaygroundRunResult
import com.example.engine.SkySpeechToText
import com.example.engine.SttOutcome
import com.example.hub.HubApiResult
import com.example.hub.HubModelFile
import com.example.hub.HubRepoItem
import com.example.hub.HuggingFaceHubClient
import com.example.hub.ModelMetadataInspector
import com.example.tools.ParsedToolCall
import com.example.tools.RouteAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class SkyDestination(val title: String) {
    CHAT("Chat"),
    TASKS("Tasks"),
    MEMORY("Memory"),
    MODELS("Models"),
    SETTINGS("Settings"),
    SETUP_WIZARD("Setup Wizard"),
    PLAYGROUND("Tool Playground"),
    ABOUT("About Sky")
}

data class PendingChatTier2Countdown(
    val sessionId: Long,
    val isGhostMode: Boolean,
    val transcript: String,
    val call: ParsedToolCall,
    val remainingSeconds: Int,
    val sttMs: Long,
    val needleMs: Long
)

class SkyAppViewModel(private val app: SkyApplication) : ViewModel() {

    private val repository = app.repository
    private val broker = app.inferenceBroker
    private val encryptedPrefs = app.encryptedPrefs
    private val hubClient = app.hubClient
    private val downloadManager = app.downloadManager

    val settings: StateFlow<SkySettingsState> = encryptedPrefs.settings

    private val backStack = ArrayDeque<SkyDestination>()
    private val _currentDestination = MutableStateFlow(SkyDestination.CHAT)
    val currentDestination: StateFlow<SkyDestination> = _currentDestination.asStateFlow()

    private val _isGhostMode = MutableStateFlow(false)
    val isGhostMode: StateFlow<Boolean> = _isGhostMode.asStateFlow()

    private val _activeSessionId = MutableStateFlow<Long?>(null)
    val activeSessionId: StateFlow<Long?> = _activeSessionId.asStateFlow()

    private val _ghostMessages = MutableStateFlow<List<ChatMessageEntity>>(emptyList())
    // U1+V1: Strictly negative decrementing IDs guarantee collision-free Ghost LazyColumn keys.
    private val ghostMessageIdGen = AtomicLong(-1L)
    private fun nextGhostMessageId(): Long = ghostMessageIdGen.getAndDecrement()

    private val generationEpoch = AtomicLong(0L)
    private val tokenSaveEpoch = AtomicLong(0L)
    private val sessionSwitchEpoch = AtomicLong(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeMessages: StateFlow<List<ChatMessageEntity>> = combine(_activeSessionId, _isGhostMode) { id, ghost ->
        id to ghost
    }.flatMapLatest { (id, ghost) ->
        if (ghost || id == null || id <= 0L) {
            _ghostMessages
        } else {
            repository.observeMessages(id)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val sessions: StateFlow<List<ChatSessionEntity>> = repository.sessionsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val todos: StateFlow<List<TodoItemEntity>> = repository.todosFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val notes: StateFlow<List<NoteEntity>> = repository.notesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryEntity>> = repository.memoriesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val taskLogs: StateFlow<List<TaskExecutionLogEntity>> = repository.taskLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val installedModels: StateFlow<List<InstalledModelEntity>> = repository.installedModelsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val downloadTasks: StateFlow<List<DownloadTaskEntity>> = repository.downloadTasksFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Streaming chat state
    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _streamingContent = MutableStateFlow("")
    val streamingContent: StateFlow<String> = _streamingContent.asStateFlow()

    private val _streamingThink = MutableStateFlow<String?>(null)
    val streamingThink: StateFlow<String?> = _streamingThink.asStateFlow()

    private val _streamingTokensPerSec = MutableStateFlow(0f)
    val streamingTokensPerSec: StateFlow<Float> = _streamingTokensPerSec.asStateFlow()

    private val _isReplyWarmingUp = MutableStateFlow(false)
    val isReplyWarmingUp: StateFlow<Boolean> = _isReplyWarmingUp.asStateFlow()

    private val _isPrefillingDraft = MutableStateFlow(false)
    val isPrefillingDraft: StateFlow<Boolean> = _isPrefillingDraft.asStateFlow()

    private val _thermalBanner = MutableStateFlow<String?>(null)
    val thermalBanner: StateFlow<String?> = _thermalBanner.asStateFlow()

    private val _chatNotice = MutableStateFlow<String?>(null)
    val chatNotice: StateFlow<String?> = _chatNotice.asStateFlow()

    private val _pendingPermissionFix = MutableStateFlow<String?>(null)
    val pendingPermissionFix: StateFlow<String?> = _pendingPermissionFix.asStateFlow()

    private val _prefilledDraft = MutableStateFlow<String?>(null)
    val prefilledDraft: StateFlow<String?> = _prefilledDraft.asStateFlow()

    // Dictation state
    private val _isDictating = MutableStateFlow(false)
    val isDictating: StateFlow<Boolean> = _isDictating.asStateFlow()

    private val _dictationRms = MutableStateFlow(0f)
    val dictationRms: StateFlow<Float> = _dictationRms.asStateFlow()

    // Tier 2 countdown inside chat
    private val _pendingTier2Countdown = MutableStateFlow<PendingChatTier2Countdown?>(null)
    val pendingTier2Countdown: StateFlow<PendingChatTier2Countdown?> = _pendingTier2Countdown.asStateFlow()

    // Semantic Search state
    private val _semanticSearchResults = MutableStateFlow<List<SemanticSearchResult>>(emptyList())
    val semanticSearchResults: StateFlow<List<SemanticSearchResult>> = _semanticSearchResults.asStateFlow()

    // Model Hub state
    private val _hubRepos = MutableStateFlow<List<HubRepoItem>>(hubClient.curatedStarterAndRecommended)
    val hubRepos: StateFlow<List<HubRepoItem>> = _hubRepos.asStateFlow()

    private val _hubLoading = MutableStateFlow(false)
    val hubLoading: StateFlow<Boolean> = _hubLoading.asStateFlow()

    private val _repoFilesMap = MutableStateFlow<Map<String, List<HubModelFile>>>(emptyMap())
    val repoFilesMap: StateFlow<Map<String, List<HubModelFile>>> = _repoFilesMap.asStateFlow()

    private val _loadingRepoIds = MutableStateFlow<Set<String>>(emptySet())
    val loadingRepoIds: StateFlow<Set<String>> = _loadingRepoIds.asStateFlow()

    private val _gatedRepoBanner = MutableStateFlow<Pair<String, String>?>(null)
    val gatedRepoBanner: StateFlow<Pair<String, String>?> = _gatedRepoBanner.asStateFlow()

    private val _hubStatusMessage = MutableStateFlow<String?>(null)
    val hubStatusMessage: StateFlow<String?> = _hubStatusMessage.asStateFlow()

    // Playground & M0 Spike state
    private val _lastPlaygroundResult = MutableStateFlow<PlaygroundRunResult?>(null)
    val lastPlaygroundResult: StateFlow<PlaygroundRunResult?> = _lastPlaygroundResult.asStateFlow()

    private val _m0SpikeReport = MutableStateFlow<M0NativeSpikeReport?>(null)
    val m0SpikeReport: StateFlow<M0NativeSpikeReport?> = _m0SpikeReport.asStateFlow()

    private var activeGenerationJob: Job? = null
    private var draftPrefillJob: Job? = null
    private var tier2Job: Job? = null
    private var dictationJob: Job? = null
    private var activeStt: SkySpeechToText? = null
    private var searchJob: Job? = null
    private var hubSearchJob: Job? = null
    private var playgroundJob: Job? = null
    private var tokenSaveJob: Job? = null
    private var regenerateJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                // V26: Wait for Application bootstrap before running the M0 spike check.
                app.bootstrapComplete.await()
                runM0NativeSpikeVerification()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Initial M0 spike verification failed", t)
            }
        }
    }

    fun navigateTo(destination: SkyDestination) {
        val current = _currentDestination.value
        if (current != destination) {
            if (current == SkyDestination.CHAT) {
                cancelPendingTier2Action()
            }
            if (destination == SkyDestination.CHAT) {
                backStack.clear()
            } else {
                backStack.addLast(current)
                while (backStack.size > MAX_BACKSTACK) backStack.removeFirst()
            }
            _currentDestination.value = destination
        }
    }

    fun navigateBack() {
        val prev = if (backStack.isNotEmpty()) backStack.removeLast() else SkyDestination.CHAT
        _currentDestination.value = prev
    }

    fun setPrefilledDraft(draft: String) {
        _prefilledDraft.value = draft.safeTake(4000)
    }

    fun consumePrefilledDraft() {
        _prefilledDraft.value = null
    }

    fun clearChatNotice() {
        _chatNotice.value = null
    }

    fun clearPendingPermissionFix() {
        _pendingPermissionFix.value = null
    }

    fun clearHubStatusMessage() {
        _hubStatusMessage.value = null
    }

    fun clearSemanticSearch() {
        searchJob?.cancel()
        searchJob = null
        _semanticSearchResults.value = emptyList()
    }

    fun showChatNotice(message: String) {
        _chatNotice.value = message
    }

    private fun cancelActiveChatWork(clearNotice: Boolean = true): List<Job> {
        generationEpoch.incrementAndGet()
        val jobs = listOfNotNull(draftPrefillJob, activeGenerationJob, regenerateJob, tier2Job, dictationJob)
        draftPrefillJob?.cancel()
        draftPrefillJob = null
        LlamaNativeBridge.cancelPrefillOnly()
        _isPrefillingDraft.value = false
        LlamaNativeBridge.cancelGeneration()
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        regenerateJob?.cancel()
        regenerateJob = null
        tier2Job?.cancel()
        tier2Job = null
        _pendingTier2Countdown.value = null
        stopWhistleDictation()
        _isStreaming.value = false
        _isReplyWarmingUp.value = false
        _streamingContent.value = ""
        _streamingThink.value = null
        _streamingTokensPerSec.value = 0f
        _pendingPermissionFix.value = null
        if (clearNotice) {
            _chatNotice.value = null
        }
        return jobs
    }

    fun togglePromptPrefillWhileTyping() {
        var next = false
        encryptedPrefs.updateSettings {
            next = !it.promptPrefillWhileTyping
            it.copy(promptPrefillWhileTyping = next)
        }
        if (!next) {
            draftPrefillJob?.cancel()
            draftPrefillJob = null
            LlamaNativeBridge.cancelPrefillOnly()
            _isPrefillingDraft.value = false
        }
        _chatNotice.value = if (next) {
            "Live prompt processing ON (faster first token)"
        } else {
            "Live prompt processing OFF"
        }
    }

    fun onDraftPromptChanged(draft: String) {
        draftPrefillJob?.cancel()
        draftPrefillJob = null
        if (!settings.value.promptPrefillWhileTyping || _isStreaming.value) {
            LlamaNativeBridge.cancelPrefillOnly()
            _isPrefillingDraft.value = false
            return
        }
        val trimmed = draft.trim()
        // V17: Cancel in-flight prefill and clear indicator when user backspaces below 3 chars.
        if (trimmed.length < 3) {
            LlamaNativeBridge.cancelPrefillOnly()
            _isPrefillingDraft.value = false
            return
        }
        draftPrefillJob = viewModelScope.launch {
            delay(350L)
            if (_isStreaming.value || !settings.value.promptPrefillWhileTyping) return@launch
            val ghost = _isGhostMode.value
            val sid = _activeSessionId.value
            val history = if (ghost || sid == null || sid <= 0L) {
                _ghostMessages.value
            } else {
                repository.getMessagesSnapshot(sid)
            }
            broker.prefillDraftForQuery(
                history = history,
                draftPrompt = trimmed,
                isGhostMode = ghost,
                onStateChanged = { active -> _isPrefillingDraft.value = active }
            )
        }
    }

    fun toggleGhostMode() {
        val switchEpoch = sessionSwitchEpoch.incrementAndGet()
        cancelActiveChatWork()
        val next = !_isGhostMode.value
        _isGhostMode.value = next
        _ghostMessages.value = emptyList()
        LlamaNativeBridge.resetCache()
        if (next) {
            _activeSessionId.value = -1L
        } else {
            // V31: Query latest session directly in case StateFlow has no active collector.
            val immediate = sessions.value.firstOrNull()?.id
            _activeSessionId.value = immediate
            if (immediate == null) {
                viewModelScope.launch {
                    val latest = try {
                        repository.sessionsFlow.first().firstOrNull()?.id
                    } catch (_: Throwable) {
                        null
                    }
                    if (sessionSwitchEpoch.get() == switchEpoch && !_isGhostMode.value) {
                        _activeSessionId.value = latest
                    }
                }
            }
        }
    }

    fun startNewChat(ghost: Boolean = _isGhostMode.value) {
        sessionSwitchEpoch.incrementAndGet()
        cancelActiveChatWork()
        _isGhostMode.value = ghost
        _ghostMessages.value = emptyList()
        _activeSessionId.value = if (ghost) -1L else null
        navigateTo(SkyDestination.CHAT)
        LlamaNativeBridge.resetCache()
    }

    fun selectSession(sessionId: Long) {
        sessionSwitchEpoch.incrementAndGet()
        cancelActiveChatWork()
        _isGhostMode.value = false
        _ghostMessages.value = emptyList()
        _activeSessionId.value = sessionId
        navigateTo(SkyDestination.CHAT)
        LlamaNativeBridge.resetCache()
    }

    fun renameSession(sessionId: Long, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            repository.renameSession(sessionId, clean)
        }
    }

    fun togglePinSession(sessionId: Long) {
        viewModelScope.launch {
            repository.togglePinSession(sessionId)
        }
    }

    fun deleteSession(sessionId: Long) {
        val isActive = _activeSessionId.value == sessionId && !_isGhostMode.value
        if (isActive) {
            sessionSwitchEpoch.incrementAndGet()
            cancelActiveChatWork()
            _activeSessionId.value = null
            LlamaNativeBridge.resetCache()
        }
        broker.embeddingQueue.removeForSession(sessionId)
        viewModelScope.launch {
            repository.deleteSession(sessionId)
        }
    }

    fun performSemanticSearch(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            _semanticSearchResults.value = emptyList()
            return
        }
        searchJob = viewModelScope.launch {
            // V14: Debounce keystrokes and avoid stale overwrites.
            delay(250L)
            try {
                val qVec = broker.computeQueryEmbedding(trimmed)
                val results = repository.semanticSearch(qVec, trimmed)
                _semanticSearchResults.value = results
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Semantic search failed", t)
                _semanticSearchResults.value = emptyList()
            }
        }
    }

    /**
     * Sends a user prompt through the Whistle/Needle router first:
     *  - If Needle emits a valid device tool call, executes according to Tier 1 / Tier 2 rules.
     *  - Otherwise loads & streams from the active Reply GGUF model via `llama.cpp`.
     */
    fun sendUserMessage(
        rawText: String,
        forceScreenContextMode: Boolean = false,
        screenContextText: String? = null,
        skipUserMessageInsert: Boolean = false
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        // V17 / V21 / V3: Cancel prefill, countdown, and any prior generation cleanly.
        draftPrefillJob?.cancel()
        draftPrefillJob = null
        LlamaNativeBridge.cancelPrefillOnly()
        _isPrefillingDraft.value = false
        _pendingPermissionFix.value = null
        _chatNotice.value = null
        cancelPendingTier2Action()
        LlamaNativeBridge.cancelGeneration()
        val prevGenJob = activeGenerationJob
        prevGenJob?.cancel()

        val myEpoch = generationEpoch.incrementAndGet()
        val capturedGhost = _isGhostMode.value
        val initialSessionId = _activeSessionId.value

        activeGenerationJob = viewModelScope.launch {
            if (prevGenJob != null && prevGenJob.isActive) {
                try {
                    prevGenJob.join()
                } catch (_: CancellationException) {
                }
            }
            if (generationEpoch.get() != myEpoch) return@launch

            val sessionId = if (capturedGhost) {
                -1L
            } else {
                val ensured = repository.createOrUpdateSession(
                    sessionId = initialSessionId,
                    title = text.safeTake(48),
                    isGhostMode = false
                )
                // V5: Do not hijack navigation if the user switched mode/session while suspending.
                if (generationEpoch.get() == myEpoch && !_isGhostMode.value) {
                    _activeSessionId.value = ensured
                }
                ensured
            }

            if (generationEpoch.get() != myEpoch) return@launch

            if (!skipUserMessageInsert) {
                val userMsg = ChatMessageEntity(
                    id = if (capturedGhost) nextGhostMessageId() else 0L,
                    sessionId = sessionId,
                    role = "user",
                    content = text
                )
                if (capturedGhost) {
                    _ghostMessages.value = _ghostMessages.value + userMsg
                } else {
                    val savedId = repository.saveMessage(userMsg, isGhostMode = false)
                    if (savedId > 0L) {
                        broker.embeddingQueue.enqueue(
                            EmbeddingJob(
                                sourceType = "MESSAGE",
                                sourceId = savedId,
                                sessionId = sessionId,
                                text = text,
                                isGhostMode = false
                            )
                        )
                    }
                }
            }

            val routeRes = broker.processVoiceOrTextCommand(
                pcm16kMono = null,
                textInput = text,
                isScreenContextQuery = forceScreenContextMode,
                isGhostMode = capturedGhost,
                autoExecuteTier1 = true
            )
            // V6: Never leak Ghost Mode transcripts/tool args into Tool Playground.
            if (!capturedGhost) {
                _lastPlaygroundResult.value = routeRes
            }
            if (generationEpoch.get() != myEpoch) return@launch

            when (val action = routeRes.routeAction) {
                is RouteAction.ExecuteImmediately -> {
                    val outcome = routeRes.executionOutcome
                    if (!outcome?.missingPermissionFixAction.isNullOrBlank()) {
                        _pendingPermissionFix.value = outcome?.missingPermissionFixAction
                    }
                    val toolMsg = ChatMessageEntity(
                        id = if (capturedGhost) nextGhostMessageId() else 0L,
                        sessionId = sessionId,
                        role = "tool",
                        content = outcome?.spokenSummary ?: "Executed ${action.tool.title}",
                        toolName = action.tool.name,
                        toolArgsJson = action.call.argumentsJson,
                        toolResultSummary = "${outcome?.title ?: action.tool.title} · via ${outcome?.executionPathUsed ?: "Direct API"}",
                        taskLogId = outcome?.logId,
                        canUndo = outcome?.isReversible == true && (outcome.logId > 0L)
                    )
                    if (capturedGhost) {
                        _ghostMessages.value = _ghostMessages.value + toolMsg
                    } else {
                        repository.saveMessage(toolMsg, isGhostMode = false)
                    }
                }

                is RouteAction.StartTier2Countdown -> {
                    startChatTier2Countdown(
                        sessionId = sessionId,
                        isGhostMode = capturedGhost,
                        transcript = text,
                        call = action.call,
                        seconds = action.countdownSeconds,
                        sttMs = routeRes.sttLatencyMs,
                        needleMs = routeRes.needleLatencyMs
                    )
                }

                is RouteAction.RequireUnlockForTier2 -> {
                    val lockedMsg = ChatMessageEntity(
                        id = if (capturedGhost) nextGhostMessageId() else 0L,
                        sessionId = sessionId,
                        role = "assistant",
                        content = "Please unlock your device first to run **${action.tool.title}**."
                    )
                    if (capturedGhost) {
                        _ghostMessages.value = _ghostMessages.value + lockedMsg
                    } else {
                        repository.saveMessage(lockedMsg, isGhostMode = false)
                    }
                }

                is RouteAction.RouteToReplyModel -> {
                    val historySnapshot = if (capturedGhost) {
                        _ghostMessages.value
                    } else {
                        repository.getMessagesSnapshot(sessionId)
                    }

                    // V3: Track streamed output strictly in coroutine-local vars so cancelled runs
                    // can never read or clear state belonging to a newer generation.
                    var localReply = ""
                    var localThink: String? = null
                    var localTps = 0f

                    _isStreaming.value = true
                    _streamingContent.value = ""
                    _streamingThink.value = null
                    _streamingTokensPerSec.value = 0f

                    try {
                        broker.streamReplyForQuery(
                            history = historySnapshot,
                            userPrompt = text,
                            screenContextSnippet = screenContextText,
                            isGhostMode = capturedGhost
                        ).collect { chunk ->
                            if (generationEpoch.get() != myEpoch) return@collect
                            localReply = chunk.accumulatedContent
                            localThink = chunk.accumulatedThinkContent
                            localTps = chunk.tokensPerSec
                            _isReplyWarmingUp.value = chunk.isWarmingUp
                            _streamingContent.value = localReply
                            _streamingThink.value = localThink
                            _streamingTokensPerSec.value = localTps
                            _thermalBanner.value = chunk.thermalWarning
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "Reply streaming failed", t)
                        if (localReply.isBlank()) {
                            localReply = "${LlamaNativeBridge.ERROR_PREFIX} ${t.message ?: t.javaClass.simpleName}"
                        }
                    } finally {
                        withContext(NonCancellable) {
                            persistStreamedReply(
                                epoch = myEpoch,
                                sessionId = sessionId,
                                ghost = capturedGhost,
                                finalReply = localReply,
                                finalThink = localThink,
                                finalTps = localTps
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun persistStreamedReply(
        epoch: Long,
        sessionId: Long,
        ghost: Boolean,
        finalReply: String,
        finalThink: String?,
        finalTps: Float
    ) {
        if (generationEpoch.get() == epoch) {
            _isStreaming.value = false
            _isReplyWarmingUp.value = false
        }

        // V29: Persist <think>-only replies instead of silently dropping them.
        if (finalReply.isBlank() && finalThink.isNullOrBlank()) return

        val assistantMsg = ChatMessageEntity(
            id = if (ghost) nextGhostMessageId() else 0L,
            sessionId = sessionId,
            role = "assistant",
            content = finalReply,
            thinkContent = finalThink,
            tokensPerSec = finalTps
        )
        if (ghost) {
            if (_isGhostMode.value && generationEpoch.get() == epoch) {
                _ghostMessages.value = _ghostMessages.value + assistantMsg
            }
        } else {
            val savedId = repository.saveMessage(assistantMsg, isGhostMode = false)
            if (savedId > 0L && finalReply.isNotBlank() && !finalReply.startsWith(LlamaNativeBridge.ERROR_PREFIX)) {
                broker.embeddingQueue.enqueue(
                    EmbeddingJob(
                        sourceType = "MESSAGE",
                        sourceId = savedId,
                        sessionId = sessionId,
                        text = finalReply,
                        isGhostMode = false
                    )
                )
            }
        }
    }

    private fun startChatTier2Countdown(
        sessionId: Long,
        isGhostMode: Boolean,
        transcript: String,
        call: ParsedToolCall,
        seconds: Int,
        sttMs: Long,
        needleMs: Long
    ) {
        tier2Job?.cancel()
        _pendingTier2Countdown.value = PendingChatTier2Countdown(
            sessionId = sessionId,
            isGhostMode = isGhostMode,
            transcript = transcript,
            call = call,
            remainingSeconds = seconds,
            sttMs = sttMs,
            needleMs = needleMs
        )
        tier2Job = viewModelScope.launch {
            var rem = seconds
            while (rem > 0) {
                delay(1000L)
                rem--
                _pendingTier2Countdown.value = _pendingTier2Countdown.value?.copy(
                    remainingSeconds = rem
                )
            }
            confirmPendingTier2Action()
        }
    }

    fun cancelPendingTier2Action() {
        tier2Job?.cancel()
        tier2Job = null
        _pendingTier2Countdown.value = null
    }

    fun confirmPendingTier2Action() {
        // V4 / V21: Always use the originating sessionId and Ghost flag captured when queued.
        val pending = _pendingTier2Countdown.value ?: return
        tier2Job?.cancel()
        tier2Job = null
        _pendingTier2Countdown.value = null

        viewModelScope.launch {
            if (broker.isDeviceKeyguardLocked()) {
                val lockedMsg = ChatMessageEntity(
                    id = if (pending.isGhostMode) nextGhostMessageId() else 0L,
                    sessionId = pending.sessionId,
                    role = "assistant",
                    content = "Device is locked. Unlock your phone to run **${pending.call.toolName.replace('_', ' ')}**."
                )
                if (pending.isGhostMode) {
                    if (_isGhostMode.value) _ghostMessages.value = _ghostMessages.value + lockedMsg
                } else if (pending.sessionId > 0L) {
                    repository.saveMessage(lockedMsg, isGhostMode = false)
                }
                return@launch
            }

            val outcome = broker.taskExecutor.executeToolCall(
                transcript = pending.transcript,
                call = pending.call,
                sttLatencyMs = pending.sttMs,
                needleLatencyMs = pending.needleMs,
                isGhostMode = pending.isGhostMode
            )
            if (!outcome.missingPermissionFixAction.isNullOrBlank()) {
                _pendingPermissionFix.value = outcome.missingPermissionFixAction
            }
            val toolMsg = ChatMessageEntity(
                id = if (pending.isGhostMode) nextGhostMessageId() else 0L,
                sessionId = pending.sessionId,
                role = "tool",
                content = outcome.spokenSummary,
                toolName = outcome.toolName,
                toolArgsJson = pending.call.argumentsJson,
                toolResultSummary = "${outcome.title} · via ${outcome.executionPathUsed}",
                taskLogId = outcome.logId,
                canUndo = outcome.isReversible && outcome.logId > 0L
            )
            if (pending.isGhostMode) {
                if (_isGhostMode.value) {
                    _ghostMessages.value = _ghostMessages.value + toolMsg
                }
            } else if (pending.sessionId > 0L) {
                repository.saveMessage(toolMsg, isGhostMode = false)
            }
        }
    }

    fun stopStreaming() {
        LlamaNativeBridge.cancelGeneration()
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        _isStreaming.value = false
        _isReplyWarmingUp.value = false
    }

    fun regenerateLastResponse() {
        // V11: Single-flight regeneration canceling active generation and awaiting stop.
        if (regenerateJob?.isActive == true) return
        val capturedGhost = _isGhostMode.value
        val capturedSessionId = _activeSessionId.value
        val snapshotMsgs = activeMessages.value
        val lastUser = snapshotMsgs.lastOrNull { it.role == "user" } ?: return

        LlamaNativeBridge.cancelGeneration()
        val prevGen = activeGenerationJob
        prevGen?.cancel()

        regenerateJob = viewModelScope.launch {
            if (prevGen != null && prevGen.isActive) {
                try {
                    prevGen.join()
                } catch (_: CancellationException) {
                }
            }
            // Bail out if user switched mode or session while waiting for previous stream.
            if (_isGhostMode.value != capturedGhost || _activeSessionId.value != capturedSessionId) {
                return@launch
            }
            val currentMsgs = if (capturedGhost) {
                _ghostMessages.value
            } else if (capturedSessionId != null && capturedSessionId > 0L) {
                repository.getMessagesSnapshot(capturedSessionId)
            } else {
                emptyList()
            }
            val lastMsg = currentMsgs.lastOrNull()
            if (lastMsg != null && lastMsg.role == "assistant") {
                if (capturedGhost) {
                    _ghostMessages.value = _ghostMessages.value.dropLast(1)
                } else {
                    repository.deleteMessage(lastMsg.id)
                }
            }
            sendUserMessage(lastUser.content, skipUserMessageInsert = true)
        }
    }

    fun startWhistleDictation(onTranscribed: (String) -> Unit) {
        if (_isDictating.value || dictationJob?.isActive == true) return
        dictationJob = viewModelScope.launch {
            val stt = SkySpeechToText(app)
            activeStt = stt
            _isDictating.value = true
            try {
                when (val outcome = stt.listenOnce(onRms = { _dictationRms.value = it })) {
                    is SttOutcome.Text -> {
                        if (outcome.text.isNotBlank()) onTranscribed(outcome.text)
                    }
                    SttOutcome.NoSpeech -> {
                        _chatNotice.value = "Didn't catch any speech. Try again."
                    }
                    is SttOutcome.Failure -> {
                        _chatNotice.value = outcome.message
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Dictation failed", t)
                _chatNotice.value = "Dictation failed: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                if (activeStt === stt) activeStt = null
                _isDictating.value = false
                _dictationRms.value = 0f
            }
        }
    }

    fun stopWhistleDictation() {
        activeStt?.cancel()
        activeStt = null
        dictationJob?.cancel()
        dictationJob = null
        _isDictating.value = false
        _dictationRms.value = 0f
    }

    fun undoTaskByLogId(logId: Long, messageToUpdate: ChatMessageEntity? = null) {
        viewModelScope.launch {
            // V7+U11: Use message's session scope (ghost if <= 0) and only mark undone on real success.
            val targetGhost = if (messageToUpdate != null) {
                messageToUpdate.sessionId <= 0L
            } else {
                _isGhostMode.value
            }
            val msg = broker.taskExecutor.undoExecutedTask(logId, isGhostMode = targetGhost)
            _chatNotice.value = msg
            val succeeded = msg.startsWith("Undid ") ||
                msg.startsWith("Restored ") ||
                msg.startsWith("Removed ") ||
                msg.startsWith("Marked ") ||
                msg.startsWith("Deleted ") ||
                msg == "Memory is already saved." ||
                msg == "This action has already been undone."
            if (succeeded && messageToUpdate != null) {
                if (targetGhost) {
                    _ghostMessages.value = _ghostMessages.value.map {
                        if (it.id == messageToUpdate.id) it.copy(isUndone = true) else it
                    }
                } else {
                    repository.updateMessage(
                        messageToUpdate.copy(isUndone = true),
                        isGhostMode = false
                    )
                }
            }
        }
    }

    fun launchToolShortcut(toolName: String) {
        broker.taskExecutor.launchShortcutAction(toolName)
    }

    // --- To-Dos & Notes ---
    fun addTodoItem(title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            repository.addTodo(clean)
        }
    }

    fun toggleTodoItem(todo: TodoItemEntity) {
        viewModelScope.launch {
            repository.setTodoCompleted(todo.id, !todo.isCompleted)
        }
    }

    fun deleteTodoItem(todoId: Long) {
        viewModelScope.launch {
            repository.deleteTodo(todoId)
        }
    }

    fun addQuickNote(title: String, body: String) {
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) return
        val cleanTitle = title.trim().ifBlank { cleanBody.safeTake(32) }
        viewModelScope.launch {
            val id = repository.addNote(cleanTitle, cleanBody)
            if (id > 0L) {
                // V18: Notes are persisted permanently regardless of Ghost Mode, so always index them.
                broker.embeddingQueue.enqueue(
                    EmbeddingJob(
                        sourceType = "NOTE",
                        sourceId = id,
                        sessionId = null,
                        text = cleanBody,
                        isGhostMode = false
                    )
                )
            }
        }
    }

    fun deleteNoteItem(noteId: Long) {
        broker.embeddingQueue.removeForSource("NOTE", noteId)
        viewModelScope.launch {
            repository.deleteNote(noteId)
        }
    }

    // --- Persistent Memories ---
    fun setMemoryFeatureEnabled(enabled: Boolean) {
        encryptedPrefs.updateSettings { it.copy(memoryEnabled = enabled) }
        LlamaNativeBridge.resetCache()
    }

    fun addMemory(content: String, category: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            val id = repository.addMemory(clean, category, source = "manual")
            if (id > 0L) {
                broker.embeddingQueue.enqueue(
                    EmbeddingJob(
                        sourceType = "MEMORY",
                        sourceId = id,
                        sessionId = null,
                        text = clean,
                        isGhostMode = false
                    )
                )
                LlamaNativeBridge.resetCache()
            }
        }
    }

    fun updateMemory(id: Long, content: String, category: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            repository.updateMemory(id, clean, category)
            // V19: Re-embed updated memory content when currently enabled.
            val current = memories.value.find { it.id == id }
            if (current == null || current.isEnabled) {
                broker.embeddingQueue.enqueue(
                    EmbeddingJob(
                        sourceType = "MEMORY",
                        sourceId = id,
                        sessionId = null,
                        text = clean,
                        isGhostMode = false
                    )
                )
            }
            LlamaNativeBridge.resetCache()
        }
    }

    fun toggleMemoryItem(id: Long, enabled: Boolean) {
        viewModelScope.launch {
            repository.setMemoryEnabled(id, enabled)
            if (enabled) {
                // V19: Re-embed memory when re-enabled.
                val item = memories.value.find { it.id == id }
                if (item != null && item.content.isNotBlank()) {
                    broker.embeddingQueue.enqueue(
                        EmbeddingJob(
                            sourceType = "MEMORY",
                            sourceId = id,
                            sessionId = null,
                            text = item.content,
                            isGhostMode = false
                        )
                    )
                }
            } else {
                broker.embeddingQueue.removeForSource("MEMORY", id)
            }
            LlamaNativeBridge.resetCache()
        }
    }

    fun deleteMemory(id: Long) {
        broker.embeddingQueue.removeForSource("MEMORY", id)
        viewModelScope.launch {
            repository.deleteMemory(id)
            LlamaNativeBridge.resetCache()
        }
    }

    fun clearAllMemories() {
        broker.embeddingQueue.removeForSourceType("MEMORY")
        viewModelScope.launch {
            repository.clearAllMemories()
            LlamaNativeBridge.resetCache()
        }
    }

    // --- Playground & M0 Native Spike ---
    fun runPlaygroundCommand(input: String, executeIfMatched: Boolean) {
        val clean = input.trim()
        if (clean.isEmpty()) return
        // V28: Serialize playground command executions.
        playgroundJob?.cancel()
        playgroundJob = viewModelScope.launch {
            try {
                val res = broker.processVoiceOrTextCommand(
                    pcm16kMono = null,
                    textInput = clean,
                    isScreenContextQuery = false,
                    isGhostMode = _isGhostMode.value,
                    autoExecuteTier1 = executeIfMatched
                )
                _lastPlaygroundResult.value = res
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Playground command failed", t)
            }
        }
    }

    suspend fun runM0NativeSpikeVerification(): M0NativeSpikeReport {
        val roleHeld = isAssistantRoleHeld(app)
        val report = broker.runM0NativeSpike(roleHeld)
        _m0SpikeReport.value = report
        return report
    }

    // --- Hugging Face Hub & Downloads ---
    fun searchHuggingFaceHub(query: String, isTaskSpeechTab: Boolean) {
        // S5+V15: Debounce and cancel superseded search requests; always reset spinner in finally.
        hubSearchJob?.cancel()
        hubSearchJob = viewModelScope.launch {
            delay(350L)
            _hubLoading.value = true
            _gatedRepoBanner.value = null
            _hubStatusMessage.value = null
            try {
                val token = withContext(Dispatchers.IO) {
                    encryptedPrefs.getHfToken().takeIf { it.isNotBlank() }
                }
                when (val res = hubClient.searchHubModels(query, isTaskSpeechTab, token)) {
                    is HubApiResult.Success -> _hubRepos.value = res.data
                    is HubApiResult.GatedRepoError -> {
                        _gatedRepoBanner.value = res.repoId to res.licenseUrl
                    }
                    is HubApiResult.NetworkError -> {
                        _hubStatusMessage.value = res.message
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Hub search failed", t)
                _hubStatusMessage.value = "Hub search failed: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                _hubLoading.value = false
            }
        }
    }

    fun loadRepoFiles(repoId: String) {
        if (repoId in _loadingRepoIds.value) return
        viewModelScope.launch {
            _loadingRepoIds.update { it + repoId }
            _gatedRepoBanner.value = null
            try {
                val token = withContext(Dispatchers.IO) {
                    encryptedPrefs.getHfToken().takeIf { it.isNotBlank() }
                }
                when (val res = hubClient.fetchRepoFiles(repoId, token)) {
                    is HubApiResult.Success -> {
                        _repoFilesMap.update { it + (repoId to res.data) }
                        if (res.data.isEmpty()) {
                            _hubStatusMessage.value = "No .gguf or .cact files found in $repoId"
                        }
                    }
                    is HubApiResult.GatedRepoError -> {
                        _gatedRepoBanner.value = res.repoId to res.licenseUrl
                    }
                    is HubApiResult.NetworkError -> {
                        _hubStatusMessage.value = res.message
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "loadRepoFiles failed for $repoId", t)
                _hubStatusMessage.value = "Failed to load files for $repoId"
            } finally {
                _loadingRepoIds.update { it - repoId }
            }
        }
    }

    fun downloadStarterPack(includeSmolLm2: Boolean = true) {
        if (!includeSmolLm2) {
            _hubStatusMessage.value = "No starter models selected."
            return
        }
        downloadManager.downloadStarterPack(true)
        _hubStatusMessage.value = "Starting SmolLM2 360M Instruct Q8_0 download…"
    }

    fun startModelDownload(repo: HubRepoItem, file: HubModelFile) {
        downloadManager.startOrResumeDownload(
            repoId = repo.repoId,
            displayName = repo.displayName,
            roleSlot = repo.roleSlot,
            file = file
        )
    }

    fun resumeDownloadTask(task: DownloadTaskEntity) {
        val slot = ModelRoleSlot.entries.find { it.id == task.roleSlot } ?: ModelRoleSlot.REPLY
        val file = HubModelFile(
            fileName = task.fileName,
            sizeBytes = task.totalBytes,
            sha256 = task.expectedSha256,
            quantization = ModelMetadataInspector.inferQuantizationFromName(task.fileName),
            downloadUrl = task.downloadUrl
        )
        downloadManager.startOrResumeDownload(
            repoId = task.repoId,
            displayName = task.displayName,
            roleSlot = slot,
            file = file
        )
    }

    private fun selectBestQuantFile(files: List<HubModelFile>): HubModelFile? {
        val singleFiles = files.filter { it.splitTotal == null }
        val pool = if (singleFiles.isNotEmpty()) singleFiles else return null
        val preference = listOf("Q4_K_M", "Q4_K_S", "Q5_K_M", "Q6_K", "Q8_0", "Q4_0")
        for (q in preference) {
            pool.firstOrNull { it.quantization.equals(q, ignoreCase = true) }?.let { return it }
        }
        return pool.firstOrNull {
            val u = it.quantization.uppercase(Locale.ROOT)
            u != "F16" && u != "F32" && u != "BF16"
        } ?: pool.firstOrNull()
    }

    fun fetchAndDownloadRepoUrl(repoUrlOrId: String) {
        // V8: Validate owner/repo format before calling HF API with Bearer token.
        val clean = HuggingFaceHubClient.parseOwnerRepo(repoUrlOrId)
        if (clean == null) {
            _hubStatusMessage.value = "Enter a valid Hugging Face repo (owner/repo or huggingface.co URL)."
            return
        }
        hubSearchJob?.cancel()
        viewModelScope.launch {
            _hubLoading.value = true
            _gatedRepoBanner.value = null
            try {
                val token = withContext(Dispatchers.IO) {
                    encryptedPrefs.getHfToken().takeIf { it.isNotBlank() }
                }
                when (val res = hubClient.fetchRepoFiles(clean, token)) {
                    is HubApiResult.Success -> {
                        _repoFilesMap.update { it + (clean to res.data) }
                        // V24: Prefer quantized single-file artifact over F16/split shards.
                        val primaryFile = selectBestQuantFile(res.data)
                        if (primaryFile != null) {
                            val slot = ModelMetadataInspector.inferRoleSlot(
                                primaryFile.fileName,
                                clean
                            )
                            downloadManager.startOrResumeDownload(
                                repoId = clean,
                                displayName = clean.substringAfterLast("/"),
                                roleSlot = slot,
                                file = primaryFile
                            )
                            _hubStatusMessage.value = "Starting ${primaryFile.fileName} (${primaryFile.quantization}) from $clean"
                        } else {
                            _hubStatusMessage.value = "No single-file .gguf or .cact model found in $clean"
                        }
                    }
                    is HubApiResult.GatedRepoError -> {
                        _gatedRepoBanner.value = res.repoId to res.licenseUrl
                    }
                    is HubApiResult.NetworkError -> {
                        _hubStatusMessage.value = res.message
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "fetchAndDownloadRepoUrl failed for $clean", t)
                _hubStatusMessage.value = "Failed to fetch $clean: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                _hubLoading.value = false
            }
        }
    }

    fun pauseDownload(taskId: String) = downloadManager.pauseDownload(taskId)

    fun cancelDownload(taskId: String) = downloadManager.cancelAndDeleteDownload(taskId)

    fun importLocalModelUri(uri: Uri, nameHint: String) {
        viewModelScope.launch {
            val res = downloadManager.importLocalModelUri(uri, nameHint)
            _hubStatusMessage.value = res.fold(
                onSuccess = { "Imported ${it.displayName} (${it.quantization})" },
                onFailure = { "Import failed: ${it.message}" }
            )
        }
    }

    fun setDefaultModel(model: InstalledModelEntity) {
        // V20: Do not silently coerce unknown roleSlot strings to REPLY.
        val slot = ModelRoleSlot.entries.find { it.id == model.roleSlot } ?: return
        viewModelScope.launch {
            if (slot == ModelRoleSlot.REPLY) {
                draftPrefillJob?.cancel()
                draftPrefillJob = null
                LlamaNativeBridge.cancelPrefillOnly()
                _isPrefillingDraft.value = false
                if (_isStreaming.value) {
                    stopStreaming()
                }
            }
            val updated = repository.setDefaultModelForRole(model.modelId, slot)
            if (updated) {
                if (slot == ModelRoleSlot.REPLY) {
                    LlamaNativeBridge.resetCache()
                } else {
                    broker.invalidateWarmState()
                }
            }
        }
    }

    fun deleteInstalledModel(model: InstalledModelEntity) {
        viewModelScope.launch {
            // V12: Cancel generation/prefill and unload active REPLY model BEFORE deleting its file.
            val isReplySlot = model.roleSlot == ModelRoleSlot.REPLY.id
            if (isReplySlot && model.isActiveDefault) {
                generationEpoch.incrementAndGet()
                draftPrefillJob?.cancel()
                draftPrefillJob = null
                LlamaNativeBridge.cancelPrefillOnly()
                _isPrefillingDraft.value = false
                LlamaNativeBridge.cancelGeneration()
                activeGenerationJob?.cancel()
                activeGenerationJob = null
                _isStreaming.value = false
                _isReplyWarmingUp.value = false
                LlamaNativeBridge.awaitUnloadModel()
            } else if (!isReplySlot && model.isActiveDefault) {
                broker.invalidateWarmState()
            }
            repository.deleteInstalledModel(model)
        }
    }

    // --- Hugging Face OAuth PKCE & Personal Access Token ---
    fun savePersonalAccessToken(token: String) {
        val myEpoch = tokenSaveEpoch.incrementAndGet()
        tokenSaveJob?.cancel()
        tokenSaveJob = viewModelScope.launch {
            val clean = token.trim()
            if (clean.isEmpty()) {
                withContext(Dispatchers.IO) { encryptedPrefs.clearHfToken() }
                return@launch
            }
            if (clean.any { it.code < 0x21 || it.code > 0x7E }) {
                _hubStatusMessage.value = "Token contains invalid whitespace or non-ASCII characters."
                return@launch
            }
            val whoAmI = hubClient.verifyTokenWhoAmI(clean)
            if (tokenSaveEpoch.get() != myEpoch) return@launch
            whoAmI.onSuccess { username ->
                val saved = withContext(Dispatchers.IO) {
                    encryptedPrefs.saveHfToken(clean, username)
                }
                _hubStatusMessage.value = if (saved && settings.value.hasHfToken) {
                    "Signed in to Hugging Face as @$username (Keystore encrypted)"
                } else {
                    "Could not encrypt Hugging Face token with Android Keystore."
                }
            }.onFailure { err ->
                val msg = err.message ?: "Token verification failed"
                // V9: Only fall back to saving locally on genuine offline IO failure, never HTTP 4xx/5xx.
                if (err is IOException && !msg.contains("HTTP ", ignoreCase = true)) {
                    val saved = withContext(Dispatchers.IO) {
                        encryptedPrefs.saveHfToken(clean, "")
                    }
                    _hubStatusMessage.value = if (saved && settings.value.hasHfToken) {
                        "Token saved locally (couldn't verify online: $msg)"
                    } else {
                        "Could not encrypt Hugging Face token with Android Keystore."
                    }
                } else {
                    _hubStatusMessage.value = "Hugging Face token rejected: $msg"
                }
            }
        }
    }

    fun buildOAuthAuthorizeIntentUrl(clientId: String): String? {
        val cid = clientId.trim()
        if (cid.isEmpty()) return null
        val pkce = hubClient.buildOAuthPkceRequest(cid)
        // V23: Persist PKCE verifier + clientId together and abort if Keystore encryption failed.
        if (!encryptedPrefs.savePkceVerifier(pkce.codeVerifier, pkce.state, cid)) {
            _hubStatusMessage.value = "Could not start OAuth: Android Keystore encryption unavailable."
            return null
        }
        encryptedPrefs.updateSettings { it.copy(hfOAuthClientId = cid) }
        return pkce.authorizeUrl
    }

    fun handleOAuthRedirectUri(uri: Uri) {
        // V10: Surface explicit OAuth error responses instead of silently dropping them.
        val oauthError = uri.getQueryParameter("error")
        if (!oauthError.isNullOrBlank()) {
            val desc = uri.getQueryParameter("error_description")
            _hubStatusMessage.value = if (!desc.isNullOrBlank()) {
                "OAuth sign-in failed: $oauthError ($desc)"
            } else {
                "OAuth sign-in failed: $oauthError"
            }
            return
        }
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        if (code.isNullOrBlank() || state.isNullOrBlank()) {
            _hubStatusMessage.value = "OAuth callback was missing code or state."
            return
        }
        viewModelScope.launch {
            // V10 + V13: Consume Keystore-encrypted PKCE session on Dispatchers.IO.
            val pkceSession = withContext(Dispatchers.IO) {
                encryptedPrefs.consumePkceSession(state)
            }
            if (pkceSession == null || pkceSession.verifier.isBlank()) {
                _hubStatusMessage.value = "OAuth session expired or could not be verified. Please try again."
                return@launch
            }
            val clientId = pkceSession.clientId.ifBlank { settings.value.hfOAuthClientId }
            if (clientId.isBlank()) {
                _hubStatusMessage.value = "OAuth client ID missing. Re-enter it in Model Hub."
                return@launch
            }
            val tokenRes = hubClient.exchangeAuthorizationCode(
                clientId = clientId,
                code = code,
                codeVerifier = pkceSession.verifier
            )
            tokenRes.onSuccess { accessToken ->
                savePersonalAccessToken(accessToken)
            }.onFailure { err ->
                _hubStatusMessage.value = "OAuth exchange failed: ${err.message}"
            }
        }
    }

    fun signOutHuggingFace() {
        tokenSaveEpoch.incrementAndGet()
        tokenSaveJob?.cancel()
        tokenSaveJob = null
        viewModelScope.launch(Dispatchers.IO) {
            encryptedPrefs.clearHfToken()
            withContext(Dispatchers.Main) {
                _hubStatusMessage.value = "Signed out of Hugging Face."
            }
        }
    }

    // --- Settings & Wipe All Data ---
    fun updateSettings(transform: (SkySettingsState) -> SkySettingsState) {
        // V22: Capture atomic before/after snapshot inside updateSettings lock.
        var before = settings.value
        val after = encryptedPrefs.updateSettings { current ->
            before = current
            transform(current)
        }
        if (before.promptPrefillWhileTyping && !after.promptPrefillWhileTyping) {
            draftPrefillJob?.cancel()
            draftPrefillJob = null
            LlamaNativeBridge.cancelPrefillOnly()
            _isPrefillingDraft.value = false
        }
        if (before.memoryEnabled != after.memoryEnabled || before.systemPrompt != after.systemPrompt) {
            LlamaNativeBridge.resetCache()
        }
        if (before.systemPrompt != after.systemPrompt || before.disabledTools != after.disabledTools) {
            broker.invalidateWarmState()
        }
    }

    fun wipeAllAppData() {
        // V2: Cancel every in-flight operation, await native unload, wipe all stores, reset all flows.
        tokenSaveEpoch.incrementAndGet()
        tokenSaveJob?.cancel()
        tokenSaveJob = null
        sessionSwitchEpoch.incrementAndGet()
        val jobsToJoin = cancelActiveChatWork(clearNotice = true)
        searchJob?.cancel()
        searchJob = null
        hubSearchJob?.cancel()
        hubSearchJob = null
        playgroundJob?.cancel()
        playgroundJob = null
        downloadManager.cancelAll()

        viewModelScope.launch {
            jobsToJoin.forEach { it.join() }
            LlamaNativeBridge.awaitUnloadModel()
            broker.embeddingQueue.clear()
            broker.invalidateWarmState()
            repository.wipeAllData()
            withContext(Dispatchers.IO) {
                encryptedPrefs.wipeAllPreferences()
            }
            _ghostMessages.value = emptyList()
            _activeSessionId.value = null
            _isGhostMode.value = false
            _semanticSearchResults.value = emptyList()
            _lastPlaygroundResult.value = null
            _thermalBanner.value = null
            _pendingPermissionFix.value = null
            _prefilledDraft.value = null
            _gatedRepoBanner.value = null
            _hubStatusMessage.value = null
            _repoFilesMap.value = emptyMap()
            _loadingRepoIds.value = emptySet()
            _hubLoading.value = false
            _m0SpikeReport.value = null
            _hubRepos.value = hubClient.curatedStarterAndRecommended
            backStack.clear()
            _currentDestination.value = SkyDestination.CHAT
            broker.ensureDefaultModelsBootstrapped()
        }
    }

    companion object {
        private const val TAG = "SkyAppViewModel"
        private const val MAX_BACKSTACK = 16

        fun isAssistantRoleHeld(context: Context): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val rm = context.getSystemService(RoleManager::class.java)
                    if (rm?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true) return true
                }
                // V25: Match exact package name via ComponentName instead of substring .contains().
                val secureAssist = Settings.Secure.getString(
                    context.contentResolver,
                    "assistant"
                ) ?: ""
                ComponentName.unflattenFromString(secureAssist)?.packageName == context.packageName
            } catch (_: Throwable) {
                false
            }
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            if (SkyAccessibilityService.isInstanceConnected()) return true
            return try {
                val enabledServices = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                // V25: Split colon-separated list and match exact package/component name.
                enabledServices.split(':').any { entry ->
                    ComponentName.unflattenFromString(entry)?.packageName == context.packageName
                }
            } catch (_: Throwable) {
                false
            }
        }

        fun factory(app: SkyApplication): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(SkyAppViewModel::class.java)) {
                        return SkyAppViewModel(app) as T
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
    }
}
