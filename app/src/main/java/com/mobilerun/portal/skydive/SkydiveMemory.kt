package com.mobilerun.portal.skydive

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Expanded on-device memory for Skydive (strictly local to this phone; never written to ChatGPT account memory):
 * 1) User-pinned preferences/rules
 * 2) Installed launcher apps list
 * 3) Recent operation trace & app switches (never stores raw typed text/passwords)
 * 4) Recent ChatGPT text replies
 * Also keeps a rolling local JSONL archive (up to 500 entries) under app-private files/.
 */
internal object SkydiveMemory {
    private const val PREFS = "mobilerun_skydive"
    private const val ARCHIVE_FILE = "skydive_memory_log.jsonl"

    private const val KEY_ENABLED = "memory_enabled"
    private const val KEY_PINNED = "memory_pinned"
    private const val KEY_AUTO_LOG = "memory_auto_log"
    private const val KEY_INCLUDE_APPS = "memory_include_apps"
    private const val KEY_INCLUDE_ACTIONS = "memory_include_actions"
    private const val KEY_REPLIES = "memory_history_json"
    private const val KEY_ACTIONS = "memory_actions_json"

    const val MAX_PINNED_CHARS = 2500
    const val MAX_APPS_CHARS = 2200
    const val MAX_ENTRY_CHARS = 180
    const val MAX_ACTION_CHARS = 120
    const val MAX_REPLY_ITEMS = 12
    const val MAX_REPLY_CHARS = 1200
    const val MAX_ACTION_ITEMS = 30
    const val MAX_ACTION_CHARS_TOTAL = 1700
    const val MAX_PROMPT_CHARS = 7600
    const val MAX_ARCHIVE_ITEMS = 500

    private const val APP_CACHE_TTL_MS = 60_000L

    private const val PROMPT_HEADER =
        "以下是仅保存在本机的用户记忆、已安装APP清单与最近操作轨迹，仅供本次会话背景参考。现在不要操作屏幕，也不要重复念出这些内容；只需简短回复“好的”并等待我的指令。"
    private const val SECTION_PINNED = "【固定记忆】"
    private const val SECTION_APPS = "【手机已装APP】"
    private const val SECTION_ACTIONS = "【最近操作轨迹与APP切换】"
    private const val SECTION_REPLIES = "【最近AI回复摘要】"

    private val IGNORE_SWITCH_PKGS = setOf(
        "com.android.systemui",
        "android",
    )

    private val TRIVIAL_REPLIES = setOf(
        "好", "好的", "好哒", "收到", "已记住", "记住了", "明白", "明白了",
        "ok", "okay", "got it", "noted", "understood", "done", "sure",
    )

    private val labelCache = ConcurrentHashMap<String, String>()
    @Volatile private var cachedApps: List<String> = emptyList()
    @Volatile private var cachedAppsAtMs: Long = 0L

    // --- Pure helpers (unit-testable without Android Context) ---

    internal fun normalize(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    internal fun shouldRecordReply(raw: String, lastEntry: String?): Boolean {
        val text = normalize(raw)
        if (text.isEmpty()) return false
        if (text == SkydiveSession.SAFETY_BANNER) return false
        if (text.contains(SECTION_PINNED) || text.contains(SECTION_APPS) ||
            text.contains(SECTION_ACTIONS) || text.contains(SECTION_REPLIES)
        ) return false
        val stripped = text.trimEnd('.', '。', '!', '！', '?', '？', ',', '，').lowercase()
        if (stripped in TRIVIAL_REPLIES) return false
        if (lastEntry != null && normalize(lastEntry).equals(text, ignoreCase = true)) return false
        return true
    }

    internal fun clip(raw: String, maxChars: Int): String {
        val text = normalize(raw)
        return if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"
    }

    internal fun parseList(rawJson: String?): MutableList<String> {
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

    internal fun encodeList(entries: List<String>, nowMs: Long = System.currentTimeMillis()): String {
        val arr = JSONArray()
        for (e in entries) arr.put(JSONObject().put("ts", nowMs).put("text", e))
        return arr.toString()
    }

    internal fun appendReplyList(existing: List<String>, raw: String): List<String>? {
        if (!shouldRecordReply(raw, existing.lastOrNull())) return null
        val next = existing.toMutableList()
        next += clip(raw, MAX_ENTRY_CHARS)
        while (next.size > MAX_REPLY_ITEMS) next.removeAt(0)
        while (next.size > 1 && next.sumOf { it.length + 3 } > MAX_REPLY_CHARS) next.removeAt(0)
        return next
    }

    internal fun appendActionList(existing: List<String>, raw: String): List<String>? {
        val entry = clip(raw, MAX_ACTION_CHARS)
        if (entry.isEmpty()) return null
        if (existing.lastOrNull() == entry) return null
        val next = existing.toMutableList()
        next += entry
        while (next.size > MAX_ACTION_ITEMS) next.removeAt(0)
        while (next.size > 1 && next.sumOf { it.length + 3 } > MAX_ACTION_CHARS_TOTAL) next.removeAt(0)
        return next
    }

    internal fun pct(coord: Float, size: Int): Int =
        (coord * 100f / maxOf(1, size)).toInt().coerceIn(0, 100)

    internal fun formatAppsLine(apps: List<String>, maxChars: Int = MAX_APPS_CHARS): String {
        if (apps.isEmpty()) return ""
        val sb = StringBuilder()
        var added = 0
        for (name in apps) {
            val sep = if (added == 0) "" else "、"
            if (sb.length + sep.length + name.length > maxChars) break
            sb.append(sep).append(name)
            added++
        }
        return sb.toString()
    }

    internal fun buildOpeningPrompt(
        enabled: Boolean,
        pinnedRaw: String,
        includeApps: Boolean,
        appLabels: List<String>,
        includeActions: Boolean,
        actionsRaw: List<String>,
        autoReplies: Boolean,
        repliesRaw: List<String>,
    ): String? {
        if (!enabled) return null
        val pinned = pinnedRaw.trim().take(MAX_PINNED_CHARS)
        val apps = if (includeApps) appLabels.map { normalize(it) }.filter { it.isNotEmpty() }.distinct() else emptyList()
        val keptActions = if (includeActions) actionsRaw.map { normalize(it) }.filter { it.isNotEmpty() }.toMutableList() else mutableListOf()
        val keptReplies = if (autoReplies) repliesRaw.map { normalize(it) }.filter { it.isNotEmpty() }.toMutableList() else mutableListOf()
        var appsLine = formatAppsLine(apps, MAX_APPS_CHARS)

        if (pinned.isEmpty() && appsLine.isEmpty() && keptActions.isEmpty() && keptReplies.isEmpty()) return null

        fun compose(): String = buildString {
            append(PROMPT_HEADER)
            if (pinned.isNotEmpty()) {
                append("\n\n").append(SECTION_PINNED).append("\n").append(pinned)
            }
            if (appsLine.isNotEmpty()) {
                append("\n\n").append(SECTION_APPS).append("\n").append(appsLine)
            }
            if (keptActions.isNotEmpty()) {
                append("\n\n").append(SECTION_ACTIONS)
                keptActions.forEach { append("\n- ").append(it) }
            }
            if (keptReplies.isNotEmpty()) {
                append("\n\n").append(SECTION_REPLIES)
                keptReplies.forEach { append("\n- ").append(it) }
            }
        }

        var result = compose()
        while (result.length > MAX_PROMPT_CHARS && keptActions.isNotEmpty()) {
            keptActions.removeAt(0)
            result = compose()
        }
        while (result.length > MAX_PROMPT_CHARS && keptReplies.isNotEmpty()) {
            keptReplies.removeAt(0)
            result = compose()
        }
        var appsCap = MAX_APPS_CHARS
        while (result.length > MAX_PROMPT_CHARS && appsLine.isNotEmpty() && appsCap > 200) {
            appsCap -= 200
            appsLine = formatAppsLine(apps, appsCap)
            result = compose()
        }
        return result.take(MAX_PROMPT_CHARS)
    }

    // --- Android SharedPreferences & local archive ---

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)
    fun setEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_ENABLED, value).apply() }

    fun isAutoLogEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_LOG, true)
    fun setAutoLogEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_AUTO_LOG, value).apply() }

    fun isAppsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_INCLUDE_APPS, true)
    fun setAppsEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_INCLUDE_APPS, value).apply() }

    fun isActionsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_INCLUDE_ACTIONS, true)
    fun setActionsEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_INCLUDE_ACTIONS, value).apply() }

    fun pinned(context: Context): String = prefs(context).getString(KEY_PINNED, "").orEmpty()
    fun setPinned(context: Context, value: String) {
        prefs(context).edit().putString(KEY_PINNED, value.take(MAX_PINNED_CHARS)).apply()
    }

    @Synchronized
    fun replyCount(context: Context): Int = parseList(prefs(context).getString(KEY_REPLIES, null)).size

    @Synchronized
    fun actionCount(context: Context): Int = parseList(prefs(context).getString(KEY_ACTIONS, null)).size

    fun appLabel(context: Context, pkg: String?): String {
        if (pkg.isNullOrBlank()) return "未知"
        labelCache[pkg]?.let { return it }
        val app = context.applicationContext
        val pm = app.packageManager
        val label = runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            normalize(pm.getApplicationLabel(info).toString())
        }.getOrDefault("").ifEmpty { pkg.substringAfterLast('.') }
        if (labelCache.size > 300) labelCache.clear()
        labelCache[pkg] = label
        return label
    }

    fun launcherApps(context: Context): List<String> {
        val now = System.currentTimeMillis()
        if (cachedApps.isNotEmpty() && now - cachedAppsAtMs < APP_CACHE_TTL_MS) return cachedApps
        val pm = context.applicationContext.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        }.getOrDefault(emptyList())
        val labels = LinkedHashSet<String>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == context.packageName) continue
            val lbl = runCatching { normalize(ri.loadLabel(pm).toString()) }.getOrDefault("")
            if (lbl.isNotEmpty()) {
                labelCache[pkg] = lbl
                labels += lbl
            }
        }
        val sorted = labels.sorted()
        cachedApps = sorted
        cachedAppsAtMs = now
        return sorted
    }

    private fun timeTag(): String =
        SimpleDateFormat("HH:mm", Locale.US).format(Date())

    private fun appendArchive(context: Context, kind: String, text: String) {
        runCatching {
            val file = File(context.applicationContext.filesDir, ARCHIVE_FILE)
            val line = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("kind", kind)
                .put("text", text)
                .toString() + "\n"
            file.appendText(line)
            if (file.length() > 200_000L) {
                val lines = file.readLines()
                if (lines.size > MAX_ARCHIVE_ITEMS) {
                    file.writeText(lines.takeLast(MAX_ARCHIVE_ITEMS).joinToString("\n") + "\n")
                }
            }
        }
    }

    @Synchronized
    fun clearHistory(context: Context) {
        prefs(context).edit().remove(KEY_REPLIES).remove(KEY_ACTIONS).apply()
        runCatching { File(context.applicationContext.filesDir, ARCHIVE_FILE).delete() }
    }

    @Synchronized
    fun recordReply(context: Context, raw: String): Boolean {
        if (!isEnabled(context) || !isAutoLogEnabled(context)) return false
        val p = prefs(context)
        val current = parseList(p.getString(KEY_REPLIES, null))
        val updated = appendReplyList(current, raw) ?: return false
        p.edit().putString(KEY_REPLIES, encodeList(updated)).apply()
        appendArchive(context, "reply", updated.last())
        return true
    }

    @Synchronized
    fun recordAction(context: Context, summary: String): Boolean {
        if (!isEnabled(context) || !isActionsEnabled(context)) return false
        val p = prefs(context)
        val stamped = "${timeTag()} $summary"
        val current = parseList(p.getString(KEY_ACTIONS, null))
        val updated = appendActionList(current, stamped) ?: return false
        p.edit().putString(KEY_ACTIONS, encodeList(updated)).apply()
        appendArchive(context, "action", updated.last())
        return true
    }

    fun recordAppSwitch(context: Context, fromPkg: String?, toPkg: String?) {
        if (toPkg.isNullOrBlank() || toPkg == fromPkg) return
        if (toPkg == context.packageName || toPkg in IGNORE_SWITCH_PKGS) return
        val fromName = if (fromPkg.isNullOrBlank() || fromPkg == context.packageName) "" else appLabel(context, fromPkg)
        val toName = appLabel(context, toPkg)
        val summary = if (fromName.isEmpty()) "打开APP[$toName]" else "切换APP: [$fromName]→[$toName]"
        recordAction(context, summary)
    }

    @Synchronized
    fun buildOpening(context: Context): String? {
        val p = prefs(context)
        val enabled = p.getBoolean(KEY_ENABLED, true)
        if (!enabled) return null
        val pinned = p.getString(KEY_PINNED, "").orEmpty()
        val includeApps = p.getBoolean(KEY_INCLUDE_APPS, true)
        val includeActions = p.getBoolean(KEY_INCLUDE_ACTIONS, true)
        val autoLog = p.getBoolean(KEY_AUTO_LOG, true)
        val apps = if (includeApps) launcherApps(context) else emptyList()
        val actions = if (includeActions) parseList(p.getString(KEY_ACTIONS, null)) else emptyList()
        val replies = if (autoLog) parseList(p.getString(KEY_REPLIES, null)) else emptyList()
        return buildOpeningPrompt(enabled, pinned, includeApps, apps, includeActions, actions, autoLog, replies)
    }
}
