package com.example.ui.screens

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.local.ChatMessageEntity
import com.example.data.local.ChatSessionEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.repository.SemanticSearchResult
import com.example.ui.PendingChatTier2Countdown
import com.example.ui.SkyAppViewModel
import com.example.ui.SkyDestination
import com.example.ui.components.NeuSurface
import com.example.ui.components.SkyEmblem
import com.example.ui.theme.RobotoMonoFontFamily
import com.example.ui.theme.SkyTheme
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

private fun startOfDayMillis(dayOffset: Int): Long {
    val cal = Calendar.getInstance()
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    if (dayOffset != 0) cal.add(Calendar.DAY_OF_YEAR, dayOffset)
    return cal.timeInMillis
}

private fun currentDaypart(): Int = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
    in 5..11 -> 0
    in 12..17 -> 1
    else -> 2
}

private fun copyTextWithFeedback(context: Context, label: String, text: String, onNotice: ((String) -> Unit)? = null) {
    if (text.isBlank()) return
    try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }
    } catch (t: Throwable) {
        onNotice?.invoke("Could not copy text: ${t.message ?: t.javaClass.simpleName}")
    }
}

private fun shareTextSafely(context: Context, text: String, onNotice: ((String) -> Unit)? = null) {
    if (text.isBlank()) return
    try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, "Share"))
    } catch (t: Throwable) {
        onNotice?.invoke("Could not share text: ${t.message ?: t.javaClass.simpleName}")
    }
}

@Composable
fun SkyNavigationDrawerContent(
    currentDestination: SkyDestination,
    sessions: List<ChatSessionEntity>,
    activeSessionId: Long?,
    semanticResults: List<SemanticSearchResult>,
    memoryCount: Int,
    onNavigate: (SkyDestination) -> Unit,
    onSelectSession: (Long) -> Unit,
    onNewChat: () -> Unit,
    onTogglePinSession: (Long) -> Unit,
    onRenameSession: ((Long, String) -> Unit)? = null,
    onDeleteSession: (Long) -> Unit,
    onSemanticSearch: (String) -> Unit,
    onClearSemanticSearch: (() -> Unit)? = null,
    onLaunchVoiceOverlay: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spec = SkyTheme.spec
    val lifecycleOwner = LocalLifecycleOwner.current
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var renamingSession by remember { mutableStateOf<ChatSessionEntity?>(null) }
    var renameDraft by rememberSaveable { mutableStateOf("") }
    var pendingDeleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    var dayBucketKey by remember { mutableIntStateOf(Calendar.getInstance().get(Calendar.DAY_OF_YEAR)) }

    // U15: Clear stale semantic results when drawer closes/disposes.
    DisposableEffect(Unit) {
        onDispose {
            onClearSemanticSearch?.invoke()
        }
    }

    // U13: Recompute calendar day boundaries on resume.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                dayBucketKey = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val grouped = remember(sessions, dayBucketKey) {
        val startToday = startOfDayMillis(0)
        val startYesterday = startOfDayMillis(-1)
        val startWeek = startOfDayMillis(-6)
        // U12: Show Pinned conversations first regardless of age.
        val pinned = sessions.filter { it.isPinned }
        val unpinned = sessions.filterNot { it.isPinned }
        val today = unpinned.filter { it.updatedAt >= startToday }
        val yesterday = unpinned.filter { it.updatedAt in startYesterday until startToday }
        val thisWeek = unpinned.filter { it.updatedAt in startWeek until startYesterday }
        val earlier = unpinned.filter { it.updatedAt < startWeek }
        listOf(
            "Pinned" to pinned,
            "Today" to today,
            "Yesterday" to yesterday,
            "This week" to thisWeek,
            "Earlier" to earlier
        ).filter { it.second.isNotEmpty() }
    }

    if (renamingSession != null && onRenameSession != null) {
        val target = renamingSession!!
        AlertDialog(
            onDismissRequest = { renamingSession = null },
            title = { Text("Rename Chat") },
            text = {
                NeuSurface(
                    depth = -1,
                    shape = RoundedCornerShape(14.dp),
                    cornerRadiusDp = 14.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    BasicTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = spec.primaryText),
                        cursorBrush = SolidColor(spec.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = renameDraft.trim()
                    if (trimmed.isNotEmpty()) {
                        onRenameSession(target.id, trimmed)
                    }
                    renamingSession = null
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingSession = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    NeuSurface(
        depth = 2,
        shape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp),
        cornerRadiusDp = 28.dp,
        modifier = modifier
            .fillMaxHeight()
            .widthIn(min = 280.dp, max = 330.dp)
            // U5: Consume pointer taps on drawer whitespace so scrim underneath never dismisses it.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {}
            .testTag("sky_navigation_drawer")
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
                // U14: Avoid IME overlapping drawer semantic search & history list.
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Sky",
                    style = MaterialTheme.typography.headlineMedium,
                    color = spec.primaryText
                )
                NeuSurface(
                    depth = 1,
                    shape = CircleShape,
                    cornerRadiusDp = 20.dp,
                    contentAlignment = Alignment.Center,
                    onClick = onNewChat,
                    modifier = Modifier.testTag("drawer_new_chat_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = "New chat",
                            tint = spec.accentText,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "New",
                            style = MaterialTheme.typography.labelLarge,
                            color = spec.accentText
                        )
                    }
                }
            }

            DrawerNavRow(
                icon = Icons.AutoMirrored.Rounded.Chat,
                label = "Chat",
                selected = currentDestination == SkyDestination.CHAT,
                tag = "drawer_nav_chat",
                onClick = { onNavigate(SkyDestination.CHAT) }
            )
            Spacer(modifier = Modifier.height(6.dp))
            DrawerNavRow(
                icon = Icons.Rounded.TaskAlt,
                label = "Tasks",
                selected = currentDestination == SkyDestination.TASKS,
                tag = "drawer_nav_tasks",
                onClick = { onNavigate(SkyDestination.TASKS) }
            )
            Spacer(modifier = Modifier.height(6.dp))
            DrawerNavRow(
                icon = Icons.Rounded.Psychology,
                label = if (memoryCount > 0) "Memory ($memoryCount)" else "Memory",
                selected = currentDestination == SkyDestination.MEMORY,
                tag = "drawer_nav_memory",
                onClick = { onNavigate(SkyDestination.MEMORY) }
            )
            Spacer(modifier = Modifier.height(6.dp))
            DrawerNavRow(
                icon = Icons.Rounded.Memory,
                label = "Models",
                selected = currentDestination == SkyDestination.MODELS,
                tag = "drawer_nav_models",
                onClick = { onNavigate(SkyDestination.MODELS) }
            )
            Spacer(modifier = Modifier.height(6.dp))
            DrawerNavRow(
                icon = Icons.Rounded.Settings,
                label = "Settings",
                selected = currentDestination == SkyDestination.SETTINGS,
                tag = "drawer_nav_settings",
                onClick = { onNavigate(SkyDestination.SETTINGS) }
            )
            Spacer(modifier = Modifier.height(8.dp))

            NeuSurface(
                depth = 1,
                accentFill = true,
                shape = RoundedCornerShape(22.dp),
                cornerRadiusDp = 22.dp,
                contentAlignment = Alignment.CenterStart,
                onClick = onLaunchVoiceOverlay,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("drawer_sky_voice_row")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = "Sky Voice Hands-free",
                        tint = spec.onAccentText,
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Sky Voice · Hands-free",
                            style = MaterialTheme.typography.titleMedium,
                            color = spec.onAccentText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Voice overlay & quick tasks",
                            style = MaterialTheme.typography.labelMedium,
                            color = spec.onAccentText.copy(alpha = 0.88f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            DrawerNavRow(
                icon = Icons.Rounded.Info,
                label = "About",
                selected = currentDestination == SkyDestination.ABOUT,
                tag = "drawer_nav_about",
                onClick = { onNavigate(SkyDestination.ABOUT) }
            )

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(thickness = 1.dp, color = spec.hairline)
            Spacer(modifier = Modifier.height(12.dp))

            NeuSurface(
                depth = -1,
                shape = CircleShape,
                cornerRadiusDp = 22.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "Semantic chat search",
                        tint = spec.mutedText,
                        modifier = Modifier.size(18.dp)
                    )
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = {
                            searchQuery = it
                            onSemanticSearch(it)
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = spec.primaryText),
                        cursorBrush = SolidColor(spec.accent),
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 12.dp)
                            .testTag("drawer_semantic_search_input"),
                        decorationBox = { inner ->
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = "Search chats & memories…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.mutedText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            inner()
                        }
                    )
                    if (searchQuery.isNotEmpty()) {
                        // U23: 48dp touch target for clear search button.
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clickable {
                                    searchQuery = ""
                                    onClearSemanticSearch?.invoke() ?: onSemanticSearch("")
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear search",
                                tint = spec.mutedText,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (searchQuery.isNotBlank()) {
                    item {
                        Text(
                            text = "Semantic Matches (${semanticResults.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = spec.mutedText,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                    items(semanticResults, key = { "${it.sourceType}_${it.sourceId}" }) { hit ->
                        NeuSurface(
                            depth = 1,
                            useCachedShadowForList = true,
                            shape = RoundedCornerShape(16.dp),
                            cornerRadiusDp = 16.dp,
                            onClick = {
                                // U4: Navigate NOTE/MEMORY hits to their own screens instead of no-oping.
                                when {
                                    hit.sessionId != null -> onSelectSession(hit.sessionId)
                                    hit.sourceType.equals("NOTE", ignoreCase = true) -> onNavigate(SkyDestination.TASKS)
                                    hit.sourceType.equals("MEMORY", ignoreCase = true) -> onNavigate(SkyDestination.MEMORY)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "${hit.sourceType} · ${String.format(Locale.US, "%.0f%% match", hit.score * 100)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.accentText
                                )
                                Text(
                                    text = hit.textPreview,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.primaryText,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                } else {
                    grouped.forEach { (header, groupSessions) ->
                        item(key = "hdr_$header") { DrawerSectionHeader(header) }
                        items(groupSessions, key = { it.id }) { session ->
                            val isConfirmingDelete = pendingDeleteId == session.id
                            SessionHistoryRow(
                                session = session,
                                isSelected = session.id == activeSessionId,
                                confirmingDelete = isConfirmingDelete,
                                onSelect = {
                                    pendingDeleteId = null
                                    onSelectSession(session.id)
                                },
                                onTogglePin = { onTogglePinSession(session.id) },
                                onRename = if (onRenameSession != null) {
                                    {
                                        renameDraft = session.title
                                        renamingSession = session
                                    }
                                } else null,
                                onDeleteClick = {
                                    if (isConfirmingDelete) {
                                        pendingDeleteId = null
                                        onDeleteSession(session.id)
                                    } else {
                                        pendingDeleteId = session.id
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerNavRow(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    val spec = SkyTheme.spec
    NeuSurface(
        depth = if (selected) -1 else 0,
        pressed = selected,
        shape = RoundedCornerShape(18.dp),
        cornerRadiusDp = 18.dp,
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (selected) spec.accentText else spec.primaryText,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium,
                color = if (selected) spec.accentText else spec.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DrawerSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = SkyTheme.spec.mutedText,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp, start = 4.dp)
    )
}

@Composable
private fun SessionHistoryRow(
    session: ChatSessionEntity,
    isSelected: Boolean,
    confirmingDelete: Boolean,
    onSelect: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: (() -> Unit)?,
    onDeleteClick: () -> Unit
) {
    val spec = SkyTheme.spec
    NeuSurface(
        depth = if (isSelected) -1 else 1,
        useCachedShadowForList = true,
        shape = RoundedCornerShape(16.dp),
        cornerRadiusDp = 16.dp,
        onClick = onSelect,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (confirmingDelete) "Tap trash again to delete" else session.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    confirmingDelete -> spec.errorText
                    isSelected -> spec.accentText
                    else -> spec.primaryText
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 12.dp)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onRename != null && !confirmingDelete) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clickable { onRename() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "Rename conversation",
                            tint = spec.mutedText,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable { onTogglePin() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PushPin,
                        contentDescription = if (session.isPinned) "Unpin conversation" else "Pin conversation",
                        tint = if (session.isPinned) spec.accentText else spec.mutedText,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable { onDeleteClick() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = if (confirmingDelete) "Confirm delete conversation" else "Delete conversation",
                        tint = if (confirmingDelete) spec.errorText else spec.mutedText,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeChatScreen(
    messages: List<ChatMessageEntity>,
    installedModels: List<InstalledModelEntity>,
    isGhostMode: Boolean,
    isStreaming: Boolean,
    streamingContent: String,
    streamingThink: String?,
    streamingTokensPerSec: Float,
    isReplyWarmingUp: Boolean,
    isPrefillingDraft: Boolean,
    prefillEnabled: Boolean,
    thermalBanner: String?,
    chatNotice: String?,
    pendingPermissionFix: String?,
    isDictating: Boolean,
    dictationRms: Float = 0f,
    pendingTier2Countdown: PendingChatTier2Countdown?,
    setupWizardCompleted: Boolean,
    activeSessionId: Long? = null,
    prefilledDraft: String? = null,
    onConsumePrefilledDraft: () -> Unit = {},
    onOpenDrawer: () -> Unit,
    onToggleGhostMode: () -> Unit,
    onTogglePrefill: () -> Unit,
    onDraftChanged: (String) -> Unit,
    onSendMessage: (String) -> Unit,
    onStopStreaming: () -> Unit,
    onRegenerateLast: () -> Unit,
    onStartDictation: ((String) -> Unit) -> Unit,
    onStopDictation: () -> Unit = {},
    onDictationNotice: (String) -> Unit,
    onDismissNotice: () -> Unit,
    onDismissPermissionFix: () -> Unit,
    onLaunchVoiceOverlay: () -> Unit,
    onSwitchActiveReplyModel: (InstalledModelEntity) -> Unit,
    onOpenModelHub: () -> Unit,
    onOpenSetupWizard: () -> Unit,
    onOpenMemory: () -> Unit,
    onUndoTask: (Long, ChatMessageEntity) -> Unit,
    onConfirmTier2: () -> Unit,
    onCancelTier2: () -> Unit,
    onLaunchToolShortcut: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val spec = SkyTheme.spec
    val scope = rememberCoroutineScope()

    // U15 + U18: Saveable TextFieldValue preserves cursor position and draft across rotation.
    var inputValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var showAttachSheet by rememberSaveable { mutableStateOf(false) }
    var showModelPickerSheet by rememberSaveable { mutableStateOf(false) }
    var autoFollowBottom by remember { mutableStateOf(true) }
    var hadNonEmptyDraft by remember { mutableStateOf(false) }
    var daypart by remember { mutableIntStateOf(currentDaypart()) }
    val listState = rememberLazyListState()

    fun setComposerDraft(text: String) {
        inputValue = TextFieldValue(text = text, selection = TextRange(text.length))
    }

    fun appendToComposer(text: String) {
        val current = inputValue.text
        val next = if (current.isBlank()) text else "$current $text"
        inputValue = TextFieldValue(text = next, selection = TextRange(next.length))
    }

    // Consume external draft handoff (e.g., MainActivity initial_prompt or Assist "Continue").
    LaunchedEffect(prefilledDraft) {
        if (!prefilledDraft.isNullOrBlank()) {
            setComposerDraft(prefilledDraft)
            onConsumePrefilledDraft()
        }
    }

    // U16 + U33: Re-check pending permission fix and daypart greeting on resume.
    DisposableEffect(lifecycleOwner, pendingPermissionFix) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                daypart = currentDaypart()
                if (!pendingPermissionFix.isNullOrBlank()) {
                    val granted = when (pendingPermissionFix) {
                        "READ_CONTACTS" -> ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                        "CALL_PHONE" -> ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
                        "SEND_SMS" -> ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
                        "WRITE_CALENDAR" -> ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
                        "WRITE_SETTINGS" -> Settings.System.canWrite(context)
                        "DND_POLICY" -> (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                            ?.isNotificationPolicyAccessGranted == true
                        "ACCESSIBILITY" -> SkyAppViewModel.isAccessibilityServiceEnabled(context)
                        else -> false
                    }
                    if (granted) onDismissPermissionFix()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val replyModels = remember(installedModels) {
        installedModels.filter { it.roleSlot == ModelRoleSlot.REPLY.id }
    }
    val activeReplyModel = remember(replyModels) {
        replyModels.firstOrNull { it.isActiveDefault } ?: replyModels.firstOrNull()
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onStartDictation { transcript -> appendToComposer(transcript) }
        } else {
            onDictationNotice("Microphone permission is needed for voice dictation.")
        }
    }

    val fixPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        // U7: Empty map means user cancelled the permission dialog — never treat it as granted.
        if (results.isEmpty()) {
            onDictationNotice("Permission prompt dismissed.")
        } else if (results.values.all { it }) {
            onDismissPermissionFix()
            onDictationNotice("Permission granted — try your command again.")
        } else {
            onDictationNotice("Permission denied. You can enable it in Android Settings.")
        }
    }

    val greetingLine = when (daypart) {
        0 -> "Good morning — speak a task or ask anything."
        1 -> "Good afternoon — how can Sky help on-device?"
        else -> "Good evening — ready for private local chat & tasks."
    }

    val lastAssistantIndex = remember(messages) {
        messages.indexOfLast { it.role == "assistant" }
    }

    val totalItems = messages.size +
        (if (pendingTier2Countdown != null) 1 else 0) +
        (if (isStreaming) 1 else 0)

    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            val atLastItem = lastVisible.index >= (info.totalItemsCount - 1)
            val viewportBottom = info.viewportEndOffset - info.afterContentPadding
            val bottomVisible = (lastVisible.offset + lastVisible.size) <= (viewportBottom + 120)
            atLastItem && bottomVisible
        }
    }

    LaunchedEffect(listState.isScrollInProgress, isNearBottom) {
        if (listState.isScrollInProgress && !isNearBottom) {
            autoFollowBottom = false
        } else if (isNearBottom) {
            autoFollowBottom = true
        }
    }

    // U28: Never call onDraftChanged("") on mount or stream-end; only track actual draft edits.
    LaunchedEffect(inputValue.text, isStreaming, prefillEnabled) {
        val currentText = inputValue.text
        if (!isStreaming && prefillEnabled) {
            if (currentText.isNotEmpty()) {
                hadNonEmptyDraft = true
                onDraftChanged(currentText)
            } else if (hadNonEmptyDraft) {
                hadNonEmptyDraft = false
                onDraftChanged("")
            }
        }
    }

    // U9: Reset scroll position to bottom when switching sessions.
    LaunchedEffect(activeSessionId, isGhostMode) {
        autoFollowBottom = true
        if (totalItems > 0) {
            listState.scrollToItem(totalItems) // scrolls to bottom_anchor spacer
        }
    }

    // U9/U10: Follow newly added items and streaming growth only when user hasn't scrolled up.
    LaunchedEffect(totalItems, isStreaming) {
        if (totalItems > 0 && autoFollowBottom) {
            listState.scrollToItem(totalItems)
        }
    }

    LaunchedEffect(isStreaming) {
        if (!isStreaming) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull() to listState.layoutInfo.viewportEndOffset }
            .collect { (lastItem, endOffset) ->
                if (autoFollowBottom && lastItem != null) {
                    val info = listState.layoutInfo
                    val viewportBottom = endOffset - info.afterContentPadding
                    val overflow = (lastItem.offset + lastItem.size) - viewportBottom
                    if (overflow > 0) {
                        listState.scrollBy(overflow.toFloat())
                    }
                }
            }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(spec.bg)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding()
    ) {
        // Top App Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NeuSurface(
                depth = 1,
                shape = CircleShape,
                cornerRadiusDp = 24.dp,
                onClick = onOpenDrawer,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("home_hamburger_button"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Menu,
                    contentDescription = "Open navigation drawer",
                    tint = spec.primaryText
                )
            }

            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center
            ) {
                if (isGhostMode) {
                    NeuSurface(
                        depth = -1,
                        shape = CircleShape,
                        cornerRadiusDp = 20.dp,
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VisibilityOff,
                                contentDescription = null,
                                tint = spec.accentText,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Ghost Chat · Not Saved",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (!setupWizardCompleted) {
                    NeuSurface(
                        depth = 1,
                        shape = CircleShape,
                        cornerRadiusDp = 20.dp,
                        contentAlignment = Alignment.Center,
                        onClick = onOpenSetupWizard,
                        modifier = Modifier.testTag("home_setup_wizard_pill")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = "Complete assistant setup",
                                tint = spec.accentText,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Assistant Setup",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            NeuSurface(
                depth = if (isGhostMode) -1 else 1,
                pressed = isGhostMode,
                shape = CircleShape,
                cornerRadiusDp = 24.dp,
                onClick = onToggleGhostMode,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("home_ghost_mode_button"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.VisibilityOff,
                    contentDescription = if (isGhostMode) "Disable Private Ghost Chat" else "Enable Private Ghost Chat",
                    tint = if (isGhostMode) spec.accentText else spec.primaryText
                )
            }
        }

        // Optional Thermal Status Warning Banner
        if (!thermalBanner.isNullOrBlank()) {
            NeuSurface(
                depth = -1,
                shape = RoundedCornerShape(16.dp),
                cornerRadiusDp = 16.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp)
            ) {
                Text(
                    text = thermalBanner,
                    style = MaterialTheme.typography.labelMedium,
                    color = spec.warningText,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }

        // Optional transient notice banner
        if (!chatNotice.isNullOrBlank()) {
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
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = chatNotice,
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.accentText,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 10.dp)
                    )
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { onDismissNotice() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss notice",
                            tint = spec.mutedText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // One-tap Permission Fix Banner (U29: names specific missing permission)
        if (!pendingPermissionFix.isNullOrBlank()) {
            val (permMessage, actionLabel) = when (pendingPermissionFix) {
                "READ_CONTACTS" -> "Contacts permission is needed for that action." to "Grant Contacts"
                "CALL_PHONE" -> "Phone permission is needed to place calls." to "Grant Phone"
                "SEND_SMS" -> "SMS permission is needed to send messages." to "Grant SMS"
                "WRITE_CALENDAR" -> "Calendar permission is needed to create events." to "Grant Calendar"
                "WRITE_SETTINGS" -> "Modify System Settings access is needed for brightness." to "Allow Modify"
                "DND_POLICY" -> "Do Not Disturb access is needed to change DND mode." to "Allow DND"
                "ACCESSIBILITY" -> "Accessibility service is needed for Quick Settings tiles." to "Enable"
                else -> "Additional setup permission is needed for that action." to "Open Setup"
            }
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
                        .padding(start = 14.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = permMessage,
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.warningText,
                        modifier = Modifier.weight(1f)
                    )
                    NeuSurface(
                        depth = 1,
                        accentFill = true,
                        shape = CircleShape,
                        cornerRadiusDp = 16.dp,
                        contentAlignment = Alignment.Center,
                        onClick = {
                            val launchSettings: (Intent) -> Unit = { intent ->
                                try {
                                    context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (t: Throwable) {
                                    onDictationNotice("Could not open Settings: ${t.message ?: t.javaClass.simpleName}")
                                }
                            }
                            when (pendingPermissionFix) {
                                "READ_CONTACTS" -> fixPermLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
                                "CALL_PHONE" -> fixPermLauncher.launch(arrayOf(Manifest.permission.CALL_PHONE))
                                "SEND_SMS" -> fixPermLauncher.launch(arrayOf(Manifest.permission.SEND_SMS))
                                "WRITE_CALENDAR" -> fixPermLauncher.launch(
                                    arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                )
                                "WRITE_SETTINGS" -> launchSettings(
                                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                                )
                                "DND_POLICY" -> launchSettings(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                                "ACCESSIBILITY" -> launchSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                else -> onOpenSetupWizard()
                            }
                        }
                    ) {
                        Text(
                            text = actionLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = spec.onAccentText,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { onDismissPermissionFix() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss permission banner",
                            tint = spec.mutedText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // Center Area: Empty State OR Conversation Stream
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (messages.isEmpty() && !isStreaming && pendingTier2Countdown == null) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    SkyEmblem(size = 104.dp, animateFloat = true)
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = greetingLine,
                        style = MaterialTheme.typography.titleLarge,
                        color = spec.primaryText
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NeuSurface(
                        depth = 1,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        contentAlignment = Alignment.Center,
                        onClick = onLaunchVoiceOverlay,
                        modifier = Modifier.testTag("empty_state_voice_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.GraphicEq,
                                contentDescription = "Launch Sky Voice",
                                tint = spec.accentText,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "Wake Sky Voice",
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.accentText
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("chat_messages_list"),
                    contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    itemsIndexed(messages, key = { _, msg -> msg.id }) { index, msg ->
                        ChatMessageBubble(
                            message = msg,
                            context = context,
                            showRegenerate = !isStreaming && index == lastAssistantIndex,
                            onUndoTask = { logId -> onUndoTask(logId, msg) },
                            onRegenerate = onRegenerateLast,
                            onLaunchShortcut = onLaunchToolShortcut,
                            onNotice = onDictationNotice
                        )
                    }

                    if (pendingTier2Countdown != null) {
                        item(key = "chat_tier2_countdown") {
                            NeuSurface(
                                depth = 2,
                                shape = RoundedCornerShape(24.dp),
                                cornerRadiusDp = 24.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("chat_tier2_countdown_card")
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    // U17: Dynamic Tier 2 headline + show SMS body before auto-send.
                                    val headline = when (pendingTier2Countdown.call.toolName) {
                                        "send_sms" -> "Sending SMS to ${pendingTier2Countdown.call.arguments["recipient"] ?: "Contact"} in ${pendingTier2Countdown.remainingSeconds}s…"
                                        "place_call" -> "Calling ${pendingTier2Countdown.call.arguments["recipient"] ?: "Contact"} in ${pendingTier2Countdown.remainingSeconds}s…"
                                        else -> "Running ${pendingTier2Countdown.call.toolName.replace('_', ' ')} in ${pendingTier2Countdown.remainingSeconds}s…"
                                    }
                                    Text(
                                        text = headline,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = spec.primaryText
                                    )
                                    pendingTier2Countdown.call.arguments["message"]?.takeIf { it.isNotBlank() }?.let { body ->
                                        Text(
                                            text = "\"$body\"",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = spec.mutedText
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        NeuSurface(
                                            depth = 1,
                                            shape = CircleShape,
                                            cornerRadiusDp = 20.dp,
                                            onClick = onCancelTier2,
                                            modifier = Modifier.weight(1f),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "Cancel",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.errorText,
                                                modifier = Modifier.padding(vertical = 10.dp)
                                            )
                                        }
                                        NeuSurface(
                                            depth = 1,
                                            accentFill = true,
                                            shape = CircleShape,
                                            cornerRadiusDp = 20.dp,
                                            onClick = onConfirmTier2,
                                            modifier = Modifier.weight(1f),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "Run Now",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.onAccentText,
                                                modifier = Modifier.padding(vertical = 10.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isStreaming) {
                        item(key = "streaming_bubble") {
                            StreamingAssistantBubble(
                                content = streamingContent,
                                thinkContent = streamingThink,
                                tokensPerSec = streamingTokensPerSec,
                                isWarmingUp = isReplyWarmingUp,
                                onStop = onStopStreaming
                            )
                        }
                    }

                    // Bottom anchor eliminates magic 100_000 scroll offsets (U34).
                    item(key = "bottom_anchor") {
                        Spacer(modifier = Modifier.height(1.dp))
                    }
                }

                // Floating Jump-to-Latest button when user scrolls up
                if (!autoFollowBottom && totalItems > 0) {
                    NeuSurface(
                        depth = 2,
                        shape = CircleShape,
                        cornerRadiusDp = 22.dp,
                        contentAlignment = Alignment.Center,
                        onClick = {
                            autoFollowBottom = true
                            scope.launch {
                                listState.scrollToItem(totalItems)
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 18.dp, bottom = 10.dp)
                            .size(48.dp)
                            .testTag("chat_scroll_to_bottom_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Jump to latest message",
                            tint = spec.accentText
                        )
                    }
                }
            }
        }

        // Expanded Attach (+) Quick Instructions Sheet
        AnimatedVisibility(
            visible = showAttachSheet,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut()
        ) {
            NeuSurface(
                depth = 1,
                shape = RoundedCornerShape(22.dp),
                cornerRadiusDp = 22.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 6.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Quick Instructions (18)",
                            style = MaterialTheme.typography.labelLarge,
                            color = spec.mutedText
                        )
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clickable {
                                    showAttachSheet = false
                                    onOpenMemory()
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Open Memory →",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText
                            )
                        }
                    }

                    Text(
                        text = "Device & Instant Actions",
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.accentText
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QuickPromptChip("Set timer 5m") {
                            showAttachSheet = false
                            onSendMessage("Set a timer for 5 minutes")
                        }
                        QuickPromptChip("Alarm 7:00 AM") {
                            showAttachSheet = false
                            onSendMessage("Set an alarm for 7:00 am")
                        }
                        QuickPromptChip("Torch ON") {
                            showAttachSheet = false
                            onSendMessage("Turn on the flashlight")
                        }
                        QuickPromptChip("Torch OFF") {
                            showAttachSheet = false
                            onSendMessage("Turn off the flashlight")
                        }
                        QuickPromptChip("Battery status") {
                            showAttachSheet = false
                            onSendMessage("What is my battery status")
                        }
                        QuickPromptChip("Current time") {
                            showAttachSheet = false
                            onSendMessage("What time is it")
                        }
                        QuickPromptChip("DND ON") {
                            showAttachSheet = false
                            onSendMessage("Turn on do not disturb")
                        }
                        QuickPromptChip("Volume 50%") {
                            showAttachSheet = false
                            onSendMessage("Set volume to 50 percent")
                        }
                        QuickPromptChip("Wi-Fi panel") {
                            showAttachSheet = false
                            onSendMessage("Toggle Wi-Fi")
                        }
                        QuickPromptChip("Bluetooth") {
                            showAttachSheet = false
                            onSendMessage("Open Bluetooth settings")
                        }
                    }

                    Text(
                        text = "Calls, Tasks & Memory",
                        style = MaterialTheme.typography.labelMedium,
                        color = spec.accentText
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QuickPromptChip("Call contact…") {
                            showAttachSheet = false
                            if (inputValue.text.isBlank()) setComposerDraft("Call ")
                            else appendToComposer("Call ")
                        }
                        QuickPromptChip("Send SMS…") {
                            showAttachSheet = false
                            if (inputValue.text.isBlank()) setComposerDraft("Text ")
                            else appendToComposer("Text ")
                        }
                        QuickPromptChip("My tasks") {
                            showAttachSheet = false
                            onSendMessage("List tasks")
                        }
                        QuickPromptChip("Add task…") {
                            showAttachSheet = false
                            if (inputValue.text.isBlank()) setComposerDraft("Add task ")
                            else appendToComposer("Add task ")
                        }
                        QuickPromptChip("Take a note…") {
                            showAttachSheet = false
                            if (inputValue.text.isBlank()) setComposerDraft("Take a note: ")
                            else appendToComposer("Take a note: ")
                        }
                        QuickPromptChip("Remember…") {
                            showAttachSheet = false
                            if (inputValue.text.isBlank()) setComposerDraft("Remember that ")
                            else appendToComposer("Remember that ")
                        }
                        QuickPromptChip("What do you remember?") {
                            showAttachSheet = false
                            onSendMessage("What do you remember about me")
                        }
                        QuickPromptChip("Explain simply…") {
                            showAttachSheet = false
                            if (inputValue.text.isBlank()) setComposerDraft("Explain simply: ")
                            else appendToComposer("Explain simply: ")
                        }
                    }
                }
            }
        }

        // U3: Scrollable, height-capped Model Switcher Sheet
        AnimatedVisibility(
            visible = showModelPickerSheet,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut()
        ) {
            NeuSurface(
                depth = 1,
                shape = RoundedCornerShape(22.dp),
                cornerRadiusDp = 22.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 6.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Active Reply GGUF Model",
                            style = MaterialTheme.typography.labelLarge,
                            color = spec.mutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clickable {
                                    showModelPickerSheet = false
                                    onOpenModelHub()
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Browse Hub →",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText
                            )
                        }
                    }
                    if (replyModels.isEmpty()) {
                        Text(
                            text = "No chat model installed yet. Tap Browse Hub to download SmolLM2 360M or another GGUF.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = spec.mutedText
                        )
                    } else {
                        for (m in replyModels) {
                            NeuSurface(
                                depth = if (m.isActiveDefault) -1 else 1,
                                useCachedShadowForList = true,
                                shape = RoundedCornerShape(16.dp),
                                cornerRadiusDp = 16.dp,
                                onClick = {
                                    if (!m.isActiveDefault) onSwitchActiveReplyModel(m)
                                    showModelPickerSheet = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = m.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (m.isActiveDefault) spec.accentText else spec.primaryText,
                                        fontWeight = if (m.isActiveDefault) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = m.quantization,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.mutedText,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom Floating Input Card
        NeuSurface(
            depth = 2,
            shape = RoundedCornerShape(28.dp),
            cornerRadiusDp = 28.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("home_input_card")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Live Prompt Pre-processing Toggle Strip (U23: >=40dp height)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .clickable { onTogglePrefill() }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .testTag("home_live_prefill_toggle")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = "Toggle live prompt pre-processing",
                            tint = when {
                                isPrefillingDraft -> spec.accent
                                prefillEnabled -> spec.accentText
                                else -> spec.mutedText
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = when {
                                isPrefillingDraft -> "Pre-processing draft…"
                                prefillEnabled -> "Live prefill: ON"
                                else -> "Live prefill: OFF"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (prefillEnabled) spec.accentText else spec.mutedText,
                            maxLines = 1
                        )
                    }
                    if (isDictating) {
                        // VA4: Live dictation RMS meter indicator
                        val barWidth = (12f + (dictationRms.coerceIn(0f, 1f) * 32f)).dp
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(barWidth)
                                    .height(6.dp)
                                    .background(spec.accent, CircleShape)
                            )
                            Text(
                                text = "Listening",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText,
                                maxLines = 1
                            )
                        }
                    } else if (isStreaming && streamingTokensPerSec > 0f) {
                        Text(
                            text = String.format(Locale.US, "%.1f tok/s", streamingTokensPerSec),
                            style = MaterialTheme.typography.labelMedium,
                            color = spec.accentText,
                            maxLines = 1
                        )
                    }
                }

                // Inset text field
                NeuSurface(
                    depth = -1,
                    shape = RoundedCornerShape(20.dp),
                    cornerRadiusDp = 20.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    BasicTextField(
                        value = inputValue,
                        onValueChange = { inputValue = it },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = spec.primaryText),
                        cursorBrush = SolidColor(spec.accent),
                        maxLines = 5,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .testTag("home_chat_input_field"),
                        decorationBox = { inner ->
                            if (inputValue.text.isEmpty()) {
                                Text(
                                    text = if (isDictating) {
                                        "Listening…"
                                    } else {
                                        "Message Sky or type a device task…"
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

                // Bottom Action Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    NeuSurface(
                        depth = if (showAttachSheet) -1 else 1,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        onClick = {
                            showAttachSheet = !showAttachSheet
                            showModelPickerSheet = false
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("home_attach_plus_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = "Open quick instructions sheet",
                            tint = spec.primaryText
                        )
                    }

                    NeuSurface(
                        depth = if (showModelPickerSheet) -1 else 1,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        contentAlignment = Alignment.Center,
                        onClick = {
                            showModelPickerSheet = !showModelPickerSheet
                            showAttachSheet = false
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("home_active_model_chip")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = spec.accentText,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = activeReplyModel?.displayName ?: "No model",
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    NeuSurface(
                        depth = if (isDictating) -1 else 1,
                        pressed = isDictating,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        onClick = {
                            // U8: Tapping mic while dictating stops active capture cleanly.
                            if (isDictating) {
                                onStopDictation()
                                return@NeuSurface
                            }
                            val hasMic = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                            if (hasMic) {
                                onStartDictation { transcript -> appendToComposer(transcript) }
                            } else {
                                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("home_dictation_mic_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isDictating) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            contentDescription = if (isDictating) "Stop voice dictation" else "Dictate with voice",
                            tint = if (isDictating) spec.accentText else spec.primaryText
                        )
                    }

                    val hasTypedText = inputValue.text.isNotBlank()
                    NeuSurface(
                        depth = 2,
                        accentFill = true,
                        shape = CircleShape,
                        cornerRadiusDp = 24.dp,
                        onClick = {
                            if (isStreaming) {
                                onStopStreaming()
                            } else if (hasTypedText) {
                                // U36: Close expanded sheets when sending.
                                showAttachSheet = false
                                showModelPickerSheet = false
                                val toSend = inputValue.text.trim()
                                inputValue = TextFieldValue("")
                                hadNonEmptyDraft = false
                                onSendMessage(toSend)
                            } else {
                                onLaunchVoiceOverlay()
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("home_voice_or_send_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        AnimatedContent(
                            targetState = when {
                                isStreaming -> "STOP"
                                hasTypedText -> "SEND"
                                else -> "VOICE"
                            },
                            transitionSpec = {
                                (fadeIn() + scaleIn(initialScale = 0.8f)) togetherWith fadeOut()
                            },
                            label = "voiceSendMorph"
                        ) { mode ->
                            when (mode) {
                                "STOP" -> Icon(
                                    imageVector = Icons.Rounded.Stop,
                                    contentDescription = "Stop generation",
                                    tint = spec.onAccentText
                                )
                                "SEND" -> Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Send,
                                    contentDescription = "Send message",
                                    tint = spec.onAccentText
                                )
                                else -> Icon(
                                    imageVector = Icons.Rounded.GraphicEq,
                                    contentDescription = "Start hands-free Sky Voice mode",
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

@Composable
private fun QuickPromptChip(label: String, onClick: () -> Unit) {
    val spec = SkyTheme.spec
    NeuSurface(
        depth = 1,
        shape = CircleShape,
        cornerRadiusDp = 20.dp,
        contentAlignment = Alignment.Center,
        onClick = onClick
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = spec.primaryText,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        )
    }
}

@Composable
private fun ChatMessageBubble(
    message: ChatMessageEntity,
    context: Context,
    showRegenerate: Boolean,
    onUndoTask: (Long) -> Unit,
    onRegenerate: () -> Unit,
    onLaunchShortcut: (String) -> Unit,
    onNotice: (String) -> Unit
) {
    val spec = SkyTheme.spec
    val isUser = message.role == "user"
    val isTool = message.role == "tool"
    // U15: Saveable think-block expansion keyed by message ID.
    var thinkExpanded by rememberSaveable(message.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        NeuSurface(
            depth = 1,
            useCachedShadowForList = true,
            accentFill = isUser,
            shape = RoundedCornerShape(
                topStart = 22.dp,
                topEnd = 22.dp,
                bottomStart = if (isUser) 22.dp else 6.dp,
                bottomEnd = if (isUser) 6.dp else 22.dp
            ),
            cornerRadiusDp = 22.dp,
            modifier = Modifier.widthIn(max = 520.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!message.thinkContent.isNullOrBlank()) {
                    NeuSurface(
                        depth = -1,
                        useCachedShadowForList = true,
                        shape = RoundedCornerShape(14.dp),
                        cornerRadiusDp = 14.dp,
                        onClick = { thinkExpanded = !thinkExpanded },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Reasoning (<think>)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.accentText
                                )
                                Icon(
                                    imageVector = if (thinkExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = if (thinkExpanded) "Collapse reasoning block" else "Expand reasoning block",
                                    tint = spec.accentText,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            if (thinkExpanded) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = message.thinkContent,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.mutedText,
                                    modifier = Modifier
                                        .heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState())
                                )
                            }
                        }
                    }
                }

                if (isTool) {
                    Text(
                        text = message.toolResultSummary ?: "Executed ${message.toolName}",
                        style = MaterialTheme.typography.labelLarge,
                        color = spec.accentText
                    )
                    if (!message.toolArgsJson.isNullOrBlank()) {
                        Text(
                            text = "Args: ${message.toolArgsJson}",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = RobotoMonoFontFamily,
                            color = spec.mutedText
                        )
                    }
                }

                FormattedMarkdownMessage(
                    text = message.content,
                    textColor = if (isUser) spec.onAccentText else spec.primaryText,
                    isUserBubble = isUser,
                    context = context,
                    onNotice = onNotice
                )

                if (isTool) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val logId = message.taskLogId
                        if (message.canUndo && !message.isUndone && logId != null && logId > 0L) {
                            NeuSurface(
                                depth = 1,
                                useCachedShadowForList = true,
                                shape = CircleShape,
                                cornerRadiusDp = 18.dp,
                                contentAlignment = Alignment.Center,
                                onClick = { onUndoTask(logId) },
                                modifier = Modifier.testTag("chat_task_undo_${message.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                                        contentDescription = "Undo task",
                                        tint = spec.accentText,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "Undo",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.accentText
                                    )
                                }
                            }
                        } else if (message.isUndone) {
                            Text(
                                text = "Undone",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.successText
                            )
                        }

                        if (message.toolName in listOf("set_alarm", "set_timer", "navigate_to", "web_search")) {
                            NeuSurface(
                                depth = 1,
                                useCachedShadowForList = true,
                                shape = CircleShape,
                                cornerRadiusDp = 18.dp,
                                contentAlignment = Alignment.Center,
                                onClick = { message.toolName?.let(onLaunchShortcut) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = "Open app shortcut",
                                        tint = spec.primaryText,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = "Open App",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.primaryText
                                    )
                                }
                            }
                        }
                    }
                }

                // U34: Honest label for system/lockscreen notices vs real model replies.
                if (!isUser && !isTool) {
                    val isModelReply = (message.tokensPerSec ?: 0f) > 0f
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isModelReply) {
                                String.format(Locale.US, "%.1f tok/s · On-Device", message.tokensPerSec)
                            } else {
                                "System Notice"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = spec.mutedText,
                            modifier = Modifier.weight(1f)
                        )

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clickable { copyTextWithFeedback(context, "Sky Message", message.content, onNotice) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy message",
                                    tint = spec.mutedText,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clickable { shareTextSafely(context, message.content, onNotice) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Share,
                                    contentDescription = "Share message",
                                    tint = spec.mutedText,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            // U2: Show Regenerate only on the last assistant message.
                            if (showRegenerate) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clickable { onRegenerate() },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "Regenerate reply",
                                        tint = spec.mutedText,
                                        modifier = Modifier.size(18.dp)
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

@Composable
private fun StreamingAssistantBubble(
    content: String,
    thinkContent: String?,
    tokensPerSec: Float,
    isWarmingUp: Boolean,
    onStop: () -> Unit
) {
    val spec = SkyTheme.spec
    var thinkExpanded by remember { mutableStateOf(false) }

    NeuSurface(
        depth = 1,
        useCachedShadowForList = true,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 6.dp, bottomEnd = 22.dp),
        cornerRadiusDp = 22.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isWarmingUp && content.isBlank()) {
                Text(
                    text = "Warming up local GGUF Reply model…",
                    style = MaterialTheme.typography.labelLarge,
                    color = spec.accentText
                )
            }
            // U22: Collapsible bounded reasoning block during streaming.
            if (!thinkContent.isNullOrBlank()) {
                NeuSurface(
                    depth = -1,
                    useCachedShadowForList = true,
                    shape = RoundedCornerShape(14.dp),
                    cornerRadiusDp = 14.dp,
                    onClick = { thinkExpanded = !thinkExpanded },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Thinking…",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText
                            )
                            Icon(
                                imageVector = if (thinkExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = if (thinkExpanded) "Collapse thinking" else "Expand thinking",
                                tint = spec.accentText,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        if (thinkExpanded) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = thinkContent,
                                style = MaterialTheme.typography.bodyMedium,
                                color = spec.mutedText,
                                modifier = Modifier
                                    .heightIn(max = 180.dp)
                                    .verticalScroll(rememberScrollState())
                            )
                        }
                    }
                }
            }
            // PERF-S8 + U20 + U22: Render plain Text during streaming (O(N), zero markdown re-parse
            // jank, and no stray cursor inside code blocks or during initial warm-up).
            if (content.isNotEmpty() || !isWarmingUp) {
                Text(
                    text = if (content.isEmpty()) "▍" else "$content ▍",
                    style = MaterialTheme.typography.bodyLarge,
                    color = spec.primaryText
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (tokensPerSec > 0f) {
                        String.format(Locale.US, "%.1f tok/s", tokensPerSec)
                    } else {
                        "Preparing…"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = spec.accentText
                )
                Box(
                    modifier = Modifier
                        .heightIn(min = 40.dp)
                        .clickable { onStop() }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Stop",
                        style = MaterialTheme.typography.labelLarge,
                        color = spec.errorText
                    )
                }
            }
        }
    }
}

private data class MarkdownSegment(val isCodeBlock: Boolean, val content: String)

/**
 * U21: Fence scanner that skips single-backtick inline spans so inline triple backticks
 * never invert code-block/prose parity.
 */
private fun parseMarkdownSegments(text: String): List<MarkdownSegment> {
    val result = ArrayList<MarkdownSegment>()
    val buf = StringBuilder()
    var inFence = false
    var i = 0
    while (i < text.length) {
        val canCloseHere = !inFence || i == 0 || text[i - 1] == '\n' ||
            (!buf.contains('\n') && (i + 3 >= text.length || text[i + 3].isWhitespace()))
        if (text.startsWith("```", i) && canCloseHere) {
            if (buf.isNotEmpty()) {
                result.add(MarkdownSegment(inFence, buf.toString()))
                buf.setLength(0)
            }
            inFence = !inFence
            i += 3
            continue
        }
        if (!inFence && text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i) {
                buf.append(text, i, end + 1)
                i = end + 1
                continue
            }
        }
        buf.append(text[i])
        i++
    }
    if (buf.isNotEmpty()) {
        result.add(MarkdownSegment(inFence, buf.toString()))
    }
    return result
}

@Composable
private fun FormattedMarkdownMessage(
    text: String,
    textColor: Color,
    isUserBubble: Boolean,
    context: Context,
    onNotice: (String) -> Unit
) {
    val spec = SkyTheme.spec
    val segments = remember(text) { parseMarkdownSegments(text) }
    // U19: Ensure inline code background strictly preserves WCAG >= 4.5:1 on all 6 palettes.
    val codeBg = remember(isUserBubble, spec.isDark, spec.lo) {
        if (isUserBubble) {
            if (spec.isDark) Color.White.copy(alpha = 0.24f) else Color.Black.copy(alpha = 0.20f)
        } else {
            spec.lo.copy(alpha = 0.40f)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEach { seg ->
            if (seg.isCodeBlock) {
                val firstLineBreak = seg.content.indexOf('\n')
                val lang = if (firstLineBreak != -1) seg.content.substring(0, firstLineBreak).trim() else "code"
                val codeBody = if (firstLineBreak != -1) seg.content.substring(firstLineBreak + 1).trimEnd() else seg.content

                NeuSurface(
                    depth = -1,
                    useCachedShadowForList = true,
                    shape = RoundedCornerShape(14.dp),
                    cornerRadiusDp = 14.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = lang.ifBlank { "code" }.uppercase(Locale.ROOT),
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.accentText
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .clickable { copyTextWithFeedback(context, "Sky Code", codeBody, onNotice) }
                                    .padding(horizontal = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy code block",
                                    tint = spec.accentText,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Copy",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.accentText
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        // U35: Horizontal scroll prevents wide code lines from wrapping awkwardly.
                        Text(
                            text = codeBody,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = RobotoMonoFontFamily,
                            color = spec.primaryText,
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        )
                    }
                }
            } else if (seg.content.isNotBlank()) {
                val annotated = remember(seg.content, codeBg) {
                    buildAnnotatedString {
                        val trimmed = seg.content.trim()
                        var i = 0
                        while (i < trimmed.length) {
                            if (trimmed.startsWith("**", i)) {
                                val end = trimmed.indexOf("**", i + 2)
                                if (end > i + 2) {
                                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                                    append(trimmed.substring(i + 2, end))
                                    pop()
                                    i = end + 2
                                    continue
                                }
                            } else if (trimmed[i] == '`') {
                                val end = trimmed.indexOf('`', i + 1)
                                if (end > i + 1) {
                                    pushStyle(
                                        SpanStyle(
                                            fontFamily = RobotoMonoFontFamily,
                                            background = codeBg
                                        )
                                    )
                                    append(trimmed.substring(i + 1, end))
                                    pop()
                                    i = end + 1
                                    continue
                                }
                            }
                            append(trimmed[i])
                            i++
                        }
                    }
                }
                Text(
                    text = annotated,
                    style = MaterialTheme.typography.bodyLarge,
                    color = textColor
                )
            }
        }
    }
}
