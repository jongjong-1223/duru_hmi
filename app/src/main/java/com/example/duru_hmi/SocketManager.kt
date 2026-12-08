package com.example.duru_hmi

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.duru_hmi.model.*
import com.google.gson.Gson
import okhttp3.*
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * Singleton manager for WebSocket communication (장오토 SocketManager 구조 그대로: OkHttp, 3 s 재연결, enqueueRetry).
 * [장오토와 다름] 받는 메시지는 "type" 으로 나눈다 (docs/DESIGN.md 6.4).
 *  - C 명령: command(req, onResult) — ack 가 오면 onResult(ack), 재전송이 다 끝나도 없으면 onResult(null)
 *  - R 알림(param_snapshot, error_event): 받자마자 AppAck
 *  - 화면 갱신: addUpdateListener((type) -> Unit). type = 받은 메시지 type 또는 "connection". 메인 스레드에서 부른다
 *  - 마지막으로 연결에 성공한 주소를 저장한다 (init(context) 뒤 loadSavedHost())
 */
object SocketManager {
    private const val TAG = "SocketManager"
    private val gson = Gson()
    private val handler = Handler(Looper.getMainLooper())
    private var prefs: SharedPreferences? = null

    @Volatile private var localIp: String? = null
    @Volatile private var localPort: Int? = null

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        // 같은 LAN 이면 바로 붙는다 — 틀린 주소에 10 s(기본) 묶이지 않게
        .connectTimeout(3, TimeUnit.SECONDS)
        // Wi-Fi 가 말없이 끊기면 10~20 s 안에 실패로 보고 다시 찾는다 (python websockets 가 pong 자동 응답).
        // 너무 짧으면 잠깐 막힌 Wi-Fi 에도 끊겨 로봇이 link_lost 로 AUTO → MANUAL 이 된다
        .pingInterval(10, TimeUnit.SECONDS)
        .eventListener(object : okhttp3.EventListener() {
            override fun connectionAcquired(call: Call, connection: Connection) {
                try {
                    val socket = connection.socket()
                    localIp = socket.localAddress.hostAddress
                    localPort = socket.localPort
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to get local socket info", e)
                }
            }
        })
        .build()

    private var webSocket: WebSocket? = null
    private var isStarted = false
    private var isConnecting = false
    private var socketGeneration = 0L

    // 연속 실패 수. 홀수 번째 실패 뒤엔 핫스팟 고정 주소로 한 번 시도 (저장된 주소가 다른 네트워크 것이어도 붙게)
    private var failCount = 0

    private val reconnectRunnable = Runnable { connect() }
    private val statusWatchdog = Runnable {
        if (!CommandState.statusReady) {
            CommandState.keyBits = 0
            notifyUpdate("status")
        }
    }
    private val telemetryWatchdog = Runnable { notifyUpdate("telemetry") }
    private var pendingModeRequest: ModeRequest? = null
    private val modeTimeout = Runnable { finishMode(null) }

    private data class ModeRequest(
        val target: String,
        val startStamp: Long,
        val onResult: (Ack?) -> Unit,
        var ack: Ack? = null
    )

    // Retry Mechanism (장오토와 같음 + 결과 콜백)
    private val pendingRequests = mutableMapOf<String, PendingRequest>()

    data class PendingRequest(
        val msgId: String,
        val json: String,
        val command: String,
        var retryCount: Int = 0,
        val runnable: Runnable,
        val onResult: ((Ack?) -> Unit)?
    )

    // Listeners
    private val updateListeners = mutableListOf<(String) -> Unit>()

    fun addUpdateListener(l: (String) -> Unit) { synchronized(updateListeners) { updateListeners.add(l) } }
    fun removeUpdateListener(l: (String) -> Unit) { synchronized(updateListeners) { updateListeners.remove(l) } }

    private fun notifyUpdate(type: String) {
        val ls = synchronized(updateListeners) { updateListeners.toList() }
        ls.forEach { it.invoke(type) }
    }

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
    }

    /** 마지막으로 성공한 주소를 Config 에 넣는다 (mDNS 가 안 되는 핫스팟에서도 바로 붙게). */
    fun loadSavedHost() {
        val p = prefs ?: return
        p.getString(Config.PREF_HOST, null)?.let { Config.HOST = it }
        Config.PORT = p.getInt(Config.PREF_PORT, Config.PORT)
    }

    fun updateHost(newHost: String, newPort: Int) {
        if (Config.HOST == newHost && Config.PORT == newPort && (webSocket != null || isConnecting)) return
        AppLogger.log("Socket: Updating host to $newHost:$newPort")
        Config.HOST = newHost
        Config.PORT = newPort
        failCount = 0
        if (isStarted) {
            disconnectInternal()
            handler.removeCallbacks(reconnectRunnable)
            handler.postDelayed(reconnectRunnable, 500) // Small delay to let socket cleanup
        }
    }

    fun start() {
        if (!isStarted) {
            isStarted = true
            connect()
        }
    }

    fun stop() {
        isStarted = false
        handler.removeCallbacks(reconnectRunnable)
        disconnectInternal()

        // Clear all pending retries
        pendingRequests.values.forEach { handler.removeCallbacks(it.runnable) }
        pendingRequests.clear()

        synchronized(updateListeners) { updateListeners.clear() }
    }

    private fun disconnectInternal() {
        socketGeneration++
        webSocket?.let {
            it.close(1000, "User logout/Host change")
            AppLogger.log("Socket: Closing current connection")
        }
        webSocket = null
        isConnecting = false
        disconnected()
    }

    private fun disconnected() {
        CommandState.connected = false
        CommandState.clearRobotSession()
        handler.removeCallbacks(statusWatchdog)
        handler.removeCallbacks(telemetryWatchdog)
        finishMode(null)
        val requests = pendingRequests.values.toList()
        pendingRequests.clear()
        requests.forEach { handler.removeCallbacks(it.runnable); it.onResult?.invoke(null) }
        notifyUpdate("connection")
    }

    private fun connect() {
        if (!isStarted || webSocket != null || isConnecting) return

        isConnecting = true
        val generation = ++socketGeneration
        val host = if (failCount % 2 == 1 && Config.HOST != Config.HOTSPOT_HOST) Config.HOTSPOT_HOST else Config.HOST
        val url = "ws://$host:${Config.PORT}"
        AppLogger.log("Socket: Connecting to $url")

        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                handler.post {
                    if (socketGeneration != generation || !isStarted) {
                        ws.close(1000, null)
                        return@post
                    }
                    isConnecting = false
                    failCount = 0
                    if (host != Config.HOST) {
                        AppLogger.log("Socket: 핫스팟 주소로 붙음 — 주소를 $host 로 바꿈")
                        Config.HOST = host
                    }
                    CommandState.clearRobotSession()
                    CommandState.connected = true
                    val localInfo = if (localIp != null) "$localIp:$localPort" else "unknown"
                    AppLogger.log("Socket: Connected (Local: $localInfo -> Remote: ${Config.HOST}:${Config.PORT})")
                    prefs?.edit()?.putString(Config.PREF_HOST, Config.HOST)?.putInt(Config.PREF_PORT, Config.PORT)?.apply()
                    notifyUpdate("connection")
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handler.post {
                    if (socketGeneration == generation && ws === webSocket && CommandState.connected) {
                        processRobotMessage(text)
                    }
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                AppLogger.log("Socket: Closing ($reason)")
                ws.close(1000, null)
                connectionEnded(generation)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                connectionEnded(generation, "($host) ${t.message}")
            }
        })
    }

    private fun connectionEnded(generation: Long, error: String? = null) {
        handler.post {
            if (generation != socketGeneration) return@post
            socketGeneration++
            webSocket = null
            isConnecting = false
            disconnected()
            if (error != null) {
                failCount++
                AppLogger.log("Socket: Connection failed $error")
            }
            if (isStarted) {
                handler.removeCallbacks(reconnectRunnable)
                handler.postDelayed(reconnectRunnable, Config.RECONNECT_DELAY_MS)
            }
        }
    }

    private fun processRobotMessage(text: String) {
        try {
            val json = org.json.JSONObject(text)
            when (val type = json.optString("type")) {
                "status" -> {
                    val s = gson.fromJson(text, DuruStatus::class.java)
                    val old = CommandState.status
                    if (s.stateStampNs < old.stateStampNs) return
                    if (old.state != s.state || old.inError != s.inError) {
                        AppLogger.rx("State: ${s.state}" + if (s.inError) " (에러: ${s.errorReason})" else "")
                    }
                    if (old.estop != s.estop && s.estop != null) AppLogger.rx("비상정지: ${s.estop}")
                    CommandState.status = s
                    if (s.stateValid && s.stateStampNs > old.stateStampNs) {
                        CommandState.statusReceivedAt = SystemClock.elapsedRealtime()
                        handler.removeCallbacks(statusWatchdog)
                        handler.postDelayed(statusWatchdog, Config.STATUS_TIMEOUT_MS + 1)
                    }
                    if (!CommandState.canDrive()) CommandState.keyBits = 0
                    confirmMode()
                }
                "telemetry" -> {
                    CommandState.addTelemetry(gson.fromJson(text, Telemetry::class.java))
                    handler.removeCallbacks(telemetryWatchdog)
                    handler.postDelayed(telemetryWatchdog, Config.STATUS_TIMEOUT_MS + 1)
                }
                "diagnostics" -> {
                    CommandState.lastDiagnostics = gson.fromJson(text, Diagnostics::class.java)
                    CommandState.diagnosticsReceivedAt = SystemClock.elapsedRealtime()
                }
                "ack" -> {
                    val ack = gson.fromJson(text, Ack::class.java)
                    val req = ack.msgId?.let { pendingRequests.remove(it) }
                    if (req != null) {
                        handler.removeCallbacks(req.runnable)
                        AppLogger.rx("Ack ${req.command}: " + if (ack.accepted) "수락" else "거부 (${ack.reason})")
                        req.onResult?.invoke(ack)
                    }
                }
                "hello" -> {
                    val h = gson.fromJson(text, Hello::class.java)
                    CommandState.robotProtocol = h.protocol
                    AppLogger.rx("Hello: ${h.robot} (protocol ${h.protocol}, state ${h.state})")
                    if (!CommandState.protocolOk) {
                        AppLogger.log("Error: protocol mismatch (app ${Config.PROTOCOL}, robot ${h.protocol})")
                    }
                }
                "param_snapshot" -> {
                    val p = gson.fromJson(text, ParamSnapshot::class.java)
                    p.msgId?.let { send(AppAck(msgId = it)) }
                    if (p.revision < (CommandState.paramSnapshot?.revision ?: 0L)) return
                    CommandState.paramSnapshot = p
                    AppLogger.rx("Param snapshot (${p.values.size} values)")
                }
                "error_event" -> {
                    val e = gson.fromJson(text, ErrorEvent::class.java)
                    e.msgId?.let { send(AppAck(msgId = it)) }
                    // 재전송·재접속 때 같은 사건이 다시 올 수 있다 → msg_id 로 한 번만 기록
                    if (CommandState.getEvents().none { it.event.msgId == e.msgId }) {
                        CommandState.addEvent(e)
                        AppLogger.rx("Event ${e.kind}: ${e.reason}")
                    } else {
                        return
                    }
                }
                else -> {
                    if (type.isNotEmpty()) AppLogger.log("Unknown Msg Type: $type")
                    return
                }
            }
            notifyUpdate(json.optString("type"))
        } catch (e: Exception) {
            AppLogger.log("Error parsing message: ${e.message}")
            Log.e(TAG, "Parsing error", e)
        }
    }

    /**
     * Sends a stream message (heartbeat, drive, app_ack) — no retry.
     * C 명령은 command() 로 보낸다.
     */
    fun send(request: RobotRequest) {
        if (request is CommandRequest) {
            command(request)
            return
        }
        sendRaw(gson.toJson(request))
    }

    /** 지금 조이스틱 값을 보낸다 (바뀔 때 즉시 + 원점이 아닌 동안 RobotConnectionService 가 0.1 s 마다). */
    fun sendDrive() {
        val kb = if (CommandState.canDrive()) CommandState.keyBits else 0
        send(DriveRequest(keyBits = kb, speedBits = CommandState.speedBits))
    }

    /** 지금 인장/수축 버튼 값을 보낸다 (바뀔 때 즉시 + 누르는 동안 RobotConnectionService 가 0.1 s 마다). */
    fun sendJog() {
        val dir = if (CommandState.canJog()) CommandState.jogDir else 0
        send(JogRequest(dir = dir))
    }

    fun requestMode(target: String, onResult: (Ack?) -> Unit) {
        if (!CommandState.statusReady || pendingModeRequest != null) return
        val request = ModeRequest(target, CommandState.status.stateStampNs, onResult)
        pendingModeRequest = request
        CommandState.pendingMode = target
        if (CommandState.keyBits != 0) {
            CommandState.keyBits = 0
            sendDrive()
        }
        notifyUpdate("status")
        command(SetModeRequest(msgId = generateId(), target = target)) { ack ->
            if (pendingModeRequest !== request) return@command
            if (ack == null || !ack.accepted) {
                finishMode(ack)
            } else {
                request.ack = ack
                handler.postDelayed(modeTimeout, 2500L)
                confirmMode()
            }
        }
    }

    private fun confirmMode() {
        val request = pendingModeRequest ?: return
        val ack = request.ack ?: return
        val status = CommandState.status
        if (CommandState.statusReady && status.stateStampNs > request.startStamp &&
            status.state == request.target) finishMode(ack)
    }

    private fun finishMode(ack: Ack?) {
        val request = pendingModeRequest ?: return
        pendingModeRequest = null
        CommandState.pendingMode = null
        handler.removeCallbacks(modeTimeout)
        request.onResult(ack)
        notifyUpdate("status")
    }

    /**
     * C 명령을 보내고 ack 를 기다린다 (msg_id 로 1 s × 3 재전송, 비상정지는 0.2 s × 15).
     * 로봇은 같은 msg_id 를 다시 실행하지 않고 같은 ack 를 보낸다.
     *
     * @param onResult ack 가 오면 그 ack, 끝내 안 오면 null (메인 스레드)
     */
    fun command(req: CommandRequest, onResult: ((Ack?) -> Unit)? = null) {
        val json = gson.toJson(req)
        val desc = when (req) {
            is SetModeRequest -> "set_mode ${req.target}"
            is ActionRequest -> "action ${req.name}"
            is PowerRequest -> "power ${req.action}"
            else -> req.type
        }
        AppLogger.tx("$desc [ID: ${req.msgId}]")
        val timeout = when (req) {
            is EstopRequest -> Config.ESTOP_RETRY_MS
            is ParamSetRequest, is ParamResetRequest -> 2500L
            is SetModeRequest -> 2000L       // MANUAL 은 로봇이 비상정지를 먼저 풀어서 몇 초 걸릴 수 있다
            else -> Config.RETRY_TIMEOUT_MS
        }
        enqueueRetry(
            req.msgId, json, desc,
            timeout,
            if (req is EstopRequest) Config.ESTOP_MAX_RETRIES else Config.MAX_RETRIES,
            onResult
        )
    }

    private fun sendRaw(json: String): Boolean {
        Log.d(TAG, ">>> Sending: $json")
        val ws = webSocket
        if (ws == null || !CommandState.connected) {
            Log.e(TAG, "Socket not connected")
            return false
        }
        return ws.send(json)
    }

    private fun enqueueRetry(
        msgId: String, json: String, cmdName: String, timeoutMs: Long, maxRetries: Int, onResult: ((Ack?) -> Unit)?
    ) {
        val runnable = object : Runnable {
            override fun run() {
                val req = pendingRequests[msgId] ?: return
                if (req.retryCount < maxRetries) {
                    req.retryCount++
                    AppLogger.tx("Retry ($cmdName) ${req.retryCount}/$maxRetries")
                    sendRaw(json)
                    handler.postDelayed(this, timeoutMs)
                } else {
                    pendingRequests.remove(msgId)
                    AppLogger.log("Error: No response for $cmdName")
                    onResult?.invoke(null)
                }
            }
        }

        pendingRequests[msgId] = PendingRequest(msgId, json, cmdName, 0, runnable, onResult)
        sendRaw(json)
        handler.postDelayed(runnable, timeoutMs)
    }

    fun generateId() = UUID.randomUUID().toString().substring(0, 8)
}
