package com.mobilerun.portal.skydive

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilerun.portal.R
import com.mobilerun.portal.databinding.ViewSkydiveCardBinding
import kotlin.math.roundToInt

/** The Skydive card on Portal's main screen: sign in, talk, stop, Memory Center, full options. */
class SkydiveCard(private val activity: Activity) {
    private val binding = ViewSkydiveCardBinding.inflate(activity.layoutInflater)
    private val main = Handler(Looper.getMainLooper())
    private val app = activity.applicationContext
    private val listener: (SkydiveState.Phase) -> Unit = { render() }

    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    init {
        binding.skydiveAction.setOnClickListener { act() }
        binding.skydiveOptions.setOnClickListener { options() }
        binding.skydiveMemoryBtn.setOnClickListener {
            activity.startActivity(Intent(activity, SkydiveMemoryActivity::class.java))
        }
        SkydiveState.observe(listener)
    }

    fun attachTo(container: ViewGroup) {
        val root = binding.root
        if (root.parent === container) return
        (root.parent as? ViewGroup)?.removeView(root)
        container.removeAllViews()
        container.addView(root)
    }

    fun release() {
        SkydiveState.forget(listener)
    }

    fun render() {
        val phase = SkydiveState.phase
        val signingIn = SkydiveState.signingIn
        val signedIn = ChatGptAccount.signedIn(app)
        val email = if (signedIn) ChatGptAccount.email(app) else null
        binding.skydiveOptions.visibility = if (signedIn && !signingIn) View.VISIBLE else View.GONE
        binding.skydiveMemoryBtn.visibility = if (supported && !signingIn) View.VISIBLE else View.GONE
        if (supported && !signingIn) {
            val snap = runCatching { SkydiveMemory.snapshot(app) }.getOrNull()
            val pending = snap?.pending?.size ?: 0
            val items = snap?.items?.size ?: 0
            val sess = snap?.sessions?.size ?: 0
            binding.skydiveMemoryBtn.text = if (pending > 0) {
                "记忆中心（待审 $pending · 已存 $items · 会话 $sess）"
            } else {
                "记忆中心（已存 $items · 会话 $sess）"
            }
        }
        binding.skydiveStatus.text = when {
            signingIn -> activity.getString(R.string.skydive_signing_in)
            phase is SkydiveState.Phase.Connecting -> activity.getString(R.string.skydive_connecting)
            phase is SkydiveState.Phase.Live -> activity.getString(R.string.skydive_live)
            !signedIn -> activity.getString(R.string.skydive_card_body)
            email != null -> activity.getString(R.string.skydive_signed_in_as, email)
            else -> activity.getString(R.string.skydive_signed_in)
        }
        val ended = phase as? SkydiveState.Phase.Ended
        binding.skydiveMessage.visibility = if (ended != null && !signingIn) View.VISIBLE else View.GONE
        binding.skydiveMessage.text = when {
            ended == null -> ""
            ended.accessDenied -> activity.getString(R.string.skydive_no_access)
            else -> ended.message
        }
        binding.skydiveAction.text = activity.getString(when {
            signingIn -> R.string.skydive_cancel
            SkydiveState.running -> R.string.skydive_stop
            !signedIn -> R.string.skydive_sign_in
            else -> R.string.skydive_talk
        })
        binding.skydiveNote.visibility = if (SkydiveState.running) View.GONE else View.VISIBLE
    }

    private fun act() {
        when {
            SkydiveState.signingIn -> ChatGptAccount.cancel()
            SkydiveState.running -> if (supported) SkydiveService.stop(activity)
            !ChatGptAccount.signedIn(app) -> signIn()
            else -> activity.startActivity(Intent(activity, SkydiveStartActivity::class.java))
        }
    }

    private fun signIn() {
        val pending = ChatGptAccount.begin()
        SkydiveState.set(SkydiveState.Phase.Idle)
        SkydiveState.setSigningIn(true)
        Thread({
            val outcome = runCatching {
                ChatGptAccount.complete(app, pending) {
                    main.post {
                        try {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, pending.authorizeUrl).addCategory(Intent.CATEGORY_BROWSABLE))
                        } catch (e: ActivityNotFoundException) {
                            ChatGptAccount.cancel()
                        }
                    }
                }
            }
            main.post {
                SkydiveState.setSigningIn(false)
                val error = outcome.exceptionOrNull()
                val text = when {
                    error == null -> app.getString(R.string.skydive_signed_in_toast)
                    error is ChatGptAccount.SignInError -> error.message
                    else -> null
                }
                text?.let { Toast.makeText(app, it, Toast.LENGTH_SHORT).show() }
            }
        }, "ChatGptSignIn").start()
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).roundToInt()

    private fun options() {
        val scroll = ScrollView(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        scroll.addView(root)

        fun section(title: String) {
            root.addView(TextView(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF1F2937.toInt())
                setPadding(0, dp(14), 0, dp(4))
            })
        }

        fun hint(text: String) {
            root.addView(TextView(activity).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(0xFF6B7280.toInt())
                setPadding(0, dp(2), 0, dp(4))
            })
        }

        fun toggle(label: String, initial: Boolean, onChange: (Boolean) -> Unit): SwitchCompat =
            SwitchCompat(activity).apply {
                text = label
                isChecked = initial
                setOnCheckedChangeListener { _, checked -> onChange(checked) }
                root.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

        fun pickerRow(label: String, currentValue: String, onClick: (TextView) -> Unit) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(0xFFF3F4F6.toInt())
                }
            }
            val valView = TextView(activity).apply {
                text = currentValue
                setTextColor(0xFF2E5BFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
            }
            row.addView(TextView(activity).apply {
                text = label
                setTextColor(0xFF111827.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            })
            row.addView(valView)
            row.setOnClickListener { onClick(valView) }
            root.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        }

        fun <T> showChoice(title: String, items: List<T>, labels: List<String>, current: T, onPick: (T, String) -> Unit) {
            val idx = items.indexOf(current).coerceAtLeast(0)
            MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setSingleChoiceItems(labels.toTypedArray(), idx) { dlg, which ->
                    onPick(items[which], labels[which])
                    dlg.dismiss()
                }
                .setNegativeButton(R.string.skydive_close, null)
                .show()
        }

        // 1. Thinking & Mic
        section("思考与通话")
        val efforts = SkydiveState.EFFORTS
        val effortLabels = listOf("快速（最省延迟）", "均衡", "深度")
        pickerRow("思考深度", effortLabels.getOrElse(efforts.indexOf(SkydiveState.effort(app))) { "快速" }) { tv ->
            showChoice("思考深度", efforts, effortLabels, SkydiveState.effort(app)) { v, l ->
                SkydiveState.setEffort(app, v); tv.text = l
            }
        }
        toggle("ChatGPT 说话时持续聆听（可随时打断）", SkydiveState.keepListening(app)) {
            SkydiveState.setKeepListening(app, it)
        }

        // 2. Voice & Local TTS (#1 & #10)
        section("声音与朗读")
        toggle("朗读屏幕文字回复（本地 TTS）", SkydiveState.ttsEnabled(app)) {
            SkydiveState.setTtsEnabled(app, it)
        }
        // Auto-clear known foreign BCP-47 saved voices without touching valid Chinese names (zh/cmn/zho/custom).
        val savedVoice = SkydiveState.ttsVoiceName(app)
        val foreignVoiceRe = Regex("^(ko|ja|en|de|fr|es|ar|fil|ru|vi|th|id|pt|it|hi|tr|pl|nl|sv|uk|cs|hu|ro|he|fa)-", RegexOption.IGNORE_CASE)
        if (savedVoice.isNotEmpty() && foreignVoiceRe.containsMatchIn(savedVoice)) {
            SkydiveState.setTtsVoiceName(app, "")
        }
        val curVoiceLabel = SkydiveState.ttsVoiceName(app).ifEmpty { "自动（推荐中文）" }
        pickerRow("本地中文朗读音色", curVoiceLabel.substringAfterLast('-').take(20)) { tv ->
            Toast.makeText(app, "正在读取手机中文音色…", Toast.LENGTH_SHORT).show()
            SkydiveVoice.listSystemVoicesAsync(app) { voices ->
                main.post {
                    if (voices.size <= 1) {
                        Toast.makeText(app, "当前 TTS 引擎仅提供默认中文音色；可在手机设置→文字转语音下载更多中文语音包", Toast.LENGTH_LONG).show()
                    }
                    val ids = voices.map { it.id }
                    val labels = voices.map { it.label }
                    showChoice("选择本地中文音色", ids, labels, SkydiveState.ttsVoiceName(app)) { v, l ->
                        SkydiveState.setTtsVoiceName(app, v)
                        tv.text = l.take(20)
                    }
                }
            }
        }
        val rates = SkydiveState.TTS_RATES
        val rateLabels = rates.map { "${it}x" }
        pickerRow("朗读语速", "${SkydiveState.ttsRate(app)}x") { tv ->
            showChoice("朗读语速", rates, rateLabels, SkydiveState.ttsRate(app)) { v, l ->
                SkydiveState.setTtsRate(app, v); tv.text = l
            }
        }
        val pitches = SkydiveState.TTS_PITCHES
        val pitchLabels = pitches.map { "${it}x" }
        pickerRow("朗读音调", "${SkydiveState.ttsPitch(app)}x") { tv ->
            showChoice("朗读音调", pitches, pitchLabels, SkydiveState.ttsPitch(app)) { v, l ->
                SkydiveState.setTtsPitch(app, v); tv.text = l
            }
        }
        root.addView(Button(activity).apply {
            text = "试听当前本地音色"
            isAllCaps = false
            setOnClickListener {
                SkydiveVoice.previewVoiceAsync(app, "你好，我是当前选择的本地朗读声音。")
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        hint("说明：你账号当前云端通话音色是 Maple（好听自然）。上面开关只控制本机朗读屏幕文字的声音；若觉得和 Maple 重复，直接关掉上方开关即可纯享 Maple。")

        // 3. Dynamic Island & anti-clutter (#2 & #8)
        section("灵动岛（前镜头真灵动岛）")
        val posVals = SkydiveState.ISLAND_POSITIONS
        val posLabels = listOf("镜头两侧（真灵动岛，推荐）", "前镜头下方")
        pickerRow("灵动岛位置", posLabels.getOrElse(posVals.indexOf(SkydiveState.islandPosition(app))) { "镜头两侧" }) { tv ->
            showChoice("灵动岛位置", posVals, posLabels, SkydiveState.islandPosition(app)) { v, l ->
                SkydiveState.setIslandPosition(app, v); tv.text = l
            }
        }
        val longVals = SkydiveState.ISLAND_LONG_MODES
        val longLabels = listOf("自动翻页看全文（推荐）", "逐字滚动看全文", "仅显示开头")
        pickerRow("长回复显示方式", longLabels.getOrElse(longVals.indexOf(SkydiveState.islandLongMode(app))) { "自动翻页" }) { tv ->
            showChoice("长回复显示方式", longVals, longLabels, SkydiveState.islandLongMode(app)) { v, l ->
                SkydiveState.setIslandLongMode(app, v); tv.text = l
            }
        }
        toggle("无新消息时显示“聆听中”绿点", SkydiveState.showStandingStatus(app)) {
            SkydiveState.setShowStandingStatus(app, it)
        }
        val bDurs = SkydiveState.BANNER_DURATIONS_MS
        val bDurLabels = listOf("常驻直到下一条（推荐）", "隐藏", "2.5 秒", "5 秒", "10 秒", "30 秒")
        fun durLabel(ms: Long) = when {
            ms < 0L -> "常驻直到下一条"
            ms == 0L -> "隐藏"
            else -> "${ms / 1000.0} 秒"
        }
        pickerRow("灵动岛文字停留时间", durLabel(SkydiveState.bannerDurationMs(app))) { tv ->
            showChoice("灵动岛文字停留时间", bDurs, bDurLabels, SkydiveState.bannerDurationMs(app)) { v, l ->
                SkydiveState.setBannerDurationMs(app, v); tv.text = l
            }
        }
        val bLines = SkydiveState.BANNER_MAX_LINES
        val bLineLabels = bLines.map { "$it 行" }
        pickerRow("灵动岛行数", "${SkydiveState.bannerMaxLines(app)} 行") { tv ->
            showChoice("灵动岛行数", bLines, bLineLabels, SkydiveState.bannerMaxLines(app)) { v, l ->
                SkydiveState.setBannerMaxLines(app, v); tv.text = l
            }
        }
        val offsets = SkydiveState.ISLAND_OFFSETS_DP
        val offsetLabels = offsets.map { "${it} dp" }
        pickerRow("前镜头下方间距", "${SkydiveState.islandOffsetDp(app)} dp") { tv ->
            showChoice("前镜头下方间距", offsets, offsetLabels, SkydiveState.islandOffsetDp(app)) { v, l ->
                SkydiveState.setIslandOffsetDp(app, v); tv.text = l
            }
        }
        val nModes = SkydiveState.NOTE_MODES
        val nModeLabels = listOf("合并进灵动岛（推荐）", "关闭文字标注", "单独1条自动消失", "保留（最多3条）")
        pickerRow("屏幕文字标注模式", nModeLabels.getOrElse(nModes.indexOf(SkydiveState.noteMode(app))) { "灵动岛" }) { tv ->
            showChoice("屏幕文字标注模式", nModes, nModeLabels, SkydiveState.noteMode(app)) { v, l ->
                SkydiveState.setNoteMode(app, v); tv.text = l
            }
        }
        val nDurs = SkydiveState.NOTE_DURATIONS_MS
        val nDurLabels = nDurs.map { "${it / 1000.0} 秒" }
        pickerRow("气泡标注消失时间", "${SkydiveState.noteDurationMs(app) / 1000.0} 秒") { tv ->
            showChoice("气泡标注消失时间", nDurs, nDurLabels, SkydiveState.noteDurationMs(app)) { v, l ->
                SkydiveState.setNoteDurationMs(app, v); tv.text = l
            }
        }
        toggle("显示画线/圈选标注", SkydiveState.showStrokes(app)) {
            SkydiveState.setShowStrokes(app, it)
        }

        // 4. Pointer customization
        section("鼠标指针")
        val pScales = SkydiveState.POINTER_SCALES
        val pScaleLabels = listOf("完全隐藏", "极小（35%）", "小（52%，推荐）", "标准（100%）")
        pickerRow("指针大小", pScaleLabels.getOrElse(pScales.indexOf(SkydiveState.pointerScale(app))) { "小" }) { tv ->
            showChoice("指针大小", pScales, pScaleLabels, SkydiveState.pointerScale(app)) { v, l ->
                SkydiveState.setPointerScale(app, v); tv.text = l
            }
        }
        val pAlphas = SkydiveState.POINTER_ALPHAS
        val pAlphaLabels = listOf("20%", "35%（推荐）", "60%", "100%")
        pickerRow("指针透明度", pAlphaLabels.getOrElse(pAlphas.indexOf(SkydiveState.pointerAlpha(app))) { "35%" }) { tv ->
            showChoice("指针透明度", pAlphas, pAlphaLabels, SkydiveState.pointerAlpha(app)) { v, l ->
                SkydiveState.setPointerAlpha(app, v); tv.text = l
            }
        }
        toggle("点击时显示蓝圈波纹", SkydiveState.pointerRipple(app)) {
            SkydiveState.setPointerRipple(app, it)
        }

        // 5. Memory & Security (#3, #5, #6, #9)
        section("本地加密记忆与安全")
        root.addView(Button(activity).apply {
            text = "打开记忆中心（查看 / 编辑 / 导出 / 审批）"
            isAllCaps = false
            setOnClickListener {
                activity.startActivity(Intent(activity, SkydiveMemoryActivity::class.java))
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        toggle("启动通话时注入本地记忆", SkydiveState.memoryEnabled(app)) {
            SkydiveState.setMemoryEnabled(app, it)
        }
        toggle("AI 自动保存新记忆（无需逐条点同意）", !SkydiveState.memoryRequireApproval(app)) {
            SkydiveState.setMemoryRequireApproval(app, !it)
        }
        hint("默认自动保存历次会话、偏好与回复；缺什么可在通话里直接说“记住……”，AI 确认“已记住：……”后会自动置顶。敏感信息仍会自动拦截。")
        toggle("自动记录 AI 回复与会话摘要", SkydiveState.memoryAutoLog(app)) {
            SkydiveState.setMemoryAutoLog(app, it)
        }
        toggle("自动附带手机已装 APP 清单", SkydiveState.memoryAppsEnabled(app)) {
            SkydiveState.setMemoryAppsEnabled(app, it)
        }
        toggle("自动记录操作轨迹与 APP 切换（不含明文）", SkydiveState.memoryActionsEnabled(app)) {
            SkydiveState.setMemoryActionsEnabled(app, it)
        }
        toggle("查看记忆需系统锁屏验证", SkydiveState.memoryLockView(app)) {
            SkydiveState.setMemoryLockView(app, it)
        }
        toggle("导出记忆需系统锁屏验证", SkydiveState.memoryLockExport(app)) {
            SkydiveState.setMemoryLockExport(app, it)
        }
        hint("全部记忆使用 Android Keystore AES-256-GCM 硬件加密存储，已排除云备份与手机搬家，且强制拦截密码/密钥/银行卡/证件号/验证码。本地 HTTP/WS 服务已锁死 127.0.0.1。")

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.skydive_options)
            .setView(scroll)
            .setNeutralButton(R.string.skydive_sign_out) { _, _ ->
                if (SkydiveState.running && supported) SkydiveService.stop(activity)
                ChatGptAccount.signOut(app)
                SkydiveState.set(SkydiveState.Phase.Idle)
                render()
            }
            .setNegativeButton(R.string.skydive_close) { _, _ -> render() }
            .show()
    }
}
