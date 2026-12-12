package com.openhwlab.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.util.ArrayDeque
import java.util.Locale

/**
 * Dependency-free sparkline for up to three series (x/y/z or similar).
 * Keeps the last 240 samples; redraws only when new data arrives.
 */
class SparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val history = ArrayDeque<FloatArray>()
    private val maxPoints = 240

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF18202A.toInt() }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = 0xFF263241.toInt()
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9AA7B4.toInt()
        textSize = dp(9f)
    }
    private val countPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4CC9F0.toInt()
        textSize = dp(9f)
    }
    private val seriesColors = intArrayOf(
        0xFF4CC9F0.toInt(), 0xFF3DDC97.toInt(), 0xFFF4C95D.toInt(),
    )

    fun push(values: FloatArray) {
        if (values.isEmpty()) return
        history.addLast(values.copyOf())
        while (history.size > maxPoints) history.removeFirst()
        invalidate()
    }

    fun clear() {
        history.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRoundRect(0f, 0f, w, h, dp(8f), dp(8f), bgPaint)

        val pad = dp(10f)
        val left = pad
        val right = w - pad
        val top = pad
        val bottom = h - pad
        for (i in 0..4) {
            val y = top + (bottom - top) * i / 4f
            canvas.drawLine(left, y, right, y, gridPaint)
        }

        if (history.isEmpty()) {
            canvas.drawText("waiting for samples…", left + dp(2f), h / 2f, labelPaint)
            return
        }

        var series = 1
        for (v in history) series = maxOf(series, v.size)
        series = series.coerceAtMost(3)

        var min = Float.MAX_VALUE
        var max = -Float.MAX_VALUE
        for (v in history) {
            for (i in 0 until minOf(v.size, series)) {
                if (v[i] < min) min = v[i]
                if (v[i] > max) max = v[i]
            }
        }
        if (max - min < 1e-6f) {
            min -= 1f
            max += 1f
        }

        val n = history.size
        val span = (max - min).coerceAtLeast(1e-9f)
        for (si in 0 until series) {
            val path = Path()
            var started = false
            var idx = 0
            for (v in history) {
                if (si < v.size) {
                    val x = left + (right - left) * (if (n <= 1) 0f else idx / (n - 1f))
                    val y = bottom - (bottom - top) * ((v[si] - min) / span)
                    if (started) path.lineTo(x, y) else { path.moveTo(x, y); started = true }
                }
                idx++
            }
            linePaint.color = seriesColors[si % seriesColors.size]
            if (started) canvas.drawPath(path, linePaint)
        }

        canvas.drawText(fmt(max), left + dp(2f), top + dp(8f), labelPaint)
        canvas.drawText(fmt(min), left + dp(2f), bottom - dp(2f), labelPaint)
        canvas.drawText("$n pts", right - dp(34f), top + dp(8f), countPaint)
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.3f", v)

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
