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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Encrypted, categorized, approval-gated, multi-session local memory store for Skydive.
 * - All data stays strictly on this phone inside [SkydiveVault] (AES-256-GCM, AndroidKeyStore).
 * - One-time migrates & wipes old plaintext prefs (`memory_pinned`, `memory_history_json`, `memory_actions_json`)
 *   and `files/skydive_memory_log.jsonl`, splitting old logs into dated multi-session records!
 * - New auto-captured replies & session summaries enter a pending approval queue by default.
 */
internal object SkydiveMemory {
    private const val PREFS = "mobilerun_skydive"
    private const val LEGACY_ARCHIVE = "skydive_memory_log.jsonl"
    private const val LEGACY_PINNED = "memory_pinned"
    private const val LEGACY_REPLIES = "memory_history_json"
    private const val LEGACY_ACTIONS = "memory_actions_json"

    // Categories
    const val CAT_PREF = "pref"
    const val CAT_APP = "app"
    const val CAT_WORKFLOW = "workflow"
    const val CAT_NOTE = "note"
    const val CAT_SESSION = "session"
    const val CAT_REPLY = "reply"

    val CATEGORIES = listOf(CAT_PREF, CAT_APP, CAT_WORKFLOW, CAT_NOTE, CAT_SESSION, CAT_REPLY)

    const val MAX_ITEM_CHARS = 800
    const val MAX_PENDING_ITEMS = 60
    const val MAX_AUTO_REPLIES = 25
    const val MAX_SESSION_ITEMS = 30
    const val MAX_ACTION_ITEMS = 40
    const val MAX_PROMPT_CHARS = 1150
    private const val BUDGET_APPROVED = 580
    private const val BUDGET_AUTO_REPLY = 180
    private const val MAX_PROMPT_AUTO_REPLIES = 3
    private const val BUDGET_SESSIONS = 220
    private const val MAX_PROMPT_SESSIONS = 3
    private const val BUDGET_APPS = 140
    private const val BUDGET_ACTIONS = 140
    private const val APP_CACHE_TTL_MS = 60_000L
    private const val SESSION_GAP_MS = 10 * 60_000L

    private const val HEADER =
        "本机加密记忆（背景参考，勿复述）。说“记住…”时回“已记住：<精简内容>”会自动置顶。"

    private val REMEMBER_CUE_RE = Regex("""(?:已记住|记住了|已帮你记住|已更新记忆|已更新偏好)\s*[:：]\s*([^。！？\n]{2,200})""")
    private val COORD_NOISE_RE = Regex("""\(\d+%?,\s*\d+%?(?:→\d+%?,\s*\d+%?)?\)""")
    private val CANON_STRIP_RE = Regex("""[\s，。！？、；："'“”‘’()（）\[\]【】,.!?;:\-]+""")
    private val APP_BRACKET_RE = Regex("""\[([^\]]+)]""")

    private val IGNORE_SWITCH_PKGS = setOf("com.android.systemui", "android")
    private val TRIVIAL_REPLIES = setOf(
        "好", "好的", "好哒", "收到", "已记住", "记住了", "明白", "明白了",
        "我在", "在的", "请说", "我在请说", "好的我在", "好的请说", "好的还有吗",
        "有什么可以帮你", "有什么可以帮您", "需要我继续吗", "继续吗", "好的稍等", "稍等",
        "ok", "okay", "gotit", "noted", "understood", "done", "sure",
    )

    data class MemoryItem(
        val id: String,
        val category: String,
        val text: String,
        val ts: Long,
        val pinned: Boolean,
    )

    data class PendingItem(
        val id: String,
        val category: String,
        val text: String,
        val ts: Long,
        val source: String,
    )

    data class SessionRecord(
        val id: String,
        val startTs: Long,
        val endTs: Long,
        val apps: List<String>,
        val replies: List<String>,
        val actionCount: Int,
    )

    data class ActionEntry(
        val ts: Long,
        val text: String,
        val count: Int = 1,
    )

    data class VaultData(
        val items: MutableList<MemoryItem> = mutableListOf(),
        val pending: MutableList<PendingItem> = mutableListOf(),
        val sessions: MutableList<SessionRecord> = mutableListOf(),
        val actions: MutableList<ActionEntry> = mutableListOf(),
        var lastInjectedAtMs: Long = 0L,
        var lastInjectedChars: Int = 0,
        var lastInjectedStats: String = "",
    )

    // In-memory live session tracking
    @Volatile private var activeSessionId: String = ""
    @Volatile private var activeSessionStartMs: Long = 0L
    private val activeSessionApps = LinkedHashSet<String>()
    private val activeSessionReplies = mutableListOf<String>()
    private var activeSessionActions = 0

    private val labelCache = ConcurrentHashMap<String, String>()
    @Volatile private var cachedApps: List<String> = emptyList()
    @Volatile private var cachedAppsAtMs: Long = 0L
    @Volatile private var cachedVault: VaultData? = null

    fun categoryLabel(cat: String): String = when (cat) {
        CAT_PREF -> "偏好"
        CAT_APP -> "常用APP"
        CAT_WORKFLOW -> "操作习惯"
        CAT_NOTE -> "任务备忘"
        CAT_SESSION -> "历次会话"
        CAT_REPLY -> "AI回复"
        else -> "其他"
    }

    internal fun normalize(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    internal fun canonicalKey(raw: String): String =
        normalize(raw).lowercase().replace(CANON_STRIP_RE, "")

    internal fun fmtDateTime(ts: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ts))

    internal fun fmtShortTime(ts: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).format(Date(ts))

    internal fun pct(coord: Float, size: Int): Int =
        (coord * 100f / maxOf(1, size)).toInt().coerceIn(0, 100)

    internal fun shouldRecordReply(raw: String, lastEntry: String?): Boolean {
        val text = normalize(raw)
        if (text.isEmpty()) return false
        if (text == SkydiveSession.SAFETY_BANNER) return false
        if (text.contains("【固定偏好") || text.contains("【历次沟通摘要") ||
            text.contains("【本机已装APP】") || text.contains("【最近操作轨迹") ||
            text.contains("【核心记忆") || text.contains("【近期会话")
        ) return false
        val key = canonicalKey(text)
        if (key.length < 3 || key in TRIVIAL_REPLIES) return false
        if (lastEntry != null && canonicalKey(lastEntry) == key) return false
        return true
    }

    /** Coalesces consecutive identical action strings (e.g. "在[X]滑动 x5") so old sessions stay visible. */
    internal fun appendCoalescedAction(list: MutableList<ActionEntry>, ts: Long, raw: String) {
        val clean = normalize(raw).take(120)
        if (clean.isEmpty()) return
        val last = list.lastOrNull()
        if (last != null && last.text == clean && ts - last.ts <= 180_000L) {
            list[list.lastIndex] = last.copy(ts = ts, count = last.count + 1)
        } else {
            list += ActionEntry(ts, clean, 1)
        }
        while (list.size > MAX_ACTION_ITEMS) list.removeAt(0)
    }

    internal fun formatAppsLine(apps: List<String>, maxChars: Int): String {
        if (apps.isEmpty()) return ""
        val sb = StringBuilder()
        var count = 0
        for (a in apps) {
            val sep = if (count == 0) "" else "、"
            if (sb.length + sep.length + a.length > maxChars) break
            sb.append(sep).append(a)
            count++
        }
        return sb.toString()
    }

    // --- Serialization ---

    private fun toJson(v: VaultData): String {
        val root = JSONObject()
        val itemsArr = JSONArray()
        for (it in v.items) {
            itemsArr.put(
                JSONObject()
                    .put("id", it.id).put("cat", it.category)
                    .put("text", it.text).put("ts", it.ts).put("pinned", it.pinned),
            )
        }
        val pendArr = JSONArray()
        for (p in v.pending) {
            pendArr.put(
                JSONObject()
                    .put("id", p.id).put("cat", p.category)
                    .put("text", p.text).put("ts", p.ts).put("src", p.source),
            )
        }
        val sessArr = JSONArray()
        for (s in v.sessions) {
            sessArr.put(
                JSONObject()
                    .put("id", s.id).put("start", s.startTs).put("end", s.endTs)
                    .put("apps", JSONArray(s.apps))
                    .put("replies", JSONArray(s.replies))
                    .put("actions", s.actionCount),
            )
        }
        val actArr = JSONArray()
        for (a in v.actions) {
            actArr.put(JSONObject().put("ts", a.ts).put("text", a.text).put("n", a.count))
        }
        return root
            .put("v", 1)
            .put("items", itemsArr)
            .put("pending", pendArr)
            .put("sessions", sessArr)
            .put("actions", actArr)
            .put("lastInjAt", v.lastInjectedAtMs)
            .put("lastInjChars", v.lastInjectedChars)
            .put("lastInjStats", v.lastInjectedStats)
            .toString()
    }

    private fun fromJson(raw: String): VaultData? = runCatching {
        val root = JSONObject(raw)
        val out = VaultData()
        root.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.items += MemoryItem(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    category = o.optString("cat", CAT_NOTE),
                    text = o.optString("text"),
                    ts = o.optLong("ts"),
                    pinned = o.optBoolean("pinned", false),
                )
            }
        }
        root.optJSONArray("pending")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.pending += PendingItem(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    category = o.optString("cat", CAT_REPLY),
                    text = o.optString("text"),
                    ts = o.optLong("ts"),
                    source = o.optString("src", "自动记录"),
                )
            }
        }
        root.optJSONArray("sessions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val apps = mutableListOf<String>()
                o.optJSONArray("apps")?.let { a -> for (j in 0 until a.length()) apps += a.optString(j) }
                val reps = mutableListOf<String>()
                o.optJSONArray("replies")?.let { r -> for (j in 0 until r.length()) reps += r.optString(j) }
                out.sessions += SessionRecord(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    startTs = o.optLong("start"),
                    endTs = o.optLong("end"),
                    apps = apps,
                    replies = reps,
                    actionCount = o.optInt("actions", 0),
                )
            }
        }
        root.optJSONArray("actions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.actions += ActionEntry(
                    ts = o.optLong("ts"),
                    text = o.optString("text"),
                    count = o.optInt("n", 1).coerceAtLeast(1),
                )
            }
        }
        out.lastInjectedAtMs = root.optLong("lastInjAt", 0L)
        out.lastInjectedChars = root.optInt("lastInjChars", 0)
        out.lastInjectedStats = root.optString("lastInjStats", "")
        out
    }.getOrNull()

    // --- Vault Load & One-Time Plaintext Migration ---

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun loadLocked(context: Context): VaultData {
        cachedVault?.let { return it }
        val raw = SkydiveVault.read(context)
        val parsed = raw?.let(::fromJson)
        if (parsed != null) {
            if (compactAutoRepliesLocked(parsed)) {
                saveLocked(context, parsed)
            } else {
                cachedVault = parsed
            }
            return parsed
        }
        // Migrate legacy v1.0.3 plaintext storage once, grouping historical jsonl into dated sessions!
        val migrated = migrateLegacyLocked(context)
        saveLocked(context, migrated)
        return migrated
    }

    private fun saveLocked(context: Context, data: VaultData) {
        cachedVault = data
        SkydiveVault.write(context, toJson(data))
    }

    private fun migrateLegacyLocked(context: Context): VaultData {
        val data = VaultData()
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val oldPinned = p.getString(LEGACY_PINNED, "").orEmpty().trim()
        if (oldPinned.isNotEmpty()) {
            val safe = MemoryPrivacy.redact(oldPinned)
            data.items += MemoryItem(UUID.randomUUID().toString(), CAT_PREF, safe, now, pinned = true)
        }

        // Parse legacy jsonl into multi-session records split by 10-minute gaps
        val legacyFile = File(context.applicationContext.filesDir, LEGACY_ARCHIVE)
        val events = mutableListOf<Triple<Long, String, String>>()
        if (legacyFile.exists()) {
            runCatching {
                legacyFile.forEachLine { line ->
                    val o = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                    val ts = o.optLong("ts", 0L)
                    val kind = o.optString("kind")
                    val text = normalize(o.optString("text"))
                    if (ts > 0 && text.isNotEmpty()) events += Triple(ts, kind, MemoryPrivacy.redact(text))
                }
            }
        }
        if (events.isNotEmpty()) {
            events.sortBy { it.first }
            val appRegex = Regex("""\[([^\]]+)]""")
            var sStart = events.first().first
            var sEnd = sStart
            val sApps = LinkedHashSet<String>()
            val sReps = mutableListOf<String>()
            var sActs = 0
            fun flushSession() {
                if (sReps.isNotEmpty() || sActs > 0) {
                    data.sessions += SessionRecord(
                        id = UUID.randomUUID().toString(),
                        startTs = sStart,
                        endTs = sEnd,
                        apps = sApps.take(8),
                        replies = sReps.takeLast(4),
                        actionCount = sActs,
                    )
                }
                sApps.clear(); sReps.clear(); sActs = 0
            }
            for ((ts, kind, txt) in events) {
                if (ts - sEnd > SESSION_GAP_MS) {
                    flushSession()
                    sStart = ts
                }
                sEnd = ts
                if (kind == "reply") {
                    if (shouldRecordReply(txt, sReps.lastOrNull())) sReps += txt.take(140)
                } else {
                    sActs++
                    val stripTime = txt.replace(Regex("""^\d{2}:\d{2}\s*"""), "")
                    appRegex.findAll(stripTime).forEach { sApps += it.groupValues[1] }
                    appendCoalescedAction(data.actions, ts, stripTime)
                }
            }
            flushSession()
            while (data.sessions.size > MAX_SESSION_ITEMS) data.sessions.removeAt(0)
        }

        // Also rescue any legacy memory_history_json replies not already in sessions
        val oldRepliesJson = p.getString(LEGACY_REPLIES, null)
        if (!oldRepliesJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(oldRepliesJson)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val ts = o.optLong("ts", now)
                    val txt = MemoryPrivacy.redact(normalize(o.optString("text")))
                    if (txt.isEmpty() || !shouldRecordReply(txt, null)) continue
                    val exists = data.sessions.any { s -> s.replies.any { it.startsWith(txt.take(24)) } } ||
                        data.items.any { it.text == txt }
                    if (!exists) {
                        data.items += MemoryItem(UUID.randomUUID().toString(), CAT_REPLY, txt.take(200), ts, pinned = false)
                    }
                }
            }
        }

        // Wipe plaintext legacy storage immediately after migration!
        p.edit().remove(LEGACY_PINNED).remove(LEGACY_REPLIES).remove(LEGACY_ACTIONS).apply()
        runCatching { if (legacyFile.exists()) legacyFile.delete() }
        return data
    }

    // --- Public CRUD / Approval API ---

    @Synchronized
    fun snapshot(context: Context): VaultData {
        val d = loadLocked(context)
        return VaultData(
            items = d.items.toMutableList(),
            pending = d.pending.toMutableList(),
            sessions = d.sessions.toMutableList(),
            actions = d.actions.toMutableList(),
            lastInjectedAtMs = d.lastInjectedAtMs,
            lastInjectedChars = d.lastInjectedChars,
            lastInjectedStats = d.lastInjectedStats,
        )
    }

    /** Returns error message if blocked by sensitive-info filter, else null on success. */
    @Synchronized
    fun addItem(context: Context, category: String, rawText: String, pinned: Boolean = false): String? {
        val text = rawText.trim().take(MAX_ITEM_CHARS)
        if (text.isEmpty()) return "内容不能为空"
        if (MemoryPrivacy.isHardBlocked(text)) {
            val reasons = MemoryPrivacy.detectReasons(text).joinToString("、")
            return "已拦截敏感信息（$reasons），请勿将密码、密钥、证件号、银行卡或验证码存入记忆。"
        }
        val safeText = MemoryPrivacy.redact(text)
        val data = loadLocked(context)
        val cat = if (category in CATEGORIES) category else CAT_NOTE
        data.items += MemoryItem(UUID.randomUUID().toString(), cat, safeText, System.currentTimeMillis(), pinned)
        saveLocked(context, data)
        return null
    }

    /** Returns error message if blocked by sensitive-info filter, else null on success. */
    @Synchronized
    fun updateItem(context: Context, id: String, category: String, rawText: String, pinned: Boolean): String? {
        val text = rawText.trim().take(MAX_ITEM_CHARS)
        if (text.isEmpty()) return "内容不能为空"
        if (MemoryPrivacy.isHardBlocked(text)) {
            val reasons = MemoryPrivacy.detectReasons(text).joinToString("、")
            return "已拦截敏感信息（$reasons），请移除后再保存。"
        }
        val safeText = MemoryPrivacy.redact(text)
        val data = loadLocked(context)
        val idx = data.items.indexOfFirst { it.id == id }
        if (idx < 0) return "未找到该条记忆"
        val cat = if (category in CATEGORIES) category else data.items[idx].category
        data.items[idx] = data.items[idx].copy(category = cat, text = safeText, pinned = pinned, ts = System.currentTimeMillis())
        saveLocked(context, data)
        return null
    }

    @Synchronized
    fun deleteItem(context: Context, id: String) {
        val data = loadLocked(context)
        if (data.items.removeAll { it.id == id }) saveLocked(context, data)
    }

    @Synchronized
    fun deleteSession(context: Context, id: String) {
        val data = loadLocked(context)
        if (data.sessions.removeAll { it.id == id }) saveLocked(context, data)
    }

    @Synchronized
    fun approvePending(context: Context, id: String, editedText: String? = null, category: String? = null): String? {
        val data = loadLocked(context)
        val idx = data.pending.indexOfFirst { it.id == id }
        if (idx < 0) return "记录已处理"
        val p = data.pending[idx]
        val finalText = (editedText ?: p.text).trim().take(MAX_ITEM_CHARS)
        if (finalText.isEmpty()) return "内容不能为空"
        if (MemoryPrivacy.isHardBlocked(finalText)) {
            val reasons = MemoryPrivacy.detectReasons(finalText).joinToString("、")
            return "已拦截敏感信息（$reasons），无法加入正式记忆。"
        }
        val safe = MemoryPrivacy.redact(finalText)
        val finalCat = category?.takeIf { it in CATEGORIES } ?: p.category
        data.pending.removeAt(idx)
        data.items += MemoryItem(UUID.randomUUID().toString(), finalCat, safe, System.currentTimeMillis(), pinned = false)
        saveLocked(context, data)
        return null
    }

    @Synchronized
    fun rejectPending(context: Context, id: String) {
        val data = loadLocked(context)
        if (data.pending.removeAll { it.id == id }) saveLocked(context, data)
    }

    @Synchronized
    fun approveAllPending(context: Context): Int {
        val data = loadLocked(context)
        var added = 0
        val kept = mutableListOf<PendingItem>()
        for (p in data.pending) {
            if (MemoryPrivacy.isHardBlocked(p.text)) {
                kept += p
                continue
            }
            data.items += MemoryItem(UUID.randomUUID().toString(), p.category, MemoryPrivacy.redact(p.text), p.ts, false)
            added++
        }
        data.pending.clear()
        data.pending.addAll(kept)
        saveLocked(context, data)
        return added
    }

    @Synchronized
    fun clearPending(context: Context) {
        val data = loadLocked(context)
        data.pending.clear()
        saveLocked(context, data)
    }

    @Synchronized
    fun clearActions(context: Context) {
        val data = loadLocked(context)
        data.actions.clear()
        saveLocked(context, data)
    }

    @Synchronized
    fun clearAll(context: Context) {
        cachedVault = VaultData()
        SkydiveVault.wipe(context)
        saveLocked(context, VaultData())
    }

    internal fun extractPinnedFact(safeText: String): String? =
        REMEMBER_CUE_RE.find(safeText)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('.', '。', '!', '！', ';', '；')?.take(MAX_ITEM_CHARS)?.takeIf { it.length >= 2 }

    // --- Live Session Hooks ---

    private fun syncActiveSessionLocked(data: VaultData, endTs: Long) {
        if (activeSessionStartMs <= 0L) return
        if (activeSessionReplies.isEmpty() && activeSessionActions == 0) return
        if (activeSessionId.isEmpty()) activeSessionId = UUID.randomUUID().toString()
        val rec = SessionRecord(
            id = activeSessionId,
            startTs = activeSessionStartMs,
            endTs = endTs,
            apps = activeSessionApps.take(8),
            replies = activeSessionReplies.takeLast(5),
            actionCount = activeSessionActions,
        )
        val idx = data.sessions.indexOfFirst { it.id == activeSessionId }
        if (idx >= 0) {
            data.sessions[idx] = rec
        } else {
            data.sessions += rec
            while (data.sessions.size > MAX_SESSION_ITEMS) data.sessions.removeAt(0)
        }
    }

    /** Removes duplicate/trivial non-pinned auto-replies while preserving every pinned or manual memory item. */
    private fun compactAutoRepliesLocked(data: VaultData): Boolean {
        val before = data.items.size
        val seenCoreKeys = HashSet<String>()
        for (it in data.items) {
            if (it.pinned || it.category != CAT_REPLY) seenCoreKeys += canonicalKey(it.text)
        }
        val kept = mutableListOf<MemoryItem>()
        val seenReplyKeys = HashSet<String>()
        // Walk newest -> oldest so the latest version of any duplicate auto-reply wins.
        for (it in data.items.asReversed()) {
            if (it.pinned || it.category != CAT_REPLY) {
                kept.add(0, it)
                continue
            }
            val key = canonicalKey(it.text)
            if (key.length < 3 || key in TRIVIAL_REPLIES || key in seenCoreKeys || !seenReplyKeys.add(key)) {
                continue
            }
            kept.add(0, it)
        }
        var changed = kept.size != before
        if (changed) {
            data.items.clear()
            data.items.addAll(kept)
        }
        val sizeBeforeTrim = data.items.size
        trimAutoRepliesLocked(data)
        if (data.items.size != sizeBeforeTrim) changed = true
        while (data.actions.size > MAX_ACTION_ITEMS) {
            data.actions.removeAt(0)
            changed = true
        }
        return changed
    }

    private fun trimAutoRepliesLocked(data: VaultData) {
        var autoCount = data.items.count { it.category == CAT_REPLY && !it.pinned }
        if (autoCount <= MAX_AUTO_REPLIES) return
        val iter = data.items.iterator()
        while (iter.hasNext() && autoCount > MAX_AUTO_REPLIES) {
            val it = iter.next()
            if (it.category == CAT_REPLY && !it.pinned) {
                iter.remove()
                autoCount--
            }
        }
    }

    @Synchronized
    fun beginSession() {
        activeSessionId = UUID.randomUUID().toString()
        activeSessionStartMs = System.currentTimeMillis()
        activeSessionApps.clear()
        activeSessionReplies.clear()
        activeSessionActions = 0
    }

    @Synchronized
    fun endSession(context: Context) {
        val start = activeSessionStartMs
        if (start <= 0L) return
        val end = System.currentTimeMillis()
        if (activeSessionReplies.isEmpty() && activeSessionActions == 0) {
            activeSessionId = ""
            activeSessionStartMs = 0L
            return
        }

        val data = loadLocked(context)
        val appsList = activeSessionApps.take(8)
        val repsList = activeSessionReplies.takeLast(5)
        if (SkydiveState.memoryRequireApproval(context)) {
            val summary = buildString {
                append("${fmtDateTime(start)} 会话（${activeSessionActions}步")
                if (appsList.isNotEmpty()) append("，涉及：${appsList.joinToString("→")}")
                append("）")
                if (repsList.isNotEmpty()) append("：${repsList.joinToString("；")}")
            }.take(MAX_ITEM_CHARS)
            data.pending += PendingItem(UUID.randomUUID().toString(), CAT_SESSION, MemoryPrivacy.redact(summary), end, "会话结束自动汇总")
            while (data.pending.size > MAX_PENDING_ITEMS) data.pending.removeAt(0)
        } else {
            syncActiveSessionLocked(data, end)
        }
        saveLocked(context, data)
        activeSessionId = ""
        activeSessionStartMs = 0L
        activeSessionApps.clear()
        activeSessionReplies.clear()
        activeSessionActions = 0
    }

    @Synchronized
    fun recordReply(context: Context, raw: String): Boolean {
        if (!SkydiveState.memoryEnabled(context) || !SkydiveState.memoryAutoLog(context)) return false
        if (MemoryPrivacy.isHardBlocked(raw)) return false
        val safe = MemoryPrivacy.redact(normalize(raw))
        val data = loadLocked(context)
        val now = System.currentTimeMillis()
        val requireApproval = SkydiveState.memoryRequireApproval(context)

        // Promote explicit AI confirmations ("已记住：...") straight into pinned preference memory
        val cueFact = extractPinnedFact(safe)
        if (cueFact != null && !MemoryPrivacy.isHardBlocked(cueFact)) {
            val safeFact = MemoryPrivacy.redact(normalize(cueFact))
            if (requireApproval) {
                data.pending += PendingItem(UUID.randomUUID().toString(), CAT_PREF, safeFact, now, "AI 记住待确认")
                while (data.pending.size > MAX_PENDING_ITEMS) data.pending.removeAt(0)
            } else {
                val existingIdx = data.items.indexOfFirst {
                    it.category != CAT_REPLY && normalize(it.text).equals(safeFact, ignoreCase = true)
                }
                if (existingIdx >= 0) {
                    data.items[existingIdx] = data.items[existingIdx].copy(pinned = true, ts = now)
                } else {
                    data.items += MemoryItem(UUID.randomUUID().toString(), CAT_PREF, safeFact, now, pinned = true)
                }
            }
            if (activeSessionStartMs > 0L) {
                activeSessionReplies += "已记住：$safeFact".take(120)
                if (!requireApproval) syncActiveSessionLocked(data, now)
            }
            saveLocked(context, data)
            return true
        }

        val last = data.pending.lastOrNull()?.text ?: data.items.lastOrNull { it.category == CAT_REPLY }?.text
        if (!shouldRecordReply(safe, last)) return false
        val clipped = safe.take(200)
        if (activeSessionStartMs > 0L) {
            activeSessionReplies += clipped.take(120)
            if (!requireApproval) syncActiveSessionLocked(data, now)
        }

        if (requireApproval) {
            data.pending += PendingItem(UUID.randomUUID().toString(), CAT_REPLY, clipped, now, "AI 回复待确认")
            while (data.pending.size > MAX_PENDING_ITEMS) data.pending.removeAt(0)
        } else {
            data.items += MemoryItem(UUID.randomUUID().toString(), CAT_REPLY, clipped, now, pinned = false)
            trimAutoRepliesLocked(data)
        }
        saveLocked(context, data)
        return true
    }

    @Synchronized
    fun recordAction(context: Context, summary: String): Boolean {
        if (!SkydiveState.memoryEnabled(context) || !SkydiveState.memoryActionsEnabled(context)) return false
        val safe = MemoryPrivacy.redact(normalize(summary))
        val data = loadLocked(context)
        val now = System.currentTimeMillis()
        appendCoalescedAction(data.actions, now, safe)
        if (activeSessionStartMs > 0L) {
            activeSessionActions++
            if (!SkydiveState.memoryRequireApproval(context)) syncActiveSessionLocked(data, now)
        }
        saveLocked(context, data)
        return true
    }

    fun recordAppSwitch(context: Context, fromPkg: String?, toPkg: String?) {
        if (toPkg.isNullOrBlank() || toPkg == fromPkg) return
        if (toPkg == context.packageName || toPkg in IGNORE_SWITCH_PKGS) return
        val fromName = if (fromPkg.isNullOrBlank() || fromPkg == context.packageName) "" else appLabel(context, fromPkg)
        val toName = appLabel(context, toPkg)
        if (activeSessionStartMs > 0L) activeSessionApps += toName
        val summary = if (fromName.isEmpty()) "打开APP[$toName]" else "切换APP:[$fromName]→[$toName]"
        recordAction(context, summary)
    }

    @Synchronized
    fun markInjected(context: Context, chars: Int, stats: String) {
        val data = loadLocked(context)
        data.lastInjectedAtMs = System.currentTimeMillis()
        data.lastInjectedChars = chars
        data.lastInjectedStats = stats
        saveLocked(context, data)
    }

    // --- App Scanning ---

    fun appLabel(context: Context, pkg: String?): String {
        if (pkg.isNullOrBlank()) return "未知"
        labelCache[pkg]?.let { return it }
        val pm = context.applicationContext.packageManager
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

    // --- Prompt Construction (Multi-Session + Categorized + Dated) ---

    @Synchronized
    fun buildOpeningWithStats(context: Context, includeAutoReplies: Boolean = true): Pair<String, String>? {
        if (!SkydiveState.memoryEnabled(context)) return null
        val data = loadLocked(context)
        val includeApps = SkydiveState.memoryAppsEnabled(context)
        val includeActions = SkydiveState.memoryActionsEnabled(context)

        // 1. Pinned & manual core memories FIRST, then at most 3 newest non-duplicate short auto-replies
        val approved = data.items
            .sortedWith(
                compareByDescending<MemoryItem> { it.pinned }
                    .thenByDescending { it.category != CAT_REPLY }
                    .thenByDescending { it.ts },
            )
        val approvedLines = mutableListOf<String>()
        val seenKeys = HashSet<String>()
        var usedA = 0
        var usedAutoReply = 0
        var autoReplyCount = 0
        for (it in approved) {
            val cleanText = normalize(it.text)
            val key = canonicalKey(cleanText)
            if (key.isEmpty() || key in TRIVIAL_REPLIES || key in seenKeys) continue
            val isAutoReply = !it.pinned && it.category == CAT_REPLY
            if (isAutoReply && (!includeAutoReplies || autoReplyCount >= MAX_PROMPT_AUTO_REPLIES || usedAutoReply >= BUDGET_AUTO_REPLY)) continue
            val clipped = if (isAutoReply) cleanText.take(60) else cleanText.take(160)
            val line = if (isAutoReply) {
                "- $clipped"
            } else {
                "- [${categoryLabel(it.category)}] $clipped"
            }
            if (isAutoReply && usedAutoReply + line.length + 1 > BUDGET_AUTO_REPLY) continue
            if (usedA + line.length + 1 > BUDGET_APPROVED && approvedLines.isNotEmpty()) break
            seenKeys += key
            approvedLines += line
            usedA += line.length + 1
            if (isAutoReply) {
                usedAutoReply += line.length + 1
                autoReplyCount++
            }
        }

        // 2. Concise recent sessions (max 3, skip reply lines already injected above!)
        val recentSessions = data.sessions.takeLast(MAX_PROMPT_SESSIONS)
        val sessionLines = mutableListOf<String>()
        val usedApps = LinkedHashSet<String>()
        var usedS = 0
        for (s in recentSessions.asReversed()) {
            s.apps.forEach { if (it.isNotBlank()) usedApps += it }
            val appsPart = if (s.apps.isNotEmpty()) s.apps.take(4).joinToString("→") else ""
            val uniqueReply = if (!includeAutoReplies) "" else s.replies.asReversed().firstOrNull { r ->
                val rk = canonicalKey(r)
                rk.length >= 3 && rk !in TRIVIAL_REPLIES && rk !in seenKeys
            }?.let { r ->
                seenKeys += canonicalKey(r)
                normalize(r).take(45)
            }.orEmpty()
            val detail = listOf(appsPart, uniqueReply).filter { it.isNotEmpty() }.joinToString("｜")
            if (detail.isEmpty()) continue
            val line = "- ${fmtDateTime(s.startTs)} $detail"
            if (usedS + line.length + 1 > BUDGET_SESSIONS && sessionLines.isNotEmpty()) break
            sessionLines.add(0, line)
            usedS += line.length + 1
        }

        // 3. Action trace stripped of coordinate noise, keeping max 5 unique meaningful lines
        val actionLines = mutableListOf<String>()
        val seenActs = HashSet<String>()
        if (includeActions) {
            var usedAct = 0
            for (a in data.actions.asReversed()) {
                if (actionLines.size >= 5) break
                APP_BRACKET_RE.findAll(a.text).forEach { usedApps += it.groupValues[1] }
                val stripped = normalize(a.text.replace(COORD_NOISE_RE, ""))
                if (stripped.isEmpty() || !seenActs.add(stripped)) continue
                val line = "- ${fmtShortTime(a.ts)} $stripped"
                if (usedAct + line.length + 1 > BUDGET_ACTIONS && actionLines.isNotEmpty()) break
                actionLines.add(0, line)
                usedAct += line.length + 1
            }
        }

        // 4. Recent/common apps only (never dump all 155 unused apps into every prompt!)
        val appsList = if (includeApps) usedApps.take(16) else emptyList()
        var appsLine = formatAppsLine(appsList, BUDGET_APPS)

        if (approvedLines.isEmpty() && sessionLines.isEmpty() && appsLine.isEmpty() && actionLines.isEmpty()) {
            return null
        }

        fun compose(): String = buildString {
            append(HEADER)
            if (approvedLines.isNotEmpty()) {
                append("\n\n【核心记忆(${approvedLines.size})】\n")
                append(approvedLines.joinToString("\n"))
            }
            if (sessionLines.isNotEmpty()) {
                append("\n\n【近期会话(${sessionLines.size})】\n")
                append(sessionLines.joinToString("\n"))
            }
            if (appsLine.isNotEmpty()) {
                append("\n\n【常用APP】")
                append(appsLine)
            }
            if (actionLines.isNotEmpty()) {
                append("\n\n【最近操作】\n")
                append(actionLines.joinToString("\n"))
            }
        }

        var prompt = compose()
        while (prompt.length > MAX_PROMPT_CHARS && actionLines.isNotEmpty()) {
            actionLines.removeAt(0)
            prompt = compose()
        }
        while (prompt.length > MAX_PROMPT_CHARS && sessionLines.isNotEmpty()) {
            sessionLines.removeAt(0)
            prompt = compose()
        }
        var appsCap = BUDGET_APPS
        while (prompt.length > MAX_PROMPT_CHARS && appsLine.isNotEmpty() && appsCap > 40) {
            appsCap -= 40
            appsLine = formatAppsLine(appsList, appsCap)
            prompt = compose()
        }
        prompt = prompt.take(MAX_PROMPT_CHARS)
        val stats = "精简${prompt.length}字 · 记忆${approvedLines.size}条 · 会话${sessionLines.size}场 · 操作${actionLines.size}条 · 常用APP${appsList.size}个"
        return prompt to stats
    }

    /** Export as redacted JSON (safe against accidentally exporting passwords/keys/phones). */
    @Synchronized
    fun exportRedactedJson(context: Context): String {
        val data = loadLocked(context)
        val root = JSONObject()
        root.put("exportedAt", fmtDateTime(System.currentTimeMillis()))
        root.put("format", "mobilerun-skydive-memory-v1")
        val itemsArr = JSONArray()
        for (it in data.items) {
            itemsArr.put(
                JSONObject()
                    .put("category", categoryLabel(it.category))
                    .put("pinned", it.pinned)
                    .put("time", fmtDateTime(it.ts))
                    .put("text", MemoryPrivacy.redact(it.text)),
            )
        }
        val sessArr = JSONArray()
        for (s in data.sessions) {
            sessArr.put(
                JSONObject()
                    .put("start", fmtDateTime(s.startTs))
                    .put("end", fmtDateTime(s.endTs))
                    .put("apps", JSONArray(s.apps))
                    .put("actionCount", s.actionCount)
                    .put("replies", JSONArray(s.replies.map(MemoryPrivacy::redact))),
            )
        }
        val actArr = JSONArray()
        for (a in data.actions) {
            actArr.put("${fmtDateTime(a.ts)} ${MemoryPrivacy.redact(a.text)}${if (a.count > 1) " x${a.count}" else ""}")
        }
        return root
            .put("approvedItems", itemsArr)
            .put("sessions", sessArr)
            .put("recentActions", actArr)
            .toString(2)
    }
}
