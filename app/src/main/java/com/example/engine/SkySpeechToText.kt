package com.example.engine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed class SttOutcome {
    data class Text(val text: String) : SttOutcome()
    data object NoSpeech : SttOutcome()
    data class Failure(val message: String) : SttOutcome()
}

/**
 * Real speech-to-text using Android's [SpeechRecognizer] (on-device recognizer when the device
 * offers one, API 33+). Replaces the previous placeholder that returned a canned sentence for any
 * audio. Also exposes the live microphone level so the Siri overlay can animate with the voice.
 */
class SkySpeechToText(context: Context) {

    private val appContext = context.applicationContext

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Listens for a single utterance and returns its transcript.
     * [onRms] receives a smoothed 0..1 level; [onPartial] receives live partial text.
     */
    suspend fun listenOnce(
        languageTag: String? = null,
        timeoutMs: Long = 30_000L,
        onRms: (Float) -> Unit = {},
        onPartial: (String) -> Unit = {}
    ): SttOutcome {
        if (!hasMicPermission()) {
            return SttOutcome.Failure("Microphone permission is not granted.")
        }
        return withContext(Dispatchers.Main.immediate) {
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                return@withContext SttOutcome.Failure(
                    "No speech recognition service is installed. Install or enable Google " +
                        "Speech Services (or your phone's voice typing) and try again."
                )
            }
            val result = withTimeoutOrNull(timeoutMs) {
                recognizeOnMain(languageTag, onRms, onPartial)
            }
            result ?: SttOutcome.NoSpeech
        }
    }

    private suspend fun recognizeOnMain(
        languageTag: String?,
        onRms: (Float) -> Unit,
        onPartial: (String) -> Unit
    ): SttOutcome = suspendCancellableCoroutine { cont ->
        val recognizer: SpeechRecognizer = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            } else {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }
        } catch (t: Throwable) {
            cont.resumeWith(Result.success(SttOutcome.Failure("Speech recognizer unavailable: ${t.message}")))
            return@suspendCancellableCoroutine
        }

        var smoothed = 0f
        var finished = false

        fun finish(outcome: SttOutcome) {
            if (finished) return
            finished = true
            try {
                recognizer.destroy()
            } catch (_: Throwable) {
            }
            if (cont.isActive) cont.resumeWith(Result.success(outcome))
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onRmsChanged(rmsdB: Float) {
                // rmsdB is roughly -2..10 on most recognizers
                val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                smoothed = if (level > smoothed) level else smoothed * 0.85f + level * 0.15f
                onRms(smoothed)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                if (!text.isNullOrEmpty()) onPartial(text)
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                finish(if (text.isNullOrEmpty()) SttOutcome.NoSpeech else SttOutcome.Text(text))
            }

            override fun onError(error: Int) {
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

        cont.invokeOnCancellation {
            // Cancellation can arrive on any thread; the recognizer must be touched on main.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    recognizer.cancel()
                    recognizer.destroy()
                } catch (_: Throwable) {
                }
            }
        }

        try {
            recognizer.startListening(intent)
        } catch (t: Throwable) {
            finish(SttOutcome.Failure("Could not start speech recognition: ${t.message}"))
        }
    }
}
