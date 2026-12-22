package com.mobilerun.portal.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.roundToInt

/**
 * Pure protocol builder & parser for Gemini Live API (BidiGenerateContent WebSocket).
 * Zero Android framework dependencies (except org.json) so it can be unit-tested on JVM.
 */
internal object GeminiProtocol {
    const val WS_BASE =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    data class ToolCallItem(val id: String, val name: String, val args: JSONObject)

    sealed class ServerEvent {
        object SetupComplete : ServerEvent()
        data class AudioChunk(val base64Pcm24k: String) : ServerEvent()
        data class Transcript(val text: String) : ServerEvent()
        data class UserHeard(val text: String) : ServerEvent()
        data class TurnComplete(val interactionStatus: String = "") : ServerEvent()
        object Interrupted : ServerEvent()
        data class ToolCalls(val calls: List<ToolCallItem>) : ServerEvent()
        data class Error(val message: String) : ServerEvent()
        object Ignore : ServerEvent()
    }

    fun sanitizeKey(raw: String): String =
        raw.replace(Regex("\\s+"), "").trim()

    fun wsUrl(apiKey: String): String =
        "$WS_BASE?key=${URLEncoder.encode(sanitizeKey(apiKey), "UTF-8")}"

    /** Converts normalized 0..1000 screen coordinates to real pixel coordinate in [0, size - 1]. */
    fun scaleNormToPx(norm: Double, size: Int): Float {
        if (size <= 1) return 0f
        val clamped = norm.coerceIn(0.0, 1000.0)
        return ((clamped / 1000.0) * (size - 1)).toFloat()
    }

    fun buildSystemPrompt(
        screenW: Int,
        screenH: Int,
        memoryPrompt: String?,
        quietMode: Boolean = true,
        appSkillsEnabled: Boolean = true,
        foregroundPkg: String? = null,
    ): String = buildString {
        append("你正在通过语音和画面操控一台 Android 手机（${screenW}x${screenH}）。")
        if (quietMode) {
            append(
                "\n严格遵守静默干活模式（最高优先级）：" +
                    "\n1. 问了才答：用户没有直接提问或下达指令时，严禁主动开口；严禁评论屏幕画面变化、聊天消息、通知或灵动岛文字；严禁打招呼或问“还有什么需要吗/需要我继续吗”。" +
                    "\n2. 干活闭嘴：执行 open_app、tap、swipe、type_text、press_key 等工具期间，禁止播报步骤（禁止说“好的我这就去/正在点击/现在打开”），直接连续调工具做完；完成后只用 2 到 6 个字收尾（如“好了”“已打开微信”）。" +
                    "\n3. 极简回答：用户提问时直接给结论，默认 1 句以内（尽量不超过 20 字）；只有用户明确说“详细说”才展开。" +
                    "\n4. 只有遇到付款、转账、删除数据、输入密码或实在卡住无法继续时，才用极短一句开口确认或告知。" +
                    "\n5. 用户只是下指令（没有提问）时，做完不要说话，也不要道歉或表态（如“好的我会安静”）。",
            )
        } else {
            append("请用简短、自然、口语化的中文回复，不要长篇大论，不要重复播报操作步骤。")
        }
        append(
            "\n操作规则（点准优先）：要点按钮、输入框、联系人、消息等界面元素时，优先用 tap_element(id) 按元素编号点击；" +
                "元素编号来自 list_elements，或每次操作后工具结果里附带的“当前屏幕元素”列表。长按（如删除消息、弹出菜单）用 tap_element(id, long_press=true)。" +
                "输入文字直接 type_text，系统会自动聚焦输入框。只有列表里找不到目标时才用 tap 坐标。" +
                "坐标 x/y/x1/y1/x2/y2 必须使用 0 到 1000 的归一化坐标（左上 0,0，右下 1000,1000）。" +
                "打开常用 APP 优先直接调用 open_app(name)。" +
                "用户说“记住……”时回复“已记住：<精简内容>”，本机记忆库会自动置顶保存。" +
                "严禁读取、输入、复述或记录密码、验证码、银行卡号、身份证号等敏感信息。",
        )
        if (appSkillsEnabled) {
            append("\n\n")
            append(AndroidAppSkills.CORE_SKILLS)
            val fgHint = AndroidAppSkills.hintForPackage(foregroundPkg)
            if (fgHint.isNotEmpty()) {
                append("\n当前前台重点：")
                append(fgHint)
            }
        }
        if (!memoryPrompt.isNullOrBlank()) {
            append("\n\n")
            append(memoryPrompt)
        }
    }

    fun buildToolsArray(nonBlocking: Boolean = false): JSONArray {
        fun numProp(desc: String) = JSONObject().put("type", "NUMBER").put("description", desc)
        fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
        fun decl(name: String, desc: String, props: JSONObject, required: List<String>) = JSONObject()
            .put("name", name)
            .put("description", desc)
            .apply { if (nonBlocking) put("behavior", "NON_BLOCKING") }
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", props)
                    .put("required", JSONArray(required)),
            )

        val fns = JSONArray()
        fns.put(
            decl(
                "list_elements",
                "列出当前屏幕可点的按钮、输入框、文字及其编号（点之前先看这个，比猜坐标准）",
                JSONObject(),
                emptyList(),
            ),
        )
        fns.put(
            decl(
                "tap_element",
                "按 list_elements 返回的编号点击某个界面元素；long_press=true 为长按（删除消息、弹菜单）",
                JSONObject()
                    .put("id", numProp("元素编号"))
                    .put("long_press", JSONObject().put("type", "BOOLEAN").put("description", "是否长按，默认 false")),
                listOf("id"),
            ),
        )
        fns.put(
            decl(
                "tap",
                "仅在 list_elements 找不到目标元素时使用的备用坐标点击（0-1000 归一化坐标）",
                JSONObject()
                    .put("x", numProp("横坐标 0-1000"))
                    .put("y", numProp("纵坐标 0-1000"))
                    .put("hold_ms", numProp("可选按住时长毫秒，默认60，长按传500")),
                listOf("x", "y"),
            ),
        )
        fns.put(
            decl(
                "swipe",
                "滑动或滚动屏幕（0-1000 归一化坐标）。往下翻看下面内容：手指向上滑(y1=780,y2=260)；回到页面最顶部（如看朋友圈“X条新消息”）：手指向下滑(y1=280,y2=800)。",
                JSONObject()
                    .put("x1", numProp("起点横坐标 0-1000"))
                    .put("y1", numProp("起点纵坐标 0-1000"))
                    .put("x2", numProp("终点横坐标 0-1000"))
                    .put("y2", numProp("终点纵坐标 0-1000")),
                listOf("x1", "y1", "x2", "y2"),
            ),
        )
        fns.put(
            decl(
                "type_text",
                "向当前已聚焦的输入框输入文字（禁止输入密码或验证码）",
                JSONObject().put("text", strProp("要输入的文字")),
                listOf("text"),
            ),
        )
        fns.put(
            decl(
                "press_key",
                "按下系统按键或键盘键",
                JSONObject().put("key", strProp("可选: back, home, recents, enter, backspace")),
                listOf("key"),
            ),
        )
        fns.put(
            decl(
                "open_app",
                "直接按名称打开手机已安装的 APP（如 微信、设置、淘宝）",
                JSONObject().put("name", strProp("APP 名称")),
                listOf("name"),
            ),
        )
        fns.put(
            decl(
                "show_note",
                "在灵动岛上简短显示一条提示文字（仅必要结果）",
                JSONObject().put("text", strProp("简短提示")),
                listOf("text"),
            ),
        )
        return JSONArray().put(JSONObject().put("functionDeclarations", fns))
    }

    fun supportsThinkingLevel(model: String): Boolean =
        model.contains("gemini-4-live") || model.contains("gemini-3.8-live") || model.contains("gemini-live-1")

    fun buildSetupJson(
        model: String,
        voiceName: String,
        thinking: String,
        memoryPrompt: String?,
        screenW: Int,
        screenH: Int,
        includeTools: Boolean = true,
        quietMode: Boolean = true,
        appSkillsEnabled: Boolean = true,
        foregroundPkg: String? = null,
    ): String {
        val genCfg = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voiceName),
                    ),
                ),
            )
        val useThinking = thinking in setOf("LOW", "MEDIUM", "HIGH") && supportsThinkingLevel(model)
        if (useThinking) {
            genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", thinking))
        }

        val setup = JSONObject()
            .put("model", model)
            .put("generationConfig", genCfg)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            buildSystemPrompt(screenW, screenH, memoryPrompt, quietMode, appSkillsEnabled, foregroundPkg),
                        ),
                    ),
                ),
            )

        if (includeTools) {
            // Gemini Live API requires NON_BLOCKING function declarations whenever LOW/MEDIUM/HIGH thinking is active.
            setup.put("tools", buildToolsArray(nonBlocking = useThinking))
        }
        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioChunkJson(base64Pcm16k: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", base64Pcm16k),
            ),
        ).toString()

    fun buildImageFrameJson(base64Jpeg: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", base64Jpeg),
            ),
        ).toString()

    fun buildGreetingJson(): String =
        JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", "只回两个字：我在。"))),
                    ),
                )
                .put("turnComplete", true),
        ).toString()

    fun buildToolResponseJson(results: List<Triple<String, String, String>>): String {
        val arr = JSONArray()
        for ((id, name, message) in results) {
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("response", JSONObject().put("result", message)),
            )
        }
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", arr)).toString()
    }

    fun parseServerMessage(raw: String): List<ServerEvent> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return listOf(ServerEvent.Ignore)
        val out = mutableListOf<ServerEvent>()

        root.optJSONObject("error")?.let { err ->
            val msg = err.optString("message").ifEmpty { err.toString().take(200) }
            out += ServerEvent.Error(msg)
            return out
        }

        if (root.has("setupComplete")) {
            out += ServerEvent.SetupComplete
        }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { arr ->
            val calls = mutableListOf<ToolCallItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                calls += ToolCallItem(
                    id = o.optString("id", "call_$i"),
                    name = o.optString("name"),
                    args = o.optJSONObject("args") ?: JSONObject(),
                )
            }
            if (calls.isNotEmpty()) out += ServerEvent.ToolCalls(calls)
        }

        root.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                out += ServerEvent.Interrupted
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                out += ServerEvent.UserHeard(it)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                out += ServerEvent.Transcript(it)
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    val inline = p.optJSONObject("inlineData")
                    if (inline != null) {
                        val mime = inline.optString("mimeType")
                        val data = inline.optString("data")
                        if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                            out += ServerEvent.AudioChunk(data)
                        }
                    }
                    // Fallback transcript if model emits direct text part (avoid thinking parts)
                    if (!p.optBoolean("thought", false)) {
                        p.optString("text").takeIf { it.isNotEmpty() }?.let {
                            out += ServerEvent.Transcript(it)
                        }
                    }
                }
            }
            // Fix v1.0.14+: flush only on turnComplete and carry interactionStatus for LOW/MEDIUM/HIGH thinking.
            if (sc.optBoolean("turnComplete", false)) {
                out += ServerEvent.TurnComplete(sc.optString("interactionStatus", ""))
            }
        }

        return if (out.isEmpty()) listOf(ServerEvent.Ignore) else out
    }

    // --- v1.0.15: speak-only-when-asked classifiers (pure JVM, unit-testable) ---

    private val QUESTION_RE = Regex(
        "[？?]|吗|呢|什么|啥|几|多少|多久|多大|多远|怎么|怎样|如何|哪|谁|为什么|为啥|" +
            "是不是|有没有|能不能|可不可以|会不会|对不对|好不好|行不行|告诉我|说一下|说说|讲讲|讲一下|念一下|念给|读一下|读给|" +
            "看看|看一下|查一下|查查|帮我查|解释|翻译|介绍|建议|意思|总结",
    )
    private val NEED_VOICE_RE = Regex(
        "[？?]|没有(?!问题)|找不到|没找到|无法|失败|不能|不支持|没成功|未成功|请确认|确认一下|确定要|需要你|请你|" +
            "密码|验证码|付款|支付|转账|权限|锁屏",
    )
    private val PROGRESS_RE = Regex("正在|再次|再试|重试|尝试|稍等|马上|这就|我来")

    /** True when the user's utterance expects a spoken answer (question / ask-to-tell). */
    fun isQuestion(user: String): Boolean = QUESTION_RE.containsMatchIn(user.trim())

    /** True when the AI reply must be heard even for a plain command: it asks back, needs confirmation, or reports a final failure. */
    fun replyNeedsVoice(out: String, hadTools: Boolean): Boolean {
        val t = out.trim()
        if (t.isEmpty()) return false
        if (!NEED_VOICE_RE.containsMatchIn(t)) return false
        if (hadTools && PROGRESS_RE.containsMatchIn(t) && !t.contains('？') && !t.contains('?')) return false
        return true
    }

    data class UiElement(val id: Int, val type: String, val label: String, val nx: Int, val ny: Int, val flags: String)

    fun typeLabel(className: String?): String {
        val c = className.orEmpty().substringAfterLast('.')
        return when {
            c.contains("EditText") -> "输入框"
            c.contains("Switch") || c.contains("CheckBox") || c.contains("Toggle") -> "开关"
            c.contains("ImageButton") || c.contains("ImageView") -> "图标"
            c.contains("Button") -> "按钮"
            c.contains("TextView") -> "文字"
            c.contains("RecyclerView") || c.contains("ListView") || c.contains("ScrollView") -> "列表"
            c.isEmpty() -> "元素"
            else -> "区块"
        }
    }

    fun formatElements(list: List<UiElement>, maxChars: Int = 2600): String {
        if (list.isEmpty()) return "（当前屏幕未读到可用元素，可改用坐标 tap）"
        val sb = StringBuilder()
        for (e in list) {
            val line = "#${e.id} ${e.type}「${e.label}」(${e.nx},${e.ny})${if (e.flags.isNotEmpty()) " " + e.flags else ""}\n"
            if (sb.length + line.length > maxChars) {
                sb.append("…（其余省略）")
                break
            }
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }

    fun formatDurationSummary(normX: Double, normY: Double): String =
        "(${normX.roundToInt() / 10}%,${normY.roundToInt() / 10}%)"
}
