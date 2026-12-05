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

/** 같은 ROS 기준 시각으로 측위·추정과 차량 운동을 비교한다. */
class GraphFragment : Fragment() {

    private val graphs = mutableListOf<LineGraphView>()
    private var currentTimeRangeMs = 30_000L

    private val measured = Color.parseColor("#005EB8")
    private val estimated = Color.parseColor("#A44900")

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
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
        val heightPx = (200 * resources.displayMetrics.density).toInt()
        val margin = (12 * resources.displayMetrics.density).toInt()
        graphs.clear()
        repeat(5) {
            val g = LineGraphView(requireContext())
            g.setBackgroundColor(Color.WHITE)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, heightPx)
            lp.bottomMargin = margin
            box.addView(g, lp)
            graphs.add(g)
        }
        view.findViewById<Button>(R.id.btnRange10).setOnClickListener { currentTimeRangeMs = 10_000L }
        view.findViewById<Button>(R.id.btnRange30).setOnClickListener { currentTimeRangeMs = 30_000L }
        view.findViewById<Button>(R.id.btnRange60).setOnClickListener { currentTimeRangeMs = 60_000L }
    }

    private fun series(
        name: String, color: Int, history: List<CommandState.TelemetryPoint>,
        wrapDegrees: Boolean = false,
        select: (Telemetry) -> Pair<Long, Double?>?
    ): LineGraphView.Series {
        val points = mutableListOf<Pair<Long, Float>>()
        var lastStamp = 0L
        var drawing = false
        for (sample in history) {
            val data = select(sample.tlm)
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
        return LineGraphView.Series(name, color, points, wrapDegrees)
    }

    private fun refresh() {
        if (graphs.size != 5) return
        val history = CommandState.getTelemetryHistory()
        val now = CommandState.graphNowMs()
        fun set(index: Int, title: String, vararg series: LineGraphView.Series) {
            graphs[index].setData(title, series.toList(), currentTimeRangeMs, now)
        }
        fun pose(index: Int, title: String, wrap: Boolean = false,
                 uwb: (UwbTlm) -> Double?, ekf: (LeaderTlm) -> Double?) {
            set(index, title,
                series("UWB 측위", measured, history, wrap) { t ->
                    t.uwb?.takeIf { it.status == 0 }?.let { it.stampNs to uwb(it) }
                },
                series("EKF 추정", estimated, history, wrap) { t ->
                    t.leader?.takeIf { it.status == "OK" }?.let { it.stampNs to ekf(it) }
                })
        }
        pose(0, "상대 위치 X [m]", uwb = { it.dx }, ekf = { it.dx })
        pose(1, "상대 위치 Y [m]", uwb = { it.dy }, ekf = { it.dy })
        pose(2, "상대 헤딩 ψ [°]", true,
            uwb = { it.dpsi?.let(Math::toDegrees) }, ekf = { Math.toDegrees(it.dpsi) })
        set(3, "요레이트 [°/s]",
            series("팔로워 IMU", measured, history) { t ->
                t.follower?.let { it.stampNs to it.omega?.let(Math::toDegrees) }
            },
            series("리더 추정", estimated, history) { t ->
                t.leader?.takeIf { it.status == "OK" }?.let { it.stampNs to Math.toDegrees(it.omega) }
            })
        set(4, "선속도 [m/s]",
            series("팔로워 모델", measured, history) { t ->
                t.follower?.let { it.stampNs to it.v }
            },
            series("리더 추정", estimated, history) { t ->
                t.leader?.takeIf { it.status == "OK" }?.let { it.stampNs to it.v }
            })
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }
}
