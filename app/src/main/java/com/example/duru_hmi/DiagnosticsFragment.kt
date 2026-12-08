package com.example.duru_hmi

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import java.text.SimpleDateFormat
import java.util.*

/**
 * 진단 탭 (새 탭, 장오토에 없음). 로봇 diagnostics(1 Hz) 를 표(항목 | 상태 | 내용)로, 아래에 최근 사건(error_event).
 * 그룹 뜻 (duru_mission/config/diagnostic_analyzers.yaml):
 *  Drive·System = 수동 운전에 필요 (ERROR 면 MANUAL·AUTO → ERROR), Sensors·Perception = 자동주행에만, HMI = 표시만
 * - 연결 전이나 진단이 3 s 넘게 안 오면 마지막(또는 기본) 항목 목록을 그대로 두고 상태만 '연결 안 됨'
 */
class DiagnosticsFragment : Fragment() {

    private lateinit var table: LinearLayout
    private lateinit var events: LinearLayout
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000L) }   // 신선도(3 s) 바뀜을 보이려고
    }

    private val updateListener: (String) -> Unit = { type ->
        if (isAdded && (type == "diagnostics" || type == "error_event" || type == "connection")) render()
    }

    /** 연결 전에 보일 기본 목록 (diagnostic_analyzers.yaml 과 같은 그룹·항목) */
    private val defaultGroups: List<Pair<String, List<String>>> = listOf(
        "Drive" to listOf("pcb_bridge_real: PCB 링크", "pcb_bridge_real: 비상정지", "pcb_bridge_real: 호밍",
            "pcb_bridge_real: 리밋", "pcb_bridge_real: 정지 시퀀스", "pcb_bridge_real: 지령 수신", "drive_mux: 선택기"),
        "Sensors" to listOf("uwb_pcb_real: UWB 수신", "uwb_pcb_real: UWB 보드", "uwb_pcb_real: UWB 거리쌍",
            "uwb_pcb_real: UWB 측위", "imu_real: IMU"),
        "Perception" to listOf("jones_estimator: 추정"),
        "System" to listOf("system_monitor: Pi"),
        "HMI" to listOf("app_bridge: 앱 연결"),
    )

    private val groupTitle = mapOf(
        "Drive" to "구동 (수동 운전 조건)", "Sensors" to "센서 (자동주행 조건)", "Perception" to "추정 (자동주행 조건)",
        "System" to "시스템 (수동 운전 조건)", "HMI" to "앱 (표시만)",
    )

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.fragment_diagnostics, container, false)
        (activity as? MainActivity)?.setupTopBar(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        table = view.findViewById(R.id.diagTable)
        events = view.findViewById(R.id.diagEvents)
        render()
    }

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun levelColor(level: Int): Int = when (level) {
        0 -> Color.parseColor("#2E7D32")
        1 -> Color.parseColor("#F57C00")
        2 -> Color.parseColor("#D32F2F")
        3 -> Color.parseColor("#6A1B9A")      // STALE (노드가 안 보냄)
        else -> Color.parseColor("#9E9E9E")   // 연결 안 됨
    }

    private fun levelText(level: Int): String = if (level < 0) "연결 안 됨" else CommandState.levelName(level)

    private fun cell(s: String, size: Float, color: Int, bold: Boolean = false, weight: Float = 1f, center: Boolean = false) =
        TextView(requireContext()).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            if (center) gravity = Gravity.CENTER
            setPadding(px(8), px(6), px(8), px(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
        }

    private fun addRow(bg: Int, vararg cells: TextView) {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bg)
        }
        cells.forEach { row.addView(it) }
        table.addView(row)
        // 줄 사이 가는 선
        table.addView(View(requireContext()).apply {
            setBackgroundColor(Color.parseColor("#DEE2E6"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })
    }

    private fun render() {
        if (!isAdded || view == null) return
        table.removeAllViews()
        val gray = Color.parseColor("#6C757D")
        val fresh = CommandState.diagnosticsFresh
        val diag = CommandState.lastDiagnostics

        // 그룹 → [(이름, 레벨, 내용)]. 받은 게 없으면 기본 목록
        val groups: List<Triple<String, Int, List<Triple<String, Int, String>>>> =
            if (diag != null && diag.groups.isNotEmpty()) diag.groups.map { (name, g) ->
                Triple(name, g.level, g.items.map { item ->
                    Triple(item.getOrNull(0)?.toString() ?: "?",
                        (item.getOrNull(1) as? Number)?.toInt() ?: 3,
                        item.getOrNull(2)?.toString() ?: "")
                })
            } else defaultGroups.map { (name, items) -> Triple(name, -1, items.map { Triple(it, -1, "") }) }

        addRow(Color.parseColor("#E9ECEF"),
            cell("항목", 13f, Color.BLACK, bold = true, weight = 1.3f),
            cell("상태", 13f, Color.BLACK, bold = true, weight = 0.8f, center = true),
            cell("내용", 13f, Color.BLACK, bold = true, weight = 2f))
        for ((name, level, items) in groups) {
            val lv = if (fresh) level else -1
            addRow(Color.parseColor("#F1F5FA"),
                cell(groupTitle[name] ?: name, 14f, if (fresh) levelColor(lv) else Color.BLACK, bold = true, weight = 1.3f),
                cell(levelText(lv), 13f, levelColor(lv), bold = true, weight = 0.8f, center = true),
                cell("", 13f, gray, weight = 2f))
            for ((itemName, itemLv, msg) in items) {
                val l = if (fresh) itemLv else -1
                // "노드: 항목" → 항목은 굵게, 노드는 작게
                val (node, label) = itemName.split(": ", limit = 2).let { if (it.size == 2) it[0] to it[1] else "" to itemName }
                addRow(Color.WHITE,
                    cell(if (node.isEmpty()) label else "$label\n$node", 13f, Color.BLACK, weight = 1.3f),
                    cell(levelText(l), 13f, levelColor(l), bold = true, weight = 0.8f, center = true),
                    cell(if (fresh) msg else "", 12f, gray, weight = 2f))
            }
        }

        events.removeAllViews()
        val list = CommandState.getEvents()
        if (list.isEmpty()) events.addView(TextView(requireContext()).apply { text = "없음"; textSize = 13f; setTextColor(gray) })
        for (e in list.take(20)) {
            val (label, color) = when (e.event.kind) {
                "link_lost" -> "연결 끊김" to "#F57C00"
                "pause" -> "일시정지" to "#F57C00"
                else -> "에러" to "#D32F2F"
            }
            events.addView(TextView(requireContext()).apply {
                text = "${timeFormat.format(Date(e.timeMs))}  [$label] ${e.event.reason}"
                textSize = 13f
                setTextColor(Color.parseColor(color))
                setPadding(0, px(2), 0, px(2))
            })
        }
    }

    override fun onResume() {
        super.onResume()
        SocketManager.addUpdateListener(updateListener)
        render()
        handler.postDelayed(tick, 1000L)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
        SocketManager.removeUpdateListener(updateListener)
    }
}
