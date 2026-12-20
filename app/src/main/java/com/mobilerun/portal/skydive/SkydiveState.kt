package com.mobilerun.portal.skydive

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** What Skydive is doing right now + all user-configurable options stored in SharedPreferences. */
internal object SkydiveState {
    sealed class Phase {
        object Idle : Phase()
        object Connecting : Phase()
        data class Live(val muted: Boolean) : Phase()
        data class Ended(val message: String, val accessDenied: Boolean) : Phase()
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Phase) -> Unit>()

    @Volatile var phase: Phase = Phase.Idle
        private set

    val running get() = phase is Phase.Connecting || phase is Phase.Live

    @Volatile var signingIn = false
        private set

    fun setSigningIn(value: Boolean) {
        signingIn = value
        main.post { listeners.forEach { it(phase) } }
    }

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

    // --- Options ---

    private const val PREFS = "mobilerun_skydive"
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val EFFORTS = listOf("low", "medium", "high")
    val BANNER_DURATIONS_MS = listOf(-1L, 0L, 2500L, 5000L, 10000L, 30000L)
    val BANNER_MAX_LINES = listOf(1, 2, 3, 5)
    val NOTE_MODES = listOf("island", "off", "auto", "keep")
    val ISLAND_POSITIONS = listOf("camera", "below")
    val ISLAND_LONG_MODES = listOf("page", "scroll", "clip")
    val ISLAND_OFFSETS_DP = listOf(0, 2, 6, 12, 20)
    val NOTE_DURATIONS_MS = listOf(1500L, 3000L, 5000L, 8000L)
    val POINTER_SCALES = listOf(0f, 0.40f, 0.60f, 1.15f)
    val POINTER_ALPHAS = listOf(50, 90, 150, 255)
    val TTS_RATES = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f)
    val TTS_PITCHES = listOf(0.8f, 1.0f, 1.15f, 1.3f)

    // Thinking & mic
    fun effort(context: Context): String =
        prefs(context).getString("effort", "low")?.takeIf { it in EFFORTS } ?: "low"
    fun setEffort(context: Context, value: String) =
        prefs(context).edit().putString("effort", value).apply()

    fun keepListening(context: Context): Boolean =
        prefs(context).getBoolean("keep_listening", true)
    fun setKeepListening(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("keep_listening", value).apply()

    // Overlay / captions (minimal defaults so screen stays clean!)
    fun showStandingStatus(context: Context): Boolean =
        prefs(context).getBoolean("overlay_standing_status", true)
    fun setShowStandingStatus(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("overlay_standing_status", value).apply()

    fun bannerDurationMs(context: Context): Long =
        prefs(context).getLong("overlay_banner_ms", -1L)
    fun setBannerDurationMs(context: Context, value: Long) =
        prefs(context).edit().putLong("overlay_banner_ms", value).apply()

    fun bannerMaxLines(context: Context): Int =
        prefs(context).getInt("overlay_banner_lines", 1).coerceIn(1, 5)
    fun setBannerMaxLines(context: Context, value: Int) =
        prefs(context).edit().putInt("overlay_banner_lines", value.coerceIn(1, 5)).apply()

    fun noteMode(context: Context): String =
        prefs(context).getString("overlay_note_mode", "island")?.takeIf { it in NOTE_MODES } ?: "island"
    fun setNoteMode(context: Context, value: String) =
        prefs(context).edit().putString("overlay_note_mode", value).apply()

    fun noteDurationMs(context: Context): Long =
        prefs(context).getLong("overlay_note_ms", 3000L)
    fun setNoteDurationMs(context: Context, value: Long) =
        prefs(context).edit().putLong("overlay_note_ms", value).apply()

    fun showStrokes(context: Context): Boolean =
        prefs(context).getBoolean("overlay_show_strokes", true)
    fun islandPosition(context: Context): String =
        prefs(context).getString("island_position", "camera")?.takeIf { it in ISLAND_POSITIONS } ?: "camera"
    fun setIslandPosition(context: Context, value: String) =
        prefs(context).edit().putString("island_position", value).apply()

    fun islandLongMode(context: Context): String =
        prefs(context).getString("island_long_mode", "page")?.takeIf { it in ISLAND_LONG_MODES } ?: "page"
    fun setIslandLongMode(context: Context, value: String) =
        prefs(context).edit().putString("island_long_mode", value).apply()

    fun islandOffsetDp(context: Context): Int =
        prefs(context).getInt("island_offset_dp", 2).coerceIn(0, 40)
    fun setIslandOffsetDp(context: Context, value: Int) =
        prefs(context).edit().putInt("island_offset_dp", value.coerceIn(0, 40)).apply()

    fun setShowStrokes(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("overlay_show_strokes", value).apply()

    // Pointer
    fun pointerScale(context: Context): Float =
        prefs(context).getFloat("pointer_scale", 0.60f)
    fun setPointerScale(context: Context, value: Float) =
        prefs(context).edit().putFloat("pointer_scale", value).apply()

    fun pointerAlpha(context: Context): Int =
        prefs(context).getInt("pointer_alpha", 90).coerceIn(0, 255)
    fun setPointerAlpha(context: Context, value: Int) =
        prefs(context).edit().putInt("pointer_alpha", value.coerceIn(0, 255)).apply()

    fun pointerRipple(context: Context): Boolean =
        prefs(context).getBoolean("pointer_ripple", true)
    fun setPointerRipple(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("pointer_ripple", value).apply()

    // Local TTS voice (for reading screen labels aloud)
    fun ttsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("tts_enabled", true)
    fun setTtsEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("tts_enabled", value).apply()

    fun ttsVoiceName(context: Context): String =
        prefs(context).getString("tts_voice_name", "").orEmpty()
    fun setTtsVoiceName(context: Context, value: String) =
        prefs(context).edit().putString("tts_voice_name", value).apply()

    fun ttsRate(context: Context): Float =
        prefs(context).getFloat("tts_rate", 1.0f).coerceIn(0.5f, 2.5f)
    fun setTtsRate(context: Context, value: Float) =
        prefs(context).edit().putFloat("tts_rate", value.coerceIn(0.5f, 2.5f)).apply()

    fun ttsPitch(context: Context): Float =
        prefs(context).getFloat("tts_pitch", 1.0f).coerceIn(0.5f, 2.0f)
    fun setTtsPitch(context: Context, value: Float) =
        prefs(context).edit().putFloat("tts_pitch", value.coerceIn(0.5f, 2.0f)).apply()

    // Memory & privacy switches (stored as plain booleans; actual memory content is AES-256-GCM encrypted in SkydiveVault!)
    fun memoryEnabled(context: Context): Boolean =
        prefs(context).getBoolean("memory_enabled", true)
    fun setMemoryEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_enabled", value).apply()

    fun memoryAppsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("memory_include_apps", true)
    fun setMemoryAppsEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_include_apps", value).apply()

    fun memoryActionsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("memory_include_actions", true)
    fun setMemoryActionsEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_include_actions", value).apply()

    fun memoryAutoLog(context: Context): Boolean =
        prefs(context).getBoolean("memory_auto_log", true)
    fun setMemoryAutoLog(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_auto_log", value).apply()

    fun memoryRequireApproval(context: Context): Boolean =
        prefs(context).getBoolean("memory_require_approval", false)
    fun setMemoryRequireApproval(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_require_approval", value).apply()

    fun memoryLockView(context: Context): Boolean =
        prefs(context).getBoolean("memory_lock_view", false)
    fun setMemoryLockView(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_lock_view", value).apply()

    fun memoryLockExport(context: Context): Boolean =
        prefs(context).getBoolean("memory_lock_export", true)
    fun setMemoryLockExport(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("memory_lock_export", value).apply()
}
