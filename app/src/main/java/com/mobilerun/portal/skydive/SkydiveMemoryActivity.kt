package com.mobilerun.portal.skydive

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilerun.portal.R
import kotlin.math.roundToInt

/**
 * Encrypted local Memory Center (exported=false):
 * - Live view of encrypted vault status, last injection time/stats (#7), and full prompt preview (#3)
 * - Pending approval queue before saving new auto-captured memories (#6)
 * - Category tabs, add/edit/delete/pin, sensitive-info guard (#6)
 * - Lock-screen credential gate + redacted JSON or passphrase-encrypted .enc export (#5/#6)
 */
class SkydiveMemoryActivity : AppCompatActivity() {
    companion object {
        private const val REQ_AUTH_VIEW = 9101
        private const val REQ_AUTH_EXPORT = 9102
        private const val REQ_SAVE_PLAIN = 9103
        private const val REQ_SAVE_ENC = 9104
        private const val FILTER_ALL = "all"
        private const val FILTER_PENDING = "pending"
        private const val FILTER_SESSIONS = "sessions"
        private const val FILTER_ACTIONS = "actions"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (unlocked) render()
            handler.postDelayed(this, 3000L)
        }
    }

    private var unlocked = false
    private var activeFilter = FILTER_ALL
    private var searchQuery = ""
    private var pendingExportPassphrase: CharArray? = null

    private lateinit var summaryText: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var tabContainer: LinearLayout
    private lateinit var searchInput: EditText

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun cardBg(fill: Int, stroke: Int = 0x22000000): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "本地加密记忆中心"
        buildUi()
        if (SkydiveState.memoryLockView(this)) {
            requestDeviceAuth(REQ_AUTH_VIEW, "验证身份以查看本地记忆")
        } else {
            unlocked = true
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        if (unlocked) {
            render()
            handler.removeCallbacks(refreshRunnable)
            handler.postDelayed(refreshRunnable, 3000L)
        }
    }

    override fun onPause() {
        handler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun requestDeviceAuth(reqCode: Int, reason: String) {
        val km = getSystemService(KeyguardManager::class.java)
        val intent = km?.createConfirmDeviceCredentialIntent("身份验证", reason)
        if (intent == null) {
            if (reqCode == REQ_AUTH_VIEW) {
                unlocked = true
                render()
            } else if (reqCode == REQ_AUTH_EXPORT) {
                showExportChoiceDialog()
            }
            return
        }
        startActivityForResult(intent, reqCode)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_AUTH_VIEW -> {
                if (resultCode == Activity.RESULT_OK) {
                    unlocked = true
                    render()
                    handler.postDelayed(refreshRunnable, 3000L)
                } else {
                    Toast.makeText(this, "未通过身份验证", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            REQ_AUTH_EXPORT -> {
                if (resultCode == Activity.RESULT_OK) {
                    showExportChoiceDialog()
                } else {
                    Toast.makeText(this, "已取消导出", Toast.LENGTH_SHORT).show()
                }
            }
            REQ_SAVE_PLAIN -> {
                val uri = data?.data
                if (resultCode == Activity.RESULT_OK && uri != null) writePlainExport(uri)
            }
            REQ_SAVE_ENC -> {
                val uri = data?.data
                val pass = pendingExportPassphrase
                pendingExportPassphrase = null
                if (resultCode == Activity.RESULT_OK && uri != null && pass != null) {
                    writeEncryptedExport(uri, pass)
                } else {
                    pass?.fill('\u0000')
                }
            }
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF6F5F0.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        // Top status card
        val topCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.WHITE, 0x1F000000)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val autoTag = if (!SkydiveState.memoryRequireApproval(this)) "AI 自动记录已开" else "需手动同意"
        val header = TextView(this).apply {
            text = "AES-256-GCM 硬件加密 · 仅存本机 · $autoTag"
            setTextColor(0xFF1F6F43.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        summaryText = TextView(this).apply {
            setTextColor(0xFF222222.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(8))
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun mkBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(fg)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(bg)
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) }
            setOnClickListener { onClick() }
        }
        btnRow.addView(mkBtn("+ 新增", 0xFF2E5BFF.toInt(), Color.WHITE) { showAddOrEditDialog(null) })
        btnRow.addView(mkBtn("预览注入", 0xFFE9EEFF.toInt(), 0xFF2E5BFF.toInt()) { showInjectionPreview() })
        btnRow.addView(mkBtn("导出", 0xFFEFECE4.toInt(), 0xFF333333.toInt()) { startExportFlow() })
        btnRow.addView(mkBtn("清空轨迹", 0xFFFCECEC.toInt(), 0xFFB42318.toInt()) { confirmClearActions() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        })
        topCard.addView(header)
        topCard.addView(summaryText)
        topCard.addView(btnRow)
        root.addView(topCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })

        // Search box
        searchInput = EditText(this).apply {
            hint = "搜索记忆内容或 APP..."
            isSingleLine = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = cardBg(Color.WHITE, 0x22000000)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    searchQuery = s?.toString().orEmpty().trim()
                    if (unlocked) render()
                }
            })
        }
        root.addView(searchInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })

        // Category filter strip
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabContainer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabScroll.addView(tabContainer)
        root.addView(tabScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })

        // Scrollable list container
        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listContainer)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Bottom wipe/close row
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        val wipeBtn = Button(this).apply {
            text = "清空全部记忆"
            isAllCaps = false
            setTextColor(0xFFB42318.toInt())
            background = null
            setOnClickListener { confirmWipeAll() }
        }
        val closeBtn = Button(this).apply {
            text = "返回"
            isAllCaps = false
            setOnClickListener { finish() }
        }
        footer.addView(wipeBtn)
        footer.addView(closeBtn)
        root.addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        setContentView(root)
    }

    private fun render() {
        val data = SkydiveMemory.snapshot(this)
        val appCount = if (SkydiveState.memoryAppsEnabled(this)) SkydiveMemory.launcherApps(this).size else 0
        val lastInj = if (data.lastInjectedAtMs > 0L) {
            "最近注入：${SkydiveMemory.fmtDateTime(data.lastInjectedAtMs)}（${data.lastInjectedChars}字）\n${data.lastInjectedStats}"
        } else {
            "尚未在通话中注入（点击首页「开始通话」后读取并写入这里）"
        }
        summaryText.text =
            "已存 ${data.items.size} 条 · 待审 ${data.pending.size} 条 · 历次会话 ${data.sessions.size} 场 · 轨迹 ${data.actions.size} 条 · APP $appCount 个\n$lastInj"

        // Tabs
        tabContainer.removeAllViews()
        val tabs = listOf(
            FILTER_ALL to "全部",
            FILTER_PENDING to "待审(${data.pending.size})",
            SkydiveMemory.CAT_PREF to "偏好",
            SkydiveMemory.CAT_APP to "常用APP",
            SkydiveMemory.CAT_WORKFLOW to "操作习惯",
            SkydiveMemory.CAT_NOTE to "备忘",
            FILTER_SESSIONS to "历次会话(${data.sessions.size})",
            SkydiveMemory.CAT_REPLY to "AI回复",
            FILTER_ACTIONS to "轨迹(${data.actions.size})",
        )
        for ((key, label) in tabs) {
            val active = key == activeFilter
            val chip = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(if (active) Color.WHITE else 0xFF333333.toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (active) 0xFF2E5BFF.toInt() else Color.WHITE)
                    setStroke(dp(1), if (active) 0xFF2E5BFF.toInt() else 0x22000000)
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) }
                setOnClickListener {
                    activeFilter = key
                    render()
                }
            }
            tabContainer.addView(chip)
        }

        // Content list
        listContainer.removeAllViews()
        val q = searchQuery.lowercase()
        fun matches(s: String) = q.isEmpty() || s.lowercase().contains(q)

        // Pending section (always shown at top of ALL or PENDING tab!)
        if ((activeFilter == FILTER_ALL || activeFilter == FILTER_PENDING) && data.pending.isNotEmpty()) {
            val filteredPending = data.pending.asReversed().filter { matches(it.text) || matches(it.source) }
            if (filteredPending.isNotEmpty()) {
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                }
                bar.addView(TextView(this).apply {
                    text = "待你同意的新增记忆（${filteredPending.size}）"
                    setTextColor(0xFFB54708.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                })
                bar.addView(TextView(this).apply {
                    text = "全部同意"
                    setTextColor(0xFF2E5BFF.toInt())
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    setOnClickListener {
                        val n = SkydiveMemory.approveAllPending(this@SkydiveMemoryActivity)
                        Toast.makeText(this@SkydiveMemoryActivity, "已同意保存 $n 条", Toast.LENGTH_SHORT).show()
                        render()
                    }
                })
                bar.addView(TextView(this).apply {
                    text = "全部丢弃"
                    setTextColor(0xFFB42318.toInt())
                    setPadding(dp(8), dp(2), dp(2), dp(2))
                    setOnClickListener {
                        SkydiveMemory.clearPending(this@SkydiveMemoryActivity)
                        render()
                    }
                })
                listContainer.addView(bar)
                for (p in filteredPending) addPendingCard(p)
            }
        }

        // Approved items
        if (activeFilter == FILTER_ALL || activeFilter in SkydiveMemory.CATEGORIES) {
            val items = data.items
                .filter { activeFilter == FILTER_ALL || it.category == activeFilter }
                .filter { matches(it.text) || matches(SkydiveMemory.categoryLabel(it.category)) }
                .sortedWith(compareByDescending<SkydiveMemory.MemoryItem> { it.pinned }.thenByDescending { it.ts })
            if (items.isNotEmpty()) {
                addSectionTitle("已存记忆（${items.size}）")
                for (it in items) addMemoryItemCard(it)
            }
        }

        // Multi-session history
        if (activeFilter == FILTER_ALL || activeFilter == FILTER_SESSIONS) {
            val sess = data.sessions.asReversed().filter { s ->
                matches(s.apps.joinToString(" ")) || matches(s.replies.joinToString(" ")) || matches(SkydiveMemory.fmtDateTime(s.startTs))
            }
            if (sess.isNotEmpty()) {
                addSectionTitle("历次沟通会话（${sess.size} 场，跨会话保留）")
                for (s in sess) addSessionCard(s)
            }
        }

        // Action trace
        if (activeFilter == FILTER_ACTIONS || (activeFilter == FILTER_ALL && data.actions.isNotEmpty())) {
            val acts = data.actions.asReversed().filter { matches(it.text) }
            if (acts.isNotEmpty()) {
                addSectionTitle("操作轨迹与 APP 切换（已合并重复，不含输入明文）")
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardBg(Color.WHITE, 0x1A000000)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val limit = if (activeFilter == FILTER_ACTIONS) 80 else 15
                for (a in acts.take(limit)) {
                    val suffix = if (a.count > 1) " x${a.count}" else ""
                    box.addView(TextView(this).apply {
                        text = "${SkydiveMemory.fmtDateTime(a.ts)}  ${a.text}$suffix"
                        setTextColor(0xFF444444.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, dp(2), 0, dp(2))
                    })
                }
                listContainer.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
        }

        if (listContainer.childCount == 0) {
            listContainer.addView(TextView(this).apply {
                text = "当前分类暂无记录。\nAI 会在通话中自动记住关键内容；如缺什么，直接说“记住：……”或点上方「+ 新增」。"
                setTextColor(0xFF777777.toInt())
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(36), dp(16), dp(36))
            })
        }
    }

    private fun addSectionTitle(text: String) {
        listContainer.addView(TextView(this).apply {
            this.text = text
            setTextColor(0xFF555555.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), dp(8), dp(2), dp(4))
        })
    }

    private fun addPendingCard(p: SkydiveMemory.PendingItem) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(0xFFFFFAEB.toInt(), 0xFFF5D08A.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        card.addView(TextView(this).apply {
            text = "${SkydiveMemory.categoryLabel(p.category)} · ${p.source} · ${SkydiveMemory.fmtDateTime(p.ts)}"
            setTextColor(0xFFB54708.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        card.addView(TextView(this).apply {
            text = p.text
            setTextColor(0xFF222222.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(6))
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        fun smallAction(lbl: String, col: Int, fn: () -> Unit) = TextView(this).apply {
            text = lbl
            setTextColor(col)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(6), dp(4), dp(2))
            setOnClickListener { fn() }
        }
        row.addView(smallAction("拒绝", 0xFFB42318.toInt()) {
            SkydiveMemory.rejectPending(this, p.id); render()
        })
        row.addView(smallAction("编辑后保存", 0xFF555555.toInt()) {
            showApproveEditDialog(p)
        })
        row.addView(smallAction("同意保存", 0xFF1F6F43.toInt()) {
            val err = SkydiveMemory.approvePending(this, p.id)
            if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            render()
        })
        card.addView(row)
        listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }

    private fun addMemoryItemCard(item: SkydiveMemory.MemoryItem) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.WHITE, if (item.pinned) 0xFF2E5BFF.toInt() else 0x1A000000)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { showAddOrEditDialog(item) }
        }
        val tag = "${if (item.pinned) "📌置顶 · " else ""}${SkydiveMemory.categoryLabel(item.category)} · ${SkydiveMemory.fmtDateTime(item.ts)}"
        card.addView(TextView(this).apply {
            text = tag
            setTextColor(if (item.pinned) 0xFF2E5BFF.toInt() else 0xFF666666.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        card.addView(TextView(this).apply {
            text = item.text
            setTextColor(0xFF222222.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(3), 0, 0)
        })
        listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }

    private fun addSessionCard(s: SkydiveMemory.SessionRecord) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(0xFFF0F4FF.toInt(), 0xFFD0DCFF.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        card.addView(TextView(this).apply {
            text = "会话 ${SkydiveMemory.fmtDateTime(s.startTs)} ~ ${SkydiveMemory.fmtShortTime(s.endTs)} · ${s.actionCount}步"
            setTextColor(0xFF2E5BFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val detail = buildString {
            if (s.apps.isNotEmpty()) append("APP：${s.apps.joinToString(" → ")}\n")
            if (s.replies.isNotEmpty()) append(s.replies.joinToString("\n• ", prefix = "• "))
            else append("（无文字回复记录）")
        }
        card.addView(TextView(this).apply {
            text = detail
            setTextColor(0xFF333333.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(4))
        })
        val del = TextView(this).apply {
            text = "删除此会话"
            setTextColor(0xFFB42318.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
            setOnClickListener { SkydiveMemory.deleteSession(this@SkydiveMemoryActivity, s.id); render() }
        }
        card.addView(del)
        listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }

    private fun showAddOrEditDialog(existing: SkydiveMemory.MemoryItem?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(6))
        }
        val catNames = SkydiveMemory.CATEGORIES.map { SkydiveMemory.categoryLabel(it) }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SkydiveMemoryActivity, android.R.layout.simple_spinner_dropdown_item, catNames)
            if (existing != null) setSelection(SkydiveMemory.CATEGORIES.indexOf(existing.category).coerceAtLeast(0))
        }
        val edit = EditText(this).apply {
            hint = "请输入记忆内容（系统会拦截密码、密钥、银行卡号等敏感信息）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            setText(existing?.text.orEmpty())
        }
        val pinBox = CheckBox(this).apply {
            text = "置顶（每次会话最优先注入）"
            isChecked = existing?.pinned ?: true
        }
        box.addView(spinner)
        box.addView(edit)
        box.addView(pinBox)

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) "新增记忆" else "修改记忆")
            .setView(box)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (existing != null) {
            builder.setNeutralButton("删除") { _, _ ->
                SkydiveMemory.deleteItem(this, existing.id)
                render()
            }
        }
        val dialog = builder.show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val cat = SkydiveMemory.CATEGORIES[spinner.selectedItemPosition]
            val err = if (existing == null) {
                SkydiveMemory.addItem(this, cat, edit.text.toString(), pinBox.isChecked)
            } else {
                SkydiveMemory.updateItem(this, existing.id, cat, edit.text.toString(), pinBox.isChecked)
            }
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            } else {
                dialog.dismiss()
                render()
            }
        }
    }

    private fun showApproveEditDialog(p: SkydiveMemory.PendingItem) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(6))
        }
        val catNames = SkydiveMemory.CATEGORIES.map { SkydiveMemory.categoryLabel(it) }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SkydiveMemoryActivity, android.R.layout.simple_spinner_dropdown_item, catNames)
            setSelection(SkydiveMemory.CATEGORIES.indexOf(p.category).coerceAtLeast(0))
        }
        val edit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            setText(p.text)
        }
        box.addView(spinner)
        box.addView(edit)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("编辑并同意保存")
            .setView(box)
            .setPositiveButton("同意保存", null)
            .setNegativeButton("取消", null)
            .show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val cat = SkydiveMemory.CATEGORIES[spinner.selectedItemPosition]
            val err = SkydiveMemory.approvePending(this, p.id, edit.text.toString(), cat)
            if (err != null) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            } else {
                dialog.dismiss()
                render()
            }
        }
    }

    private fun showInjectionPreview() {
        val built = SkydiveMemory.buildOpeningWithStats(this)
        val msg = if (built == null) {
            "当前开关关闭或暂无可注入内容。下次通话不会发送本地记忆。"
        } else {
            "总长度：${built.first.length} / ${SkydiveMemory.MAX_PROMPT_CHARS} 字\n${built.second}\n\n${built.first}"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("本次启动将注入的内容")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun startExportFlow() {
        if (SkydiveState.memoryLockExport(this)) {
            requestDeviceAuth(REQ_AUTH_EXPORT, "验证身份以导出本地记忆")
        } else {
            showExportChoiceDialog()
        }
    }

    private fun showExportChoiceDialog() {
        val choices = arrayOf("密码加密备份（.enc，推荐）", "脱敏 JSON 明文（.json）")
        MaterialAlertDialogBuilder(this)
            .setTitle("选择导出格式")
            .setItems(choices) { _, which ->
                if (which == 0) askExportPassphrase() else launchPlainCreateDoc()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun launchPlainCreateDoc() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "skydive_memory_redacted.json")
        }
        startActivityForResult(intent, REQ_SAVE_PLAIN)
    }

    @Suppress("DEPRECATION")
    private fun askExportPassphrase() {
        val edit = EditText(this).apply {
            hint = "请输入导出加密口令（至少 6 位）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(edit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val d = MaterialAlertDialogBuilder(this)
            .setTitle("设置备份加密口令")
            .setView(box)
            .setPositiveButton("继续导出", null)
            .setNegativeButton("取消", null)
            .show()
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val s = edit.text?.toString().orEmpty()
            if (s.length < 6) {
                Toast.makeText(this, "口令至少 6 位", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            pendingExportPassphrase = s.toCharArray()
            d.dismiss()
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_TITLE, "skydive_memory_backup.enc")
            }
            startActivityForResult(intent, REQ_SAVE_ENC)
        }
    }

    private fun writePlainExport(uri: Uri) {
        val ok = runCatching {
            val content = SkydiveMemory.exportRedactedJson(this)
            contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) } ?: error("no stream")
        }.isSuccess
        Toast.makeText(this, if (ok) "已导出脱敏 JSON" else "导出失败", Toast.LENGTH_SHORT).show()
    }

    private fun writeEncryptedExport(uri: Uri, pass: CharArray) {
        val ok = runCatching {
            val content = SkydiveMemory.exportRedactedJson(this)
            val enc = SkydiveVault.encryptWithPassphrase(content, pass)
            contentResolver.openOutputStream(uri)?.use { it.write(enc) } ?: error("no stream")
        }.isSuccess
        pass.fill('\u0000')
        Toast.makeText(this, if (ok) "已导出加密备份 (.enc)" else "导出失败", Toast.LENGTH_SHORT).show()
    }

    private fun confirmClearActions() {
        MaterialAlertDialogBuilder(this)
            .setTitle("清空操作轨迹？")
            .setMessage("仅清除最近操作轨迹，不影响已批准记忆和历史会话。")
            .setPositiveButton("清空") { _, _ -> SkydiveMemory.clearActions(this); render() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmWipeAll() {
        MaterialAlertDialogBuilder(this)
            .setTitle("清空全部本地记忆？")
            .setMessage("将彻底删除所有已批准记忆、待同意记录、历史会话及操作轨迹，无法恢复。")
            .setPositiveButton("彻底删除") { _, _ -> SkydiveMemory.clearAll(this); render() }
            .setNegativeButton("取消", null)
            .show()
    }
}
