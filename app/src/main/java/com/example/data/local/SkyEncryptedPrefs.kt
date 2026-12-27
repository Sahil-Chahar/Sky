package com.example.data.local

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.example.ui.components.SiriWakeStyle
import com.example.ui.theme.SkyThemeMode
import com.example.ui.theme.SkyThemePreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SkySettingsState(
    val themePreset: SkyThemePreset = SkyThemePreset.SKY,
    val themeMode: SkyThemeMode = SkyThemeMode.SYSTEM,
    val siriWakeStyle: SiriWakeStyle = SiriWakeStyle.SIRI_GLOW,
    val vadSilenceMs: Int = 650,
    val autoFollowUpListening: Boolean = false,
    val ttsEnabled: Boolean = true,
    val ttsSpeechRate: Float = 1.05f,
    val ttsPitch: Float = 1.0f,
    val wifiOnlyDownloads: Boolean = false,
    val llmTemperature: Float = 0.7f,
    val llmTopP: Float = 0.9f,
    val llmTopK: Int = 40,
    val llmMinP: Float = 0.05f,
    val llmRepeatPenalty: Float = 1.1f,
    val llmMaxTokens: Int = 512,
    val llmContextSize: Int = 4096,
    val llmThreads: Int = 0, // 0 = auto-detect 2..4 cores
    val llmFlashAttn: Boolean = true,
    val llmExperimentalGpu: Boolean = false,
    val promptPrefillWhileTyping: Boolean = false, // PERF-S6: off by default
    val memoryEnabled: Boolean = true,
    val systemPrompt: String = "You are Sky, a calm, concise, privacy-first on-device AI assistant running locally on Android.",
    val hfOAuthClientId: String = "",
    val hasHfToken: Boolean = false,
    val hfUsername: String = "",
    val setupWizardCompleted: Boolean = false,
    val disabledTools: Set<String> = emptySet(),
    val instantTier2Tools: Set<String> = emptySet() // Per-tool "Run instantly" override for Tier 2
)

/**
 * Storage for Sky preferences and secrets.
 * Sensitive credentials (Hugging Face token and OAuth PKCE verifier) are encrypted with
 * Android Keystore AES-GCM (256-bit) bound via AAD to their preference key.
 * Non-secret app settings are stored in MODE_PRIVATE SharedPreferences (D18).
 * Never logs tokens or sensitive values.
 */
class SkyEncryptedPrefs(context: Context) {

    private val prefsLock = Any()
    private val keyLock = Any()

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("sky_secure_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<SkySettingsState> = _settings.asStateFlow()

    private fun getOrCreateAesKey(): SecretKey? = synchronized(keyLock) {
        try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey

            val keyGen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore"
            )
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            keyGen.generateKey()
        } catch (t: Throwable) {
            Log.w(TAG, "AndroidKeyStore unavailable: ${t.javaClass.simpleName}")
            null
        }
    }

    private fun encryptSecret(plainText: String, aadKey: String): String {
        if (plainText.isBlank()) return ""
        // Fail closed: if the Android Keystore is unavailable, store nothing rather than plaintext.
        val key = getOrCreateAesKey() ?: return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aadKey.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            // Versioned envelope (0x02) marks AAD-bound ciphertext (D26).
            val combined = ByteArray(2 + iv.size + cipherBytes.size)
            combined[0] = FORMAT_VERSION_AAD
            combined[1] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 2, iv.size)
            System.arraycopy(cipherBytes, 0, combined, 2 + iv.size, cipherBytes.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (t: Throwable) {
            Log.w(TAG, "Secret encryption failed: ${t.javaClass.simpleName}")
            ""
        }
    }

    private fun decryptSecret(encoded: String, aadKey: String): String {
        if (encoded.isBlank()) return ""
        val raw = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (_: Throwable) {
            return ""
        }
        if (raw.isEmpty()) return ""
        val key = getOrCreateAesKey() ?: return ""
        return try {
            val useAad: Boolean
            val headerLen: Int
            val ivLen: Int
            if (raw[0] == FORMAT_VERSION_AAD) {
                if (raw.size < 2 + MIN_GCM_IV_BYTES + GCM_TAG_BYTES) return ""
                useAad = true
                headerLen = 2
                ivLen = raw[1].toInt() and 0xFF
            } else {
                // Legacy v1 format without AAD (kept for seamless upgrades).
                if (raw.size < 1 + MIN_GCM_IV_BYTES + GCM_TAG_BYTES) return ""
                useAad = false
                headerLen = 1
                ivLen = raw[0].toInt() and 0xFF
            }
            if (ivLen !in MIN_GCM_IV_BYTES..MAX_GCM_IV_BYTES ||
                raw.size < headerLen + ivLen + GCM_TAG_BYTES
            ) {
                return ""
            }
            val iv = raw.copyOfRange(headerLen, headerLen + ivLen)
            val cipherBytes = raw.copyOfRange(headerLen + ivLen, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            if (useAad) {
                cipher.updateAAD(aadKey.toByteArray(Charsets.UTF_8))
            }
            val plain = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            // A token with control/whitespace/non-ASCII chars breaks or injects into HTTP headers.
            if (plain.any { it.code < 0x21 || it.code > 0x7E }) "" else plain
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isValidSecretChars(value: String): Boolean =
        value.isNotEmpty() && value.none { it.code < 0x21 || it.code > 0x7E }

    /**
     * Encrypts and saves the Hugging Face token synchronously (`commit()`).
     * Returns `true` when the token was cleared cleanly or encrypted & saved, `false` if invalid
     * or Keystore encryption failed (leaving any prior valid token intact, D2).
     */
    fun saveHfToken(token: String, username: String = ""): Boolean = synchronized(prefsLock) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            val ok = prefs.edit()
                .remove(KEY_HF_TOKEN_ENC)
                .remove(KEY_HF_USERNAME)
                .commit()
            refreshStateLocked()
            return ok
        }
        if (!isValidSecretChars(trimmed)) {
            return false
        }
        val encrypted = encryptSecret(trimmed, KEY_HF_TOKEN_ENC)
        if (encrypted.isEmpty()) {
            return false
        }
        val ok = prefs.edit()
            .putString(KEY_HF_TOKEN_ENC, encrypted)
            .putString(KEY_HF_USERNAME, username.trim())
            .commit()
        refreshStateLocked()
        ok
    }

    fun getHfToken(): String = synchronized(prefsLock) {
        val enc = prefs.getString(KEY_HF_TOKEN_ENC, "") ?: ""
        decryptSecret(enc, KEY_HF_TOKEN_ENC)
    }

    fun clearHfToken() = synchronized(prefsLock) {
        prefs.edit()
            .remove(KEY_HF_TOKEN_ENC)
            .remove(KEY_HF_USERNAME)
            .commit()
        refreshStateLocked()
    }

    /**
     * Saves the PKCE verifier bound to [state] and [clientId] with a TTL.
     * Returns `false` if [verifier]/[state] are blank or Keystore encryption failed (D29).
     */
    fun savePkceVerifier(verifier: String, state: String, clientId: String = ""): Boolean =
        synchronized(prefsLock) {
            if (verifier.isBlank() || state.isBlank()) return false
            val encrypted = encryptSecret(verifier, KEY_PKCE_VERIFIER)
            if (encrypted.isEmpty()) {
                prefs.edit()
                    .remove(KEY_PKCE_VERIFIER)
                    .remove(KEY_PKCE_STATE)
                    .remove(KEY_PKCE_CLIENT_ID)
                    .remove(KEY_PKCE_EXPIRES_AT)
                    .commit()
                return false
            }
            prefs.edit()
                .putString(KEY_PKCE_VERIFIER, encrypted)
                .putString(KEY_PKCE_STATE, state)
                .putString(KEY_PKCE_CLIENT_ID, clientId.trim())
                .putLong(KEY_PKCE_EXPIRES_AT, System.currentTimeMillis() + PKCE_TTL_MS)
                .commit()
        }

    data class PkceSession(val verifier: String, val clientId: String)

    fun consumePkceSession(expectedState: String): PkceSession? = synchronized(prefsLock) {
        val savedState = prefs.getString(KEY_PKCE_STATE, null)
        val encVerifier = prefs.getString(KEY_PKCE_VERIFIER, null)
        val savedClientId = prefs.getString(KEY_PKCE_CLIENT_ID, "") ?: ""
        val expiresAt = prefs.getLong(KEY_PKCE_EXPIRES_AT, 0L)
        prefs.edit()
            .remove(KEY_PKCE_STATE)
            .remove(KEY_PKCE_VERIFIER)
            .remove(KEY_PKCE_CLIENT_ID)
            .remove(KEY_PKCE_EXPIRES_AT)
            .commit()
        if (savedState.isNullOrBlank() || expectedState.isBlank() || encVerifier.isNullOrBlank()) {
            return null
        }
        if (expiresAt > 0L && System.currentTimeMillis() > expiresAt) {
            return null
        }
        val stateMatch = MessageDigest.isEqual(
            savedState.toByteArray(Charsets.UTF_8),
            expectedState.toByteArray(Charsets.UTF_8)
        )
        if (!stateMatch) return null
        val decrypted = decryptSecret(encVerifier, KEY_PKCE_VERIFIER)
        if (decrypted.isBlank()) return null  // D5: never return ""
        PkceSession(verifier = decrypted, clientId = savedClientId)
    }

    fun consumePkceVerifier(expectedState: String): String? =
        consumePkceSession(expectedState)?.verifier

    fun updateSettings(transform: (SkySettingsState) -> SkySettingsState): SkySettingsState =
        synchronized(prefsLock) {
            val current = loadSettingsLocked()
            val rawUpdated = transform(current)
            val updated = sanitizeSettings(rawUpdated).copy(
                hasHfToken = current.hasHfToken,
                hfUsername = current.hfUsername
            )
            prefs.edit()
                .putString("theme_preset", updated.themePreset.id)
                .putString("theme_mode", updated.themeMode.id)
                .putString("siri_wake_style", updated.siriWakeStyle.id)
                .putInt("vad_silence_ms", updated.vadSilenceMs)
                .putBoolean("auto_follow_up", updated.autoFollowUpListening)
                .putBoolean("tts_enabled", updated.ttsEnabled)
                .putFloat("tts_rate", updated.ttsSpeechRate)
                .putFloat("tts_pitch", updated.ttsPitch)
                .putBoolean("wifi_only_dl", updated.wifiOnlyDownloads)
                .putFloat("llm_temp", updated.llmTemperature)
                .putFloat("llm_top_p", updated.llmTopP)
                .putInt("llm_top_k", updated.llmTopK)
                .putFloat("llm_min_p", updated.llmMinP)
                .putFloat("llm_repeat_pen", updated.llmRepeatPenalty)
                .putInt("llm_max_tokens", updated.llmMaxTokens)
                .putInt("llm_ctx_size", updated.llmContextSize)
                .putInt("llm_threads", updated.llmThreads)
                .putBoolean("llm_flash_attn", updated.llmFlashAttn)
                .putBoolean("llm_gpu", updated.llmExperimentalGpu)
                .putBoolean("prefill_while_typing", updated.promptPrefillWhileTyping)
                .putBoolean("memory_enabled", updated.memoryEnabled)
                .putString("system_prompt", updated.systemPrompt)
                .putString("hf_client_id", updated.hfOAuthClientId)
                .putBoolean("setup_completed", updated.setupWizardCompleted)
                .putStringSet("disabled_tools", updated.disabledTools.toSet())
                .putStringSet("instant_tier2_tools", updated.instantTier2Tools.toSet())
                .commit()
            _settings.value = updated
            updated
        }

    fun wipeAllPreferences() = synchronized(prefsLock) {
        prefs.edit().clear().commit()
        synchronized(keyLock) {
            try {
                val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (keyStore.containsAlias(KEY_ALIAS)) {
                    keyStore.deleteEntry(KEY_ALIAS)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed deleting keystore alias: ${t.javaClass.simpleName}")
            }
        }
        refreshStateLocked()
    }

    private fun refreshStateLocked() {
        _settings.value = loadSettingsLocked()
    }

    private fun loadSettings(): SkySettingsState = synchronized(prefsLock) {
        loadSettingsLocked()
    }

    private fun loadSettingsLocked(): SkySettingsState {
        val presetId = prefs.getString("theme_preset", SkyThemePreset.SKY.id)
        val modeId = prefs.getString("theme_mode", SkyThemeMode.SYSTEM.id)
        val wakeId = prefs.getString("siri_wake_style", SiriWakeStyle.SIRI_GLOW.id)
        val encToken = prefs.getString(KEY_HF_TOKEN_ENC, "") ?: ""
        // D3: Only report signed in when stored ciphertext actually decrypts cleanly.
        val tokenDecryptable = encToken.isNotBlank() && decryptSecret(encToken, KEY_HF_TOKEN_ENC).isNotEmpty()

        val loaded = SkySettingsState(
            themePreset = SkyThemePreset.entries.find { it.id == presetId } ?: SkyThemePreset.SKY,
            themeMode = SkyThemeMode.entries.find { it.id == modeId } ?: SkyThemeMode.SYSTEM,
            siriWakeStyle = SiriWakeStyle.entries.find { it.id == wakeId } ?: SiriWakeStyle.SIRI_GLOW,
            vadSilenceMs = prefs.getInt("vad_silence_ms", 650),
            autoFollowUpListening = prefs.getBoolean("auto_follow_up", false),
            ttsEnabled = prefs.getBoolean("tts_enabled", true),
            ttsSpeechRate = prefs.getFloat("tts_rate", 1.05f),
            ttsPitch = prefs.getFloat("tts_pitch", 1.0f),
            wifiOnlyDownloads = prefs.getBoolean("wifi_only_dl", false),
            llmTemperature = prefs.getFloat("llm_temp", 0.7f),
            llmTopP = prefs.getFloat("llm_top_p", 0.9f),
            llmTopK = prefs.getInt("llm_top_k", 40),
            llmMinP = prefs.getFloat("llm_min_p", 0.05f),
            llmRepeatPenalty = prefs.getFloat("llm_repeat_pen", 1.1f),
            llmMaxTokens = prefs.getInt("llm_max_tokens", 512),
            llmContextSize = prefs.getInt("llm_ctx_size", 4096),
            llmThreads = prefs.getInt("llm_threads", 0),
            llmFlashAttn = prefs.getBoolean("llm_flash_attn", true),
            llmExperimentalGpu = prefs.getBoolean("llm_gpu", false),
            promptPrefillWhileTyping = prefs.getBoolean("prefill_while_typing", false), // PERF-S6
            memoryEnabled = prefs.getBoolean("memory_enabled", true),
            systemPrompt = prefs.getString(
                "system_prompt",
                "You are Sky, a calm, concise, privacy-first on-device AI assistant running locally on Android."
            ) ?: "",
            hfOAuthClientId = prefs.getString("hf_client_id", "") ?: "",
            hasHfToken = tokenDecryptable,
            hfUsername = if (tokenDecryptable) prefs.getString(KEY_HF_USERNAME, "") ?: "" else "",
            setupWizardCompleted = prefs.getBoolean("setup_completed", false),
            // D28: Always return defensive copies of StringSets.
            disabledTools = (prefs.getStringSet("disabled_tools", emptySet()) ?: emptySet()).toSet(),
            instantTier2Tools = (prefs.getStringSet("instant_tier2_tools", emptySet()) ?: emptySet()).toSet()
        )
        return sanitizeSettings(loaded)
    }

    private fun sanitizeFloat(v: Float, min: Float, max: Float, default: Float): Float =
        if (v.isFinite()) v.coerceIn(min, max) else default

    private fun sanitizeSettings(s: SkySettingsState): SkySettingsState = s.copy(
        vadSilenceMs = s.vadSilenceMs.coerceIn(250, 3000),
        ttsSpeechRate = sanitizeFloat(s.ttsSpeechRate, 0.5f, 2.0f, 1.05f),
        ttsPitch = sanitizeFloat(s.ttsPitch, 0.5f, 2.0f, 1.0f),
        llmTemperature = sanitizeFloat(s.llmTemperature, 0.0f, 2.0f, 0.7f),
        llmTopP = sanitizeFloat(s.llmTopP, 0.05f, 1.0f, 0.9f),
        llmTopK = s.llmTopK.coerceIn(0, 200),
        llmMinP = sanitizeFloat(s.llmMinP, 0.0f, 1.0f, 0.05f),
        llmRepeatPenalty = sanitizeFloat(s.llmRepeatPenalty, 1.0f, 2.0f, 1.1f),
        llmMaxTokens = s.llmMaxTokens.coerceIn(32, 4096),
        llmContextSize = s.llmContextSize.coerceIn(512, 16384),
        llmThreads = s.llmThreads.coerceIn(0, 12)
    )

    companion object {
        private const val TAG = "SkyEncryptedPrefs"
        private const val KEY_ALIAS = "sky_hf_aes_master_key"
        private const val KEY_HF_TOKEN_ENC = "hf_token_enc"
        private const val KEY_HF_USERNAME = "hf_username"
        private const val KEY_PKCE_VERIFIER = "hf_pkce_verifier"
        private const val KEY_PKCE_STATE = "hf_pkce_state"
        private const val KEY_PKCE_CLIENT_ID = "hf_pkce_client_id"
        private const val KEY_PKCE_EXPIRES_AT = "hf_pkce_expires_at"
        private const val FORMAT_VERSION_AAD: Byte = 0x02
        private const val MIN_GCM_IV_BYTES = 12
        private const val MAX_GCM_IV_BYTES = 16
        private const val GCM_TAG_BYTES = 16
        private const val PKCE_TTL_MS = 10L * 60L * 1000L
    }
}
