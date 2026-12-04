package com.example.duru_hmi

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
    @Volatile var pendingMode: String? = null // 요청 중인 모드 (ack 오면 null)
    @Volatile var lastTelemetry: Telemetry? = null
    @Volatile var lastDiagnostics: Diagnostics? = null
    @Volatile var paramSnapshot: ParamSnapshot? = null

    val currentState: String get() = status.state
    val protocolOk: Boolean get() = robotProtocol.isEmpty() || robotProtocol == Config.PROTOCOL

    /** 조이스틱을 받아도 되는가: 연결됨 + 프로토콜 같음 + MANUAL. */
    fun canDrive(): Boolean = connected && protocolOk && status.state == "MANUAL"

    // ── 텔레메트리 기록 (그래프 60 s, 지도 자취 10 s) ──
    data class TelemetryPoint(val timeMs: Long, val tlm: Telemetry)
    private val tlmHistory = ArrayDeque<TelemetryPoint>()

    fun addTelemetry(t: Telemetry) {
        lastTelemetry = t
        val now = System.currentTimeMillis()
        synchronized(tlmHistory) {
            tlmHistory.addLast(TelemetryPoint(now, t))
            while (tlmHistory.isNotEmpty() && now - tlmHistory.first().timeMs > Config.GRAPH_HISTORY_MS) {
                tlmHistory.removeFirst()
            }
        }
    }

    fun getTelemetryHistory(): List<TelemetryPoint> = synchronized(tlmHistory) { tlmHistory.toList() }

    /** 최근 TRAIL_MS 동안 앞차 위치 (추정 OK 인 것만). */
    fun getLeaderTrail(): List<Pair<Double, Double>> {
        val now = System.currentTimeMillis()
        return getTelemetryHistory()
            .filter { now - it.timeMs <= Config.TRAIL_MS && it.tlm.leader?.status == "OK" }
            .mapNotNull { p -> p.tlm.leader?.let { Pair(it.dx, it.dy) } }
    }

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
        robotProtocol = ""
        status = DuruStatus()
        keyBits = 0
        speedBits = SPEED_MED
        pendingMode = null
        lastTelemetry = null
        lastDiagnostics = null
        paramSnapshot = null
        synchronized(tlmHistory) { tlmHistory.clear() }
        synchronized(events) { events.clear() }
        AppLogger.clear()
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
