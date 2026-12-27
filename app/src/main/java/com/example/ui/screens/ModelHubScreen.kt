package com.example.ui.screens

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.DownloadTaskEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.SkySettingsState
import com.example.hub.HubModelFile
import com.example.hub.HubRepoItem
import com.example.hub.ModelMetadataInspector
import com.example.hub.RamFitBadge
import com.example.ui.components.NeuSurface
import com.example.ui.theme.SkyTheme
import java.util.Locale

@Composable
fun ModelHubScreen(
    settings: SkySettingsState,
    hubRepos: List<HubRepoItem>,
    repoFilesMap: Map<String, List<HubModelFile>>,
    loadingRepoIds: Set<String>,
    hubLoading: Boolean = false,
    installedModels: List<InstalledModelEntity>,
    downloadTasks: List<DownloadTaskEntity>,
    gatedRepoBanner: Pair<String, String>?,
    hubStatusMessage: String?,
    onDismissStatus: () -> Unit = {},
    onOpenDrawer: () -> Unit,
    onNavigateBackToChat: () -> Unit,
    onSearchHub: (String, Boolean) -> Unit,
    onLoadRepoFiles: (String) -> Unit,
    onDownloadStarterPack: () -> Unit,
    onStartDownload: (HubRepoItem, HubModelFile) -> Unit,
    onResumeTask: ((DownloadTaskEntity) -> Unit)? = null,
    onFetchRepoUrl: (String) -> Unit,
    onPauseDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onImportLocalUri: (Uri, String) -> Unit,
    onSetDefaultModel: (InstalledModelEntity) -> Unit,
    onDeleteInstalledModel: (InstalledModelEntity) -> Unit,
    onSaveHfToken: (String) -> Unit,
    onBuildOAuthUrl: (String) -> String?,
    onSignOutHf: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val spec = SkyTheme.spec

    // S11: Use rememberSaveable for non-secret Hub state; keep tokenPasteInput strictly in memory (S2).
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var replySearchQuery by rememberSaveable { mutableStateOf("") }
    var taskSearchQuery by rememberSaveable { mutableStateOf("") }
    var repoUrlInput by rememberSaveable { mutableStateOf("") }
    var showAuthCard by rememberSaveable { mutableStateOf(false) }
    var tokenPasteInput by remember { mutableStateOf("") }
    var oauthClientIdInput by rememberSaveable(settings.hfOAuthClientId) {
        mutableStateOf(settings.hfOAuthClientId)
    }
    var pendingDeleteModelId by rememberSaveable { mutableStateOf<String?>(null) }

    val activeSearchQuery = if (selectedTab == 1) taskSearchQuery else replySearchQuery

    // S2 + S11: Clear pasted token once sign-in succeeds or auth card closes.
    LaunchedEffect(settings.hasHfToken, showAuthCard) {
        if (settings.hasHfToken || !showAuthCard) {
            tokenPasteInput = ""
        }
    }

    // S8: Read total device RAM once outside LazyColumn item composition (zero per-row Binder IPC).
    val totalRamBytes = remember(context) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem
        } catch (_: Throwable) {
            0L
        }
    }

    val starterInstalled = remember(installedModels) {
        installedModels.any {
            it.repoId.startsWith("HuggingFaceTB/SmolLM2-360M", ignoreCase = true)
        }
    }

    val safLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val resolvedName = resolveSafDisplayName(context, uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: ""
            val lower = resolvedName.lowercase(Locale.ROOT)
            if (resolvedName.isBlank() || (!lower.endsWith(".gguf") && !lower.endsWith(".cact"))) {
                Toast.makeText(context, "Select a .gguf or .cact model file.", Toast.LENGTH_LONG).show()
                return@rememberLauncherForActivityResult
            }
            onImportLocalUri(uri, resolvedName)
        }
    }

    BackHandler {
        onNavigateBackToChat()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(spec.bg)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding() // VA2
    ) {
        // Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NeuSurface(
                depth = 1,
                shape = CircleShape,
                cornerRadiusDp = 24.dp,
                onClick = onOpenDrawer,
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Menu,
                    contentDescription = "Open navigation drawer",
                    tint = spec.primaryText
                )
            }

            Text(
                text = "Model Hub",
                style = MaterialTheme.typography.titleLarge,
                color = spec.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NeuSurface(
                    depth = if (showAuthCard) -1 else 1,
                    shape = CircleShape,
                    cornerRadiusDp = 24.dp,
                    onClick = {
                        val next = !showAuthCard
                        showAuthCard = next
                        // S2: Wipe pasted token when hiding the auth card.
                        if (!next) tokenPasteInput = ""
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("hub_auth_toggle_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = "Hugging Face Account Sign-In",
                        tint = if (settings.hasHfToken) spec.successFill else spec.primaryText
                    )
                }

                NeuSurface(
                    depth = 1,
                    shape = CircleShape,
                    cornerRadiusDp = 24.dp,
                    onClick = {
                        // S6: Guard against devices without a document picker.
                        try {
                            safLauncher.launch(arrayOf("*/*"))
                        } catch (t: Throwable) {
                            Toast.makeText(
                                context,
                                "No file picker available on this device.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("hub_import_saf_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = "Import local .gguf or .cact file via SAF",
                        tint = spec.accentText
                    )
                }
            }
        }

        // S10: Sticky dismissible status banner pinned below top bar so it's always visible.
        if (!hubStatusMessage.isNullOrBlank()) {
            NeuSurface(
                depth = 1,
                shape = RoundedCornerShape(16.dp),
                cornerRadiusDp = 16.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = hubStatusMessage,
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.accentText,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 10.dp)
                    )
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { onDismissStatus() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss status message",
                            tint = spec.mutedText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. One-Tap Starter Pack Card (SmolLM2 360M Q8_0)
            item(key = "starter_pack_card") {
                NeuSurface(
                    depth = 2,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("hub_starter_pack_card")
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "One-Tap Starter Pack (Ungated)",
                            style = MaterialTheme.typography.titleMedium,
                            color = spec.primaryText
                        )
                        Text(
                            text = "Downloads SmolLM2 360M Instruct Q8_0 (~368 MiB) for fast on-device chat replies. Needle 3 and Whistle engines are bootstrapped locally.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = spec.mutedText
                        )
                        NeuSurface(
                            depth = if (starterInstalled) -1 else 1,
                            accentFill = !starterInstalled,
                            shape = CircleShape,
                            cornerRadiusDp = 22.dp,
                            contentAlignment = Alignment.Center,
                            onClick = onDownloadStarterPack,
                            modifier = Modifier.testTag("hub_download_starter_pack_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (starterInstalled) Icons.Rounded.CheckCircle else Icons.Rounded.CloudDownload,
                                    contentDescription = null,
                                    tint = if (starterInstalled) spec.successText else spec.onAccentText,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (starterInstalled) "Installed (Tap to Re-download)" else "Download Starter Pack",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (starterInstalled) spec.successText else spec.onAccentText,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // 2. Hugging Face Dual Auth Card
            if (showAuthCard) {
                item(key = "hf_auth_card") {
                    NeuSurface(
                        depth = 1,
                        shape = RoundedCornerShape(22.dp),
                        cornerRadiusDp = 22.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hub_auth_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = if (settings.hasHfToken) {
                                    "Signed In to Hugging Face (@${settings.hfUsername.ifBlank { "user" }})"
                                } else {
                                    "Hugging Face Sign-In (OAuth PKCE or Access Token)"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = spec.primaryText
                            )
                            Text(
                                text = "Tokens are encrypted with AES-GCM in the Android Keystore and never logged.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = spec.mutedText
                            )

                            // S2: Password-masked token input with autocorrect disabled.
                            NeuSurface(
                                depth = -1,
                                shape = RoundedCornerShape(16.dp),
                                cornerRadiusDp = 16.dp,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                BasicTextField(
                                    value = tokenPasteInput,
                                    onValueChange = { tokenPasteInput = it },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        autoCorrectEnabled = false
                                    ),
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = spec.primaryText),
                                    cursorBrush = SolidColor(spec.accent),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp)
                                        .testTag("hub_token_paste_input"),
                                    decorationBox = { inner ->
                                        if (tokenPasteInput.isEmpty()) {
                                            Text(
                                                text = "Paste hf_... Personal Access Token",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = spec.mutedText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        inner()
                                    }
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                NeuSurface(
                                    depth = 1,
                                    shape = CircleShape,
                                    cornerRadiusDp = 20.dp,
                                    onClick = {
                                        safeOpenUrl(context, "https://huggingface.co/settings/tokens")
                                    },
                                    modifier = Modifier.weight(1f),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Open HF Tokens",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.accentText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                    )
                                }

                                NeuSurface(
                                    depth = 1,
                                    accentFill = true,
                                    enabled = tokenPasteInput.isNotBlank(),
                                    shape = CircleShape,
                                    cornerRadiusDp = 20.dp,
                                    onClick = {
                                        val clean = tokenPasteInput.trim()
                                        if (clean.isNotEmpty()) {
                                            onSaveHfToken(clean)
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("hub_save_token_button"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Save Token",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.onAccentText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
                                    )
                                }
                            }

                            Text(
                                text = "OAuth 2.0 + PKCE (Redirect: com.sky.assistant://oauth-callback)",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.mutedText
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                NeuSurface(
                                    depth = -1,
                                    shape = RoundedCornerShape(14.dp),
                                    cornerRadiusDp = 14.dp,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    BasicTextField(
                                        value = oauthClientIdInput,
                                        onValueChange = { oauthClientIdInput = it },
                                        singleLine = true,
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = spec.primaryText),
                                        cursorBrush = SolidColor(spec.accent),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp),
                                        decorationBox = { inner ->
                                            if (oauthClientIdInput.isEmpty()) {
                                                Text(
                                                    text = "OAuth Client ID",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = spec.mutedText,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            inner()
                                        }
                                    )
                                }
                                NeuSurface(
                                    depth = 1,
                                    enabled = oauthClientIdInput.isNotBlank(),
                                    shape = CircleShape,
                                    cornerRadiusDp = 20.dp,
                                    contentAlignment = Alignment.Center,
                                    onClick = {
                                        val url = onBuildOAuthUrl(oauthClientIdInput)
                                        if (url != null) {
                                            safeOpenUrl(context, url)
                                        }
                                    }
                                ) {
                                    Text(
                                        text = "OAuth Sign-In",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.accentText,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                    )
                                }
                            }

                            if (settings.hasHfToken) {
                                // S9: Minimum 48dp touch height for sign-out button.
                                Box(
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clickable { onSignOutHf() }
                                        .padding(horizontal = 4.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = "Sign out & remove Keystore token",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.errorText
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Gated Repo 401/403 License Banner
            if (gatedRepoBanner != null) {
                item(key = "gated_banner") {
                    val (repoId, licenseUrl) = gatedRepoBanner
                    NeuSurface(
                        depth = 1,
                        shape = RoundedCornerShape(18.dp),
                        cornerRadiusDp = 18.dp,
                        onClick = { safeOpenUrl(context, licenseUrl) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hub_gated_license_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.LockOpen,
                                contentDescription = null,
                                tint = spec.warningFill
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Gated Repository: $repoId",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = spec.warningText
                                )
                                Text(
                                    text = "Tap to accept the model license on Hugging Face, then retry.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.primaryText
                                )
                            }
                        }
                    }
                }
            }

            // 4. Active Downloads with Progress Rings
            if (downloadTasks.isNotEmpty()) {
                item(key = "active_downloads_header") {
                    Text(
                        text = "Downloads",
                        style = MaterialTheme.typography.labelLarge,
                        color = spec.mutedText
                    )
                }
                items(downloadTasks, key = { it.taskId }) { task ->
                    DownloadTaskRow(
                        task = task,
                        onPause = { onPauseDownload(task.taskId) },
                        onResume = {
                            // S4: Preserve persisted roleSlot via onResumeTask.
                            if (onResumeTask != null) {
                                onResumeTask(task)
                            } else {
                                val slot = ModelRoleSlot.entries.find { it.id == task.roleSlot }
                                    ?: ModelMetadataInspector.inferRoleSlot(task.fileName, task.repoId)
                                onStartDownload(
                                    HubRepoItem(
                                        repoId = task.repoId,
                                        displayName = task.displayName,
                                        author = task.repoId.substringBefore("/"),
                                        downloads = 0,
                                        likes = 0,
                                        isGated = false,
                                        roleSlot = slot,
                                        summary = ""
                                    ),
                                    HubModelFile(
                                        fileName = task.fileName,
                                        sizeBytes = task.totalBytes,
                                        sha256 = task.expectedSha256,
                                        quantization = ModelMetadataInspector.inferQuantizationFromName(task.fileName),
                                        downloadUrl = task.downloadUrl
                                    )
                                )
                            }
                        },
                        onCancel = { onCancelDownload(task.taskId) }
                    )
                }
            }

            // 5. Tabs: Reply | Task / STT | Library
            item(key = "hub_tabs") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "Reply",
                        "Task / STT",
                        "Library (${installedModels.size})"
                    ).forEachIndexed { idx, title ->
                        val selected = selectedTab == idx
                        NeuSurface(
                            depth = if (selected) -1 else 1,
                            pressed = selected,
                            shape = CircleShape,
                            cornerRadiusDp = 20.dp,
                            onClick = {
                                selectedTab = idx
                                if (idx < 2) {
                                    val q = if (idx == 1) taskSearchQuery else replySearchQuery
                                    onSearchHub(q, idx == 1)
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("hub_tab_$idx"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) spec.accentText else spec.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp)
                            )
                        }
                    }
                }
            }

            if (selectedTab < 2) {
                item(key = "hub_search_bar") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NeuSurface(
                            depth = -1,
                            shape = CircleShape,
                            cornerRadiusDp = 22.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = "Search Hugging Face Hub",
                                    tint = spec.mutedText,
                                    modifier = Modifier.size(18.dp)
                                )
                                BasicTextField(
                                    value = activeSearchQuery,
                                    onValueChange = { q ->
                                        if (selectedTab == 1) taskSearchQuery = q else replySearchQuery = q
                                        onSearchHub(q, selectedTab == 1)
                                    },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = spec.primaryText),
                                    cursorBrush = SolidColor(spec.accent),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("hub_search_input"),
                                    decorationBox = { inner ->
                                        if (activeSearchQuery.isEmpty()) {
                                            Text(
                                                text = if (selectedTab == 0) {
                                                    "Search GGUF models (SmolLM2, Qwen, Llama)…"
                                                } else {
                                                    "Search Cactus .cact models (Needle, Whistle)…"
                                                },
                                                style = MaterialTheme.typography.bodyLarge,
                                                color = spec.mutedText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        inner()
                                    }
                                )
                                // S5+VA4: Inline loading spinner while searching Hugging Face.
                                if (hubLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = spec.accentText
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            NeuSurface(
                                depth = -1,
                                shape = RoundedCornerShape(16.dp),
                                cornerRadiusDp = 16.dp,
                                modifier = Modifier.weight(1f)
                            ) {
                                BasicTextField(
                                    value = repoUrlInput,
                                    onValueChange = { repoUrlInput = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = spec.primaryText),
                                    cursorBrush = SolidColor(spec.accent),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    decorationBox = { inner ->
                                        if (repoUrlInput.isEmpty()) {
                                            Text(
                                                text = "Or paste Hugging Face repo URL / ID…",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = spec.mutedText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        inner()
                                    }
                                )
                            }
                            NeuSurface(
                                depth = 1,
                                enabled = repoUrlInput.isNotBlank() && !hubLoading,
                                shape = CircleShape,
                                cornerRadiusDp = 20.dp,
                                contentAlignment = Alignment.Center,
                                onClick = {
                                    val clean = repoUrlInput.trim()
                                    if (clean.isNotEmpty()) {
                                        onFetchRepoUrl(clean)
                                    }
                                }
                            ) {
                                Text(
                                    text = "Fetch",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.accentText,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                )
                            }
                        }
                    }
                }

                // S14: Deduplicate repoId before LazyColumn keyed items.
                val visibleRepos = remember(hubRepos, selectedTab) {
                    hubRepos.filter { repo ->
                        if (selectedTab == 1) repo.roleSlot != ModelRoleSlot.REPLY
                        else repo.roleSlot == ModelRoleSlot.REPLY
                    }.distinctBy { it.repoId }
                }

                if (visibleRepos.isEmpty() && !hubLoading) {
                    item(key = "empty_hub_repos") {
                        Text(
                            text = "No matching repositories loaded yet. Try searching above or paste a Hugging Face repo ID.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = spec.mutedText,
                            modifier = Modifier.padding(vertical = 20.dp)
                        )
                    }
                }

                items(visibleRepos, key = { it.repoId }) { repo ->
                    val recommendedFile = repo.recommendedFile
                    val loadedFiles = repoFilesMap[repo.repoId]
                    val isLoadingFiles = repo.repoId in loadingRepoIds
                    val ramFit = remember(recommendedFile?.sizeBytes, totalRamBytes) {
                        val size = recommendedFile?.sizeBytes ?: 0L
                        if (size > 0L && totalRamBytes > 0L) {
                            ModelMetadataInspector.evaluateRamFitForTotalBytes(totalRamBytes, size)
                        } else null
                    }
                    val recInstalled = remember(installedModels, repo.repoId, recommendedFile?.fileName) {
                        recommendedFile != null && installedModels.any {
                            it.repoId == repo.repoId && it.fileName == recommendedFile.fileName
                        }
                    }

                    NeuSurface(
                        depth = 1,
                        useCachedShadowForList = true,
                        shape = RoundedCornerShape(22.dp),
                        cornerRadiusDp = 22.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = repo.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = spec.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = repo.repoId,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.mutedText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                if (ramFit != null) {
                                    val badgeColor = when (ramFit) {
                                        RamFitBadge.FITS -> spec.successText
                                        RamFitBadge.TIGHT -> spec.warningText
                                        RamFitBadge.TOO_BIG -> spec.errorText
                                    }
                                    NeuSurface(
                                        depth = -1,
                                        useCachedShadowForList = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 14.dp,
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "RAM: ${ramFit.label}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = badgeColor,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                } else if (repo.isGated) {
                                    NeuSurface(
                                        depth = -1,
                                        useCachedShadowForList = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 14.dp,
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "Gated",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = spec.warningText,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }

                            if (repo.summary.isNotBlank()) {
                                Text(
                                    text = repo.summary,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.mutedText
                                )
                            }

                            if (recommendedFile != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "${recommendedFile.quantization} · ${formatSizeMb(recommendedFile.sizeBytes)}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.accentText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    NeuSurface(
                                        depth = if (recInstalled) -1 else 1,
                                        useCachedShadowForList = true,
                                        accentFill = !recInstalled,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = { onStartDownload(repo, recommendedFile) }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (recInstalled) Icons.Rounded.CheckCircle else Icons.Rounded.CloudDownload,
                                                contentDescription = if (recInstalled) "Installed" else "Download ${repo.displayName}",
                                                tint = if (recInstalled) spec.successText else spec.onAccentText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = if (recInstalled) "Installed" else "Download",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = if (recInstalled) spec.successText else spec.onAccentText,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = when {
                                            isLoadingFiles -> "Fetching real files & sizes…"
                                            loadedFiles != null && loadedFiles.isEmpty() -> "No downloadable .gguf/.cact files found"
                                            else -> "Tap View Files for real quant sizes"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.mutedText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    NeuSurface(
                                        depth = 1,
                                        useCachedShadowForList = true,
                                        enabled = !isLoadingFiles,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = {
                                            if (!isLoadingFiles) onLoadRepoFiles(repo.repoId)
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            if (isLoadingFiles) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(14.dp),
                                                    strokeWidth = 2.dp,
                                                    color = spec.accentText
                                                )
                                            }
                                            Text(
                                                text = if (loadedFiles != null) "Refresh" else "View Files",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.accentText,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }

                                // S7: Show ALL files returned by Hugging Face instead of silently taking 8.
                                if (!loadedFiles.isNullOrEmpty()) {
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.padding(top = 4.dp)
                                    ) {
                                        loadedFiles.forEach { file ->
                                            val fileFit = remember(file.sizeBytes, totalRamBytes) {
                                                if (file.sizeBytes > 0L && totalRamBytes > 0L) {
                                                    ModelMetadataInspector.evaluateRamFitForTotalBytes(totalRamBytes, file.sizeBytes)
                                                } else null
                                            }
                                            val fileInstalled = installedModels.any {
                                                it.repoId == repo.repoId && it.fileName == file.fileName
                                            }
                                            val fitColor = when (fileFit) {
                                                RamFitBadge.FITS -> spec.successText
                                                RamFitBadge.TIGHT -> spec.warningText
                                                RamFitBadge.TOO_BIG -> spec.errorText
                                                null -> spec.mutedText
                                            }
                                            NeuSurface(
                                                depth = -1,
                                                useCachedShadowForList = true,
                                                shape = RoundedCornerShape(14.dp),
                                                cornerRadiusDp = 14.dp,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = file.fileName,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = spec.primaryText,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        Text(
                                                            text = "${file.quantization} · ${formatSizeMb(file.sizeBytes)} · RAM: ${fileFit?.label ?: "Unknown"}",
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = fitColor,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                    NeuSurface(
                                                        depth = if (fileInstalled) -1 else 1,
                                                        useCachedShadowForList = true,
                                                        accentFill = !fileInstalled,
                                                        shape = CircleShape,
                                                        cornerRadiusDp = 18.dp,
                                                        contentAlignment = Alignment.Center,
                                                        onClick = { onStartDownload(repo, file) }
                                                    ) {
                                                        Text(
                                                            text = if (fileInstalled) "Saved" else "Get",
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = if (fileInstalled) spec.successText else spec.onAccentText,
                                                            maxLines = 1,
                                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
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
            } else {
                // Installed Model Library Tab
                if (installedModels.isEmpty()) {
                    item(key = "empty_library") {
                        Text(
                            text = "No models installed yet. Download the Starter Pack or import a local .gguf/.cact file using the folder icon above.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = spec.mutedText,
                            modifier = Modifier.padding(vertical = 20.dp)
                        )
                    }
                }

                items(installedModels, key = { it.modelId }) { model ->
                    val confirmingDelete = pendingDeleteModelId == model.modelId
                    NeuSurface(
                        depth = 1,
                        useCachedShadowForList = true,
                        shape = RoundedCornerShape(22.dp),
                        cornerRadiusDp = 22.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = model.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = spec.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "Role: ${model.roleSlot.uppercase(Locale.ROOT)} · Arch: ${model.architecture} · Quant: ${model.quantization}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.accentText
                                    )
                                }
                                // S9: 48dp touch target + tap-again delete confirmation.
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clickable {
                                            if (confirmingDelete) {
                                                pendingDeleteModelId = null
                                                onDeleteInstalledModel(model)
                                            } else {
                                                pendingDeleteModelId = model.modelId
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = if (confirmingDelete) "Confirm delete model" else "Delete model",
                                        tint = if (confirmingDelete) spec.errorText else spec.mutedText,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            if (confirmingDelete) {
                                Text(
                                    text = "Tap the trash icon again to delete this model file from disk.",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.errorText
                                )
                            }

                            Text(
                                text = "Ctx: ${model.contextLength} · Template: ${model.chatTemplate} · Size: ${formatSizeMb(model.sizeBytes)}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = spec.mutedText
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val shaDisplay = when {
                                    model.sha256.isBlank() -> "Not computed"
                                    model.sha256.length > 16 -> "${model.sha256.take(16)}…"
                                    else -> model.sha256
                                }
                                Text(
                                    text = "SHA-256: $shaDisplay",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.mutedText
                                )
                                NeuSurface(
                                    depth = if (model.isActiveDefault) -1 else 1,
                                    useCachedShadowForList = true,
                                    shape = CircleShape,
                                    cornerRadiusDp = 18.dp,
                                    contentAlignment = Alignment.Center,
                                    // S13: Do not reset KV cache when tapping the already-active default model.
                                    onClick = if (model.isActiveDefault) null else ({ onSetDefaultModel(model) })
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        if (model.isActiveDefault) {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = null,
                                                tint = spec.successFill,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Text(
                                            text = if (model.isActiveDefault) "Active Default" else "Set Active",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (model.isActiveDefault) spec.successText else spec.primaryText,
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
    }
}

@Composable
private fun DownloadTaskRow(
    task: DownloadTaskEntity,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit
) {
    val spec = SkyTheme.spec
    val hasTotal = task.totalBytes > 0L
    val rawProgress = if (hasTotal) {
        (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val animatedProgress by animateFloatAsState(rawProgress, label = "dlRingProgress")
    val isCompleted = task.status == "COMPLETED"

    NeuSurface(
        depth = 1,
        useCachedShadowForList = true,
        shape = RoundedCornerShape(18.dp),
        cornerRadiusDp = 18.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // S12: Indeterminate ring when totalBytes is unknown (<= 0).
            Box(
                modifier = Modifier.size(44.dp),
                contentAlignment = Alignment.Center
            ) {
                if (!hasTotal && task.status == "DOWNLOADING") {
                    CircularProgressIndicator(
                        modifier = Modifier.size(36.dp),
                        strokeWidth = 3.5.dp,
                        color = spec.accent
                    )
                } else {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stroke = 4.dp.toPx()
                        drawCircle(
                            color = spec.lo,
                            style = Stroke(width = stroke)
                        )
                        drawArc(
                            color = if (isCompleted) spec.successFill else spec.accent,
                            startAngle = -90f,
                            sweepAngle = if (isCompleted) 360f else animatedProgress * 360f,
                            useCenter = false,
                            style = Stroke(width = stroke, cap = StrokeCap.Round)
                        )
                    }
                    Text(
                        text = when {
                            isCompleted -> "100%"
                            hasTotal -> "${(animatedProgress * 100).toInt()}%"
                            else -> "…"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.primaryText
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = task.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = spec.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sizeLabel = if (hasTotal) {
                    "${formatSizeMb(task.downloadedBytes)} / ${formatSizeMb(task.totalBytes)}"
                } else {
                    "${formatSizeMb(task.downloadedBytes)} downloaded"
                }
                Text(
                    text = "${task.status} · $sizeLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = spec.mutedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!task.errorMessage.isNullOrBlank()) {
                    Text(
                        text = task.errorMessage,
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.errorText
                    )
                }
            }

            // S1 + S3 + S9: 48dp targets, QUEUED pause, GATED_403 resume, honest Dismiss on COMPLETED.
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (task.status == "DOWNLOADING" || task.status == "QUEUED") {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { onPause() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Pause,
                            contentDescription = "Pause download",
                            tint = spec.primaryText,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                } else if (task.status == "PAUSED" || task.status == "FAILED" || task.status == "GATED_403") {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { onResume() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Resume download",
                            tint = spec.accentText,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable { onCancel() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = if (isCompleted) "Dismiss completed download" else "Cancel download",
                        tint = spec.mutedText,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

private fun resolveSafDisplayName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
            } else null
        }
    } catch (_: Throwable) {
        null
    }
}

private fun safeOpenUrl(context: Context, url: String) {
    // S14: Require https scheme and inform user if no browser can handle the link.
    val parsed = try {
        Uri.parse(url)
    } catch (_: Throwable) {
        null
    }
    if (parsed == null || !parsed.scheme.equals("https", ignoreCase = true)) {
        Toast.makeText(context, "Invalid or non-HTTPS URL.", Toast.LENGTH_SHORT).show()
        return
    }
    try {
        val intent = Intent(Intent.ACTION_VIEW, parsed).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (_: Throwable) {
        Toast.makeText(context, "No browser app found to open link.", Toast.LENGTH_SHORT).show()
    }
}

private fun formatSizeMb(bytes: Long): String {
    if (bytes <= 0L) return "0 MiB"
    val mib = bytes / (1024.0 * 1024.0)
    return if (mib >= 1024.0) {
        String.format(Locale.US, "%.2f GiB", mib / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MiB", mib)
    }
}
