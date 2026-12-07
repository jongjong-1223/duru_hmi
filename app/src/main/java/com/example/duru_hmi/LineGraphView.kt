package com.example.duru_hmi

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 여러 선을 그리는 시간 그래프 (장오토 VelocityGraphView 를 일반화, docs/DESIGN.md 5.3).
 * 오른쪽 끝 = 지금, 왼쪽 = rangeMs 전.
 * - 세로 축: ZERO_BOTTOM = 맨 아래가 0 (0 아래 값은 잘림), CENTER = 가운데가 0 (위아래 대칭)
 *   눈금은 0 을 꼭 넣고 같은 간격 (CENTER 는 위아래 대칭). 범위는 보이는 값에 맞춰 '보기 좋은' 간격으로
 * - 데이터가 없어도 축·격자·범례는 그린다 (선만 없음)
 * - categories 가 있으면 범위를 고정하고 그 눈금에 글자를 쓴다 (선회 모드 L/S/R)
 */
class LineGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class Axis { ZERO_BOTTOM, CENTER }

    /** points = (시각 ms, 값). 값이 NaN 이면 선을 끊는다. step = 계단 모양 (값이 바뀌는 순간 수직). */
    data class Series(val name: String, val color: Int, val points: List<Pair<Long, Float>>,
                      val wrapDegrees: Boolean = false, val step: Boolean = false)

    private var title = ""
    private var series: List<Series> = emptyList()
    private var timeRangeMs = 30_000L
    private var nowMs = 0L
    private var axis = Axis.CENTER
    private var categories: List<Pair<Float, String>>? = null

    private val dp = resources.displayMetrics.density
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
        color = Color.parseColor("#868E96")
        strokeWidth = 3f
    }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ADB5BD")
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#495057")
        textSize = 32f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#868E96")
        textSize = 39f                      // 26 × 1.5
    }
    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 39f                      // 26 × 1.5
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ADB5BD")
        textSize = 36f
        textAlign = Paint.Align.CENTER
    }

    fun setData(title: String, series: List<Series>, rangeMs: Long, nowMs: Long,
                axis: Axis = Axis.CENTER, categories: List<Pair<Float, String>>? = null) {
        this.title = title
        this.series = series
        this.timeRangeMs = rangeMs
        this.nowMs = nowMs
        this.axis = axis
        this.categories = categories
        invalidate()
    }

    /** 1·2·5 × 10^n 중 raw 이상인 가장 작은 값. */
    private fun niceStep(raw: Float): Float {
        if (raw <= 0f || !raw.isFinite()) return 1f
        val p = 10.0.pow(floor(log10(raw.toDouble()))).toFloat()
        val m = raw / p
        return p * when { m <= 1f -> 1f; m <= 2f -> 2f; m <= 5f -> 5f; else -> 10f }
    }

    private fun fmtTick(v: Float, step: Float): String {
        val decimals = when { step >= 1f -> 0; step >= 0.1f -> 1; step >= 0.01f -> 2; else -> 3 }
        val s = "%.${decimals}f".format(v)
        return if (s.trimStart('-').all { it == '0' || it == '.' }) "0" else s
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val padLeft = 140f
        val padRight = 30f
        val padTop = 100f
        val padBottom = 56f
        val graphW = w - padLeft - padRight
        val graphH = h - padTop - padBottom
        if (graphW <= 0f || graphH <= 0f) return
        canvas.drawText(title, padLeft, 34f, textPaint)

        // 범례 (데이터가 없어도)
        var lx = padLeft
        for (s in series) {
            legendPaint.color = s.color
            canvas.drawText("■ ${s.name}", lx, 82f, legendPaint)
            lx += legendPaint.measureText("■ ${s.name}") + 30f
        }

        val visible = series.map { s -> s.points.filter { nowMs - it.first in 0..timeRangeMs && it.second.isFinite() } }
        val all = visible.flatten().map { it.second }

        // 세로 범위와 눈금 (0 을 꼭 포함, 같은 간격)
        val cats = categories
        val ticks: List<Float>
        val lo: Float
        val hi: Float
        var step = 1f
        if (cats != null) {
            val vs = cats.map { it.first }
            val pad = 0.5f
            lo = (vs.minOrNull() ?: -1f) - pad
            hi = (vs.maxOrNull() ?: 1f) + pad
            ticks = vs
        } else {
            val peak = when (axis) {
                Axis.ZERO_BOTTOM -> all.maxOrNull()?.coerceAtLeast(0f) ?: 0f
                Axis.CENTER -> all.maxOfOrNull { abs(it) } ?: 0f
            }
            val n = 2                                    // 0 에서 한쪽으로 눈금 2칸
            step = niceStep(max(peak * 1.1f, 1e-3f) / n)
            if (all.isEmpty()) step = 1f
            val top = step * max(n.toFloat(), ceil(peak * 1.1f / step))
            hi = top
            lo = if (axis == Axis.ZERO_BOTTOM) 0f else -top
            val k = (top / step).roundToInt()
            ticks = if (axis == Axis.ZERO_BOTTOM) (0..k).map { it * step } else (-k..k).map { it * step }
        }
        val span = max(hi - lo, 1e-6f)
        fun yOf(v: Float) = padTop + (hi - v) / span * graphH

        // 격자 (시간 5칸) + 값 눈금
        val tDiv = 5
        tickPaint.textAlign = Paint.Align.CENTER
        for (i in 0..tDiv) {
            val x = padLeft + i.toFloat() / tDiv * graphW
            canvas.drawLine(x, padTop, x, padTop + graphH, gridPaint)
            val sec = (timeRangeMs / 1000f) * (1f - i.toFloat() / tDiv)
            canvas.drawText(if (sec < 0.5f) "0s" else "-%.0fs".format(sec), x, h - 10f, tickPaint)
        }
        tickPaint.textAlign = Paint.Align.RIGHT
        for (v in ticks) {
            val y = yOf(v)
            canvas.drawLine(padLeft, y, padLeft + graphW, y, if (abs(v) < 1e-6f) zeroPaint else gridPaint)
            val label = cats?.firstOrNull { it.first == v }?.second ?: fmtTick(v, step)
            canvas.drawText(label, padLeft - 12f, y + 13f, tickPaint)
        }
        canvas.drawRect(padLeft, padTop, padLeft + graphW, padTop + graphH, framePaint)
        if (all.isEmpty()) {
            canvas.drawText("데이터 없음", padLeft + graphW / 2f, padTop + graphH / 2f - 12f, emptyPaint)
        }

        // 선 (그래프 칸 밖은 잘라냄 — ZERO_BOTTOM 의 음수 등)
        canvas.save()
        canvas.clipRect(padLeft, padTop, padLeft + graphW, padTop + graphH)
        series.forEachIndexed { k, s ->
            if (visible[k].isEmpty()) return@forEachIndexed
            linePaint.color = s.color
            val path = Path()
            var started = false
            var lastT = Long.MIN_VALUE
            var lastV = 0f
            var lastY = 0f
            for ((t, v) in s.points) {
                if (nowMs - t !in 0..timeRangeMs) continue
                if (v.isNaN()) { started = false; continue }
                val x = padLeft + graphW - (nowMs - t).toFloat() / timeRangeMs * graphW
                val y = yOf(v)
                // 1 s 넘게 비면 끊는다 (연결 끊김)
                if (!started || t - lastT > 1000L || (s.wrapDegrees && abs(v - lastV) > 180f)) {
                    path.moveTo(x, y)
                } else {
                    if (s.step) path.lineTo(x, lastY)
                    path.lineTo(x, y)
                }
                started = true
                lastT = t
                lastV = v
                lastY = y
            }
            canvas.drawPath(path, linePaint)
        }
        canvas.restore()
    }
}
