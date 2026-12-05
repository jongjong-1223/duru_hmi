package com.example.duru_hmi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.example.duru_hmi.model.Geometry
import com.example.duru_hmi.model.Telemetry
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** 팔로워 원점, +X는 위, +Y는 왼쪽, 양의 헤딩은 반시계 방향. */
class RelativeMapView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {
    private data class Pose(val x: Double, val y: Double, val yaw: Double)

    private var geometry = Geometry()
    private var telemetry: Telemetry? = null
    private var targetGap = 1.5
    var viewRangeM = 8f

    private val dp = resources.displayMetrics.density
    private val followerPaint = line("#374151", 2f)
    private val uwbPaint = line("#005EB8", 2f, floatArrayOf(5f, 3f))
    private val estimatePaint = line("#A44900", 2f)
    private val leaderPathPaint = line("#00786F", 2f)
    private val referencePaint = line("#7C3AED", 2f, floatArrayOf(5f, 3f))
    private val predictionPaint = line("#C2185B", 2.5f)
    private val gridPaint = line("#E4E8EC", 0.75f)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#263442")
        textSize = 12 * dp
    }

    private fun line(colorName: String, stroke: Float, dash: FloatArray? = null) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(colorName)
            style = Paint.Style.STROKE
            strokeWidth = stroke * dp
            strokeJoin = Paint.Join.ROUND
            if (dash != null) pathEffect = DashPathEffect(dash.map { it * dp }.toFloatArray(), 0f)
        }

    fun setGeometry(value: Geometry?) {
        geometry = value ?: Geometry()
        invalidate()
    }

    fun setTargetGap(value: Double?) {
        targetGap = value ?: 1.5
        invalidate()
    }

    fun setTelemetry(value: Telemetry?) {
        telemetry = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val measurement = telemetry?.uwb?.takeIf { it.status == 0 }?.let { u ->
            val x = u.dx
            val y = u.dy
            val yaw = u.dpsi
            if (x != null && y != null && yaw != null && x.isFinite() && y.isFinite() && yaw.isFinite()) {
                Pose(x, y, yaw)
            } else null
        }
        val estimate = telemetry?.leader
            ?.takeIf { it.status == "OK" && it.dx.isFinite() && it.dy.isFinite() && it.dpsi.isFinite() }
            ?.let { Pose(it.dx, it.dy, it.dpsi) }
        val paths = telemetry?.paths?.takeIf { it.frameId == "base_link" }
        val pathLayers = listOf(
            Triple("리더 궤적", paths?.leaderPath, leaderPathPaint),
            Triple("레퍼런스", paths?.reference, referencePaint),
            Triple("팔로워 예측", paths?.predictedPath, predictionPaint)
        )
        val leaderRadius = hypot(geometry.carrier.lengthM, geometry.carrier.widthM) / 2
        var forward = (viewRangeM * 0.70).toDouble()
        var lateral = 3.0
        var rear = geometry.follower.lengthM / 2 + 0.3
        for (pose in listOfNotNull(measurement, estimate)) {
            forward = maxOf(forward, pose.x + leaderRadius + 0.5)
            lateral = maxOf(lateral, abs(pose.y) + leaderRadius + 0.5)
        }
        for ((_, points, _) in pathLayers) {
            for (point in points.orEmpty()) {
                val x = point.getOrNull(0) ?: continue
                val y = point.getOrNull(1) ?: continue
                if (!x.isFinite() || !y.isFinite()) continue
                forward = maxOf(forward, x + 0.3)
                lateral = maxOf(lateral, abs(y) + 0.3)
                rear = maxOf(rear, -x + 0.3)
            }
        }

        val w = width.toFloat()
        val h = height.toFloat()
        val ox = w / 2
        val oy = h * 0.75f
        val labelHeight = (if (estimate != null) 62 else if (measurement != null) 46 else 28) * dp
        val scale = minOf((oy - labelHeight) / forward, (ox - 6 * dp) / lateral,
            (h - oy - 30 * dp) / rear)
        if (scale <= 0) return
        fun sx(y: Double) = ox - (y * scale).toFloat()
        fun sy(x: Double) = oy - (x * scale).toFloat()

        val gridStep = maxOf(1, (16 * dp / scale).toInt()).toDouble()
        val rows = (h / scale / gridStep).toInt()
        for (x in -rows..rows) {
            canvas.drawLine(0f, sy(x * gridStep), w, sy(x * gridStep), gridPaint)
        }
        val side = (w / scale / 2 / gridStep).toInt()
        for (y in -side..side) {
            canvas.drawLine(sx(y * gridStep), 0f, sx(y * gridStep), h, gridPaint)
        }

        for ((_, points, paint) in pathLayers) {
            val path = Path()
            var started = false
            for (point in points.orEmpty()) {
                val x = point.getOrNull(0)
                val y = point.getOrNull(1)
                if (x == null || y == null || !x.isFinite() || !y.isFinite()) {
                    started = false
                } else {
                    if (started) path.lineTo(sx(y), sy(x)) else path.moveTo(sx(y), sy(x))
                    started = true
                }
            }
            canvas.drawPath(path, paint)
        }

        fun body(pose: Pose, length: Double, width: Double, paint: Paint) {
            val c = cos(pose.yaw)
            val s = sin(pose.yaw)
            fun screen(x: Double, y: Double) = Pair(
                sx(pose.y + x * s + y * c), sy(pose.x + x * c - y * s)
            )
            val l = length / 2
            val b = width / 2
            val corners = listOf(screen(l, b), screen(l, -b), screen(-l, -b), screen(-l, b))
            val path = Path()
            corners.forEachIndexed { index, (x, y) ->
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            canvas.drawPath(path, paint)
            val (frontX, frontY) = screen(l, 0.0)
            canvas.drawLine(sx(pose.y), sy(pose.x), frontX, frontY, paint)
        }
        body(Pose(0.0, 0.0, 0.0), geometry.follower.lengthM, geometry.follower.widthM, followerPaint)
        measurement?.let { body(it, geometry.carrier.lengthM, geometry.carrier.widthM, uwbPaint) }
        estimate?.let { body(it, geometry.carrier.lengthM, geometry.carrier.widthM, estimatePaint) }

        canvas.drawText("팔로워 기준 · 범퍼 목표 %.2f m".format(targetGap), 8 * dp, 16 * dp, textPaint)
        for ((index, item) in listOfNotNull(measurement?.let { "UWB" to it },
            estimate?.let { "EKF" to it }).withIndex()) {
            val (label, pose) = item
            canvas.drawText("%s  X %.2f m  Y %.2f m  ψ %.1f°".format(label, pose.x, pose.y,
                Math.toDegrees(pose.yaw)), 8 * dp, (32 + 16 * index) * dp, textPaint)
        }
        val legend = buildList {
            if (measurement != null) add("UWB 측위" to uwbPaint)
            if (estimate != null) add("EKF 추정" to estimatePaint)
            for ((label, points, paint) in pathLayers) {
                if (!points.isNullOrEmpty()) add(label to paint)
            }
        }
        if (legend.isEmpty()) {
            canvas.drawText("앞차 위치 대기", 8 * dp, h - 8 * dp, textPaint)
        } else {
            var x = 8 * dp
            var y = h - (if (legend.size > 3) 23 else 8) * dp
            for ((label, paint) in legend) {
                val itemWidth = 20 * dp + textPaint.measureText(label)
                if (x + itemWidth >= w && x > 8 * dp) {
                    x = 8 * dp
                    y += 15 * dp
                }
                canvas.drawLine(x, y - 4 * dp, x + 12 * dp, y - 4 * dp, paint)
                canvas.drawText(label, x + 15 * dp, y, textPaint)
                x += itemWidth
            }
        }
    }
}
