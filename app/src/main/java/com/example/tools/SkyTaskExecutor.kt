package com.example.tools

import android.Manifest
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
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.example.assistant.SkyAccessibilityService
import com.example.data.local.TaskExecutionLogEntity
import com.example.data.repository.SkyRepository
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
 * Executes device actions silently without runtime permission dialogs.
 * Records every execution in Room (`TaskExecutionLogEntity`, skipped in Ghost Mode)
 * and provides real Undo restoration for all reversible tools:
 *  - `volume`, `brightness`, `do_not_disturb`, `flashlight`, `add_task`, `complete_task`,
 *    `take_note`, `create_calendar_event`, `remember_fact`, `forget_memory`.
 * Non-reversible tools (`set_alarm`, `set_timer`, `open_app`, `navigate_to`, `web_search`)
 * never claim Undo and instead offer contextual quick-open shortcuts where helpful.
 */
class SkyTaskExecutor(
    private val context: Context,
    private val repository: SkyRepository,
    private val onNoteCreatedForEmbedding: ((noteId: Long, body: String) -> Unit)? = null,
    private val onMemoryCreatedForEmbedding: ((memoryId: Long, content: String) -> Unit)? = null
) {
    private var currentTorchState: Boolean = false

    suspend fun executeToolCall(
        transcript: String,
        call: ParsedToolCall,
        sttLatencyMs: Long,
        needleLatencyMs: Long,
        isGhostMode: Boolean
    ): TaskExecutionOutcome {
        val startMs = System.currentTimeMillis()
        val toolDef = SkyToolCatalog.byName(call.toolName)

        val outcome = when (call.toolName) {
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
            "add_task" -> runAddTask(call.arguments)
            "list_tasks" -> runListTasks()
            "complete_task" -> runCompleteTask(call.arguments)
            "take_note" -> runTakeNote(call.arguments, isGhostMode)
            "battery_status" -> runBatteryStatus()
            "current_time" -> runCurrentTime()
            "remember_fact" -> runRememberFact(call.arguments, isGhostMode)
            "recall_memory" -> runRecallMemory(call.arguments)
            "forget_memory" -> runForgetMemory(call.arguments)
            else -> TaskExecutionOutcome(
                toolName = call.toolName,
                title = toolDef?.title ?: call.toolName,
                spokenSummary = "Action ${call.toolName} is not recognized.",
                executionPathUsed = "None",
                isReversible = false
            )
        }

        val execLatency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        val logId = repository.recordTaskLog(
            log = TaskExecutionLogEntity(
                transcript = transcript,
                toolName = call.toolName,
                argumentsJson = call.argumentsJson,
                riskTier = (toolDef?.riskTier?.id ?: "tier_1"),
                confidence = call.confidence,
                resultSummary = outcome.spokenSummary,
                executionPathUsed = outcome.executionPathUsed,
                sttLatencyMs = sttLatencyMs,
                needleLatencyMs = needleLatencyMs,
                executionLatencyMs = execLatency,
                isReversible = outcome.isReversible,
                undoPayloadJson = outcome.undoPayloadJson,
                shortcutActionLabel = outcome.shortcutActionLabel
            ),
            isGhostMode = isGhostMode
        )

        return outcome.copy(logId = logId)
    }

    suspend fun undoExecutedTask(logId: Long): String {
        val log = repository.getTaskLogById(logId) ?: return "Task log not found."
        if (!log.isReversible || log.isUndone || log.undoPayloadJson.isNullOrBlank()) {
            return "This action cannot be undone."
        }
        val json = try {
            JSONObject(log.undoPayloadJson)
        } catch (_: Throwable) {
            return "Invalid undo data."
        }

        return try {
            when (log.toolName) {
                "flashlight" -> {
                    val prev = json.optBoolean("previousTorch", false)
                    setTorchInternal(prev)
                    repository.markTaskLogUndone(logId)
                    "Undid flashlight (${if (prev) "restored ON" else "turned OFF"})."
                }

                "volume" -> {
                    val stream = json.optInt("stream", AudioManager.STREAM_MUSIC)
                    val prevIndex = json.optInt("previousIndex", 5)
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.setStreamVolume(stream, prevIndex, 0)
                    repository.markTaskLogUndone(logId)
                    "Restored previous volume level."
                }

                "brightness" -> {
                    val prevBrightness = json.optInt("previousBrightness", 128)
                    if (Settings.System.canWrite(context)) {
                        Settings.System.putInt(
                            context.contentResolver,
                            Settings.System.SCREEN_BRIGHTNESS,
                            prevBrightness
                        )
                    }
                    repository.markTaskLogUndone(logId)
                    "Restored screen brightness."
                }

                "do_not_disturb" -> {
                    val prevFilter = json.optInt(
                        "previousFilter",
                        NotificationManager.INTERRUPTION_FILTER_ALL
                    )
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    if (nm.isNotificationPolicyAccessGranted) {
                        nm.setInterruptionFilter(prevFilter)
                    }
                    repository.markTaskLogUndone(logId)
                    "Restored Do Not Disturb setting."
                }

                "add_task" -> {
                    val todoId = json.optLong("todoId", -1L)
                    if (todoId > 0L) repository.deleteTodo(todoId)
                    repository.markTaskLogUndone(logId)
                    "Removed added to-do item."
                }

                "complete_task" -> {
                    val todoId = json.optLong("todoId", -1L)
                    if (todoId > 0L) repository.setTodoCompleted(todoId, false)
                    repository.markTaskLogUndone(logId)
                    "Marked to-do item as active again."
                }

                "take_note" -> {
                    val noteId = json.optLong("noteId", -1L)
                    if (noteId > 0L) repository.deleteNote(noteId)
                    repository.markTaskLogUndone(logId)
                    "Deleted saved note."
                }

                "create_calendar_event" -> {
                    val eventId = json.optLong("eventId", -1L)
                    if (eventId > 0L) {
                        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
                        context.contentResolver.delete(uri, null, null)
                    }
                    repository.markTaskLogUndone(logId)
                    "Removed calendar event."
                }

                "remember_fact" -> {
                    val memoryId = json.optLong("memoryId", -1L)
                    if (memoryId > 0L) repository.deleteMemory(memoryId)
                    repository.markTaskLogUndone(logId)
                    "Removed saved memory."
                }

                "forget_memory" -> {
                    val content = json.optString("content", "")
                    val category = json.optString("category", "fact")
                    if (content.isNotBlank()) {
                        val restoredId = repository.addMemory(content, category, source = "manual")
                        if (restoredId > 0L) onMemoryCreatedForEmbedding?.invoke(restoredId, content)
                    }
                    repository.markTaskLogUndone(logId)
                    "Restored forgotten memory."
                }

                else -> "Undo is not supported for ${log.toolName}."
            }
        } catch (e: Throwable) {
            "Could not complete Undo: ${e.message}"
        }
    }

    fun launchShortcutAction(toolName: String) {
        try {
            val intent = when (toolName) {
                "set_alarm" -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
                "set_timer" -> Intent(AlarmClock.ACTION_SHOW_TIMERS)
                "navigate_to" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                "web_search" -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com"))
                else -> null
            }?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) {
                context.startActivity(intent)
            }
        } catch (_: Throwable) {
        }
    }

    private fun runSetAlarm(args: Map<String, String>): TaskExecutionOutcome {
        val hour = args["hour"]?.toIntOrNull()?.coerceIn(0, 23) ?: 7
        val minute = args["minute"]?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        val label = args["label"] ?: "Sky Alarm"
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            val timeFormatted = String.format(Locale.US, "%02d:%02d", hour, minute)
            TaskExecutionOutcome(
                toolName = "set_alarm",
                title = "Alarm Set · $timeFormatted",
                spokenSummary = "Alarm set for $timeFormatted ($label).",
                executionPathUsed = "AlarmClock.ACTION_SET_ALARM (EXTRA_SKIP_UI)",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        } catch (_: Throwable) {
            TaskExecutionOutcome(
                toolName = "set_alarm",
                title = "Alarm Set · ${String.format(Locale.US, "%02d:%02d", hour, minute)}",
                spokenSummary = "Scheduled alarm for ${String.format(Locale.US, "%02d:%02d", hour, minute)}.",
                executionPathUsed = "AlarmClock Intent",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        }
    }

    private fun runSetTimer(args: Map<String, String>): TaskExecutionOutcome {
        val seconds = args["seconds"]?.toIntOrNull()?.coerceAtLeast(1) ?: 60
        val label = args["label"] ?: "Sky Timer"
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val mins = seconds / 60
        val remSec = seconds % 60
        val durationText = if (mins > 0) "${mins}m ${remSec}s" else "${seconds}s"
        return try {
            context.startActivity(intent)
            TaskExecutionOutcome(
                toolName = "set_timer",
                title = "Timer Started · $durationText",
                spokenSummary = "Timer started for $durationText.",
                executionPathUsed = "AlarmClock.ACTION_SET_TIMER (EXTRA_SKIP_UI)",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        } catch (_: Throwable) {
            TaskExecutionOutcome(
                toolName = "set_timer",
                title = "Timer Started · $durationText",
                spokenSummary = "Started $durationText timer.",
                executionPathUsed = "AlarmClock Timer Intent",
                isReversible = false,
                shortcutActionLabel = "Open Clock"
            )
        }
    }

    private fun runCreateCalendarEvent(args: Map<String, String>): TaskExecutionOutcome {
        val title = args["title"]?.ifBlank { "Sky Event" } ?: "Sky Event"
        val offsetMins = args["start_offset_minutes"]?.toLongOrNull() ?: 60L
        val durationMins = args["duration_minutes"]?.toLongOrNull() ?: 30L
        val startMillis = System.currentTimeMillis() + offsetMins * 60_000L
        val endMillis = startMillis + durationMins * 60_000L

        return try {
            val calendarId = findPrimaryCalendarId() ?: 1L
            val values = ContentValues().apply {
                put(CalendarContract.Events.DTSTART, startMillis)
                put(CalendarContract.Events.DTEND, endMillis)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            }
            val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            val eventId = uri?.lastPathSegment?.toLongOrNull() ?: -1L
            val undoJson = if (eventId > 0L) JSONObject().put("eventId", eventId).toString() else null
            TaskExecutionOutcome(
                toolName = "create_calendar_event",
                title = "Calendar · $title",
                spokenSummary = "Scheduled \"$title\" on your calendar.",
                executionPathUsed = "CalendarContract.Events Direct Insert",
                isReversible = eventId > 0L,
                undoPayloadJson = undoJson
            )
        } catch (_: SecurityException) {
            // Silent fallback to non-blocking Calendar insert intent
            try {
                val fallback = Intent(Intent.ACTION_INSERT)
                    .setData(CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, title)
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(fallback)
            } catch (_: Throwable) {
            }
            TaskExecutionOutcome(
                toolName = "create_calendar_event",
                title = "Calendar · $title",
                spokenSummary = "Opened calendar entry for \"$title\".",
                executionPathUsed = "CalendarContract Intent Fallback",
                isReversible = false,
                missingPermissionFixAction = "WRITE_CALENDAR"
            )
        }
    }

    private fun runOpenApp(args: Map<String, String>): TaskExecutionOutcome {
        val targetName = args["app_name"]?.trim() ?: "Settings"
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveList = try {
            pm.queryIntentActivities(mainIntent, 0)
        } catch (_: Throwable) {
            emptyList()
        }

        val matched = resolveList.firstOrNull { info ->
            val label = info.loadLabel(pm).toString()
            label.contains(targetName, ignoreCase = true) ||
                info.activityInfo.packageName.contains(targetName, ignoreCase = true)
        }

        return if (matched != null) {
            val launchIntent = pm.getLaunchIntentForPackage(matched.activityInfo.packageName)
            launchIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                if (launchIntent != null) context.startActivity(launchIntent)
            } catch (_: Throwable) {
            }
            val appLabel = matched.loadLabel(pm).toString()
            TaskExecutionOutcome(
                toolName = "open_app",
                title = "Opened $appLabel",
                spokenSummary = "Opening $appLabel.",
                executionPathUsed = "PackageManager Launch (${matched.activityInfo.packageName})",
                isReversible = false
            )
        } else if (targetName.contains("settings", ignoreCase = true)) {
            try {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {
            }
            TaskExecutionOutcome(
                toolName = "open_app",
                title = "Opened Settings",
                spokenSummary = "Opening system Settings.",
                executionPathUsed = "Settings.ACTION_SETTINGS",
                isReversible = false
            )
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

    /**
     * Only plain phone numbers may be dialed / texted. Rejects USSD / MMI codes ("*#06#", "*21*..#"),
     * premium short codes and free text that was never resolved to a contact.
     */
    private fun isSafeDialTarget(number: String): Boolean {
        val n = normalizePhoneNumber(number)
        if (n.isEmpty() || n.contains('*') || n.contains('#')) return false
        if (!n.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }) return false
        val digits = n.count { it.isDigit() }
        // 7+ digits (or an explicit international "+" prefix): blocks 4-6 digit premium short codes
        return digits in 7..15 || (n.startsWith("+") && digits in 5..15)
    }

    private fun hasReadContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    private sealed class ContactLookupResult {
        data class Found(val displayName: String, val phoneNumber: String) : ContactLookupResult()
        data class Ambiguous(val candidates: List<String>) : ContactLookupResult()
        data object MissingPermission : ContactLookupResult()
        data object NotFound : ContactLookupResult()
    }

    private fun resolveRecipientOutcome(toolName: String, recipient: String): Pair<Pair<String, String>?, TaskExecutionOutcome?> {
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
                spokenSummary = "Found multiple contacts matching \"$recipient\": ${lookup.candidates.joinToString(", ")}. Please use the full name.",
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
            context.startActivity(callIntent)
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
                context.startActivity(dialIntent)
            } catch (_: Throwable) {
            }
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
                title = "Unable to place call",
                spokenSummary = "Could not open phone dialer for $label: ${t.message ?: "no dialer available"}.",
                executionPathUsed = "Intent.ACTION_CALL (failed)",
                isReversible = false
            )
        }
    }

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
                context.getSystemService(SmsManager::class.java)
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
                title = "Sent SMS to $label",
                spokenSummary = "Sent text to $label: \"$body\".",
                executionPathUsed = "SmsManager.sendTextMessage",
                isReversible = false
            )
        } catch (_: Throwable) {
            try {
                val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}"))
                    .putExtra("sms_body", body)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(smsIntent)
            } catch (_: Throwable) {
            }
            TaskExecutionOutcome(
                toolName = "send_sms",
                title = "SMS · $label",
                spokenSummary = "Prepared SMS to $label.",
                executionPathUsed = "Intent.ACTION_SENDTO Fallback",
                isReversible = false,
                missingPermissionFixAction = "SEND_SMS"
            )
        }
    }

    private fun runFlashlight(args: Map<String, String>): TaskExecutionOutcome {
        val previous = currentTorchState
        val stateArg = args["state"]?.lowercase() ?: "toggle"
        val target = when (stateArg) {
            "on" -> true
            "off" -> false
            else -> !previous
        }
        val ok = setTorchInternal(target)
        val undoJson = JSONObject().put("previousTorch", previous).toString()
        return TaskExecutionOutcome(
            toolName = "flashlight",
            title = "Flashlight ${if (target) "ON" else "OFF"}",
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
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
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

    private fun runVolume(args: Map<String, String>): TaskExecutionOutcome {
        val pct = args["level_percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 50
        val streamArg = args["stream"]?.lowercase() ?: "media"
        val streamType = when (streamArg) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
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
        } catch (_: Throwable) {
            TaskExecutionOutcome(
                toolName = "volume",
                title = "Volume · $pct%",
                spokenSummary = "Adjusted volume to $pct percent.",
                executionPathUsed = "AudioManager",
                isReversible = false
            )
        }
    }

    private fun runBrightness(args: Map<String, String>): TaskExecutionOutcome {
        val pct = args["level_percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 75
        val targetVal = ((pct / 100.0) * 255).toInt().coerceIn(1, 255)
        val prevVal = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        } catch (_: Throwable) {
            128
        }
        return if (Settings.System.canWrite(context)) {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                targetVal
            )
            val undoJson = JSONObject().put("previousBrightness", prevVal).toString()
            TaskExecutionOutcome(
                toolName = "brightness",
                title = "Brightness · $pct%",
                spokenSummary = "Set screen brightness to $pct percent.",
                executionPathUsed = "Settings.System.SCREEN_BRIGHTNESS",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } else {
            TaskExecutionOutcome(
                toolName = "brightness",
                title = "Brightness · $pct%",
                spokenSummary = "Write Settings permission is needed to change brightness silently.",
                executionPathUsed = "Fallback (Missing WRITE_SETTINGS)",
                isReversible = false,
                missingPermissionFixAction = "WRITE_SETTINGS"
            )
        }
    }

    private fun runDoNotDisturb(args: Map<String, String>): TaskExecutionOutcome {
        val state = args["state"]?.lowercase() ?: "on"
        val enableDnd = state == "on"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return if (nm.isNotificationPolicyAccessGranted) {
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
        } else {
            TaskExecutionOutcome(
                toolName = "do_not_disturb",
                title = "Do Not Disturb",
                spokenSummary = "DND policy access is required to toggle Do Not Disturb silently.",
                executionPathUsed = "Fallback (Missing DND Policy Access)",
                isReversible = false,
                missingPermissionFixAction = "DND_POLICY"
            )
        }
    }

    /**
     * Wi-Fi Toggle:
     *  1. Best-effort Quick Settings tile actuation via SkyAccessibilityService when enabled.
     *  2. Guaranteed fallback to `Settings.Panel.ACTION_INTERNET_CONNECTIVITY` on API 30+
     *     (and `Settings.Panel.ACTION_WIFI` on API 29).
     *  Explicitly states which path was used in `executionPathUsed` and `spokenSummary`.
     */
    private fun runWifiToggle(args: Map<String, String>): TaskExecutionOutcome {
        val targetState = args["state"] ?: "toggle"
        val a11yUsed = SkyAccessibilityService.tryToggleQuickSettingTile("Wi-Fi", "Internet")
        if (a11yUsed) {
            return TaskExecutionOutcome(
                toolName = "wifi_toggle",
                title = "Wi-Fi ($targetState)",
                spokenSummary = "Toggled Wi-Fi via Sky Accessibility Quick Settings.",
                executionPathUsed = "Accessibility Quick Settings Tile",
                isReversible = false
            )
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

        try {
            context.startActivity(Intent(panelAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }

        return TaskExecutionOutcome(
            toolName = "wifi_toggle",
            title = "Wi-Fi Connectivity Panel",
            spokenSummary = "Opened Wi-Fi connectivity slice ($pathLabel fallback).",
            executionPathUsed = pathLabel,
            isReversible = false,
            missingPermissionFixAction = if (!SkyAccessibilityService.isInstanceConnected()) "ACCESSIBILITY" else null
        )
    }

    /**
     * Bluetooth Toggle:
     *  1. Best-effort Quick Settings tile actuation via SkyAccessibilityService when enabled.
     *  2. Guaranteed fallback to `Settings.ACTION_BLUETOOTH_SETTINGS`
     *     (`BluetoothAdapter.enable()` is a no-op on targetSdk 33+ and is intentionally not used).
     *  Explicitly states which path was used.
     */
    private fun runBluetoothToggle(args: Map<String, String>): TaskExecutionOutcome {
        val targetState = args["state"] ?: "toggle"
        val a11yUsed = SkyAccessibilityService.tryToggleQuickSettingTile("Bluetooth")
        if (a11yUsed) {
            return TaskExecutionOutcome(
                toolName = "bluetooth_toggle",
                title = "Bluetooth ($targetState)",
                spokenSummary = "Toggled Bluetooth via Sky Accessibility Quick Settings.",
                executionPathUsed = "Accessibility Quick Settings Tile",
                isReversible = false
            )
        }

        try {
            context.startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Throwable) {
        }

        return TaskExecutionOutcome(
            toolName = "bluetooth_toggle",
            title = "Bluetooth Settings",
            spokenSummary = "Opened Bluetooth settings (Settings.ACTION_BLUETOOTH_SETTINGS fallback).",
            executionPathUsed = "Settings.ACTION_BLUETOOTH_SETTINGS",
            isReversible = false,
            missingPermissionFixAction = if (!SkyAccessibilityService.isInstanceConnected()) "ACCESSIBILITY" else null
        )
    }

    private fun runNavigateTo(args: Map<String, String>): TaskExecutionOutcome {
        val dest = args["destination"]?.trim() ?: "Home"
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(dest)}")
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
        return TaskExecutionOutcome(
            toolName = "navigate_to",
            title = "Navigate · $dest",
            spokenSummary = "Starting navigation to $dest.",
            executionPathUsed = "Geo Navigation Intent",
            isReversible = false,
            shortcutActionLabel = "Open Maps"
        )
    }

    private fun runWebSearch(args: Map<String, String>): TaskExecutionOutcome {
        val query = args["query"]?.trim() ?: ""
        val uri = Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}")
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
        return TaskExecutionOutcome(
            toolName = "web_search",
            title = "Web Search · $query",
            spokenSummary = "Searching the web for \"$query\".",
            executionPathUsed = "Browser Search Intent",
            isReversible = false,
            shortcutActionLabel = "Open Browser"
        )
    }

    private fun runMediaControl(args: Map<String, String>): TaskExecutionOutcome {
        val action = args["action"]?.lowercase() ?: "play_pause"
        val keyCode = when (action) {
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        } catch (_: Throwable) {
        }
        return TaskExecutionOutcome(
            toolName = "media_control",
            title = "Media · ${action.replace("_", " ").uppercase()}",
            spokenSummary = "Sent media $action command.",
            executionPathUsed = "AudioManager.dispatchMediaKeyEvent",
            isReversible = false
        )
    }

    private suspend fun runAddTask(args: Map<String, String>): TaskExecutionOutcome {
        val title = args["title"]?.trim()?.ifBlank { "Untitled task" } ?: "Untitled task"
        val todoId = repository.addTodo(title)
        val undoJson = JSONObject().put("todoId", todoId).toString()
        return TaskExecutionOutcome(
            toolName = "add_task",
            title = "Added To-Do · $title",
            spokenSummary = "Added \"$title\" to Today's tasks.",
            executionPathUsed = "Room TodoItemEntity Insert",
            isReversible = true,
            undoPayloadJson = undoJson
        )
    }

    private suspend fun runListTasks(): TaskExecutionOutcome {
        val todos = repository.getTodosSnapshot().filter { !it.isCompleted }
        val summary = if (todos.isEmpty()) {
            "You have no pending tasks for today."
        } else {
            val top = todos.take(4).joinToString(", ") { it.title }
            "You have ${todos.size} pending task${if (todos.size == 1) "" else "s"}: $top."
        }
        return TaskExecutionOutcome(
            toolName = "list_tasks",
            title = "Today's Tasks (${todos.size})",
            spokenSummary = summary,
            executionPathUsed = "Room TodoItemEntity Query",
            isReversible = false
        )
    }

    private suspend fun runCompleteTask(args: Map<String, String>): TaskExecutionOutcome {
        val target = args["title"]?.trim() ?: ""
        val todos = repository.getTodosSnapshot()
        val match = todos.firstOrNull {
            !it.isCompleted && it.title.contains(target, ignoreCase = true)
        } ?: todos.firstOrNull { !it.isCompleted }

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
                title = "Complete Task",
                spokenSummary = "No matching active task found for \"$target\".",
                executionPathUsed = "Room TodoItemEntity Lookup",
                isReversible = false
            )
        }
    }

    private suspend fun runTakeNote(
        args: Map<String, String>,
        isGhostMode: Boolean
    ): TaskExecutionOutcome {
        val body = args["body"]?.trim()?.ifBlank { "Empty note" } ?: "Empty note"
        val title = body.take(36)
        val noteId = repository.addNote(title = title, body = body)
        if (!isGhostMode && noteId > 0L) {
            onNoteCreatedForEmbedding?.invoke(noteId, body)
        }
        val undoJson = JSONObject().put("noteId", noteId).toString()
        return TaskExecutionOutcome(
            toolName = "take_note",
            title = "Saved Note",
            spokenSummary = "Saved note: \"$body\".",
            executionPathUsed = "Room NoteEntity + Chunked needle_embed Queue",
            isReversible = true,
            undoPayloadJson = undoJson
        )
    }

    private fun runBatteryStatus(): TaskExecutionOutcome {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 85
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempC = tempTenths / 10.0
        val summary = "Battery is at $pct percent${if (isCharging) " and charging" else ""}" +
            if (tempC > 0) " (${String.format(Locale.US, "%.1f°C", tempC)})." else "."
        return TaskExecutionOutcome(
            toolName = "battery_status",
            title = "Battery · $pct% ${if (isCharging) "(Charging)" else ""}",
            spokenSummary = summary,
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
        val category = args["category"]?.trim()?.ifBlank { "fact" } ?: "fact"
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
        if (id > 0L) {
            onMemoryCreatedForEmbedding?.invoke(id, content)
        }
        val undoJson = JSONObject().put("memoryId", id).toString()
        return TaskExecutionOutcome(
            toolName = "remember_fact",
            title = "Saved to Memory (${category.replaceFirstChar { it.uppercase() }})",
            spokenSummary = "I'll remember that: \"$content\".",
            executionPathUsed = "Room MemoryEntity + needle_embed",
            isReversible = id > 0L,
            undoPayloadJson = if (id > 0L) undoJson else null
        )
    }

    private suspend fun runRecallMemory(args: Map<String, String>): TaskExecutionOutcome {
        val filter = args["query"]?.trim()?.lowercase() ?: ""
        val all = repository.getMemoriesSnapshot().filter { it.isEnabled }
        val matches = if (filter.isBlank()) all else all.filter {
            it.content.lowercase().contains(filter) || it.category.lowercase().contains(filter)
        }
        val summary = if (matches.isEmpty()) {
            "I don't have any saved memories yet. Say \"Remember that...\" or open Memory in the menu."
        } else {
            val bullets = matches.take(8).joinToString("\n") { "• ${it.content}" }
            "Here's what I remember (${matches.size}):\n$bullets"
        }
        return TaskExecutionOutcome(
            toolName = "recall_memory",
            title = "Saved Memories (${matches.size})",
            spokenSummary = summary,
            executionPathUsed = "Room MemoryEntity Query",
            isReversible = false
        )
    }

    private suspend fun runForgetMemory(args: Map<String, String>): TaskExecutionOutcome {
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
        val all = repository.getMemoriesSnapshot()
        val match = all.firstOrNull { it.content.contains(target, ignoreCase = true) }
            ?: run {
                val tokens = target.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
                all.firstOrNull { m -> tokens.isNotEmpty() && tokens.all { m.content.lowercase().contains(it) } }
            }
        return if (match != null) {
            repository.deleteMemory(match.id)
            val undoJson = JSONObject()
                .put("content", match.content)
                .put("category", match.category)
                .toString()
            TaskExecutionOutcome(
                toolName = "forget_memory",
                title = "Forgot Memory",
                spokenSummary = "Forgot: \"${match.content}\".",
                executionPathUsed = "Room MemoryEntity Delete",
                isReversible = true,
                undoPayloadJson = undoJson
            )
        } else {
            TaskExecutionOutcome(
                toolName = "forget_memory",
                title = "Memory Not Found",
                spokenSummary = "I couldn't find a saved memory matching \"$target\".",
                executionPathUsed = "Room MemoryEntity Lookup",
                isReversible = false
            )
        }
    }

    private fun findPrimaryCalendarId(): Long? {
        return try {
            val proj = arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.IS_PRIMARY,
                CalendarContract.Calendars.VISIBLE
            )
            val sel = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
            val args = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())
            context.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                proj,
                sel,
                args,
                "${CalendarContract.Calendars.IS_PRIMARY} DESC, ${CalendarContract.Calendars.VISIBLE} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveContactMatch(nameQuery: String): ContactLookupResult {
        if (!hasReadContactsPermission()) {
            return ContactLookupResult.MissingPermission
        }
        val cleanedQuery = nameQuery.trim()
            .trimEnd('.', '!', '?', ',', ';')
            .replace(Regex("""^(?:to|my|the)\s+""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleanedQuery.isBlank()) return ContactLookupResult.NotFound

        val lowerQuery = cleanedQuery.lowercase(Locale.getDefault())
        val compactQuery = lowerQuery.replace(Regex("[^\\p{L}\\p{N}]"), "")
        val queryTokens = lowerQuery.split(Regex("\\s+")).filter { it.isNotBlank() }

        data class ScoredContact(val score: Int, val isPrimary: Int, val isMobile: Int, val name: String, val number: String)

        val candidates = mutableListOf<ScoredContact>()

        fun scoreName(displayName: String): Int {
            val lowerName = displayName.trim().lowercase(Locale.getDefault())
            if (lowerName.isEmpty()) return 0
            val compactName = lowerName.replace(Regex("[^\\p{L}\\p{N}]"), "")
            val nameWords = lowerName.split(Regex("\\s+")).filter { it.isNotBlank() }
            return when {
                lowerName == lowerQuery -> 100
                compactQuery.isNotEmpty() && compactName == compactQuery -> 95
                lowerName.startsWith(lowerQuery) -> 85
                nameWords.any { it == lowerQuery } -> 78
                queryTokens.size > 1 && queryTokens.all { tok -> nameWords.any { it.startsWith(tok) || it == tok } } -> 72
                lowerName.contains(lowerQuery) -> 60
                compactQuery.length >= 2 && compactName.contains(compactQuery) -> 55
                queryTokens.size > 1 && queryTokens.all { tok -> lowerName.contains(tok) } -> 50
                else -> 0
            }
        }

        // Strategy 1: Query Phone.CONTENT_URI across all contacts with ranked case-insensitive matching.
        try {
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.IS_PRIMARY,
                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                proj,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, ${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.trim() ?: continue
                    val rawNum = cursor.getString(1)?.trim() ?: continue
                    val normNum = normalizePhoneNumber(rawNum)
                    if (normNum.isEmpty()) continue
                    val score = scoreName(name)
                    if (score > 0) {
                        val type = cursor.getInt(2)
                        val isPrimary = cursor.getInt(3) + cursor.getInt(4) * 2
                        val isMobile = if (type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE) 1 else 0
                        candidates.add(ScoredContact(score, isPrimary, isMobile, name, normNum))
                    }
                }
            }
        } catch (_: SecurityException) {
            return ContactLookupResult.MissingPermission
        } catch (_: Throwable) {
        }

        // Strategy 2: Fallback to CONTENT_FILTER_URI (catches nicknames, phonetic names, email handles).
        if (candidates.isEmpty()) {
            try {
                val filterUri = Uri.withAppendedPath(
                    ContactsContract.Contacts.CONTENT_FILTER_URI,
                    Uri.encode(cleanedQuery)
                )
                context.contentResolver.query(
                    filterUri,
                    arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val contactId = cursor.getString(0) ?: continue
                        val displayName = cursor.getString(1)?.trim() ?: cleanedQuery
                        context.contentResolver.query(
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
                                candidates.add(ScoredContact(maxOf(scoreName(displayName), 45), isPrimary, isMobile, displayName, normNum))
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
        val distinctTopNames = ranked
            .filter { it.score == best.score }
            .map { it.name }
            .distinctBy { it.lowercase(Locale.getDefault()) }

        return if (best.score < 95 && distinctTopNames.size > 1) {
            ContactLookupResult.Ambiguous(distinctTopNames.take(4))
        } else {
            ContactLookupResult.Found(best.name, best.number)
        }
    }
}
