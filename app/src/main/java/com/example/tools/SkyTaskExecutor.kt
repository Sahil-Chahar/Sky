package com.example.tools

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.example.assistant.SkyAccessibilityService
import com.example.data.local.TaskExecutionLogEntity
import com.example.data.local.safeTake
import com.example.data.repository.SkyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class TaskExecutionOutcome(
    val toolName: String,
    val title: String,
    val spokenSummary: String,
    val executionPathUsed: String,
    val isReversible: Boolean,
    val undoPayloadJson: String? = null,
    val shortcutActionLabel: String? = null,
    val missingPermissionFixAction: String? = null,
    val logId: Long = -1L
)

/**
 * Executes device actions on `Dispatchers.IO` (T4) with real error reporting (no fake successes,
 * T6-T8), atomic Undo claiming (T9), Ghost Mode enforcement (T12, T13, VC5), lockscreen guards
 * for personal memory & Tier-2 tools (X1, A24), and hardened phone/contact resolution (T10, T16).
 */
class SkyTaskExecutor(
    context: Context,
    private val repository: SkyRepository,
    private val onNoteCreatedForEmbedding: ((noteId: Long, body: String) -> Unit)? = null,
    private val onMemoryCreatedForEmbedding: ((memoryId: Long, content: String) -> Unit)? = null
) {
    private val appContext: Context = context.applicationContext

    @Volatile
    private var currentTorchState: Boolean = false

    @Volatile
    private var torchCallbackRegistered: Boolean = false

    private val torchLock = Any()

    private fun ensureTorchCallback() {
        if (torchCallbackRegistered) return
        synchronized(torchLock) {
            if (torchCallbackRegistered) return
            try {
                val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
                cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        currentTorchState = enabled
                    }
                }, android.os.Handler(android.os.Looper.getMainLooper()))
                torchCallbackRegistered = true
            } catch (_: Throwable) {
            }
        }
    }

    private fun isDeviceLocked(): Boolean {
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked ?: true
    }

    suspend fun executeToolCall(
        transcript: String,
        call: ParsedToolCall,
        sttLatencyMs: Long,
        needleLatencyMs: Long,
        isGhostMode: Boolean
    ): TaskExecutionOutcome = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val normalizedName = call.toolName.lowercase(Locale.ROOT)
        val toolDef = SkyToolCatalog.byName(normalizedName)

        // X1 / A24: Enforce lockscreen guard inside executor too so callers cannot bypass routing.
        if (isDeviceLocked() && normalizedName in LOCKSCREEN_BLOCKED_TOOLS) {
            return@withContext TaskExecutionOutcome(
                toolName = normalizedName,
                title = "Unlock Required",
                spokenSummary = "Unlock your phone first to run ${toolDef?.title ?: normalizedName}.",
                executionPathUsed = "Lockscreen Security Gate",
                isReversible = false
            )
        }

        val outcome = when (normalizedName) {
            "set_alarm" -> runSetAlarm(call.arguments)
            "set_timer" -> runSetTimer(call.arguments)
            "create_calendar_event" -> runCreateCalendarEvent(call.arguments)
            "open_app" -> runOpenApp(call.arguments)
            "place_call" -> runPlaceCall(call.arguments)
            "send_sms" -> runSendSms(call.arguments)
            "flashlight" -> runFlashlight(call.arguments)
            "volume" -> runVolume(call.arguments)
            "brightness" -> runBrightness(call.arguments)
            "do_not_disturb" -> runDoNotDisturb(call.arguments)
            "wifi_toggle" -> runWifiToggle(call.arguments)
            "bluetooth_toggle" -> runBluetoothToggle(call.arguments)
            "navigate_to" -> runNavigateTo(call.arguments)
            "web_search" -> runWebSearch(call.arguments)
            "media_control" -> runMediaControl(call.arguments)
            "add_task" -> runAddTask(call.arguments, isGhostMode)
            "list_tasks" -> runListTasks()
            "complete_task" -> runCompleteTask(call.arguments, isGhostMode)
            "take_note" -> runTakeNote(call.arguments, isGhostMode)
            "battery_status" -> runBatteryStatus()
            "current_time" -> runCurrentTime()
            "remember_fact" -> runRememberFact(call.arguments, isGhostMode)
            "recall_memory" -> runRecallMemory(call.arguments)
            "forget_memory" -> runForgetMemory(call.arguments, isGhostMode)
            else -> TaskExecutionOutcome(
                toolName = normalizedName,
                title = toolDef?.title ?: call.toolName,
                spokenSummary = "Action ${call.toolName} is not recognized.",
                executionPathUsed = "None",
                isReversible = false
            )
        }

        val execLatencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val logId = repository.recordTaskLog(
            log = TaskExecutionLogEntity(
                transcript = transcript,
                toolName = normalizedName,
                argumentsJson = call.argumentsJson,
                riskTier = toolDef?.riskTier?.id ?: "tier_1",
                confidence = if (call.confidence.isFinite()) call.confidence else 0f,
                resultSummary = outcome.spokenSummary,
                executionPathUsed = outcome.executionPathUsed,
                sttLatencyMs = sttLatencyMs,
                needleLatencyMs = needleLatencyMs,
                executionLatencyMs = execLatencyMs,
                isReversible = outcome.isReversible,
                undoPayloadJson = outcome.undoPayloadJson,
                shortcutActionLabel = outcome.shortcutActionLabel
            ),
            isGhostMode = isGhostMode
        )

        val reallyReversible = outcome.isReversible && logId > 0L
        outcome.copy(
            isReversible = reallyReversible,
            undoPayloadJson = if (reallyReversible) outcome.undoPayloadJson else null,
            logId = logId
        )
    }

    /**
     * T9 + VC5: Atomically claims the undo slot before mutating state so double-taps cannot
     * duplicate restores, releases the claim on failure, checks real OS return values, and
     * respects [isGhostMode] when restoring memories.
     */
    suspend fun undoExecutedTask(logId: Long, isGhostMode: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val log = repository.getTaskLogById(logId) ?: return@withContext "Task log not found."
            if (!log.isReversible || log.isUndone || log.undoPayloadJson.isNullOrBlank()) {
                return@withContext "This action cannot be undone."
            }
            val json = try {
                JSONObject(log.undoPayloadJson)
            } catch (_: Throwable) {
                return@withContext "Invalid undo data."
            }

            if (!repository.tryClaimTaskLogUndo(logId)) {
                return@withContext "This action has already been undone."
            }

            var succeeded = false
            val message = try {
                when (log.toolName.lowercase(Locale.ROOT)) {
                    "flashlight" -> {
                        val prev = json.optBoolean("previousTorch", false)
                        succeeded = setTorchInternal(prev)
                        if (succeeded) {
                            "Undid flashlight (${if (prev) "restored ON" else "turned OFF"})."
                        } else {
                            "Could not restore flashlight state."
                        }
                    }

                    "volume" -> {
                        val stream = json.optInt("stream", AudioManager.STREAM_MUSIC)
                        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        val maxIdx = am.getStreamMaxVolume(stream).coerceAtLeast(0)
                        val prevIndex = json.optInt("previousIndex", 0).coerceIn(0, maxIdx)
                        am.setStreamVolume(stream, prevIndex, 0)
                        succeeded = true
                        "Restored previous volume level."
                    }

                    "brightness" -> {
                        if (!Settings.System.canWrite(appContext)) {
                            "Write Settings permission was revoked; could not restore brightness."
                        } else {
                            val prevBrightness = json.optInt("previousBrightness", 128).coerceIn(0, 255)
                            val ok = Settings.System.putInt(
                                appContext.contentResolver,
                                Settings.System.SCREEN_BRIGHTNESS,
                                prevBrightness
                            )
                            if (json.has("previousMode")) {
                                val prevMode = json.optInt(
                                    "previousMode",
                                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                                )
                                Settings.System.putInt(
                                    appContext.contentResolver,
                                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                                    prevMode
                                )
                            }
                            succeeded = ok
                            if (ok) "Restored screen brightness." else "Could not restore screen brightness."
                        }
                    }

                    "do_not_disturb" -> {
                        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        if (!nm.isNotificationPolicyAccessGranted) {
                            "DND policy access was revoked; could not restore Do Not Disturb."
                        } else {
                            val prevFilter = json.optInt(
                                "previousFilter",
                                NotificationManager.INTERRUPTION_FILTER_ALL
                            )
                            nm.setInterruptionFilter(prevFilter)
                            succeeded = true
                            "Restored Do Not Disturb setting."
                        }
                    }

                    "add_task" -> {
                        val todoId = json.optLong("todoId", -1L)
                        if (todoId > 0L) {
                            repository.deleteTodo(todoId)
                            succeeded = true
                            "Removed added to-do item."
                        } else {
                            "Invalid task ID; could not undo."
                        }
                    }

                    "complete_task" -> {
                        val todoId = json.optLong("todoId", -1L)
                        if (todoId > 0L) {
                            repository.setTodoCompleted(todoId, false)
                            succeeded = true
                            "Marked to-do item as active again."
                        } else {
                            "Invalid task ID; could not undo."
                        }
                    }

                    "take_note" -> {
                        val noteId = json.optLong("noteId", -1L)
                        if (noteId > 0L) {
                            repository.deleteNote(noteId)
                            succeeded = true
                            "Deleted saved note."
                        } else {
                            "Invalid note ID; could not undo."
                        }
                    }

                    "create_calendar_event" -> {
                        val eventId = json.optLong("eventId", -1L)
                        if (eventId <= 0L) {
                            "Invalid calendar event ID; could not undo."
                        } else {
                            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
                            val deleted = appContext.contentResolver.delete(uri, null, null)
                            succeeded = deleted > 0
                            if (succeeded) "Removed calendar event." else "Calendar event no longer exists."
                        }
                    }

                    "remember_fact" -> {
                        val memoryId = json.optLong("memoryId", -1L)
                        if (memoryId > 0L) {
                            repository.deleteMemory(memoryId)
                            succeeded = true
                            "Removed saved memory."
                        } else {
                            "Invalid memory ID; could not undo."
                        }
                    }

                    "forget_memory" -> {
                        // VC5: Never re-insert or queue embeddings during Ghost Mode.
                        if (isGhostMode) {
                            "Ghost Mode is on — exit Ghost Mode to restore this memory."
                        } else {
                            val content = json.optString("content", "")
                            val category = json.optString("category", "fact")
                            val source = json.optString("source", "manual")
                            val wasEnabled = json.optBoolean("isEnabled", true)
                            if (content.isNotBlank()) {
                                val restoredId = repository.addMemory(content, category, source = source)
                                if (restoredId > 0L) {
                                    if (!wasEnabled) {
                                        repository.setMemoryEnabled(restoredId, false)
                                    } else {
                                        onMemoryCreatedForEmbedding?.invoke(restoredId, content)
                                    }
                                    succeeded = true
                                    "Restored forgotten memory."
                                } else {
                                    succeeded = restoredId == 0L // already exists
                                    if (succeeded) "Memory is already saved." else "Could not restore memory."
                                }
                            } else {
                                "Invalid memory content; could not undo."
                            }
                        }
                    }

                    else -> "Undo is not supported for ${log.toolName}."
                }
            } catch (e: Throwable) {
                succeeded = false
                "Could not complete Undo: ${e.message ?: e.javaClass.simpleName}"
            }

            if (!succeeded) {
                repository.releaseTaskLogUndoClaim(logId)
            }
            message
        }

    fun launchShortcutAction(toolName: String) {
        try {
            val intent = when (toolName.lowercase(Locale.ROOT)) {
                "set_alarm" -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
                "set_timer" -> Intent(AlarmClock.ACTION_SHOW_TIMERS)
                "navigate_to" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                "web_search" -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
                else -> null
            }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) {
                appContext.startActivity(intent)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Shortcut launch failed for $toolName: ${t.javaClass.simpleName}")
        }
    }

    private fun runSetAlarm(args: Map<String, String>): TaskExecutionOutcome {
        val rawHour = args["hour"]?.toIntOrNull()
        val rawMin = args["minute"]?.toIntOrNull() ?: 0
        if (rawHour == null || rawHour !in 0..23 || rawMin !in 0..59) {
            return TaskExecutionOutcome(
                toolName = "set_alarm",
                title = "Invalid Alarm Time",
                spokenSummary = "Please specify a valid alarm time (hour 0–23 and minute 0–59).",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val label = args["label"]?.trim()?.ifBlank { "Sky Alarm" } ?: "Sky Alarm"
        val timeFormatted = String.format(Locale.US, "%02d:%02d", rawHour, rawMin)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, rawHour)
            putExtra(AlarmClock.EXTRA_MINUTES, rawMin)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            appContext.startActivity(intent)
            TaskExecutionOutcome(
                toolName = "set_alarm",
                title = "Alarm Set · $timeFormatted",
                spokenSummary = "Alarm set for $timeFormatted ($label).",
                executionPathUsed = "AlarmClock.ACTION_SET_ALARM (EXTRA_SKIP_UI)",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "set_alarm",
                title = "Alarm Failed",
                spokenSummary = "Could not open Clock app to set alarm: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "AlarmClock Intent (failed)",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        }
    }

    private fun runSetTimer(args: Map<String, String>): TaskExecutionOutcome {
        val seconds = args["seconds"]?.toIntOrNull()
        if (seconds == null || seconds <= 0 || seconds > 86_400) {
            return TaskExecutionOutcome(
                toolName = "set_timer",
                title = "Invalid Timer Duration",
                spokenSummary = "Please specify a timer duration between 1 second and 24 hours.",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val label = args["label"]?.trim()?.ifBlank { "Sky Timer" } ?: "Sky Timer"
        val mins = seconds / 60
        val remSec = seconds % 60
        val durationText = if (mins > 0) "${mins}m ${remSec}s" else "${seconds}s"
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            appContext.startActivity(intent)
            TaskExecutionOutcome(
                toolName = "set_timer",
                title = "Timer Started · $durationText",
                spokenSummary = "Timer started for $durationText.",
                executionPathUsed = "AlarmClock.ACTION_SET_TIMER (EXTRA_SKIP_UI)",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "set_timer",
                title = "Timer Failed",
                spokenSummary = "Could not open Clock app to start timer: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "AlarmClock Timer Intent (failed)",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        }
    }

    // T1: Catch all exceptions, guard Long overflow, never hardcode calendarId=1L, check null URI.
    private fun runCreateCalendarEvent(args: Map<String, String>): TaskExecutionOutcome {
        val title = args["title"]?.trim()?.ifBlank { "Sky Event" } ?: "Sky Event"
        val offsetMins = (args["start_offset_minutes"]?.toLongOrNull() ?: 60L).coerceIn(-525_600L, 5_256_000L)
        val durationMins = (args["duration_minutes"]?.toLongOrNull() ?: 30L).coerceIn(1L, 10_080L)
        val startMillis = System.currentTimeMillis() + offsetMins * 60_000L
        val endMillis = startMillis + durationMins * 60_000L

        return try {
            val calendarId = findPrimaryCalendarId()
                ?: return openCalendarFallback(title, startMillis, endMillis, "No writable calendar found")
            val values = ContentValues().apply {
                put(CalendarContract.Events.DTSTART, startMillis)
                put(CalendarContract.Events.DTEND, endMillis)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            }
            val uri = appContext.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            val eventId = uri?.lastPathSegment?.toLongOrNull() ?: -1L
            if (uri == null || eventId <= 0L) {
                return openCalendarFallback(title, startMillis, endMillis, "Calendar insert returned no event ID")
            }
            val undoJson = JSONObject().put("eventId", eventId).toString()
            TaskExecutionOutcome(
                toolName = "create_calendar_event",
                title = "Calendar · $title",
                spokenSummary = "Scheduled \"$title\" on your calendar.",
                executionPathUsed = "CalendarContract.Events Direct Insert",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } catch (_: SecurityException) {
            openCalendarFallback(title, startMillis, endMillis, null, missingPermission = "WRITE_CALENDAR")
        } catch (t: Exception) {
            openCalendarFallback(title, startMillis, endMillis, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun openCalendarFallback(
        title: String,
        startMillis: Long,
        endMillis: Long,
        reason: String?,
        missingPermission: String? = null
    ): TaskExecutionOutcome {
        return try {
            val fallback = Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(fallback)
            TaskExecutionOutcome(
                toolName = "create_calendar_event",
                title = "Calendar · $title",
                spokenSummary = if (reason != null) {
                    "Opened Calendar to add \"$title\" ($reason)."
                } else {
                    "Opened calendar entry for \"$title\"."
                },
                executionPathUsed = "CalendarContract Intent Fallback",
                isReversible = false,
                missingPermissionFixAction = missingPermission
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "create_calendar_event",
                title = "Calendar Failed",
                spokenSummary = "Could not schedule \"$title\": ${reason ?: t.message ?: "no calendar app available"}.",
                executionPathUsed = "CalendarContract (failed)",
                isReversible = false,
                missingPermissionFixAction = missingPermission
            )
        }
    }

    // T7: Reject blank app_name, rank exact/prefix/word/substring matches, report real launch failures.
    private fun runOpenApp(args: Map<String, String>): TaskExecutionOutcome {
        val targetName = args["app_name"]?.trim() ?: ""
        if (targetName.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "open_app",
                title = "Missing App Name",
                spokenSummary = "Which app would you like me to open?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val pm = appContext.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveList = try {
            pm.queryIntentActivities(mainIntent, 0)
        } catch (_: Throwable) {
            emptyList()
        }

        val lowerTarget = targetName.lowercase(Locale.ROOT)
        val matched = resolveList.mapNotNull { info ->
            val label = try { info.loadLabel(pm).toString() } catch (_: Throwable) { info.activityInfo.packageName }
            val lowerLabel = label.lowercase(Locale.ROOT)
            val lowerPkg = info.activityInfo.packageName.lowercase(Locale.ROOT)
            val words = lowerLabel.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
            val score = when {
                lowerLabel == lowerTarget -> 100
                lowerLabel.startsWith(lowerTarget) -> 85
                lowerTarget in words -> 75
                lowerTarget.length >= 2 && lowerLabel.contains(lowerTarget) -> 55
                lowerTarget.length >= 3 && lowerPkg.substringAfterLast('.') == lowerTarget -> 50
                else -> 0
            }
            if (score > 0) Triple(score, label, info) else null
        }.maxByOrNull { it.first }

        return if (matched != null) {
            val (_, appLabel, info) = matched
            val launchIntent = pm.getLaunchIntentForPackage(info.activityInfo.packageName)
            if (launchIntent == null) {
                return TaskExecutionOutcome(
                    toolName = "open_app",
                    title = "Cannot Open $appLabel",
                    spokenSummary = "\"$appLabel\" does not expose a launchable activity.",
                    executionPathUsed = "PackageManager Launch (null intent)",
                    isReversible = false
                )
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                appContext.startActivity(launchIntent)
                TaskExecutionOutcome(
                    toolName = "open_app",
                    title = "Opened $appLabel",
                    spokenSummary = "Opening $appLabel.",
                    executionPathUsed = "PackageManager Launch (${info.activityInfo.packageName})",
                    isReversible = false
                )
            } catch (t: Throwable) {
                TaskExecutionOutcome(
                    toolName = "open_app",
                    title = "Failed to Open $appLabel",
                    spokenSummary = "Could not open $appLabel: ${t.message ?: t.javaClass.simpleName}.",
                    executionPathUsed = "PackageManager Launch (failed)",
                    isReversible = false
                )
            }
        } else if (lowerTarget == "settings" || lowerTarget == "system settings") {
            try {
                appContext.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                TaskExecutionOutcome(
                    toolName = "open_app",
                    title = "Opened Settings",
                    spokenSummary = "Opening system Settings.",
                    executionPathUsed = "Settings.ACTION_SETTINGS",
                    isReversible = false
                )
            } catch (t: Throwable) {
                TaskExecutionOutcome(
                    toolName = "open_app",
                    title = "Settings Failed",
                    spokenSummary = "Could not open system Settings: ${t.message ?: t.javaClass.simpleName}.",
                    executionPathUsed = "Settings.ACTION_SETTINGS (failed)",
                    isReversible = false
                )
            }
        } else {
            TaskExecutionOutcome(
                toolName = "open_app",
                title = "App · $targetName",
                spokenSummary = "Could not find an installed app matching \"$targetName\".",
                executionPathUsed = "PackageManager Lookup",
                isReversible = false
            )
        }
    }

    private fun normalizePhoneNumber(raw: String): String {
        return raw.trim()
            .replace(Regex("[\\u00A0\\u2007\\u202F\\u2000-\\u200A]"), " ")
            .replace(Regex("[\\u2010-\\u2015\\u2212]"), "-")
            .trim()
    }

    // T16: Allow '+' only at index 0, require 7..15 digits (blocks 4-6 digit short codes even with '+').
    private fun isSafeDialTarget(number: String): Boolean {
        val n = normalizePhoneNumber(number)
        if (n.isEmpty() || n.contains('*') || n.contains('#')) return false
        if (n.indexOf('+', startIndex = 1) != -1) return false
        if (!n.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }) return false
        val digits = n.count { it.isDigit() }
        return digits in 7..15
    }

    private fun isEmergencyNumber(raw: String): Boolean {
        val digitsOnly = normalizePhoneNumber(raw).filter { it.isDigit() }
        return digitsOnly in EMERGENCY_NUMBERS
    }

    private fun hasReadContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    private sealed class ContactLookupResult {
        data class Found(val displayName: String, val phoneNumber: String) : ContactLookupResult()
        data class Ambiguous(val candidates: List<String>) : ContactLookupResult()
        data object MissingPermission : ContactLookupResult()
        data object NotFound : ContactLookupResult()
    }

    private fun resolveRecipientOutcome(
        toolName: String,
        recipient: String
    ): Pair<Pair<String, String>?, TaskExecutionOutcome?> {
        // T16: Never fall through emergency numbers into contact fuzzy matching.
        if (isEmergencyNumber(recipient)) {
            return null to TaskExecutionOutcome(
                toolName = toolName,
                title = "Emergency Number Blocked",
                spokenSummary = "Please dial emergency number $recipient directly using your Phone app.",
                executionPathUsed = "Emergency Safety Gate",
                isReversible = false
            )
        }
        val normalizedRaw = normalizePhoneNumber(recipient)
        if (isSafeDialTarget(normalizedRaw)) {
            return (recipient to normalizedRaw) to null
        }
        return when (val lookup = resolveContactMatch(recipient)) {
            is ContactLookupResult.Found -> (lookup.displayName to normalizePhoneNumber(lookup.phoneNumber)) to null
            ContactLookupResult.MissingPermission -> null to TaskExecutionOutcome(
                toolName = toolName,
                title = "Contacts Permission Required",
                spokenSummary = "I need Contacts permission to look up \"$recipient\". Tap Grant Contacts below, or enter the phone number directly.",
                executionPathUsed = "Permission Check (READ_CONTACTS denied)",
                isReversible = false,
                missingPermissionFixAction = "READ_CONTACTS"
            )
            is ContactLookupResult.Ambiguous -> null to TaskExecutionOutcome(
                toolName = toolName,
                title = "Multiple Matches · $recipient",
                spokenSummary = "Found multiple contacts matching \"$recipient\": ${lookup.candidates.joinToString(", ")}. Please be more specific.",
                executionPathUsed = "Contacts Lookup (ambiguous)",
                isReversible = false
            )
            ContactLookupResult.NotFound -> null to TaskExecutionOutcome(
                toolName = toolName,
                title = "Contact not found · $recipient",
                spokenSummary = "I couldn't find a saved contact with a phone number matching \"$recipient\". Check the spelling or enter the number directly.",
                executionPathUsed = "Contacts Lookup (no match)",
                isReversible = false
            )
        }
    }

    private fun runPlaceCall(args: Map<String, String>): TaskExecutionOutcome {
        val recipient = args["recipient"]?.trim() ?: ""
        if (recipient.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "place_call",
                title = "Missing recipient",
                spokenSummary = "Who would you like to call?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val (resolved, errorOutcome) = resolveRecipientOutcome("place_call", recipient)
        if (errorOutcome != null || resolved == null) {
            return errorOutcome ?: TaskExecutionOutcome(
                toolName = "place_call",
                title = "Contact not found",
                spokenSummary = "I couldn't find a contact matching \"$recipient\".",
                executionPathUsed = "Contacts Lookup",
                isReversible = false
            )
        }
        val (label, number) = resolved
        if (!isSafeDialTarget(number)) {
            return TaskExecutionOutcome(
                toolName = "place_call",
                title = "Invalid number · $label",
                spokenSummary = "The saved number for \"$label\" cannot be dialed automatically.",
                executionPathUsed = "Number validation (blocked)",
                isReversible = false
            )
        }
        return try {
            val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(callIntent)
            TaskExecutionOutcome(
                toolName = "place_call",
                title = "Calling $label",
                spokenSummary = "Calling $label ($number) now.",
                executionPathUsed = "Intent.ACTION_CALL",
                isReversible = false
            )
        } catch (_: SecurityException) {
            try {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(dialIntent)
                TaskExecutionOutcome(
                    toolName = "place_call",
                    title = "Dialing $label",
                    spokenSummary = "Opened dialer for $label ($number). Grant Phone permission for direct calling.",
                    executionPathUsed = "Intent.ACTION_DIAL Fallback",
                    isReversible = false,
                    missingPermissionFixAction = "CALL_PHONE"
                )
            } catch (t: Throwable) {
                TaskExecutionOutcome(
                    toolName = "place_call",
                    title = "Unable to Open Dialer",
                    spokenSummary = "Could not open phone dialer for $label: ${t.message ?: "no dialer available"}.",
                    executionPathUsed = "Intent.ACTION_DIAL (failed)",
                    isReversible = false,
                    missingPermissionFixAction = "CALL_PHONE"
                )
            }
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "place_call",
                title = "Unable to place call",
                spokenSummary = "Could not place call to $label: ${t.message ?: "no dialer available"}.",
                executionPathUsed = "Intent.ACTION_CALL (failed)",
                isReversible = false
            )
        }
    }

    // T6: Separate SecurityException from other failures; verify ACTION_SENDTO launch; don't over-claim delivery.
    private fun runSendSms(args: Map<String, String>): TaskExecutionOutcome {
        val recipient = args["recipient"]?.trim() ?: ""
        val body = args["message"]?.trim() ?: ""
        if (recipient.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "send_sms",
                title = "Missing recipient",
                spokenSummary = "Who would you like to text?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        if (body.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "send_sms",
                title = "Empty message",
                spokenSummary = "What should the message say?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val (resolved, errorOutcome) = resolveRecipientOutcome("send_sms", recipient)
        if (errorOutcome != null || resolved == null) {
            return errorOutcome ?: TaskExecutionOutcome(
                toolName = "send_sms",
                title = "Contact not found",
                spokenSummary = "I couldn't find a contact matching \"$recipient\".",
                executionPathUsed = "Contacts Lookup",
                isReversible = false
            )
        }
        val (label, number) = resolved
        if (!isSafeDialTarget(number)) {
            return TaskExecutionOutcome(
                toolName = "send_sms",
                title = "Invalid number · $label",
                spokenSummary = "The saved number for \"$label\" cannot receive automated SMS.",
                executionPathUsed = "Number validation (blocked)",
                isReversible = false
            )
        }
        return try {
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appContext.getSystemService(SmsManager::class.java)
            } else {
                null
            } ?: @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = smsManager.divideMessage(body)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(number, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(number, null, body, null, null)
            }
            TaskExecutionOutcome(
                toolName = "send_sms",
                title = "Queued SMS to $label",
                spokenSummary = "Handed SMS to your carrier for $label: \"$body\".",
                executionPathUsed = "SmsManager.sendTextMessage (no delivery receipt)",
                isReversible = false
            )
        } catch (_: SecurityException) {
            openSmsComposerFallback(label, number, body, missingPermission = "SEND_SMS")
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "send_sms",
                title = "SMS Failed",
                spokenSummary = "Could not send SMS to $label: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "SmsManager (failed)",
                isReversible = false
            )
        }
    }

    private fun openSmsComposerFallback(
        label: String,
        number: String,
        body: String,
        missingPermission: String?
    ): TaskExecutionOutcome {
        return try {
            val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}"))
                .putExtra("sms_body", body)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(smsIntent)
            TaskExecutionOutcome(
                toolName = "send_sms",
                title = "SMS · $label",
                spokenSummary = "Opened messaging app with draft SMS to $label.",
                executionPathUsed = "Intent.ACTION_SENDTO Fallback",
                isReversible = false,
                missingPermissionFixAction = missingPermission
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "send_sms",
                title = "SMS Unavailable",
                spokenSummary = "Could not open messaging app for $label: ${t.message ?: "no SMS app available"}.",
                executionPathUsed = "Intent.ACTION_SENDTO (failed)",
                isReversible = false,
                missingPermissionFixAction = missingPermission
            )
        }
    }

    private fun runFlashlight(args: Map<String, String>): TaskExecutionOutcome {
        ensureTorchCallback()
        val previous = currentTorchState
        val stateArg = args["state"]?.lowercase(Locale.ROOT) ?: "toggle"
        val target = when (stateArg) {
            "on" -> true
            "off" -> false
            else -> !previous
        }
        val ok = setTorchInternal(target)
        val undoJson = JSONObject().put("previousTorch", previous).toString()
        return TaskExecutionOutcome(
            toolName = "flashlight",
            title = if (ok) "Flashlight ${if (target) "ON" else "OFF"}" else "Flashlight Unavailable",
            spokenSummary = if (ok) {
                "Turned flashlight ${if (target) "on" else "off"}."
            } else {
                "Could not toggle flashlight on this device."
            },
            executionPathUsed = "CameraManager.setTorchMode",
            isReversible = ok,
            undoPayloadJson = if (ok) undoJson else null
        )
    }

    private fun setTorchInternal(enabled: Boolean): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
            val ids = cm.cameraIdList
            val backWithFlash = ids.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(backWithFlash, enabled)
            currentTorchState = enabled
            true
        } catch (_: Throwable) {
            false
        }
    }

    // T8: Surface SecurityException (e.g., DND blocking STREAM_RING) honestly instead of faking success.
    private fun runVolume(args: Map<String, String>): TaskExecutionOutcome {
        val pct = args["level_percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 50
        val streamArg = args["stream"]?.lowercase(Locale.ROOT) ?: "media"
        val streamType = when (streamArg) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val prevIndex = am.getStreamVolume(streamType)
            val maxIndex = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val targetIndex = ((pct / 100.0) * maxIndex).toInt().coerceIn(0, maxIndex)
            am.setStreamVolume(streamType, targetIndex, 0)
            val undoJson = JSONObject()
                .put("stream", streamType)
                .put("previousIndex", prevIndex)
                .toString()
            TaskExecutionOutcome(
                toolName = "volume",
                title = "Volume · $pct%",
                spokenSummary = "Set $streamArg volume to $pct percent.",
                executionPathUsed = "AudioManager.setStreamVolume",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } catch (_: SecurityException) {
            TaskExecutionOutcome(
                toolName = "volume",
                title = "Volume Blocked by DND",
                spokenSummary = "Grant Do Not Disturb policy access to adjust $streamArg volume.",
                executionPathUsed = "AudioManager (SecurityException)",
                isReversible = false,
                missingPermissionFixAction = "DND_POLICY"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "volume",
                title = "Volume Failed",
                spokenSummary = "Could not adjust $streamArg volume: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "AudioManager (failed)",
                isReversible = false
            )
        }
    }

    // T11: Catch TOCTOU/OEM errors, check putInt boolean return, switch off auto-brightness and save mode for undo.
    private fun runBrightness(args: Map<String, String>): TaskExecutionOutcome {
        val pct = args["level_percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 75
        val targetVal = ((pct / 100.0) * 255).toInt().coerceIn(1, 255)
        if (!Settings.System.canWrite(appContext)) {
            return TaskExecutionOutcome(
                toolName = "brightness",
                title = "Brightness · Permission Needed",
                spokenSummary = "Write Settings permission is needed to change brightness silently.",
                executionPathUsed = "Fallback (Missing WRITE_SETTINGS)",
                isReversible = false,
                missingPermissionFixAction = "WRITE_SETTINGS"
            )
        }
        return try {
            val prevVal = Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val prevMode = Settings.System.getInt(
                appContext.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            var switchedToManual = false
            if (prevMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                switchedToManual = Settings.System.putInt(
                    appContext.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
            }
            val ok = Settings.System.putInt(
                appContext.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                targetVal
            )
            if (!ok) {
                if (switchedToManual) {
                    Settings.System.putInt(
                        appContext.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        prevMode
                    )
                }
                return TaskExecutionOutcome(
                    toolName = "brightness",
                    title = "Brightness Failed",
                    spokenSummary = "System refused to update screen brightness.",
                    executionPathUsed = "Settings.System.SCREEN_BRIGHTNESS (false)",
                    isReversible = false
                )
            }
            val undoJson = JSONObject()
                .put("previousBrightness", prevVal)
                .put("previousMode", prevMode)
                .toString()
            TaskExecutionOutcome(
                toolName = "brightness",
                title = "Brightness · $pct%",
                spokenSummary = "Set screen brightness to $pct percent.",
                executionPathUsed = "Settings.System.SCREEN_BRIGHTNESS",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } catch (_: SecurityException) {
            TaskExecutionOutcome(
                toolName = "brightness",
                title = "Brightness · Permission Needed",
                spokenSummary = "Write Settings permission is required to change brightness.",
                executionPathUsed = "Settings.System (SecurityException)",
                isReversible = false,
                missingPermissionFixAction = "WRITE_SETTINGS"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "brightness",
                title = "Brightness Failed",
                spokenSummary = "Could not set screen brightness: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "Settings.System (failed)",
                isReversible = false
            )
        }
    }

    // T11: Validate "on" vs "off" explicitly and catch TOCTOU/OEM errors.
    private fun runDoNotDisturb(args: Map<String, String>): TaskExecutionOutcome {
        val state = args["state"]?.trim()?.lowercase(Locale.ROOT) ?: "on"
        val enableDnd = when (state) {
            "on", "enable", "enabled", "true" -> true
            "off", "disable", "disabled", "false" -> false
            else -> return TaskExecutionOutcome(
                toolName = "do_not_disturb",
                title = "Do Not Disturb",
                spokenSummary = "Specify \"on\" or \"off\" for Do Not Disturb.",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            return TaskExecutionOutcome(
                toolName = "do_not_disturb",
                title = "Do Not Disturb",
                spokenSummary = "DND policy access is required to toggle Do Not Disturb silently.",
                executionPathUsed = "Fallback (Missing DND Policy Access)",
                isReversible = false,
                missingPermissionFixAction = "DND_POLICY"
            )
        }
        return try {
            val prevFilter = nm.currentInterruptionFilter
            val targetFilter = if (enableDnd) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            }
            nm.setInterruptionFilter(targetFilter)
            val undoJson = JSONObject().put("previousFilter", prevFilter).toString()
            TaskExecutionOutcome(
                toolName = "do_not_disturb",
                title = "Do Not Disturb ${if (enableDnd) "ON" else "OFF"}",
                spokenSummary = "Turned Do Not Disturb ${if (enableDnd) "on" else "off"}.",
                executionPathUsed = "NotificationManager.setInterruptionFilter",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } catch (_: SecurityException) {
            TaskExecutionOutcome(
                toolName = "do_not_disturb",
                title = "Do Not Disturb",
                spokenSummary = "DND policy access was denied.",
                executionPathUsed = "NotificationManager (SecurityException)",
                isReversible = false,
                missingPermissionFixAction = "DND_POLICY"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "do_not_disturb",
                title = "Do Not Disturb Failed",
                spokenSummary = "Could not update Do Not Disturb: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "NotificationManager (failed)",
                isReversible = false
            )
        }
    }

    // T3 + T8: Only use blind QS tile click when "toggle" is requested; for explicit on/off open panel honestly.
    private fun runWifiToggle(args: Map<String, String>): TaskExecutionOutcome {
        val targetState = args["state"]?.trim()?.lowercase(Locale.ROOT) ?: "toggle"
        if (targetState == "toggle") {
            val a11yUsed = SkyAccessibilityService.tryToggleQuickSettingTile("Wi-Fi", "Internet")
            if (a11yUsed) {
                return TaskExecutionOutcome(
                    toolName = "wifi_toggle",
                    title = "Wi-Fi Toggled",
                    spokenSummary = "Toggled Wi-Fi tile in Quick Settings.",
                    executionPathUsed = "Accessibility Quick Settings Tile",
                    isReversible = false
                )
            }
        }

        val panelAction = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                @Suppress("DEPRECATION")
                Settings.Panel.ACTION_WIFI
            }
            else -> Settings.ACTION_WIFI_SETTINGS
        }
        val pathLabel = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                "Settings.Panel.ACTION_INTERNET_CONNECTIVITY"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                "Settings.Panel.ACTION_WIFI"
            else -> "Settings.ACTION_WIFI_SETTINGS"
        }

        return try {
            appContext.startActivity(Intent(panelAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            TaskExecutionOutcome(
                toolName = "wifi_toggle",
                title = "Wi-Fi Connectivity Panel",
                spokenSummary = if (targetState == "on" || targetState == "off") {
                    "Opened Wi-Fi panel so you can turn Wi-Fi $targetState safely."
                } else {
                    "Opened Wi-Fi connectivity panel."
                },
                executionPathUsed = pathLabel,
                isReversible = false,
                missingPermissionFixAction = if (targetState == "toggle" && !SkyAccessibilityService.isInstanceConnected()) "ACCESSIBILITY" else null
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "wifi_toggle",
                title = "Wi-Fi Panel Failed",
                spokenSummary = "Could not open Wi-Fi settings: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "$pathLabel (failed)",
                isReversible = false
            )
        }
    }

    // T3 + T8: Same honest behavior for Bluetooth.
    private fun runBluetoothToggle(args: Map<String, String>): TaskExecutionOutcome {
        val targetState = args["state"]?.trim()?.lowercase(Locale.ROOT) ?: "toggle"
        if (targetState == "toggle") {
            val a11yUsed = SkyAccessibilityService.tryToggleQuickSettingTile("Bluetooth")
            if (a11yUsed) {
                return TaskExecutionOutcome(
                    toolName = "bluetooth_toggle",
                    title = "Bluetooth Toggled",
                    spokenSummary = "Toggled Bluetooth tile in Quick Settings.",
                    executionPathUsed = "Accessibility Quick Settings Tile",
                    isReversible = false
                )
            }
        }

        return try {
            appContext.startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            TaskExecutionOutcome(
                toolName = "bluetooth_toggle",
                title = "Bluetooth Settings",
                spokenSummary = if (targetState == "on" || targetState == "off") {
                    "Opened Bluetooth settings so you can turn Bluetooth $targetState safely."
                } else {
                    "Opened Bluetooth settings."
                },
                executionPathUsed = "Settings.ACTION_BLUETOOTH_SETTINGS",
                isReversible = false,
                missingPermissionFixAction = if (targetState == "toggle" && !SkyAccessibilityService.isInstanceConnected()) "ACCESSIBILITY" else null
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "bluetooth_toggle",
                title = "Bluetooth Settings Failed",
                spokenSummary = "Could not open Bluetooth settings: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "Settings.ACTION_BLUETOOTH_SETTINGS (failed)",
                isReversible = false
            )
        }
    }

    private fun runNavigateTo(args: Map<String, String>): TaskExecutionOutcome {
        val dest = args["destination"]?.trim() ?: ""
        if (dest.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "navigate_to",
                title = "Missing Destination",
                spokenSummary = "Where would you like to navigate?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(dest)}")
        return try {
            appContext.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            TaskExecutionOutcome(
                toolName = "navigate_to",
                title = "Navigate · $dest",
                spokenSummary = "Starting navigation to $dest.",
                executionPathUsed = "Geo Navigation Intent",
                isReversible = false,
                shortcutActionLabel = "Open Maps"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "navigate_to",
                title = "Navigation Failed",
                spokenSummary = "No maps app could open \"$dest\": ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "Geo Navigation Intent (failed)",
                isReversible = false,
                shortcutActionLabel = "Open Maps"
            )
        }
    }

    private fun runWebSearch(args: Map<String, String>): TaskExecutionOutcome {
        val query = args["query"]?.trim() ?: ""
        if (query.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "web_search",
                title = "Missing Search Query",
                spokenSummary = "What would you like me to search for?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        val uri = Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}")
        return try {
            appContext.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            TaskExecutionOutcome(
                toolName = "web_search",
                title = "Web Search · $query",
                spokenSummary = "Searching the web for \"$query\".",
                executionPathUsed = "Browser Search Intent",
                isReversible = false,
                shortcutActionLabel = "Open Browser"
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "web_search",
                title = "Web Search Failed",
                spokenSummary = "No browser app could open the search: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "Browser Search Intent (failed)",
                isReversible = false,
                shortcutActionLabel = "Open Browser"
            )
        }
    }

    private fun runMediaControl(args: Map<String, String>): TaskExecutionOutcome {
        val action = args["action"]?.trim()?.lowercase(Locale.ROOT) ?: "play_pause"
        val keyCode = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            else -> return TaskExecutionOutcome(
                toolName = "media_control",
                title = "Media Control",
                spokenSummary = "Unsupported media command \"$action\".",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            TaskExecutionOutcome(
                toolName = "media_control",
                title = "Media · ${action.replace("_", " ").uppercase(Locale.ROOT)}",
                spokenSummary = "Sent media $action command.",
                executionPathUsed = "AudioManager.dispatchMediaKeyEvent",
                isReversible = false
            )
        } catch (t: Throwable) {
            TaskExecutionOutcome(
                toolName = "media_control",
                title = "Media Control Failed",
                spokenSummary = "Could not send media command: ${t.message ?: t.javaClass.simpleName}.",
                executionPathUsed = "AudioManager.dispatchMediaKeyEvent (failed)",
                isReversible = false
            )
        }
    }

    private suspend fun runAddTask(args: Map<String, String>, isGhostMode: Boolean): TaskExecutionOutcome {
        val title = args["title"]?.trim() ?: ""
        if (title.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "add_task",
                title = "Empty Task",
                spokenSummary = "What task would you like to add?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        if (isGhostMode) {
            return TaskExecutionOutcome(
                toolName = "add_task",
                title = "Ghost Mode Active",
                spokenSummary = "Ghost Mode is on — I didn't save \"$title\" to your To-Do list.",
                executionPathUsed = "Ghost Mode Privacy Gate",
                isReversible = false
            )
        }
        val todoId = repository.addTodo(title)
        val ok = todoId > 0L
        val undoJson = if (ok) JSONObject().put("todoId", todoId).toString() else null
        return TaskExecutionOutcome(
            toolName = "add_task",
            title = if (ok) "Added To-Do · $title" else "Task Save Failed",
            spokenSummary = if (ok) "Added \"$title\" to Today's tasks." else "Could not save task.",
            executionPathUsed = "Room TodoItemEntity Insert",
            isReversible = ok,
            undoPayloadJson = undoJson
        )
    }

    private suspend fun runListTasks(): TaskExecutionOutcome {
        val todos = repository.getTodosSnapshot().filter { !it.isCompleted }
        val summary = if (todos.isEmpty()) {
            "You have no pending tasks for today."
        } else {
            val top = todos.take(4).joinToString(", ") { it.title }
            val extra = if (todos.size > 4) " and ${todos.size - 4} more" else ""
            "You have ${todos.size} pending task${if (todos.size == 1) "" else "s"}: $top$extra."
        }
        return TaskExecutionOutcome(
            toolName = "list_tasks",
            title = "Today's Tasks (${todos.size})",
            spokenSummary = summary,
            executionPathUsed = "Room TodoItemEntity Query",
            isReversible = false
        )
    }

    // T2: Never complete an unrelated task when target is blank or matches nothing; respect Ghost Mode.
    private suspend fun runCompleteTask(
        args: Map<String, String>,
        isGhostMode: Boolean
    ): TaskExecutionOutcome {
        val target = args["title"]?.trim() ?: ""
        if (target.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "complete_task",
                title = "Complete Task",
                spokenSummary = "Tell me which task you'd like to mark complete.",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        if (isGhostMode) {
            return TaskExecutionOutcome(
                toolName = "complete_task",
                title = "Ghost Mode · Not Modified",
                spokenSummary = "Ghost Mode is on — I didn't mark \"$target\" complete.",
                executionPathUsed = "Ghost Mode Privacy Gate",
                isReversible = false
            )
        }
        val todos = repository.getTodosSnapshot().filter { !it.isCompleted }
        val match = todos.firstOrNull { it.title.equals(target, ignoreCase = true) }
            ?: todos.firstOrNull { it.title.contains(target, ignoreCase = true) }

        return if (match != null) {
            repository.setTodoCompleted(match.id, true)
            val undoJson = JSONObject().put("todoId", match.id).toString()
            TaskExecutionOutcome(
                toolName = "complete_task",
                title = "Completed · ${match.title}",
                spokenSummary = "Marked \"${match.title}\" as completed.",
                executionPathUsed = "Room TodoItemEntity Update",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } else {
            TaskExecutionOutcome(
                toolName = "complete_task",
                title = "Task Not Found",
                spokenSummary = "No matching active task found for \"$target\".",
                executionPathUsed = "Room TodoItemEntity Lookup",
                isReversible = false
            )
        }
    }

    // T13: Skip Room write completely in Ghost Mode and use safeTake(36).
    private suspend fun runTakeNote(
        args: Map<String, String>,
        isGhostMode: Boolean
    ): TaskExecutionOutcome {
        val body = args["body"]?.trim() ?: ""
        if (body.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "take_note",
                title = "Empty Note",
                spokenSummary = "What should the note say?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        if (isGhostMode) {
            return TaskExecutionOutcome(
                toolName = "take_note",
                title = "Ghost Mode Active",
                spokenSummary = "Ghost Mode is on — I didn't save that note.",
                executionPathUsed = "Ghost Mode Privacy Gate",
                isReversible = false
            )
        }
        val title = body.safeTake(36)
        val noteId = repository.addNote(title = title, body = body)
        val ok = noteId > 0L
        if (ok) {
            onNoteCreatedForEmbedding?.invoke(noteId, body)
        }
        val undoJson = if (ok) JSONObject().put("noteId", noteId).toString() else null
        return TaskExecutionOutcome(
            toolName = "take_note",
            title = if (ok) "Saved Note" else "Note Save Failed",
            spokenSummary = if (ok) "Saved note: \"$body\"." else "Could not save note.",
            executionPathUsed = "Room NoteEntity + Chunked needle_embed Queue",
            isReversible = ok,
            undoPayloadJson = undoJson
        )
    }

    // T18: Never fabricate 85%; show negative/0C temps when broadcast includes them.
    private fun runBatteryStatus(): TaskExecutionOutcome {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return TaskExecutionOutcome(
                toolName = "battery_status",
                title = "Battery Unavailable",
                spokenSummary = "Could not read battery status from the system.",
                executionPathUsed = "BatteryManager Sticky Broadcast (null)",
                isReversible = false
            )
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val hasTemp = intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE)
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        if (level < 0 || scale <= 0) {
            return TaskExecutionOutcome(
                toolName = "battery_status",
                title = "Battery Unknown",
                spokenSummary = "Battery percentage is unavailable right now.",
                executionPathUsed = "BatteryManager Sticky Broadcast (incomplete)",
                isReversible = false
            )
        }
        val pct = (level * 100) / scale
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempPart = if (hasTemp) " (${String.format(Locale.US, "%.1f°C", tempTenths / 10.0)})" else ""
        return TaskExecutionOutcome(
            toolName = "battery_status",
            title = "Battery · $pct%${if (isCharging) " (Charging)" else ""}",
            spokenSummary = "Battery is at $pct percent${if (isCharging) " and charging" else ""}$tempPart.",
            executionPathUsed = "BatteryManager Sticky Broadcast",
            isReversible = false
        )
    }

    private fun runCurrentTime(): TaskExecutionOutcome {
        val fmt = SimpleDateFormat("h:mm a, EEEE, MMMM d", Locale.getDefault())
        val formatted = fmt.format(Date())
        return TaskExecutionOutcome(
            toolName = "current_time",
            title = formatted,
            spokenSummary = "It is $formatted.",
            executionPathUsed = "System Clock",
            isReversible = false
        )
    }

    private suspend fun runRememberFact(
        args: Map<String, String>,
        isGhostMode: Boolean
    ): TaskExecutionOutcome {
        val content = args["content"]?.trim() ?: ""
        val category = args["category"]?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it in VALID_MEMORY_CATEGORIES } ?: "fact"
        if (content.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "remember_fact",
                title = "Empty Memory",
                spokenSummary = "What would you like me to remember?",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        if (isGhostMode) {
            return TaskExecutionOutcome(
                toolName = "remember_fact",
                title = "Ghost Mode Active",
                spokenSummary = "Ghost Mode is on — I didn't save that memory.",
                executionPathUsed = "Ghost Mode Privacy Gate",
                isReversible = false
            )
        }
        val id = repository.addMemory(content = content, category = category, source = "assistant")
        if (id == 0L) {
            return TaskExecutionOutcome(
                toolName = "remember_fact",
                title = "Already Remembered",
                spokenSummary = "I already have that saved in Memory.",
                executionPathUsed = "Room MemoryEntity Dedup",
                isReversible = false
            )
        }
        if (id > 0L) {
            onMemoryCreatedForEmbedding?.invoke(id, content)
        }
        val undoJson = if (id > 0L) JSONObject().put("memoryId", id).toString() else null
        return TaskExecutionOutcome(
            toolName = "remember_fact",
            title = "Saved to Memory (${category.replaceFirstChar { it.uppercase(Locale.ROOT) }})",
            spokenSummary = "I'll remember that: \"$content\".",
            executionPathUsed = "Room MemoryEntity + needle_embed",
            isReversible = id > 0L,
            undoPayloadJson = undoJson
        )
    }

    // T20: Distinguish filter mismatch vs empty memory list; note omitted count.
    private suspend fun runRecallMemory(args: Map<String, String>): TaskExecutionOutcome {
        val filter = args["query"]?.trim()?.lowercase(Locale.ROOT) ?: ""
        val all = repository.getMemoriesSnapshot().filter { it.isEnabled }
        val matches = if (filter.isBlank()) all else all.filter {
            it.content.lowercase(Locale.ROOT).contains(filter) ||
                it.category.lowercase(Locale.ROOT).contains(filter)
        }
        val summary = when {
            all.isEmpty() ->
                "I don't have any saved memories yet. Say \"Remember that...\" or open Memory in the menu."
            matches.isEmpty() ->
                "I couldn't find any saved memories matching \"$filter\"."
            else -> {
                val bullets = matches.take(8).joinToString("\n") { "• ${it.content}" }
                val extra = if (matches.size > 8) "\n…and ${matches.size - 8} more." else ""
                "Here's what I remember (${matches.size}):\n$bullets$extra"
            }
        }
        return TaskExecutionOutcome(
            toolName = "recall_memory",
            title = "Saved Memories (${matches.size})",
            spokenSummary = summary,
            executionPathUsed = "Room MemoryEntity Query",
            isReversible = false
        )
    }

    // T12: Respect Ghost Mode, match enabled memories only, avoid deleting ambiguous matches, keep 2-char tokens.
    private suspend fun runForgetMemory(
        args: Map<String, String>,
        isGhostMode: Boolean
    ): TaskExecutionOutcome {
        val target = args["query"]?.trim() ?: ""
        if (target.isBlank()) {
            return TaskExecutionOutcome(
                toolName = "forget_memory",
                title = "Forget Memory",
                spokenSummary = "Tell me which memory you want me to forget.",
                executionPathUsed = "Validation (blocked)",
                isReversible = false
            )
        }
        if (isGhostMode) {
            return TaskExecutionOutcome(
                toolName = "forget_memory",
                title = "Ghost Mode Active",
                spokenSummary = "Ghost Mode is on — I didn't delete saved memories.",
                executionPathUsed = "Ghost Mode Privacy Gate",
                isReversible = false
            )
        }
        val all = repository.getMemoriesSnapshot().filter { it.isEnabled }
        val exact = all.filter { it.content.contains(target, ignoreCase = true) }
        val candidates = if (exact.isNotEmpty()) {
            exact
        } else {
            val tokens = target.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.length >= 2 }
            if (tokens.isEmpty()) emptyList() else all.filter { m ->
                val lower = m.content.lowercase(Locale.ROOT)
                tokens.all { lower.contains(it) }
            }
        }
        return when {
            candidates.isEmpty() -> TaskExecutionOutcome(
                toolName = "forget_memory",
                title = "Memory Not Found",
                spokenSummary = "I couldn't find a saved memory matching \"$target\".",
                executionPathUsed = "Room MemoryEntity Lookup",
                isReversible = false
            )
            candidates.size > 1 -> TaskExecutionOutcome(
                toolName = "forget_memory",
                title = "Multiple Matches",
                spokenSummary = "Found ${candidates.size} matching memories. Please be more specific or delete it in Memory.",
                executionPathUsed = "Room MemoryEntity Lookup (ambiguous)",
                isReversible = false
            )
            else -> {
                val match = candidates.first()
                repository.deleteMemory(match.id)
                val undoJson = JSONObject()
                    .put("content", match.content)
                    .put("category", match.category)
                    .put("source", match.source)
                    .put("isEnabled", match.isEnabled)
                    .toString()
                TaskExecutionOutcome(
                    toolName = "forget_memory",
                    title = "Forgot Memory",
                    spokenSummary = "Forgot: \"${match.content}\".",
                    executionPathUsed = "Room MemoryEntity Delete",
                    isReversible = true,
                    undoPayloadJson = undoJson
                )
            }
        }
    }

    // T20: Exclude DELETED=1 calendars and log errors.
    private fun findPrimaryCalendarId(): Long? {
        return try {
            val proj = arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.IS_PRIMARY,
                CalendarContract.Calendars.VISIBLE
            )
            val sel = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND " +
                "${CalendarContract.Calendars.DELETED} != 1"
            val args = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())
            appContext.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                proj,
                sel,
                args,
                "${CalendarContract.Calendars.IS_PRIMARY} DESC, ${CalendarContract.Calendars.VISIBLE} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Calendar lookup failed: ${t.javaClass.simpleName}")
            null
        }
    }

    // T10: Require >=2 chars for substring match, detect duplicate exact names across distinct contacts,
    // and avoid silently trusting weak Strategy 2 email/note hits.
    private fun resolveContactMatch(nameQuery: String): ContactLookupResult {
        if (!hasReadContactsPermission()) {
            return ContactLookupResult.MissingPermission
        }
        val cleanedQuery = nameQuery.trim()
            .trimEnd('.', '!', '?', ',', ';')
            .replace(Regex("""^(?:to|my|the)\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleanedQuery.isBlank()) return ContactLookupResult.NotFound

        val lowerQuery = cleanedQuery.lowercase(Locale.ROOT)
        val compactQuery = lowerQuery.replace(Regex("[^\\p{L}\\p{N}]"), "")
        val queryTokens = lowerQuery.split(Regex("\\s+")).filter { it.isNotBlank() }

        data class ScoredContact(
            val score: Int,
            val isPrimary: Int,
            val isMobile: Int,
            val contactKey: String,
            val name: String,
            val number: String
        )

        val candidates = mutableListOf<ScoredContact>()

        fun scoreName(displayName: String): Int {
            val lowerName = displayName.trim().lowercase(Locale.ROOT)
            if (lowerName.isEmpty()) return 0
            val compactName = lowerName.replace(Regex("[^\\p{L}\\p{N}]"), "")
            val nameWords = lowerName.split(Regex("\\s+")).filter { it.isNotBlank() }
            return when {
                lowerName == lowerQuery -> 100
                compactQuery.length >= 2 && compactName == compactQuery -> 95
                lowerQuery.length >= 2 && lowerName.startsWith(lowerQuery) -> 85
                nameWords.any { it == lowerQuery } -> 78
                queryTokens.size > 1 && queryTokens.all { tok -> nameWords.any { it.startsWith(tok) || it == tok } } -> 72
                lowerQuery.length >= 2 && lowerName.contains(lowerQuery) -> 60
                compactQuery.length >= 3 && compactName.contains(compactQuery) -> 55
                queryTokens.size > 1 && queryTokens.all { tok -> lowerName.contains(tok) } -> 50
                else -> 0
            }
        }

        try {
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.IS_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
            )
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                proj,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, ${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val cid = cursor.getString(0) ?: ""
                    val name = cursor.getString(1)?.trim() ?: continue
                    val rawNum = cursor.getString(2)?.trim() ?: continue
                    val normNum = normalizePhoneNumber(rawNum)
                    if (normNum.isEmpty()) continue
                    val score = scoreName(name)
                    if (score > 0) {
                        val type = cursor.getInt(3)
                        val isPrimary = cursor.getInt(4) + cursor.getInt(5) * 2
                        val isMobile = if (type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE) 1 else 0
                        candidates.add(ScoredContact(score, isPrimary, isMobile, cid.ifBlank { "$name:$normNum" }, name, normNum))
                    }
                }
            }
        } catch (_: SecurityException) {
            return ContactLookupResult.MissingPermission
        } catch (_: Throwable) {
        }

        if (candidates.isEmpty() && cleanedQuery.length >= 2) {
            try {
                val filterUri = Uri.withAppendedPath(
                    ContactsContract.Contacts.CONTENT_FILTER_URI,
                    Uri.encode(cleanedQuery)
                )
                appContext.contentResolver.query(
                    filterUri,
                    arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    var checked = 0
                    while (cursor.moveToNext() && checked < 10) {
                        checked++
                        val contactId = cursor.getString(0) ?: continue
                        val displayName = cursor.getString(1)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val s = scoreName(displayName)
                        if (s <= 0) continue // T10: Require actual display-name relevance for Tier 2 safety.
                        appContext.contentResolver.query(
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            arrayOf(
                                ContactsContract.CommonDataKinds.Phone.NUMBER,
                                ContactsContract.CommonDataKinds.Phone.TYPE,
                                ContactsContract.CommonDataKinds.Phone.IS_PRIMARY,
                                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
                            ),
                            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                            arrayOf(contactId),
                            "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, ${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC"
                        )?.use { pc ->
                            while (pc.moveToNext()) {
                                val rawNum = pc.getString(0)?.trim() ?: continue
                                val normNum = normalizePhoneNumber(rawNum)
                                if (normNum.isEmpty()) continue
                                val type = pc.getInt(1)
                                val isPrimary = pc.getInt(2) + pc.getInt(3) * 2
                                val isMobile = if (type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE) 1 else 0
                                candidates.add(ScoredContact(s, isPrimary, isMobile, contactId, displayName, normNum))
                            }
                        }
                    }
                }
            } catch (_: SecurityException) {
                return ContactLookupResult.MissingPermission
            } catch (_: Throwable) {
            }
        }

        if (candidates.isEmpty()) return ContactLookupResult.NotFound

        val ranked = candidates.sortedWith(
            compareByDescending<ScoredContact> { it.score }
                .thenByDescending { it.isPrimary }
                .thenByDescending { it.isMobile }
        )
        val best = ranked.first()
        val topContacts = ranked
            .filter { it.score == best.score }
            .distinctBy { it.contactKey }

        return if (topContacts.size > 1) {
            ContactLookupResult.Ambiguous(topContacts.map { "${it.name} (${it.number})" }.take(4))
        } else {
            ContactLookupResult.Found(best.name, best.number)
        }
    }

    companion object {
        private const val TAG = "SkyTaskExecutor"
        private val VALID_MEMORY_CATEGORIES = setOf("fact", "preference", "person", "routine", "general")
        private val EMERGENCY_NUMBERS = setOf("911", "112", "999", "000", "100", "101", "102", "108")
        private val LOCKSCREEN_BLOCKED_TOOLS = setOf(
            "place_call", "send_sms", "remember_fact", "recall_memory", "forget_memory"
        )
    }
}
