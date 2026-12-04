package com.example.duru_hmi

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.fragment.app.Fragment

/**
 * 그래프 탭 (docs/DESIGN.md 5.3). 로봇 telemetry(10 Hz)를 CommandState 가 60 s 보관 → 0.2 s 마다 다시 그린다.
 * [장오토와 다름] 속도 그래프 2개 → 아래 7개 (LineGraphView 하나로 일반화).
 */
class GraphFragment : Fragment() {

    private val graphs = mutableListOf<LineGraphView>()
    private var currentTimeRangeMs = 30_000L

    private val blue = Color.parseColor("#005EB8")
    private val red = Color.parseColor("#D32F2F")
    private val green = Color.parseColor("#2E7D32")
    private val orange = Color.parseColor("#F57C00")
    private val purple = Color.parseColor("#6A1B9A")
    private val gray = Color.parseColor("#757575")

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
        repeat(7) {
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

    private fun series(name: String, color: Int, pts: List<CommandState.TelemetryPoint>, f: (CommandState.TelemetryPoint) -> Double?) =
        LineGraphView.Series(name, color, pts.map { p -> Pair(p.timeMs, f(p)?.toFloat() ?: Float.NaN) })

    private fun refresh() {
        if (graphs.size < 7) return
        val h = CommandState.getTelemetryHistory()
        val r = currentTimeRangeMs
        val dFollow = CommandState.paramSnapshot?.values?.get("d_follow")
        val okLeader: (CommandState.TelemetryPoint) -> com.example.duru_hmi.model.LeaderTlm? = { p -> p.tlm.leader?.takeIf { it.status == "OK" } }

        graphs[0].setData("간격 [m]", listOf(
            series("추정 간격", blue, h) { okLeader(it)?.gap },
            series("목표 d_follow", gray, h) { dFollow }
        ), r)
        graphs[1].setData("상대 자세 [m, °]", listOf(
            series("dx", blue, h) { okLeader(it)?.dx },
            series("dy", green, h) { okLeader(it)?.dy },
            series("Δψ [°]", red, h) { okLeader(it)?.dpsi?.let { v -> Math.toDegrees(v) } }
        ), r)
        graphs[2].setData("앞차 속도 [m/s, °/s]", listOf(
            series("v", blue, h) { okLeader(it)?.v },
            series("ω [°/s]", red, h) { okLeader(it)?.omega?.let { v -> Math.toDegrees(v) } }
        ), r)
        graphs[3].setData("레버 [°, + = 전진]  선회 L=+1 R=−1", listOf(
            series("지령", blue, h) { it.tlm.lever?.cmd },
            series("실제", red, h) { it.tlm.lever?.actual },
            series("선회", gray, h) { when (it.tlm.lever?.turn) { "L" -> 1.0; "R" -> -1.0; "S" -> 0.0; else -> null } }
        ), r)
        val uwbColors = listOf(blue, green, orange, purple)
        graphs[4].setData("UWB 거리 [m] (I1R1, I1R2, I2R1, I2R2)", (0 until 4).map { k ->
            series("r${k + 1}", uwbColors[k], h) { p ->
                val u = p.tlm.uwb
                if (u != null && u.valid.getOrElse(k) { false }) u.r.getOrNull(k) else null
            }
        }, r)
        graphs[5].setData("센서 주기 [Hz]", listOf(
            series("UWB", blue, h) { it.tlm.hz["uwb"] },
            series("IMU", green, h) { it.tlm.hz["imu"] },
            series("PCB", orange, h) { it.tlm.hz["pcb"] },
            series("추정", purple, h) { it.tlm.hz["leader"] },
            series("MPC", red, h) { it.tlm.hz["mpc"] }
        ), r)
        graphs[6].setData("MPC 계산 시간 [ms]", listOf(
            series("계산", red, h) { it.tlm.mpcMs }
        ), r)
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
