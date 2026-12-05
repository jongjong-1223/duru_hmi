package com.example.duru_hmi

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.*
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import com.example.duru_hmi.model.*
import com.google.android.material.navigation.NavigationView

/**
 * 장오토 MainActivity 구조 그대로 (서랍 메뉴 + 탭 Fragment, NSD, 연결 서비스, 로그·설정 대화상자).
 * [장오토와 다름]
 *  - 모든 탭 위 막대(layout_top_bar)에 상태·연결·에러 사유, 큰 비상정지, 해제(2 s 길게) — setupTopBar 가 연결
 *  - error_event (ERROR 진입, AUTO 중 앱 끊김) 는 대화상자로 알린다
 *  - 설정: 장오토의 전원 끄기·VIDEO·SAFE 대신 로봇 주소 직접 입력 (핫스팟이 mDNS 를 막을 때)
 *  - 큰 지도: 전역 지도 대신 상대 위치 지도
 */
class MainActivity : AppCompatActivity() {

    private lateinit var drawerLayout: DrawerLayout
    private var mapFullInDialog: RelativeMapView? = null
    private var logContainerInDialog: LinearLayout? = null
    private var topBar: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var releaseRunnable: Runnable? = null

    private val updateListener: (String) -> Unit = { type ->
        when (type) {
            "status", "connection", "hello" -> {
                updateTopBar()
                refreshFullMap()
            }
            "telemetry", "param_snapshot" -> refreshFullMap()
            "error_event" -> CommandState.getEvents().firstOrNull()?.let { showEventDialog(it.event) }
        }
        if (type == "hello" && CommandState.robotProtocol.isNotEmpty() && !CommandState.protocolOk) {
            showSimpleDialog("프로토콜 다름", "앱(${Config.PROTOCOL})과 로봇(${CommandState.robotProtocol})의 프로토콜이 다릅니다.\n조작을 막습니다. 앱을 업데이트하세요.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CommandState.reset() // Ensure fresh start
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        drawerLayout = findViewById(R.id.drawerLayout)
        val navView = findViewById<NavigationView>(R.id.navigationView)

        drawerLayout.setPadding(0, 0, 0, 0)

        // 마지막으로 성공한 주소로 먼저 붙고, mDNS 가 찾으면 그 주소로 바꾼다
        SocketManager.init(this)
        SocketManager.loadSavedHost()

        // Initialize NSD
        nsdHelperInstance = nsdHelperInstance ?: NsdHelper(this)
        nsdHelperInstance?.startDiscovery { discoveredIp, discoveredPort ->
            runOnUiThread { SocketManager.updateHost(discoveredIp, discoveredPort) }
        }

        SocketManager.start()
        startRobotService()

        if (savedInstanceState == null) {
            showFragment(ControlFragment())
            navView.setCheckedItem(R.id.nav_control)
        }

        navView.setNavigationItemSelectedListener { item ->
            val f: Fragment = when (item.itemId) {
                R.id.nav_control -> ControlFragment()
                R.id.nav_diagnostics -> DiagnosticsFragment()
                R.id.nav_graph -> GraphFragment()
                R.id.nav_params -> ParamsFragment()
                else -> ControlFragment()
            }
            showFragment(f)
            drawerLayout.closeDrawer(GravityCompat.START)
            true
        }

        SocketManager.addUpdateListener(updateListener)

        AppLogger.setListener { logs ->
            runOnUiThread { updateLogDisplay(logs) }
        }
    }

    private fun startRobotService() {
        val serviceIntent = Intent(this, RobotConnectionService::class.java)
        androidx.core.content.ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun showSimpleDialog(title: String, msg: String) {
        if (isFinishing) return
        AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("확인", null).show()
    }

    private fun showEventDialog(e: ErrorEvent) {
        if (e.kind == "link_lost") {
            showSimpleDialog("연결 끊김 → 수동", "${e.reason}\n자동 추종을 멈추고 MANUAL 로 바뀌었습니다.")
        } else {
            showSimpleDialog("에러 (${e.state})", "${e.reason}\n\n원인을 없앤 뒤 '수동 MANUAL' 을 눌러 풀어 주세요.")
        }
    }

    private fun showFragment(f: Fragment) {
        supportFragmentManager.beginTransaction().replace(R.id.fragmentContainer, f).commit()
    }

    /** 각 탭이 onCreateView 에서 부른다: 위 막대 연결 + 인셋 처리 (장오토와 같음). */
    @SuppressLint("ClickableViewAccessibility")
    fun setupTopBar(root: View) {
        val bar = root.findViewById<View>(R.id.topBar)
        topBar = bar
        val bottomArea = root.findViewById<View>(R.id.bottomControl)
            ?: root.findViewById<View>(R.id.rangeControlArea)
            ?: root.findViewById<View>(R.id.diagScroll)
            ?: root.findViewById<View>(R.id.paramBottom)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            bar?.let { it.setPadding(0, systemBars.top, it.paddingRight, 0) }
            bottomArea?.let { view ->
                if (view is com.google.android.material.card.MaterialCardView) {
                    val params = view.layoutParams as ViewGroup.MarginLayoutParams
                    val originalMargin = (12 * resources.displayMetrics.density).toInt()
                    params.setMargins(originalMargin, originalMargin, originalMargin, originalMargin + systemBars.bottom)
                    view.layoutParams = params
                } else {
                    view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, systemBars.bottom)
                }
            }
            insets
        }

        root.findViewById<View>(R.id.btnMenu).setOnClickListener { drawerLayout.openDrawer(GravityCompat.START) }
        root.findViewById<View>(R.id.btnFullMap).setOnClickListener { showFullMapDialog() }
        root.findViewById<View>(R.id.btnLogs).setOnClickListener { showLogsDialog() }
        root.findViewById<View>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }
        root.findViewById<Button>(R.id.btnEstop).setOnClickListener { sendEstop() }

        // 해제: 2 s 길게 눌러야 보낸다 (손을 떼면 취소)
        val btnRelease = root.findViewById<Button>(R.id.btnRelease)
        btnRelease.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    btnRelease.text = "누르고 있기…"
                    val r = Runnable {
                        btnRelease.text = "해제 (2초)"
                        releaseRunnable = null
                        sendEstopRelease()
                    }
                    releaseRunnable?.let { handler.removeCallbacks(it) }
                    releaseRunnable = r
                    handler.postDelayed(r, Config.RELEASE_HOLD_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    releaseRunnable?.let { handler.removeCallbacks(it) }
                    releaseRunnable = null
                    btnRelease.text = "해제 (2초)"
                }
            }
            true
        }
        updateTopBar()
    }

    private fun sendEstop() {
        if (!CommandState.connected) {
            showSimpleDialog("연결 안 됨", "로봇에 연결되어 있지 않아 비상정지를 보낼 수 없습니다.\n차의 비상정지 스위치를 쓰세요.")
            return
        }
        // 조이스틱 입력도 바로 끊는다
        CommandState.keyBits = 0
        SocketManager.sendDrive()
        SocketManager.command(EstopRequest(msgId = SocketManager.generateId())) { ack ->
            when {
                ack == null -> showSimpleDialog("비상정지 응답 없음", "로봇이 비상정지에 답하지 않습니다.\n차의 비상정지 스위치를 쓰세요.")
                !ack.accepted -> showSimpleDialog("비상정지 실패", ack.reason)
                else -> Toast.makeText(this, "비상정지 보냄", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sendEstopRelease() {
        if (!CommandState.connected) return
        SocketManager.command(EstopReleaseRequest(msgId = SocketManager.generateId())) { ack ->
            when {
                ack == null -> showSimpleDialog("해제 응답 없음", "로봇이 비상정지 해제에 답하지 않습니다.")
                !ack.accepted -> showSimpleDialog("해제 거부", ack.reason)
                else -> showSimpleDialog("비상정지 해제", "풀렸습니다. 다시 움직이려면 '수동 MANUAL' 을 누르세요.")
            }
        }
    }

    /** 위 막대: 상태·연결 글자와 색, 에러 사유. */
    private fun updateTopBar() {
        val bar = topBar ?: return
        val tvState = bar.findViewById<TextView>(R.id.tvBarState) ?: return
        val tvError = bar.findViewById<TextView>(R.id.tvBarError)
        val s = CommandState.status
        when {
            !CommandState.connected -> {
                tvState.text = "연결 안 됨 (${Config.HOST})"
                tvState.setTextColor(Color.parseColor("#6C757D"))
            }
            CommandState.robotProtocol.isNotEmpty() && !CommandState.protocolOk -> {
                tvState.text = "프로토콜 다름 — 조작 막음"
                tvState.setTextColor(Color.parseColor("#D32F2F"))
            }
            !CommandState.statusReady -> {
                tvState.text = "로봇 상태 동기화 중"
                tvState.setTextColor(Color.parseColor("#6C757D"))
            }
            else -> {
                val extra = mutableListOf<String>()
                if (s.estop == true) extra.add("비상정지")
                if (s.homeOk == false) extra.add("호밍 안 됨")
                if (!s.pcbLink) extra.add("PCB 끊김")
                tvState.text = (s.state.ifEmpty { "?" }) + if (extra.isEmpty()) "" else " · " + extra.joinToString(" · ")
                tvState.setTextColor(Color.parseColor(when {
                    s.inError || s.estop == true -> "#D32F2F"
                    s.state == "AUTO" -> "#2E7D32"
                    s.state == "MANUAL" -> "#005EB8"
                    else -> "#6C757D"
                }))
            }
        }
        tvError?.text = if (CommandState.statusReady && s.inError) s.errorReason else ""
    }

    private fun refreshFullMap() {
        val map = mapFullInDialog ?: return
        val snapshot = CommandState.paramSnapshot
        map.setGeometry(snapshot?.geometry)
        map.setTargetGap(snapshot?.values?.get("bumper_gap"))
        map.setTelemetry(CommandState.mapTelemetry())
    }

    fun showFullMapDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_full_map, null)
        val m = view.findViewById<RelativeMapView>(R.id.mapViewFull)
        mapFullInDialog = m
        m.viewRangeM = 14f
        refreshFullMap()
        AlertDialog.Builder(this).setView(view).setOnDismissListener { mapFullInDialog = null }.show()
    }

    fun showLogsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_logs, null)
        logContainerInDialog = view.findViewById(R.id.logContainer)
        updateLogDisplay(AppLogger.getLogs())
        AlertDialog.Builder(this).setView(view).setOnDismissListener { logContainerInDialog = null }.show()
    }

    private fun updateLogDisplay(logs: List<String>) {
        val container = logContainerInDialog ?: return
        container.removeAllViews()
        for (log in logs.take(50)) {
            val tv = TextView(this).apply {
                text = log; textSize = 12f; setPadding(0, 4, 0, 4)
                val isError = (log.contains("Error", ignoreCase = true) && !log.contains("Error=false", ignoreCase = true)) ||
                             log.contains("failed", ignoreCase = true) ||
                             log.contains("거부") ||
                             log.contains("timed out", ignoreCase = true) ||
                             log.contains("exhausted", ignoreCase = true)
                setTextColor(if (isError) Color.RED else Color.BLACK)
            }
            container.addView(tv)
        }
    }

    /** 설정: 로봇 주소 직접 입력 (docs/DESIGN.md 6.1). */
    fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_control_settings, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        val tvAddr = view.findViewById<TextView>(R.id.tvCurrentAddr)
        val etHost = view.findViewById<EditText>(R.id.etHost)
        val etPort = view.findViewById<EditText>(R.id.etPort)
        tvAddr.text = "지금: ${Config.WS_URL} — " + if (CommandState.connected) "연결됨" else "연결 안 됨"
        etHost.setText(Config.HOST)
        etPort.setText(Config.PORT.toString())
        view.findViewById<Button>(R.id.btnConnect).setOnClickListener {
            val host = etHost.text.toString().trim()
            val port = etPort.text.toString().trim().toIntOrNull()
            if (host.isEmpty() || port == null || port !in 1..65535) {
                Toast.makeText(this, "주소·포트를 확인하세요", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            SocketManager.updateHost(host, port)
            dialog.dismiss()
        }
        dialog.show()
    }

    override fun onDestroy() {
        super.onDestroy()
        SocketManager.removeUpdateListener(updateListener)
        releaseRunnable?.let { handler.removeCallbacks(it) }
        nsdHelperInstance?.stopDiscovery()
        nsdHelperInstance = null

        val serviceIntent = Intent(this, RobotConnectionService::class.java)
        stopService(serviceIntent)
        CommandState.reset()
    }

    companion object {
        private var nsdHelperInstance: NsdHelper? = null
    }
}
