package com.example.duru_hmi

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import androidx.fragment.app.Fragment
import com.example.duru_hmi.model.*
import com.google.gson.Gson
import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs

/**
 * 파라미터 탭 (새 탭, 장오토에 없음. docs/DESIGN.md 6절).
 * - 로봇 param_snapshot 의 meta(표시 이름·단위·묶음)·values·defaults·limits 로 칸을 만든다
 * - 바꾼 칸만 모아 param_set (C, ack). 로봇이 범위·관계를 다시 검사하고, 거부면 사유 대화상자
 * - '기본값' = param_reset (전체). 저장 파일(~/.duru/param_overrides.yaml)도 지워진다
 * - editable_states (기본 INIT·MANUAL) 가 아니면 편집 막음. live=false(⟳): UWB 측위(uwb_*)는 바로 처음부터, 추정기는 다음 AUTO 부터
 * - 모양은 장오토 경로 생성 탭과 같다: 묶음마다 카드, 줄마다 왼쪽 굵은 이름(단위) + 회색 설명, 오른쪽 입력 칸
 * - 입력이 틀렸거나 로봇이 거부하면 입력을 버리고 지금 값으로 되돌린다
 */
class ParamsFragment : Fragment() {

    private lateinit var container: LinearLayout
    private lateinit var tvHint: TextView
    private lateinit var btnApply: Button
    private lateinit var btnReset: Button
    private val edits = linkedMapOf<String, String>()     // 이름 → 입력 중인 글자 (다시 그려도 유지)
    private var shownKey: String? = null
    private var busy = false
    private lateinit var defaults: ParamSnapshot
    private var pendingAck: Ack? = null
    private var pendingTitle = ""
    private val handler = Handler(Looper.getMainLooper())
    private val snapshotTimeout = Runnable {
        pendingAck = null
        busy = false
        if (view != null) {
            syncButtons()
            showDialog("적용값 확인 실패", "로봇에서 새 파라미터 스냅샷을 받지 못했습니다.")
        }
    }

    private val updateListener: (String) -> Unit = { type ->
        if (view != null) when (type) {
            "param_snapshot" -> {
                finishIfConfirmed()
                render(force = false)
            }
            "connection" -> {
                if (!CommandState.connected) {
                    edits.clear()
                    pendingAck = null
                    busy = false
                    handler.removeCallbacks(snapshotTimeout)
                }
                render(force = true)
            }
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
        defaults = resources.openRawResource(R.raw.drive_param_defaults).bufferedReader().use {
            Gson().fromJson(it, ParamSnapshot::class.java)
        }
        btnApply.setOnClickListener { apply() }
        btnReset.setOnClickListener { confirmReset() }
        render(force = true)
    }

    private fun editable(): Boolean {
        val p = CommandState.paramSnapshot ?: return false
        val status = CommandState.status
        return CommandState.statusReady && !busy && !status.inError &&
            (status.state == "INIT" || status.state == "MANUAL") && status.state in p.editableStates
    }

    private fun fmt(v: Double?): String = if (v == null || !v.isFinite()) "-" else
        BigDecimal.valueOf(v).round(MathContext(9)).stripTrailingZeros().toPlainString()

    private fun same(a: Double?, b: Double?): Boolean =
        a != null && b != null && abs(a - b) <= maxOf(abs(b) * 1e-8, 1e-14)

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, padTop: Int = 0) =
        TextView(requireContext()).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, padTop, 0, 0)
        }

    /** 묶음 카드 하나 (장오토 경로 생성 탭 모양) → 줄을 넣을 칸을 돌려준다. */
    private fun groupCard(title: String): LinearLayout {
        val card = MaterialCardView(requireContext(), null, com.google.android.material.R.attr.materialCardViewElevatedStyle).apply {
            radius = px(16).toFloat()
            cardElevation = px(2).toFloat()
            setCardBackgroundColor(ContextCompat.getColor(requireContext(), R.color.surface_card))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(12) }
        }
        val box = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(12), px(16), px(8))
        }
        box.addView(text(title, 14f, ContextCompat.getColor(requireContext(), R.color.uos_blue), bold = true))
        card.addView(box)
        container.addView(card)
        return box
    }

    /** 스냅샷이 바뀌었을 때만 다시 그린다 (입력 중 칸이 날아가지 않게 edits 에서 되살림). */
    private fun render(force: Boolean) {
        if (!isAdded) return
        val current = CommandState.paramSnapshot
        val p = current?.takeIf { it.meta.keys.containsAll(defaults.meta.keys) } ?: defaults
        val key = "${current?.revision}|${p.values}|${p.defaults}"
        if (!force && key == shownKey) { syncButtons(); return }
        shownKey = key
        container.removeAllViews()
        val gray = ContextCompat.getColor(requireContext(), R.color.text_secondary)
        val blue = ContextCompat.getColor(requireContext(), R.color.uos_blue)
        // 받은 값과 같아진 입력은 버린다 (적용 끝남)
        edits.entries.removeAll { (n, value) -> same(value.toDoubleOrNull(), p.values[n]) }

        var group = ""
        var box: LinearLayout? = null
        for ((name, m) in p.meta) {
            if (m.group != group || box == null) {
                group = m.group
                box = groupCard(group)
            }
            val lim = p.limits[name]
            val restart = p.live[name] == false
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = px(8) }
            }
            val label = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f)
                    .apply { marginEnd = px(8) }
            }
            val unit = if (m.unit.isNotEmpty()) " (${m.unit})" else ""
            label.addView(text("${m.label}$unit${if (restart) "  ⟳" else ""}", 11f, Color.BLACK, bold = true))
            val range = if (m.choices.isNotEmpty()) m.choices.joinToString(" / ") { fmt(it) }
                        else if (lim != null && lim.size == 2) "${fmt(lim[0])} ~ ${fmt(lim[1])}" else ""
            val info = listOf(m.desc, "기본 ${fmt(p.defaults[name] ?: defaults.defaults[name])}", range)
                .filter { it.isNotEmpty() }.joinToString("  ·  ")
            label.addView(text(info, 9f, gray))
            row.addView(label)

            val et = EditText(requireContext()).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(edits[name] ?: fmt(p.values[name] ?: p.defaults[name] ?: defaults.defaults[name]))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 13f
                setBackgroundResource(android.R.drawable.edit_text)
                setPadding(px(8), px(8), px(8), px(8))
                isEnabled = editable() && name in p.values
                tag = name
                val changed = edits.containsKey(name)
                setTextColor(if (changed) blue else Color.BLACK)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val str = s?.toString() ?: ""
                        val v = str.toDoubleOrNull()
                        if (same(v, p.values[name])) edits.remove(name) else edits[name] = str
                        setTextColor(if (edits.containsKey(name)) blue else Color.BLACK)
                        syncButtons()
                    }
                })
            }
            row.addView(et)
            box.addView(row)
        }
        container.addView(text("⟳ = UWB 측위는 바로 처음부터, 추정기는 다음 자동주행(AUTO)부터 새 값을 씁니다.", 11f, gray, padTop = px(4)))
        syncButtons()
    }

    private fun syncButtons() {
        if (!isAdded) return
        val p = CommandState.paramSnapshot
        val ok = editable()
        btnApply.isEnabled = ok && edits.isNotEmpty() && edits.keys.all { p?.values?.containsKey(it) == true }
        btnReset.isEnabled = ok && p?.values?.keys?.containsAll(defaults.meta.keys) == true
        fun enable(v: View) {
            if (v is EditText) v.isEnabled = ok && p?.values?.containsKey(v.tag as String) == true
            else if (v is ViewGroup) for (i in 0 until v.childCount) enable(v.getChildAt(i))
        }
        enable(container)
        tvHint.text = when {
            !CommandState.connected -> "연결 안 됨"
            !CommandState.statusReady -> "로봇 상태 동기화 중"
            p == null -> "로봇 파라미터 받는 중"
            busy -> "적용 중…"
            !ok -> "INIT·MANUAL에서만 변경 가능 (현재 ${CommandState.status.state})"
            edits.isNotEmpty() -> "바꾼 것 ${edits.size}개"
            else -> ""
        }
    }

    private fun apply() {
        if (!editable()) return
        val p = CommandState.paramSnapshot ?: return
        val values = linkedMapOf<String, Double>()
        val bad = mutableListOf<String>()
        for ((n, s) in edits) {
            val v = s.toDoubleOrNull()
            val range = p.limits[n]
            if (v == null || !v.isFinite() || n !in p.values) {
                bad += "${p.meta[n]?.label ?: n}: 유효한 숫자를 입력하세요."
            } else if (range != null && range.size == 2 && v !in range[0]..range[1]) {
                bad += "${p.meta[n]?.label ?: n}: ${fmt(range[0])} ~ ${fmt(range[1])}"
            } else {
                values[n] = v
            }
        }
        if (bad.isNotEmpty()) {
            // 틀린 칸은 지금 값으로 되돌린다 (맞는 칸은 그대로 두고 다시 적용할 수 있게)
            for (n in edits.keys.toList()) if (n !in values) edits.remove(n)
            render(force = true)
            showDialog("입력 오류 — 이전 값으로 되돌림", bad.joinToString("\n"))
            return
        }
        if (values.isEmpty()) return
        // live=false(⟳) 는 두 종류: uwb_* = UWB 측위 (늘 돈다 → 바로 새 값으로 처음부터),
        // 나머지 = 추정기 (AUTO 에서만 돈다, 편집은 INIT·MANUAL 에서만 → 다음 AUTO 부터)
        val restart = values.keys.filter { p.live[it] == false }
        val notes = mutableListOf<String>()
        if (restart.any { it.startsWith("uwb_") }) notes += "⟳ UWB 측위가 새 배치로 바로 처음부터 다시 계산합니다."
        if (restart.any { !it.startsWith("uwb_") }) notes += "⟳ 추정기 설정은 다음 자동주행(AUTO) 시작부터 적용됩니다."
        val msg = values.entries.joinToString("\n") { (n, v) -> "${p.meta[n]?.label ?: n}: ${fmt(p.values[n])} → ${fmt(v)}" } +
            if (notes.isNotEmpty()) "\n\n" + notes.joinToString("\n") else ""
        AlertDialog.Builder(requireContext()).setTitle("파라미터 적용").setMessage(msg)
            .setPositiveButton("적용") { _, _ -> send(ParamSetRequest(msgId = SocketManager.generateId(), values = values), "적용") }
            .setNegativeButton("취소", null).show()
    }

    private fun confirmReset() {
        AlertDialog.Builder(requireContext()).setTitle("기본값으로")
            .setMessage("화면에 있는 주행 파라미터를 로봇 기본값으로 되돌립니다.")
            .setPositiveButton("되돌리기") { _, _ ->
                send(ParamResetRequest(msgId = SocketManager.generateId()), "기본값")
            }
            .setNegativeButton("취소", null).show()
    }

    private fun send(req: CommandRequest, title: String) {
        if (!editable()) return
        busy = true
        syncButtons()
        SocketManager.command(req) { ack ->
            if (ack != null && ack.accepted) {
                pendingTitle = title
                pendingAck = ack
                handler.postDelayed(snapshotTimeout, 2500L)
                finishIfConfirmed()
            } else {
                busy = false
                edits.clear()                                   // 거부·무응답 → 입력을 버리고 지금 값으로
                if (view == null || !CommandState.connected) return@command
                render(force = true)
                if (ack == null) showDialog("응답 없음", "로봇이 파라미터 $title 에 답하지 않습니다.\n이전 값으로 되돌렸습니다.")
                else showDialog("$title 거부", ack.reason.ifEmpty { "사유 없음" } + "\n\n이전 값으로 되돌렸습니다.")
            }
        }
    }

    private fun finishIfConfirmed() {
        val ack = pendingAck ?: return
        val p = CommandState.paramSnapshot ?: return
        if (p.revision < ack.paramRevision || !p.values.keys.containsAll(ack.applied)) return
        pendingAck = null
        busy = false
        handler.removeCallbacks(snapshotTimeout)
        for (key in ack.applied) edits.remove(key)
        if (view != null) {
            Toast.makeText(requireContext(), "$pendingTitle: 로봇에서 확인됨", Toast.LENGTH_SHORT).show()
            render(force = true)
        }
    }

    private fun showDialog(title: String, msg: String) {
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(msg).setPositiveButton("확인", null).show()
    }

    override fun onResume() {
        super.onResume()
        SocketManager.addUpdateListener(updateListener)
        finishIfConfirmed()
        render(force = true)
    }

    override fun onPause() {
        super.onPause()
        SocketManager.removeUpdateListener(updateListener)
    }

    override fun onDestroyView() {
        handler.removeCallbacks(snapshotTimeout)
        super.onDestroyView()
    }
}
