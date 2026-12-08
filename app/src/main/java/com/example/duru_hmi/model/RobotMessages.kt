package com.example.duru_hmi.model

import com.google.gson.annotations.SerializedName

/*
 * 두루 앱 ↔ 로봇 메시지 (프로토콜 "duru-1", docs/DESIGN.md 6절, 로봇 쪽 duru_hmi/protocol.py·app_bridge.py).
 * [장오토와 다름] 모든 메시지에 "type". 신뢰성 등급:
 *  - S 스트림: Heartbeat, DriveRequest, JogRequest (앱→로봇) / DuruStatus, Telemetry, Diagnostics (로봇→앱)
 *  - C 명령: CommandRequest (msg_id → 로봇이 Ack). SocketManager 가 1 s × 3 재전송 (비상정지는 0.2 s)
 *    비상정지 해제는 따로 없다: set_mode MANUAL 이 비상정지를 풀고 MANUAL 로 (로봇 app_bridge, 2026-12-07)
 *  - R 알림: ParamSnapshot, ErrorEvent (msg_id → 앱이 AppAck)
 * Gson 이 생성자를 부르도록 모든 필드에 기본값을 둔다 (빠진 필드가 null 로 들어오지 않게).
 */

/** Base interface for all messages sent to the robot. */
interface RobotRequest

/** C 등급 명령: 로봇이 같은 msg_id 로 ack 를 보낸다. */
interface CommandRequest : RobotRequest {
    val type: String
    val msgId: String
}

// ── 앱 → 로봇 ──

data class Heartbeat(
    @SerializedName("type") val type: String = "heartbeat",
    @SerializedName("t") val t: Long = System.currentTimeMillis()
) : RobotRequest

/** 조이스틱. key_bits·speed_bits 값은 장오토와 같다 (CommandState.KEY_*, SPEED_*). */
data class DriveRequest(
    @SerializedName("type") val type: String = "drive",
    @SerializedName("key_bits") val keyBits: Int,
    @SerializedName("speed_bits") val speedBits: Int
) : RobotRequest

/** 레버 조그 (인장/수축 버튼). dir 1 = 인장, -1 = 수축, 0 = 멈춤. 로봇이 ACT 100 % 개루프 (호밍 불필요). */
data class JogRequest(
    @SerializedName("type") val type: String = "jog",
    @SerializedName("dir") val dir: Int
) : RobotRequest

data class SetModeRequest(
    @SerializedName("type") override val type: String = "set_mode",
    @SerializedName("msg_id") override val msgId: String,
    @SerializedName("target") val target: String
) : CommandRequest

/** name: "home" */
data class ActionRequest(
    @SerializedName("type") override val type: String = "action",
    @SerializedName("msg_id") override val msgId: String,
    @SerializedName("name") val name: String
) : CommandRequest

data class EstopRequest(
    @SerializedName("type") override val type: String = "estop",
    @SerializedName("msg_id") override val msgId: String
) : CommandRequest

/** 라즈베리파이 종료·재부팅. action = "shutdown" | "reboot". 로봇은 AUTO·시뮬에서 거부. */
data class PowerRequest(
    @SerializedName("type") override val type: String = "power",
    @SerializedName("msg_id") override val msgId: String,
    @SerializedName("action") val action: String
) : CommandRequest

data class ParamSetRequest(
    @SerializedName("type") override val type: String = "param_set",
    @SerializedName("msg_id") override val msgId: String,
    @SerializedName("values") val values: Map<String, Double>
) : CommandRequest

/** names 가 비면 전체 기본값 복원. */
data class ParamResetRequest(
    @SerializedName("type") override val type: String = "param_reset",
    @SerializedName("msg_id") override val msgId: String,
    @SerializedName("names") val names: List<String> = emptyList()
) : CommandRequest

/** R 등급 메시지 확인. */
data class AppAck(
    @SerializedName("type") val type: String = "app_ack",
    @SerializedName("msg_id") val msgId: String
) : RobotRequest

// ── 로봇 → 앱 ──

data class Hello(
    @SerializedName("protocol") val protocol: String = "",
    @SerializedName("robot") val robot: String = "",
    @SerializedName("state") val state: String = ""
)

data class Ack(
    @SerializedName("msg_id") val msgId: String? = null,
    @SerializedName("accepted") val accepted: Boolean = false,
    @SerializedName("reason") val reason: String = "",
    @SerializedName("state") val state: String? = null,
    @SerializedName("applied") val applied: List<String> = emptyList(),          // param_set/reset
    @SerializedName("need_restart") val needRestart: List<String> = emptyList(),
    @SerializedName("param_revision") val paramRevision: Long = 0L
)

/** 2 Hz + 바뀔 때. diag = 그룹 → 레벨 (0 OK, 1 WARN, 2 ERROR, 3 STALE). */
data class DuruStatus(
    @SerializedName("state") val state: String = "",
    @SerializedName("state_valid") val stateValid: Boolean = false,
    @SerializedName("state_stamp_ns") val stateStampNs: Long = 0L,
    @SerializedName("in_error") val inError: Boolean = false,
    @SerializedName("error_reason") val errorReason: String = "",
    @SerializedName("estop") val estop: Boolean? = null,
    @SerializedName("home_ok") val homeOk: Boolean? = null,
    @SerializedName("pcb_link") val pcbLink: Boolean = false,
    @SerializedName("mux") val mux: String = "",
    @SerializedName("mpc_state") val mpcState: String = "",
    @SerializedName("stop_seq") val stopSeq: String = "",
    @SerializedName("link_alive") val linkAlive: Boolean = false,
    @SerializedName("diag") val diag: Map<String, Int> = emptyMap()
)

/** 뒷차 기준 앞차 상대 자세 (x 앞, y 왼쪽, 반시계 +). */
data class LeaderTlm(
    @SerializedName("status") val status: String = "",
    @SerializedName("dx") val dx: Double = 0.0,
    @SerializedName("dy") val dy: Double = 0.0,
    @SerializedName("dpsi") val dpsi: Double = 0.0,
    @SerializedName("gap") val gap: Double = 0.0,
    @SerializedName("v") val v: Double = 0.0,
    @SerializedName("omega") val omega: Double = 0.0,
    @SerializedName("stamp_ns") val stampNs: Long = 0L
)

/** 순서 I1-R1, I1-R2, I2-R1, I2-R2 [m]. */
data class UwbTlm(
    @SerializedName("r") val r: List<Double> = emptyList(),
    @SerializedName("valid") val valid: List<Boolean> = emptyList(),
    @SerializedName("status") val status: Int? = null,
    @SerializedName("dx") val dx: Double? = null,
    @SerializedName("dy") val dy: Double? = null,
    @SerializedName("dpsi") val dpsi: Double? = null,
    @SerializedName("stamp_ns") val stampNs: Long = 0L
)

data class FollowerMotion(
    @SerializedName("stamp_ns") val stampNs: Long = 0L,
    @SerializedName("v") val v: Double? = null,
    @SerializedName("omega") val omega: Double? = null
)

data class MpcPaths(
    @SerializedName("stamp_ns") val stampNs: Long = 0L,
    @SerializedName("frame_id") val frameId: String = "",
    @SerializedName("leader_path") val leaderPath: List<List<Double>>? = null,
    @SerializedName("reference") val reference: List<List<Double>>? = null,
    @SerializedName("predicted_path") val predictedPath: List<List<Double>>? = null
)

/** 레버 [deg, + = 전진]. turn = "S" | "L" | "R". */
data class LeverTlm(
    @SerializedName("cmd") val cmd: Double? = null,
    @SerializedName("mode") val mode: Int? = null,
    @SerializedName("turn") val turn: String? = null,
    @SerializedName("actual") val actual: Double? = null
)

/** MPC 추종 오차 (AUTO). 지금 목표점 방향 기준: lon + = 뒤처짐, lat + = 뒷차가 오른쪽, psi = 목표 − 뒷차 [rad]. */
data class MpcErrTlm(
    @SerializedName("lon") val lon: Double = 0.0,
    @SerializedName("lat") val lat: Double = 0.0,
    @SerializedName("psi") val psi: Double = 0.0,
    @SerializedName("stamp_ns") val stampNs: Long = 0L
)

/** 10 Hz. hz 키: uwb, pcb, leader (앱 표시 없음). */
data class Telemetry(
    @SerializedName("t") val t: Double = 0.0,
    @SerializedName("clock_ns") val clockNs: Long = 0L,
    @SerializedName("leader") val leader: LeaderTlm? = null,
    @SerializedName("uwb") val uwb: UwbTlm? = null,
    @SerializedName("follower") val follower: FollowerMotion? = null,
    @SerializedName("paths") val paths: MpcPaths? = null,
    @SerializedName("lever") val lever: LeverTlm? = null,
    @SerializedName("mpc_err") val mpcErr: MpcErrTlm? = null,
    @SerializedName("hz") val hz: Map<String, Double> = emptyMap(),
    @SerializedName("mpc_ms") val mpcMs: Double? = null
)

/** items 한 줄 = [항목, 레벨, 메시지]. */
data class DiagGroup(
    @SerializedName("level") val level: Int = 3,
    @SerializedName("items") val items: List<List<Any>> = emptyList()
)

data class Diagnostics(
    @SerializedName("groups") val groups: Map<String, DiagGroup> = emptyMap()
)

data class CarrierGeo(
    @SerializedName("length_m") val lengthM: Double = 2.3,
    @SerializedName("width_m") val widthM: Double = 1.2,
    @SerializedName("tag_i1_xyz") val tagI1: List<Double> = listOf(-1.15, 0.55, 0.0),
    @SerializedName("tag_i2_xyz") val tagI2: List<Double> = listOf(-1.15, -0.55, 0.0)
)

data class FollowerGeo(
    @SerializedName("length_m") val lengthM: Double = 2.3,
    @SerializedName("width_m") val widthM: Double = 1.2,
    @SerializedName("anchor_r1_xyz") val anchorR1: List<Double> = listOf(1.15, 0.55, 0.0),
    @SerializedName("anchor_r2_xyz") val anchorR2: List<Double> = listOf(1.15, -0.55, 0.0)
)

/** 센서 장착 위치 (duru_description vehicle_geometry.yaml). 지도 그리기에 쓴다. */
data class Geometry(
    @SerializedName("measured") val measured: Boolean = false,
    @SerializedName("carrier") val carrier: CarrierGeo = CarrierGeo(),
    @SerializedName("follower") val follower: FollowerGeo = FollowerGeo()
)

/** 파라미터 표시 정보. choices 가 있으면 그 값만. */
data class ParamMeta(
    @SerializedName("label") val label: String = "",
    @SerializedName("unit") val unit: String = "",
    @SerializedName("group") val group: String = "",
    @SerializedName("choices") val choices: List<Double> = emptyList(),
    @SerializedName("desc") val desc: String = ""
)

/** R 등급. 값·기본값·범위·live(false = UWB 측위는 바로 처음부터, 추정기는 다음 AUTO 부터)·표시 정보·바꿀 수 있는 상태. */
data class ParamSnapshot(
    @SerializedName("msg_id") val msgId: String? = null,
    @SerializedName("revision") val revision: Long = 0L,
    @SerializedName("values") val values: Map<String, Double> = emptyMap(),
    @SerializedName("limits") val limits: Map<String, List<Double>> = emptyMap(),
    @SerializedName("defaults") val defaults: Map<String, Double> = emptyMap(),
    @SerializedName("live") val live: Map<String, Boolean> = emptyMap(),
    @SerializedName("meta") val meta: Map<String, ParamMeta> = emptyMap(),
    @SerializedName("editable_states") val editableStates: List<String> = emptyList(),
    @SerializedName("geometry") val geometry: Geometry? = null,
    @SerializedName("levels") val levels: Map<String, Double> = emptyMap()
)

/** R 등급. kind = "error" (ERROR 진입) | "link_lost" (AUTO 중 앱 끊김 → MANUAL) | "pause" (MPC 일시정지, AUTO 유지). */
data class ErrorEvent(
    @SerializedName("msg_id") val msgId: String? = null,
    @SerializedName("kind") val kind: String = "",
    @SerializedName("state") val state: String = "",
    @SerializedName("reason") val reason: String = "",
    @SerializedName("group") val group: String = "",
    @SerializedName("t") val t: Double = 0.0
)
