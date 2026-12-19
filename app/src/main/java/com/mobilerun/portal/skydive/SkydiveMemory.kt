package com.mobilerun.portal.skydive

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local memory for Skydive: user-pinned preferences plus a rolling summary of recent ChatGPT replies.
 * Stored strictly on device in SharedPreferences and injected quietly once a session activates.
 */
internal object SkydiveMemory {
    private const val PREFS = "mobilerun_skydive"
    private const val KEY_ENABLED = "memory_enabled"
    private const val KEY_PINNED = "memory_pinned"
    private const val KEY_AUTO_LOG = "memory_auto_log"
    private const val KEY_HISTORY = "memory_history_json"

    const val MAX_PINNED_CHARS = 3000
    const val MAX_ENTRY_CHARS = 200
    const val MAX_HISTORY_ITEMS = 15
    const val MAX_HISTORY_CHARS = 2200
    const val MAX_PROMPT_CHARS = 6000

    private const val PROMPT_HEADER =
        "以下是用户的固定记忆与历史摘要，仅供本次会话背景参考。现在不要操作屏幕，也不要重复念出这些内容；只需简短回复“好的”并等待我的指令。"
    private const val SECTION_PINNED = "【固定记忆】"
    private const val SECTION_HISTORY = "【最近会话回复摘要】"

    private val TRIVIAL_REPLIES = setOf(
        "好", "好的", "好哒", "收到", "已记住", "记住了", "明白", "明白了",
        "ok", "okay", "got it", "noted", "understood", "done", "sure",
    )

    // --- Pure helpers (unit-testable without Android Context) ---

    internal fun normalize(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    internal fun shouldRecord(raw: String, lastEntry: String?): Boolean {
        val text = normalize(raw)
        if (text.isEmpty()) return false
        if (text == SkydiveSession.SAFETY_BANNER) return false
        if (text.contains(SECTION_PINNED) || text.contains(SECTION_HISTORY)) return false
        val stripped = text.trimEnd('.', '。', '!', '！', '?', '？', ',', '，').lowercase()
        if (stripped in TRIVIAL_REPLIES) return false
        if (lastEntry != null && normalize(lastEntry).equals(text, ignoreCase = true)) return false
        return true
    }

    internal fun clipEntry(raw: String): String {
        val text = normalize(raw)
        return if (text.length <= MAX_ENTRY_CHARS) text else text.take(MAX_ENTRY_CHARS - 1) + "…"
    }

    internal fun parseHistory(rawJson: String?): MutableList<String> {
        val out = mutableListOf<String>()
        if (rawJson.isNullOrBlank()) return out
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return out
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            val text = when (item) {
                is JSONObject -> item.optString("text")
                is String -> item
                else -> ""
            }
            val norm = normalize(text)
            if (norm.isNotEmpty()) out += norm
        }
        return out
    }

    internal fun encodeHistory(entries: List<String>, nowMs: Long = System.currentTimeMillis()): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().put("ts", nowMs).put("text", e))
        }
        return arr.toString()
    }

    internal fun appendHistory(existing: List<String>, raw: String): List<String>? {
        if (!shouldRecord(raw, existing.lastOrNull())) return null
        val next = existing.toMutableList()
        next += clipEntry(raw)
        while (next.size > MAX_HISTORY_ITEMS) next.removeAt(0)
        while (next.size > 1 && next.sumOf { it.length + 3 } > MAX_HISTORY_CHARS) next.removeAt(0)
        return next
    }

    internal fun buildOpeningPrompt(
        enabled: Boolean,
        pinnedRaw: String,
        autoLog: Boolean,
        historyEntries: List<String>,
    ): String? {
        if (!enabled) return null
        val pinned = pinnedRaw.trim().take(MAX_PINNED_CHARS)
        val history = if (autoLog) historyEntries.map { normalize(it) }.filter { it.isNotEmpty() } else emptyList()
        if (pinned.isEmpty() && history.isEmpty()) return null

        val kept = history.toMutableList()
        fun compose(): String = buildString {
            append(PROMPT_HEADER)
            if (pinned.isNotEmpty()) {
                append("\n\n").append(SECTION_PINNED).append("\n").append(pinned)
            }
            if (kept.isNotEmpty()) {
                append("\n\n").append(SECTION_HISTORY)
                kept.forEach { append("\n- ").append(it) }
            }
        }

        var result = compose()
        while (result.length > MAX_PROMPT_CHARS && kept.isNotEmpty()) {
            kept.removeAt(0)
            result = compose()
        }
        return result.take(MAX_PROMPT_CHARS)
    }

    // --- SharedPreferences accessors ---

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun isAutoLogEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_LOG, true)

    fun setAutoLogEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_LOG, value).apply()
    }

    fun pinned(context: Context): String =
        prefs(context).getString(KEY_PINNED, "").orEmpty()

    fun setPinned(context: Context, value: String) {
        val clipped = value.take(MAX_PINNED_CHARS)
        prefs(context).edit().putString(KEY_PINNED, clipped).apply()
    }

    @Synchronized
    fun historyCount(context: Context): Int =
        parseHistory(prefs(context).getString(KEY_HISTORY, null)).size

    @Synchronized
    fun clearHistory(context: Context) {
        prefs(context).edit().remove(KEY_HISTORY).apply()
    }

    @Synchronized
    fun recordReply(context: Context, raw: String): Boolean {
        if (!isEnabled(context) || !isAutoLogEnabled(context)) return false
        val p = prefs(context)
        val current = parseHistory(p.getString(KEY_HISTORY, null))
        val updated = appendHistory(current, raw) ?: return false
        p.edit().putString(KEY_HISTORY, encodeHistory(updated)).apply()
        return true
    }

    @Synchronized
    fun buildOpening(context: Context): String? {
        val p = prefs(context)
        val enabled = p.getBoolean(KEY_ENABLED, true)
        val pinned = p.getString(KEY_PINNED, "").orEmpty()
        val autoLog = p.getBoolean(KEY_AUTO_LOG, true)
        val history = if (autoLog) parseHistory(p.getString(KEY_HISTORY, null)) else emptyList()
        return buildOpeningPrompt(enabled, pinned, autoLog, history)
    }
}
