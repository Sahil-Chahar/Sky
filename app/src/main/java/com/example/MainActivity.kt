package com.example

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import com.example.assistant.SkyAssistActivity
import com.example.ui.SkyAppViewModel
import com.example.ui.SkyDestination
import com.example.ui.screens.AboutSkyScreen
import com.example.ui.screens.GuidedSetupWizardScreen
import com.example.ui.screens.HomeChatScreen
import com.example.ui.screens.MemoryScreen
import com.example.ui.screens.ModelHubScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SkyNavigationDrawerContent
import com.example.ui.screens.TasksScreen
import com.example.ui.screens.ToolPlaygroundScreen
import com.example.ui.theme.SkyAssistantTheme
import com.example.ui.theme.SkyThemeMode

class MainActivity : ComponentActivity() {

    private val viewModel: SkyAppViewModel by viewModels {
        SkyAppViewModel.factory(SkyApplication.from(this))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            val settings by viewModel.settings.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val isDark = when (settings.themeMode) {
                SkyThemeMode.LIGHT -> false
                SkyThemeMode.DARK -> true
                SkyThemeMode.SYSTEM -> systemDark
            }
            // I30+C13: Keep status/navigation bar icon contrast synced with in-app theme mode.
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }
            SkyAssistantTheme(
                preset = settings.themePreset,
                mode = settings.themeMode
            ) {
                SkyMainScaffold(
                    viewModel = viewModel,
                    onLaunchVoiceOverlay = {
                        try {
                            startActivity(Intent(this, SkyAssistActivity::class.java))
                        } catch (t: Throwable) {
                            Log.w(TAG, "Could not launch SkyAssistActivity", t)
                        }
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        // I11: Do not replay one-shot extras/OAuth callbacks when launched from Recents history.
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return

        // I23: Require ACTION_VIEW, case-insensitive scheme/host match, and valid params for OAuth.
        val data = intent.data
        if (intent.action == Intent.ACTION_VIEW &&
            data != null &&
            data.scheme.equals("com.sky.assistant", ignoreCase = true) &&
            data.host.equals("oauth-callback", ignoreCase = true)
        ) {
            intent.data = null
            setIntent(Intent(intent).apply { this.data = null })
            val hasParams = !data.getQueryParameter("code").isNullOrBlank() ||
                !data.getQueryParameter("error").isNullOrBlank()
            if (hasParams) {
                viewModel.navigateTo(SkyDestination.MODELS)
                viewModel.handleOAuthRedirectUri(data)
            }
            return
        }

        if (intent.action == "com.sky.assistant.ACTION_PRIVATE_CHAT") {
            intent.action = null
            setIntent(Intent(intent).apply { action = null })
            viewModel.startNewChat(ghost = true)
            return
        }

        // I1 + I10: Safely read initial_prompt and place it in the composer as a DRAFT instead of
        // auto-executing arbitrary tools from an exported Activity intent.
        val initialPrompt = try {
            intent.getStringExtra("initial_prompt")?.take(MAX_INITIAL_PROMPT_CHARS)
        } catch (t: Throwable) {
            Log.w(TAG, "Rejected malformed initial_prompt extra", t)
            null
        }
        if (!initialPrompt.isNullOrBlank()) {
            intent.removeExtra("initial_prompt")
            setIntent(Intent(intent).apply { removeExtra("initial_prompt") })
            viewModel.navigateTo(SkyDestination.CHAT)
            viewModel.setPrefilledDraft(initialPrompt)
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val MAX_INITIAL_PROMPT_CHARS = 4000
    }
}

@Composable
fun SkyMainScaffold(
    viewModel: SkyAppViewModel,
    onLaunchVoiceOverlay: () -> Unit
) {
    val settings by viewModel.settings.collectAsState()
    val destination by viewModel.currentDestination.collectAsState()
    val isGhostMode by viewModel.isGhostMode.collectAsState()
    val activeSessionId by viewModel.activeSessionId.collectAsState()
    val sessions by viewModel.sessions.collectAsState()
    val semanticResults by viewModel.semanticSearchResults.collectAsState()
    val memories by viewModel.memories.collectAsState()

    var isDrawerOpen by rememberSaveable { mutableStateOf(false) }

    val contentScale by animateFloatAsState(
        targetValue = if (isDrawerOpen) 0.95f else 1.0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "drawerContentScale"
    )

    // I21 + VA3: Handle drawer close first, then pop sub-screen back stack cleanly.
    BackHandler(enabled = isDrawerOpen || destination != SkyDestination.CHAT) {
        if (isDrawerOpen) {
            isDrawerOpen = false
        } else {
            viewModel.navigateBack()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scale(contentScale)
        ) {
            AnimatedContent(
                targetState = destination,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "skyDestinationTransition"
            ) { screen ->
                // I22: Collect screen-specific StateFlows inside each branch so streaming/progress ticks
                // do not recompose the entire root scaffold or unrelated screens.
                when (screen) {
                    SkyDestination.CHAT -> {
                        val messages by viewModel.activeMessages.collectAsState()
                        val installedModels by viewModel.installedModels.collectAsState()
                        val isStreaming by viewModel.isStreaming.collectAsState()
                        val streamingContent by viewModel.streamingContent.collectAsState()
                        val streamingThink by viewModel.streamingThink.collectAsState()
                        val streamingTps by viewModel.streamingTokensPerSec.collectAsState()
                        val isReplyWarmingUp by viewModel.isReplyWarmingUp.collectAsState()
                        val isPrefillingDraft by viewModel.isPrefillingDraft.collectAsState()
                        val thermalBanner by viewModel.thermalBanner.collectAsState()
                        val chatNotice by viewModel.chatNotice.collectAsState()
                        val pendingPermissionFix by viewModel.pendingPermissionFix.collectAsState()
                        val isDictating by viewModel.isDictating.collectAsState()
                        val dictationRms by viewModel.dictationRms.collectAsState()
                        val prefilledDraft by viewModel.prefilledDraft.collectAsState()
                        val pendingTier2Countdown by viewModel.pendingTier2Countdown.collectAsState()

                        HomeChatScreen(
                            messages = messages,
                            installedModels = installedModels,
                            isGhostMode = isGhostMode,
                            isStreaming = isStreaming,
                            streamingContent = streamingContent,
                            streamingThink = streamingThink,
                            streamingTokensPerSec = streamingTps,
                            isReplyWarmingUp = isReplyWarmingUp,
                            isPrefillingDraft = isPrefillingDraft,
                            prefillEnabled = settings.promptPrefillWhileTyping,
                            thermalBanner = thermalBanner,
                            chatNotice = chatNotice,
                            pendingPermissionFix = pendingPermissionFix,
                            isDictating = isDictating,
                            dictationRms = dictationRms,
                            pendingTier2Countdown = pendingTier2Countdown,
                            setupWizardCompleted = settings.setupWizardCompleted,
                            activeSessionId = activeSessionId,
                            prefilledDraft = prefilledDraft,
                            onConsumePrefilledDraft = { viewModel.consumePrefilledDraft() },
                            onOpenDrawer = { isDrawerOpen = true },
                            onToggleGhostMode = { viewModel.toggleGhostMode() },
                            onTogglePrefill = { viewModel.togglePromptPrefillWhileTyping() },
                            onDraftChanged = { viewModel.onDraftPromptChanged(it) },
                            onSendMessage = { viewModel.sendUserMessage(it) },
                            onStopStreaming = { viewModel.stopStreaming() },
                            onRegenerateLast = { viewModel.regenerateLastResponse() },
                            onStartDictation = { cb -> viewModel.startWhistleDictation(cb) },
                            onStopDictation = { viewModel.stopWhistleDictation() },
                            onDictationNotice = { viewModel.showChatNotice(it) },
                            onDismissNotice = { viewModel.clearChatNotice() },
                            onDismissPermissionFix = { viewModel.clearPendingPermissionFix() },
                            onLaunchVoiceOverlay = onLaunchVoiceOverlay,
                            onSwitchActiveReplyModel = { viewModel.setDefaultModel(it) },
                            onOpenModelHub = { viewModel.navigateTo(SkyDestination.MODELS) },
                            onOpenSetupWizard = { viewModel.navigateTo(SkyDestination.SETUP_WIZARD) },
                            onOpenMemory = { viewModel.navigateTo(SkyDestination.MEMORY) },
                            onUndoTask = { logId, msg -> viewModel.undoTaskByLogId(logId, msg) },
                            onConfirmTier2 = { viewModel.confirmPendingTier2Action() },
                            onCancelTier2 = { viewModel.cancelPendingTier2Action() },
                            onLaunchToolShortcut = { viewModel.launchToolShortcut(it) }
                        )
                    }

                    SkyDestination.TASKS -> {
                        val todos by viewModel.todos.collectAsState()
                        val notes by viewModel.notes.collectAsState()
                        val taskLogs by viewModel.taskLogs.collectAsState()
                        val m0Report by viewModel.m0SpikeReport.collectAsState()
                        val chatNotice by viewModel.chatNotice.collectAsState()
                        TasksScreen(
                            todos = todos,
                            notes = notes,
                            taskLogs = taskLogs,
                            m0Report = m0Report,
                            statusNotice = chatNotice,
                            onDismissNotice = { viewModel.clearChatNotice() },
                            onOpenDrawer = { isDrawerOpen = true },
                            onNavigateBackToChat = { viewModel.navigateTo(SkyDestination.CHAT) },
                            onAddTodo = { viewModel.addTodoItem(it) },
                            onToggleTodo = { viewModel.toggleTodoItem(it) },
                            onDeleteTodo = { viewModel.deleteTodoItem(it) },
                            onAddNote = { title, body -> viewModel.addQuickNote(title, body) },
                            onDeleteNote = { viewModel.deleteNoteItem(it) },
                            onUndoTaskLog = { viewModel.undoTaskByLogId(it) },
                            onOpenPlayground = { viewModel.navigateTo(SkyDestination.PLAYGROUND) },
                            onReRunM0Spike = { viewModel.runM0NativeSpikeVerification() }
                        )
                    }

                    SkyDestination.MEMORY -> MemoryScreen(
                        memories = memories,
                        memoryEnabled = settings.memoryEnabled,
                        onOpenDrawer = { isDrawerOpen = true },
                        onNavigateBackToChat = { viewModel.navigateTo(SkyDestination.CHAT) },
                        onToggleMemoryFeature = { viewModel.setMemoryFeatureEnabled(it) },
                        onAddMemory = { content, cat -> viewModel.addMemory(content, cat) },
                        onUpdateMemory = { id, content, cat -> viewModel.updateMemory(id, content, cat) },
                        onToggleMemoryItem = { id, enabled -> viewModel.toggleMemoryItem(id, enabled) },
                        onDeleteMemory = { viewModel.deleteMemory(it) },
                        onClearAllMemories = { viewModel.clearAllMemories() }
                    )

                    SkyDestination.MODELS -> {
                        val hubRepos by viewModel.hubRepos.collectAsState()
                        val repoFilesMap by viewModel.repoFilesMap.collectAsState()
                        val loadingRepoIds by viewModel.loadingRepoIds.collectAsState()
                        val hubLoading by viewModel.hubLoading.collectAsState()
                        val installedModels by viewModel.installedModels.collectAsState()
                        val downloadTasks by viewModel.downloadTasks.collectAsState()
                        val gatedRepoBanner by viewModel.gatedRepoBanner.collectAsState()
                        val hubStatusMessage by viewModel.hubStatusMessage.collectAsState()

                        ModelHubScreen(
                            settings = settings,
                            hubRepos = hubRepos,
                            repoFilesMap = repoFilesMap,
                            loadingRepoIds = loadingRepoIds,
                            hubLoading = hubLoading,
                            installedModels = installedModels,
                            downloadTasks = downloadTasks,
                            gatedRepoBanner = gatedRepoBanner,
                            hubStatusMessage = hubStatusMessage,
                            onDismissStatus = { viewModel.clearHubStatusMessage() },
                            onOpenDrawer = { isDrawerOpen = true },
                            onNavigateBackToChat = { viewModel.navigateTo(SkyDestination.CHAT) },
                            onSearchHub = { q, isTask -> viewModel.searchHuggingFaceHub(q, isTask) },
                            onLoadRepoFiles = { viewModel.loadRepoFiles(it) },
                            onDownloadStarterPack = { viewModel.downloadStarterPack(true) },
                            onStartDownload = { repo, file -> viewModel.startModelDownload(repo, file) },
                            onResumeTask = { task -> viewModel.resumeDownloadTask(task) },
                            onFetchRepoUrl = { viewModel.fetchAndDownloadRepoUrl(it) },
                            onPauseDownload = { viewModel.pauseDownload(it) },
                            onCancelDownload = { viewModel.cancelDownload(it) },
                            onImportLocalUri = { uri, hint -> viewModel.importLocalModelUri(uri, hint) },
                            onSetDefaultModel = { viewModel.setDefaultModel(it) },
                            onDeleteInstalledModel = { viewModel.deleteInstalledModel(it) },
                            onSaveHfToken = { viewModel.savePersonalAccessToken(it) },
                            onBuildOAuthUrl = { viewModel.buildOAuthAuthorizeIntentUrl(it) },
                            onSignOutHf = { viewModel.signOutHuggingFace() }
                        )
                    }

                    SkyDestination.SETTINGS -> {
                        val installedModels by viewModel.installedModels.collectAsState()
                        SettingsScreen(
                            settings = settings,
                            installedModels = installedModels,
                            onOpenDrawer = { isDrawerOpen = true },
                            onNavigateBackToChat = { viewModel.navigateTo(SkyDestination.CHAT) },
                            onUpdateSettings = { viewModel.updateSettings(it) },
                            onSelectDefaultModel = { viewModel.setDefaultModel(it) },
                            onOpenModelHub = { viewModel.navigateTo(SkyDestination.MODELS) },
                            onOpenMemory = { viewModel.navigateTo(SkyDestination.MEMORY) },
                            onOpenSetupWizard = { viewModel.navigateTo(SkyDestination.SETUP_WIZARD) },
                            onOpenPlayground = { viewModel.navigateTo(SkyDestination.PLAYGROUND) },
                            onWipeAllData = { viewModel.wipeAllAppData() }
                        )
                    }

                    SkyDestination.SETUP_WIZARD -> GuidedSetupWizardScreen(
                        onBack = { viewModel.navigateBack() },
                        onMarkCompleted = {
                            viewModel.updateSettings { it.copy(setupWizardCompleted = true) }
                            viewModel.navigateBack()
                        }
                    )

                    SkyDestination.PLAYGROUND -> {
                        val lastPlaygroundResult by viewModel.lastPlaygroundResult.collectAsState()
                        ToolPlaygroundScreen(
                            lastResult = lastPlaygroundResult,
                            onBack = { viewModel.navigateBack() },
                            onRunCommand = { input, exec -> viewModel.runPlaygroundCommand(input, exec) }
                        )
                    }

                    SkyDestination.ABOUT -> AboutSkyScreen(
                        onBack = { viewModel.navigateBack() }
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = isDrawerOpen,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.42f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        isDrawerOpen = false
                    }
            )
        }

        AnimatedVisibility(
            visible = isDrawerOpen,
            enter = slideInHorizontally { -it } + fadeIn(),
            exit = slideOutHorizontally { -it } + fadeOut()
        ) {
            SkyNavigationDrawerContent(
                currentDestination = destination,
                sessions = sessions,
                activeSessionId = activeSessionId,
                semanticResults = semanticResults,
                memoryCount = memories.size,
                onNavigate = { dest ->
                    isDrawerOpen = false
                    viewModel.navigateTo(dest)
                },
                onSelectSession = { sid ->
                    isDrawerOpen = false
                    viewModel.selectSession(sid)
                },
                onNewChat = {
                    isDrawerOpen = false
                    viewModel.startNewChat(ghost = false)
                },
                onTogglePinSession = { viewModel.togglePinSession(it) },
                onRenameSession = { id, title -> viewModel.renameSession(id, title) },
                onDeleteSession = { viewModel.deleteSession(it) },
                onSemanticSearch = { viewModel.performSemanticSearch(it) },
                onClearSemanticSearch = { viewModel.clearSemanticSearch() },
                onLaunchVoiceOverlay = {
                    isDrawerOpen = false
                    onLaunchVoiceOverlay()
                }
            )
        }
    }
}
