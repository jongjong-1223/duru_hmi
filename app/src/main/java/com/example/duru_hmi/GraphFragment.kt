package com.example.duru_hmi

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import com.example.duru_hmi.model.LeaderTlm
import com.example.duru_hmi.model.Telemetry
import com.example.duru_hmi.model.UwbTlm

/**
 * 같은 ROS 기준 시각으로 측위·추정과 차량 운동, MPC 추종을 비교한다.
 * - 측정 = 파랑, 추정 = 빨강. X 상대 위치·선속도는 맨 아래가 0, 나머지는 가운데가 0
 * - 일시정지: 화면만 멈춘다 (기록은 계속 쌓임). 풀면 지금까지의 데이터로 바로 다시 그린다
 * - 연결이 끊기면 기록을 지우지 않는다 → 그래프가 멈춘 채 남는다. '초기화' 로만 지운다
 */
class GraphFragment : Fragment() {

    private val graphs = mutableListOf<LineGraphView>()
    private var currentTimeRangeMs = 30_000L
    private var paused = false
    private lateinit var btnPause: Button

    private val measured = Color.parseColor("#005EB8")
    private val estimated = Color.parseColor("#D32F2F")
    private val third = Color.parseColor("#2E7D32")

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!paused) refresh()
            handler.postDelayed(this, 200L)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.fragment_graph, container, false)
        (activity as? MainActivity)?.setupTopBar(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val box = view.findViewById<LinearLayout>(R.id.graphContainer)
        val heightPx = (220 * resources.displayMetrics.density).toInt()
        val margin = (12 * resources.displayMetrics.density).toInt()
        graphs.clear()
        repeat(GRAPH_COUNT) {
            val g = LineGraphView(requireContext())
            g.setBackgroundColor(Color.WHITE)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, heightPx)
            lp.bottomMargin = margin
            box.addView(g, lp)
            graphs.add(g)
        }
        fun range(ms: Long) { currentTimeRangeMs = ms; refresh() }
        view.findViewById<Button>(R.id.btnRange10).setOnClickListener { range(10_000L) }
        view.findViewById<Button>(R.id.btnRange30).setOnClickListener { range(30_000L) }
        view.findViewById<Button>(R.id.btnRange60).setOnClickListener { range(60_000L) }
        btnPause = view.findViewById(R.id.btnPause)
        btnPause.setOnClickListener {
            paused = !paused
            btnPause.text = if (paused) "▶ 재개" else "⏸ 정지"
            if (!paused) refresh()                 // 멈춘 동안 받은 것까지 바로
        }
        view.findViewById<Button>(R.id.btnClear).setOnClickListener {
            CommandState.clearTelemetryHistory()
            refresh()
        }
        refresh()
    }

    private fun series(
        name: String, color: Int, history: List<CommandState.TelemetryPoint>,
        wrapDegrees: Boolean = false, step: Boolean = false,
        select: (CommandState.TelemetryPoint) -> Pair<Long, Double?>?
    ): LineGraphView.Series {
        val points = mutableListOf<Pair<Long, Float>>()
        var lastStamp = 0L
        var drawing = false
        for (sample in history) {
            val data = select(sample)
            val value = data?.second
            if (data == null || data.first <= 0 || value == null || !value.isFinite()) {
                if (drawing) points.add(sample.timeMs to Float.NaN)
                drawing = false
            } else if (data.first > lastStamp) {
                points.add(data.first / 1_000_000 to value.toFloat())
                lastStamp = data.first
                drawing = true
            }
        }
        return LineGraphView.Series(name, color, points, wrapDegrees, step)
    }

    private fun refresh() {
        if (graphs.size != GRAPH_COUNT || !isAdded) return
        val history = CommandState.getTelemetryHistory()
        val now = CommandState.graphNowMs()
        val zero = LineGraphView.Axis.ZERO_BOTTOM
        val center = LineGraphView.Axis.CENTER
        fun set(index: Int, title: String, axis: LineGraphView.Axis, vararg series: LineGraphView.Series,
                categories: List<Pair<Float, String>>? = null) {
            graphs[index].setData(title, series.toList(), currentTimeRangeMs, now, axis, categories)
        }
        fun pose(index: Int, title: String, axis: LineGraphView.Axis, wrap: Boolean = false,
                 uwb: (UwbTlm) -> Double?, ekf: (LeaderTlm) -> Double?) {
            set(index, title, axis,
                series("UWB 측위", measured, history, wrap) { p ->
                    p.tlm.uwb?.takeIf { it.status == 0 }?.let { it.stampNs to uwb(it) }
                },
                series("EKF 추정", estimated, history, wrap) { p ->
                    p.tlm.leader?.takeIf { it.status == "OK" }?.let { it.stampNs to ekf(it) }
                })
        }
        fun tlm(select: (Telemetry) -> Pair<Long, Double?>?): (CommandState.TelemetryPoint) -> Pair<Long, Double?>? =
            { p -> select(p.tlm) }

        pose(0, "상대 위치 X [m]", zero, uwb = { it.dx }, ekf = { it.dx })
        pose(1, "상대 위치 Y [m]", center, uwb = { it.dy }, ekf = { it.dy })
        pose(2, "상대 헤딩 ψ [°]", center, true,
            uwb = { it.dpsi?.let(Math::toDegrees) }, ekf = { Math.toDegrees(it.dpsi) })
        set(3, "요레이트 [°/s]", center,
            series("팔로워 IMU", measured, history, select = tlm { t ->
                t.follower?.let { it.stampNs to it.omega?.let(Math::toDegrees) }
            }),
            series("리더 추정", estimated, history, select = tlm { t ->
                t.leader?.takeIf { it.status == "OK" }?.let { it.stampNs to Math.toDegrees(it.omega) }
            }))
        set(4, "선속도 [m/s]", zero,
            series("팔로워 모델", measured, history, select = tlm { t ->
                t.follower?.let { it.stampNs to it.v }
            }),
            series("리더 추정", estimated, history, select = tlm { t ->
                t.leader?.takeIf { it.status == "OK" }?.let { it.stampNs to it.v }
            }))
        // 선회 모드 = 브리지로 나가는 지령 (L 좌선회 / S 직진 / R 우선회). 받은 시각 기준
        set(5, "선회 모드 (지령)", center,
            series("선회", measured, history, step = true) { p ->
                val turn = p.tlm.lever?.turn
                val v = when (turn) { "L" -> 1.0; "S" -> 0.0; "R" -> -1.0; else -> null }
                (p.timeMs * 1_000_000L) to v
            },
            categories = listOf(1f to "L", 0f to "S", -1f to "R"))
        set(6, "MPC 추종 오차 [m]", center,
            series("종방향 (+ 뒤처짐)", measured, history, select = tlm { t ->
                t.mpcErr?.let { it.stampNs to it.lon }
            }),
            series("횡방향 (+ 오른쪽)", third, history, select = tlm { t ->
                t.mpcErr?.let { it.stampNs to it.lat }
            }))
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    companion object {
        private const val GRAPH_COUNT = 7
    }
}
