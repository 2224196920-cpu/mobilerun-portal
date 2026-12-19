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
 * Everything Skydive draws on screen: a compact semi-transparent pointer, the model's annotations,
 * and a non-touchable status line. The floating control bar (mic/keyboard/stop) is removed so it
 * never blocks touches. Main thread only.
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
        textSize = 13f
        maxLines = 5
        ellipsize = android.text.TextUtils.TruncateAt.END
        maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.86f).roundToInt()
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(0xE6121216.toInt())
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
    private val bannerDone = Runnable { showStatus(persistent) }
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
            y = navInset + dp(12)
            title = "Skydive"
        }
        wm.addView(dock, p)
        dockParams = p
    }

    /** Closed overlays never let a gesture through: the session has ended. Main thread only. */
    var closed = false
        private set

    fun close() {
        closed = true
        main.removeCallbacks(bannerDone)
        pointer.stop()
        if (layer.parent != null) wm.removeViewImmediate(layer)
        if (dock.parent != null) wm.removeViewImmediate(dock)
        dockParams = null
    }

    /** The standing status line, shown whenever no banner is up. */
    fun setStatus(text: String?) {
        persistent = text
        if (!main.hasCallbacks(bannerDone)) showStatus(text)
    }

    /** A message from ChatGPT, shown for a while above the bottom edge. */
    fun banner(text: String) {
        main.removeCallbacks(bannerDone)
        showStatus(text)
        main.postDelayed(bannerDone, (6_500L + 40L * text.length).coerceAtMost(20_000L))
    }

    private fun showStatus(text: String?) {
        status.text = text
        status.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun setMic(available: Boolean, muted: Boolean) = Unit

    fun movePointer(x: Float, y: Float, press: Boolean = false) = pointer.moveTo(x, y, press)

    fun hidePointer() = pointer.hide()

    /** Keep the status line above the keyboard, or above the navigation bar when there is none. */
    fun keyboardTop(top: Int?) {
        val p = dockParams ?: return
        val screen = wm.maximumWindowMetrics.bounds.height()
        val lift = if (top != null && top in 1 until screen) maxOf(navInset, screen - top) else navInset
        val y = lift + dp(12)
        if (p.y == y) return
        p.y = y
        wm.updateViewLayout(dock, p)
    }

    /** With the bottom control bar removed, the dock is permanently untouchable so touches pass through. */
    fun clearWay(x: Float, y: Float, x2: Float = x, y2: Float = y, then: (open: Boolean) -> Unit) {
        then(!closed)
    }

    fun gestureDone() = Unit

    /** A compact, semi-transparent arrow pointer (~52% size, ~35% opacity) with a subtle tap ring. */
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
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x5AFFFFFF
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.1f
            color = 0x6E111111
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
                if (press) ring() else invalidate()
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
                if (press) addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) = ring()
                })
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
            if (ring in 0.001f..0.999f) {
                ripple.alpha = ((1f - ring) * 100).toInt()
                canvas.drawCircle(x, y, (4 + 12 * ring) * d, ripple)
            }
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(d * 0.60f, d * 0.60f)
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, outline)
            canvas.restore()
        }
    }
}
