package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Skydive overlay (v1.0.7): True camera-straddling Apple Dynamic Island.
 * - Default "camera" mode aligns vertically with the front camera punch-hole and leaves a blank
 *   spacer dead-center over the lens so zero text is ever obscured by the camera.
 * - Long replies automatically paginate (or step-scroll) via Handler so every character is visible,
 *   even when system animations are set to 0.
 * - Permanently FLAG_NOT_TOUCHABLE; bottom control bar stays removed. Main thread only.
 */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
internal class SkydiveOverlay(
    private val service: AccessibilityService,
    private val onStop: () -> Unit,
    private val onToggleMic: () -> Unit,
    private val onType: () -> Unit,
) {
    private data class Page(val left: String, val right: String, val badge: String)

    private val wm = service.getSystemService(WindowManager::class.java)!!
    private val density = service.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val statusInset: Int
        get() = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
        ).top

    private fun dp(v: Int) = (v * density).roundToInt()

    private val pillHeightPx = dp(28)

    private val dotBg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xFF34C759.toInt())
    }
    private val dot = View(service).apply {
        background = dotBg
    }
    private var dotPulse: ObjectAnimator? = null

    private val leftText = TextView(service).apply {
        setTextColor(Color.WHITE)
        textSize = 11f
        isSingleLine = true
        ellipsize = null
        includeFontPadding = false
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    private val rightText = TextView(service).apply {
        setTextColor(Color.WHITE)
        textSize = 11f
        isSingleLine = true
        ellipsize = null
        includeFontPadding = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }

    private val pageBadge = TextView(service).apply {
        setTextColor(0xFF9CA3AF.toInt())
        textSize = 9f
        isSingleLine = true
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    private val leftFrame = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        setPadding(dp(10), 0, dp(3), 0)
        addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)))
        addView(leftText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(5) })
    }

    // Blank spacer locked dead-center over the front camera punch-hole in "camera" mode.
    private val camSpacer = View(service)

    private val rightFrame = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(dp(3), 0, dp(10), 0)
        addView(rightText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(pageBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(4) })
    }

    private val island = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = (pillHeightPx / 2f)
            setColor(0xFF000000.toInt())
            setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x38FFFFFF)
        }
        elevation = dp(6).toFloat()
        addView(leftFrame, LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        addView(camSpacer, LinearLayout.LayoutParams(0, MATCH_PARENT))
        addView(rightFrame, LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        visibility = View.GONE
    }

    val annotations = Annotations(service).apply {
        reservedTop = (statusInset + dp(10)).toFloat()
        onIslandNote = { text -> main.post { if (!closed) banner(text) } }
    }
    private val pointer = Pointer(service)

    // Flipping one nearly transparent pixel makes the system compose a new frame on a still screen.
    private val pixel = View(service).apply { setBackgroundColor(0x01000000) }
    private var pixelOdd = false
    private val layer = FrameLayout(service).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(annotations, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(pixel, FrameLayout.LayoutParams(1, 1))
    }

    private var persistent: String? = null
    private var islandParams: WindowManager.LayoutParams? = null

    // Handler-driven paging / scrolling (100% immune to animator_duration_scale=0).
    private var currentPages: List<Page> = emptyList()
    private var pageIdx = 0
    private var scrollLoopText = ""
    private var scrollOffset = 0
    private var scrollLeftMax = 0
    private var scrollRightMax = 0
    private var scrollCutout: Rect? = null
    private var scrollSpacerPx = 0
    private var lockPillWidth = false

    private val bannerDone = Runnable {
        showIsland(if (SkydiveState.showStandingStatus(service)) persistent else null, isLiveDot = true)
    }

    private val pageTick = object : Runnable {
        override fun run() {
            if (closed || currentPages.size <= 1) return
            pageIdx = (pageIdx + 1) % currentPages.size
            renderIslandSlice(currentPages[pageIdx], scrollCutout, scrollSpacerPx, lockPillWidth)
            val delay = if (pageIdx == currentPages.lastIndex) PAGE_LAST_MS else PAGE_STEP_MS
            main.postDelayed(this, delay)
        }
    }

    private val scrollTick = object : Runnable {
        override fun run() {
            if (closed || scrollLoopText.isEmpty()) return
            scrollOffset = nextCpEnd(scrollLoopText, scrollOffset) % scrollLoopText.length
            val rotated = scrollLoopText.substring(scrollOffset) + scrollLoopText.substring(0, scrollOffset)
            val left = if (scrollLeftMax > 0) takePrefixByWidth(rotated, 0, scrollLeftMax) else ""
            val right = takePrefixByWidth(rotated, left.length, scrollRightMax)
            renderIslandSlice(Page(left, right, ""), scrollCutout, scrollSpacerPx, lockPillWidth)
            main.postDelayed(this, if (scrollOffset == 0) SCROLL_START_MS else SCROLL_STEP_MS)
        }
    }

    private fun stopTicker() {
        main.removeCallbacks(pageTick)
        main.removeCallbacks(scrollTick)
        currentPages = emptyList()
        scrollLoopText = ""
        pageIdx = 0
        scrollOffset = 0
    }

    fun nudge() {
        if (layer.parent == null) return
        pixelOdd = !pixelOdd
        pixel.setBackgroundColor(if (pixelOdd) 0x02000000 else 0x01000000)
    }

    private fun params(w: Int, h: Int, extra: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or extra,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
    }

    fun show() {
        if (layer.parent != null) return
        wm.addView(
            layer,
            params(
                MATCH_PARENT, MATCH_PARENT,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            ),
        )
        val p = params(
            WRAP_CONTENT, pillHeightPx,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = dp(4)
            title = "SkydiveIsland"
        }
        wm.addView(island, p)
        islandParams = p
        startDotPulse()
    }

    private fun startDotPulse() {
        dotPulse?.cancel()
        dotPulse = null
        dot.alpha = 1f
        if (!ValueAnimator.areAnimatorsEnabled()) return
        dotPulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.35f).apply {
            duration = 950L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    var closed = false
        private set

    fun close() {
        closed = true
        main.removeCallbacks(bannerDone)
        stopTicker()
        dotPulse?.cancel()
        dotPulse = null
        annotations.clear()
        pointer.stop()
        if (layer.parent != null) wm.removeViewImmediate(layer)
        if (island.parent != null) wm.removeViewImmediate(island)
        islandParams = null
    }

    fun setStatus(text: String?) {
        persistent = text
        if (!main.hasCallbacks(bannerDone)) {
            showIsland(if (SkydiveState.showStandingStatus(service)) text else null, isLiveDot = true)
        }
    }

    /** Shows the message inside the Dynamic Island; -1L stays visible until the next message replaces it. */
    fun banner(text: String) {
        main.removeCallbacks(bannerDone)
        val ms = SkydiveState.bannerDurationMs(service)
        if (ms == 0L) {
            showIsland(if (SkydiveState.showStandingStatus(service)) persistent else null, isLiveDot = true)
            return
        }
        val clean = text.replace(Regex("\\s+"), " ").trim()
        showIsland(clean, isLiveDot = false)
        if (ms > 0L) main.postDelayed(bannerDone, ms)
    }

    private fun detectTopCutout(screenW: Int): Rect? {
        val cutout = wm.maximumWindowMetrics.windowInsets.displayCutout ?: return null
        return cutout.boundingRects.firstOrNull { r ->
            r.top <= dp(12) && r.height() in dp(8)..dp(60) && r.width() in dp(8)..dp(120) &&
                r.centerX() in (screenW / 4)..(screenW * 3 / 4)
        }
    }

    private fun nextCpEnd(s: String, idx: Int): Int =
        if (idx < s.length) idx + Character.charCount(s.codePointAt(idx)) else idx

    private fun measureTextPx(s: String): Float = if (s.isEmpty()) 0f else leftText.paint.measureText(s)

    private fun takePrefixByWidth(text: String, start: Int, maxPx: Int): String {
        if (start >= text.length || maxPx <= 0) return ""
        val paint = leftText.paint
        var end = start
        while (end < text.length) {
            val next = nextCpEnd(text, end)
            if (paint.measureText(text, start, next) > maxPx && end > start) break
            end = next
        }
        return text.substring(start, end)
    }

    private fun splitBalancedOnePage(text: String, leftMaxPx: Int, rightMaxPx: Int): Pair<String, String>? {
        val total = measureTextPx(text)
        if (leftMaxPx <= 0) {
            return if (total <= rightMaxPx) "" to text else null
        }
        // Short idle labels sit cleanly on the right of the camera next to a compact left dot.
        if (text.codePointCount(0, text.length) <= 4 && total <= rightMaxPx) return "" to text
        if (total > leftMaxPx + rightMaxPx) return null

        val mid = text.length / 2
        // Search code-point boundaries around midpoint for a balanced split (never splits emoji surrogates).
        var best: Pair<String, String>? = null
        var bestDiff = Float.MAX_VALUE
        var idx = nextCpEnd(text, 0)
        while (idx < text.length) {
            val l = text.substring(0, idx)
            val r = text.substring(idx)
            val lw = measureTextPx(l)
            val rw = measureTextPx(r)
            if (lw <= leftMaxPx && rw <= rightMaxPx) {
                val diff = kotlin.math.abs(lw - rw) + kotlin.math.abs(idx - mid) * 2f
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = l to r
                }
            }
            idx = nextCpEnd(text, idx)
        }
        if (best != null) return best
        val l = takePrefixByWidth(text, 0, leftMaxPx)
        val r = text.substring(l.length)
        return if (measureTextPx(r) <= rightMaxPx) l to r else null
    }

    private fun buildPages(text: String, leftMaxPx: Int, rightMaxPx: Int): List<Page> {
        splitBalancedOnePage(text, leftMaxPx, rightMaxPx)?.let { (l, r) ->
            return listOf(Page(l, r, ""))
        }
        val estPages = measureTextPx(text) / maxOf(1f, (leftMaxPx + rightMaxPx) * 0.72f)
        val badgeSample = when {
            estPages >= 99f -> " 999/999"
            estPages >= 9f -> " 99/99"
            else -> " 9/9"
        }
        val badgeReserve = ceil(pageBadge.paint.measureText(badgeSample)).toInt() + dp(6)
        val rightPageMax = (rightMaxPx - badgeReserve).coerceAtLeast(dp(24))
        val rawSlices = mutableListOf<Pair<String, String>>()
        var idx = 0
        while (idx < text.length && rawSlices.size < 120) {
            val l = if (leftMaxPx > 0) takePrefixByWidth(text, idx, leftMaxPx) else ""
            idx += l.length
            val r = takePrefixByWidth(text, idx, rightPageMax)
            idx += r.length
            if (l.isEmpty() && r.isEmpty()) break
            rawSlices += l to r
        }
        val total = rawSlices.size.coerceAtLeast(1)
        return rawSlices.mapIndexed { i, (l, r) ->
            Page(l, r, if (total > 1) "${i + 1}/$total" else "")
        }
    }

    private fun showIsland(rawText: String?, isLiveDot: Boolean) {
        stopTicker()
        if (rawText.isNullOrBlank()) {
            island.visibility = View.GONE
            return
        }
        val text = if (isLiveDot && rawText == "正在聆听") "聆听中" else rawText
        dotBg.setColor(if (isLiveDot) 0xFF34C759.toInt() else 0xFF3D7BFF.toInt())

        val screenW = wm.maximumWindowMetrics.bounds.width()
        val wantCamera = SkydiveState.islandPosition(service) == "camera"
        val cutout = if (wantCamera) detectTopCutout(screenW) else null
        annotations.reservedTop = if (cutout != null) (statusInset + dp(10)).toFloat() else (statusInset + dp(38)).toFloat()

        val longMode = SkydiveState.islandLongMode(service)
        val leftMaxTextPx: Int
        val rightMaxTextPx: Int
        val spacerPx: Int

        if (cutout != null) {
            spacerPx = cutout.width() + dp(8)
            val camLeft = cutout.centerX() - spacerPx / 2
            val camRight = cutout.centerX() + spacerPx / 2
            val minLeftEdge = (screenW * 0.132f).roundToInt() // clear of clock, hides first notif icon cleanly
            val maxRightEdge = (screenW * 0.795f).roundToInt() // clear of speed/VPN/battery
            leftMaxTextPx = (camLeft - minLeftEdge - dp(25)).coerceAtLeast(dp(24))
            rightMaxTextPx = (maxRightEdge - camRight - dp(14)).coerceAtLeast(dp(24))
        } else {
            spacerPx = 0
            leftMaxTextPx = 0
            rightMaxTextPx = ((screenW * 0.88f).roundToInt() - dp(32)).coerceAtLeast(dp(120))
        }

        scrollCutout = cutout
        scrollSpacerPx = spacerPx
        scrollLeftMax = leftMaxTextPx
        scrollRightMax = rightMaxTextPx

        if (longMode == "clip") {
            lockPillWidth = false
            leftText.ellipsize = TextUtils.TruncateAt.END
            rightText.ellipsize = TextUtils.TruncateAt.END
            val single = splitBalancedOnePage(text, leftMaxTextPx, rightMaxTextPx)
            val page = if (single != null) {
                Page(single.first, single.second, "")
            } else {
                val l = if (leftMaxTextPx > 0) takePrefixByWidth(text, 0, leftMaxTextPx) else ""
                val r = text.substring(l.length)
                Page(l, r, "")
            }
            renderIslandSlice(page, cutout, spacerPx, lockWidth = false)
            return
        }

        leftText.ellipsize = null
        rightText.ellipsize = null
        val onePage = splitBalancedOnePage(text, leftMaxTextPx, rightMaxTextPx)
        if (onePage != null) {
            lockPillWidth = false
            renderIslandSlice(Page(onePage.first, onePage.second, ""), cutout, spacerPx, lockWidth = false)
            return
        }

        if (longMode == "scroll") {
            lockPillWidth = true
            scrollLoopText = "$text    "
            scrollOffset = 0
            val l = if (leftMaxTextPx > 0) takePrefixByWidth(scrollLoopText, 0, leftMaxTextPx) else ""
            val r = takePrefixByWidth(scrollLoopText, l.length, rightMaxTextPx)
            renderIslandSlice(Page(l, r, ""), cutout, spacerPx, lockWidth = true)
            main.postDelayed(scrollTick, SCROLL_START_MS)
            return
        }

        // Default "page": crisp auto-paging through the complete message with locked pill width (zero edge jitter).
        currentPages = buildPages(text, leftMaxTextPx, rightMaxTextPx)
        lockPillWidth = currentPages.size > 1
        pageIdx = 0
        renderIslandSlice(currentPages[0], cutout, spacerPx, lockPillWidth)
        if (currentPages.size > 1) {
            main.postDelayed(pageTick, PAGE_STEP_MS)
        }
    }

    private fun renderIslandSlice(page: Page, cutout: Rect?, spacerPx: Int, lockWidth: Boolean) {
        val showLeft = page.left.isNotEmpty()
        leftText.visibility = if (showLeft || (lockWidth && cutout != null)) View.VISIBLE else View.GONE
        leftText.text = page.left

        rightText.text = page.right

        val showBadge = page.badge.isNotEmpty()
        pageBadge.visibility = if (showBadge) View.VISIBLE else View.GONE
        pageBadge.text = page.badge

        val safety = dp(2)
        val measuredLeftW = if (showLeft) (ceil(measureTextPx(page.left)).toInt() + safety).coerceAtMost(scrollLeftMax) else 0
        val measuredRightW = (ceil(measureTextPx(page.right)).toInt() + safety).coerceAtMost(scrollRightMax)
        val badgeW = if (showBadge) ceil(pageBadge.paint.measureText(page.badge)).toInt() + dp(4) else 0

        val leftTextW = if (lockWidth && cutout != null) scrollLeftMax else measuredLeftW
        val leftFrameW = if (cutout != null) {
            dp(10) + dp(6) + (if (showLeft || lockWidth) dp(5) + leftTextW else 0) + dp(3)
        } else {
            dp(11) + dp(6) + dp(4)
        }
        val rightInnerW = if (lockWidth) scrollRightMax else (measuredRightW + badgeW).coerceAtMost(scrollRightMax)
        val rightFrameW = if (cutout != null) {
            dp(3) + rightInnerW + dp(10)
        } else {
            dp(3) + rightInnerW + dp(11)
        }
        val totalW = leftFrameW + spacerPx + rightFrameW

        (leftText.layoutParams as LinearLayout.LayoutParams).width = if (showLeft || (lockWidth && cutout != null)) leftTextW else 0
        val rtLp = rightText.layoutParams as LinearLayout.LayoutParams
        if (lockWidth) {
            rtLp.width = 0
            rtLp.weight = 1f
        } else {
            val maxRightInner = (scrollRightMax - badgeW).coerceAtLeast(0)
            rtLp.width = measuredRightW.coerceAtMost(maxRightInner)
            rtLp.weight = 0f
        }
        (leftFrame.layoutParams as LinearLayout.LayoutParams).width = leftFrameW
        (camSpacer.layoutParams as LinearLayout.LayoutParams).width = spacerPx
        (rightFrame.layoutParams as LinearLayout.LayoutParams).width = rightFrameW

        island.visibility = View.VISIBLE
        island.requestLayout()

        val p = islandParams ?: return
        val screenW = wm.maximumWindowMetrics.bounds.width()
        val targetX = if (cutout != null) {
            cutout.centerX() - spacerPx / 2 - leftFrameW
        } else {
            (screenW - totalW) / 2
        }
        val targetY = if (cutout != null) {
            ((cutout.bottom - pillHeightPx) / 2 + dp(1)).coerceAtLeast(dp(2))
        } else {
            statusInset + dp(SkydiveState.islandOffsetDp(service))
        }
        p.x = targetX.coerceAtLeast(0)
        p.y = targetY
        p.width = totalW
        p.height = pillHeightPx
        if (island.parent != null) {
            wm.updateViewLayout(island, p)
        }
    }

    fun setMic(available: Boolean, muted: Boolean) = Unit

    fun movePointer(x: Float, y: Float, press: Boolean = false) = pointer.moveTo(x, y, press)

    fun hidePointer() = pointer.hide()

    /** Dynamic Island lives at the top status/cutout area, so the keyboard never covers it. */
    fun keyboardTop(top: Int?) = Unit

    fun clearWay(x: Float, y: Float, x2: Float = x, y2: Float = y, then: (open: Boolean) -> Unit) {
        then(!closed)
    }

    fun gestureDone() = Unit

    companion object {
        private const val PAGE_STEP_MS = 2600L
        private const val PAGE_LAST_MS = 3600L
        private const val SCROLL_START_MS = 1100L
        private const val SCROLL_STEP_MS = 300L
    }

    /** Configurable arrow pointer (size, opacity, tap ripple read dynamically from SkydiveState). */
    private class Pointer(context: Context) : View(context) {
        private val d = context.resources.displayMetrics.density
        private var x = -1f
        private var y = -1f
        private var ring = 0f
        private var visible = false
        private var glide: ValueAnimator? = null
        private var pulse: ValueAnimator? = null
        private val arrow = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, 22f)
            lineTo(6f, 17f)
            lineTo(10.5f, 26f)
            lineTo(14f, 24.3f)
            lineTo(9.6f, 15.5f)
            lineTo(17f, 15.5f)
            close()
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.1f
            color = 0xFF111111.toInt()
        }
        private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * d
            color = 0xFF3D7BFF.toInt()
        }

        fun moveTo(tx: Float, ty: Float, press: Boolean) {
            glide?.cancel()
            if (!visible || x < 0) {
                x = tx
                y = ty
                visible = true
                if (press && SkydiveState.pointerRipple(context)) ring() else invalidate()
                return
            }
            val sx = x
            val sy = y
            glide = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 140
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    x = sx + (tx - sx) * f
                    y = sy + (ty - sy) * f
                    invalidate()
                }
                if (press && SkydiveState.pointerRipple(context)) {
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) = ring()
                    })
                }
                start()
            }
        }

        private fun ring() {
            pulse?.cancel()
            pulse = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320
                addUpdateListener {
                    ring = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun hide() {
            visible = false
            invalidate()
        }

        fun stop() {
            glide?.cancel()
            pulse?.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            if (!visible) return
            val scale = SkydiveState.pointerScale(context)
            val alpha = SkydiveState.pointerAlpha(context)
            if (scale <= 0f || alpha <= 0) return

            if (SkydiveState.pointerRipple(context) && ring in 0.001f..0.999f) {
                val maxRipple = minOf(alpha + 20, 180)
                ripple.alpha = ((1f - ring) * maxRipple).toInt()
                canvas.drawCircle(x, y, (4 + 12 * ring) * d, ripple)
            }
            fill.alpha = alpha
            outline.alpha = minOf(255, alpha + 20)
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(d * scale, d * scale)
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, outline)
            canvas.restore()
        }
    }
}
