package com.mobilerun.portal.skydive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AES-256-GCM storage for the Gemini API key + user options for Gemini Live.
 * Key lives under noBackupFilesDir (never plaintext in SharedPreferences, never backed up to cloud).
 */
internal object GeminiConfig {
    private const val PREFS = "mobilerun_gemini"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "mobilerun_gemini_key_v1"
    private const val FILE_NAME = "gemini_api_key.enc"
    private const val MAGIC: Byte = 1
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    val MODELS = listOf(
        "models/gemini-4-live",
        "models/gemini-3.8-live",
        "models/gemini-3-flash-live",
        "models/gemini-2.5-flash-native-audio-preview-12-2025",
        "models/gemini-live-1",
    )

    val MODEL_LABELS = listOf(
        "Gemini 4 Live（免费RPM/RPD不限，推荐）",
        "Gemini 3.8 Live（免费不限）",
        "Gemini 3 Flash Live（免费不限）",
        "Gemini 2.5 Native Audio（TPM 1M）",
        "Gemini Live 1（RPD 20）",
    )

    val VOICES = listOf("Aoede", "Kore", "Zephyr", "Puck", "Charon", "Fenrir", "Orus")

    val THINKING_LEVELS = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH")
    val THINKING_LABELS = listOf(
        "极速 MINIMAL（推荐，~0.6秒）",
        "轻度思考 LOW（复杂操作，~3秒）",
        "中度思考 MEDIUM（偏慢，~4-8秒）",
        "深度思考 HIGH（极慢 11-19秒，慎用）",
    )

    val FRAME_INTERVALS_MS = listOf(1000L, 500L, 1800L)
    val FRAME_LABELS = listOf("1.0 fps（推荐省额度）", "2.0 fps（更快，耗TPM）", "0.5 fps（最省额度）")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyFile(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, FILE_NAME)

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    fun hasApiKey(context: Context): Boolean = !apiKey(context).isNullOrBlank()

    fun maskedKey(context: Context): String {
        val k = apiKey(context) ?: return ""
        return if (k.length <= 6) "***" else "...${k.takeLast(4)}"
    }

    fun apiKey(context: Context): String? {
        val f = keyFile(context)
        if (!f.exists()) return null
        return runCatching {
            val raw = f.readBytes()
            if (raw.size <= 1 + IV_BYTES || raw[0] != MAGIC) return null
            val iv = raw.copyOfRange(1, 1 + IV_BYTES)
            val ct = raw.copyOfRange(1 + IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8).trim().ifEmpty { null }
        }.getOrNull()
    }

    fun saveApiKey(context: Context, rawKey: String): Boolean {
        val clean = GeminiProtocol.sanitizeKey(rawKey)
        if (clean.length < 16) return false
        val f = keyFile(context)
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        return runCatching {
            f.parentFile?.mkdirs()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val out = ByteArray(1 + iv.size + ct.size)
            out[0] = MAGIC
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
            tmp.writeBytes(out)
            if (!tmp.renameTo(f)) {
                f.writeBytes(out)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun clearApiKey(context: Context) {
        runCatching {
            keyFile(context).delete()
            File(keyFile(context).parentFile, "$FILE_NAME.tmp").delete()
        }
    }

    fun model(context: Context): String =
        prefs(context).getString("model", MODELS[0])?.takeIf { it in MODELS } ?: MODELS[0]
    fun setModel(context: Context, value: String) =
        prefs(context).edit().putString("model", value).apply()

    fun voice(context: Context): String =
        prefs(context).getString("voice", VOICES[0])?.takeIf { it in VOICES } ?: VOICES[0]
    fun setVoice(context: Context, value: String) =
        prefs(context).edit().putString("voice", value).apply()

    fun thinking(context: Context): String =
        prefs(context).getString("thinking", "MINIMAL")?.takeIf { it in THINKING_LEVELS } ?: "MINIMAL"
    fun setThinking(context: Context, value: String) =
        prefs(context).edit().putString("thinking", value).apply()

    fun frameIntervalMs(context: Context): Long =
        prefs(context).getLong("frame_interval_ms", 1000L).coerceIn(300L, 5000L)
    fun setFrameIntervalMs(context: Context, value: Long) =
        prefs(context).edit().putLong("frame_interval_ms", value).apply()

    /** Default true: GPT-style quiet worker (answer only when asked, silent while operating). */
    fun quietMode(context: Context): Boolean =
        prefs(context).getBoolean("quiet_mode", true)
    fun setQuietMode(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("quiet_mode", value).apply()

    /** Default true: only play voice when the user actually asked something (or AI must confirm/report failure). */
    fun speakOnlyWhenAsked(context: Context): Boolean =
        prefs(context).getBoolean("speak_only_when_asked", true)
    fun setSpeakOnlyWhenAsked(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("speak_only_when_asked", value).apply()

    /** Default true: inject built-in Chinese Android & Samsung One UI operation skills. */
    fun appSkillsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("app_skills_enabled", true)
    fun setAppSkillsEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("app_skills_enabled", value).apply()

    /** Default false: start silently ready without unsolicited greeting. */
    fun sendGreeting(context: Context): Boolean =
        prefs(context).getBoolean("send_greeting", false)
    fun setSendGreeting(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("send_greeting", value).apply()
}

internal object GeminiState {
    sealed class Phase {
        object Idle : Phase()
        object Connecting : Phase()
        object Live : Phase()
        data class Ended(val message: String) : Phase()
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Phase) -> Unit>()

    @Volatile var phase: Phase = Phase.Idle
        private set

    val running get() = phase is Phase.Connecting || phase is Phase.Live

    fun set(next: Phase) {
        phase = next
        main.post { listeners.forEach { it(next) } }
    }

    fun observe(listener: (Phase) -> Unit) {
        listeners += listener
        main.post { listener(phase) }
    }

    fun forget(listener: (Phase) -> Unit) {
        listeners -= listener
    }
}
