package com.example.duru_hmi

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.example.duru_hmi.model.*

/**
 * 조작 탭 (docs/DESIGN.md 5절, 장오토 ControlFragment 자리).
 * - 모드 요청 MANUAL / AUTO (set_mode → ack, 거부면 사유 대화상자)
 *   비상정지 중 MANUAL = 로봇이 비상정지를 풀고 MANUAL (해제 버튼 없음, 2026-12-07)
 * - 호밍 (action). 컨트롤 보드는 켜질 때 스스로 호밍하지 않는다 → PCB 켠 뒤 한 번 (2026-12-07 없앴다가 12-08 되살림)
 * - 인장/수축 (jog): 누르는 동안만 레버 액추에이터를 최대 출력으로 (로봇 ACT 개루프, 호밍 불필요). AUTO·비상정지 빼고 동작
 * - 조이스틱·속도 바: 장오토와 같다 (문턱 0.3, 한 방향만). MANUAL 이 아니면 받지 않는다
 *   바뀌면 바로 drive 를 보내고, 원점이 아닌 동안은 RobotConnectionService 가 0.1 s 마다 다시 보낸다
 * - 상대 위치 지도 (RelativeMapView), 글줄 하나: 범퍼 목표 · 레버 지령/실제 · 선회 모드
 */
class ControlFragment : Fragment() {

    private lateinit var relMap: RelativeMapView
    private lateinit var tvLever: TextView
    private lateinit var tvRequested: TextView
    private lateinit var tvJoystick: TextView
    private lateinit var joystick: JoystickView
    private lateinit var speedBarContainer: View
    private lateinit var speedFast: View
    private lateinit var speedMedium: View
    private lateinit var speedSlow: View

    private val updateListener: (String) -> Unit = { type ->
        if (isAdded) {
            when (type) {
                "telemetry" -> updateMap()
                "param_snapshot" -> applySnapshot()
                "connection" -> {
                    applySnapshot()
                    updateMap()
                    syncUi()
                }
                else -> {
                    updateMap()
                    syncUi()
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val view = inflater.inflate(R.layout.fragment_control, container, false)
        (activity as? MainActivity)?.setupTopBar(view)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        relMap = view.findViewById(R.id.relMap)
        tvLever = view.findViewById(R.id.tvLever)
        tvRequested = view.findViewById(R.id.tvRequested)
        tvJoystick = view.findViewById(R.id.tvJoystick)
        joystick = view.findViewById(R.id.joystickView)
        speedBarContainer = view.findViewById(R.id.speedBarContainer)
        speedFast = view.findViewById(R.id.speedFast)
        speedMedium = view.findViewById(R.id.speedMedium)
        speedSlow = view.findViewById(R.id.speedSlow)

        view.findViewById<Button>(R.id.btnManual).setOnClickListener { requestMode("MANUAL") }
        view.findViewById<Button>(R.id.btnAuto).setOnClickListener { requestMode("AUTO") }
        view.findViewById<Button>(R.id.btnHome).setOnClickListener { confirmAction("home", "호밍", "레버를 끝까지 움직여 원점을 잡습니다. 진행할까요?") }
        setupJogButton(view.findViewById(R.id.btnExtend), 1)
        setupJogButton(view.findViewById(R.id.btnRetract), -1)

        setupSpeedSlider()

        joystick.onMoveListener = { x, y -> updateKeyBitsFromJoystick(x, y) }
        applySnapshot()
        syncUi()
    }

    private fun setupSpeedSlider() {
        speedBarContainer.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val height = v.height.toFloat()
                    if (height > 0) {
                        val y = event.y.coerceIn(0f, height)
                        val ratio = y / height

                        val newSpeed = when {
                            ratio < 0.33f -> CommandState.SPEED_FAST // Top
                            ratio < 0.66f -> CommandState.SPEED_MED  // Middle
                            else -> CommandState.SPEED_SLOW          // Bottom
                        }

                        if (CommandState.speedBits != newSpeed) {
                            CommandState.speedBits = newSpeed
                            if (CommandState.keyBits != 0) SocketManager.sendDrive()   // 바뀌면 즉시
                            syncUi()
                        }
                    }
                }
            }
            true
        }
    }

    /** 장오토와 같은 4방향 판정 (문턱 0.3, 큰 축 하나만 = 대각선 없음). */
    private fun updateKeyBitsFromJoystick(x: Float, y: Float) {
        val threshold = 0.3f
        var bits = 0
        val ax = kotlin.math.abs(x)
        val ay = kotlin.math.abs(y)
        if (CommandState.canDrive() && (ax > threshold || ay > threshold)) {
            bits = if (ay >= ax) {
                if (y < 0) CommandState.KEY_FRONT else CommandState.KEY_BACK
            } else {
                if (x < 0) CommandState.KEY_LEFT else CommandState.KEY_RIGHT
            }
        }
        if (bits != CommandState.keyBits) {
            CommandState.keyBits = bits
            SocketManager.sendDrive()          // 바뀌면 즉시 (원점으로 돌아올 때도 → 로봇이 정지 시퀀스)
            if (isAdded) syncUi()
        }
    }

    private fun requestMode(target: String) {
        if (!CommandState.connected) {
            showDialog("연결 안 됨", "로봇에 연결되어 있지 않습니다.")
            return
        }
        if (!CommandState.statusReady) {
            showDialog("로봇 상태 확인 중", "로봇의 최신 상태를 받은 뒤 다시 요청하세요.")
            return
        }
        SocketManager.requestMode(target) { ack ->
            if (!isAdded) return@requestMode
            when {
                ack == null -> showDialog("상태 확인 실패", "로봇이 $target 상태로 바뀌었다는 응답을 받지 못했습니다.")
                !ack.accepted -> showDialog("$target 거부", ack.reason.ifEmpty { "사유 없음" })
            }
            syncUi()
        }
    }

    /** 누르는 동안만 조그 (dir 1 = 인장, -1 = 수축). 떼거나 손가락이 벗어나면 0. */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupJogButton(button: Button, dir: Int) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    if (CommandState.canJog()) setJog(dir)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    setJog(0)
                }
            }
            true
        }
    }

    private fun setJog(dir: Int) {
        if (CommandState.jogDir == dir) return
        CommandState.jogDir = dir
        SocketManager.sendJog()                 // 바뀌면 즉시 (누르는 동안은 RobotConnectionService 가 0.1 s 마다)
        if (isAdded) syncUi()
    }

    private fun confirmAction(name: String, title: String, msg: String) {
        if (!CommandState.connected) {
            showDialog("연결 안 됨", "로봇에 연결되어 있지 않습니다.")
            return
        }
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(msg)
            .setPositiveButton("진행") { _, _ ->
                SocketManager.command(ActionRequest(msgId = SocketManager.generateId(), name = name)) { ack ->
                    if (!isAdded) return@command
                    when {
                        ack == null -> showDialog("응답 없음", "로봇이 '$title' 에 답하지 않습니다.")
                        !ack.accepted -> showDialog("$title 거부", ack.reason.ifEmpty { "사유 없음" })
                        else -> Toast.makeText(requireContext(), "$title: ${ack.reason.ifEmpty { "수락" }}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("취소", null).show()
    }

    private fun showDialog(title: String, msg: String) {
        AlertDialog.Builder(requireContext()).setTitle(title).setMessage(msg).setPositiveButton("확인", null).show()
    }

    private fun applySnapshot() {
        val p = CommandState.paramSnapshot
        relMap.setGeometry(p?.geometry)
        relMap.setTargetGap(p?.values?.get("bumper_gap"))
        updateMap()
    }

    private fun updateMap() {
        val t = CommandState.mapTelemetry()
        relMap.setTelemetry(t)
        val lv = t?.lever
        val gap = CommandState.paramSnapshot?.values?.get("bumper_gap")
        val gapText = if (gap == null) "범퍼 목표 -" else "범퍼 목표 %.2f m".format(gap)
        tvLever.text = if (lv == null) "$gapText  ·  레버 -" else
            "$gapText  ·  레버 지령 ${fmtDeg(lv.cmd)} / 실제 ${fmtDeg(lv.actual)}  ·  선회 ${lv.turn ?: "-"}"
    }

    private fun fmtDeg(v: Double?) = if (v == null) "-" else "%.1f°".format(v)

    private fun syncUi() {
        if (!isAdded) return
        val s = CommandState.status
        val canDrive = CommandState.canDrive()

        val target = CommandState.pendingMode
        tvRequested.text = target?.let { "요청 중: $it" } ?: ""
        tvRequested.visibility = if (target == null) View.GONE else View.VISIBLE

        val blue = Color.parseColor("#005EB8")
        val gray = Color.parseColor("#BDBDBD")
        val green = Color.parseColor("#2E7D32")
        val ok = CommandState.statusReady && CommandState.pendingMode == null
        view?.findViewById<Button>(R.id.btnManual)?.apply {
            isEnabled = ok && s.state in setOf("AUTO", "ERROR")
            setBackgroundColor(if (s.state == "MANUAL") green else if (ok) blue else gray)
            setTextColor(Color.WHITE)
        }
        view?.findViewById<Button>(R.id.btnAuto)?.apply {
            isEnabled = ok && s.state == "MANUAL"
            setBackgroundColor(if (s.state == "AUTO") green else if (ok && s.state == "MANUAL") blue else gray)
            setTextColor(Color.WHITE)
        }
        view?.findViewById<Button>(R.id.btnHome)?.isEnabled = ok && s.state != "AUTO" && CommandState.jogDir == 0
        val canJog = CommandState.canJog()
        view?.findViewById<Button>(R.id.btnExtend)?.isEnabled = canJog && CommandState.jogDir != -1
        view?.findViewById<Button>(R.id.btnRetract)?.isEnabled = canJog && CommandState.jogDir != 1
        if (!canJog && CommandState.jogDir != 0) {
            CommandState.jogDir = 0
            SocketManager.sendJog()
        }

        joystick.alpha = if (canDrive) 1f else 0.35f
        if (!canDrive && CommandState.keyBits != 0) {
            CommandState.keyBits = 0
            SocketManager.sendDrive()
        }
        tvJoystick.text = if (canDrive) "${CommandState.keyToDesc(CommandState.keyBits)} · ${CommandState.speedToDesc(CommandState.speedBits)}"
                          else ""

        val activeColor = Color.parseColor("#005EB8")
        val inactiveColor = Color.parseColor("#F8F9FA")
        speedFast.setBackgroundColor(if (CommandState.speedBits == CommandState.SPEED_FAST) activeColor else inactiveColor)
        speedMedium.setBackgroundColor(if (CommandState.speedBits == CommandState.SPEED_MED) activeColor else inactiveColor)
        speedSlow.setBackgroundColor(if (CommandState.speedBits == CommandState.SPEED_SLOW) activeColor else inactiveColor)
    }

    override fun onResume() {
        super.onResume()
        SocketManager.addUpdateListener(updateListener)
        applySnapshot()
        updateMap()
        syncUi()
    }

    override fun onPause() {
        super.onPause()
        SocketManager.removeUpdateListener(updateListener)
        // 화면을 떠나면 조이스틱·인장/수축 버튼을 놓은 것으로 본다
        if (CommandState.keyBits != 0) {
            CommandState.keyBits = 0
            SocketManager.sendDrive()
        }
        if (CommandState.jogDir != 0) {
            CommandState.jogDir = 0
            SocketManager.sendJog()
        }
    }
}
