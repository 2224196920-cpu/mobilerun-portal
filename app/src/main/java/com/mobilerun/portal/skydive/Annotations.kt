package com.mobilerun.portal.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Drawings and written notes from the model, in screen pixels. Never touchable.
 * Hardened in v1.0.4: supports "off" / "auto" (max 1 compact 2-line note auto-expiring after noteDurationMs)
 * / "keep" (max 3 notes), plus optional stroke hiding so text never floods the screen.
 */
internal class Annotations(context: Context) : View(context) {
    private sealed class Mark(val box: Box, val expiresAtMs: Long) {
        class Stroke(box: Box, val points: FloatArray, val radius: Float, val path: Path, val paint: Paint, val edge: Paint) : Mark(box, Long.MAX_VALUE)
        class Note(box: Box, val text: String, val layout: StaticLayout, expiresAtMs: Long) : Mark(box, expiresAtMs)
    }

    private val density = resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val marks = ArrayList<Mark>()
    private val noteFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC15161A.toInt() }
    private val noteEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x33FFFFFF
    }

    private val pruneRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val removed = marks.removeAll { it is Mark.Note && now >= it.expiresAtMs }
            if (removed) invalidate()
            schedulePrune()
        }
    }

    /** Space at the top (status bar) where nothing is drawn. */
    var reservedTop = 0f
    var onIslandNote: ((String) -> Unit)? = null

    val isEmpty get() = marks.isEmpty()

    private fun schedulePrune() {
        main.removeCallbacks(pruneRunnable)
        val next = marks.filterIsInstance<Mark.Note>()
            .map { it.expiresAtMs }
            .filter { it < Long.MAX_VALUE }
            .minOrNull() ?: return
        val delay = (next - SystemClock.elapsedRealtime()).coerceAtLeast(100L)
        main.postDelayed(pruneRunnable, delay)
    }

    fun clear() {
        main.removeCallbacks(pruneRunnable)
        if (marks.isEmpty()) return
        marks.clear()
        invalidate()
    }

    fun stroke(points: FloatArray, color: Int, width: Float) {
        if (!SkydiveState.showStrokes(context)) return
        if (points.size < 2) return
        val path = Path().apply {
            moveTo(points[0], points[1])
            if (points.size == 2) lineTo(points[0] + 0.1f, points[1])
            for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = width
            this.color = color
        }
        val edge = Paint(paint).apply {
            strokeWidth = width + 2 * density
            this.color = if (Color.luminance(color) > 0.6f) 0x99000000.toInt() else 0xB3FFFFFF.toInt()
        }
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (i in points.indices step 2) {
            left = min(left, points[i]); right = max(right, points[i])
            top = min(top, points[i + 1]); bottom = max(bottom, points[i + 1])
        }
        add(Mark.Stroke(Box(left, top, right, bottom).grow(width / 2), points, width / 2, path, paint, edge))
    }

    /** Writes compact [text] obeying noteMode ("off" / "auto" / "keep") and noteDurationMs. */
    fun note(text: String, x: Float, y: Float, color: Int, size: Float) {
        val mode = SkydiveState.noteMode(context)
        if (mode == "off") return
        if (mode == "island") {
            onIslandNote?.invoke(text)
            return
        }

        val compactSize = size.coerceIn(11 * density, 14 * density)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = compactSize
            this.color = if (Color.luminance(color) < 0.25f) Color.WHITE else color
        }
        val padX = 10 * density
        val padY = 5 * density
        val margin = 8 * density
        val widest = (width * 0.78f - 2 * padX).coerceAtLeast(1f)
        val wrap = ceil(min(widest, Layout.getDesiredWidth(text, paint))).toInt().coerceAtLeast(1)
        val maxLines = if (mode == "auto") 2 else 3
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, wrap)
            .setIncludePad(false)
            .setLineSpacing(1.5f * density, 1f)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val w = layout.width + 2 * padX
        val h = layout.height + 2 * padY
        val left = (x - padX).coerceIn(margin, max(margin, width - w - margin))
        val top = (y - padY).coerceIn(reservedTop + margin, max(reservedTop + margin, height - h - margin))
        val box = Box(left, top, left + w, top + h)

        if (mode == "auto") {
            // Keep at most 1 note on screen so notes never stack over apps like WeChat!
            marks.removeAll { it is Mark.Note }
        } else {
            marks.removeAll { it is Mark.Note && (it.text == text || Geometry.overlap(it.box, box) >= 0.35f) }
            val existingNotes = marks.filterIsInstance<Mark.Note>()
            if (existingNotes.size >= 3) marks.remove(existingNotes.first())
        }
        val expiresAt = if (mode == "auto") {
            SystemClock.elapsedRealtime() + SkydiveState.noteDurationMs(context).coerceAtLeast(1000L)
        } else {
            Long.MAX_VALUE
        }
        add(Mark.Note(box, text, layout, expiresAt))
        schedulePrune()
    }

    /** Removes every mark the eraser path passes over. */
    fun erase(points: FloatArray, width: Float) {
        val reach = max(width, 12 * density) / 2
        val removed = marks.removeAll { mark ->
            Geometry.pathEntersBox(points, reach, mark.box) &&
                (mark !is Mark.Stroke || Geometry.pathsWithin(points, mark.points, reach + mark.radius))
        }
        if (removed) invalidate()
    }

    private fun add(mark: Mark) {
        if (marks.size >= 40) marks.removeAt(0)
        marks.add(mark)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipRect(0f, reservedTop, width.toFloat(), height.toFloat())
        val corner = 12 * density
        for (mark in marks) when (mark) {
            is Mark.Stroke -> {
                canvas.drawPath(mark.path, mark.edge)
                canvas.drawPath(mark.path, mark.paint)
            }
            is Mark.Note -> {
                val b = mark.box
                canvas.drawRoundRect(b.left, b.top, b.right, b.bottom, corner, corner, noteFill)
                canvas.drawRoundRect(b.left, b.top, b.right, b.bottom, corner, corner, noteEdge)
                canvas.save()
                canvas.translate(mark.box.left + 10 * density, mark.box.top + 5 * density)
                mark.layout.draw(canvas)
                canvas.restore()
            }
        }
        canvas.restore()
    }
}
