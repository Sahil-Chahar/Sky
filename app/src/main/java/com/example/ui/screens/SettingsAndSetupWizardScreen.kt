package com.example.ui.screens

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.SkySettingsState
import com.example.data.local.ToolRiskTier
import com.example.engine.LlamaNativeBridge
import com.example.tools.SkyToolCatalog
import com.example.ui.SkyAppViewModel
import com.example.ui.components.NeuSurface
import com.example.ui.components.SiriWakeStyle
import com.example.ui.components.SkyEmblem
import com.example.ui.theme.SkyTheme
import com.example.ui.theme.SkyThemeMode
import com.example.ui.theme.SkyThemePreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun GuidedSetupWizardScreen(
    onBack: () -> Unit,
    onMarkCompleted: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val spec = SkyTheme.spec

    var refreshTrigger by rememberSaveable { mutableIntStateOf(0) }
    // S17: Track repeated runtime requests so permanently denied permissions open App Settings.
    var runtimePromptCount by rememberSaveable { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTrigger++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // S22: Only request runtime permissions that Sky actually uses and displays.
    val runtimePermissions = remember {
        arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        runtimePromptCount++
        refreshTrigger++
    }

    val hasMic = remember(refreshTrigger) { isPermGranted(context, Manifest.permission.RECORD_AUDIO) }
    val hasContacts = remember(refreshTrigger) { isPermGranted(context, Manifest.permission.READ_CONTACTS) }
    val hasPhoneSms = remember(refreshTrigger) {
        isPermGranted(context, Manifest.permission.CALL_PHONE) &&
            isPermGranted(context, Manifest.permission.SEND_SMS)
    }
    val hasCalendar = remember(refreshTrigger) {
        isPermGranted(context, Manifest.permission.READ_CALENDAR) &&
            isPermGranted(context, Manifest.permission.WRITE_CALENDAR)
    }
    val hasRuntimeAll = hasMic && hasContacts && hasPhoneSms && hasCalendar
    val hasDndPolicy = remember(refreshTrigger) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.isNotificationPolicyAccessGranted == true
    }
    val hasWriteSettings = remember(refreshTrigger) { Settings.System.canWrite(context) }
    val hasBatteryExemption = remember(refreshTrigger) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val hasAccessibility = remember(refreshTrigger) {
        SkyAppViewModel.isAccessibilityServiceEnabled(context)
    }
    val hasAssistantRole = remember(refreshTrigger) {
        SkyAppViewModel.isAssistantRoleHeld(context)
    }

    val allStepsDone = hasRuntimeAll && hasDndPolicy && hasWriteSettings &&
        hasBatteryExemption && hasAccessibility && hasAssistantRole
    val completedCount = listOf(
        hasRuntimeAll, hasDndPolicy, hasWriteSettings,
        hasBatteryExemption, hasAccessibility, hasAssistantRole
    ).count { it }
    val nextActionLabel = when {
        allStepsDone -> "Finish Setup"
        !hasRuntimeAll && runtimePromptCount >= 2 -> "Open App Settings for Permissions (${completedCount}/6)"
        !hasRuntimeAll -> "Grant Runtime Permissions (${completedCount}/6)"
        !hasDndPolicy -> "Allow Do Not Disturb (${completedCount}/6)"
        !hasWriteSettings -> "Allow Modify Settings (${completedCount}/6)"
        !hasBatteryExemption -> "Allow Battery Exemption (${completedCount}/6)"
        !hasAccessibility -> "Enable Accessibility (${completedCount}/6)"
        else -> "Choose Default Assistant (${completedCount}/6)"
    }

    BackHandler { onBack() }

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
                onClick = onBack,
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = spec.primaryText
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Sky Setup Wizard",
                    style = MaterialTheme.typography.titleLarge,
                    color = spec.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Grant permissions upfront so device tasks never show popups",
                    style = MaterialTheme.typography.labelMedium,
                    color = spec.mutedText
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                NeuSurface(
                    depth = 2,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Guided Multi-Step Setup Sequence",
                            style = MaterialTheme.typography.titleMedium,
                            color = spec.primaryText
                        )
                        Text(
                            text = "Because Android special privileges (Write Settings, DND, Accessibility, Battery, and Digital Assistant Role) each open their own system Settings screen, tap below to advance step-by-step.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = spec.mutedText
                        )

                        NeuSurface(
                            depth = 1,
                            accentFill = true,
                            shape = CircleShape,
                            cornerRadiusDp = 24.dp,
                            onClick = {
                                when {
                                    !hasRuntimeAll && runtimePromptCount >= 2 -> {
                                        safeStartSettings(
                                            context,
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    }
                                    !hasRuntimeAll -> {
                                        permLauncher.launch(runtimePermissions)
                                    }
                                    !hasDndPolicy -> {
                                        safeStartSettings(context, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                    }
                                    !hasWriteSettings -> {
                                        safeStartSettings(
                                            context,
                                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    }
                                    !hasBatteryExemption -> {
                                        safeStartSettings(
                                            context,
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    }
                                    !hasAccessibility -> {
                                        safeStartSettings(context, Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    }
                                    !hasAssistantRole -> {
                                        safeStartSettings(context, Settings.ACTION_VOICE_INPUT_SETTINGS)
                                    }
                                    else -> {
                                        onMarkCompleted()
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("wizard_guided_sequence_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = nextActionLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.onAccentText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp)
                            )
                        }
                    }
                }
            }

            item {
                SetupChecklistRow(
                    title = "1. Microphone, Contacts, Phone, SMS & Calendar",
                    subtitle = "Required for speech input and direct call, SMS, and calendar tasks.",
                    isGranted = hasRuntimeAll,
                    actionLabel = if (!hasRuntimeAll && runtimePromptCount >= 2) "App Info" else "Grant Runtime",
                    onClick = {
                        if (!hasRuntimeAll && runtimePromptCount >= 2) {
                            safeStartSettings(
                                context,
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            )
                        } else {
                            permLauncher.launch(runtimePermissions)
                        }
                    }
                )
            }

            item {
                SetupChecklistRow(
                    title = "2. Do Not Disturb Policy Access",
                    subtitle = "Allows Do Not Disturb tool to toggle interruption filters silently.",
                    isGranted = hasDndPolicy,
                    actionLabel = "Open DND",
                    onClick = {
                        safeStartSettings(context, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    }
                )
            }

            item {
                SetupChecklistRow(
                    title = "3. Modify System Settings (Write Settings)",
                    subtitle = "Allows the brightness tool to adjust display brightness silently.",
                    isGranted = hasWriteSettings,
                    actionLabel = "Allow Write",
                    onClick = {
                        safeStartSettings(
                            context,
                            Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                    }
                )
            }

            item {
                SetupChecklistRow(
                    title = "4. Battery Optimization Exemption",
                    subtitle = "Keeps the Sky voice service warm for fast power-button wake.",
                    isGranted = hasBatteryExemption,
                    actionLabel = "Exempt",
                    onClick = {
                        safeStartSettings(
                            context,
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                    }
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                item {
                    SetupChecklistRow(
                        title = "5a. Android 13+ Allow Restricted Settings",
                        subtitle = "Before enabling Accessibility on sideloaded APKs, open App Info, tap the 3-dot menu, and choose Allow restricted settings.",
                        isGranted = hasAccessibility,
                        actionLabel = "App Info",
                        onClick = {
                            safeStartSettings(
                                context,
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            )
                        }
                    )
                }
            }

            item {
                SetupChecklistRow(
                    title = "5b. Sky Accessibility Service",
                    subtitle = "Used only to toggle Wi-Fi and Bluetooth Quick Settings tiles; falls back to Settings if off.",
                    isGranted = hasAccessibility,
                    actionLabel = "Accessibility",
                    onClick = {
                        safeStartSettings(context, Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    }
                )
            }

            item {
                SetupChecklistRow(
                    title = "6. Default Digital Assistant (ROLE_ASSISTANT)",
                    subtitle = "Opens Default Digital Assistant settings.\n" +
                        "• Pixel: System → Gestures → Press & hold power button → Digital assistant.\n" +
                        "• Samsung: Advanced features → Side button → Press and hold → Digital assistant.\n" +
                        "100% reversible anytime.",
                    isGranted = hasAssistantRole,
                    actionLabel = "Choose",
                    onClick = {
                        safeStartSettings(context, Settings.ACTION_VOICE_INPUT_SETTINGS)
                    }
                )
            }

            item {
                NeuSurface(
                    depth = 1,
                    shape = CircleShape,
                    cornerRadiusDp = 24.dp,
                    onClick = onMarkCompleted,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("wizard_done_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Save & Return to Sky",
                        style = MaterialTheme.typography.labelLarge,
                        color = spec.accentText,
                        maxLines = 1,
                        modifier = Modifier.padding(vertical = 14.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupChecklistRow(
    title: String,
    subtitle: String,
    isGranted: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    val spec = SkyTheme.spec
    NeuSurface(
        depth = 1,
        useCachedShadowForList = true,
        shape = RoundedCornerShape(20.dp),
        cornerRadiusDp = 20.dp,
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
                imageVector = if (isGranted) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = if (isGranted) "Granted" else "Not granted",
                tint = if (isGranted) spec.successFill else spec.mutedText,
                modifier = Modifier.size(24.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = spec.primaryText
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = spec.mutedText
                )
            }
            NeuSurface(
                depth = if (isGranted) -1 else 1,
                useCachedShadowForList = true,
                shape = CircleShape,
                cornerRadiusDp = 18.dp,
                contentAlignment = Alignment.Center,
                onClick = onClick
            ) {
                Text(
                    text = if (isGranted) "Granted" else actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isGranted) spec.successText else spec.accentText,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }
        }
    }
}

@Composable
fun SettingsScreen(
    settings: SkySettingsState,
    installedModels: List<InstalledModelEntity>,
    onOpenDrawer: () -> Unit,
    onNavigateBackToChat: () -> Unit,
    onUpdateSettings: ((SkySettingsState) -> SkySettingsState) -> Unit,
    onSelectDefaultModel: (InstalledModelEntity) -> Unit,
    onOpenModelHub: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenSetupWizard: () -> Unit,
    onOpenPlayground: () -> Unit,
    onWipeAllData: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spec = SkyTheme.spec
    val sliderColors = SliderDefaults.colors(
        thumbColor = spec.accentFill,
        activeTrackColor = spec.accentFill,
        inactiveTrackColor = spec.lo
    )
    // S24: Saveable section expansions.
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showTasksConfig by rememberSaveable { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }

    // S15 + S20: Load native runtime diagnostics asynchronously on Dispatchers.IO.
    var sysInfo by remember { mutableStateOf<String?>(null) }
    var modelInfo by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(showAdvanced, installedModels) {
        if (showAdvanced) {
            val (s, m) = withContext(Dispatchers.IO) {
                val rawSys = LlamaNativeBridge.systemInfoOrNull()
                val rawModel = LlamaNativeBridge.loadedModelInfoOrNull()
                    ?.split('\t')
                    ?.filter { it.isNotBlank() }
                    ?.joinToString(" · ")
                rawSys to rawModel
            }
            sysInfo = s
            modelInfo = m
        } else {
            // S18: Disarm wipe confirmation whenever Advanced section collapses.
            confirmWipe = false
        }
    }

    // S18: Auto-reset confirmWipe after 5 seconds.
    LaunchedEffect(confirmWipe) {
        if (confirmWipe) {
            delay(5000L)
            confirmWipe = false
        }
    }

    // S23: Local slider draft values persisted on onValueChangeFinished (with clean rounding).
    var vadDraft by remember(settings.vadSilenceMs) { mutableFloatStateOf(settings.vadSilenceMs.coerceIn(550, 1100).toFloat()) }
    var threadsDraft by remember(settings.llmThreads) { mutableFloatStateOf(settings.llmThreads.coerceIn(0, 12).toFloat()) }
    var maxTokensDraft by remember(settings.llmMaxTokens) { mutableFloatStateOf(settings.llmMaxTokens.coerceIn(128, 2048).toFloat()) }
    var tempDraft by remember(settings.llmTemperature) { mutableFloatStateOf(settings.llmTemperature.coerceIn(0.0f, 1.5f)) }
    var topPDraft by remember(settings.llmTopP) { mutableFloatStateOf(settings.llmTopP.coerceIn(0.1f, 1.0f)) }
    var repeatPenaltyDraft by remember(settings.llmRepeatPenalty) { mutableFloatStateOf(settings.llmRepeatPenalty.coerceIn(1.0f, 1.4f)) }

    BackHandler { onNavigateBackToChat() }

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
                text = "Settings",
                style = MaterialTheme.typography.titleLarge,
                color = spec.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f)
            )
            NeuSurface(
                depth = 1,
                shape = CircleShape,
                cornerRadiusDp = 24.dp,
                contentAlignment = Alignment.Center,
                onClick = onOpenSetupWizard,
                modifier = Modifier.testTag("settings_reopen_wizard_button")
            ) {
                Text(
                    text = "Wizard",
                    style = MaterialTheme.typography.labelLarge,
                    color = spec.accentText,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Group 1: Appearance
            item(key = "grp_appearance") {
                NeuSurface(
                    depth = 1,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Appearance · Neo 3D Neumorphism",
                            style = MaterialTheme.typography.titleMedium,
                            color = spec.primaryText
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SkyThemeMode.entries.forEach { mode ->
                                val selected = settings.themeMode == mode
                                NeuSurface(
                                    depth = if (selected) -1 else 1,
                                    pressed = selected,
                                    shape = CircleShape,
                                    cornerRadiusDp = 20.dp,
                                    onClick = { onUpdateSettings { it.copy(themeMode = mode) } },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("theme_mode_${mode.id}"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = mode.displayName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) spec.accentText else spec.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 12.dp)
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            SkyThemePreset.entries.forEach { preset ->
                                val selected = settings.themePreset == preset
                                NeuSurface(
                                    depth = if (selected) -1 else 1,
                                    pressed = selected,
                                    shape = CircleShape,
                                    cornerRadiusDp = 20.dp,
                                    onClick = { onUpdateSettings { it.copy(themePreset = preset) } },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("theme_preset_${preset.id}"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = preset.displayName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) spec.accentText else spec.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Group 2: Chat Intelligence & Persistent Memory
            item(key = "grp_chat_memory") {
                NeuSurface(
                    depth = 1,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Chat Speed & Memory",
                            style = MaterialTheme.typography.titleMedium,
                            color = spec.primaryText
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Live Prompt Prefill (while typing)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.primaryText
                                )
                                Text(
                                    text = "Optional: warms KV cache as you type (off by default to reduce CPU contention)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.mutedText
                                )
                            }
                            NeuSurface(
                                depth = if (settings.promptPrefillWhileTyping) -1 else 1,
                                shape = CircleShape,
                                cornerRadiusDp = 18.dp,
                                contentAlignment = Alignment.Center,
                                onClick = {
                                    onUpdateSettings {
                                        it.copy(promptPrefillWhileTyping = !it.promptPrefillWhileTyping)
                                    }
                                },
                                modifier = Modifier.testTag("settings_prefill_toggle")
                            ) {
                                Text(
                                    text = if (settings.promptPrefillWhileTyping) "ON" else "OFF",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (settings.promptPrefillWhileTyping) spec.accentText else spec.mutedText,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Use Saved Memories in Chat",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = spec.primaryText
                                )
                                Text(
                                    text = "Always skipped in Ghost Mode for privacy",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = spec.mutedText
                                )
                            }
                            NeuSurface(
                                depth = if (settings.memoryEnabled) -1 else 1,
                                shape = CircleShape,
                                cornerRadiusDp = 18.dp,
                                contentAlignment = Alignment.Center,
                                onClick = {
                                    onUpdateSettings { it.copy(memoryEnabled = !it.memoryEnabled) }
                                },
                                modifier = Modifier.testTag("settings_memory_toggle")
                            ) {
                                Text(
                                    text = if (settings.memoryEnabled) "ON" else "OFF",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (settings.memoryEnabled) spec.accentText else spec.mutedText,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }

                        NeuSurface(
                            depth = 1,
                            shape = CircleShape,
                            cornerRadiusDp = 20.dp,
                            contentAlignment = Alignment.Center,
                            onClick = onOpenMemory,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_open_memory_button")
                        ) {
                            Text(
                                text = "Open Memory Manager",
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.accentText,
                                maxLines = 1,
                                modifier = Modifier.padding(vertical = 12.dp)
                            )
                        }
                    }
                }
            }

            // Group 3: Voice & Assistant
            item(key = "grp_voice") {
                NeuSurface(
                    depth = 1,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Voice & Assistant",
                            style = MaterialTheme.typography.titleMedium,
                            color = spec.primaryText
                        )

                        SiriWakeStyle.entries.forEach { style ->
                            val selected = settings.siriWakeStyle == style
                            NeuSurface(
                                depth = if (selected) -1 else 1,
                                pressed = selected,
                                shape = RoundedCornerShape(18.dp),
                                cornerRadiusDp = 18.dp,
                                onClick = { onUpdateSettings { it.copy(siriWakeStyle = style) } },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("wake_style_${style.id}")
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Text(
                                        text = style.displayName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) spec.accentText else spec.primaryText
                                    )
                                    Text(
                                        text = style.subtitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = spec.mutedText
                                    )
                                }
                            }
                        }

                        ModelRoleSlot.entries.forEach { slot ->
                            val active = installedModels.firstOrNull {
                                it.roleSlot == slot.id && it.isActiveDefault
                            } ?: installedModels.firstOrNull { it.roleSlot == slot.id }

                            NeuSurface(
                                depth = -1,
                                useCachedShadowForList = true,
                                shape = RoundedCornerShape(14.dp),
                                cornerRadiusDp = 14.dp,
                                onClick = {
                                    if (active != null && !active.isActiveDefault) {
                                        onSelectDefaultModel(active)
                                    } else {
                                        onOpenModelHub()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = slot.displayName,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.mutedText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = active?.displayName ?: "Not installed",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (active != null) spec.accentText else spec.warningText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = if (active != null && !active.isActiveDefault) "Set Active" else "Manage",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = spec.mutedText,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }

                        // S16 + S23: Honest note about Android SpeechRecognizer endpointing + smooth drag commit.
                        Column {
                            Text(
                                text = "PCM VAD Silence Endpoint: ${vadDraft.roundToInt()} ms",
                                style = MaterialTheme.typography.labelLarge,
                                color = spec.primaryText
                            )
                            Text(
                                text = "Reserved for direct PCM capture (Android SpeechRecognizer uses system endpointing).",
                                style = MaterialTheme.typography.labelMedium,
                                color = spec.mutedText
                            )
                            Slider(
                                value = vadDraft,
                                onValueChange = { vadDraft = it },
                                onValueChangeFinished = {
                                    val snapped = vadDraft.roundToInt().coerceIn(550, 1100)
                                    onUpdateSettings { it.copy(vadSilenceMs = snapped) }
                                },
                                valueRange = 550f..1100f,
                                colors = sliderColors
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Speak Assistant Replies (Android TTS)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = spec.primaryText,
                                modifier = Modifier.weight(1f)
                            )
                            NeuSurface(
                                depth = if (settings.ttsEnabled) -1 else 1,
                                shape = CircleShape,
                                cornerRadiusDp = 18.dp,
                                contentAlignment = Alignment.Center,
                                onClick = { onUpdateSettings { it.copy(ttsEnabled = !it.ttsEnabled) } }
                            ) {
                                Text(
                                    text = if (settings.ttsEnabled) "ON" else "OFF",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (settings.ttsEnabled) spec.accentText else spec.mutedText,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Group 4: Tasks & Risk-Tier Controls Header (S21: tools rendered as separate LazyColumn items)
            item(key = "grp_tasks_header") {
                NeuSurface(
                    depth = 1,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp) // S24
                            .clickable { showTasksConfig = !showTasksConfig }
                            .padding(18.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Device Tasks & Tier 2 Controls (${SkyToolCatalog.BuiltInTools.size})",
                                style = MaterialTheme.typography.titleMedium,
                                color = spec.primaryText
                            )
                            Text(
                                text = "Per-task on/off & instant toggle for calls/SMS",
                                style = MaterialTheme.typography.bodyMedium,
                                color = spec.mutedText
                            )
                        }
                        Icon(
                            imageVector = if (showTasksConfig) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = "Toggle task settings",
                            tint = spec.primaryText
                        )
                    }
                }
            }

            if (showTasksConfig) {
                // S21: Lazy item per tool avoids composing all 24 cards at once.
                items(SkyToolCatalog.BuiltInTools, key = { "tool_cfg_${it.name}" }) { tool ->
                    val isEnabled = tool.name !in settings.disabledTools
                    val isTier2 = tool.riskTier == ToolRiskTier.TIER_2
                    val runInstantly = tool.name in settings.instantTier2Tools

                    NeuSurface(
                        depth = -1,
                        useCachedShadowForList = true,
                        shape = RoundedCornerShape(16.dp),
                        cornerRadiusDp = 16.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${tool.title} (${tool.riskTier.displayName})",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.primaryText
                                    )
                                    Text(
                                        text = if (tool.isReversible) "Reversible (Supports Undo)" else "Non-reversible",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.mutedText
                                    )
                                }
                                NeuSurface(
                                    depth = if (isEnabled) -1 else 1,
                                    useCachedShadowForList = true,
                                    shape = CircleShape,
                                    cornerRadiusDp = 16.dp,
                                    contentAlignment = Alignment.Center,
                                    onClick = {
                                        onUpdateSettings { state ->
                                            val next = if (isEnabled) {
                                                state.disabledTools + tool.name
                                            } else {
                                                state.disabledTools - tool.name
                                            }
                                            state.copy(disabledTools = next)
                                        }
                                    }
                                ) {
                                    Text(
                                        text = if (isEnabled) "Enabled" else "Off",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (isEnabled) spec.successText else spec.mutedText,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                    )
                                }
                            }

                            if (isTier2) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Run instantly (skip 3s countdown)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isEnabled) spec.warningText else spec.mutedText,
                                        modifier = Modifier.weight(1f)
                                    )
                                    // S24: Disable Instant override when tool itself is Off.
                                    NeuSurface(
                                        depth = if (runInstantly) -1 else 1,
                                        enabled = isEnabled,
                                        useCachedShadowForList = true,
                                        shape = CircleShape,
                                        cornerRadiusDp = 16.dp,
                                        contentAlignment = Alignment.Center,
                                        onClick = {
                                            onUpdateSettings { state ->
                                                val next = if (runInstantly) {
                                                    state.instantTier2Tools - tool.name
                                                } else {
                                                    state.instantTier2Tools + tool.name
                                                }
                                                state.copy(instantTier2Tools = next)
                                            }
                                        },
                                        modifier = Modifier.testTag("tier2_instant_${tool.name}")
                                    ) {
                                        Text(
                                            text = if (runInstantly) "Instant" else "3s Countdown",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (runInstantly && isEnabled) spec.warningText else spec.accentText,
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

            // Group 5: Advanced
            item(key = "grp_advanced") {
                NeuSurface(
                    depth = 1,
                    shape = RoundedCornerShape(24.dp),
                    cornerRadiusDp = 24.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp) // S24
                                .clickable { showAdvanced = !showAdvanced }
                                .testTag("settings_advanced_toggle"),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Advanced (Speed, Sampling & Data)",
                                style = MaterialTheme.typography.titleMedium,
                                color = spec.primaryText,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = "Toggle Advanced Settings",
                                tint = spec.primaryText
                            )
                        }

                        if (showAdvanced) {
                            if (!sysInfo.isNullOrBlank() || !modelInfo.isNullOrBlank()) {
                                NeuSurface(
                                    depth = -1,
                                    shape = RoundedCornerShape(14.dp),
                                    cornerRadiusDp = 14.dp,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = "llama.cpp Runtime Diagnostics",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = spec.accentText
                                        )
                                        if (!sysInfo.isNullOrBlank()) {
                                            Text(
                                                text = sysInfo ?: "",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = spec.mutedText
                                            )
                                        }
                                        if (!modelInfo.isNullOrBlank()) {
                                            Text(
                                                text = "Loaded: $modelInfo",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = spec.primaryText
                                            )
                                        }
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Flash Attention (AUTO)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = spec.primaryText
                                    )
                                    Text(
                                        text = "Faster long-prompt prefill and lower KV RAM",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = spec.mutedText
                                    )
                                }
                                NeuSurface(
                                    depth = if (settings.llmFlashAttn) -1 else 1,
                                    shape = CircleShape,
                                    cornerRadiusDp = 18.dp,
                                    contentAlignment = Alignment.Center,
                                    onClick = {
                                        onUpdateSettings { it.copy(llmFlashAttn = !it.llmFlashAttn) }
                                    },
                                    modifier = Modifier.testTag("settings_flash_attn_toggle")
                                ) {
                                    Text(
                                        text = if (settings.llmFlashAttn) "ON" else "OFF",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (settings.llmFlashAttn) spec.accentText else spec.mutedText,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                    )
                                }
                            }

                            Column {
                                val threadVal = threadsDraft.roundToInt().coerceIn(0, 12)
                                val threadLabel = if (threadVal <= 0) "Auto (2–4 perf cores)" else "$threadVal"
                                Text(
                                    text = "CPU Threads: $threadLabel",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.primaryText
                                )
                                Slider(
                                    value = threadsDraft,
                                    onValueChange = { threadsDraft = it },
                                    onValueChangeFinished = {
                                        onUpdateSettings { it.copy(llmThreads = threadsDraft.roundToInt().coerceIn(0, 12)) }
                                    },
                                    valueRange = 0f..12f,
                                    steps = 11,
                                    colors = sliderColors
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Context Window: ${settings.llmContextSize} tokens",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.primaryText
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf(1024, 2048, 4096, 8192).forEach { ctxSize ->
                                        val selected = settings.llmContextSize == ctxSize
                                        NeuSurface(
                                            depth = if (selected) -1 else 1,
                                            pressed = selected,
                                            shape = CircleShape,
                                            cornerRadiusDp = 18.dp,
                                            contentAlignment = Alignment.Center,
                                            onClick = {
                                                onUpdateSettings { it.copy(llmContextSize = ctxSize) }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(
                                                text = "$ctxSize",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) spec.accentText else spec.primaryText,
                                                maxLines = 1,
                                                modifier = Modifier.padding(vertical = 8.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            Column {
                                val maxTokRounded = ((maxTokensDraft / 64f).roundToInt() * 64).coerceIn(128, 2048)
                                Text(
                                    text = "Max Output Tokens: $maxTokRounded",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.primaryText
                                )
                                Slider(
                                    value = maxTokensDraft,
                                    onValueChange = { maxTokensDraft = it },
                                    onValueChangeFinished = {
                                        val snapped = ((maxTokensDraft / 64f).roundToInt() * 64).coerceIn(128, 2048)
                                        onUpdateSettings { it.copy(llmMaxTokens = snapped) }
                                    },
                                    valueRange = 128f..2048f,
                                    colors = sliderColors
                                )
                            }

                            Column {
                                Text(
                                    text = String.format(Locale.US, "Temperature: %.2f", tempDraft),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.primaryText
                                )
                                Slider(
                                    value = tempDraft,
                                    onValueChange = { tempDraft = it },
                                    onValueChangeFinished = {
                                        onUpdateSettings { it.copy(llmTemperature = tempDraft.coerceIn(0.0f, 1.5f)) }
                                    },
                                    valueRange = 0.0f..1.5f,
                                    colors = sliderColors
                                )
                            }

                            Column {
                                Text(
                                    text = String.format(Locale.US, "Top-P: %.2f", topPDraft),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.primaryText
                                )
                                Slider(
                                    value = topPDraft,
                                    onValueChange = { topPDraft = it },
                                    onValueChangeFinished = {
                                        onUpdateSettings { it.copy(llmTopP = topPDraft.coerceIn(0.1f, 1.0f)) }
                                    },
                                    valueRange = 0.1f..1.0f,
                                    colors = sliderColors
                                )
                            }

                            Column {
                                Text(
                                    text = String.format(Locale.US, "Repeat Penalty: %.2f", repeatPenaltyDraft),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = spec.primaryText
                                )
                                Slider(
                                    value = repeatPenaltyDraft,
                                    onValueChange = { repeatPenaltyDraft = it },
                                    onValueChangeFinished = {
                                        onUpdateSettings { it.copy(llmRepeatPenalty = repeatPenaltyDraft.coerceIn(1.0f, 1.4f)) }
                                    },
                                    valueRange = 1.0f..1.4f,
                                    colors = sliderColors
                                )
                            }

                            NeuSurface(
                                depth = 1,
                                shape = CircleShape,
                                cornerRadiusDp = 20.dp,
                                onClick = onOpenPlayground,
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Science,
                                        contentDescription = null,
                                        tint = spec.accentText
                                    )
                                    Text(
                                        text = "Open Tool Playground",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = spec.accentText,
                                        maxLines = 1
                                    )
                                }
                            }

                            // S18: Explicit scope label + auto-timeout + Cancel action when armed.
                            if (confirmWipe) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    NeuSurface(
                                        depth = 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        onClick = { confirmWipe = false },
                                        modifier = Modifier.weight(1f),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "Cancel",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = spec.mutedText,
                                            maxLines = 1,
                                            modifier = Modifier.padding(vertical = 12.dp)
                                        )
                                    }
                                    NeuSurface(
                                        depth = 1,
                                        shape = CircleShape,
                                        cornerRadiusDp = 20.dp,
                                        onClick = {
                                            confirmWipe = false
                                            onWipeAllData()
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("settings_wipe_all_data_button"),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "Confirm Wipe",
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
                                    cornerRadiusDp = 20.dp,
                                    onClick = { confirmWipe = true },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("settings_wipe_all_data_button"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteForever,
                                            contentDescription = null,
                                            tint = spec.errorText
                                        )
                                        Text(
                                            text = "Wipe Chats, To-Dos, Notes, Memories, Logs, Models & Keys",
                                            style = MaterialTheme.typography.labelMedium,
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
    }
}

@Composable
fun AboutSkyScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spec = SkyTheme.spec
    BackHandler { onBack() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(spec.bg)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding() // VA2
            .verticalScroll(rememberScrollState()) // S19
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            NeuSurface(
                depth = 1,
                shape = CircleShape,
                cornerRadiusDp = 24.dp,
                onClick = onBack,
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = spec.primaryText
                )
            }
            Text(
                text = "About Sky",
                style = MaterialTheme.typography.titleLarge,
                color = spec.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        NeuSurface(
            depth = 1,
            shape = RoundedCornerShape(24.dp),
            cornerRadiusDp = 24.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SkyEmblem(size = 84.dp, animateFloat = true)
                Text(
                    text = "Sky · On-Device Android Assistant",
                    style = MaterialTheme.typography.titleLarge,
                    color = spec.primaryText,
                    textAlign = TextAlign.Center
                )
                // VA5: Accurate description noting Android SpeechRecognizer fallback behavior.
                Text(
                    text = "Package: com.sky.assistant · Local-First AI Assistant",
                    style = MaterialTheme.typography.labelMedium,
                    color = spec.accentText,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "• Speech Input: Android SpeechRecognizer (prefers on-device recognition on Android 13+ when supported; falls back to the system recognizer if unavailable)\n" +
                        "• Task & Embedding Engine: Local intent router & 384-d semantic vectors (native Needle/Whistle stub ready for libneedle.a)\n" +
                        "• Conversational Reply Engine: llama.cpp JNI (libllama_jni.so) with KV cache reuse, Flash Attention AUTO, OpenMP support, and dynamic perf-core threads\n" +
                        "• Memory: Persistent on-device Room database (always skipped in Ghost Mode)\n" +
                        "• Privacy: Zero Sky analytics or telemetry. Network is used only for Hugging Face downloads, OAuth sign-in, and explicit web searches.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = spec.mutedText
                )
            }
        }
    }
}

private fun isPermGranted(context: Context, perm: String): Boolean {
    return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}

private fun safeStartSettings(context: Context, action: String, dataUri: Uri? = null) {
    try {
        val intent = Intent(action).apply {
            if (dataUri != null) data = dataUri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    } catch (_: Throwable) {
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
    }
}
