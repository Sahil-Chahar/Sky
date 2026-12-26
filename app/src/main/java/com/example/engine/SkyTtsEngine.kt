package com.example.engine

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

/**
 * Thread-safe Android TextToSpeech wrapper supporting sentence-by-sentence queued speech
 * during LLM token streaming, voice/rate configuration, and rhythmic amplitude pulse output.
 */
class SkyTtsEngine(context: Context) {

    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var isReady = false
    private val activeUtterances = mutableSetOf<String>()
    private val sentenceBuffer = StringBuilder()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _ttsPulse = MutableStateFlow(0f)
    val ttsPulse: StateFlow<Float> = _ttsPulse.asStateFlow()

    init {
        try {
            val created = TextToSpeech(context.applicationContext) { status ->
                synchronized(lock) {
                    val engine = tts ?: return@synchronized
                    try {
                        if (status == TextToSpeech.SUCCESS) {
                            // E28: Configure listener & language BEFORE flipping isReady = true.
                            val langRc = engine.setLanguage(Locale.getDefault())
                            if (langRc == TextToSpeech.LANG_MISSING_DATA ||
                                langRc == TextToSpeech.LANG_NOT_SUPPORTED
                            ) {
                                engine.setLanguage(Locale.US)
                            }
                            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    synchronized(lock) {
                                        if (utteranceId != null) activeUtterances.add(utteranceId)
                                        _isSpeaking.value = true
                                        _ttsPulse.value = 0.75f
                                    }
                                }

                                override fun onDone(utteranceId: String?) {
                                    markUtteranceFinished(utteranceId)
                                }

                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) {
                                    markUtteranceFinished(utteranceId)
                                }

                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    markUtteranceFinished(utteranceId)
                                }

                                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                    markUtteranceFinished(utteranceId)
                                }
                            })
                            isReady = true
                        } else {
                            isReady = false
                        }
                    } catch (_: Throwable) {
                        isReady = false
                    }
                }
            }
            synchronized(lock) {
                tts = created
            }
        } catch (_: Throwable) {
            synchronized(lock) {
                isReady = false
                tts = null
            }
        }
    }

    private fun markUtteranceFinished(utteranceId: String?) {
        synchronized(lock) {
            if (utteranceId != null) {
                activeUtterances.remove(utteranceId)
            } else {
                activeUtterances.clear()
            }
            if (activeUtterances.isEmpty()) {
                _isSpeaking.value = false
                _ttsPulse.value = 0f
            }
        }
    }

    private fun speakChunkedLocked(
        cleanText: String,
        speechRate: Float,
        pitch: Float,
        flushFirst: Boolean
    ) {
        val engine = tts ?: return
        if (!isReady || cleanText.isBlank()) return
        val maxLen = try {
            TextToSpeech.getMaxSpeechInputLength().coerceIn(256, 4000)
        } catch (_: Throwable) {
            3000
        }
        try {
            engine.setSpeechRate(if (speechRate.isFinite()) speechRate.coerceIn(0.5f, 2.0f) else 1.05f)
            engine.setPitch(if (pitch.isFinite()) pitch.coerceIn(0.5f, 2.0f) else 1.0f)
            val chunks = splitIntoChunks(cleanText, maxLen)
            if (flushFirst) activeUtterances.clear()
            chunks.forEachIndexed { idx, chunk ->
                val mode = if (flushFirst && idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val uid = UUID.randomUUID().toString()
                activeUtterances.add(uid)
                val rc = engine.speak(chunk, mode, null, uid)
                if (rc != TextToSpeech.SUCCESS) {
                    activeUtterances.remove(uid)
                }
            }
            if (activeUtterances.isEmpty()) {
                _isSpeaking.value = false
                _ttsPulse.value = 0f
            }
        } catch (_: Throwable) {
            activeUtterances.clear()
            _isSpeaking.value = false
            _ttsPulse.value = 0f
        }
    }

    private fun splitIntoChunks(text: String, maxLen: Int): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val out = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = (start + maxLen).coerceAtMost(text.length)
            if (end < text.length) {
                val lastSpace = text.lastIndexOf(' ', startIndex = end)
                if (lastSpace > start) end = lastSpace
            }
            val part = text.substring(start, end).trim()
            if (part.isNotEmpty()) out.add(part)
            start = end
        }
        return out
    }

    fun speakImmediate(
        text: String,
        speechRate: Float = 1.05f,
        pitch: Float = 1.0f,
        enabled: Boolean = true
    ) = synchronized(lock) {
        sentenceBuffer.clear()
        if (!enabled || !isReady || text.isBlank()) return@synchronized
        speakChunkedLocked(stripMarkdownForSpeech(text), speechRate, pitch, flushFirst = true)
    }

    fun feedStreamingToken(
        tokenDelta: String,
        speechRate: Float = 1.05f,
        pitch: Float = 1.0f,
        enabled: Boolean = true
    ) = synchronized(lock) {
        if (!enabled) {
            // E42: Clear buffer when disabled so stale fragments do not prepend later.
            sentenceBuffer.clear()
            return@synchronized
        }
        if (!isReady || tokenDelta.isEmpty()) return@synchronized
        sentenceBuffer.append(tokenDelta)

        // E27: Drain all complete sentences per delta; avoid splitting decimal numbers like 3.14.
        while (true) {
            val buffered = sentenceBuffer.toString()
            val boundaryIdx = findSentenceBoundary(buffered)
            if (boundaryIdx == -1) break
            val sentence = buffered.substring(0, boundaryIdx + 1).trim()
            sentenceBuffer.delete(0, boundaryIdx + 1)
            val clean = stripMarkdownForSpeech(sentence)
            if (clean.isNotBlank()) {
                speakChunkedLocked(clean, speechRate, pitch, flushFirst = false)
            }
        }
    }

    private fun findSentenceBoundary(text: String): Int {
        for (i in text.indices) {
            val c = text[i]
            if (c == '\n' || c == '!' || c == '?') return i
            if (c == '.') {
                val prevIsDigit = i > 0 && text[i - 1].isDigit()
                val nextIsDigit = i + 1 < text.length && text[i + 1].isDigit()
                val nextIsSpace = i + 1 < text.length && text[i + 1].isWhitespace()
                if (!(prevIsDigit && nextIsDigit) && nextIsSpace) return i
            }
        }
        return -1
    }

    fun flushStreamingSentences(
        speechRate: Float = 1.05f,
        pitch: Float = 1.0f,
        enabled: Boolean = true
    ) = synchronized(lock) {
        val rem = stripMarkdownForSpeech(sentenceBuffer.toString().trim())
        sentenceBuffer.clear()
        if (!enabled || !isReady || rem.isBlank()) return@synchronized
        speakChunkedLocked(rem, speechRate, pitch, flushFirst = false)
    }

    fun stop() = synchronized(lock) {
        sentenceBuffer.clear()
        activeUtterances.clear()
        _isSpeaking.value = false
        _ttsPulse.value = 0f
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    fun shutdown() = synchronized(lock) {
        sentenceBuffer.clear()
        activeUtterances.clear()
        _isSpeaking.value = false
        _ttsPulse.value = 0f
        isReady = false
        val engine = tts
        tts = null
        try {
            engine?.stop()
            engine?.shutdown()
        } catch (_: Throwable) {
        }
    }

    // E30: Preserve hyphens inside words, negative numbers, and ISO dates.
    private fun stripMarkdownForSpeech(input: String): String {
        return input
            .replace(CODE_BLOCK_RE, " code block ")
            .replace(LIST_BULLET_RE, "")
            .replace(BLOCKQUOTE_RE, "")
            .replace(MARKDOWN_SYNTAX_RE, " ")
            .replace(MULTI_SPACE_RE, " ")
            .trim()
    }

    companion object {
        private val CODE_BLOCK_RE = Regex("""```[\s\S]*?```""")
        private val LIST_BULLET_RE = Regex("""(?m)^\s*[-*+]\s+""")
        private val BLOCKQUOTE_RE = Regex("""(?m)^\s*>\s+""")
        private val MARKDOWN_SYNTAX_RE = Regex("""[*_`#~]""")
        private val MULTI_SPACE_RE = Regex("""\s+""")
    }
}
