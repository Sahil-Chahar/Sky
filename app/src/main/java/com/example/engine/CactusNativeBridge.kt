package com.example.engine

import com.example.tools.ParsedToolCall
import com.example.tools.SkyToolCatalog
import com.example.tools.SkyToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.sqrt

interface SttEngine {
    suspend fun transcribe16kMono(
        pcm16kMono: FloatArray,
        spokenHint: String? = null
    ): SttTranscriptionResult
}

data class SttTranscriptionResult(
    val transcript: String,
    val latencyMs: Long,
    val rmsEnergy: Float,
    val engineName: String = "whistle.cact"
)

data class NeedleCompletionResult(
    val parsedCall: ParsedToolCall?,
    val rawJson: String,
    val confidence: Float,
    val retrievedTools: List<String>,
    val latencyMs: Long
)

/**
 * Low-level JNI bridge to `libneedle_jni.so` (`needle.h`).
 * When running in JVM unit tests or without the arm64 `.so`, falls back to deterministic Kotlin
 * execution of the same grammar-constrained tool parser and 384-d L2-normalized FNV-1a embedder.
 *
 * NOTE (N9+E7): Unless a proprietary `libneedle.a` is linked at build time, `libneedle_jni.so`
 * runs the stub implementation (file magic check + audio stats + FNV-1a embeddings).
 */
object CactusNativeBridge {

    val isNativeLibraryLoaded: Boolean = try {
        System.loadLibrary("needle_jni")
        true
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    external fun nativeInit(
        needlePath: String,
        whistlePath: String?,
        systemPrompt: String,
        toolsJson: String
    ): Int

    @JvmStatic
    external fun nativeTranscribe(pcmSamples: FloatArray): String

    @JvmStatic
    external fun nativeComplete(promptText: String, maxNewTokens: Int): String

    @JvmStatic
    external fun nativeEmbed(text: String, maxDims: Int): FloatArray

    @JvmStatic
    external fun nativeLastError(): String

    @JvmStatic
    external fun nativeFree()

    private val stateLock = Any()

    @Volatile
    private var nativeInitialized = false

    @Volatile
    private var lastErrorMsg = ""

    // Precompiled regexes (E38).
    private val TOKEN_SPLIT_RE = Regex("[^a-z0-9]+")
    private val ALARM_TIME_RE = Regex("""\b(\d{1,2})(?::(\d{2}))?\s*(a\.?m\.?|p\.?m\.?)?\b""")
    private val HOUR_RE = Regex("""(\d+)\s*(?:h|hr|hrs|hour|hours)\b""")
    private val MIN_RE = Regex("""(\d+)\s*(?:m|min|mins|minute|minutes)\b""")
    private val SEC_RE = Regex("""(\d+)\s*(?:s|sec|secs|second|seconds)\b""")
    private val BARE_NUM_RE = Regex("""\b(\d+)\b""")
    private val PCT_NUM_RE = Regex("""\b(\d{1,3})\b""")
    private val SMS_SAYING_RE = Regex(
        """^(?:send\s+(?:a\s+)?(?:text|sms|message)\s+to|text|sms|message)\s+(.+?)\s*(?:saying|:)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val SMS_THAT_RE = Regex(
        """^(?:send\s+(?:a\s+)?(?:text|sms|message)\s+to|text|sms|message)\s+(.+?)\s+that\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val SMS_SIMPLE_RE = Regex(
        """^(?:send\s+(?:a\s+)?(?:text|sms|message)\s+to|text|sms)\s+(\+?[0-9][0-9\s\-()]{5,}|[a-zA-Z0-9_.'+-]+)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val CALL_RE = Regex(
        """^(?:make\s+a\s+(?:phone\s+)?call\s+to|place\s+a\s+call\s+to|call|dial|phone|ring)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val CAL_STRIP_RE = Regex(
        """^(?:schedule|add to calendar|create calendar event|book\s+(?:a\s+)?meeting(?:\s+for)?)\s*""",
        RegexOption.IGNORE_CASE
    )
    private val NAV_RE = Regex("""^(?:navigate to|directions to|take me to)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val WEB_RE = Regex("""^(?:search the web for|search for|google)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val COMPLETE_RE = Regex("""^(?:complete task|check off|mark done)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val ADD_TASK_RE = Regex("""^(?:add task|add to-do|add todo|remind me to)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val NOTE_RE = Regex("""^(?:take a note|save a note|note to self)[:\s]+(.+)$""", RegexOption.IGNORE_CASE)
    private val FORGET_RE = Regex(
        """^(?:forget(?:\s+that)?|delete\s+memory|remove\s+memory)[:\s]+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val REMEMBER_RE = Regex(
        """^(?:remember(?:\s+this|\s+that)?|don'?t\s+forget(?:\s+that)?|keep\s+in\s+mind(?:\s+that)?|my\s+name\s+is|i\s+live\s+in|i\s+prefer)[:\s]+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_RE = Regex("""^(?:open|launch)\s+([a-zA-Z0-9 ._-]+)$""", RegexOption.IGNORE_CASE)
    private val CLEAN_PREFIX_RE = Regex("""^(?:to|my|the)\s+""", RegexOption.IGNORE_CASE)
    private val CLEAN_SUFFIX_RE = Regex("""\s+(?:please|now|for\s+me|on\s+(?:mobile|phone|cell))$""", RegexOption.IGNORE_CASE)
    private val WORD_OFF_RE = Regex("""\boff\b|\bdisable\b|\bdeactivate\b""")
    private val WORD_ON_RE = Regex("""\bon\b|\benable\b|\bactivate\b""")
    private val WORD_MUTE_RE = Regex("""\bmute\b""")
    private val WORD_UNMUTE_RE = Regex("""\bunmute\b""")
    private val WORD_RING_RE = Regex("""\bring\b|\bringer\b""")
    private val WORD_ALARM_RE = Regex("""\balarm\b|\bwake me\b""")
    private val WORD_MOM_RE = Regex("""\b(?:mom|dad|wife|husband|brother|sister|friend)\b""")
    private val CALL_QUESTION_RE = Regex("""^call\s+(?:what|me\s+what|out\s+what)\b|\bfunction\b|\bcalled\b""", RegexOption.IGNORE_CASE)
    private val NON_DIGIT_FOR_LABEL_RE = Regex("""\b(?:for|labeled)\s+([^0-9\s].+)$""", RegexOption.IGNORE_CASE)

    fun lastError(): String = synchronized(stateLock) { lastErrorMsg }

    fun initEngine(
        needlePath: String,
        whistlePath: String?,
        systemPrompt: String,
        toolsJson: String
    ): Int = synchronized(stateLock) {
        if (isNativeLibraryLoaded) {
            return try {
                val rc = nativeInit(needlePath, whistlePath, systemPrompt, toolsJson)
                if (rc >= 0) {
                    nativeInitialized = true
                    lastErrorMsg = ""
                    rc
                } else {
                    // E6: Report real native failure instead of masking with synthetic success.
                    nativeInitialized = false
                    lastErrorMsg = try { nativeLastError() } catch (_: Throwable) { "nativeInit failed ($rc)" }
                    rc
                }
            } catch (t: Throwable) {
                nativeInitialized = false
                lastErrorMsg = t.message ?: t.javaClass.simpleName
                -1
            }
        }
        // JVM unit-test mode without libneedle_jni.so
        nativeInitialized = true
        lastErrorMsg = ""
        (systemPrompt.length + toolsJson.length) / 4 + 32
    }

    /** N2+E21: Resets native state and Kotlin initialization flag together. */
    fun freeEngine() = synchronized(stateLock) {
        if (isNativeLibraryLoaded) {
            try {
                nativeFree()
            } catch (_: Throwable) {
            }
        }
        nativeInitialized = false
        lastErrorMsg = ""
    }

    fun transcribe16k(pcmSamples: FloatArray, spokenHint: String? = null): SttTranscriptionResult {
        val t0Ns = System.nanoTime()
        var sumSq = 0.0
        for (s in pcmSamples) {
            if (s.isFinite()) sumSq += (s.toDouble() * s.toDouble())
        }
        val rms = if (pcmSamples.isNotEmpty()) sqrt(sumSq / pcmSamples.size).toFloat() else 0f

        var engineLabel = "none (use SkySpeechToText)"
        if (isNativeLibraryLoaded && nativeInitialized && pcmSamples.isNotEmpty()) {
            val nativeJson = synchronized(stateLock) {
                try {
                    nativeTranscribe(pcmSamples)
                } catch (_: Throwable) {
                    ""
                }
            }
            if (nativeJson.isNotBlank()) {
                val isStub = try { JSONObject(nativeJson).optBoolean("stub", false) } catch (_: Throwable) { false }
                engineLabel = if (isStub) "whistle-stub (use SkySpeechToText)" else "whistle.cact"
            }
        }

        val resolvedText = if (!spokenHint.isNullOrBlank()) spokenHint.trim() else ""
        val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
        return SttTranscriptionResult(
            transcript = resolvedText,
            latencyMs = elapsedMs,
            rmsEnergy = rms,
            engineName = engineLabel
        )
    }

    fun completeToolCall(
        promptText: String,
        maxNewTokens: Int = 128,
        disabledTools: Set<String> = emptySet()
    ): NeedleCompletionResult {
        val t0Ns = System.nanoTime()
        val nativeMetaJson = if (isNativeLibraryLoaded && nativeInitialized) {
            synchronized(stateLock) {
                try {
                    nativeComplete(promptText, maxNewTokens)
                } catch (_: Throwable) {
                    ""
                }
            }
        } else {
            ""
        }

        val top5Tools = SkyToolCatalog.retrieveTop5ToolsForQuery(promptText, disabledTools)
        val retrievedNames = top5Tools.map { it.name }
        val extracted = grammarConstrainedExtract(promptText, top5Tools)
        val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L

        val rootJson = JSONObject()
        val callsArray = JSONArray()
        val suppressedArray = JSONArray()
        val confidence = extracted?.confidence ?: 0.0f
        val accepted = extracted != null && confidence >= 0.10f

        if (extracted != null) {
            val callObj = JSONObject()
                .put("name", extracted.toolName)
                .put("arguments", JSONObject(extracted.argumentsJson))
                .put("confidence", confidence.toDouble())
            if (accepted) {
                callsArray.put(callObj)
            } else {
                suppressedArray.put(callObj)
            }
        }

        rootJson.put("function_calls", callsArray)
        rootJson.put("suppressed_calls", suppressedArray)
        rootJson.put("confidence", if (accepted) confidence.toDouble() else 0.0)
        rootJson.put("retrieved_tools", JSONArray(retrievedNames))
        if (nativeMetaJson.isNotBlank()) {
            try {
                rootJson.put("native_meta", JSONObject(nativeMetaJson))
            } catch (_: Throwable) {
                rootJson.put("native_meta_raw", nativeMetaJson)
            }
        }

        return NeedleCompletionResult(
            parsedCall = if (accepted) extracted else null,
            rawJson = rootJson.toString(2),
            confidence = if (accepted) confidence else 0.0f,
            retrievedTools = retrievedNames,
            latencyMs = elapsedMs
        )
    }

    fun embedText384(text: String): FloatArray {
        if (isNativeLibraryLoaded) {
            val arr = synchronized(stateLock) {
                try {
                    nativeEmbed(text, 384)
                } catch (_: Throwable) {
                    null
                }
            }
            if (arr != null && arr.isNotEmpty()) return arr
        }
        return computeDeterministic384Embedding(text)
    }

    /** N11+E8: Hashes UTF-8 bytes with `(h and 0x7FFFFFFF) % 384`, matching needle_jni.cpp exactly. */
    fun computeDeterministic384Embedding(text: String): FloatArray {
        val dims = 384
        val out = FloatArray(dims)
        val lower = text.lowercase(Locale.ROOT)
        val tokens = lower.split(TOKEN_SPLIT_RE).filter { it.isNotBlank() }
        for (tok in tokens) {
            val h1 = fnv1a(tok, 2166136261u).toInt()
            val h2 = fnv1a(tok, 1469598103u).toInt()
            val idx1 = (h1 and 0x7FFFFFFF) % dims
            val idx2 = (h2 and 0x7FFFFFFF) % dims
            out[idx1] += if ((h1 and 1) != 0) 1.0f else -1.0f
            out[idx2] += if ((h2 and 2) != 0) 0.5f else -0.5f
            if (tok.length >= 3) {
                for (i in 0..tok.length - 3) {
                    val tri = tok.substring(i, i + 3)
                    val ht = fnv1a(tri, 314159265u).toInt()
                    val idxT = (ht and 0x7FFFFFFF) % dims
                    out[idxT] += if ((ht and 1) != 0) 0.35f else -0.35f
                }
            }
        }
        var normSq = 0.0
        for (v in out) normSq += v.toDouble() * v.toDouble()
        if (normSq > 1e-12 && normSq.isFinite()) {
            val inv = 1.0 / sqrt(normSq)
            for (i in out.indices) out[i] = (out[i].toDouble() * inv).toFloat()
        }
        return out
    }

    private fun fnv1a(str: String, seed: UInt): UInt {
        var h = seed
        for (b in str.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and 0xFF).toUInt()
            h *= 16777619u
        }
        return h
    }

    private fun grammarConstrainedExtract(
        prompt: String,
        candidateTools: List<SkyToolDefinition>
    ): ParsedToolCall? {
        val text = prompt.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        val candidatesByName = candidateTools.associateBy { it.name }

        // E14 + E18 + E34: Respect schema types (no stripping leading zeros on strings) & NaN guard.
        fun tryBuild(
            name: String,
            args: Map<String, String>,
            confidence: Float,
            matchedKeyword: Boolean
        ): ParsedToolCall? {
            val def = candidatesByName[name] ?: return null
            val paramTypes = def.parameters.associate { it.name to it.type }
            val obj = JSONObject()
            for ((k, v) in args) {
                if (paramTypes[k] == "integer" || paramTypes[k] == "int") {
                    val asInt = v.toIntOrNull()
                    if (asInt != null) obj.put(k, asInt) else obj.put(k, v)
                } else {
                    obj.put(k, v)
                }
            }
            val safeConf = if (confidence.isFinite()) confidence.coerceIn(0f, 0.99f) else 0f
            return ParsedToolCall(
                toolName = name,
                arguments = args,
                argumentsJson = obj.toString(),
                confidence = safeConf,
                matchedTriggerKeyword = matchedKeyword
            )
        }

        // E20: Explicit "open <app>" (other than generic phrases handled below) takes priority over
        // incidental keyword matches like "open calendar" or "open wifi settings".
        val openMatch = OPEN_RE.find(text)
        if (openMatch != null) {
            val target = openMatch.groupValues[1].trim()
            if (target.isNotBlank()) {
                tryBuild(
                    "open_app",
                    mapOf("app_name" to target),
                    confidence = 0.92f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 1. Alarm (E15, E17): word-boundary check, skip "alarm volume", validate 0..23 / 0..59.
        if (WORD_ALARM_RE.containsMatchIn(lower) && !lower.contains("volume")) {
            val match = ALARM_TIME_RE.find(lower)
            val rawHour = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            val rawMin = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            val ampm = match?.groupValues?.getOrNull(3)?.replace(".", "") ?: ""
            var hour = if (rawHour != null && rawHour in 0..23) rawHour else 7
            val minute = if (rawMin in 0..59) rawMin else 0
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            val validTime = match != null && rawHour != null && rawHour in 0..23 && rawMin in 0..59
            val label = NON_DIGIT_FOR_LABEL_RE.find(text)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Sky Alarm"
            tryBuild(
                "set_alarm",
                mapOf("hour" to hour.toString(), "minute" to minute.toString(), "label" to label),
                confidence = if (validTime) 0.94f else 0.72f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 2. Timer (E16): support hours, Long overflow-safe math, disallow 0s timers.
        if (lower.contains("timer") || lower.contains("countdown")) {
            val hr = HOUR_RE.find(lower)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val mn = MIN_RE.find(lower)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val sc = SEC_RE.find(lower)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val total = when {
                hr > 0L || mn > 0L || sc > 0L -> hr * 3600L + mn * 60L + sc
                else -> (BARE_NUM_RE.find(lower)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 5L) * 60L
            }.coerceIn(1L, 86_400L)
            tryBuild(
                "set_timer",
                mapOf("seconds" to total.toString(), "label" to "Sky Timer"),
                confidence = 0.95f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 3. Send SMS (Tier 2, E19): lazy saying/colon first, then lazy 'that' fallback.
        val smsDelimiterMatch = SMS_SAYING_RE.find(text) ?: SMS_THAT_RE.find(text)
        if (smsDelimiterMatch != null) {
            val recipient = cleanSpokenRecipient(smsDelimiterMatch.groupValues[1])
            val msg = smsDelimiterMatch.groupValues[2].trim()
            if (recipient.isNotBlank() && msg.isNotBlank()) {
                tryBuild(
                    "send_sms",
                    mapOf("recipient" to recipient, "message" to msg),
                    confidence = 0.92f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }
        val smsMatch = SMS_SIMPLE_RE.find(text)
        if (smsMatch != null) {
            val recipient = cleanSpokenRecipient(smsMatch.groupValues[1])
            val msg = smsMatch.groupValues[2].trim()
            if (recipient.isNotBlank() && msg.isNotBlank()) {
                tryBuild(
                    "send_sms",
                    mapOf("recipient" to recipient, "message" to msg),
                    confidence = 0.90f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 4. Place Call (Tier 2, E35): don't block valid contacts like "Whataburger".
        val callMatch = CALL_RE.find(text)
        if (callMatch != null && !CALL_QUESTION_RE.containsMatchIn(text)) {
            val recipient = cleanSpokenRecipient(callMatch.groupValues[1])
            if (recipient.isNotBlank()) {
                tryBuild(
                    "place_call",
                    mapOf("recipient" to recipient),
                    confidence = 0.91f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 5. Flashlight / Torch (VC4: includes "light on" / "light off").
        if (lower.contains("flashlight") || lower.contains("torch") ||
            lower.contains("turn on the light") || lower.contains("turn off the light") ||
            lower.contains("light on") || lower.contains("light off")
        ) {
            val state = when {
                WORD_OFF_RE.containsMatchIn(lower) -> "off"
                WORD_ON_RE.containsMatchIn(lower) -> "on"
                else -> "toggle"
            }
            tryBuild(
                "flashlight",
                mapOf("state" to state),
                confidence = 0.96f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 6. Volume (E15, E20): word boundaries, handle "volume up"/"volume down".
        if (lower.contains("volume") || WORD_MUTE_RE.containsMatchIn(lower) ||
            WORD_UNMUTE_RE.containsMatchIn(lower) || lower.contains("louder") || lower.contains("quieter")
        ) {
            val num = PCT_NUM_RE.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val level = when {
                WORD_MUTE_RE.containsMatchIn(lower) && !WORD_UNMUTE_RE.containsMatchIn(lower) -> 0
                num != null -> num.coerceIn(0, 100)
                lower.contains("louder") || lower.contains("up") -> 80
                lower.contains("quieter") || lower.contains("down") || lower.contains("lower") -> 30
                else -> 50
            }
            val stream = when {
                WORD_RING_RE.containsMatchIn(lower) -> "ring"
                WORD_ALARM_RE.containsMatchIn(lower) -> "alarm"
                else -> "media"
            }
            tryBuild(
                "volume",
                mapOf("level_percent" to level.toString(), "stream" to stream),
                confidence = 0.92f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 7. Brightness (E20): handle "lower"/"down"/"darker" -> 25 instead of 85.
        if (lower.contains("brightness") || lower.contains("dim screen") ||
            lower.contains("brighten") || lower.contains("dimmer")
        ) {
            val num = PCT_NUM_RE.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val level = num?.coerceIn(0, 100) ?: when {
                lower.contains("dim") || lower.contains("down") ||
                    lower.contains("lower") || lower.contains("darker") -> 25
                else -> 85
            }
            tryBuild(
                "brightness",
                mapOf("level_percent" to level.toString()),
                confidence = 0.91f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 8. Do Not Disturb
        if (lower.contains("do not disturb") || Regex("""\bdnd\b""").containsMatchIn(lower) ||
            lower.contains("silence notifications")
        ) {
            val state = if (WORD_OFF_RE.containsMatchIn(lower)) "off" else "on"
            tryBuild(
                "do_not_disturb",
                mapOf("state" to state),
                confidence = 0.93f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 9. Wi-Fi Toggle
        if (lower.contains("wifi") || lower.contains("wi-fi")) {
            val state = when {
                WORD_OFF_RE.containsMatchIn(lower) -> "off"
                WORD_ON_RE.containsMatchIn(lower) -> "on"
                else -> "toggle"
            }
            tryBuild(
                "wifi_toggle",
                mapOf("state" to state),
                confidence = 0.92f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 10. Bluetooth Toggle
        if (lower.contains("bluetooth")) {
            val state = when {
                WORD_OFF_RE.containsMatchIn(lower) -> "off"
                WORD_ON_RE.containsMatchIn(lower) -> "on"
                else -> "toggle"
            }
            tryBuild(
                "bluetooth_toggle",
                mapOf("state" to state),
                confidence = 0.92f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 11. Calendar Event (VC4: includes "meeting").
        if (lower.contains("calendar") || lower.contains("schedule") ||
            lower.contains("appointment") || Regex("""\bmeeting\b""").containsMatchIn(lower)
        ) {
            val cleanedTitle = text.replace(CAL_STRIP_RE, "").trim().ifBlank { "Meeting" }
            tryBuild(
                "create_calendar_event",
                mapOf("title" to cleanedTitle, "start_offset_minutes" to "60", "duration_minutes" to "30"),
                confidence = 0.86f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 12. Navigate To
        NAV_RE.find(text)?.let { m ->
            val dest = m.groupValues[1].trim()
            if (dest.isNotBlank()) {
                tryBuild(
                    "navigate_to",
                    mapOf("destination" to dest),
                    confidence = 0.93f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 13. Web Search
        WEB_RE.find(text)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) {
                tryBuild(
                    "web_search",
                    mapOf("query" to q),
                    confidence = 0.90f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 14. Media Control (E36 + VC4: distinct play / pause / resume).
        if (lower.contains("pause music") || lower.contains("play music") ||
            lower.contains("resume music") || lower.contains("next song") ||
            lower.contains("next track") || lower.contains("previous track")
        ) {
            val action = when {
                lower.contains("next") -> "next"
                lower.contains("previous") -> "previous"
                lower.contains("pause") -> "pause"
                lower.contains("resume") || lower.contains("play") -> "play"
                else -> "play_pause"
            }
            tryBuild(
                "media_control",
                mapOf("action" to action),
                confidence = 0.91f,
                matchedKeyword = true
            )?.let { return it }
        }

        // 15. To-Do List
        if (lower.contains("list tasks") || lower.contains("my tasks") ||
            lower.contains("my to-dos") || lower.contains("what's on my to-do")
        ) {
            tryBuild("list_tasks", emptyMap(), confidence = 0.94f, matchedKeyword = true)?.let { return it }
        }
        COMPLETE_RE.find(text)?.let { m ->
            val title = m.groupValues[1].trim()
            if (title.isNotBlank()) {
                tryBuild(
                    "complete_task",
                    mapOf("title" to title),
                    confidence = 0.91f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }
        ADD_TASK_RE.find(text)?.let { m ->
            val title = m.groupValues[1].trim()
            if (title.isNotBlank()) {
                tryBuild(
                    "add_task",
                    mapOf("title" to title),
                    confidence = 0.93f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 16. Take Note
        NOTE_RE.find(text)?.let { m ->
            val body = m.groupValues[1].trim()
            if (body.isNotBlank()) {
                tryBuild(
                    "take_note",
                    mapOf("body" to body),
                    confidence = 0.94f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        // 17. Battery Status
        if (lower.contains("battery") || lower.contains("charge level")) {
            tryBuild("battery_status", emptyMap(), confidence = 0.96f, matchedKeyword = true)?.let { return it }
        }

        // 18. Current Time
        if (lower.contains("what time") || lower.contains("current time") || lower.contains("today's date")) {
            tryBuild("current_time", emptyMap(), confidence = 0.96f, matchedKeyword = true)?.let { return it }
        }

        // 18b. Memory tools (VC4: includes "my name is", "i live in", "i prefer"; E15: word boundary for mom/dad).
        if (lower.contains("what do you remember") ||
            lower.contains("my memories") ||
            lower.contains("show memories") ||
            lower.contains("list memories")
        ) {
            tryBuild("recall_memory", emptyMap(), confidence = 0.95f, matchedKeyword = true)?.let { return it }
        }
        FORGET_RE.find(text)?.let { m ->
            val target = m.groupValues[1].trim().trimEnd('.', '!', '?')
            if (target.isNotBlank()) {
                tryBuild(
                    "forget_memory",
                    mapOf("query" to target),
                    confidence = 0.93f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }
        REMEMBER_RE.find(text)?.let { m ->
            val rawGroup = m.groupValues[1].trim()
            val content = when {
                lower.startsWith("my name is") || lower.startsWith("i live in") || lower.startsWith("i prefer") -> text
                else -> rawGroup
            }
            if (content.isNotBlank()) {
                val cLower = content.lowercase(Locale.ROOT)
                val category = when {
                    cLower.contains("prefer") || cLower.contains("like ") || cLower.contains("hate ") ||
                        cLower.contains("always ") || cLower.contains("favorite") || cLower.contains("favourite") -> "preference"
                    cLower.contains("every ") || cLower.contains("morning") || cLower.contains("usually") -> "routine"
                    WORD_MOM_RE.containsMatchIn(cLower) -> "person"
                    else -> "fact"
                }
                tryBuild(
                    "remember_fact",
                    mapOf("content" to content, "category" to category),
                    confidence = 0.94f,
                    matchedKeyword = true
                )?.let { return it }
            }
        }

        return null
    }

    private fun cleanSpokenRecipient(raw: String): String {
        return raw.trim()
            .trimEnd('.', '!', '?', ',', ';')
            .replace(CLEAN_PREFIX_RE, "")
            .replace(CLEAN_SUFFIX_RE, "")
            .trim()
            .trimEnd('.', '!', '?', ',', ';')
    }
}
