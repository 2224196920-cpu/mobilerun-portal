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
        object TurnComplete : ServerEvent()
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
    ): String = buildString {
        append("你正在通过语音和画面操控一台 Android 手机（${screenW}x${screenH}）。")
        if (quietMode) {
            append(
                "\n严格遵守静默干活模式（最高优先级）：" +
                    "\n1. 问了才答：用户没有直接提问或下达指令时，严禁主动开口；严禁评论屏幕画面变化、聊天消息、通知或灵动岛文字；严禁打招呼或问“还有什么需要吗/需要我继续吗”。" +
                    "\n2. 干活闭嘴：执行 open_app、tap、swipe、type_text、press_key 等工具期间，禁止播报步骤（禁止说“好的我这就去/正在点击/现在打开”），直接连续调工具做完；完成后只用 2 到 6 个字收尾（如“好了”“已打开微信”）。" +
                    "\n3. 极简回答：用户提问时直接给结论，默认 1 句以内（尽量不超过 20 字）；只有用户明确说“详细说”才展开。" +
                    "\n4. 只有遇到付款、转账、删除数据、输入密码或实在卡住无法继续时，才用极短一句开口确认或告知。",
            )
        } else {
            append("请用简短、自然、口语化的中文回复，不要长篇大论，不要重复播报操作步骤。")
        }
        append(
            "\n操作规则：坐标 x/y/x1/y1/x2/y2 必须使用 0 到 1000 的归一化坐标（左上 0,0，右下 1000,1000）。" +
                "打开常用 APP 优先直接调用 open_app(name)。" +
                "用户说“记住……”时回复“已记住：<精简内容>”，本机记忆库会自动置顶保存。" +
                "严禁读取、输入、复述或记录密码、验证码、银行卡号、身份证号等敏感信息。",
        )
        if (!memoryPrompt.isNullOrBlank()) {
            append("\n\n")
            append(memoryPrompt)
        }
    }

    fun buildToolsArray(): JSONArray {
        fun numProp(desc: String) = JSONObject().put("type", "NUMBER").put("description", desc)
        fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
        fun decl(name: String, desc: String, props: JSONObject, required: List<String>) = JSONObject()
            .put("name", name)
            .put("description", desc)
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
                "tap",
                "点击或长按屏幕上的位置（使用 0-1000 归一化坐标）",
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
                "滑动或滚动屏幕（0-1000 归一化坐标）。向上看更多内容时 y1 大 y2 小。",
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

    fun buildSetupJson(
        model: String,
        voiceName: String,
        thinking: String,
        memoryPrompt: String?,
        screenW: Int,
        screenH: Int,
        includeTools: Boolean = true,
        quietMode: Boolean = true,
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
        // Fix v1.0.14: thinkingConfig belongs INSIDE generationConfig (not top-level setup).
        if (thinking == "LOW" && (model.contains("gemini-4-live") || model.contains("gemini-3.8-live"))) {
            genCfg.put("thinkingConfig", JSONObject().put("thinkingLevel", "LOW"))
        }

        val setup = JSONObject()
            .put("model", model)
            .put("generationConfig", genCfg)
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put("text", buildSystemPrompt(screenW, screenH, memoryPrompt, quietMode)),
                    ),
                ),
            )

        if (includeTools) {
            setup.put("tools", buildToolsArray())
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
            // Fix v1.0.14: flush only on turnComplete (generationComplete can fire early before turn ends).
            if (sc.optBoolean("turnComplete", false)) {
                out += ServerEvent.TurnComplete
            }
        }

        return if (out.isEmpty()) listOf(ServerEvent.Ignore) else out
    }

    fun formatDurationSummary(normX: Double, normY: Double): String =
        "(${normX.roundToInt() / 10}%,${normY.roundToInt() / 10}%)"
}
