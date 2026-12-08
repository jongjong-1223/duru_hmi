package com.example.duru_hmi

import android.os.SystemClock
import com.example.duru_hmi.model.*

/**
 * Global shared state for the application (장오토 CommandState 자리).
 * 로봇이 정하는 것(상태·진단·텔레메트리)은 받은 그대로 두고, 앱이 정하는 것은 조이스틱(keyBits·speedBits)뿐이다.
 * [장오토와 다름] sw_bits 로 모드를 계속 요청하지 않는다 → 모드 요청은 set_mode 명령 1번 (ack 로 결과).
 */
object CommandState {
    // key_bits — 장오토와 같은 one-hot (한 방향만, 대각선 없음)
    const val KEY_FRONT = 0b1000
    const val KEY_BACK  = 0b0100
    const val KEY_LEFT  = 0b0010
    const val KEY_RIGHT = 0b0001
    // speed_bits — 장오토 앱 속도 바와 같다 (위 FAST, 아래 SLOW). 레버 각도는 로봇 app_bridge 설정 4/6/8°
    const val SPEED_FAST = 0b001
    const val SPEED_MED  = 0b010
    const val SPEED_SLOW = 0b100

    @Volatile var connected = false
    @Volatile var robotProtocol = ""          // hello 로 받은 값 (빈 값 = 아직 모름)
    @Volatile var status = DuruStatus()
    @Volatile var keyBits = 0
    @Volatile var speedBits = SPEED_MED
    @Volatile var jogDir = 0                  // 인장/수축 버튼 (1 / -1 / 0)
    @Volatile var pendingMode: String? = null // 요청 중인 모드 (ack 오면 null)
    @Volatile var lastTelemetry: Telemetry? = null
    @Volatile var lastDiagnostics: Diagnostics? = null     // 연결이 끊겨도 남긴다 (진단 탭이 '연결 안 됨'으로 표시)
    @Volatile var diagnosticsReceivedAt = 0L
    @Volatile var paramSnapshot: ParamSnapshot? = null
    @Volatile var statusReceivedAt = 0L
    @Volatile private var telemetryReceivedAt = 0L

    val currentState: String get() = status.state
    val protocolOk: Boolean get() = robotProtocol == Config.PROTOCOL
    val statusReady: Boolean get() = connected && protocolOk && status.stateValid &&
        SystemClock.elapsedRealtime() - statusReceivedAt <= Config.STATUS_TIMEOUT_MS

    fun canDrive(): Boolean = statusReady && status.state == "MANUAL" &&
        !status.inError && status.estop != true && pendingMode == null && jogDir == 0

    /** 인장/수축 버튼: AUTO·비상정지·모드 요청 중·조이스틱 조작 중이 아니면 (INIT·MANUAL·ERROR). */
    fun canJog(): Boolean = statusReady && status.state != "AUTO" &&
        status.estop != true && pendingMode == null && keyBits == 0

    /** 진단이 최신인가 (로봇은 1 Hz 로 보낸다). */
    val diagnosticsFresh: Boolean get() = connected && lastDiagnostics != null &&
        SystemClock.elapsedRealtime() - diagnosticsReceivedAt <= 3_000L

    // ── 텔레메트리 기록 (그래프 60 s). 연결이 끊겨도 지우지 않는다 (그래프가 멈춘 채 남음) ──
    data class TelemetryPoint(val timeMs: Long, val tlm: Telemetry)
    private val tlmHistory = ArrayDeque<TelemetryPoint>()

    fun addTelemetry(t: Telemetry) {
        val time = if (t.clockNs > 0L) t.clockNs / 1_000_000 else (t.t * 1000).toLong()
        lastTelemetry = t
        telemetryReceivedAt = SystemClock.elapsedRealtime()
        synchronized(tlmHistory) {
            if (tlmHistory.isNotEmpty() && time < tlmHistory.last().timeMs) tlmHistory.clear()
            tlmHistory.addLast(TelemetryPoint(time, t))
            while (tlmHistory.isNotEmpty() && time - tlmHistory.first().timeMs > Config.GRAPH_HISTORY_MS) {
                tlmHistory.removeFirst()
            }
        }
    }

    fun getTelemetryHistory(): List<TelemetryPoint> = synchronized(tlmHistory) { tlmHistory.toList() }

    /** 그래프 '초기화' 버튼. */
    fun clearTelemetryHistory() = synchronized(tlmHistory) { tlmHistory.clear() }

    fun graphNowMs(): Long = synchronized(tlmHistory) {
        val latest = tlmHistory.lastOrNull()?.timeMs ?: return@synchronized 0L
        latest + (SystemClock.elapsedRealtime() - telemetryReceivedAt).coerceIn(0L, 1_000L)
    }

    fun mapTelemetry(): Telemetry? = lastTelemetry
        ?.takeIf { connected && SystemClock.elapsedRealtime() - telemetryReceivedAt <= Config.STATUS_TIMEOUT_MS }
        ?.let { if (statusReady && status.state == "AUTO") it else it.copy(leader = null, paths = null) }

    // ── 사건 (error_event) ──
    data class EventEntry(val timeMs: Long, val event: ErrorEvent)
    private val events = mutableListOf<EventEntry>()
    private const val MAX_EVENTS = 50

    fun addEvent(e: ErrorEvent) {
        synchronized(events) {
            events.add(0, EventEntry(System.currentTimeMillis(), e))
            if (events.size > MAX_EVENTS) events.removeAt(events.size - 1)
        }
    }

    fun getEvents(): List<EventEntry> = synchronized(events) { events.toList() }

    /**
     * Resets all shared states to default values.
     */
    fun reset() {
        connected = false
        clearRobotSession()
        lastDiagnostics = null
        clearTelemetryHistory()
        synchronized(events) { events.clear() }
        AppLogger.clear()
    }

    fun clearRobotSession() {
        robotProtocol = ""
        status = DuruStatus()
        statusReceivedAt = 0L
        keyBits = 0
        speedBits = SPEED_MED
        jogDir = 0
        pendingMode = null
        lastTelemetry = null
        paramSnapshot = null
        // lastDiagnostics·그래프 기록은 남긴다 (끊긴 동안 마지막 상태를 보여 줌). 로봇 시계가 뒤로 가면 addTelemetry 가 지움
    }

    fun keyToDesc(key: Int) = when (key) {
        KEY_FRONT -> "전진"; KEY_BACK -> "후진"; KEY_LEFT -> "좌선회"; KEY_RIGHT -> "우선회"; else -> "정지"
    }

    fun speedToDesc(speed: Int) = when (speed) {
        SPEED_FAST -> "FAST"; SPEED_SLOW -> "SLOW"; else -> "MED"
    }

    /** 진단 레벨 → 글자 */
    fun levelName(level: Int) = when (level) {
        0 -> "OK"; 1 -> "WARN"; 2 -> "ERROR"; 3 -> "STALE"; else -> "?"
    }
}
