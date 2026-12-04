package com.example.duru_hmi

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import com.example.duru_hmi.model.Geometry
import com.example.duru_hmi.model.LeaderTlm
import com.example.duru_hmi.model.UwbTlm
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 상대 위치 지도 (docs/DESIGN.md 5.2) — 뒷차 회전중심이 원점, x 앞 = 화면 위, y 왼쪽 = 화면 왼쪽.
 * [장오토와 다름] 장오토 MapView 는 전역 지도(경계·장애물·ㄹ자 경로)라 두루에 맞지 않아 새로 만들었다. 그리는 방식(Paint, 격자)은 따랐다.
 *
 * 그리는 것: 1 m 격자, 뒷차 차체·앵커 R1 R2, 앞차 차체(dx, dy, Δψ)·태그 I1 I2, UWB 거리 4개(무효는 회색),
 * 목표 간격 원(d_follow), 정지 기준선(close_gap), 최근 10 s 앞차 자취. 추정이 OK 가 아니면 앞차를 흐리게 + 상태 글자.
 */
class RelativeMapView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var geometry = Geometry()
    private var leader: LeaderTlm? = null
    private var uwb: UwbTlm? = null
    private var trail: List<Pair<Double, Double>> = emptyList()
    private var dFollow = 3.8          // [m] mpc_node d_follow (param_snapshot 에 있으면 그 값)
    private var closeGap = 2.9         // [m] mpc_node close_gap

    /** 화면에 보일 앞뒤 거리 [m] (원점 아래 여유 포함) */
    var viewRangeM = 8.0f

    private var scale = 1f             // [px/m]
    private var ox = 0f                // 원점 화면 좌표
    private var oy = 0f

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E9ECEF"); style = Paint.Style.STROKE; strokeWidth = 1f
    }
    private val followerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#005EB8"); style = Paint.Style.STROKE; strokeWidth = 5f
    }
    private val leaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E7D32"); style = Paint.Style.STROKE; strokeWidth = 5f
    }
    private val anchorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#005EB8"); style = Paint.Style.FILL
    }
    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2E7D32"); style = Paint.Style.FILL
    }
    private val uwbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F57C00"); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val uwbInvalidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BDBDBD"); style = Paint.Style.STROKE; strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#90CAF9"); style = Paint.Style.STROKE; strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val stopLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D32F2F"); style = Paint.Style.STROKE; strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#802E7D32"); style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#495057"); textSize = 30f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#495057"); textSize = 26f
    }
    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D32F2F"); textSize = 40f; typeface = Typeface.DEFAULT_BOLD
    }

    fun setGeometry(g: Geometry?) {
        if (g != null) geometry = g
        invalidate()
    }

    fun setTargets(dFollow: Double?, closeGap: Double?) {
        dFollow?.let { this.dFollow = it }
        closeGap?.let { this.closeGap = it }
        invalidate()
    }

    fun setData(leader: LeaderTlm?, uwb: UwbTlm?, trail: List<Pair<Double, Double>>) {
        this.leader = leader
        this.uwb = uwb
        this.trail = trail
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 원점은 아래쪽 1/4 지점 (앞차가 위에 오도록). 세로로 viewRangeM, 가로로 6 m 이상 보이게
        scale = min(h / viewRangeM, w / 6f)
        ox = w / 2f
        oy = h - (h * 0.25f)
    }

    /** 뒷차 기준 (x 앞, y 왼쪽) [m] → 화면 좌표 */
    private fun sx(y: Double) = ox - (y * scale).toFloat()
    private fun sy(x: Double) = oy - (x * scale).toFloat()

    /** 앞차 기준 점 → 뒷차 기준 */
    private fun leaderToFollower(l: LeaderTlm, px: Double, py: Double): Pair<Double, Double> {
        val c = cos(l.dpsi); val s = sin(l.dpsi)
        return Pair(l.dx + px * c - py * s, l.dy + px * s + py * c)
    }

    private fun drawBody(canvas: Canvas, corners: List<Pair<Double, Double>>, paint: Paint) {
        val p = Path()
        corners.forEachIndexed { i, (x, y) -> if (i == 0) p.moveTo(sx(y), sy(x)) else p.lineTo(sx(y), sy(x)) }
        p.close()
        canvas.drawPath(p, paint)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (scale <= 0f) return
        val w = width.toFloat(); val h = height.toFloat()

        // 1 m 격자
        val xMax = ((oy / scale).toInt() + 1)
        val xMin = -(((h - oy) / scale).toInt() + 1)
        for (x in xMin..xMax) canvas.drawLine(0f, sy(x.toDouble()), w, sy(x.toDouble()), gridPaint)
        val yHalf = ((w / 2f) / scale).toInt() + 1
        for (y in -yHalf..yHalf) canvas.drawLine(sx(y.toDouble()), 0f, sx(y.toDouble()), h, gridPaint)

        // 목표 간격 원, 정지 기준선
        canvas.drawCircle(ox, oy, (dFollow * scale).toFloat(), targetPaint)
        canvas.drawLine(0f, sy(closeGap), w, sy(closeGap), stopLinePaint)
        canvas.drawText("정지 ${"%.1f".format(closeGap)} m", 8f, sy(closeGap) - 8f, labelPaint)

        // 뒷차
        val f = geometry.follower
        val fl = f.lengthM / 2; val fw = f.widthM / 2
        drawBody(canvas, listOf(Pair(fl, fw), Pair(fl, -fw), Pair(-fl, -fw), Pair(-fl, fw)), followerPaint)
        canvas.drawLine(ox, oy, ox, sy(fl * 0.6), followerPaint)      // 앞 방향 표시
        val r1 = Pair(f.anchorR1.getOrElse(0) { 1.15 }, f.anchorR1.getOrElse(1) { 0.55 })
        val r2 = Pair(f.anchorR2.getOrElse(0) { 1.15 }, f.anchorR2.getOrElse(1) { -0.55 })
        for ((name, a) in listOf("R1" to r1, "R2" to r2)) {
            canvas.drawCircle(sx(a.second), sy(a.first), 9f, anchorPaint)
            canvas.drawText(name, sx(a.second) + 12f, sy(a.first) + 28f, labelPaint)
        }

        // 자취
        for ((x, y) in trail) canvas.drawCircle(sx(y), sy(x), 4f, trailPaint)

        val l = leader ?: run {
            canvas.drawText("앞차 추정 없음", 16f, 44f, statusPaint)
            return
        }
        val ok = l.status == "OK"
        val alpha = if (ok) 255 else 90
        leaderPaint.alpha = alpha; tagPaint.alpha = alpha

        // 앞차 차체·태그 (앞차 기준 장착 위치 → 뒷차 기준)
        val c = geometry.carrier
        val cl = c.lengthM / 2; val cw = f.widthM / 2          // 앞차 폭은 뒷차와 같다고 본다 (vehicle_geometry.yaml)
        drawBody(canvas, listOf(Pair(cl, cw), Pair(cl, -cw), Pair(-cl, -cw), Pair(-cl, cw)).map { leaderToFollower(l, it.first, it.second) }, leaderPaint)
        val lc = leaderToFollower(l, 0.0, 0.0)
        val lf = leaderToFollower(l, cl * 0.6, 0.0)
        canvas.drawLine(sx(lc.second), sy(lc.first), sx(lf.second), sy(lf.first), leaderPaint)
        val i1 = leaderToFollower(l, c.tagI1.getOrElse(0) { -1.15 }, c.tagI1.getOrElse(1) { 0.55 })
        val i2 = leaderToFollower(l, c.tagI2.getOrElse(0) { -1.15 }, c.tagI2.getOrElse(1) { -0.55 })
        for ((name, t) in listOf("I1" to i1, "I2" to i2)) {
            canvas.drawCircle(sx(t.second), sy(t.first), 9f, tagPaint)
            canvas.drawText(name, sx(t.second) + 12f, sy(t.first) - 12f, labelPaint)
        }

        // UWB 거리 4개 (I1-R1, I1-R2, I2-R1, I2-R2)
        uwb?.let { u ->
            val pairs = listOf(i1 to r1, i1 to r2, i2 to r1, i2 to r2)
            pairs.forEachIndexed { k, (t, a) ->
                val valid = u.valid.getOrElse(k) { false }
                val x1 = sx(t.second); val y1 = sy(t.first); val x2 = sx(a.second); val y2 = sy(a.first)
                canvas.drawLine(x1, y1, x2, y2, if (valid) uwbPaint else uwbInvalidPaint)
                u.r.getOrNull(k)?.let { r ->
                    val mx = x1 + (x2 - x1) * (0.35f + 0.1f * k); val my = y1 + (y2 - y1) * (0.35f + 0.1f * k)
                    canvas.drawText("%.2f".format(r), mx + 6f, my, labelPaint)
                }
            }
        }

        // 글자: 간격, 상태
        canvas.drawText("간격 %.2f m  (목표 %.1f)".format(l.gap, dFollow), 16f, 44f, textPaint)
        canvas.drawText("dx %.2f  dy %.2f  Δψ %.1f°".format(l.dx, l.dy, Math.toDegrees(l.dpsi)), 16f, 80f, textPaint)
        if (!ok) canvas.drawText("추정: ${l.status}", 16f, 126f, statusPaint)
        leaderPaint.alpha = 255; tagPaint.alpha = 255
    }
}
