# 두루 상태머신 · 진단 · 정지 시퀀스 · HMI 연동 설계안 (v0.3, 2026-12-05)

레퍼런스: `jangauto_gz_ws` (`jangauto_mission`, `jangauto_hmi`), `jangauto_hmi` 앱. 장오토와 다르게 한 곳은 **[변경]** 으로 표시하고 이유를 적는다.

v0.1 → v0.2 바뀐 것: 진단은 각 노드 안에서 낸다 (장오토 방식) / 정지 시퀀스를 하위 제어기(`pcb_bridge_real`)로 옮긴다 / 조이스틱·속도 바·지도를 유지한다 / 레버 단계 버튼과 조작권은 뺀다 / ERROR 해제와 AUTO 연결 끊김 규칙을 확정했다.

v0.2 → v0.3 바뀐 것: 후진 정지 시퀀스 추가 / 속도 단 확정(후진 허용) / 진단 그룹을 수동 운전에 필요한 것(Drive·System)과 자동에만 필요한 것(Sensors·Perception·MPC)으로 나누고, 준비 조건과 ERROR 해제는 앞쪽만 본다 / 조이스틱은 전진·후진·좌선회·우선회 4가지뿐 (대각선 없음).

---

## 1. 전체 구조

```
 [Android 앱 duru_hmi]
        │  WebSocket ws://<pi>:8887  (mDNS _robot._tcp, IP 직접 입력)
        ▼
 duru_hmi/app_bridge ──(srv)── /duru_mission/set_mode ──▶ mission_state_machine (YASMIN)
   │ /drive_cmd_manual                                      │ /robot_status (INIT|MANUAL|AUTO|ERROR)
   │ /app/link_alive ─────────────────────────────────────▶ │ /drive_mux/mode, AUTO 동안 /mpc/follow goal (액션)
   │                                                        ▲ /duru_mission/error
   ▼                                                        │
 drive_mux ── /drive_cmd_out ──▶ pcb_bridge_real    mission_diagnostics_monitor
 (mpc / manual 중 하나)           ├ 정지 시퀀스 (새)          ▲ /diagnostics_agg
                                 └ PCB                diagnostic_aggregator
                                                            ▲ /diagnostics
                 각 노드의 diagnostic_updater (pcb_bridge_real, uwb_pcb_real, imu_real, jones_estimator, drive_mux, app_bridge, system_monitor)
```

| 패키지 / 노드 | 새로? | 역할 | 레퍼런스 |
|---|---|---|---|
| `duru_mission/mission_state_machine.py` | 새 | 4상태 YASMIN, `/robot_status`, 모드에 맞춰 mux·MPC 설정 | `jangauto_mission/mission_state_machine.py` |
| `duru_mission/mission_diagnostics_monitor.py` | 새 | 상태별 에러 그룹 판정 → `/duru_mission/error` | 같은 파일 |
| `duru_mission/config/diagnostic_analyzers.yaml` | 새 | 진단을 그룹으로 묶기 | 같은 파일 |
| `duru_mission/system_monitor.py` | 새 | Pi 온도·저전압 진단 | — |
| `duru_hmi/app_bridge.py` (ROS 패키지) | 새 | WebSocket ↔ ROS, 조이스틱 → `/drive_cmd_manual` | `jangauto_hmi/app_websocket_bridge.py` |
| `duru_msg/srv/SetMode.srv` | 새 | 모드 요청 handshake | — |
| `pcb_bridge_real` (+ `stop_sequence.py`) | 수정 | **정지 시퀀스 내장**, 진단 | `duru_mpc/stop.py` 에서 옮김 |
| `mpc_node` (`stop.py`) | 수정 | 정지 시퀀스 제거 → 속도 0 지령만, 진단, 실행 중 파라미터 변경 | — |
| `jones_estimator`, `imu_real`, `drive_mux` | 수정 | 진단, (추정기) 실행 중 파라미터 변경·UWB 높이 차 | — |

- 기존 웹 HMI(`check/hmi`)는 쓰지 않는다.
- 상태머신이 생기면 `pcb_bridge_real` 의 `require_robot_status: true`, `driving_states: [MANUAL, AUTO]` 로 켠다.
- 알고리즘 설계자(사용자)가 직접 고친다. 팀 저장소에는 브랜치 + PR 로 올린다.

---

## 2. 상태머신

### 2.1 상태

| 상태 | 뜻 | 지령 |
|---|---|---|
| `INIT` 준비 | 부팅 직후. 준비 조건(2.3)이 모두 OK 가 될 때까지 | mux MANUAL, 수동 입력 무시 → 속도 0 |
| `MANUAL` 수동 | 앱 조이스틱으로 조작 | mux MANUAL, 추종 goal 없음 (MPC 멈춤) |
| `AUTO` 자동 | 추정기 + MPC 추종 | mux AUTO, 추종 goal (`/mpc/follow`, 들어갈 때 보내고 나갈 때 cancel) |
| `ERROR` 에러 | 진단이 에러로 판단 | mux MANUAL, 수동 입력 무시 → 속도 0 → 하위 제어기가 정지 시퀀스 |

정지는 모두 **속도 0 지령** 하나로 한다. 정지 시퀀스는 하위 제어기의 일이다(4절). 그래서 상태머신은 지령을 0 으로 두기만 하면 된다.

### 2.2 전이

```
        준비 조건 모두 OK (자동)
 INIT ─────────────────────────▶ MANUAL ◀── set_mode MANUAL / 앱 연결 끊김 ── AUTO
   │                               │  ───── set_mode AUTO (자동 조건) ────────▶ │
   │                               │                                            │
   └──── 진단 ERROR ──────────▶  ERROR  ◀──────────── 진단 ERROR ───────────────┘
                                   │
                                   └── set_mode MANUAL (원인 해소 + 수동 조건) ──▶ MANUAL
```

| 현재 → 목표 | 조건 | 거부 사유 예 |
|---|---|---|
| INIT → MANUAL | **자동**. 준비 조건(2.3) 모두 OK 가 1 s 유지 | — |
| MANUAL → AUTO | 앱 요청 + 자동 조건: `home_ok`, PCB 비상정지 아님, 모든 그룹(HMI 빼고) ERROR 아님 | "호밍 안 됨", "Sensors/UWB 끊김" |
| AUTO → MANUAL | 앱 요청 (언제나), 또는 **앱 연결 끊김 (자동, 속도 0)** | — |
| MANUAL/AUTO → ERROR | 그 상태의 에러 그룹(3.3)이 ERROR | — |
| ERROR → MANUAL | 앱 요청 + **수동 운전 그룹(Drive, System)에 ERROR 없음** | "원인 남음: Drive/PCB 링크 끊김" |
| ERROR → AUTO | 불가. 반드시 MANUAL 을 거친다 | — |
| 같은 상태 요청 | 받아들임 (아무것도 안 함) | — |

- **[변경] ERROR 해제.** 장오토는 노드를 재시작해야만 풀리는 영구 래치다. 두루는 재부팅하거나 앱에서 수동으로 전환하면 풀린다. 수동 전환은 **수동 운전에 필요한 그룹(Drive, System)의 원인이 해소됐을 때만** 받아들인다.
  - 원인이 자동 전용 그룹(Sensors, Perception, MPC)이면 수동 전환은 바로 된다. 예를 들어 UWB 가 고장 나도 사람이 앱으로 차를 몰고 나올 수 있다. 그 원인이 남아 있는 동안은 AUTO 로 갈 수 없다.
- **[변경] 모드 요청.** 장오토는 하트비트의 `sw_bits` 로 모드를 요청하고 ack 이 없다(PLAN.md 1번 재주행 버그의 원인). 두루는 `set_mode` 명령에 ack 으로 수락 여부를 바로 알린다. 그래서 하트비트에는 모드를 싣지 않는다.
- **[변경] AUTO 중 연결 끊김.** 장오토는 앱이 선택 장비라 끊겨도 무시한다. 두루는 AUTO 에서 `/app/link_alive` 가 false 가 되면 MANUAL 로 바꾸고 속도 0 을 낸다. 사유는 `error_event` 로 남겨 다시 연결했을 때 보여준다. ERROR 로 보내지 않는 이유는, 다시 연결되면 원인이 바로 해소되어 ERROR 를 두는 의미가 없기 때문이다.
- 구현은 장오토와 같게 한다. `ControlAndErrorMonitor` 큐 방식에 `ALLOWED_TARGETS` 표, 상태 하나당 YASMIN State 하나를 둔다. 입력은 앱 명령, 에러, 연결 끊김, 준비 완료 이벤트다.

### 2.3 준비 조건 (INIT → MANUAL)

드라이버가 진단(3절)으로 알린다. **수동 운전에 필요한 그룹**이 모두 OK 또는 WARN 이면(ERROR·STALE 아님) 준비된 것으로 본다.

| 그룹 | 준비 조건 |
|---|---|
| Drive | PCB 링크 OK, 비상정지 아님, `drive_mux` 진단이 들어옴 |
| System | Pi 저전압·과열 아님 |

Sensors, Perception, MPC 는 준비 조건이 아니다. 화면에 표시하고, AUTO 로 갈 때 확인한다. 그래서 UWB 나 추정기가 고장 나도 부팅 뒤 수동 운전은 할 수 있다.

호밍은 준비 조건이 아니다. 호밍은 레버를 움직이므로 MANUAL 에서 앱 버튼으로 한다. 호밍이 끝나야 AUTO 로 갈 수 있다.

---

## 3. 진단 (장오토 방식: 노드 안에서)

### 3.1 흐름
각 노드가 `diagnostic_updater` 로 자기 상태를 `/diagnostics` 에 낸다. 이후는 `diagnostic_aggregator` → `/diagnostics_agg` → `mission_diagnostics_monitor` → `/duru_mission/error` 순서로 이어진다. 장오토와 같다.
엣지 트리거, 시작 유예(20 s), "HMI 그룹은 에러로 보지 않음"도 장오토와 같다. 노드 안에서 내므로 시리얼 에러, 파싱 실패, 계산 시간처럼 토픽만 봐서는 알 수 없는 것까지 볼 수 있다.

### 3.2 노드별 진단 항목

| 그룹 | 노드 | 항목 (task) | WARN | ERROR |
|---|---|---|---|---|
| **Drive** | `pcb_bridge_real` | PCB 링크 | — | TLM 이 `link_timeout` 넘게 없음 |
| | | 비상정지 | — | K1 비상정지 |
| | | 호밍 | 호밍 안 됨 | `HOME_FAIL` |
| | | 리밋 | 인장·수축 리밋 걸림 | — |
| | | 정지 시퀀스 | `stop_timeout` 안에 끝나지 않음 (레버 도착 안 함) | — |
| | | 지령 수신 | `/drive_cmd_out` < 15 Hz | `cmd_timeout` 넘게 없음 (AUTO/MANUAL 일 때) |
| | `drive_mux` | 선택기 | 선택된 소스 지령 끊김 | 노드 멈춤 (진단 STALE) |
| **Sensors** | `uwb_pcb_real` | UWB 수신·UWB 보드·UWB 거리쌍 (2026-12-05) | 느림·빠짐·지연, 보드·쌍 약함, 한 쌍 없음 | 1 s 동안 없음, 보드 죽음, 대각선 2쌍 없음 |
| | | UWB 측위 (2026-12-06) | — | 1 s 넘게 측위 못 함 (0.5 Hz 저역필터 거리 4개 중 하나라도 5 m 이상·거리 없음·풀이 실패) |
| | `imu_real` | IMU | < 15 Hz, 체크섬 에러 | 1 s 동안 없음, 포트 끊김 |
| **Perception** | `jones_estimator` | 추정 | (없음 — 대기·초기화도 OK, 2026-12-05) | 발산 (`DIVERGED`: NaN·차간 > 10 m·dx < 0) |
| ~~MPC~~ | `mpc_node` | — | — | 2026-12-06 없앰. 노드 없음 → 상태머신이 `/mpc/follow` 서버로 (AUTO 거부·ERROR), 지령 끊김(계산 막힘 포함) → drive_mux 0.3 s 속도 0, 계산 시간은 `/mpc/status` |
| **System** | `system_monitor` | Pi | 온도 > 75 °C, 저전압 이력 | 지금 저전압, 온도 > 85 °C |
| **HMI** | `app_bridge` | 앱 연결 | 연결 없음 | (에러로 보지 않음) |

수치는 초안이다. 2026-12-04 의 20 Hz 전환 기준으로 잡았고, 실차 로그로 다시 맞춘다.
`ros-jazzy-diagnostic-updater` 와 `ros-jazzy-diagnostic-aggregator` 를 설치해야 한다.

### 3.3 상태별 에러 그룹

**[변경]** 장오토의 `included_groups` 는 모든 상태에 똑같이 적용된다. 두루는 상태별로 나눈다. 수동 운전 중에 추정기가 끊겼다고 차를 세우면 안 되기 때문이다.

| 그룹 | 쓰임 | INIT | MANUAL | AUTO |
|---|---|---|---|---|
| Drive | 수동 운전 | 준비 조건 | **에러** | **에러** |
| System | 수동 운전 | 준비 조건 | **에러** | **에러** |
| Sensors | 자동 전용 | 표시만 | 표시만 | **에러** |
| Perception | 자동 전용 | 표시만 | 표시만 | **에러** |
| (MPC 서버) | 자동 전용 | — | AUTO 진입 조건 | 없어지면 **에러** (진단 아님, `/mpc/follow`) |
| HMI | — | 표시만 | 표시만 (입력 끊김 → 속도 0) | 연결 끊김 → MANUAL (2.2) |

`error_reason` 에는 "그룹/항목: 내용" 을 넣는다 (예: `Perception/추정: DIVERGED`). ERROR → MANUAL 은 Drive·System 에 ERROR 가 없는지로 판정한다.

---

## 4. 정지 시퀀스 → 하위 제어기 (`pcb_bridge_real`)

### 4.1 원칙
- 상위 제어기(MPC, 수동 조작, 상태머신)는 **속도 지령만** 낸다. 정지 시퀀스가 있다는 것을 몰라도 된다.
- 하위 제어기(`pcb_bridge_real`)는 **속도 0 지령**이 오면 정지 시퀀스를 스스로 돌린다.
- 시퀀스 중이라도 **0 이 아닌 지령이 오면 시퀀스를 버리고 바로 그 지령을 따른다.**

### 4.2 지령의 뜻 (`DriveCommand`)
메시지 정의는 바꾸지 않고 뜻만 정한다.

| 지령 | 뜻 | 하위 동작 |
|---|---|---|
| `MODE_ANGLE`, `lever_cdeg ≠ 0` | 이 레버 각도로 가라 | 바로 `ANG` (시퀀스 중이면 중단) |
| `MODE_ANGLE`, `lever_cdeg = 0` 또는 `MODE_NEUTRAL` | **속도 0** | 정지 시퀀스 |
| 지령 끊김 (`cmd_timeout`) | 속도 0 | 정지 시퀀스 (**[변경]** 지금은 PCB `STOP`) |
| `MODE_STOP` | 액추에이터 멈춤 | 지금과 같음 (무장, 종료 때만 씀) |
| `turn` | 선회 | 속도 0 동안은 직진으로 강제 |

### 4.3 시퀀스 (`duru_motor_driver/stop_sequence.py`, ROS 없음, pytest)

`duru_mpc/stop.py` 의 STOP_REVERSE / PARK 로직과 파라미터를 옮기고, **후진 정지를 대칭으로 추가**한다. 전진 값은 2026-12-01 실차 기준이다.
바퀴 속도 센서가 없으므로(바퀴 IMU 는 `6440bd2` 부터 꺼져 있음) **시간 기준 고정 시퀀스**로 한다. `stop.py` 의 적응형 탐색(굴러가면 더 넘김)은 옮기지 않는다.

HST 바퀴에는 히스테리시스가 있다. 전진하던 바퀴는 레버가 중립을 지나 반대쪽(−1.3°)까지 가야 멈춘다. **후진은 전진과 같은 동작을 부호만 바꿔서 쓴다** (확정).

```
 속도 0 수신 → 마지막으로 움직인 방향은?
   ├─ 전진 (레버 > +사구간) → OVERSHOOT: 레버 −θ_stop(−2.5°) → 도착 + stop_hold(0.3 s) → PARK: +θ_park(+2.0°)
   ├─ 후진 (레버 < −사구간) → OVERSHOOT: 레버 +θ_stop(+2.5°) → 도착 + stop_hold(0.3 s) → PARK: −θ_park(−2.0°)
   └─ 이미 사구간 안 → 바로 PARK (마지막 방향 쪽 파크)
   → PARK 도착 → IDLE (파크 유지)
 어느 단계든 0 이 아닌 지령 → 시퀀스 중단, 바로 ANG (반대 방향 지령도 바로 따른다)
 stop_timeout(8 s) 넘김 → PARK 로 (비상정지는 걸지 않음 — 2026-12-02 결정)
```

- 방향 판단: 시퀀스에 들어가기 직전 레버 실제 각(`/pcb/telemetry` `act_cdeg`)의 부호로 정한다.
- 값은 크기 하나씩만 둔다: `theta_stop` 2.5°, `theta_park` 2.0°. 방향(부호)은 시퀀스가 정한다.
- 파라미터는 `mpc_node.yaml` 에서 `pcb_bridge_real.yaml` 로 옮긴다: `theta_stop`(−2.5 → 크기 2.5), `theta_park`, `stop_hold`, `arrive_tol`, `stop_timeout`. 쓰지 않던 `theta_stop_limit`, `still_speed`, `step_deg`, `follower_speed_topic` 은 옮기지 않는다.
- `mpc_node` 쪽 변경: 감독의 STOP_REVERSE / PARK / WAIT 의 레버 출력을 "속도 0" 으로 바꾼다. 출발·가까움·추정 끊김 판정은 그대로 둔다.
  (2026-12-06 감독 상태기계 `stop.py` 를 없앴다: AUTO = Follow 액션 goal, goal 안 판단은 `follow_rules.py` — 출발 조건 없음, 가까움·앞차 정보 끊김·PCB 는 AUTO 안에서 속도 0 후 재개)
- MPC 의 섀도 모델은 레버 실제 각도를 `/pcb/telemetry` 에서 받는다(이미 구독 중). 그래서 하위가 레버를 움직여도 모델이 어긋나지 않는다.
- 진행 상태는 `/pcb/stop_sequence` (String) 와 진단 항목으로 낸다. 앱과 그래프에 표시한다.

---

## 5. 앱 화면

장오토 앱의 탭과 코드(Fragment, SocketManager, CommandState, JoystickView, MapView)를 그대로 두고 내용만 바꾼다.

| 탭 | 장오토 | 두루 |
|---|---|---|
| 조작 (`ControlFragment`) | 모드 버튼, 조이스틱, 속도 바, 지도, 목표 위치 | 모드 버튼(수동/자동주행), **조이스틱·속도 바 유지**, **상대 위치 지도**, 글줄(범퍼 목표·레버 지령/실제·선회), 호밍 버튼 (12-07 없앴다가 12-08 되살림: 컨트롤 보드는 켜질 때 스스로 호밍하지 않음), 인장/수축 버튼 (누르는 동안만, 최대 출력, 호밍 불필요 — 12-08). 목표 위치는 뺀다 |
| 그래프 (`GraphFragment`) | 속도 그래프 1개 | 그래프 여러 개 (5.3) |
| 진단 (새 탭) | — | 표 (항목 \| 상태 \| 내용), 그룹 줄에 레벨, 최근 사건. 연결 전·진단 3 s 끊김이면 항목은 두고 상태만 "연결 안 됨" |
| 파라미터 (`GPathFragment` 자리) | ㄹ자 경로 생성·선택 | 제어 파라미터 (5.4) |

- 모든 탭에 항상 보이는 것: 상태 막대(상태, 연결, 에러 사유), 큰 **비상정지** 버튼. 해제 버튼은 없앰 (2026-12-07): 비상정지 중 **MANUAL** 을 누르면 로봇이 비상정지를 풀고 MANUAL 로 간다.
- 설정(톱니): 로봇 주소 직접 입력, **라즈베리파이 종료·재부팅** (`power`).
- 장오토에 있던 CAL, ALIGN, 경로 생성, 목표 지점 이동(move)은 모두 없앤다.

### 5.1 조이스틱 · 속도 바 (MANUAL 에서만)
장오토와 같다. 조이스틱은 4방향 중 한 방향만 받고(`key_bits`, 문턱 0.3), 속도 바는 3단(`speed_bits` FAST/MED/SLOW)이다. 레버 각도는 브리지가 정한다.
**대각선 입력은 없다.** 조작은 전진, 후진, 좌선회, 우선회 네 가지뿐이고, 선회 릴레이는 L/S/R 세 가지만 쓴다. MPC 의 모드(S/L/R)와 같다.

| 조이스틱 | 레버 지령 | 선회 |
|---|---|---|
| 위 (FRONT) | +θ(속도 단) | 직진 |
| 아래 (BACK) | −θ(속도 단) | 직진 (후진) |
| 왼쪽 (LEFT) | +θ(속도 단) | 좌선회 |
| 오른쪽 (RIGHT) | +θ(속도 단) | 우선회 |
| 원점 | **0 → 하위 정지 시퀀스** | 직진 |

- 속도 단별 레버 각도는 `app_bridge` 설정 파일에 둔다. **확정**: SLOW 4° / MED 6° / FAST 8° (상한 `lever_max` 10°). 전진과 후진은 같은 크기에 부호만 다르다.
- 선회는 HST 에서 한쪽 트랙만 도는 방식이라 레버가 0 이면 돌지 않는다. 그래서 LEFT/RIGHT 에도 전진 레버를 함께 준다. 진짜 제자리 선회는 아니지만 작은 반경으로 도는 선회로 근사된다. 앱 화면에는 "좌선회 / 우선회"로 표시한다.
- 후진 중 선회는 없다. 아래(BACK)는 직진 후진만 한다.
- 앱은 `key_bits` 나 `speed_bits` 가 바뀌면 즉시 보내고, 원점이 아닌 동안은 0.1 s 마다 다시 보낸다. 브리지는 0.35 s 동안 입력이 없으면 원점으로 본다.

### 5.2 상대 위치 지도

- 표시 좌표계는 팔로워의 `base_link`다. 팔로워는 원점에 고정하고 화면 위는 +X, 왼쪽은 +Y다.
- 차폭과 전장으로 차체를 사각형으로만 그린다 (중심점 표시, 앞 방향 선 없음). 팔로워 중심을 지나는 회색 x·y 축. 앞차의 UWB 측위(파랑)와 EKF 추정(빨강) 자세를 겹친다. EKF는 `OK`일 때 표시한다.
- 화면 범위는 앞차 중심까지만 (그만큼 크게). 정지 시퀀스·선택기·상대 위치 글자는 지도에서 뺐다.
- 위 막대의 큰 지도: 팔로워를 가운데에 두고 조작 탭 지도와 같은 배율 [px/m].
- 경로 선: 리더 궤적 초록 가는 실선, 레퍼런스 주황·팔로워 예측 자주 굵은 실선 (점선 없음).
- `/mpc/leader_path`, `/mpc/reference`, `/mpc/predicted_path`는 제어 주기와 좌표계가 같은 경로를 함께 표시한다. 예측이 없는 정지 대기 주기에는 예측선을 지운다.
- 확대 창은 조작 화면과 같은 텔레메트리와 차량 형상을 사용한다.

### 5.3 그래프 탭

텔레메트리 최근 60초에서 다음 일곱 그래프를 그린다. 신호별 ROS 타임스탬프를 사용하고 무효인 구간은 끊어 그린다.

- 세로 축: X 상대 위치·선속도는 맨 아래가 0, 나머지는 가운데가 0. 눈금은 0 을 넣고 같은 간격(1·2·5×10ⁿ), 가운데 0 은 위아래 대칭.
- 측정은 파랑, 추정은 빨강. 데이터가 없으면 틀·격자·범례만 그린다.
- 연결이 끊겨도 기록을 지우지 않는다 (멈춘 채 남음). **초기화** 버튼으로만 지운다. **일시정지**는 화면만 멈추고 수신은 계속, 풀면 최신으로.

| 그래프 | 겹치는 신호 |
|---|---|
| 상대 위치 X [m] | UWB 측위 X, EKF 추정 X |
| 상대 위치 Y [m] | UWB 측위 Y, EKF 추정 Y |
| 상대 헤딩 ψ [°] | UWB 측위 ψ, EKF 추정 ψ |
| 요레이트 [°/s] | 팔로워 IMU 차체축 측정값, 리더 EKF 추정값 |
| 선속도 [m/s] | 팔로워 레버 기반 HST 모델 속도, 리더 EKF 추정값 |
| 선회 모드 | 브리지로 나가는 선회 지령 L / S / R (계단) |
| MPC 추종 오차 [m] | 기준 궤적 첫 점의 종방향(+ 뒤처짐)·횡방향 오차 (`mpc_err`, AUTO 에서만) |

### 5.4 파라미터 탭

장오토 경로생성 입력과 같이 묶음마다 카드, 왼쪽에 굵은 항목(단위)과 회색 설명(`meta.desc`·기본값·범위), 오른쪽에 숫자 입력칸을 둔다. 기본값을 입력칸에 채우고 로봇 스냅샷이 도착하면 적용값으로 갱신한다. 입력이 틀리거나 로봇이 거부·무응답이면 입력을 버리고 이전 값으로 되돌린다.

| 묶음 | 입력 |
|---|---|
| 차량과 추종 | 앞차 차폭과 전장, 앞차 태그 − 뒷차 앵커 높이, 목표 범퍼 간격 |
| 측정 잡음 `R` (1σ) | X [m]·Y [m]·ψ [°] 표준편차 3행 |
| 프로세스 잡음 `Q` (1σ) | 팔로워 속도 [m/s] (Rx 줄)·상대 좌우 속도 [m/s] (Ry 줄)·요레이트 [°/s], 리더 가감속 [m/s²]·곡률 변화 [1/(m·s)] 5행 |
| MPC 비용 | 종방향·횡방향·헤딩 오차, 레버 변화, 모드 전환, 유지 후 모드 전환 비용 6행 |

`d_follow = bumper_gap + (앞차 전장 + 뒷차 전장) / 2`. 기본 전장 2.3 m씩과 중심 간격 3.3 m에서 범퍼 목표는 1.0 m다 (2026-12-07, 전에는 3.8 m / 1.5 m). 앞차 전장만 수정해도 기존 범퍼 목표를 기준으로 `d_follow`를 다시 계산한다. 안테나 좌우·전후 장착 위치는 별도 설정이다.

잡음은 모두 표준편차(σ)를 물리 단위로 입력한다 (2026-12-07, 전에는 분산). EKF 는 `R = σ²`, `Q = (σ·Δt)²` 를 매번 실제 계산 간격으로 계산한다. 각도 항목은 앱이 °, 노드는 rad.

편집·적용·복원은 신선한 `INIT`·`MANUAL`에서 가능하다. 브리지는 상태머신에 적용 잠금을 요청하고, 그동안 상태머신은 AUTO 진입을 거부한다. 노드별 적용과 읽기 확인 후 값을 저장하며, 실패하면 앞서 변경한 노드의 이전 값을 복원한다. 앱은 ACK와 해당 리비전의 스냅샷을 확인한 뒤 적용 완료를 표시한다.

---

## 6. WebSocket 통신 레이어

### 6.1 연결
- 주소: `ws://<host>:8887`, 텍스트 프레임에 JSON 1개씩. mDNS `_robot._tcp` 광고와 3 s 재연결은 장오토와 같다.
- **[바꿈] 찾기를 끊김에 강하게** (2026-12-08, 부팅 때 로봇이 127.0.1.1 을 광고해 못 붙음):
  - 로봇: avahi(D-Bus)에 서비스만 등록 → 인터페이스마다 그 주소로 답하고 나중에 붙은 Wi-Fi 도 따라감. avahi 없으면 zeroconf 로 LAN IPv4 전부, 주소 바뀌면 다시 광고 (`duru_hmi/mdns.py`)
  - 앱: 연결 안 된 동안 계속 찾고 15 s 마다 탐색 재시작. 루프백·링크로컬·IPv6 버림, 핸드폰과 같은 대역 IPv4 우선. 접속 실패 홀수 번째 뒤엔 핫스팟 192.168.4.1 시도. 접속 시간제한 3 s, ping 10 s (말없이 끊긴 Wi-Fi 를 10~20 s 안에 감지. 짧으면 잠깐 막힌 Wi-Fi 에도 link_lost → MANUAL). 연결된 뒤 늦게 온 resolve 결과는 버린다
- 일시정지·에러 알림 대화상자는 하나만 띄우고 새 사건이 오면 내용만 바꾼다 (쌓여서 MANUAL·비상정지를 가리지 않게)
- **[추가] IP 직접 입력**: 핫스팟이 멀티캐스트를 막을 때 쓴다. 마지막으로 성공한 주소를 기억한다.
- 연결 직후 `hello`, 현재 `status`, 최신 `param_snapshot`을 받는다. 앱은 현재 연결에서 신선한 ROS 상태가 확인된 뒤 조작을 허용한다.

### 6.2 메시지 모양
**[변경]** 모든 메시지에 `type` 을 둔다. 장오토는 `command` / `type` / 키 없음이 섞여 있다. `key_bits`, `speed_bits` 의 값은 장오토와 같게 둔다.

### 6.3 신뢰성 등급

| 등급 | 방향 | 방식 | 쓰는 곳 |
|---|---|---|---|
| **S 스트림** | 양쪽 | ack 없음, 최신 값이 이긴다 | 하트비트, 조이스틱, 상태, 텔레메트리, 진단 |
| **C 명령** | 앱 → 로봇 | `msg_id`. 로봇이 `ack {msg_id, accepted, reason}` 을 보낸다. 앱은 1 s 마다 최대 3번 재전송 | 모드, 파라미터, 호밍 등 |
| **R 확실한 알림** | 로봇 → 앱 | `msg_id`. 앱이 `app_ack` 을 보낸다. 로봇은 1 s 마다 최대 3번 재전송. 새 연결에는 마지막 값을 다시 보낸다 | `param_snapshot`, `error_event` |

- C 와 R 은 장오토의 `enqueueRetry`, `map_data` 패턴과 같다.
- **[추가] 중복 실행 방지**: 로봇은 최근 `msg_id` 64개의 결과를 기억한다. 재전송된 요청은 다시 실행하지 않고 같은 ack 만 다시 보낸다.

### 6.4 메시지 목록

**앱 → 로봇**

| type | 등급 | 필드 | 비고 |
|---|---|---|---|
| `heartbeat` | S, 2 Hz | `t` | 10 s 동안 없으면 연결 끊김 → `/app/link_alive false` (장오토 1.5 s. 2026-12-08 바꿈: Wi-Fi 흔들림에 AUTO 유지, 충돌은 UWB 가까움 정지) |
| `drive` | S, 바뀔 때 + 원점 아닌 동안 10 Hz | `key_bits`, `speed_bits` | MANUAL 이 아니면 무시. 0.35 s 동안 없으면 원점 |
| `jog` | S, 바뀔 때 + 누르는 동안 10 Hz | `dir: 1/-1/0` | 인장/수축 버튼 (12-08). 로봇 `/pcb/jog` → PCB `STOP` + `ACT,1\|2,100` 개루프 (호밍 불필요). INIT·MANUAL·ERROR 에서, AUTO·비상정지·조이스틱 중 무시. 0.35 s 동안 없으면 멈춤 |
| `set_mode` | C | `target: "MANUAL"/"AUTO"` | 2.2 표의 규칙 |
| `action` | C | `name: "home"` | INIT·MANUAL·ERROR 에서 (AUTO·조이스틱·조그 중 거부). 앱 호밍 버튼 (12-08 되살림) |
| `estop` | C | — | 모든 상태. 로봇은 실행한 뒤에 ack. 앱은 ack 이 올 때까지 0.2 s 마다 재전송 |
| `estop_release` | C | — | 앱은 더 쓰지 않는다 (2026-12-07). 비상정지 중 `set_mode MANUAL` 이면 브리지가 해제 → MANUAL 을 이어서 한다 (`manual_release_wait_sec` 3 s 안에) |
| `power` | C | `action: "shutdown"/"reboot"` | 라즈베리파이 종료·재부팅. AUTO·조이스틱 중 거부, 시뮬레이션(`power_enabled:=false`)도 거부. ack 뒤 1 s 에 실행. Pi 에 `systemctl poweroff/reboot` sudoers NOPASSWD 필요 |
| `param_set` | C | `values: {name: value}` | 한 번에 적용. 하나라도 실패하면 전부 되돌린다 |
| `param_reset` | C | `names` (빈 배열이면 전체) | 기본값 복원 |
| `app_ack` | — | `msg_id` | R 등급 메시지에 대한 확인 |

**로봇 → 앱**

| type | 등급 | 필드 |
|---|---|---|
| `hello` | 연결 때 1번 | `protocol`, `robot`, `state` |
| `ack` | C 응답 | `msg_id`, `accepted`, `reason`, (`param_set` 이면 `applied`, `need_restart`, `param_revision`) |
| `status` | S, 2 Hz + 바뀔 때 즉시 | `state_valid`, `state_stamp_ns`, `state`, `in_error`, `error_reason`, `estop`, `home_ok`, `pcb_link`, `mux`, `mpc_state`, `stop_seq`, `diag: {그룹: 레벨}` |
| `telemetry` | S, 10 Hz | ROS `clock_ns`, `uwb`(측위·거리·유효), `leader`(EKF), `follower`(모델 속도·IMU 요레이트), `paths`(프레임·제어 주기 타임스탬프·경로별 [x,y] 점), 레버·센서 주기·MPC 계산 시간, `mpc_err {lon, lat, psi, stamp_ns}` (AUTO, 기준 궤적 첫 점의 목표 좌표계 오차). 개별 신호는 `stamp_ns` 포함 |
| `diagnostics` | S, 1 Hz | 그룹·항목별 레벨과 메시지 |
| `param_snapshot` | R | `revision`, `values`, `limits`, `defaults`, `live`, `meta {label, unit, group, choices, desc}`, 형상(지도용) |
| `error_event` | R | `kind`, `reason`, `group`, `t` (kind: error = ERROR 진입, link_lost = AUTO 중 연결 끊김, pause = MPC 일시정지 HOLD_UWB, AUTO 유지·자동 재출발) |

### 6.5 순서 예

```
모드 전환
 앱  → set_mode {msg_id:a1, target:AUTO}
 로봇 → ack {msg_id:a1, accepted:true}          (거부면 reason)
 로봇 → status {state:AUTO}

수동 주행
 앱  → drive {key_bits:FRONT, speed_bits:MED}   (0.1 s 마다)
 브리지 → /drive_cmd_manual ANGLE 6°  → mux → pcb_bridge_real
 앱  → drive {key_bits:0}                       (손 뗌)
 브리지 → ANGLE 0  → pcb_bridge_real 정지 시퀀스 (−2.5° → +2.0°)

에러와 해제
 로봇 → status {state:ERROR, error_reason:"Drive/PCB 링크: 끊김"}  + error_event → 앱 app_ack
 앱  → set_mode {target:MANUAL} → ack {accepted:false, reason:"원인 남음: Drive/PCB 링크"}
 (원인 해소 뒤) 앱 → set_mode {target:MANUAL} → ack {accepted:true}
```

### 6.6 연결 끊김 (앱 메시지 10 s 없음)

소켓이 닫혀도 10 s 안에 다시 붙으면 끊김이 아니다. MANUAL 조이스틱은 따로 0.35 s 에 원점 (아래).

| 상태 | 동작 |
|---|---|
| MANUAL | 조이스틱 입력이 끊기면 원점으로 본다 → 속도 0 → 정지 시퀀스. 상태는 MANUAL 그대로 |
| AUTO | MANUAL 로 바꾸고 속도 0 → 정지 시퀀스. `error_event` 를 남긴다 |
| ERROR / INIT | 변화 없음 (이미 속도 0) |

---

## 7. 구현 순서 (제안)

1. **정지 시퀀스 이동**: `stop_sequence.py` + pytest → `pcb_bridge_real` 에 붙이기 → `mpc_node` 에서 빼기. 시뮬레이션(`duru_sim`)에서 기존 시나리오 결과와 비교한다. PR 로 올린다.
2. **상태머신**: `SetMode.srv`, `duru_mission` 상태머신. 진단 없이 CLI(`ros2 service call`)로 시험한다.
3. **진단**: 각 노드에 `diagnostic_updater` → aggregator → `mission_diagnostics_monitor`. 시뮬레이션에서 센서 끊김을 흉내 내 시험한다.
4. **브리지**: `duru_hmi/app_bridge.py`. 장오토 브리지를 줄여서 시작하고, Python WS 시험 클라이언트로 프로토콜을 검증한다.
5. **앱**: 메시지 교체 → 조작 탭(조이스틱, 상대 위치 지도) → 진단 탭 → 그래프 탭 → 파라미터 탭.
6. **실행 중 파라미터 변경**: `mpc_node`, `jones_estimator` 에 넣고, UWB 높이 차를 반영한다.
7. **실차**: PCB 없이 → PCB 있고 엔진 끔(정지 시퀀스를 레버 움직임으로 확인) → 주행.

필요한 설치(sudo): `ros-jazzy-yasmin`, `ros-jazzy-yasmin-ros`, `ros-jazzy-yasmin-viewer`, `ros-jazzy-diagnostic-updater`, `ros-jazzy-diagnostic-aggregator`, `python3-websockets`, `python3-zeroconf`.

---

## 8. 정해야 할 것

1. **선회 반경 실측.** 좌·우선회가 실제로 얼마나 작은 반경으로 도는지 속도 단별로 잰다. 너무 크면 선회 때만 쓰는 레버 각을 따로 둔다.

확정됨 (2026-12-05): 후진 정지 시퀀스는 전진의 부호만 바꿔 씀 (넘김 +2.5°, 파크 −2.0°), 바퀴 속도 센서 없음 → 시간 기준 고정 시퀀스, 속도 단 4 / 6 / 8° (전진·후진 같음)·후진 허용, 수동 운전 그룹(Drive·System)만으로 준비·ERROR 해제 판정, 조이스틱 4방향만(대각선 없음, L/S/R).

나중에 할 것: 조작권, 파라미터 묶음 추가.

---

## 9. 구현 메모 (2026-12-05)

설계와 달라진 것·정한 것. 로봇 쪽은 DNC_DURU 브랜치 `feature/app-bridge`.

- **speed_bits**: 앱 속도 바·`ROBOT_PROTOCOL_FULL_SPEC.md` 대로 FAST 1 / MED 2 / SLOW 4. 장오토 ROS `key_manual_driver` 는 반대(1 = LOW)였는데 앱이 늘 MED 만 보내 드러나지 않았다 → 앱 쪽을 따름.
- **비상정지 = ERROR**: 비상정지면 MANUAL·AUTO → ERROR (진단과 따로, `mode_rules`). 해제 뒤 앱에서 MANUAL 을 눌러야 `drive_mux` 가 브리지를 다시 무장한다 (2.2 의 "풀려도 ERROR 유지"를 진단이 없을 때도 지키려고).
- **호밍** (앱 버튼 12-07 없앴다가 12-08 되살림 — 펌웨어는 HOME 명령으로만 호밍): INIT·ERROR 에서도 받는다 (HOME_FAIL 로 Drive 가 ERROR 면 다시 호밍해야 풀림). AUTO, 조이스틱을 누르고 있을 때는 거부.
- **drive**: 브리지는 마지막 drive 뒤 1 s 동안만 `/drive_cmd_manual` 을 낸다 (콘솔 `duru drive` 와 안 부딪히게). 그 뒤는 `drive_mux` 가 속도 0.
- **지도**: 장오토 `MapView` 는 전역 지도(경계·ㄹ자 경로)라 재사용하지 않고 `RelativeMapView` 를 새로 만들었다.
- **그래프**: 선회는 따로 선회 모드 그래프 (L = +1, S = 0, R = −1, 2026-12-07). 정지 시퀀스 단계는 진단 탭(Drive/정지 시퀀스)에서 본다.
- **파라미터 (6단계, `feature/runtime-params`)**:
  - 항목·범위·표시 이름은 로봇 `duru_hmi/params.py` 한 곳. 앱은 `param_snapshot` 의 `meta`·`limits`·`defaults`·`editable_states` 로 칸을 만든다 (앱에 목록 없음).
  - UWB 간격은 지금 두 점의 가운데를 두고 ±간격/2 로 놓는다. 높이 차는 태그 z = 앵커 평균 z + 높이 차.
  - 브리지가 `mpc_node` → `uwb_pcb_real` → `jones_estimator` 순으로 넣고, 뒤가 실패하면 앞을 되돌린다. 적용 성공한 것만 저장.
  - `mpc_node` 는 추종 goal 중(AUTO) 거부 (2중 보호, 상태 검사는 브리지). 바꾸면 MPC 를 새로 만들고 기준을 리셋.
  - UWB 배치·높이 차·추정기 항목은 모두 다시 시작 (`live=false`) — UWB 배치·높이 차는 측위(`uwb_pcb_real`), 잡음은 추정기. UWB 측정 잡음(`r_dx`·`r_dy`·`r_dpsi_deg`, 2026-12-05 전에는 `uwb_sigma`) 도 필터 공분산에 들어가므로 같이 묶었다.
  - 기본값 복원은 전체만 (앱 버튼 하나). 프로토콜은 이름 목록도 받는다.
- 앱은 이 Pi 에서 빌드하지 못한다 (aapt2 가 x86_64 전용). Android Studio 에서 빌드·확인할 것.
