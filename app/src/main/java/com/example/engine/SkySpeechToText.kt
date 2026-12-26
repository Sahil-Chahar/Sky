package com.example.engine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed class SttOutcome {
    data class Text(val text: String) : SttOutcome()
    data object NoSpeech : SttOutcome()
    data class Failure(val message: String) : SttOutcome()
}

/**
 * Speech-to-text wrapper around Android's [SpeechRecognizer] (prefers the API 33+ on-device
 * recognizer when available). Serializes calls via a mutex to prevent ERROR_RECOGNIZER_BUSY.
 */
class SkySpeechToText(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listenMutex = Mutex()

    @Volatile
    private var activeCancelFn: (() -> Unit)? = null

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Cancels any active recognition session safely from any thread (E25). */
    fun cancel() {
        activeCancelFn?.invoke()
    }

    suspend fun listenOnce(
        languageTag: String? = null,
        timeoutMs: Long = 30_000L,
        onRms: (Float) -> Unit = {},
        onPartial: (String) -> Unit = {}
    ): SttOutcome {
        if (!hasMicPermission()) {
            return SttOutcome.Failure("Microphone permission is not granted.")
        }
        return listenMutex.withLock {
            withContext(Dispatchers.Main.immediate) {
                val onDeviceAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    try {
                        SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
                    } catch (_: Throwable) {
                        false
                    }
                val standardAvailable = try {
                    SpeechRecognizer.isRecognitionAvailable(appContext)
                } catch (_: Throwable) {
                    false
                }
                // E24: Do not gate API 33+ on-device recognizer behind standard isRecognitionAvailable.
                if (!onDeviceAvailable && !standardAvailable) {
                    return@withContext SttOutcome.Failure(
                        "No speech recognition service is installed. Install or enable Google " +
                            "Speech Services (or your phone's voice typing) and try again."
                    )
                }
                val result = withTimeoutOrNull(timeoutMs) {
                    recognizeOnMain(languageTag, onDeviceAvailable, standardAvailable, onRms, onPartial)
                }
                // E41: Distinguish timeout from normal no-speech.
                result ?: SttOutcome.Failure("Speech recognition timed out. Please try again.")
            }
        }
    }

    private suspend fun recognizeOnMain(
        languageTag: String?,
        onDeviceAvailable: Boolean,
        standardAvailable: Boolean,
        onRms: (Float) -> Unit,
        onPartial: (String) -> Unit
    ): SttOutcome = suspendCancellableCoroutine { cont ->
        val recognizer: SpeechRecognizer = try {
            if (onDeviceAvailable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } catch (t: Throwable) {
                    if (standardAvailable) SpeechRecognizer.createSpeechRecognizer(appContext) else throw t
                }
            } else {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }
        } catch (t: Throwable) {
            cont.resumeWith(Result.success(SttOutcome.Failure("Speech recognizer unavailable: ${t.message}")))
            return@suspendCancellableCoroutine
        }

        var smoothed = 0f
        var finished = false

        fun destroyQuietly(cancelFirst: Boolean) {
            try {
                if (cancelFirst) recognizer.cancel()
            } catch (_: Throwable) {
            }
            try {
                recognizer.destroy()
            } catch (_: Throwable) {
            }
        }

        fun finish(outcome: SttOutcome) {
            if (finished) return
            finished = true
            activeCancelFn = null
            destroyQuietly(cancelFirst = false)
            if (cont.isActive) cont.resumeWith(Result.success(outcome))
        }

        val cancelFn: () -> Unit = {
            mainHandler.post {
                if (!finished) {
                    finished = true
                    activeCancelFn = null
                    destroyQuietly(cancelFirst = true)
                    if (cont.isActive) cont.cancel()
                }
            }
        }
        activeCancelFn = cancelFn

        // E22: Do not double-destroy after finish() already ran.
        cont.invokeOnCancellation {
            mainHandler.post {
                if (!finished) {
                    finished = true
                    activeCancelFn = null
                    destroyQuietly(cancelFirst = true)
                }
            }
        }

        // E40: Wrap listener setup, Intent creation, and startListening inside try/catch so recognizer never leaks.
        try {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onRmsChanged(rmsdB: Float) {
                    // E39: Ignore callbacks after finish and guard NaN/Infinity.
                    if (finished || !rmsdB.isFinite()) return
                    val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    smoothed = if (level > smoothed) level else smoothed * 0.85f + level * 0.15f
                    onRms(smoothed)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (finished) return
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                    if (!text.isNullOrEmpty()) onPartial(text)
                }

                override fun onResults(results: Bundle?) {
                    if (finished) return
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                    finish(if (text.isNullOrEmpty()) SttOutcome.NoSpeech else SttOutcome.Text(text))
                }

                override fun onError(error: Int) {
                    if (finished) return
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> finish(SttOutcome.NoSpeech)
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            finish(SttOutcome.Failure("Microphone permission is not granted."))
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            finish(SttOutcome.Failure("Speech recognition needs a network connection or an offline speech pack."))
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                            finish(SttOutcome.Failure("The speech recognizer is busy. Try again in a moment."))
                        else -> finish(SttOutcome.Failure("Speech recognition failed (code $error)."))
                    }
                }
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
                if (!languageTag.isNullOrBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            }

            // E23: Re-check active state immediately before startListening.
            if (!cont.isActive || finished) {
                finish(SttOutcome.NoSpeech)
                return@suspendCancellableCoroutine
            }
            recognizer.startListening(intent)
        } catch (t: Throwable) {
            finish(SttOutcome.Failure("Could not start speech recognition: ${t.message}"))
        }
    }
}
