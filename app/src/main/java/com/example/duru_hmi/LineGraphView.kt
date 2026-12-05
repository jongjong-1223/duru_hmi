package com.example.duru_hmi

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/**
 * 여러 선을 그리는 시간 그래프 (장오토 VelocityGraphView 를 일반화, docs/DESIGN.md 5.3).
 * 오른쪽 끝 = 지금, 왼쪽 = rangeMs 전. 세로 축은 보이는 값으로 자동 맞춤 (0 포함).
 */
class LineGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    /** points = (시각 ms, 값). 값이 NaN 이면 선을 끊는다. */
    data class Series(val name: String, val color: Int, val points: List<Pair<Long, Float>>,
                      val wrapDegrees: Boolean = false)

    private var title = ""
    private var series: List<Series> = emptyList()
    private var timeRangeMs = 30_000L
    private var nowMs = 0L

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DEE2E6")
        strokeWidth = 2f
    }
    private val zeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ADB5BD")
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#495057")
        textSize = 32f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ADB5BD")
        textSize = 26f
    }
    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 26f
    }

    fun setData(title: String, series: List<Series>, rangeMs: Long, nowMs: Long) {
        this.title = title
        this.series = series
        this.timeRangeMs = rangeMs
        this.nowMs = nowMs
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val padLeft = 110f
        val padRight = 30f
        val padTop = 80f
        val padBottom = 50f
        val graphW = w - padLeft - padRight
        val graphH = h - padTop - padBottom
        canvas.drawText(title, padLeft, 34f, textPaint)

        // 범례
        var lx = padLeft
        for (s in series) {
            legendPaint.color = s.color
            canvas.drawText("■ ${s.name}", lx, 66f, legendPaint)
            lx += legendPaint.measureText("■ ${s.name}") + 24f
        }

        val visible = series.map { s -> s.points.filter { nowMs - it.first in 0..timeRangeMs && it.second.isFinite() } }
        val all = visible.flatten().map { it.second }
        if (all.isEmpty()) {
            canvas.drawText("데이터 없음", padLeft, padTop + graphH / 2f, tickPaint)
            return
        }
        var lo = minOf(0f, all.minOrNull() ?: 0f)
        var hi = maxOf(0f, all.maxOrNull() ?: 0f)
        if (hi - lo < 1e-3f) { hi += 1f; lo -= 1f }
        val margin = (hi - lo) * 0.1f
        hi += margin; lo -= if (lo < 0f) margin else 0f
        val span = max(hi - lo, 1e-3f)
        fun yOf(v: Float) = padTop + (hi - v) / span * graphH

        // 격자 (시간 5칸, 값 4칸)
        val tDiv = 5
        for (i in 0..tDiv) {
            val x = padLeft + i.toFloat() / tDiv * graphW
            canvas.drawLine(x, padTop, x, padTop + graphH, gridPaint)
            val sec = (timeRangeMs / 1000f) * (1f - i.toFloat() / tDiv)
            canvas.drawText("-%.0fs".format(sec), x - 24f, h - 12f, tickPaint)
        }
        val vDiv = 4
        for (i in 0..vDiv) {
            val v = lo + span * i / vDiv
            val y = yOf(v)
            canvas.drawLine(padLeft, y, padLeft + graphW, y, gridPaint)
            val label = if (abs(span) < 10f) "%.2f".format(v) else "%.0f".format(v)
            canvas.drawText(label, 8f, y + 9f, tickPaint)
        }
        if (lo < 0f && hi > 0f) canvas.drawLine(padLeft, yOf(0f), padLeft + graphW, yOf(0f), zeroPaint)

        // 선
        series.forEachIndexed { k, s ->
            linePaint.color = s.color
            val path = Path()
            var started = false
            var lastT = Long.MIN_VALUE
            var lastV = 0f
            for ((t, v) in s.points) {
                if (nowMs - t !in 0..timeRangeMs) continue
                if (v.isNaN()) { started = false; continue }
                val x = padLeft + graphW - (nowMs - t).toFloat() / timeRangeMs * graphW
                val y = yOf(v)
                // 1 s 넘게 비면 끊는다 (연결 끊김)
                if (!started || t - lastT > 1000L || (s.wrapDegrees && abs(v - lastV) > 180f)) {
                    path.moveTo(x, y)
                } else {
                    path.lineTo(x, y)
                }
                started = true
                lastT = t
                lastV = v
            }
            if (visible[k].isNotEmpty()) canvas.drawPath(path, linePaint)
        }
    }
}
