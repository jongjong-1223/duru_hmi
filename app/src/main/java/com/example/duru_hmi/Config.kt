package com.example.duru_hmi

/** Central place for the Raspberry Pi endpoints and timing (docs/DESIGN.md 6절). */
object Config {
    /** The resolved IP address of the robot. Updated via NSD or manual entry. */
    @Volatile
    var HOST: String = "192.168.4.1" // Default fallback

    /** The resolved Port of the robot. Updated via NSD or manual entry. */
    @Volatile
    var PORT: Int = 8887 // Default fallback

    /** The service type for mDNS discovery (로봇 app_bridge 의 _robot._tcp.local. 과 같아야 함). */
    const val SERVICE_TYPE = "_robot._tcp."

    /** Delay before attempting to reconnect WebSocket. */
    const val RECONNECT_DELAY_MS = 3000L

    /** Computes the URL dynamically based on the current HOST and PORT. */
    val WS_URL: String
        get() = "ws://$HOST:$PORT"

    /** 로봇 hello 의 protocol 과 같아야 조작할 수 있다. */
    const val PROTOCOL = "duru-1"

    const val HEARTBEAT_PERIOD_MS = 500L   // 로봇은 1.5 s 동안 없으면 연결 끊김으로 본다
    const val DRIVE_PERIOD_MS = 100L       // 조이스틱이 원점이 아닌 동안 재전송 (로봇은 0.35 s 끊기면 원점)
    const val RETRY_TIMEOUT_MS = 1000L     // C 명령 재전송 간격
    const val MAX_RETRIES = 3
    const val ESTOP_RETRY_MS = 200L        // 비상정지는 ack 가 올 때까지 빠르게 재전송
    const val ESTOP_MAX_RETRIES = 15       // 3 s
    const val RELEASE_HOLD_MS = 2000L      // 비상정지 해제 버튼은 2 s 길게 눌러야 보낸다

    const val GRAPH_HISTORY_MS = 60_000L   // 그래프 보관
    const val TRAIL_MS = 10_000L           // 지도의 앞차 자취

    // 마지막으로 연결에 성공한 주소 (SharedPreferences)
    const val PREFS = "duru_hmi"
    const val PREF_HOST = "last_host"
    const val PREF_PORT = "last_port"
}
