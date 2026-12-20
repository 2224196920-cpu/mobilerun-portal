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
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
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
import kotlin.math.roundToInt

/**
 * Skydive overlay (v1.0.5): Apple Dynamic Island capsule centered right below the front camera cutout.
 * Single line, stays visible until replaced (configurable), permanently non-touchable so touches pass through.
 * Bottom control bar (mic/keyboard/stop) remains removed. Main thread only.
 */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
internal class SkydiveOverlay(
    private val service: AccessibilityService,
    private val onStop: () -> Unit,
    private val onToggleMic: () -> Unit,
    private val onType: () -> Unit,
) {
    private val wm = service.getSystemService(WindowManager::class.java)!!
    private val density = service.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val insets = wm.maximumWindowMetrics.windowInsets
    private val statusInset = insets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
    ).top

    private fun dp(v: Int) = (v * density).roundToInt()

    private val dotBg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xFF34C759.toInt())
    }
    private val dot = View(service).apply {
        background = dotBg
    }
    private var dotPulse: ObjectAnimator? = null

    private val status = TextView(service).apply {
        setTextColor(Color.WHITE)
        textSize = 12f
        maxLines = SkydiveState.bannerMaxLines(service)
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.72f).roundToInt()
        includeFontPadding = false
    }

    // Apple-style Dynamic Island pill right underneath the front camera hole.
    private val island = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumWidth = dp(86)
        setPadding(dp(11), dp(5), dp(12), dp(5))
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(0xF208080A.toInt())
            setStroke((0.8f * density).roundToInt().coerceAtLeast(1), 0x33FFFFFF)
        }
        elevation = dp(6).toFloat()
        addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(7) })
        addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        visibility = View.GONE
    }

    val annotations = Annotations(service).apply {
        reservedTop = (statusInset + dp(38)).toFloat()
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
    private val bannerDone = Runnable {
        showIsland(if (SkydiveState.showStandingStatus(service)) persistent else null, isLiveDot = true)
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
        wm.addView(layer, params(MATCH_PARENT, MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON))
        val p = params(WRAP_CONTENT, WRAP_CONTENT, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = statusInset + dp(SkydiveState.islandOffsetDp(service))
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

    /** Shows one crisp line in the Dynamic Island; -1L stays visible until the next message replaces it! */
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

    private fun showIsland(text: String?, isLiveDot: Boolean) {
        // Keep island position synced if user tweaked offset in settings
        islandParams?.let { p ->
            val targetY = statusInset + dp(SkydiveState.islandOffsetDp(service))
            if (p.y != targetY && island.parent != null) {
                p.y = targetY
                wm.updateViewLayout(island, p)
            }
        }
        if (text.isNullOrBlank()) {
            island.visibility = View.GONE
            return
        }
        dotBg.setColor(if (isLiveDot) 0xFF34C759.toInt() else 0xFF3D7BFF.toInt())
        status.maxLines = SkydiveState.bannerMaxLines(service)
        status.text = text
        island.visibility = View.VISIBLE
    }

    fun setMic(available: Boolean, muted: Boolean) = Unit

    fun movePointer(x: Float, y: Float, press: Boolean = false) = pointer.moveTo(x, y, press)

    fun hidePointer() = pointer.hide()

    /** Dynamic Island lives below the front camera cutout, so the keyboard never covers it. */
    fun keyboardTop(top: Int?) = Unit

    fun clearWay(x: Float, y: Float, x2: Float = x, y2: Float = y, then: (open: Boolean) -> Unit) {
        then(!closed)
    }

    fun gestureDone() = Unit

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
