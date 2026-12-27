package com.example.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * 16 kHz Mono PCM AudioRecord + Energy-based Voice Activity Detection (VAD).
 *
 * - Default silence endpoint: 650 ms (configurable 200-5000 ms) after speech onset.
 * - Hard capture cap: 15 seconds.
 * - Emits live RMS energy in [0.0, 1.0] (invoked on `Dispatchers.IO`, A26).
 * - Plays subtle earcon on wake/finish using a pooled, auto-released `ToneGenerator` (A9).
 */
object AudioVadRecorder {

    private const val TAG = "AudioVadRecorder"
    const val SAMPLE_RATE_HZ = 16000
    const val MAX_CAPTURE_SECONDS = 15
    private const val TONE_IDLE_RELEASE_MS = 2500L
    private const val MAX_CONSECUTIVE_READ_ERRORS = 5

    private val toneLock = Any()
    private var toneGenerator: ToneGenerator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val releaseToneRunnable = Runnable { releaseToneGenerator() }

    private fun releaseToneGenerator() {
        synchronized(toneLock) {
            try {
                toneGenerator?.release()
            } catch (t: Throwable) {
                Log.w(TAG, "ToneGenerator release failed", t)
            } finally {
                toneGenerator = null
            }
        }
    }

    fun playEarcon(isWake: Boolean) {
        synchronized(toneLock) {
            try {
                mainHandler.removeCallbacks(releaseToneRunnable)
                val gen = toneGenerator ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 45).also {
                    toneGenerator = it
                }
                if (isWake) {
                    gen.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
                } else {
                    gen.startTone(ToneGenerator.TONE_PROP_ACK, 110)
                }
                // Schedule release after tone finishes so native AudioTrack resources are never leaked (A9).
                mainHandler.postDelayed(releaseToneRunnable, TONE_IDLE_RELEASE_MS)
            } catch (t: Throwable) {
                Log.w(TAG, "playEarcon failed (isWake=$isWake)", t)
                try {
                    toneGenerator?.release()
                } catch (_: Throwable) {
                }
                toneGenerator = null
            }
        }
    }

    /**
     * Captures 16 kHz mono PCM until speech ends or timeout.
     * Note: [onRmsUpdate] is invoked on `Dispatchers.IO`; callers updating UI must marshal or use
     * thread-safe Compose state snapshots.
     */
    @SuppressLint("MissingPermission")
    suspend fun recordWithVad(
        context: Context,
        silenceEndpointMs: Int = 650,
        onRmsUpdate: (Float) -> Unit
    ): FloatArray = withContext(Dispatchers.IO) {
        val safeSilenceMs = silenceEndpointMs.coerceIn(200, 5000)

        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPerm) {
            // A11/A30: Do not emit fabricated RMS pulses when microphone permission is missing.
            try {
                onRmsUpdate(0f)
            } catch (t: Throwable) {
                Log.w(TAG, "onRmsUpdate failed", t)
            }
            return@withContext FloatArray(0)
        }

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            Log.w(TAG, "AudioRecord.getMinBufferSize failed: $minBufBytes")
            return@withContext FloatArray(0)
        }

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes.coerceAtLeast(3200) * 2
            )
        } catch (t: Throwable) {
            Log.w(TAG, "AudioRecord construction failed", t)
            return@withContext FloatArray(0)
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "AudioRecord not initialized (state=${recorder.state})")
            recorder.release()
            return@withContext FloatArray(0)
        }

        val frameSamples = 800 // 50 ms frame at 16 kHz
        val shortBuf = ShortArray(frameSamples)
        val capturedFloats = FloatArray(SAMPLE_RATE_HZ * MAX_CAPTURE_SECONDS)
        var totalSamples = 0
        var speechDetected = false
        var trailingSilenceMs = 0.0
        var elapsedMs = 0.0
        var consecutiveReadErrors = 0
        val speechThresholdRms = 0.022f

        try {
            recorder.startRecording()
            while (elapsedMs < MAX_CAPTURE_SECONDS * 1000.0) {
                currentCoroutineContext().ensureActive()
                val read = recorder.read(shortBuf, 0, frameSamples)
                if (read < 0) {
                    consecutiveReadErrors++
                    Log.w(TAG, "AudioRecord.read error code=$read (count=$consecutiveReadErrors)")
                    if (consecutiveReadErrors >= MAX_CONSECUTIVE_READ_ERRORS) break
                    delay(25L)
                    elapsedMs += 25.0
                    continue
                }
                if (read == 0) {
                    delay(25L)
                    elapsedMs += 25.0
                    continue
                }
                consecutiveReadErrors = 0

                var sumSq = 0.0
                for (i in 0 until read) {
                    val norm = (shortBuf[i] / 32768.0f).coerceIn(-1f, 1f)
                    if (totalSamples < capturedFloats.size) {
                        capturedFloats[totalSamples++] = norm
                    }
                    sumSq += (norm * norm).toDouble()
                }
                val rms = sqrt(sumSq / read).toFloat()
                onRmsUpdate(rms)

                // A11/A30: Preserve fractional milliseconds so short reads never truncate to 0 ms.
                val frameMs = (read * 1000.0) / SAMPLE_RATE_HZ
                elapsedMs += frameMs

                if (rms >= speechThresholdRms) {
                    speechDetected = true
                    trailingSilenceMs = 0.0
                } else if (speechDetected) {
                    trailingSilenceMs += frameMs
                    if (trailingSilenceMs >= safeSilenceMs) {
                        break
                    }
                } else if (elapsedMs >= 3200.0) {
                    // No speech started within 3.2s
                    break
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "AudioRecord capture error", t)
        } finally {
            // A26: Guard onRmsUpdate(0f) so a callback failure can never skip stop()/release().
            try {
                onRmsUpdate(0f)
            } catch (t: Throwable) {
                Log.w(TAG, "Final onRmsUpdate(0f) failed", t)
            }
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord.stop failed", t)
            }
            try {
                recorder.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord.release failed", t)
            }
        }

        capturedFloats.copyOfRange(0, totalSamples)
    }
}
