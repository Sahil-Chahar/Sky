package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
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
    installedModels: List<InstalledModelEntity>,
    downloadTasks: List<DownloadTaskEntity>,
    gatedRepoBanner: Pair<String, String>?,
    hubStatusMessage: String?,
    onOpenDrawer: () -> Unit,
    onNavigateBackToChat: () -> Unit,
    onSearchHub: (String, Boolean) -> Unit,
    onLoadRepoFiles: (String) -> Unit,
    onDownloadStarterPack: () -> Unit,
    onStartDownload: (HubRepoItem, HubModelFile) -> Unit,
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

    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Reply GGUF, 1 = Task/Speech .cact, 2 = Installed
    var searchQuery by remember { mutableStateOf("") }
    var repoUrlInput by remember { mutableStateOf("") }
    var showAuthCard by remember { mutableStateOf(false) }
    var tokenPasteInput by remember { mutableStateOf("") }
    var oauthClientIdInput by remember(settings.hfOAuthClientId) {
        mutableStateOf(settings.hfOAuthClientId)
    }

    val safLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val resolvedName = resolveSafDisplayName(context, uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "local_model.gguf"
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
                    onClick = { showAuthCard = !showAuthCard },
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
                    onClick = { safLauncher.launch(arrayOf("*/*")) },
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
                            text = "Downloads SmolLM2 360M Instruct Q8_0 (about 386 MB) for fast on-device chat replies. Needle 3 and Whistle engines are bootstrapped locally.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = spec.mutedText
                        )
                        NeuSurface(
                            depth = 1,
                            accentFill = true,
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
                                    imageVector = Icons.Rounded.CloudDownload,
                                    contentDescription = null,
                                    tint = spec.onAccentText,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Download Starter Pack",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.onAccentText,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // 2. Hugging Face Dual Auth Card (OAuth 2.0 PKCE + Personal Access Token Paste)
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

                            // Option A: 1-Tap Personal Access Token Paste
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
                                    shape = CircleShape,
                                    cornerRadiusDp = 20.dp,
                                    onClick = {
                                        if (tokenPasteInput.isNotBlank()) {
                                            onSaveHfToken(tokenPasteInput)
                                            tokenPasteInput = ""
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

                            // Option B: OAuth 2.0 + PKCE (Configurable Client ID)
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
                                Text(
                                    text = "Sign out & remove Keystore token",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.errorText,
                                    modifier = Modifier.clickable { onSignOutHf() }
                                )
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

            if (!hubStatusMessage.isNullOrBlank()) {
                item(key = "hub_status_msg") {
                    Text(
                        text = hubStatusMessage,
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.accentText
                    )
                }
            }

            // 4. Active Downloads with Animated Progress Rings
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
                            val slot = ModelMetadataInspector.inferRoleSlot(task.fileName, task.repoId)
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
                                    onSearchHub(searchQuery, idx == 1)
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
                // Search Bar + Direct Repo URL Paste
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
                                    value = searchQuery,
                                    onValueChange = {
                                        searchQuery = it
                                        onSearchHub(it, selectedTab == 1)
                                    },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = spec.primaryText),
                                    cursorBrush = SolidColor(spec.accent),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("hub_search_input"),
                                    decorationBox = { inner ->
                                        if (searchQuery.isEmpty()) {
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
                            }
                        }

                        // Paste direct repo URL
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
                                shape = CircleShape,
                                cornerRadiusDp = 20.dp,
                                contentAlignment = Alignment.Center,
                                onClick = {
                                    if (repoUrlInput.isNotBlank()) {
                                        onFetchRepoUrl(repoUrlInput)
                                        repoUrlInput = ""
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

                // Filtered Hub Repo Cards with real file metadata and RAM-Fit Badges
                val visibleRepos = hubRepos.filter { repo ->
                    if (selectedTab == 1) {
                        repo.roleSlot != ModelRoleSlot.REPLY
                    } else {
                        repo.roleSlot == ModelRoleSlot.REPLY
                    }
                }

                if (visibleRepos.isEmpty()) {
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
                    val ramFit = remember(recommendedFile?.sizeBytes) {
                        val size = recommendedFile?.sizeBytes ?: 0L
                        if (size > 0L) ModelMetadataInspector.evaluateRamFit(context, size) else null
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
                                        depth = 1,
                                        useCachedShadowForList = true,
                                        accentFill = true,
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
                                                imageVector = Icons.Rounded.CloudDownload,
                                                contentDescription = "Download ${repo.displayName}",
                                                tint = spec.onAccentText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Download",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.onAccentText,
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
                                        text = if (isLoadingFiles) {
                                            "Fetching real files & sizes…"
                                        } else if (loadedFiles != null && loadedFiles.isEmpty()) {
                                            "No downloadable .gguf/.cact files found"
                                        } else {
                                            "Tap View Files for real quant sizes"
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

                                if (!loadedFiles.isNullOrEmpty()) {
                                    Column(
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.padding(top = 4.dp)
                                    ) {
                                        loadedFiles.take(8).forEach { file ->
                                            val fileFit = remember(file.sizeBytes) {
                                                if (file.sizeBytes > 0L) {
                                                    ModelMetadataInspector.evaluateRamFit(context, file.sizeBytes)
                                                } else null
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
                                                        depth = 1,
                                                        useCachedShadowForList = true,
                                                        accentFill = true,
                                                        shape = CircleShape,
                                                        cornerRadiusDp = 18.dp,
                                                        contentAlignment = Alignment.Center,
                                                        onClick = { onStartDownload(repo, file) }
                                                    ) {
                                                        Text(
                                                            text = "Get",
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = spec.onAccentText,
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
                                horizontalArrangement = Arrangement.SpaceBetween,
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
                                        text = "Role: ${model.roleSlot.uppercase()} · Arch: ${model.architecture} · Quant: ${model.quantization}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.accentText
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Delete model",
                                    tint = spec.mutedText,
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clickable { onDeleteInstalledModel(model) }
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
                                Text(
                                    text = "SHA-256: ${model.sha256.take(16)}…",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.mutedText
                                )
                                NeuSurface(
                                    depth = if (model.isActiveDefault) -1 else 1,
                                    useCachedShadowForList = true,
                                    shape = CircleShape,
                                    cornerRadiusDp = 18.dp,
                                    contentAlignment = Alignment.Center,
                                    onClick = { onSetDefaultModel(model) }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
    val rawProgress = if (task.totalBytes > 0L) {
        (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val animatedProgress by animateFloatAsState(rawProgress, label = "dlRingProgress")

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
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Animated Neumorphic Progress Ring
            Box(
                modifier = Modifier.size(44.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val stroke = 4.dp.toPx()
                    drawCircle(
                        color = spec.lo,
                        style = Stroke(width = stroke)
                    )
                    drawArc(
                        color = spec.accent,
                        startAngle = -90f,
                        sweepAngle = animatedProgress * 360f,
                        useCenter = false,
                        style = Stroke(width = stroke, cap = StrokeCap.Round)
                    )
                }
                Text(
                    text = "${(animatedProgress * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = spec.primaryText
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = task.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = spec.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${task.status} · ${formatSizeMb(task.downloadedBytes)} / ${formatSizeMb(task.totalBytes)}",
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

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (task.status == "DOWNLOADING") {
                    Icon(
                        imageVector = Icons.Rounded.Pause,
                        contentDescription = "Pause download",
                        tint = spec.primaryText,
                        modifier = Modifier
                            .size(24.dp)
                            .clickable { onPause() }
                    )
                } else if (task.status == "PAUSED" || task.status == "FAILED") {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Resume download",
                        tint = spec.accentText,
                        modifier = Modifier
                            .size(24.dp)
                            .clickable { onResume() }
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Cancel download",
                    tint = spec.mutedText,
                    modifier = Modifier
                        .size(24.dp)
                        .clickable { onCancel() }
                )
            }
        }
    }
}

private fun resolveSafDisplayName(context: android.content.Context, uri: Uri): String? {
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

private fun safeOpenUrl(context: android.content.Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    } catch (_: Throwable) {
    }
}

private fun formatSizeMb(bytes: Long): String {
    if (bytes <= 0L) return "Size unknown"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}
