package com.example.duru_hmi

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import java.text.SimpleDateFormat
import java.util.*

/**
 * 진단 탭 (새 탭, 장오토에 없음). 로봇 diagnostics(1 Hz) 의 그룹·항목과 최근 사건(error_event)을 보인다.
 * 그룹 뜻 (duru_mission/config/diagnostic_analyzers.yaml):
 *  Drive·System = 수동 운전에 필요 (ERROR 면 MANUAL·AUTO → ERROR), Sensors·Perception = 자동에만, HMI = 표시만
 *  (MPC 진단 그룹은 2026-12-06 없앰 — MPC 노드 유무는 상태머신이 직접 본다)
 */
class DiagnosticsFragment : Fragment() {

    private lateinit var container: LinearLayout
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val updateListener: (String) -> Unit = { type ->
        if (isAdded && (type == "diagnostics" || type == "error_event" || type == "connection")) render()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.fragment_diagnostics, container, false)
        (activity as? MainActivity)?.setupTopBar(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        container = view.findViewById(R.id.diagContainer)
        render()
    }

    private fun levelColor(level: Int): Int = when (level) {
        0 -> Color.parseColor("#2E7D32")
        1 -> Color.parseColor("#F57C00")
        2 -> Color.parseColor("#D32F2F")
        else -> Color.parseColor("#6A1B9A")      // STALE (노드가 안 보냄)
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, padTop: Int = 0): TextView =
        TextView(requireContext()).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, padTop, 0, 2)
        }

    private fun render() {
        if (!isAdded) return
        container.removeAllViews()
        val gray = Color.parseColor("#6C757D")
        val diag = CommandState.lastDiagnostics
        if (!CommandState.connected) container.addView(text("로봇에 연결되어 있지 않음", 14f, gray))
        if (diag == null || diag.groups.isEmpty()) {
            container.addView(text("진단 없음 (로봇이 use_mission:=true 로 떠 있어야 옴)", 14f, gray))
        } else {
            for ((name, g) in diag.groups) {
                container.addView(text("● $name  ${CommandState.levelName(g.level)}", 17f, levelColor(g.level), bold = true, padTop = 14))
                for (item in g.items) {
                    val itemName = item.getOrNull(0)?.toString() ?: "?"
                    val lv = (item.getOrNull(1) as? Number)?.toInt() ?: 3
                    val msg = item.getOrNull(2)?.toString() ?: ""
                    container.addView(text("    $itemName — ${CommandState.levelName(lv)}  $msg", 13f, levelColor(lv)))
                }
            }
        }

        container.addView(text("최근 사건", 17f, Color.BLACK, bold = true, padTop = 24))
        val events = CommandState.getEvents()
        if (events.isEmpty()) container.addView(text("없음", 13f, gray))
        for (e in events.take(20)) {
            val kind = if (e.event.kind == "link_lost") "연결 끊김" else "에러"
            container.addView(text("${timeFormat.format(Date(e.timeMs))}  [$kind] ${e.event.reason}", 13f,
                if (e.event.kind == "link_lost") Color.parseColor("#F57C00") else Color.parseColor("#D32F2F")))
        }
    }

    override fun onResume() {
        super.onResume()
        SocketManager.addUpdateListener(updateListener)
        render()
    }

    override fun onPause() {
        super.onPause()
        SocketManager.removeUpdateListener(updateListener)
    }
}
