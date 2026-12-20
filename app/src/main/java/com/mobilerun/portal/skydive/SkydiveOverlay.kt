package com.mobilerun.portal.skydive

import android.accessibilityservice.AccessibilityService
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
 * Everything Skydive draws on screen: configurable compact pointer, auto-expiring annotations,
 * and a non-touchable, minimal status banner. Bottom control bar (mic/keyboard/stop) is removed.
 * Main thread only.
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
    private val statusInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val navInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom

    val annotations = Annotations(service).apply { reservedTop = statusInset.toFloat() }
    private val pointer = Pointer(service)
    private val status = TextView(service).apply {
        setTextColor(Color.WHITE)
        textSize = 12f
        maxLines = SkydiveState.bannerMaxLines(service)
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.78f).roundToInt()
        setPadding(dp(10), dp(4), dp(10), dp(4))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(0xCC121216.toInt())
        }
        visibility = View.GONE
    }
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
    private val bannerDone = Runnable {
        showStatus(if (SkydiveState.showStandingStatus(service)) persistent else null)
    }
    private val dock = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }
    private var dockParams: WindowManager.LayoutParams? = null

    fun nudge() {
        if (layer.parent == null) return
        pixelOdd = !pixelOdd
        pixel.setBackgroundColor(if (pixelOdd) 0x02000000 else 0x01000000)
    }

    private fun dp(v: Int) = (v * density).roundToInt()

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
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = navInset + dp(10)
            title = "Skydive"
        }
        wm.addView(dock, p)
        dockParams = p
    }

    var closed = false
        private set

    fun close() {
        closed = true
        main.removeCallbacks(bannerDone)
        annotations.clear()
        pointer.stop()
        if (layer.parent != null) wm.removeViewImmediate(layer)
        if (dock.parent != null) wm.removeViewImmediate(dock)
        dockParams = null
    }

    /** Standing status line (hidden by default so "正在聆听" never covers WeChat's input box!). */
    fun setStatus(text: String?) {
        persistent = text
        if (!main.hasCallbacks(bannerDone)) {
            showStatus(if (SkydiveState.showStandingStatus(service)) text else null)
        }
    }

    /** Short auto-fading banner respecting user's bannerDurationMs and bannerMaxLines settings. */
    fun banner(text: String) {
        main.removeCallbacks(bannerDone)
        val ms = SkydiveState.bannerDurationMs(service)
        if (ms <= 0L) {
            showStatus(if (SkydiveState.showStandingStatus(service)) persistent else null)
            return
        }
        status.maxLines = SkydiveState.bannerMaxLines(service)
        showStatus(text)
        main.postDelayed(bannerDone, ms)
    }

    private fun showStatus(text: String?) {
        status.maxLines = SkydiveState.bannerMaxLines(service)
        status.text = text
        status.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun setMic(available: Boolean, muted: Boolean) = Unit

    fun movePointer(x: Float, y: Float, press: Boolean = false) = pointer.moveTo(x, y, press)

    fun hidePointer() = pointer.hide()

    fun keyboardTop(top: Int?) {
        val p = dockParams ?: return
        val screen = wm.maximumWindowMetrics.bounds.height()
        val lift = if (top != null && top in 1 until screen) maxOf(navInset, screen - top) else navInset
        val y = lift + dp(10)
        if (p.y == y) return
        p.y = y
        wm.updateViewLayout(dock, p)
    }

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
