package com.example.duru_hmi

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.example.duru_hmi.model.*

/**
 * 파라미터 탭 (새 탭, 장오토에 없음. docs/DESIGN.md 6절).
 * - 로봇 param_snapshot 의 meta(표시 이름·단위·묶음)·values·defaults·limits 로 칸을 만든다
 * - 바꾼 칸만 모아 param_set (C, ack). 로봇이 범위·관계를 다시 검사하고, 거부면 사유 대화상자
 * - '기본값' = param_reset (전체). 저장 파일(~/.duru/param_overrides.yaml)도 지워진다
 * - editable_states (기본 INIT·MANUAL) 가 아니면 편집 막음. live=false 는 바꾸면 추정기가 다시 시작함
 */
class ParamsFragment : Fragment() {

    private lateinit var container: LinearLayout
    private lateinit var tvHint: TextView
    private lateinit var btnApply: Button
    private lateinit var btnReset: Button
    private val edits = linkedMapOf<String, String>()     // 이름 → 입력 중인 글자 (다시 그려도 유지)
    private var shownKey: String? = null
    private var busy = false

    private val updateListener: (String) -> Unit = { type ->
        if (isAdded) when (type) {
            "param_snapshot" -> render(force = false)
            else -> syncButtons()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.fragment_params, container, false)
        (activity as? MainActivity)?.setupTopBar(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        container = view.findViewById(R.id.paramContainer)
        tvHint = view.findViewById(R.id.tvParamHint)
        btnApply = view.findViewById(R.id.btnParamApply)
        btnReset = view.findViewById(R.id.btnParamReset)
        btnApply.setOnClickListener { apply() }
        btnReset.setOnClickListener { confirmReset() }
        render(force = true)
    }

    private fun editable(): Boolean {
        val p = CommandState.paramSnapshot ?: return false
        return CommandState.connected && CommandState.protocolOk && !busy &&
            CommandState.status.state in p.editableStates
    }

    private fun fmt(v: Double?): String = when {
        v == null -> "-"
        v == Math.rint(v) && kotlin.math.abs(v) < 1e6 -> v.toLong().toString()
        else -> "%.4g".format(v)
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, padTop: Int = 0) =
        TextView(requireContext()).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, padTop, 0, 2)
        }

    /** 스냅샷이 바뀌었을 때만 다시 그린다 (입력 중 칸이 날아가지 않게 edits 에서 되살림). */
    private fun render(force: Boolean) {
        if (!isAdded) return
        val p = CommandState.paramSnapshot
        val key = p?.let { "${it.values}|${it.meta.keys}" }
        if (!force && key == shownKey) { syncButtons(); return }
        shownKey = key
        container.removeAllViews()
        val gray = Color.parseColor("#6C757D")
        if (p == null || p.meta.isEmpty()) {
            container.addView(text(if (CommandState.connected) "파라미터 받는 중…" else "로봇에 연결되어 있지 않음", 14f, gray))
            syncButtons()
            return
        }
        // 받은 값과 같아진 입력은 버린다 (적용 끝남)
        edits.entries.removeAll { (n, s) -> s.toDoubleOrNull()?.let { it == p.values[n] } == true }

        var group = ""
        for ((name, m) in p.meta) {
            if (m.group != group) {
                group = m.group
                container.addView(text(group, 17f, Color.BLACK, bold = true, padTop = 16))
            }
            val lim = p.limits[name]
            val restart = p.live[name] == false
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 4, 0, 4)
            }
            val label = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            label.addView(text("${m.label}${if (m.unit.isNotEmpty()) " [${m.unit}]" else ""}${if (restart) "  ⟳" else ""}", 15f, Color.BLACK))
            val range = if (m.choices.isNotEmpty()) m.choices.joinToString(" / ") { fmt(it) }
                        else if (lim != null && lim.size == 2) "${fmt(lim[0])} ~ ${fmt(lim[1])}" else ""
            label.addView(text("$name · 기본 ${fmt(p.defaults[name])} · $range", 11f, gray))
            row.addView(label)

            val et = EditText(requireContext()).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(edits[name] ?: fmt(p.values[name]))
                minEms = 4
                textSize = 16f
                isEnabled = editable()
                tag = name
                val changed = edits.containsKey(name)
                setTextColor(if (changed) Color.parseColor("#005EB8") else Color.BLACK)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val str = s?.toString() ?: ""
                        val v = str.toDoubleOrNull()
                        if (v != null && v == p.values[name]) edits.remove(name) else edits[name] = str
                        setTextColor(if (edits.containsKey(name)) Color.parseColor("#005EB8") else Color.BLACK)
                        syncButtons()
                    }
                })
            }
            row.addView(et)
            container.addView(row)
        }
        container.addView(text("⟳ = 바꾸면 상대 위치 추정을 처음부터 다시 함. 적용한 값은 로봇에 저장되어 다음 실행에도 쓰인다.", 12f, gray, padTop = 16))
        syncButtons()
    }

    private fun syncButtons() {
        if (!isAdded) return
        val p = CommandState.paramSnapshot
        val ok = editable()
        btnApply.isEnabled = ok && edits.isNotEmpty()
        btnReset.isEnabled = ok
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i) as? LinearLayout ?: continue
            for (j in 0 until row.childCount) (row.getChildAt(j) as? EditText)?.isEnabled = ok
        }
        tvHint.text = when {
            !CommandState.connected -> "연결 안 됨"
            p == null -> "파라미터 없음"
            busy -> "적용 중…"
            CommandState.status.state !in p.editableStates -> "${p.editableStates.joinToString("·")} 에서만 바꿀 수 있음 (지금 ${CommandState.status.state.ifEmpty { "-" }})"
            edits.isNotEmpty() -> "바꾼 것 ${edits.size}개"
            else -> ""
        }
    }

    private fun apply() {
        val p = CommandState.paramSnapshot ?: return
        val values = linkedMapOf<String, Double>()
        val bad = mutableListOf<String>()
        for ((n, s) in edits) {
            val v = s.toDoubleOrNull()
            if (v == null) bad += "${p.meta[n]?.label ?: n}: 숫자가 아님" else values[n] = v
        }
        if (bad.isNotEmpty()) { showDialog("입력 오류", bad.joinToString("\n")); return }
        if (values.isEmpty()) return
        val restart = values.keys.filter { p.live[it] == false }
        val msg = values.entries.joinToString("\n") { (n, v) -> "${p.meta[n]?.label ?: n}: ${fmt(p.values[n])} → ${fmt(v)}" } +
            if (restart.isNotEmpty()) "\n\n상대 위치 추정을 처음부터 다시 합니다." else ""
        AlertDialog.Builder(requireContext()).setTitle("파라미터 적용").setMessage(msg)
            .setPositiveButton("적용") { _, _ -> send(ParamSetRequest(msgId = SocketManager.generateId(), values = values), "적용") }
            .setNegativeButton("취소", null).show()
    }

    private fun confirmReset() {
        AlertDialog.Builder(requireContext()).setTitle("기본값으로")
            .setMessage("모든 파라미터를 기본 yaml 값으로 되돌리고 저장한 값을 지웁니다. 상대 위치 추정도 다시 시작합니다.")
            .setPositiveButton("되돌리기") { _, _ ->
                edits.clear()
                send(ParamResetRequest(msgId = SocketManager.generateId()), "기본값")
            }
            .setNegativeButton("취소", null).show()
    }

    private fun send(req: CommandRequest, title: String) {
        busy = true
        syncButtons()
        SocketManager.command(req) { ack ->
            busy = false
            if (!isAdded) return@command
            when {
                ack == null -> showDialog("응답 없음", "로봇이 파라미터 $title 에 답하지 않습니다.")
                !ack.accepted -> showDialog("$title 거부", ack.reason.ifEmpty { "사유 없음" })
                else -> {
                    val r = if (ack.needRestart.isNotEmpty()) " · 추정 다시 시작" else ""
                    Toast.makeText(requireContext(), "$title: ${ack.applied.size}개$r", Toast.LENGTH_SHORT).show()
                }
            }
            render(force = true)
        }
    }

    private fun showDialog(title: String, msg: String) {
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(msg).setPositiveButton("확인", null).show()
    }

    override fun onResume() {
        super.onResume()
        SocketManager.addUpdateListener(updateListener)
        render(force = true)
    }

    override fun onPause() {
        super.onPause()
        SocketManager.removeUpdateListener(updateListener)
    }
}
