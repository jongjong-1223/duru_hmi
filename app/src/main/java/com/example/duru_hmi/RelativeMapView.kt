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
import kotlin.math.sin

/**
 * 팔로워 원점, +X는 위, +Y는 왼쪽, 양의 헤딩은 반시계 방향.
 * - 차는 사각형 + 중심점. 팔로워 중심을 지나는 x·y 축은 회색 선
 * - 보이는 범위: 앞은 리더 중심까지 (리더가 없으면 목표 위치의 리더 중심), 뒤는 팔로워 뒤끝까지 → 배율을 크게
 * - 글자는 아래 범례만 (상대 위치 숫자·범퍼 목표는 지도 밖 조작 탭 글줄에)
 * - centerFollower = true (위 막대의 큰 지도): 팔로워를 가운데에 두고, 조작 탭 지도와 같은 배율 [px/m] 로 그린다
 *   (조작 탭 지도가 그릴 때마다 sharedScale 에 남김. 아직 없으면 스스로 맞춤)
 * - 선: 리더 궤적 초록 가는 실선, 레퍼런스 주황·팔로워 예측 자주 굵은 실선 (점선 없음)
 */
class RelativeMapView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {
    private data class Pose(val x: Double, val y: Double, val yaw: Double)

    private var geometry = Geometry()
    private var telemetry: Telemetry? = null
    private var targetGap = 1.5
    /** true = 팔로워를 가운데에, 조작 탭 지도와 같은 배율로 (큰 지도 대화상자). */
    var centerFollower = false

    private val dp = resources.displayMetrics.density
    private val followerPaint = line("#374151", 2f)
    private val uwbPaint = line("#005EB8", 2f, floatArrayOf(5f, 3f))
    private val estimatePaint = line("#D32F2F", 2f)
    private val leaderPathPaint = line("#00786F", 2f)
    private val referencePaint = line("#F57C00", 3.5f)      // 주황 굵게 — 초록 리더 궤적과 구별
    private val predictionPaint = line("#C2185B", 3.5f)     // 레퍼런스와 같은 두께
    private val gridPaint = line("#EEF1F4", 0.75f)
    private val axisPaint = line("#9AA0A6", 1.25f)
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

    private fun dotPaint(of: Paint) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = of.color
        style = Paint.Style.FILL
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

        // 범례 (아래 한두 줄) — 먼저 높이를 정한다
        val legend = buildList {
            if (measurement != null) add("UWB 측위" to uwbPaint)
            if (estimate != null) add("EKF 추정" to estimatePaint)
            for ((label, points, paint) in pathLayers) {
                if (!points.isNullOrEmpty()) add(label to paint)
            }
        }
        val w = width.toFloat()
        val h = height.toFloat()
        var legendRows = 1
        run {
            var x = 8 * dp
            for ((label, _) in legend) {
                val itemWidth = 20 * dp + textPaint.measureText(label)
                if (x + itemWidth >= w && x > 8 * dp) { legendRows++; x = 8 * dp }
                x += itemWidth
            }
        }
        val legendH = (6 + 15 * legendRows) * dp

        // 보이는 범위 [m]: 앞 = 리더 중심 (없으면 목표 위치), 뒤 = 팔로워 뒤끝, 옆 = 차·경로가 들어가게
        val followerHalf = geometry.follower.lengthM / 2
        val targetCenter = followerHalf + targetGap + geometry.carrier.lengthM / 2
        val leaders = listOfNotNull(estimate, measurement)
        var forward = (if (leaders.isEmpty()) targetCenter else leaders.maxOf { it.x }) + 0.25
        var lateral = maxOf(geometry.follower.widthM, geometry.carrier.widthM) / 2 + 0.3
        val rear = followerHalf + 0.2
        for (pose in leaders) lateral = maxOf(lateral, abs(pose.y) + 0.3)
        for ((_, points, _) in pathLayers) {
            for (point in points.orEmpty()) {
                val x = point.getOrNull(0) ?: continue
                val y = point.getOrNull(1) ?: continue
                if (!x.isFinite() || !y.isFinite() || x > forward) continue
                lateral = maxOf(lateral, abs(y) + 0.2)
            }
        }
        forward = maxOf(forward, 1.0)

        val mapH = h - legendH
        val fit = minOf(mapH / (forward + rear), (w / 2 - 4 * dp) / lateral).toFloat()
        val scale = if (centerFollower) sharedScale.takeIf { it > 0f } ?: fit / 2 else fit
        if (scale <= 0) return
        if (!centerFollower) sharedScale = scale
        val ox = w / 2
        val oy = if (centerFollower) mapH / 2 else (mapH - rear * scale).toFloat()
        fun sx(y: Double) = ox - (y * scale).toFloat()
        fun sy(x: Double) = oy - (x * scale).toFloat()

        canvas.save()
        canvas.clipRect(0f, 0f, w, mapH)
        // 격자 (0.5 m 또는 1 m) + 팔로워 중심 축
        val gridStep = if (scale > 60 * dp) 0.5 else 1.0
        val rows = (mapH / scale / gridStep).toInt() + 2
        for (i in -rows..rows) canvas.drawLine(0f, sy(i * gridStep), w, sy(i * gridStep), gridPaint)
        val cols = (w / scale / 2 / gridStep).toInt() + 2
        for (i in -cols..cols) canvas.drawLine(sx(i * gridStep), 0f, sx(i * gridStep), mapH, gridPaint)
        canvas.drawLine(sx(0.0), 0f, sx(0.0), mapH, axisPaint)       // x 축 (앞)
        canvas.drawLine(0f, sy(0.0), w, sy(0.0), axisPaint)          // y 축 (왼쪽)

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
            canvas.drawCircle(sx(pose.y), sy(pose.x), 4 * dp, dotPaint(paint))   // 중심점
        }
        body(Pose(0.0, 0.0, 0.0), geometry.follower.lengthM, geometry.follower.widthM, followerPaint)
        measurement?.let { body(it, geometry.carrier.lengthM, geometry.carrier.widthM, uwbPaint) }
        estimate?.let { body(it, geometry.carrier.lengthM, geometry.carrier.widthM, estimatePaint) }
        canvas.restore()

        if (legend.isEmpty()) {
            canvas.drawText("앞차 위치 대기", 8 * dp, h - 6 * dp, textPaint)
        } else {
            var x = 8 * dp
            var y = mapH + 15 * dp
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

    companion object {
        /** 조작 탭 지도의 마지막 배율 [px/m]. 큰 지도가 같은 배율로 그리려고 쓴다. */
        @Volatile var sharedScale = 0f
    }
}
