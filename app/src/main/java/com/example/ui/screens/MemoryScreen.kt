package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.MemoryEntity
import com.example.ui.components.NeuSurface
import com.example.ui.theme.SkyTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_MEMORY_CHARS = 240
private const val PROMPT_MEMORY_LIMIT = 40

private val BaseMemoryCategories = listOf(
    "all" to "All",
    "fact" to "Facts",
    "preference" to "Preferences",
    "person" to "People",
    "routine" to "Routines",
    "general" to "General"
)

@Composable
fun MemoryScreen(
    memories: List<MemoryEntity>,
    memoryEnabled: Boolean,
    onOpenDrawer: () -> Unit,
    onNavigateBackToChat: () -> Unit,
    onToggleMemoryFeature: (Boolean) -> Unit,
    onAddMemory: (content: String, category: String) -> Unit,
    onUpdateMemory: (id: Long, content: String, category: String) -> Unit,
    onToggleMemoryItem: (id: Long, enabled: Boolean) -> Unit,
    onDeleteMemory: (id: Long) -> Unit,
    onClearAllMemories: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spec = SkyTheme.spec
    // S30: Persist drafts, filters, and editing state across rotation.
    var newMemoryText by rememberSaveable { mutableStateOf("") }
    var newMemoryCategory by rememberSaveable { mutableStateOf("fact") }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategory by rememberSaveable { mutableStateOf("all") }
    var confirmClearAll by remember { mutableStateOf(false) }
    var pendingDeleteId by rememberSaveable { mutableStateOf<Long?>(null) }

    var editingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editingText by rememberSaveable { mutableStateOf("") }
    var editingCategory by rememberSaveable { mutableStateOf("fact") }

    // S31: Allocate date formatter once per locale rather than per row per recomposition.
    val dateFormatter = remember { SimpleDateFormat("MMM d, yyyy", Locale.getDefault()) }

    // S25: Auto-reset confirmClearAll after 5 seconds.
    LaunchedEffect(confirmClearAll) {
        if (confirmClearAll) {
            delay(5000L)
            confirmClearAll = false
        }
    }

    // S26: Clear edit state if the edited memory was deleted or cleared externally.
    LaunchedEffect(memories) {
        val id = editingId
        if (id != null && memories.none { it.id == id }) {
            editingId = null
            editingText = ""
        }
    }

    // S29: Include any custom categories present in stored memories.
    val filterCategories = remember(memories) {
        val known = BaseMemoryCategories.map { it.first.lowercase(Locale.ROOT) }.toSet()
        val extras = memories
            .map { it.category.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() && it !in known }
            .distinct()
            .sorted()
            .map { id -> id to id.replaceFirstChar { it.uppercase(Locale.ROOT) } }
        BaseMemoryCategories + extras
    }

    val filteredMemories = remember(memories, searchQuery, selectedCategory) {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        memories.filter { m ->
            val catOk = selectedCategory == "all" || m.category.equals(selectedCategory, ignoreCase = true)
            val queryOk = q.isEmpty() ||
                m.content.lowercase(Locale.ROOT).contains(q) ||
                m.category.lowercase(Locale.ROOT).contains(q)
            catOk && queryOk
        }
    }

    val activeCount = remember(memories) { memories.count { it.isEnabled } }

    // S26: Back exits edit mode first before leaving MemoryScreen.
    BackHandler {
        if (editingId != null) {
            editingId = null
            editingText = ""
        } else {
            onNavigateBackToChat()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(spec.bg)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding() // VA2
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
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
                text = "Memory",
                style = MaterialTheme.typography.titleLarge,
                color = spec.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f)
            )

            NeuSurface(
                depth = if (memoryEnabled) -1 else 1,
                pressed = memoryEnabled,
                shape = CircleShape,
                cornerRadiusDp = 24.dp,
                onClick = { onToggleMemoryFeature(!memoryEnabled) },
                contentAlignment = Alignment.Center,
                modifier = Modifier.testTag("memory_master_toggle")
            ) {
                Text(
                    text = if (memoryEnabled) "ON" else "OFF",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (memoryEnabled) spec.accentText else spec.mutedText,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "memory_summary") {
                NeuSurface(
                    depth = 1,
                    shape = RoundedCornerShape(22.dp),
                    cornerRadiusDp = 22.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Psychology,
                            contentDescription = null,
                            tint = if (memoryEnabled) spec.accentText else spec.mutedText,
                            modifier = Modifier.size(26.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            // S27: Clearly note the 40-memory prompt injection limit.
                            val summaryTitle = if (memoryEnabled) {
                                if (activeCount > PROMPT_MEMORY_LIMIT) {
                                    "On-Device Memory Active ($activeCount enabled · top $PROMPT_MEMORY_LIMIT used in chat)"
                                } else {
                                    "On-Device Memory Active ($activeCount enabled)"
                                }
                            } else {
                                "Memory Paused (Not used in chat)"
                            }
                            Text(
                                text = summaryTitle,
                                style = MaterialTheme.typography.titleMedium,
                                color = spec.primaryText
                            )
                            Text(
                                text = "Stored privately in local Room DB (max $MAX_MEMORY_CHARS chars each). Ghost Chat never saves memories.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = spec.mutedText
                            )
                        }
                    }
                }
            }

            item(key = "memory_add_card") {
                NeuSurface(
                    depth = 2,
                    shape = RoundedCornerShape(22.dp),
                    cornerRadiusDp = 22.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Add a Memory",
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.accentText
                            )
                            Text(
                                text = "${newMemoryText.length}/$MAX_MEMORY_CHARS",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (newMemoryText.length >= MAX_MEMORY_CHARS) spec.warningText else spec.mutedText
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            NeuSurface(
                                depth = -1,
                                shape = RoundedCornerShape(18.dp),
                                cornerRadiusDp = 18.dp,
                                modifier = Modifier.weight(1f)
                            ) {
                                BasicTextField(
                                    value = newMemoryText,
                                    onValueChange = { next ->
                                        if (next.length <= MAX_MEMORY_CHARS) newMemoryText = next
                                    },
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = spec.primaryText),
                                    cursorBrush = SolidColor(spec.accent),
                                    maxLines = 3,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp)
                                        .testTag("memory_add_input"),
                                    decorationBox = { inner ->
                                        if (newMemoryText.isEmpty()) {
                                            Text(
                                                text = "e.g. Prefer short, direct answers",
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

                            NeuSurface(
                                depth = 1,
                                accentFill = true,
                                enabled = newMemoryText.isNotBlank(),
                                shape = CircleShape,
                                cornerRadiusDp = 24.dp,
                                contentAlignment = Alignment.Center,
                                onClick = {
                                    val clean = newMemoryText.trim()
                                    if (clean.isNotEmpty()) {
                                        onAddMemory(clean, newMemoryCategory)
                                        newMemoryText = ""
                                    }
                                },
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("memory_add_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = "Save memory",
                                    tint = spec.onAccentText
                                )
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BaseMemoryCategories.filter { it.first != "all" }.forEach { (id, label) ->
                                val selected = newMemoryCategory.equals(id, ignoreCase = true)
                                NeuSurface(
                                    depth = if (selected) -1 else 1,
                                    pressed = selected,
                                    shape = CircleShape,
                                    cornerRadiusDp = 16.dp,
                                    contentAlignment = Alignment.Center,
                                    onClick = { newMemoryCategory = id }
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) spec.accentText else spec.primaryText,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "memory_filters") {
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
                                .padding(start = 14.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = "Filter memories",
                                tint = spec.mutedText,
                                modifier = Modifier.size(18.dp)
                            )
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = spec.primaryText),
                                cursorBrush = SolidColor(spec.accent),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(vertical = 12.dp)
                                    .testTag("memory_search_input"),
                                decorationBox = { inner ->
                                    if (searchQuery.isEmpty()) {
                                        Text(
                                            text = "Search saved memories…",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = spec.mutedText,
                                            maxLines = 1
                                        )
                                    }
                                    inner()
                                }
                            )
                            if (searchQuery.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clickable { searchQuery = "" },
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

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        filterCategories.forEach { (id, label) ->
                            val selected = selectedCategory.equals(id, ignoreCase = true)
                            val count = if (id == "all") {
                                memories.size
                            } else {
                                memories.count { it.category.equals(id, ignoreCase = true) }
                            }
                            NeuSurface(
                                depth = if (selected) -1 else 1,
                                pressed = selected,
                                shape = CircleShape,
                                cornerRadiusDp = 18.dp,
                                contentAlignment = Alignment.Center,
                                onClick = { selectedCategory = id }
                            ) {
                                Text(
                                    text = "$label ($count)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) spec.accentText else spec.primaryText,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (filteredMemories.isEmpty()) {
                item(key = "memory_empty") {
                    Text(
                        text = if (memories.isEmpty()) {
                            "No memories saved yet. Add something above or say \"Remember that I like dark mode\" in chat."
                        } else {
                            "No memories match this filter."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = spec.mutedText,
                        modifier = Modifier.padding(vertical = 20.dp)
                    )
                }
            } else {
                items(filteredMemories, key = { it.id }) { item ->
                    val isEditing = editingId == item.id
                    val confirmingDelete = pendingDeleteId == item.id
                    NeuSurface(
                        depth = 1,
                        useCachedShadowForList = true,
                        shape = RoundedCornerShape(18.dp),
                        cornerRadiusDp = 18.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (isEditing) {
                                NeuSurface(
                                    depth = -1,
                                    useCachedShadowForList = true,
                                    shape = RoundedCornerShape(14.dp),
                                    cornerRadiusDp = 14.dp,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    BasicTextField(
                                        value = editingText,
                                        onValueChange = { next ->
                                            if (next.length <= MAX_MEMORY_CHARS) editingText = next
                                        },
                                        maxLines = 4, // S31
                                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = spec.primaryText),
                                        cursorBrush = SolidColor(spec.accent),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        decorationBox = { inner ->
                                            if (editingText.isEmpty()) {
                                                Text(
                                                    text = "Memory cannot be empty…",
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = spec.mutedText
                                                )
                                            }
                                            inner()
                                        }
                                    )
                                }
                                Text(
                                    text = "${editingText.length}/$MAX_MEMORY_CHARS",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (editingText.length >= MAX_MEMORY_CHARS) spec.warningText else spec.mutedText,
                                    modifier = Modifier.align(Alignment.End)
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    BaseMemoryCategories.filter { it.first != "all" }.forEach { (id, label) ->
                                        // S29: Case-insensitive category chip match.
                                        val selected = editingCategory.equals(id, ignoreCase = true)
                                        NeuSurface(
                                            depth = if (selected) -1 else 1,
                                            useCachedShadowForList = true,
                                            shape = CircleShape,
                                            cornerRadiusDp = 14.dp,
                                            contentAlignment = Alignment.Center,
                                            onClick = { editingCategory = id }
                                        ) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) spec.accentText else spec.primaryText,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    NeuSurface(
                                        depth = 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 18.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = { editingId = null },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = "Cancel",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = spec.mutedText,
                                            modifier = Modifier.padding(vertical = 10.dp)
                                        )
                                    }
                                    NeuSurface(
                                        depth = 1,
                                        accentFill = true,
                                        enabled = editingText.isNotBlank(), // S26
                                        shape = CircleShape,
                                        cornerRadiusDp = 18.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = {
                                            val clean = editingText.trim()
                                            if (clean.isNotEmpty()) {
                                                onUpdateMemory(item.id, clean, editingCategory)
                                                editingId = null
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = "Save edit",
                                                tint = spec.onAccentText,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Save",
                                                style = MaterialTheme.typography.labelLarge,
                                                color = spec.onAccentText
                                            )
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val catTitle = item.category.replaceFirstChar { it.uppercase(Locale.ROOT) }
                                    val dateText = try {
                                        dateFormatter.format(Date(item.updatedAt))
                                    } catch (_: Throwable) {
                                        ""
                                    }
                                    Text(
                                        text = "$catTitle · $dateText",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (item.isEnabled) spec.accentText else spec.mutedText,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    NeuSurface(
                                        depth = if (item.isEnabled) -1 else 1,
                                        useCachedShadowForList = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 14.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = { onToggleMemoryItem(item.id, !item.isEnabled) }
                                    ) {
                                        Text(
                                            text = if (item.isEnabled) "Active" else "Muted",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (item.isEnabled) spec.successText else spec.mutedText,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }

                                Text(
                                    text = item.content,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (item.isEnabled) spec.primaryText else spec.mutedText
                                )

                                if (confirmingDelete) {
                                    Text(
                                        text = "Tap trash again to permanently delete this memory.",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.errorText
                                    )
                                }

                                // S28: 48dp touch targets + tap-again delete confirmation.
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clickable {
                                                pendingDeleteId = null
                                                editingId = item.id
                                                editingText = item.content
                                                editingCategory = item.category.lowercase(Locale.ROOT)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Edit,
                                            contentDescription = "Edit memory",
                                            tint = spec.accentText,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clickable {
                                                if (confirmingDelete) {
                                                    pendingDeleteId = null
                                                    onDeleteMemory(item.id)
                                                } else {
                                                    pendingDeleteId = item.id
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = if (confirmingDelete) "Confirm delete memory" else "Delete memory",
                                            tint = spec.errorText,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (memories.isNotEmpty()) {
                item(key = "memory_clear_all") {
                    Spacer(modifier = Modifier.height(4.dp))
                    // S25: Provide explicit Cancel button and auto-timeout when Clear All is armed.
                    if (confirmClearAll) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            NeuSurface(
                                depth = 1,
                                shape = CircleShape,
                                cornerRadiusDp = 22.dp,
                                contentAlignment = Alignment.Center,
                                onClick = { confirmClearAll = false },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = "Cancel",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.mutedText,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                            }
                            NeuSurface(
                                depth = 1,
                                shape = CircleShape,
                                cornerRadiusDp = 22.dp,
                                contentAlignment = Alignment.Center,
                                onClick = {
                                    confirmClearAll = false
                                    editingId = null
                                    onClearAllMemories()
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("memory_clear_all_button")
                            ) {
                                Text(
                                    text = "Confirm Clear All",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.errorText,
                                    maxLines = 1,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                            }
                        }
                    } else {
                        NeuSurface(
                            depth = 1,
                            shape = CircleShape,
                            cornerRadiusDp = 22.dp,
                            contentAlignment = Alignment.Center,
                            onClick = { confirmClearAll = true },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("memory_clear_all_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(vertical = 12.dp, horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteForever,
                                    contentDescription = null,
                                    tint = spec.errorText,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Clear All Memories",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.errorText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
