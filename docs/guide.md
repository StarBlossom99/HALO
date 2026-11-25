# SAFE SHIFT 폰 앱·서비스 개발 가이드라인

> 2026-11-03 작성. 단계별 진행 계획은 [step-plan.md](step-plan.md)에 있다.

## 개요

새 폰 앱은 기존 P-Safety 폰 앱(Flutter, 0.1.71)에서 워치 수신 부분만 가져온다. 화면·역할·알림·분석은 새로 만든다. 워치 앱(0.1.12)은 데이터 수집기로 그대로 쓰되, 진동 알림과 오알림 취소 화면은 워치 앱에 추가해야 한다. 기존 앱이 붙어 있던 백엔드(`api.psafety-besu.com`)는 우리에게 코드가 없는 외부 서버다. 그래서 역할·작업자 상태·관리자 알림을 담을 자체 백엔드(Spring Boot + MySQL)를 만든다.

**생체 신호는 서버로 보내지 않는다.** 수집·저장·분석은 작업자 폰 안에서 끝난다. 서버에는 폰이 정한 작업자 상태(정상/경고)와 관리자 알림 기록만 올라간다.

- **재사용:** 워치 데이터 수신(네이티브 `SamsungManager`, 포그라운드 서비스 `SamsungConnectionService`), 로그인 세션 관리(`AuthService`, `ApiClient`. 2026-11-09 토큰 저장·갱신은 네이티브 `AuthCore`로 옮김), 로컬 측정 저장(`MeasurementDb`), SOS 길게 누르기 버튼, 진동 유틸(`haptics.dart`)
- **버림:** Corsano·Polar 워치 지원, Stroop 게임, S3 원시 PPG 업로드, 연구용 수집 라벨 화면
- **새로 만듦:** 역할별 화면(`docs/산출문서/safe-shift-v8.html` 기준, 2026-11-17), 개인 기준선 분석기, 10초 취소 알림 흐름, 관리자 대시보드·알림 목록, 관리자 푸시 수신
- **워치 앱 수정:** 진동 + 취소 화면, 관리자용 알림 수신 모드, 측정 서비스 자동 재시작

## 기존 앱 대비 새로 만들어야 하는 기능

요구사항 중 기존 코드로 끝나는 것은 로그인·자동 로그인·워치 데이터 수신 정도다. 나머지는 크게 고치거나 새로 만들어야 한다.

| 요구 기능 | 현재 코드 상태 | 해야 할 일 |
| --- | --- | --- |
| 작업자/관리자 구분 로그인 | `AuthService`가 서버 응답의 `role`을 저장만 하고 어디서도 쓰지 않음 | 로그인 후 `role`로 화면 분기(`WorkerShell` / `ManagerShell`). 서버도 역할별 API 권한 검사 |
| 자동 로그인 | 있음(`restoreSession` + 리프레시 토큰 회전) | 그대로 사용. 숨은 로컬 테스트 모드는 배포 빌드에서 제거. 2026-11-09에 토큰 저장과 갱신을 네이티브 `AuthCore`로 옮겼다(6단계 네이티브 서비스와 갱신이 겹치지 않게, 아래 "서버 API") |
| 워치 연동·자동 재연동 | OS(Galaxy Wearable) 페어링에 기대고, 앱은 워치 노드를 기억하고 핑/퐁으로 확인 | 1인 1워치. 계정과 워치(Data Layer node id)를 서버에 등록해 "연동"을 정의. 다른 워치가 붙으면 경고. 시리얼 번호는 일반 앱이 읽을 수 없다 |
| 근무 시작 설문 | 연구용 설문 75문항(F0 7, F1 30, F2 17, F3 21)을 CSV로 읽음 | 기존 설문은 쓰지 않는다. 근무 시작마다 짧은 설문(근무 구역, 지난밤 수면 시간, 피로도, 스트레스, 불편한 증상)을 블록으로 고르게 한다(2026-11-10, 2026-11-06 "설문 없음"을 바꿈). 응답은 폰 `daily_surveys`에만 두고 서버에는 구역만 보낸다. 작업 후 설문은 만들지 않는다. 근무 시작 화면에 선택 검사로 반응 검사(PVT-B)를 둔다(2026-11-10, 2026-11-06 "PVT-B 없음"을 바꿈). 결과는 폰 `pvt_results`에만 두고 판정·분석에 쓰지 않는다 |
| 생체 신호 4종 표시 | HR·온도·IBI는 수신. EDA는 Watch6·Watch7에서 값이 없고 2026-11-09 범위에서 뺌. **SpO2는 현재 워치 스케줄에 없어 측정 안 됨**(워치 0.1.5 이하만 측정) | SpO2는 연속 측정이 없어 휴식 중 온디맨드 측정으로 마지막 값만 표시. EDA 카드 자리는 IBI(마지막 유효 박동 간격)로 바꿈. 카드에 마지막 측정 시각 표시 |
| SOS 요청 | 길게 누르기 버튼 + 위치 + `POST /api/events` 있음 | 새 백엔드에 맞게 연결. 위치 첨부 |
| 관리자 폰·워치 진동 알림 | 없음. 푸시(FCM) 라이브러리 없음, 워치 앱에 `VIBRATE` 권한·알림 화면 없음 | FCM 도입, 폰→워치 알림 메시지 경로 추가, 워치 알림 화면 구현 |
| 개인 기준선 이상 탐지 | 폰에서 HR1(PPG)·RMSSD만 계산. 기준선·이상 판단 없음 | 폰 내부 분석기 신규(아래 분석 항목) |
| 워치에서 오알림 취소(10초) | 없음. 워치 앱은 측정 토글 화면 하나뿐 | 워치 알림 Activity + 취소 메시지, 폰에 10초 타이머 |
| 배터리 10% 이하 알림 | 배터리·충전 여부는 값이 바뀔 때 수신됨 | 임계치 판단과 1회 발송 로직 추가 |
| 미착용·연동 해제 알림 | 착용 여부(벗음 15초 확정)와 연결 상태(10초 점검, 20초 데이터 없으면 끊김) 있음 | 유예 시간을 둔 이벤트 발생 로직, 서버 측 폰 오프라인 감지 |
| 작업자 상태(정상/경고) | 없음. 기존 이벤트는 레벨 4단계(LOW~CRITICAL)와 처리 상태 3단계만 있음 | 폰이 열린 사유로 상태를 정하고, 사유가 바뀔 때마다 서버에 반영 |
| 관리자 대시보드·알림 목록 | 없음. 기존 이력은 작업자 본인 것(`GET /api/events/user/{id}`)만 | 전체 작업자 집계, 작업자 목록·상세, 알림 최신순 목록 + 확인·대응 기록, 지난 근무 기록(구역·시작·종료·휴게, 2026-11-10)과 근무 구역 관리, 관리자 담당 구역 필터, 근무 기록·알림 처리 기록 CSV 저장(2026-11-10) |
| 수집 주기 105초/15초 변경 | 있음. 기본값이 105초 측정 + 15초 휴식이고 `set_schedule`로 바꿀 수 있음 | 측정 105초/15초와 관리자가 날짜마다 입력한 근무 시간표(n·m, 점심 고정)를 내려받아 폰이 하루 시간표로 워치에 전달하도록 변경(2026-11-13) |

## 구현상 문제가 생길 수 있는 부분

가장 큰 위험은 앱 패키지 제약, 관리자 알림 전달 경로, 개인 기준선의 데이터 품질 세 가지다. 앞의 두 가지는 화면 개발 전에 실기기로 먼저 확인한다.

### 1. 폰 앱 패키지명과 서명 키가 묶여 있다

- 기존 워치·폰 앱 모두 `com.lifecare.p_safety_solution`을 쓰고 같은 키로 서명한다. 패키지명이 다르면 Galaxy 워치에서 Data Layer 메시지가 전달되지 않는 것을 기존 팀이 실기기로 확인했다(`build.gradle.kts` 주석).
- 새 폰 앱도 같은 패키지명·서명 키를 쓰거나, 워치 앱 패키지명을 함께 바꿔 다시 빌드해야 한다. 같은 패키지명을 쓰면 기존 앱과 한 폰에 함께 설치할 수 없다.
- **결정:** 새 패키지명 `com.safeshift.app`을 쓰고 워치 앱도 같은 이름으로 바꾼다. 키스토어는 팀 공용 하나(`safeshift.jks`, 저장소 밖 `signing/`)를 쓴다. 네이티브 채널명(`com.lifecare.p_safety_solution/samsung/...`)과 메시지 경로(`/psafety/samsung/...`)는 문자열일 뿐이라 바꾸지 않아도 된다.

### 2. 관리자에게 알림이 제때 도착하지 않을 수 있다

- 관리자 앱이 백그라운드이거나 화면이 꺼져 있으면 WebSocket/SSE는 끊긴다. 도즈 모드를 뚫고 깨우려면 FCM 고우선 데이터 메시지가 필요하다. 현재 앱에는 FCM이 없다.
- 관리자 워치까지는 서버 → 관리자 폰(FCM) → 관리자 워치(Data Layer) 두 단계를 거친다. 관리자 폰 앱이 FCM을 받을 때 워치로 전달해야 한다.
- 목표인 통보 지연 3초 안에는 FCM 지연도 들어간다. FCM 고우선 메시지도 전달 시간이 보장되지 않고, 데이터 메시지만 보내고 알림을 표시하지 않으면 우선순위가 낮아질 수 있다. 관리자 폰에서 워치로 가는 Data Layer 구간은 워치가 잠들어 있으면 더 걸린다. 그래서 3초 목표는 **관리자 폰 진동까지**로 잡고, 관리자 워치까지는 따로 재서 보고한다.
- 발생 시각, 서버 수신, 푸시 발송, 폰 수신, 워치 진동 시각을 모두 기록해 구간별로 측정한다. 작업자 폰·서버·관리자 폰의 시계는 수백 ms~수 초 어긋날 수 있으므로, 각 기기는 서버 시각과의 차이를 구해 보정한 시각으로 기록한다.
- `firebase_messaging` 플러그인은 자체 `FirebaseMessagingService`를 등록한다. 같은 앱에 네이티브 서비스를 하나 더 두면 둘 중 하나만 메시지를 받는다. 그래서 플러그인 없이 네이티브 `FirebaseMessagingService`로만 받기로 했다(2026-11-11, [step-plan.md](step-plan.md) 8단계 주의). 알림·진동, 서버에 수신 시각 보고, 관리자 워치 전달(10단계)을 모두 네이티브에서 하고, 앱이 열려 있으면 Flutter 화면에 새로고침을 알린다.
- 작업자 폰이 인터넷에 연결되지 않으면 SOS가 나가지 못한다. 전송 대기열(재시도) + 실패 시 화면 경고 + 필요하면 SMS 대체 발송을 둔다.
- 관리자가 여러 명이면 모든 관리자가 모든 작업자의 알림을 받는다(2026-11-06). 2026-11-10부터 관리자마다 담당 구역(`users.managed_zone_id`)이 있지만 화면 필터로만 쓰고 알림 분배에는 쓰지 않는다. 아무도 확인하지 않으면 다시 알리는 규칙도 필요하다.

### 3. 워치 앱이 알림을 받을 수 없는 구조다

- 워치 앱의 메시지 리스너는 측정 서비스(`SamsungTrackingService`)가 돌 때만 등록된다. 측정을 꺼 두거나 서비스가 죽으면 알림을 못 받는다.
- 서비스가 죽었을 때 살리는 경로(`TrackingPrefs.startIfEnabled`, 부팅 리시버)가 아직 연결되지 않았다(코드 주석). 교대 중간에 수집이 멈출 수 있다.
- 휴식 단계(15초)에 일정의 `sleep`을 켜면 웨이크락을 풀고 워치를 재운다. 1단계는 `sleep`을 끈 휴식(센서만 끔)으로 쟀으므로, `sleep`을 켜 쓰기로 하면 이때 알림 메시지가 바로 처리되는지 실기기로 다시 확인해야 한다.
- 관리자 워치는 생체 신호를 측정할 필요가 없다. 측정 없이 알림만 받는 모드가 필요하다. 센서를 쓰지 않는 서비스는 맞는 포그라운드 서비스 유형이 마땅치 않아 계속 띄워 두기 어렵다. 워치 쪽은 매니페스트에 등록한 `WearableListenerService`(메시지가 오면 시스템이 앱을 깨움)가 표준 방식이고, 1단계에서 측정이 꺼져 있고 앱 프로세스가 없어도 동작하는 것을 실기기로 확인했다(2026-11-05, 측정값은 [step-plan.md](step-plan.md) 1단계). 기존 팀이 실패한 것은 폰 쪽 등록이다.
- 워치 화면이 꺼져 있어도 알림이 뜨도록 전체 화면 알림(full-screen intent)과 `VIBRATE` 권한을 추가한다.

### 4. 10초 취소 타이머의 기준을 한 곳에 둔다

- 타이머는 작업자 폰에서만 잰다. 워치는 남은 시간을 보여 주고 취소 메시지만 보낸다.
- 워치가 알림을 받았다는 응답(ACK)이 없으면 폰 화면에도 취소 버튼을 띄운다. 작업자가 아무것도 못 받은 채 10초가 지나면 그대로 관리자에게 간다.
- 10초가 지나기 직전에 취소가 도착하는 경우를 대비해, 취소와 관리자 통보 중 하나만 남도록 이벤트 상태를 한 번만 바꾼다.
- 취소된 알림은 서버로 보내지 않고 폰 내부 DB에만 `CANCELLED_BY_WORKER`로 남긴다. 오알림률 평가와 기준선 보정에 쓴다.

### 5. 개인 기준선에 들어갈 데이터 품질이 흔들린다

- SpO2는 현재 수집되지 않는다. SDK에는 연속 측정이 없고 `SPO2_ON_DEMAND`뿐이며, 한 번 재려면 PPG를 끄고 약 30초 동안 팔을 움직이지 않아야 한다. Watch7 수집에서 들어온 11건도 값이 모두 0이었다(status -4 또는 0). 일하는 중에는 대부분 실패하므로 "실시간 표시"는 불가능하다. 휴식 중에 측정되면 마지막 값을 보여 주는 정도로 하고, 분석기 입력에서는 뺀다.
- Galaxy Watch8에서 `ppg_green_status`가 항상 -1이던 문제(2026-10-22)는 이후 Watch6·Watch7 수집(2026-10-30, 11-03)에서 나타나지 않았다. PPG 행 전부가 status 0이었다. 다만 같은 수집에서 EDA 값은 한 건도 없었고, 폰 계산 HR1은 기대(8초마다)보다 드물게 나왔다. 기존 워치 코드 주석에는 2026-09-18 실기기에서 `EDA_CONTINUOUS`가 지원 목록에 있었다고 적혀 있지만 기종은 적혀 있지 않다. EDA가 Watch8 이후 기종만 지원한다면 "Watch8은 EDA는 되지만 PPG가 안 되고, Watch6·7은 PPG는 되지만 EDA가 없는" 상황이 된다. 그러면 신호 4종 표시 요구사항을 조정해야 하므로 Watch8 재확인 때 EDA도 함께 본다.
- EDA 상태 코드는 의미가 문서화되지 않았고, 피부 온도는 주변 온도 영향을 크게 받는다. 신호별 유효 조건을 분석기에 명시한다.
- 화면이 꺼져 있으면 데이터가 묶음으로 늦게 들어오고, IBI는 묶음의 첫 포인트에만 담긴다. 분석은 수신 시각이 아니라 측정 시각 기준으로 해야 한다.
- 처음 며칠은 개인 기준선이 없다. 그 기간(학습 기간)에는 회복 판정으로 알리지 않고 '학습 중'으로 기록만 하며, 알림은 상시 감시(최소 안전선·맥박 신호 소실·SOS·기기 사유)만 낸다(2026-11-16 팀 결정, 2026-11-05·11-09의 직업군 기준선 판정에서 바꿈). 학습 기간은 작업자마다 판정 가능한 휴식(휴식 미확인·보류·부하 미달이 아니고, 근무 시작 기준선이 있으며 판정 지표를 하나 이상 구한 휴식, 2026-11-17 PR #81 검토) 수로 세고(임시 12번, 매일 한 세트 데이터로 정함), 작업자 화면에 진행(예: 7/12)을 보여 준다. 상시 감시 알림이 난 날의 휴식은 기준선 학습에서 뺀다. 학생 4명 계단 데이터로 만든 직업군 기준값은 한 사람 빼기 검증에서 평소 세트 11개 중 7개를 후보로 잡아(사람 간 차이가 사람 안 흔들림보다 큼) 쓰지 않는다. 직업군 기준선은 서비스를 기업에 적용해 같은 현장 작업자 데이터가 충분히 모였다고 판단될 때 넣는다([분석설계_결정사항](분석관련문서/분석설계_결정사항.md) 8-4). 대상이 고강도 작업자라 일반인 대상 문헌 기준(Cole 1999 등)을 기준선으로 쓰면 오알림이 많아지므로, 문헌 기준은 판정에 쓰지 않고 비교 설명 자료로만 쓴다. 개인 기준선(13-B)을 끝내지 못해도 상시 감시만으로 분석기가 동작해야 한다. 작업 중 (180 − 나이) 10분 이상 초과는 기준선과 별개인 최소 안전선으로 항상 적용한다(2026-11-09 유지 결정, 2026-11-17 5분에서 10분으로 바꿈, 정지·가벼움 상태에서는 1분 이상(2026-11-18). ACGIH 열 스트레스 기준의 "몇 분"을 팀이 해석한 값이고, 고열이 아닌 작업장에서는 보수적인 최소선이다. 근거는 [분석설계_결정사항](분석관련문서/분석설계_결정사항.md) 8-5).
- 무거운 짐을 드는 등 정상 고강도 작업을 이상으로 보지 않도록, 기준선은 가속도로 구한 활동 강도별로 나눠 만든다.

### 6. 미착용·연동 해제 알림이 지나치게 많이 울릴 수 있다

- 지금 연결 판단은 20초간 데이터가 없으면 끊김이다. 측정 휴식 15초와 전송 주기 8초가 겹치면 잠깐 끊긴 것처럼 보일 수 있다. 알림은 끊김이 60초 이상 이어질 때만 낸다.
- 워치를 벗어도 되는 때는 근무 종료 뒤뿐이다(2026-11-05 결정). 휴게 중에도 회복 측정(시간표의 휴식마다 멈춘 뒤 심박 회복, 2026-11-13)을 해야 하므로 미착용·연결 끊김 알림을 그대로 낸다. 예외로 점심에는 워치를 벗거나 충전해도 되고, 미착용·연결 끊김·배터리 사유를 열지 않는다. 차고 있으면 최소 안전선과 맥박 신호 소실만 감시한다. 점심이 끝나고 5분이 지나도 벗고 있거나 끊겨 있거나 배터리가 낮으면 그때 사유를 연다(2026-11-13). 근무 시작부터 근무 종료까지는 휴게를 포함해 모두 '근무 중'으로 본다. 근무 종료 뒤에는 워치 센서를 끈다(2026-11-05 결정, 6단계).
- 워치 충전은 근무 전에 완충하는 것을 운영 규칙으로 둔다(2026-11-05 결정). 근무 중에는 벗고 충전할 틈이 없으므로, 배터리가 모자라면 `LOW_BATTERY` 알림으로 관리자가 대응한다.
- 작업자 폰 자체가 꺼지거나 앱이 종료되면 폰이 알림을 보낼 수 없다. 서버가 주기적인 하트비트가 끊기면 직접 "측정 끊김"을 만든다.

### 7. 폰 내부 저장 용량과 분석 부하

- PPG와 가속도는 각각 25Hz로, 8시간 교대에 채널당 약 72만 개 샘플이 쌓인다. 원시 신호는 3일만 보관하고(2026-11-13, 7일에서 줄임), 기준선에는 구간별 요약값만 쓴다.
- 기획서의 분석 툴은 Python(NeuroKit2·scikit-learn)으로 설계되어 있다. 폰 안에서는 그대로 돌릴 수 없으므로 Kotlin/Dart로 옮기거나 TFLite 등 경량 모델로 변환한다. 필터 구현과 부동소수점 차이 때문에 두 버전의 값이 완전히 같기는 어렵다. 비교는 "중간 값이 허용 오차 안이고 최종 판정(후보 여부)이 같다"를 기준으로 한다. 2026-11-20 Kotlin 이식(`phone/.../analysis/`, 표준 라이브러리만, sklearn·ONNX 없이 폰에서 학습)은 합성·실측 CSV 와 무작위 8시간 근무 50일에서 Python 과 다른 값 0개였다(상대 오차 1e-9). 다만 Isolation Forest 는 폰에서 학습해 트리가 sklearn 과 다르다([Analysis/README.md](../Analysis/README.md) "Kotlin 이식 비교").
- 분석은 Flutter UI 스레드가 아니라 네이티브 서비스나 별도 isolate에서 돌린다. 기존 앱에서 SpO2 데이터가 몰려 올 때 ANR이 난 적이 있다(2026-09-24).
- 앱을 다시 설치하거나 폰을 바꾸면 로컬 기준선이 사라진다. 서버에 올리지 않으므로 새 폰에서는 학습 기간을 다시 거친다. 그동안은 상시 감시만 알린다(2026-11-16).

### 8. 워치 배터리 8시간 목표가 아슬아슬하다

- Watch6(2026-11-03) 수집에서 측정 중 배터리가 73분 동안 84%에서 70%로 떨어졌다. 시간당 약 11.5%로, 완충해도 약 8.7시간이다.
- 이 수치는 SpO2 측정, 알림 화면 켜기, 진동을 넣기 전이다. 원 기획서는 "이벤트 기반 전송"을 전제로 했지만, 지금 설계는 25Hz 원시 신호를 폰으로 계속 보낸다.
- 근무 중에는 워치를 벗을 수 없으므로(휴게 포함) 근무 전 완충을 운영 규칙으로 둔다. 근무 중 충전으로 버티는 방식은 쓰지 않는다.
- 배터리는 15단계까지 미루지 않고 4단계의 8시간 수집에서 먼저 잰다. 모자라면 측정·휴식 비율, 전송 묶음 크기, SpO2 측정 간격을 조정한다.

## 권장 아키텍처

```mermaid
flowchart LR
  WW["작업자 워치 (기존 워치 앱)<br/>센서 수집 105초 + 휴식 15초<br/>알림 진동 · 10초 취소 (추가)"]
  WP["작업자 폰 (새 앱)<br/>생체 신호 로컬 DB 저장<br/>개인 기준선 분석기<br/>10초 취소 · 상태 결정<br/>상태 보고 · 하트비트"]
  SV["서버 (신규)<br/>Spring Boot + MySQL<br/>인증 · 역할 권한<br/>상태 · 알림 기록 저장<br/>FCM 발송 · 하트비트 감시"]
  MP["관리자 폰 (새 앱)<br/>현장 현황 대시보드<br/>위험 알림 목록 (최신순)<br/>확인 · 대응 기록<br/>푸시 수신 → 워치로 전달"]
  MW["관리자 워치<br/>알림 수신 모드 (측정 없음)<br/>진동 · 알림 화면"]
  WW -- "신호·배터리·착용·취소" --> WP
  WP -- "이상 알림" --> WW
  WP -- "상태·알림" --> SV
  SV -- "FCM 푸시" --> MP
  MP -- "조회·확인" --> SV
  MP -- "진동 알림" --> MW
```

워치와 폰 사이는 Wear OS Data Layer, 폰과 서버 사이는 HTTPS, 서버에서 관리자 폰으로는 FCM을 쓴다. 생체 신호는 작업자 폰을 벗어나지 않는다. 작업자 폰이 이상 여부와 상태를 정하고, 서버는 바뀐 상태와 알림 기록만 받아 관리자에게 전달한다. 작업자와 관리자는 같은 앱을 쓰고 로그인 역할에 따라 화면과 켜지는 서비스가 달라진다.

1단계에서 폰이 쓰기 시작한 워치 메시지는 다음과 같다. 경로 문자열은 폰 `WatchLink.kt`와 워치 `WatchDataRelay.kt`에 따로 있으므로 함께 바꾼다.

| 경로 | 방향 | 내용 |
| --- | --- | --- |
| `/psafety/samsung/ping` | 폰 → 워치 | 빈 값. 측정 서비스가 돌 때만 답한다 |
| `/psafety/samsung/pong` | 워치 → 폰 | 빈 값 |
| `/psafety/test` | 폰 → 워치 | 일련번호. 10단계 진동 알림도 이 경로를 쓴다 |
| `/psafety/test_reply` | 워치 → 폰 | `<일련번호>,<받은 쪽>`. 받은 쪽은 `tracking` 또는 `listener` |
| `/psafety/samsung/set_schedule` | 폰 → 워치 | `{"steps":[{"name","ms","sensors","sleep"}],"edaDuty":{"onMs","periodMs"}}`. `edaDuty`는 선택이고, 2026-11-09부터 폰은 `eda`와 `edaDuty`를 보내지 않는다. 3단계부터 측정 서비스가 응답하면 운영 일정을 보낸다. 워치가 저장해 다시 켜도 유지하고, 같은 내용이면 무시한다 |

3단계에서 추가로 쓰기 시작한 메시지는 다음과 같다. 경로 문자열은 폰 `WatchVitals.kt`와 워치 `WatchDataRelay.kt`에 따로 있으므로 함께 바꾼다.

| 경로 | 방향 | 내용 |
| --- | --- | --- |
| `/psafety/samsung/set_interval` | 폰 → 워치 | 내용은 쓰지 않는다. 워치가 배터리, 착용, `watch_info`를 다시 보낸다. 폰은 1분마다 보낸다 |
| `/psafety/samsung/watch_info` | 워치 → 폰 | `{"version","schedule","eda"}`. `eda`는 워치 0.1.13부터 있고 EDA 지원 여부다. 아직 모르면 키가 없다(2026-11-06). EDA를 뺀 뒤(2026-11-09) 폰은 이 값을 쓰지 않는다 |
| `/psafety/samsung/chunk` | 워치 → 폰 | `{"e","id","path","data"}`. 센서 묶음. `path`는 `hr_device`, `temperature`, `eda`, `ppg_raw`, `acc` 경로다 |
| `/psafety/samsung/ack` | 폰 → 워치 | 받은 청크 `id` 목록(JSON 배열). 워치는 ACK받지 못한 청크를 20초마다 다시 보내고 12시간까지 보관한다 |
| `/psafety/samsung/battery` | 워치 → 폰 | `{"percent","charging","t"}` |
| `/psafety/samsung/wear` | 워치 → 폰 | `{"worn","t"}` |

3단계에서는 저장소가 없어 ACK한 청크의 값은 최신값으로만 남는다. 폰 내부 DB 저장은 4단계에서 붙인다.

10단계에서 더한 메시지는 다음과 같다(2026-11-16, 워치 앱 0.1.14). 알림 경로는 폰 `WatchAlerts.kt`·`ManagerWatchRelay.kt`와 워치 `WatchDataRelay.kt`에, 하루 시간표는 폰 `WatchLink.kt`·`DayPlan.kt`와 워치 `WatchDayPlan.kt`에 따로 있으므로 함께 바꾼다. 워치는 측정 서비스가 꺼져 있어도 받도록 알림·역할 경로를 매니페스트 등록 `PhoneMessageListenerService`로 받는다. 폰은 관리자 '확인'(`/psafety/alert/cancel`) 하나만 매니페스트 등록 `AlertReplyListenerService`로 받고(관리자 폰에는 상시 서비스가 없음), 나머지는 지금처럼 실행 중 리스너로 받는다.

| 경로 | 방향 | 내용 |
| --- | --- | --- |
| `/psafety/alert/show` | 폰 → 워치 | `{"alertId","reason","text","remainMs"}`. 워치가 진동 → 화면 켜기 → 전체 화면 알림을 띄운다. 마감은 시각이 아니라 남은 ms이고 워치가 받은 순간부터 자기 시계로 센다(시계 차이). 관리자 알림은 `remainMs`가 없고 버튼이 '확인'이다 |
| `/psafety/alert/ack` | 워치 → 폰 | `{"alertId"}`. 알림을 띄웠음 |
| `/psafety/alert/cancel` | 워치 → 폰 | `{"alertId"}`. 작업자 '오알림 취소' 또는 관리자 '확인'. 작업자 취소는 닫기가 오지 않으면 워치가 0·2·4·6초에 다시 보내고, 폰은 같은 취소를 한 번만 처리한다(11단계). 관리자 폰은 받으면 서버에 `ACKNOWLEDGED`를 반영하고 `/dismiss`를 보낸다. 워치는 닫기가 오지 않으면 0·3·6초에 다시 보내고 9초 뒤 "폰에서 확인해 주세요"를 띄운다 |
| `/psafety/alert/dismiss` | 폰 → 워치 | `{"alertId","result"}`. 지금 떠 있는 알림이면 닫는다. `result`(11단계, 워치 0.1.15)가 `CANCELLED`면 "취소했습니다", `SENT`면 "이미 관리자에게 전송됨"(취소를 누른 뒤) 또는 "관리자에게 전송됨"을 2초 보여 준 뒤 닫는다. 없으면 바로 닫는다(관리자 확인·시험 알림). 0.1.14 이하 워치는 `result`를 무시하고 닫는다 |
| `/psafety/role` | 폰 → 워치 | `{"role":"WORKER"\|"MANAGER"\|"NONE"}`. 앱 시작·로그인·로그아웃 때 보낸다. MANAGER면 워치가 측정을 멈추고 재부팅·폰 메시지로도 켜지 않는다. WORKER면 사용자가 켜 둔 측정을 되살린다 |
| `/psafety/samsung/set_day_plan` | 폰 → 워치 | 근무 하루 시간표 `{"id","modes":{"oper","cont","idle","spo2"},"segments":[{"at","name","mode","rawPpg"}]}`. modes 값은 `set_schedule`의 steps 형식이다. 워치는 저장해 두고 자기 시계로 구간을 바꾸며, `rawPpg`가 거짓이면 원시 PPG를 보내지 않는다. 같은 `id`면 이어서 돈다. 근무 종료의 센서 없는 `set_schedule`이 끝낸다. 폰은 `watch_info`에 `dayPlan`이 있을 때만 보낸다(없으면 운영 일정) |
| `/psafety/samsung/watch_info` | 워치 → 폰 | 0.1.14부터 `"dayPlan": 1`을 더한다 |
| `/psafety/samsung/spo2` | 워치 → 폰(청크) | 하루 시간표의 SpO2 구간 표본 `[{"t","spo2","hr","accuracyFlag","status"}]`. 폰은 `raw_samples`(`type` = `spo2`)에 저장하고 상태 2(측정 완료)이고 값이 있는 것을 성공으로 본다 |

SOS 2차에서 더한 메시지는 다음과 같다(2026-11-23, 워치 앱 0.1.19). 경로는 폰 `WatchSos.kt`와 워치 `WatchDataRelay.kt`·`WatchSos.kt`에 따로 있으므로 함께 바꾼다. 폰은 SOS 요청을 실행 중 리스너(`WatchLink`)와 매니페스트 등록 `AlertReplyListenerService` 둘 다로 받고(앱이 죽어 있어도 받게), 요청 번호로 한 번만 처리한다. 워치는 상태를 매니페스트 등록 `PhoneMessageListenerService`로 받는다.

| 경로 | 방향 | 내용 |
| --- | --- | --- |
| `/psafety/sos/request` | 워치 → 폰 | `{"requestId"}`. 작업자가 워치 SOS 원을 1.5초 누르거나 3번 탭했다. 폰은 폰 SOS 버튼과 같은 `StatusEngine.sosAction`으로 SOS를 연다(이미 열려 있으면 그대로). 워치는 상태가 올 때까지 2초마다 다시 보내고, 8초 안에 오지 않거나 가까운 폰이 없으면 W12b '보내지 못했어요'를 띄운다 |
| `/psafety/sos/state` | 폰 → 워치 | `{"eventId","stage","location"}`. SOS를 열거나 단계·위치가 바뀔 때마다 보낸다(폰에서 누른 SOS도). `stage`는 `SENDING`·`RECEIVED`·`ACKNOWLEDGED`·`RESOLVED`·`CANCELLED`, `location`은 `LOCATING`·`QUEUED`·`UNAVAILABLE`이다. 열 수 없으면(작업자로 로그인 안 됨 등) `{"stage":"FAILED","requestId","error"}`를 보낸다. 작업자 워치는 새 SOS면 진행 화면을 열고 알람을 울린다. 관리자 워치는 무시한다 |

SOS 알람 소리(SOS 2차, 2026-11-20 앱 파트 결정): 작업자·관리자의 폰·워치가 알람 용도(`USAGE_ALARM`) 소리를 반복하고, 울리는 동안 알람 음량을 최대로 올렸다가 멈추면 되돌린다. 알람 용도라 무음·진동 모드에서도 울린다. 방해 금지 모드에서 '알람 허용'을 꺼 두었으면 앱이 넘을 수 없다.

| 기기 | 언제 울리나 | 언제 멈추나 |
| --- | --- | --- |
| 작업자 폰 | SOS를 열 때(폰·워치 어느 쪽에서 눌렀든) | 관리자 확인, 작업자 취소, 대응 완료, 최대 60초. 알림 창을 열어도 멈춘다(반복 알림 규칙) |
| 작업자 워치 | 폰이 새 SOS 상태를 보낼 때 | 관리자 확인, 작업자 취소, 대응 완료, 최대 60초 |
| 관리자 폰 | SOS 푸시(긴급 채널 `alerts_urgent_v2`, 재알림 포함) | 관리자 확인·대응 완료(앱이나 워치, 다른 관리자가 해도 `SOS_HANDLED` 푸시로), 작업자 취소. 알림을 누르거나 알림 창을 열어도 소리는 멈춘다 |
| 관리자 워치 | SOS 알림(`/psafety/alert/show`의 `reason` = `SOS`) | '확인' 뒤 폰의 닫기, 작업자 취소, 폰에서 확인, 다른 관리자의 확인·대응 완료 |

하루 시간표 구간(근무 시작 S 기준): 기준선 S ~ S+2분(연속 측정·원시 PPG) → 작업(측정 105초 / 쉼 15초, 원시 PPG 끔) → 휴식 창 T−2 ~ T+7분(연속 측정·원시 PPG) → SpO2 T+7분부터 45초(정지 상태일 때만, 끝나면 바로 끔) → 휴식 후반 → 다음 작업(T+m). 점심은 S+4시간부터 1시간이고, 휴식 창 끝(T+7)이 점심 시작을 넘는 휴식은 건너뛴다. 계획은 12시간치이고 끝 구간은 센서 없음이다.

## 알림 흐름

```mermaid
flowchart TD
  V["생체 이상 감지<br/>폰 분석기가 판정 · 취소 가능"] --> W["워치 진동 알림<br/>폰에서 10초 타이머"]
  W --> D{"10초 안에 취소?"}
  D -- "예" --> C["폰 DB에만 기록<br/>관리자 통보 없음"]
  D -- "아니오 → 폰이 상태 변경" --> S
  SOS["SOS 요청<br/>작업자가 폰에서 · 긴급 · 즉시 통보"] --> S
  DEV["배터리·착용·연결<br/>10% 이하 · 벗음 · 60초 끊김<br/>즉시 통보"] --> S
  S["서버<br/>폰이 보낸 상태 반영 · 알림 기록 저장 → FCM 발송<br/>(생체 신호는 받지 않음)<br/>폰 하트비트가 끊기면 서버가 직접 경고로 표시"] --> M["관리자 폰 진동 → 관리자 워치 진동<br/>대시보드 · 알림 목록 갱신"]
  M --> R["관리자 확인 · 대응 완료<br/>알림 기록 종료 · 정상 복귀는 폰이 판단<br/>(SOS는 폰에 해제 전달)"]
```

취소 단계는 생체 이상에만 있고, 나머지는 바로 서버로 간다. 작업자가 취소한 알림은 서버로 보내지 않고 폰 내부 DB에 남겨 오알림률 계산에 쓴다.

- **중복 억제:** 같은 사유가 이미 열려 있으면 폰이 상태 변경을 다시 보내지 않는다.
- **배터리:** 10% 이하로 내려갈 때 한 번만 보내고, 충전을 시작하거나 15% 이상으로 올라가면 자동으로 닫는다. 10% 근처에서 오르내리며 알림이 반복되는 것을 막기 위해서다.
- **오프라인 대기열:** 작업자 폰이 서버에 보내지 못한 상태 변경·SOS는 로컬에 쌓아 두고 재시도한다. `client_event_id`로 서버가 중복 수신을 걸러낸다.
- **미확인 재알림(14단계, 2026-11-17 결정):** 아무도 '확인'하지 않은(OPEN) SOS·생체 이상 알림을 서버가 3분마다 최대 3번 다시 푸시한다(첫 발송 15분 안의 알림만). '확인'·대응 완료·작업자 취소면 멈춘다. 배터리·미착용·연결 끊김·폰 끊김은 다시 보내지 않는다. 회차는 보내기 전에 세므로 그 회차의 발송이 실패해도 쓴 것으로 친다("최대 3번 시도", PR #84 리뷰).

## DB 설계

서버 DB에는 생체 신호를 저장하지 않는다. 서버가 갖는 것은 계정·작업 정보, 작업자 상태(정상/경고), 관리자 알림 기록, 근무 이력(구역·시각)뿐이다. 측정값·기준선·판정 근거·설문 응답은 모두 작업자 폰 내부 DB에만 남는다.

### 서버 DB (MySQL)

2026-11-06에 DB를 단순화했다. 구역별 담당 관리자와 서버의 근무 이력, 작업 전·후 설문을 두지 않고, 1인 1폰·1인 1워치를 전제로 별도 테이블 대신 컬럼에 둔다. 단순화 전 설계와 비교는 팀 채널에 공유한 `DB_단순화_방안(1106).pdf`에 있다(저장소에는 없음). 2026-11-10에 관리자 '근무 기록' 탭을 위해 근무 이력(`work_shifts`)과 근무 구역(`zones`)을 다시 두기로 해(V5) 서버 테이블은 6개다. 구역은 표시·필터용이고 구역별 담당 관리자는 여전히 두지 않는다. 최신 DB 문서는 [docs/산출문서/](산출문서/README.md)의 DB 요구사항 분석서와 테이블 명세서다.

| 테이블 | 주요 컬럼 | 만드는 단계와 비고 |
| --- | --- | --- |
| `users` | user_id, emp_no(사번), name, phone, login_id, password_hash(bcrypt), role(WORKER/MANAGER) | V1. 단계마다 컬럼을 더한다. 5단계(V2): `must_change_password`(기본 참), 수집 동의(`consent_agreed`, `consent_agreed_at`), 등록 워치(`watch_node_id`). V3(2026-11-10): `id` → `user_id`, `employee_no` → `emp_no`로 이름을 바꿨다(고유키 이름도 `uq_users_emp_no`). 11-09에는 같은 이유로 `id`를 두기로 했다가 팀 결정으로 바꿨다. V3가 적용된 DB에 V3 이전 코드로 서버를 켜면 옛 시드가 없는 `id` 열에 INSERT하다 실패하고, 그 실패 기록 때문에 최신 코드도 켜지지 않는다(복구는 [troubleshooting.md](troubleshooting.md) "열 이름 변경(V3)"). 다른 테이블의 `user_id`는 `users.user_id`를 가리킨다. API 응답 이름(`userId`, `employeeNo`)은 바꾸지 않았다. 로그인 잠금·동의서 버전·철회 시각·워치 모델/앱 버전/등록 시각은 두지 않는다(2026-11-06). V6(2026-11-10): 관리자 담당 구역 `managed_zone_id`(`zones` 참조, 관리자만, 작업자는 NULL), `birth_year`(나이는 저장하지 않고 폰이 계산. 13단계 계획에서 앞당겨 작업자 '내 정보'에 나이를 보임). V7(2026-11-11, 8단계): `fcm_token`(512자. 로그인·앱 시작·토큰 교체 때 폰이 등록하고 로그아웃하면 지움. 한 폰에서 계정을 바꾸면 같은 토큰은 마지막 계정에만 남김). 재직 여부·비상 연락처는 정해지지 않음 |
| `worker_status` | user_id(1인 1행, `users.user_id` 참조), worker_status(NORMAL/WARNING, 2026-11-10 `status`에서 이름 변경), reasons(열린 사유 코드를 쉼표로 이음), status_changed_at·status_event_id(마지막으로 반영한 상태 보고) | V4(6단계). 근무 단계 `phase`(BEFORE_WORK/WORKING/BREAK/OFF_WORK)와 `phase_changed_at`·`phase_event_id`, 마지막 하트비트 시각(`last_heartbeat_at`, 서버 시각), 워치 연결 여부(`watch_connected`)도 여기에 둔다. V5(2026-11-10): 진행 중인 근무 `shift_id`(`work_shifts` 참조, 근무가 끝나면 NULL). 현재 구역은 따로 두지 않고 `shift_id`로 읽는다. V6(2026-11-10): 워치 배터리 `watch_battery`(0~100%), `watch_charging`, 그 값을 폰이 받은 시각 `watch_battery_at`(폰 기준), 폰이 워치 데이터를 마지막으로 받은 시각 `watch_last_received_at`(폰 기준, 관리자 화면의 "N시 N분부터 수신 없음"). 관리자 작업자 상세에 보이려고 하트비트로 받는다(서버 코드는 7단계). 배터리는 생체 신호가 아닌 기기 상태다. 측정값은 두지 않는다 |
| `zones` | zone_id, zone_name(고유), active, sort_order, created_at | V5(2026-11-10). 관리자가 추가·이름 수정·사용 끄기를 한다. 과거 근무가 가리키므로 지우지 않고 `active`를 끈다. 꺼진 구역은 근무 시작 설문 블록에서만 숨긴다. 구역은 한 단계이고 근무 한 번에 구역 하나다(2026-11-10, 시안의 동·도크 2단계와 근무 중 구역 변경은 하지 않음). 관리자 담당 구역은 `users.managed_zone_id`(V6) |
| `work_shifts` | shift_id, user_id, zone_id(NULL 허용), start_event_id(근무 시작 보고의 `clientEventId`, 고유), started_at, ended_at, break_seconds | V5(2026-11-10). 근무 1회 = 1행. 근무 단계 보고로 서버가 만들고 닫는다(아래 "근무 이력 규칙", 서버 코드는 7단계). 시각은 폰 기준이다. V9(10단계)에 `schedule_id`(그 근무에 쓴 `work_schedules` 행, NULL 허용: 옛 앱·기본값·오프라인·모르는 번호)를 더했다(2026-11-13 결정). 휴게 합계에는 자동 기록한 휴식과 점심이 모두 들어간다 |
| `work_schedules` | schedule_id, work_date(한국 날짜), zone_id(구역, NULL이면 전체), work_minutes(n, 30~110, 10분 단위), break_minutes(m, 10~30), created_by(입력한 관리자), created_at | V9(2026-11-13 결정, 2026-11-16 팀 결정으로 13단계에서 10단계로 앞당김). 관리자가 날짜·구역마다 입력하는 근무 시간표. 같은 날짜·구역을 다시 입력하면 새 행을 더하고(이력), 그 날짜·구역의 가장 큰 `schedule_id`가 그 값이다. 작업자는 고른 구역의 값을 쓰고, 그날 구역 값이 없으면 전체 값(`zone_id` NULL)을 쓴다. 행은 지우지 않는다. 점심(근무 시작 + 4시간부터 1시간)과 측정 주기는 테이블에 두지 않는다. 보관: 과제가 끝나면 지운다(`work_shifts.schedule_id`를 먼저 비우고, `zones`보다 먼저 지움) |
| `alerts` | alert_id(2026-11-10 `id`에서 이름 변경), user_id, client_event_id(중복 방지), 사유 코드, 발생 시각(폰 기준), 서버 수신 시각(`received_at`) | 6단계. 위험 수준은 두지 않는다(2026-11-06, 긴급도는 사유 코드로 안다). `received_at`은 통보 지연을 폰→서버와 서버→관리자 폰 구간으로 나누고, 같은 사유 재알림 억제(5분)를 서버 시계로 판정하는 데 쓴다. 처리 상태 `alert_status`(OPEN/ACKNOWLEDGED/RESOLVED/AUTO_CLEARED, 2026-11-10 `status`에서 이름 변경. V8로 작업자 취소 CANCELLED를 더함), 확인 시각·확인자, 완료 시각·완료자, 사유 문구(`message`, 사유 코드로 서버가 정함). V6(2026-11-10): 관리자 처리 메모 `resolution_note`(확인·대응 완료 때 관리자가 적음, 작업자가 쓰는 글이 아님)와 처리 결과 `resolution_result`(`REST_CHECKED` 휴식 후 상태 확인, `HANDED_OVER` 추가 지원 인계, `FALSE_ALARM` 오작동·잘못된 요청. 15단계 오알람률에 씀). 서버 코드는 7단계. V7(2026-11-11, 8단계)로 FCM 발송 시각(`sent_at`, 서버가 보내기 직전, 관리자 토큰이 없으면 NULL)과 관리자 폰 최초 수신 시각(`delivered_at`, 폰 보고를 서버 시계로 고친 값, 처음 보고만)을 더했다. V8(2026-11-12, 9단계)로 SOS 위치 `latitude`·`longitude`(DECIMAL(9,6), 위도·경도만, SOS 알림에만 쓰고 SOS 뒤에 따로 와서 처음에는 NULL)와 작업자 취소 시각 `cancelled_at`(서버 시계)을 더했다. V11(2026-11-17, 14단계)로 미확인 재알림 횟수 `repush_count`(INT, 기본 0, 첫 알림은 세지 않음)와 마지막 재알림 시각 `last_pushed_at`(서버 시계, 없으면 `sent_at`부터 셈)을 더했다. 측정값·기준선 값은 넣지 않는다 |
| `refresh_tokens` | token_id, user_id, token_hash(SHA-256), expires_at | V1. V3(2026-11-10)에서 PK `id`를 `token_id`로 바꿨다. 토큰 회전용. 원문은 저장하지 않는다. 갱신에 쓴 토큰은 행을 지우지 않고 `expires_at`을 유예 시간(30분) 뒤로 앞당긴다(2026-11-09, 컬럼 변경 없음). V1 파일의 "한 번 쓰면 행을 지운다" 주석은 적용된 V 파일이라 고치지 않는다. 만료된 행은 그 계정이 다음에 로그인·갱신할 때 지운다. V12(2026-11-24, PR #142 리뷰)로 토큰 계열 `family_id`(CHAR(36) UUID, 색인)를 더했다: 로그인마다 새 값을 만들고, 갱신으로 받은 토큰은 쓴 토큰의 값을 이어받는다. 세션 로그아웃이 유예 중인 옛 토큰까지 함께 지우는 데 쓴다. V12 전에 있던 행은 하나씩 따로 계열이 된다 |

- **두지 않는 것:** 처음 V1에 있던 `sites`, `zones`, `manager_zones`, `work_shifts`, `app_installs`는 2026-11-06에 공용 DB를 비우고 V1을 `users`, `refresh_tokens`만 만들도록 다시 써서 없앴다. 그중 `zones`, `work_shifts`는 2026-11-10 V5로 새 설계로 다시 만들었다(현장 `sites`와 `manager_zones` 테이블은 두지 않는다. 관리자 담당 구역은 2026-11-10에 한 관리자 한 구역으로 정해 `users.managed_zone_id` 열로 둔다(V6). 소속(현장)·근무조는 두지 않는다). 계획만 있던 `user_consents`, `devices`, `notification_deliveries`, `measurement_configs`는 만들지 않는다.
- **잃는 것:** 동의는 여부와 마지막 동의 시각만 남고(버전·철회 시각 없음), 워치는 node id만 남는다. 워치 교체 이력과 관리자별 수신 기록은 남지 않는다. 로그인 실패 잠금과 요청 횟수 제한은 없다(2026-11-06). 통보 지연 3초는 첫 관리자 폰 수신(`delivered_at`)으로 재고, 서버 수신 시각(`received_at`)으로 구간을 나눈다. 서버 근무 이력은 근무마다 시작·종료 시각, 구역, 휴게 합계만 남고, 휴게 하나하나의 시각은 작업자 폰 `work_events`에만 있다. 근무 시작 설문 응답(수면·피로·스트레스·증상)은 서버에 없다.
- **보관 기간(2026-11-10, 동의서와 같음):** `users`는 계정을 삭제하거나 과제가 끝나면(최종 시연 뒤) 지운다. `worker_status`·`alerts`(SOS 위치 포함)·`work_shifts`도 과제가 끝나면 모두 지우고, 그 전에는 자동으로 지우지 않는다(15단계 평가 지표 계산에 쓴다). `worker_status.shift_id`가 `work_shifts`를 가리키므로, 지울 때는 `worker_status`를 먼저 지우거나 `shift_id`를 NULL로 비운 뒤 `work_shifts`를 지우고(PR #39 리뷰), `users.managed_zone_id`도 `zones`를 가리키므로(V6) 관리자 계정을 남긴다면 `managed_zone_id`를 NULL로 비우거나 `users`를 먼저 지운 뒤 `zones`를 지운다(PR #41 리뷰). 관리자가 CSV로 저장한 사본(관리자 폰 `Download/`)은 서버 삭제와 따로 남으므로, 과제가 끝나면 관리자가 직접 지우는 것을 7단계 운영 규칙으로 둔다(PR #41 리뷰). 상태·사유·알림 기록은 측정값이 아니어도 건강 상태를 드러내므로 민감정보로 보고 동의서의 민감정보 항목에 넣었다. 근무 이력(구역·근무 시각)은 아직 동의서에 없다(아래 "팀이 결정해야 할 사항").
- **측정 주기:** 측정 105초 + 휴식 15초는 테이블 없이 서버 설정값으로 두고 API로 내려준다(14단계). 모든 작업자에게 같은 값이다. 근무 시간표는 2026-11-13 결정으로 관리자가 날짜마다 입력하는 근무 시간표(작업 n, 휴식 m)를 서버 새 테이블 `work_schedules`(위 표)에 이력으로 저장한다(2026-11-13). 시간표는 구역별로 입력한다: 같은 날짜에 구역 값(`zone_id`)과 전체 값(`zone_id` 없음)을 둘 수 있고, 작업자는 근무 시작 설문에서 고른 구역의 값을 쓴다. 그날 이전 가장 최근 날짜에서 구역 값이 있으면 구역 값, 없으면 전체 값을 쓰고, 하나도 없으면 기본값이다. 관리자는 모든 구역의 시간표를 입력할 수 있다(2026-11-13 5차). 입력 범위는 n 30~110분(10분 단위, 2시간 미만, 2026-11-16 15분 단위에서 바꿈), m 10~30분이고, 입력하지 않은 날은 직전 날짜 값을, 한 번도 없으면 기본값(50분 / 10분, 아무것도 입력하지 않은 초기값, 2026-11-16 1시간 45분 / 15분에서 바꿈)을 쓴다. 이 과제의 현장 시간표는 팀이 정한 1시간 40분 / 20분(고증 값이 아님. 실제 조립 현장의 2시간 작업 · 10분 휴식을 계산하기 쉽게 2시간 주기로 맞춤, 2026-11-20 정정)이고 관리자가 입력한다(2026-11-16). 오늘·앞으로의 날짜만 입력할 수 있고, 근무 중에 바꾼 값은 다음 근무 시작부터 적용한다. 점심은 근무 시작 4시간 뒤부터 1시간 고정이고 점심 뒤 n 주기를 새로 시작하며, 휴식 창(T + 7분)이 점심 시작을 넘는 휴식은 건너뛴다. 근무 종료를 누를 때까지 n·m 주기를 반복하고(점심은 한 번), 자정을 넘는 야간 근무는 다루지 않는다(근무 날짜 = 근무 시작 날짜). 측정 주기 105초 / 15초는 서버 설정값 그대로다.

스키마는 Flyway로 관리한다. 파일은 `server/src/main/resources/db/migration/V번호__설명.sql`이고, 서버가 켜질 때 적용되지 않은 파일만 실행한다. 이미 적용한 파일은 고치지 말고 다음 번호의 새 파일을 추가한다. 시험 계정은 `db/seed-local/`에 있고 `local` 프로필에서만 들어간다(`bootRun`과 `bootRunShared` 모두 이 프로필을 켜므로 로컬 DB와 공용 DB에 들어간다). 평소에는 로컬 MySQL 8.0에 켜고, 공용 DB에는 최신 `main`에서 `gradlew bootRunShared`로만 켠다([server/README.md](../server/README.md)). 새 마이그레이션은 로컬에서 "옛 코드 → 새 스키마 → 옛 코드 → 새 코드" 순서로 시험한 뒤 합친다.

**DB 시각은 UTC다(2026-11-11 확인).** 서버는 시각을 `Instant`로 다루고, Hibernate는 이것을 MySQL `DATETIME(3)`에 UTC로 쓴다. 이 저장 방식은 `application.properties`의 `hibernate.type.preferred_instant_jdbc_type=TIMESTAMP_UTC`로 고정해 두었다(라이브러리 기본값과 같은 값, PR #52 리뷰). 접속 주소의 `serverTimezone=Asia/Seoul`은 이 저장 방식도, DB 세션 시간대도 바꾸지 않는다. 반면 SQL의 `NOW()`·`CURRENT_TIMESTAMP`는 그 DB 서버의 시간대를 쓰고, 지금은 로컬·공용 DB 모두 한국 시간이다. 로컬 compose DB는 `compose.yaml`의 `TZ: Asia/Seoul` 때문이고, 로그인 직후 `refresh_tokens.expires_at`(서버가 쓴 지금 + 14일)이 `NOW()`보다 9시간 이르게 찍히는 것으로 확인했다. 공용 DB(8.0.26)는 `@@global.time_zone` = `SYSTEM`, `@@system_time_zone` = `KST`이고 `NOW(3)`가 `UTC_TIMESTAMP(3)`보다 9시간 늦었다(2026-11-11 확인). DB 서버를 옮기면(학교·클라우드 배포) 그 서버의 시간대가 다를 수 있으니 같은 쿼리(`SELECT @@global.time_zone, @@system_time_zone, NOW(3), UTC_TIMESTAMP(3);`)로 다시 확인한다. 앱과 API는 읽을 때 다시 바꾸므로 맞게 보이고, 사람이 DB를 직접 볼 때와 SQL로 집계할 때만 어긋난다. 그래서 다음을 지킨다.

- DB에 시각을 넣는 SQL(시드, `V` 파일의 데이터 변경)은 `NOW()` 대신 `UTC_TIMESTAMP(3)`를 쓴다. 열 기본값에 `CURRENT_TIMESTAMP`를 두지 않는다. 시드의 `zones.created_at`은 2026-11-11에 `UTC_TIMESTAMP(3)`로 바꿨다. 그 전에 시드가 만든 구역 3개는 한국 시간(로컬·공용 DB 모두)으로 남아 있지만 이 열은 화면·API에서 쓰지 않는다.
- Workbench 등으로 직접 볼 때는 9시간을 더해 읽는다. 예: `started_at`이 `2026-11-10 23:00`이면 한국 시간 11-11 08:00 근무다.
- SQL로 날짜별로 묶거나 기간을 자를 때(15단계 평가 지표 등)는 한국 시간으로 바꾼 뒤 쓴다. 예: `DATE(CONVERT_TZ(received_at, '+00:00', '+09:00'))`. "최근 5분"처럼 지금과 비교할 때는 `NOW()`가 아니라 `UTC_TIMESTAMP()`와 비교한다.
- 서버의 저장 방식을 한국 시간으로 바꾸지 않는다. 공용 DB에 이미 UTC로 쌓인 근무·알림 기록과 섞인다.
- Flyway가 쓰는 `flyway_schema_history.installed_on`은 DB 기본값이라 한국 시간이다(로컬·공용 DB 모두).

### 서버 API

응답은 모두 `{success, message, data}` 형식이다. 토큰이 없거나 만료되면 401, 역할이 맞지 않으면 403이다.

| API | 권한 | 요청 | `data` |
| --- | --- | --- | --- |
| `POST /api/auth/login` | 없음 | `loginId`, `password` | `accessToken`, `refreshToken`, `userId`, `loginId`, `name`, `role`. 아이디·비밀번호가 틀리면 401 |
| `POST /api/auth/refresh` | 없음 | `refreshToken` | 로그인과 같다. 쓴 토큰은 유예 시간(`JWT_REFRESH_GRACE`, 기본 30분) 뒤에 무효가 되고, 그 안에 다시 오면 새 토큰을 한 번 더 준다. 없거나 만료되거나 유예가 지난 토큰이면 401 |
| `POST /api/auth/logout` | 로그인 | 없음 | 없음. 그 계정의 refresh 토큰을 모두 지운다 |
| `POST /api/auth/logout/session` | 로그인 | `refreshToken` | 없음. 그 refresh 토큰의 계열(같은 로그인에서 회전으로 이어진 토큰, 30분 유예 중인 옛 토큰 포함, V12)을 모두 지우고 FCM 토큰은 남긴다. 관리자 웹 대시보드 로그아웃용이며, 같은 관리자의 폰 로그인·푸시는 그대로다(폰은 다른 계열, 2026-11-23). 다른 계정의 토큰이나 없는 토큰이면 아무것도 하지 않는다 |
| `POST /api/auth/password` | 로그인 | `currentPassword`, `newPassword` | 없음. 새 비밀번호는 8~64자, 영문과 숫자를 각각 1개 이상, 현재와 달라야 한다. 현재 비밀번호가 틀리거나 규칙을 어기면 400. 성공하면 `mustChangePassword`가 거짓이 되고 지금 로그인은 유지된다(5단계) |
| `GET /api/me` | 로그인 | 없음 | `name`, `employeeNo`, `mustChangePassword`, `consentAgreed`, `watchNodeId`(등록 전 null). 폰은 이 값으로 첫 로그인 흐름 중 어디부터 보여 줄지 정한다(5단계). 구역(`zones`)은 2026-11-06에 뺐다. 7단계부터 `birthYear`(없으면 null), 관리자는 `managedZoneId`·`managedZoneName`(담당 구역 없으면 null, 구역이 꺼졌어도 이름은 그대로)을 더했다(V6) |
| `PUT /api/me/fcm-token` | 로그인 | `token`(FCM 등록 토큰, 512자까지) | 없음. 그 계정 폰의 FCM 토큰을 등록한다. 같은 토큰을 가진 다른 계정의 값은 지운다(한 폰에서 계정을 바꾼 경우). 폰 네이티브가 로그인·앱 시작·토큰 교체 때 부른다(8단계) |
| `DELETE /api/me/fcm-token` | 로그인 | 없음 | 없음. 그 계정의 FCM 토큰을 지운다. `POST /api/auth/logout`도 같이 지운다(8단계) |
| `POST /api/worker/consent` | WORKER | 없음 | 없음. 수집 동의와 시각을 남긴다. 거절은 폰이 로그아웃하므로 기록하지 않는다(5단계) |
| `POST /api/worker/consent/withdraw` | WORKER | 없음 | 없음. 수집 동의를 철회한다(14단계): `consent_agreed`만 거짓으로 바꾸고 마지막 동의 시각·계정·근무 이력·알림 기록은 남긴다. 근무 중(서버 `worker_status`가 WORKING·BREAK)이면 409에 `data.code` = `ON_DUTY`. 근무 단계 보고와 겹쳐도 한쪽만 이기도록 `worker_status` 행을 잠그고 보며, 근무 단계 보고도 행을 잠근 뒤 계정을 읽는다. 이미 철회했어도 다시 부르면 성공한다. 폰은 성공하면 생체 데이터를 지운다(아래 "동의 철회") |
| `POST /api/worker/devices` | WORKER | `nodeId`(1~64자) | `nodeId`. 계정의 워치를 등록하거나 바꾼다(5단계) |
| `GET /api/worker/devices/me` | WORKER | 없음 | `nodeId`. 등록 전이면 null(5단계) |
| `PUT /api/worker/status` | WORKER | `status`(NORMAL/WARNING), `reasons`(사유 코드 목록, 10개까지), `changedAt`(폰 시각, ISO-8601), `clientEventId`(UUID). 9단계부터 `sosCancelled`(작업자가 SOS를 직접 취소한 보고에만 참, 생략하면 거짓) | `applied`, `alerted`(이번에 알림 기록을 만든 사유), `sosCancelled`(이 보고로 SOS 알림을 취소했는지, 9단계). 저장된 `changedAt`보다 오래되었거나 마지막으로 받은 `clientEventId`와 같으면 버리고 `applied`가 거짓이다. 상태와 사유 목록이 맞지 않거나(사유가 있는데 NORMAL 등), 모르는 사유, `PHONE_OFFLINE`이면 400(6단계). `sosCancelled`가 참이고 저장된 사유 목록에 있던 SOS가 이 보고로 빠지면 그 작업자의 마지막 SOS 알림을 CANCELLED로 닫고(`cancelled_at`) 모든 관리자에게 `SOS_CANCELLED` 푸시를 보낸다. 관리자가 먼저 대응 완료한 SOS는 바꾸지 않는다. 표시 없이 SOS가 빠지면 사유 목록만 반영한다. 취소 표시와 함께 SOS를 보내면 400(9단계) |
| `PUT /api/worker/sos/location` | WORKER | `clientEventId`(SOS를 연 상태 보고의 번호), `latitude`(−90~90), `longitude`(−180~180) | `applied`(이미 위치가 있어 남기지 않았으면 거짓). 그 SOS 알림에 처음 온 위치만 소수 여섯째 자리로 남긴다. 그 보고로 만든 SOS 알림이 없으면 404, 범위 밖이면 400. 폰은 위치를 잡을 때까지 SOS를 붙잡지 않고 먼저 보낸 뒤 같은 outbox로 보낸다(9단계) |
| `PUT /api/worker/phase` | WORKER | `phase`(BEFORE_WORK/WORKING/BREAK/OFF_WORK), `changedAt`, `clientEventId`. 7단계부터 누른 버튼 `workEvent`(WORK_START/BREAK_START/BREAK_END/WORK_END)와, 근무 시작에 `zoneId`(생략 가능)를 더한다 | `applied`. 버리는 규칙은 상태와 같다. 수집 동의 전에 WORKING을 보내면 403(6단계). 7단계부터 이 403 응답에 `data.code` = `CONSENT_REQUIRED`를 넣어 다른 403과 구분한다(아래 "다시 동의 전의 틈"). 7단계부터 동의 검사는 근무를 여는 보고(근무 시작, 또는 근무 밖에서 근무 중·휴게로 가는 보고)에만 하고, 휴게 시작·끝과 근무 종료는 동의가 없어도 받는다(PR #51 리뷰: 근무 중에 동의가 풀려도 근무가 서버에 끝나지 않은 채 남거나 폰이 일한 근무를 되돌리지 않게). 동의 검사는 오래되었거나 이미 받은 보고를 버린 뒤에 한다. 이미 반영한 근무 시작이 동의가 풀린 뒤 다시 와도 403이 아니라 `applied` 거짓이다(PR #46 리뷰). 7단계부터 반영한 보고로 `work_shifts`를 만들고 닫는다(아래 "근무 이력 규칙"). 모르는 `zoneId`는 400으로 거절하지 않는다(폰 outbox가 400 보고를 버려 근무 단계까지 잃기 때문) |
| `GET /api/zones` | 로그인 | 없음 | 사용 중인(`active`) 구역 목록 [{`zoneId`, `zoneName`, `sortOrder`, `active`}], `sort_order`·번호 순. 근무 시작 설문 블록용. 폰은 받아 둔 목록을 네이티브 SharedPreferences(`zone_cache`)에 캐시해 서버에 닿지 못해도 보여 주고, 목록이 아예 없으면 구역 없이 시작한다(7단계) |
| `GET /api/worker/schedule` | WORKER | `zoneId`(근무 시작 설문에서 고른 구역, 생략하면 전체 값) | 오늘(한국 날짜) 그 구역의 근무 시간표(구역 값이 없으면 전체 값): `scheduleId`(직전 값을 이어 쓰면 그 행, 기본값이면 NULL), `workDate`, `workMinutes`, `breakMinutes`, `source`(SET/CARRIED/DEFAULT), `lunchStartMinutes`(240), `lunchMinutes`(60), `measureSeconds`(105), `restSeconds`(15). 폰은 근무 시작 때 부르고, 실패하면 마지막으로 받은 값을 쓴다. 근무 시작 보고(`PUT /api/worker/phase`, `WORK_START`)에 쓴 `scheduleId`를 넣고 서버는 `work_shifts.schedule_id`에 남긴다(10단계 V9). 구역이 없거나 모르는 번호면 전체 값을 쓴다(근무 시작을 막지 않으려고 404로 거절하지 않음). 폰은 최대 약 3초 기다리고 실패하면 마지막 값, 그것도 없으면 기본값이다 |
| `GET /api/manager/schedules` | MANAGER | `from`, `to`(날짜), `zoneId`(생략 가능) | 날짜·구역별(전체 포함) 최신 근무 시간표와 입력 관리자·입력 시각(10단계 V9). `zoneId`를 주면 그 구역 값과 전체 값만 준다. 기간이 거꾸로이거나 366일을 넘으면 400 |
| `PUT /api/manager/schedules/{date}` | MANAGER | `zoneId`(NULL이면 전체), `workMinutes`(30~110, 10분 단위), `breakMinutes`(10~30) | 그 날짜·구역에 새 행을 더한다. 관리자는 모든 구역을 입력할 수 있다. 없는 구역은 404. 오늘·앞으로의 날짜만, 범위 밖이면 400. 진행 중인 근무에는 적용하지 않는다(10단계 V9). 관리자 입력 화면은 13단계에 프론트 담당이 만든다 |
| `GET /api/manager/zones` | MANAGER | 없음 | 꺼진 구역까지 모든 구역(형식은 `GET /api/zones`와 같다). 구역 관리 화면에서 꺼진 구역을 다시 켜고, 근무 기록 구역 필터에 지난 구역을 보이려고 더했다(7단계) |
| `POST /api/manager/zones` | MANAGER | `zoneName`(1~50자, 앞뒤 공백 지움), `sortOrder`(생략하면 맨 뒤) | 만든 구역. 같은 이름(대소문자 구분 없음, DB UNIQUE와 같음)이 있으면 409. 두 요청이 동시에 와 UNIQUE에 막혀도 409다(7단계) |
| `PATCH /api/manager/zones/{zoneId}` | MANAGER | `zoneName`, `sortOrder`, `active`(모두 생략 가능, 비운 값은 그대로) | 바뀐 구역. 이름 수정, 순서 수정, 사용 끄기·켜기. 지우는 API는 두지 않는다. 없는 구역은 404, 같은 이름은 409. 이름을 바꾸면 지난 근무 기록에 보이는 이름도 바뀐다(7단계) |
| `PATCH /api/manager/me/zone` | MANAGER | `zoneId`(null이면 담당 구역 없음 = 처음부터 전체) | `managedZoneId`, `managedZoneName`. 사용 중인 구역만 고를 수 있고 없거나 꺼진 구역은 400(7단계) |
| `GET /api/manager/shifts` | MANAGER | `userId`, `zoneId`, `from`, `to`(근무 시작 시각 기준 `from` 이상 `to` 미만, ISO-8601), `page`(0부터, `page`×`size`가 int를 넘으면 400), `size`(기본 30, 최대 200), 모두 생략 가능 | `items`[{`shiftId`, `userId`, `workerName`, `employeeNo`, `zoneId`, `zoneName`, `startedAt`, `endedAt`(진행 중이거나 종료 보고를 못 받았으면 null), `breakSeconds`}], `page`, `size`, `hasNext`. 최신 시작순. 꺼진 구역도 이름이 보인다(7단계) |
| `GET /api/manager/dashboard` | MANAGER | `zoneId`(생략 가능) | `serverTime`, `totalWorkers`, `phaseCounts`(근무 단계별 인원), `onDuty`(근무 중·휴게 인원), `normal`, `warning`, `deviceIssue`(연결 끊김·미착용·배터리 부족 중 하나라도 열린 인원), `watchDisconnected`, `offWrist`, `lowBattery`, `openAlerts`(확인 필요), `acknowledgedAlerts`(대응 중), `reviewNeededWorkers`(지금 보는 구역의 작업자 중 확인 전 알림이 있는 사람 수, 중복 제외. 관리자 화면의 '확인 필요', 2026-11-11 시안 v6). 정상·경고·기기 사유 수는 근무 중(휴게 포함)인 작업자만 센다(근무 밖에서는 사유를 열지 않음). 알림 수는 구역과 상관없이 센다(7단계) |
| `GET /api/manager/workers`, `GET /api/manager/workers/{userId}` | MANAGER | `zoneId`(목록만, 생략 가능) | 작업자마다 `userId`, `name`, `employeeNo`, `birthYear`(관리자 화면 나이 표시용, 없으면 null, 2026-11-11), `status`, `reasons`, `statusChangedAt`, `phase`, `phaseChangedAt`, `lastHeartbeatAt`(서버 시각), `watchConnected`, `watchBattery`, `watchCharging`, `watchBatteryAt`, `watchLastReceivedAt`(폰 시각), `zoneId`·`zoneName`·`shiftStartedAt`(진행 중인 근무, 없으면 null). 상태 행이 없는 작업자는 근무 전·정상. 목록은 경고가 먼저, 나머지는 사번순. 상세는 작업자가 아니면 404(7단계) |
| `GET /api/manager/alerts` | MANAGER | `cursor`(앞 쪽의 `nextCursor`), `size`(기본 30, 최대 200), `userId`, `status`(OPEN/ACKNOWLEDGED/RESOLVED/AUTO_CLEARED), `from`, `to`(서버 수신 시각 기준), 모두 생략 가능 | `items`[{`alertId`, `userId`, `workerName`, `reasonCode`, `message`, `urgent`(SOS), `occurredAt`, `receivedAt`, `alertStatus`, `acknowledgedAt`, `acknowledgedByName`, `resolvedAt`, `resolvedByName`, `resolutionResult`, `resolutionNote`, `latitude`, `longitude`, `cancelledAt`}], `nextCursor`(마지막 쪽이면 null). 최신순(알림 번호 내림차순). 알림은 구역으로 거르지 않는다(7단계). 위치·취소 시각은 9단계(SOS가 아니거나 아직 없으면 null), `status`에 CANCELLED도 쓸 수 있다 |
| `GET /api/manager/alerts/{alertId}` | MANAGER | 없음 | 알림 한 건(목록 항목과 같은 형식). 관리자가 푸시 알림을 눌러 앱을 열면 그 알림 상세를 띄울 때 쓴다. 없으면 404(8단계) |
| `POST /api/manager/alerts/{alertId}/delivered` | MANAGER | `receivedAt`(관리자 폰이 푸시를 받은 폰 시각, 필수), `sentAt`(이 보고를 보낸 폰 시각) | `alertId`, `first`(이 보고가 처음이라 남았는지), `deliveredAt`(저장된 값, 서버 시계), `receivedAt`, `sentAt`(서버 수신·발송 시각). 서버가 `receivedAt + (받은 시각 − sentAt)`로 서버 시계로 고쳐 처음 보고만 `delivered_at`에 남긴다(하트비트와 같은 방식, 보고 전송 시간만큼 크게 잡힘). 알림 행을 잠가 두 관리자의 동시 보고 중 하나만 남는다. 없으면 404(8단계) |
| `PATCH /api/manager/alerts/{alertId}` | MANAGER | `alertStatus`(ACKNOWLEDGED 또는 RESOLVED), `resolutionResult`(REST_CHECKED/HANDED_OVER/FALSE_ALARM, RESOLVED면 필수), `resolutionNote`(255자까지. 확인 때는 생략하면 앞 메모 유지, 대응 완료 때는 필수, 2026-11-11 시안 v6) | 처리한 알림(목록 항목과 같은 형식). 처리자는 토큰의 관리자다. 확인에 `resolutionResult`를 보내면 400이다. 이미 확인한 알림을 다시 확인하면 메모까지 아무것도 바꾸지 않고 지금 상태를 돌려준다(먼저 확인한 사람이 남음, 메모 작성자가 확인자와 어긋나지 않게, PR #46 리뷰). 확인을 건너뛰고 대응 완료하면 확인도 같은 사람·시각으로 채운다. 대응을 마친 알림과 작업자가 취소한 SOS는 409, 처리 결과나 메모(빈칸뿐인 것 포함) 없는 대응 완료는 400. 알림 행을 잠가 두 관리자의 동시 처리는 한 번씩만 반영된다(7단계). SOS를 처음 확인하면 그 작업자 폰에 `SOS_ACKNOWLEDGED`, 대응 완료하면 `SOS_RESOLVED` 푸시를 보낸다(9단계) |
| CSV 저장(관리자) | MANAGER | 기간 | 서버 API를 따로 두지 않는다. 관리자 폰이 `GET /api/manager/shifts`와 알림 목록을 기간으로 받아 근무 기록·알림 처리 기록 CSV를 만들어 `Download/`에 저장한다(2026-11-10, 7단계). 생체 수치는 서버에 없으므로 들어가지 않는다. 저장한 사본은 앱 밖 파일이라 서버 삭제로 지워지지 않으므로, 과제가 끝나면 관리자가 지운다(운영 규칙, PR #41 리뷰) |
| 관리자 담당 구역 필터 | MANAGER | `zoneId`(생략하면 전체) | 작업자 목록·현황·근무 기록 API에 `zoneId` 필터를 둔다. 관리자 화면은 처음에 `managedZoneId`로 거르고, 지금 보고 있는 구역을 화면에 표시한다. 담당 구역은 관리자가 설정 화면에서 고른다(`PATCH /api/manager/me/zone` {`zoneId`, null이면 담당 구역 없음 = 처음부터 전체}, 2026-11-10). 사용 중(`active`)인 구역만 고를 수 있고, 고른 구역이 나중에 꺼지면 값은 그대로 두고 화면에 '사용 안 함'으로 보인다. 작업자의 구역은 진행 중인 근무(`worker_status.shift_id` → `work_shifts.zone_id`)로 정하므로 근무 중이 아닌 작업자는 '전체'에서만 보인다. 알림과 FCM은 구역과 상관없이 모든 관리자에게 간다(2026-11-10, 7단계) |
| `POST /api/worker/heartbeat` | WORKER | `watchConnected`(생략 가능). 7단계부터 `watchBattery`(0~100), `watchCharging`, `watchBatteryAt`(폰이 워치 값을 받은 시각), `watchLastReceivedAt`(폰이 워치 데이터를 마지막으로 받은 시각)과 `sentAt`(폰이 이 하트비트를 보낸 폰 시각)을 더한다(모두 생략 가능, V6) | 없음(6단계). 7단계부터 응답에 그 계정의 `consentAgreed`를 넣는다(아래 "다시 동의 전의 틈"). 9단계부터 `sos`(그 작업자의 마지막 SOS 알림 {`alertId`, `clientEventId`, `alertStatus`, `acknowledgedAt`}, 보낸 적이 없으면 null)를 넣는다. 폰은 자기가 연 SOS(`clientEventId`)가 RESOLVED면 SOS 사유를 닫고 ACKNOWLEDGED면 '관리자 확인'을 보인다. FCM으로 받는 확인·해제를 놓쳐도 1분 안에 따라잡게 하려는 것이다. 11단계부터 `vital`(그 작업자의 마지막 생체 이상 알림 {`alertId`, `clientEventId`, `alertStatus`}, 없으면 null)을 넣는다. 폰은 자기가 마지막으로 보낸 생체 이상(`clientEventId` = `local_alerts.alert_key`)이 RESOLVED면 `VITAL_ANOMALY` 사유를 닫는다(`VITAL_RESOLVED` 푸시를 놓친 경우). 서버 시각으로 마지막 하트비트만 남긴다. 끊김 판정은 14단계(6단계). 배터리 값과 마지막 워치 수신 시각이 없으면 앞 값을 그대로 둔다. 마지막 워치 수신 시각은 하트비트 주기(1분)만큼 늦는다. `sentAt`이 있으면 서버는 `watchBatteryAt`·`watchLastReceivedAt`에 (서버가 받은 시각 − `sentAt`)을 더해 **서버 시계로 고쳐 저장한다**(PR #51 리뷰: 관리자 화면의 "N시 N분부터 수신 없음"이 서버 시계인 `last_heartbeat_at`과 비교하므로, 폰 시계가 느리면 늘 수신 없음으로, 빠르면 끊김을 놓쳤다). 고친 값은 받은 시각을 넘지 않는다. `sentAt`이 없는 앱의 값은 그대로 둔다. `watchBattery`가 0~100을 벗어나면 그 값만 없는 것으로 보고 하트비트는 받는다(400으로 거절하면 하트비트 시각과 `consentAgreed` 응답까지 잃음, PR #46 리뷰). `watchBatteryAt`이 없으면 서버 시각으로 채운다 |
| `GET /api/health` | 없음 | 없음 | `db`. DB가 끊기면 503 |
| `/api/worker/**` | WORKER | | 3단계부터 추가 |
| `/api/manager/**` | MANAGER | | 7단계부터 추가 |

서버가 보내는 FCM 데이터 메시지(고우선, 값은 모두 문자열). 폰 `SafeShiftMessagingService`가 `type`으로 나눠 처리한다.

| `type` | 받는 폰 | 키 | 폰이 하는 일 |
| --- | --- | --- | --- |
| `ALERT` | 모든 관리자(8단계) | `alertId`, `userId`, `workerName`, `reasonCode`, `message`, `urgent`, `receivedAt`, `sentAt`, 14단계 재알림이면 `repeat`(회차 "1"~"3", 첫 알림에는 없음). 재알림은 같은 알림 번호라도 회차마다 한 번씩 다시 울리고 관리자 워치에도 다시 보내며, 받은 시각 보고는 첫 알림만 한다 | 알림을 띄우고(SOS는 긴급 채널) 받은 시각을 `.../delivered`로 보고한다. 같은 알림 번호는 한 번만 울린다 |
| `SOS_ACKNOWLEDGED` | 그 작업자(9단계) | `alertId`, `clientEventId`, `sentAt` | `clientEventId`가 폰의 마지막 SOS와 같으면 '관리자 확인'으로 바꾸고 알린다 |
| `SOS_RESOLVED` | 그 작업자(9단계) | `alertId`, `clientEventId`, `sentAt` | 같으면 SOS 사유를 닫아 보고하고 'SOS가 해제되었습니다'를 알린다 |
| `VITAL_RESOLVED` | 그 작업자(11단계, PR #83 리뷰) | `alertId`, `clientEventId`, `sentAt` | 관리자가 생체 이상을 대응 완료하면 보낸다. `clientEventId`가 폰이 마지막으로 보낸 생체 이상이고 사유가 열려 있으면 `VITAL_ANOMALY`를 닫아 보고한다. '확인'만으로는 보내지 않는다 |
| `SOS_CANCELLED` | 모든 관리자(9단계) | `ALERT`와 같은 키(`urgent`는 거짓) + `cancelledAt` | 같은 알림 줄을 '작업자가 SOS를 취소함'으로 바꿔 일반 채널로 띄우고, 그 알림 번호의 `ALERT`가 늦게 와도 울리지 않는다 |
| `SOS_HANDLED` | 모든 관리자(SOS 2차, 2026-11-23 PR #139 리뷰) | `alertId`, `alertStatus`(`ACKNOWLEDGED`·`RESOLVED`), `sentAt` | 관리자가 SOS를 확인·대응 완료하면 작업자 푸시와 함께 보낸다. 화면에 띄우지 않고, 그 알림 번호의 SOS 알람을 멈추고 관리자 워치를 닫는다(다른 관리자가 처리했는데 이 관리자가 앱을 열지 않아도). 처리한 관리자 폰은 이미 멈춘 뒤라 아무 일도 없다. 푸시를 놓쳐도 관리자 화면이 알림을 새로 읽을 때 울린 SOS를 서버에 다시 물어 정리한다 |

access 토큰은 30분(`JWT_ACCESS_TTL`), refresh 토큰은 14일(`JWT_REFRESH_TTL`) 유효하다. 갱신 응답이 폰에 도착하지 못해도 폰에 남은 옛 토큰을 유예 시간(30분) 안에 다시 쓰면 갱신된다(2026-11-09). 그 전에는 옛 토큰이 바로 무효라 다시 로그인해야 했고, 6단계부터는 그 작업자 상태가 서버에 올라오지 않게 된다. 폰은 실패한 갱신을 바로 다시 보내지 않고 다음 API 호출 때 보내므로, 통신이 끊긴 시간을 덮도록 access 토큰 수명과 같은 30분으로 두었다. 옛 토큰이 살아 있는 시간은 access 토큰 수명을 넘지 않는다. 같은 토큰을 여러 번 써도 유예는 처음 쓴 때 기준이라 늘어나지 않는다.

폰에서 토큰을 저장하고 이 세 API를 부르는 곳은 네이티브 `AuthCore`(`phone/android/.../AuthCore.kt`) 하나다(2026-11-09). refresh 토큰은 갱신에 쓰면 유예 시간 뒤 무효가 되므로, 화면 없이 도는 네이티브 서비스(6단계)와 Flutter 화면이 토큰을 각자 들고 갱신하면 한쪽이 옛 토큰을 들고 있다가 거절되어 로그아웃된다. 서버 API를 부르는 네이티브 코드는 `AuthSession.get(context)`에서 access 토큰을 읽고, 401을 받으면 `refresh(받은 토큰)`을 부른 뒤 다시 읽는다. 자세한 규칙은 [phone/README.md](../phone/README.md) "로그인".

### 상태 사유

| 사유 코드 | 발생 조건 | 알림 구분 | 취소 단계 |
| --- | --- | --- | --- |
| `SOS` | 작업자가 폰에서 요청 | 긴급 | 없음(즉시 통보) |
| `VITAL_ANOMALY` | 폰 분석기 판정. 학습 전에는 회복 지연·작업 중 예외 규칙, 학습 후에는 개인 기준선과의 편차 | 일반 | 워치에서 10초 |
| `LOW_BATTERY` | 워치 배터리 10% 이하, 충전 중 아님. 점심에는 열지 않는다(점심 충전 허용, 2026-11-13) | 일반 | 없음 |
| `OFF_WRIST` | 근무 중(휴식 포함) 벗음이 확정됨. 점심에는 열지 않고, 점심이 끝나고 5분이 지나도 벗고 있으면 연다(2026-11-13) | 일반 | 없음 |
| `WATCH_DISCONNECTED` | 워치-폰 연결이 60초 이상 끊김. 점심에는 열지 않고 점심 끝 5분 뒤에도 끊겨 있으면 연다(2026-11-13) | 일반 | 없음 |
| `MEASUREMENT_POOR` | 폰 분석기: 판정 휴식이 3번 연속 품질 보류(2번째 보류 뒤 작업자에게 착용 안내). 2026-11-13 추가. 품질 보류만 세고 다음 판정 휴식이 품질을 통과하거나 다시 차고 1분 동안 유효 IBI 70%를 넘으면 닫는다. 판정은 Python `Analysis/anomaly/measurement_poor.py`(PR #117)와 폰 `analysis/MeasurementPoor.kt`(PR #126)에 있다. 2026-11-20 앱에 붙였다(13단계 연결 6단계): 폰 분석기가 휴식 뒤 다시 분석한 결과의 착용 안내(2번째 보류 → 폰 알림 "워치를 다시 착용해 주세요")·열림·닫힘(판정 휴식 품질 통과)으로 사유를 열고 닫고, 열려 있는 동안 1분마다 '다시 착용 1분'을 보며, 근무 종료로도 닫는다(`Reasons.CLOSED_AT_WORK_END`). 서버 `ReasonCode.MEASUREMENT_POOR`("측정 불량", 일반 사유라 5분 재알림 억제), 관리자 화면 문구·아이콘, 관리자 워치 문구(이미 있었음)에 넣었다. 대시보드 '기기 확인 필요' 집계에는 넣지 않았다. 워치 화면 안내('맥박 신호 약함')는 새 워치↔폰 경로가 필요해 팀 공지 뒤 붙인다. 근무일마다 새로 셀지와 '다시 착용 1분'(작업 중에는 유효 IBI가 5~20%라 거의 채워지지 않음)의 뜻은 팀 결정 대기 | 일반 | 없음 |
| `PHONE_OFFLINE` | 서버가 폰 하트비트를 못 받음. 유일하게 서버가 만드는 사유 | 일반 | 없음 |

### 상태를 정하는 규칙

- 상태는 정상(NORMAL)과 경고(WARNING) 2단계다(2026-11-06). 폰이 현재 풀리지 않은 사유 목록을 들고 있고, 사유가 하나라도 있으면 경고, 없으면 정상이다. 배터리 사유가 풀려도 SOS가 남아 있으면 경고를 유지한다.
- 사유가 열리거나 닫힐 때마다 서버에 보낸다(status, 사유 목록, 변경 시각). 상태가 이미 경고여도 보낸다. 서버는 저장된 목록에 없던 사유가 들어오면 그 사유로 알림 기록을 만들고 FCM으로 관리자에게 보낸다. 상태 변화만 보면 배터리 경고 중에 생긴 SOS를 놓치기 때문이다. 사유가 닫히거나 정상으로 돌아갈 때는 알림을 보내지 않는다.
- **같은 사유 재알림 억제(2026-11-06):** 같은 작업자에게 같은 사유 코드의 알림이 서버 수신 시각(`received_at`) 기준 5분 안에 이미 있으면, 그 사유가 다시 열려도 알림 기록을 만들지 않고 FCM도 보내지 않는다. 미착용·연결 끊김처럼 짧게 열렸다 닫히기를 반복하는 사유로 관리자 폰이 계속 울리는 것을 막기 위해서다. `worker_status`의 상태와 사유 목록은 그대로 갱신하므로 관리자 화면에는 경고가 보인다. SOS는 억제하지 않는다. 생체 이상(`VITAL_ANOMALY`)도 2026-11-17부터 억제하지 않는다(PR #83 리뷰): 관리자가 대응 완료해 닫힌 뒤 5분 안에 다시 생긴 이상도 관리자에게 가야 하고, 폰이 이미 중복을 막는다(한 번에 하나만 대기, 열려 있으면 다시 보내지 않음, 취소 뒤 3분 쿨다운). 5분은 6단계 시험 뒤 조정할 수 있다. 서버가 만드는 `PHONE_OFFLINE`에도 같은 규칙을 적용한다.
- 알림은 모두 경고다. 긴급도는 위 표의 알림 구분(사유 코드로 정해짐)으로 나누고, 긴급(SOS)은 관리자 폰에서 다른 채널·진동으로 울린다. 사유 코드로 정해지므로 DB에 위험 수준을 저장하지 않는다.
- 서버는 이미 저장된 것보다 변경 시각이 오래된 보고를 버린다. 오프라인 대기열에서 늦게 도착한 보고가 최신 상태를 덮어쓰지 않게 하기 위해서다.
- 관리자의 확인·대응 완료는 서버의 알림 기록만 닫는다. 배터리·착용·연결 사유는 폰이 원인이 풀렸는지 보고 닫는다. 예외: SOS(9단계)와 생체 이상(11단계, 2026-11-17 PR #83 리뷰)은 관리자가 **대응 완료**하면 작업자 폰에 푸시(`SOS_RESOLVED`·`VITAL_RESOLVED`)와 하트비트 응답으로 알려 폰이 사유를 닫는다. 생체 이상은 근무 종료 때도 닫는다. 근무 중 자동 정상 복귀는 두지 않는다(2026-11-19 팀 결정): 생체 이상은 관리자 대응 완료 또는 근무 종료로만 닫는다.
- SOS는 신호로 풀릴 수 없다. 관리자가 대응을 완료하면 서버가 FCM으로 작업자 폰에 알려 SOS 사유를 닫는다. 따라서 작업자 폰에도 FCM 수신이 필요하다. 작업자가 잘못 눌렀으면 직접 취소할 수 있고, 그러면 SOS 사유가 바로 닫히며 관리자에게 '작업자가 취소함'을 알린다(2026-11-12 결정, 알림 기록은 `CANCELLED`).
- `PHONE_OFFLINE`은 폰이 보낼 수 없는 유일한 경우라 서버가 직접 경고로 바꾼다. 폰이 다시 연결되면 폰이 보낸 상태로 덮어쓴다. 14단계(2026-11-17 결정): 서버 스케줄러가 30초마다, 근무 중(근무·휴게)인데 마지막 하트비트가 3분~12시간 전인 작업자에게 연다(12시간 넘게 없으면 근무 종료를 잊은 행으로 보고 알리지 않음). 서버가 켜진 뒤 3분 동안은 판정하지 않는다(서버가 꺼져 있던 시간을 폰이 끊긴 시간으로 세면 배포 때마다 오알림이 남, PR #84 리뷰). 폰 보고의 순서 판정 값(`status_changed_at`·`status_event_id`)은 바꾸지 않아, 끊긴 동안 폰에 쌓인 보고가 다시 연결된 뒤 버려지지 않는다. 하트비트가 오면 서버가 닫고, 상태 보고가 오면 폰 사유 목록으로 덮어써 닫힌다. 같은 사유 5분 재알림 억제를 그대로 적용한다. 서버가 여러 대여도 행 잠금 뒤 다시 확인해 한 번만 연다.

### 근무 이력 규칙

2026-11-10 결정(V5). 서버 코드는 7단계에 만든다. `PUT /api/worker/phase`를 처리할 때 이미 잡고 있는 `worker_status` 행 잠금 안에서, 기존 버리는 규칙(`acceptsPhase`)을 통과한 보고만 아래처럼 반영한다.

근무 단계 값만으로는 근무 시작과 휴게 끝(둘 다 `WORKING`)을 가릴 수 없고, 근무 종료 보고를 잃으면(outbox가 400·403 보고를 버림) 서버의 이전 단계가 `WORKING`에 머물러 다음 근무 시작을 휴게 끝과 구별하지 못한다(PR #39 리뷰). 그래서 7단계부터 폰은 보고에 누른 버튼 `workEvent`(`WORK_START`/`BREAK_START`/`BREAK_END`/`WORK_END`, `work_events.type`과 같은 값)를 함께 보내고, 서버는 이 값으로 처리한다. 휴게 중 근무를 끝내면 `WORK_END` 하나만 보낸다.

| 보고의 `workEvent` | 처리 |
| --- | --- |
| `WORK_START` | ① 같은 `start_event_id`가 이미 있으면 넘어간다(먼저 조회한다. UNIQUE 위반 예외에 기대면 보고 트랜잭션 전체가 롤백되고 폰이 계속 다시 보낸다) ② `worker_status.shift_id`가 남아 있으면 앞 근무의 종료 보고를 잃은 것으로 보고 이번 시각으로 닫는다(이전 단계가 `BREAK`면 휴게 길이도 더한다) ③ 새 `work_shifts` 행을 만들고 `shift_id`에 잇는다 |
| `BREAK_START` | 이력은 바꾸지 않는다(휴게 시작 시각은 `phase_changed_at`에 남는다) |
| `BREAK_END` | 이전 단계가 `BREAK`면 `break_seconds`에 (이번 시각 − `phase_changed_at`)을 더한다. 아니면(휴게 시작 보고를 잃음) 더하지 않는다 |
| `WORK_END` | 이전 단계가 `BREAK`면 휴게 길이를 더한다. `ended_at`을 남기고 `shift_id`를 NULL로 비운다 |
| 없음(7단계 이전 앱) | 단계 전환으로 짐작한다: `BEFORE_WORK`·`OFF_WORK` → `WORKING`은 `WORK_START`, `BREAK` → `WORKING`은 `BREAK_END`, `WORKING` → `BREAK`는 `BREAK_START`, → `OFF_WORK`는 `WORK_END`. 근무 종료 보고를 잃으면 다음 근무가 앞 근무에 합쳐지는 한계가 남는다 |

- `workEvent`와 `phase`가 맞지 않으면(예: `WORK_START`인데 `BREAK`) 폰 버그이므로 400이다.
- 서버의 이전 단계가 근무 밖(`BEFORE_WORK`·`OFF_WORK`)인데 `WORKING`·`BREAK`로 가는 보고는 `workEvent`와 상관없이 `WORK_START`로 다룬다(PR #46 리뷰). 근무 시작 보고를 잃은 뒤(403으로 버림 등) 휴게 보고가 와도 근무 기록과 구역 없이 근무 중이 되지 않게 새 근무를 연다. 근무를 여는 보고라 수집 동의도 검사한다.
- **끝나지 않은 근무는 한 사람에 하나**다. MySQL UNIQUE로 나타낼 수 없어 `worker_status.shift_id`와 행 잠금으로 지킨다.
- **같은 근무가 두 번 생기지 않는다.** outbox는 보고 본문(`changedAt`, `clientEventId`)을 넣을 때 한 번 정하고 다시 보낼 때도 그대로 보낸다. 버리는 규칙이 대부분 막고, 폰 시계가 뒤로 가는 경우처럼 빠져나온 재전송은 `start_event_id` 고유키가 막는다.
- `shift_id`가 비어 있는데 휴게·종료 보고가 오면 이력만 건너뛴다(V5 배포 때 이미 근무 중이던 작업자).
- `zoneId`가 없거나 모르는 번호면 `zone_id`를 NULL로 둔다. 꺼진 구역이라도 있는 번호면 받는다(폰 캐시가 늦을 수 있다).

### 작업자 폰 내부 DB (SQLite)

| 테이블 | 내용 | 보관 기간 |
| --- | --- | --- |
| `raw_samples` | PPG·가속도(25Hz), HR·IBI, 피부 온도, SpO2, 배터리(EDA는 2026-11-09 제외). 수신 시각이 아니라 측정 시각 기준. 생체 신호·가속도는 측정 시각이 근무 종료 뒤(`work_events`의 WORK_END부터 다음 근무 기록까지, 앞뒤 1분 여유)면 저장하지 않고 ACK만 한다(2026-11-18, `DutyWindows`). 근무 전(BEFORE_WORK) 수집과 배터리·착용은 저장 | 측정 시각부터 3일 뒤 삭제(2026-11-13 팀 결정으로 7일에서 줄임, [분석설계_결정사항](분석관련문서/분석설계_결정사항.md) 8-3). 2026-11-16 폰 코드·동의서에 반영하고 V10으로 작업자 재동의를 받는다. 기간을 바꾸면 동의서도 고친다 |
| `meta_log` | 워치 이름·노드 id, 폰·워치 앱 버전, 측정 일정. CSV 첫 줄에 넣는다. 값이 바뀔 때만 한 줄 | 계속. 동의 철회 때 삭제 |
| `received_chunks` | 저장한 워치 청크 번호(`<epoch>:<id>`). 측정값과 같은 트랜잭션으로 써서 재전송을 두 번 저장하지 않는다. 저장에 성공한 청크만 ACK한다(2026-11-09) | 2일(워치는 ACK받지 못한 청크를 최대 12시간 들고 있음) |
| `analysis_workdays` | 근무 1회 = 1행(13단계, `analysis.db`, 2026-11-20). 근무 시작·종료 시각, 근무 날짜, 시간표 n·m, 근무일 정보(근무 시작 기준선 HR·RMSSD, 점심 시각, 휴식 수, 판정별 휴식 수 JSON `counts`, 휴식에 적지 못한 IF 주의), 그날 쓴 대체 기준선, 상시 감시 알림이 난 날(`alert_day`, SOS 등 분석기 밖 알림은 `extra_alert_day`), 그날 앞뒤 학습 기간 셈(`learned_before`·`learned_after`), 판정에 쓴 기준선 버전, `state`(근무 중 `OPEN` 미리보기 → 근무 종료 뒤 `COMMITTED` 확정) | 동의 철회·앱 삭제·과제 종료 때 삭제 |
| `recovery_events` | 휴식 1회 = 1행(13단계, `analysis.db`). 열 이름은 Python `anomaly/recovery.py` `COLUMNS`(회복 시작 시각, 출발 심박, 회복 지표, 품질·보류 이유, 판정 `verdict`, 알림 여부 `alerted` 등)에 `date`·`mahal_d2`·`triggers`·`if_caution`과 `alert_key`(`local_alerts.alert_key`)·`alert_result`(알림 처리 결과)를 더한 것. 키는 (계정, 근무 시작, 휴식 번호)이고, 하루를 다시 분석해도 폰이 후보를 알린 결과(`alerted`·`alert_key`·`alert_result`)는 남긴다 | 동의 철회·앱 삭제·과제 종료 때 삭제 |
| `window_features` | 1분 = 1행(13단계, `analysis.db`). 열 이름은 Python `anomaly/features.py` `COLUMNS`(HR·HRV·피부 온도 요약, 모드·시간대 칸, 활동 강도, %HRR, 신호 품질, 분석 제외 사유)에 IF 학습용 `date`·`day_baseline_hr`·`day_baseline_fallback`·`test_set_minute`을 더한 것. 2026-11-10 계획의 IF 점수 열과 기종별 JSON 열은 두지 않았다(분석기가 쓰지 않음). 근무 종료 뒤 확정할 때 쓴다 | 개인 기준선 학습 창(최근 20근무일 + 첫 28일) 밖의 근무일은 지운다. 마지막 학습이 실패해 앞 기준선을 계속 쓰면 그 기준선을 학습한 날의 학습 창도 남긴다(`WorkerAnalyzer.minuteDatesToKeep`). 나머지는 동의 철회·앱 삭제·과제 종료 때 삭제 |
| `monitor_events` | 상시 감시(최소 안전선·맥박 신호 소실) 후보 1건 = 1행(13단계, `analysis.db`). Python `anomaly/monitor.py` `COLUMNS`(`end`만 SQL 예약어라 `end_at`)와 `alert_key`·`alert_result`. 키 (계정, 종류, 시작 시각)로 한 번만 알린다 | 동의 철회·앱 삭제·과제 종료 때 삭제 |
| `poor_events` | 측정 불량 사건 1건 = 1행(13단계, `analysis.db`, 2026-11-20). Python `anomaly/measurement_poor.py` `COLUMNS`(`at`, `action` GUIDE·OPEN·CLOSE, `rest_no`, `streak`, `why`)와 `source`(preview·commit·live). 키 (계정, 근무 시작, 시각, 동작)로 한 번만 남기고 새로 남긴 것만 처리한다(착용 안내 알림, `MEASUREMENT_POOR` 열기·닫기). 근무 중 다시 분석한 결과의 '근무 종료' 닫힘은 남기지 않는다 | 동의 철회·앱 삭제·과제 종료 때 삭제 |
| `baselines` | 개인 기준선 학습 1회 = 1행(13단계, `analysis.db`). 학습한 근무(`shift_start`), 버전(`학습 날짜/n휴식 수`), 학습 휴식 수, 요약 JSON(평소 값·δ·β·Σ·문턱값·IF 학습 분 수·뺀 이유). IF 트리는 저장하지 않는다: 학습이 같은 입력이면 같은 결과(시드 고정)라 앱이 다시 뜨면 저장한 휴식 요약·1분 요약으로 다시 학습해 되살린다(JVM 테스트 `AnalyzerRestoreTest`로 트리까지 같음을 확인) | 동의 철회·앱 삭제·과제 종료 때 삭제(2026-11-10) |
| `local_alerts` | 생체 이상 후보 1건 = 1행(11단계, `status.db`). 대기 중에 근무를 끝내면 바로 보내고(SENT), 로그아웃하거나 앱이 다시 떴을 때 다른 계정·근무 밖이면 `EXPIRED`로 끝낸다(PR #83 리뷰). `alert_key`(워치 알림 번호이자 보낸 상태 보고의 `clientEventId`), `reason`, `source`(디버그는 DEBUG, 13단계 분석기는 RECOVERY·MIN_SAFETY·PULSE_LOSS), `evidence`(판정 근거 JSON)·`baseline_version`(13단계 분석기가 채움), `created_at`·`deadline_at`(+10초), `watch_sent`·`watch_ack_at`·`phone_prompt_at`(워치 전달과 폰 화면), `state`(`PENDING` → `CANCELLED_BY_WORKER` 또는 `SENT`)·`resolved_at`·`cancel_source`(WATCH·PHONE·DEBUG)·`late_cancel_at`(마감 뒤 온 취소). 취소 뒤 같은 사유는 3분 동안 다시 알리지 않는다 | 오알림 분석용으로 보관. 동의 철회·앱 삭제·과제 종료 때 삭제(2026-11-10) |
| `sos_state` | 계정마다 마지막 SOS 하나(9단계, `status.db`). `client_event_id`(SOS를 연 상태 보고 번호, 서버 `alerts.client_event_id`와 같음), `opened_at`, `stage`(SENDING → RECEIVED → ACKNOWLEDGED → RESOLVED 또는 CANCELLED), `location`(LOCATING·QUEUED·UNAVAILABLE, 위치를 어디까지 보냈는지), `changed_at`. 앱이 다시 켜져도 작업자 화면의 SOS 단계를 이어 보이고, 서버 푸시·하트비트 응답의 `sos`를 보고 번호로 맞춰 본다. 위도·경도 값은 두지 않는다(서버 알림에만) | 계정마다 한 행(새 SOS가 덮어씀, 지난 SOS는 서버 알림에 남음). 동의 철회 때 남긴다(생체값이 아니고 SOS가 열려 있으면 철회를 막음, 14단계) |
| `active_reasons` | 현재 풀리지 않은 상태 사유와 발생 시각, 디버그로 강제로 열었는지(`forced`). `status.db`(6단계) | 사유가 풀리면 삭제 |
| `work_events` | 근무·휴게 시작과 종료(ms로 저장, 분석기는 초 단위로 씀). 2026-11-06에는 분석기의 회복 측정 시작점(t=0)이었으나, 2026-11-13부터 분석기는 근무 시작 시각으로 시간표를 만들고 회복 시작은 가속도로 찾는다(휴게 버튼은 없애고, 폰이 시간표대로 휴식·점심의 `BREAK_START`·`BREAK_END`를 자동으로 남긴다). 7단계부터 서버가 근무 시작을 동의 없음으로 거절하면 `WORK_START_REJECTED`를 남기며, 분석기는 바로 앞 `WORK_START`부터 그 시각까지를 근무로 보지 않는다. `status.db`(6단계) | 동의 철회·앱 삭제·과제 종료 때 삭제(2026-11-10) |
| `outbox` | 서버로 아직 보내지 못한 상태 변경·근무 단계·SOS. 계정별로 넣은 순서대로 보내고, 실패하면 5초에서 최대 5분까지 늘려 다시 보내며 통신이 돌아오면 바로 보낸다. `status.db`(6단계) | 전송 성공 시 삭제. 400·403·404처럼 다시 보내도 받지 않을 요청은 버림 |
| `daily_surveys` | 근무 시작 설문 응답 1건 = 근무 시작 1건(2026-11-10). `user_id`, `work_event_id`(`work_events`의 `WORK_START` 행, 고유), `answered_at`, 고른 구역(`zone_id`, 그때 이름 `zone_name`), `sleep_minutes`, `fatigue_level`, `stress_level`, `symptoms`(증상 코드 JSON 배열, 없으면 `[]`), `symptom_note`(기타 내용). `status.db`(7단계) | 동의 철회·앱 삭제·과제 종료 때 삭제 |
| `pvt_results` | 반응 검사(PVT-B) 1회 결과(2026-11-10). `user_id`, `taken_at`, 회차별 반응 시간(JSON), 평균(ms), `work_event_id`(근무 시작과 이었으면, NULL 허용). 서버로 보내지 않고 판정·분석에 쓰지 않는다. `status.db`(7단계) | 동의 철회·앱 삭제·과제 종료 때 삭제 |

상태 엔진 테이블 3개(`active_reasons`, `work_events`, `outbox`)와 설문 `daily_surveys`, 반응 검사 `pvt_results`는 측정값과 따로 `status.db` 파일에 둔다(6단계, `StatusStore.kt`). 행마다 계정 번호(`user_id`)를 두어, 한 폰을 다른 계정으로 다시 로그인해도 앞 계정의 근무 단계를 이어 쓰거나 앞 계정의 보고를 새 계정 토큰으로 보내지 않는다. 앞 계정의 보내지 못한 보고는 그 계정이 다시 로그인하면 이어서 보낸다(PR #37 리뷰).

분석기 테이블 6개(`analysis_workdays`, `recovery_events`, `window_features`, `monitor_events`, `poor_events`, `baselines`)는 `analysis.db` 파일에 둔다(13단계, 2026-11-20, `AnalysisStore.kt`). 원시값(`vitals.db`, 3일 보관)·상태 엔진(`status.db`)과 나눠 동의 철회 때 파일 하나로 지울 수 있게 했다. 행마다 `user_id`를 둔다. 근무 중에는 휴식 창이 끝날 때마다 그날을 처음부터 다시 분석해 `OPEN`으로 덮어쓰고(분석기 상태는 그대로), 근무 종료 뒤 한 번 `COMMITTED`로 확정하면서 학습 기간 셈과 개인 기준선 학습에 넣는다. 하루를 여러 번 분석해도 이력이 한 번만 쌓이게 하려는 것이다. 근무 종료를 놓쳐 `OPEN`으로 남은 근무는 앱이 다시 뜰 때 원시값으로 확정한다. `analysis.db`의 시각(`shift_start`, `rest_time`, `minute` 등)은 분석기 시각이다: 폰 epoch ms에 폰 시간대 오프셋을 더한 값(현지 벽시계를 UTC로 본 ms, `WallClock.fromEpoch`)으로, Python 분석이 CSV 시각 글자를 읽은 값과 같다. `status.db`·`vitals.db`의 epoch ms와 섞어 쓰지 않는다.

분석기 입력은 `raw_samples`를 CSV 내보내기와 같은 규칙으로 바로 읽어 만든다(`VitalsStore.analysisRows`, `RawRowBuilder`): 같은 측정 시각의 행을 한 줄로, IBI는 `;`로 잇고, 값은 CSV 글자로 썼다 읽은 값과 같게 맞춘다. 같은 행을 CSV로 내보내 읽은 값과 같은지 JVM 테스트(`RawRowBuilderTest`)로 본다. 최소 안전선(180 − 나이)에 쓰는 출생연도는 작업자 화면이 뜰 때 `GET /api/me`로 받아 네이티브 `WorkerSession`에 계정 번호와 함께 둔다(13단계, 로그아웃 때 지움).

**동의 철회(14단계, 2026-11-24):** 작업자가 '내 정보 → 수집 동의 관리 → 동의 철회'를 누르면 네이티브 `StatusEngine.withdrawConsent`가 아래 순서로 한다. 근무 중이거나 SOS가 열려 있으면 하지 않는다.

1. 미뤄 둔 보고(근무 종료 등)를 먼저 보낸다. 보고가 남아 있으면 서버가 아직 근무 중으로 알 수 있어 그만둔다. 보낼 것이 없으면 요청 표시(`REQUESTED`, `consent_withdraw` SharedPreferences)를 남긴다.
2. 서버 `POST /api/worker/consent/withdraw`. 분명히 거절하면(근무 중 409 등) 표시를 지우고, 응답을 받지 못하면 표시를 남긴 채 폰 데이터는 그대로 두고 그만둔다. 받으면 `SERVER_DONE`과 철회 시각을 함께 남긴다. 폰에서만 동의를 바꾸면 하트비트 응답이 1분 안에 되돌리기 때문에 서버가 먼저다.
3. 폰 동의를 거짓으로 둔다(워치 데이터 저장·ACK가 바로 멈춤). '다시 동의' 알림은 띄우지 않는다.
4. 지운다. 지운 뒤 파일을 정리한다(`DbCompact`: VACUUM 뒤 WAL을 본 파일에 합치고 비움). VACUUM만 하면 WAL을 쓰는 `vitals.db`·`analysis.db`는 지운 행이 본 파일에 남는다(2026-11-24 실기기에서 `analysis.db` 본 파일에 1분 요약 251행이 남은 것을 확인). DB는 암호화돼 있지만(`PhoneDb`) 키가 폰에 남아 있어 앱이 다시 읽을 수 있으므로 암호화와 상관없이 정리한다. DB 파일과 키는 지우지 않는다(`received_chunks`·`sos_state` 등 남기는 것이 있고, 다시 동의하면 같은 파일을 쓴다). 남은 행 수와 `-wal` 크기는 로그(`wiped: …`)로 확인한다.
    - `status.db`: `local_alerts`, `work_events`, `daily_surveys`, `pvt_results`(그 계정 것). 근무 기록을 지운 뒤 서버로 보내지 않는 근무 종료(`WORK_END`) 하나를 남긴다. 근무 기록이 비면 근무 단계가 '근무 전'이 되어 워치가 다시 센서를 켜기 때문이다(근무 전은 수집, 근무 종료 뒤만 센서 없는 일정). 그래서 철회하면 워치에 센서 없는 일정이 가고, 다시 동의한 뒤 근무를 시작하면 다시 켜진다.
    - `vitals.db`: `raw_samples`, `meta_log` 전부(계정 번호가 없음, 1인 1폰). `received_chunks`는 남긴다: 번호뿐이고, 남겨야 ACK를 잃어 워치가 다시 보낸 철회 전 청크를 다시 동의한 뒤 저장하지 않는다(2일 보관대로 지워짐).
    - `collect_label.db`의 `labels` 전부, 화면의 최신 측정값.
    - `analysis.db`(그 계정 것)와 메모리의 분석기(`AnalysisRunner.forget`, 분석기 스레드에서). 메모리의 분석기를 버리지 않으면 같은 계정·같은 출생연도일 때 그대로 다시 쓰여, 다시 동의한 뒤 첫 근무를 확정할 때 옛 학습 이력과 기준선이 다시 저장된다. 다시 동의하면 학습 기간을 처음부터 다시 센다.
    - 마지막으로 폰 동작 기록 `vitals_log.txt`, `vitals_log.old.txt`(생체값은 없지만 휴식 판정 결과·상시 감시 사건·알림 시각·착용 여부가 남음).
5. 표시를 지운다. 마치지 못했으면 아래처럼 잇는다(PR #145 리뷰). 서버에 철회를 자동으로 다시 보내지 않는다: 그사이 다시 동의했으면 새 동의를 취소하기 때문이다.
    - `SERVER_DONE`(서버는 철회, 폰은 지우는 중): 서버를 부르지 않고 인터넷 없이도 마저 지운다. 앱을 열 때(동의 화면이라 수신 서비스가 꺼져 있어도), 상태 엔진이 켜질 때, 동의 값을 받을 때, 다시 동의하기 전에 한다. 근무 중이면 하지 않는다.
    - `REQUESTED`(서버가 받았는지 모름): 그 뒤 서버에 물은 동의 값(하트비트, `GET /api/me`)이 거짓이면 지우기로 잇고, 요청하고 2분 뒤에 물은 값이 참이면 근무 중이 아니어도 표시를 지운다. **서버가 실제로 철회했을 때만 지운다.** 폰에 저장된 복사본으로는 정하지 않는다.
    - 다시 동의는 지우기를 끝낸 뒤에만 된다(`AccountSetup.agreeConsent`). 늦게 지우면 새로 동의한 뒤의 값과 근무 기록까지 지워진다.
    - 철회한 계정은 서버에 다시 물어 동의함을 받기 전까지, 폰에 저장된 옛 복사본(동의함)이 들어와도 동의로 두지 않는다(`ConsentWithdraw.effectiveConsent`).

새 저장소를 더할 때: 폰에 생체·건강 값을 담는 테이블이나 파일을 만들면 위 4(지운다)의 목록과 `StatusEngine.finishWithdraw`에 넣는다. 테이블이면 저장소에 `wipe`를 만들어 지운 뒤 `DbCompact.afterWipe`에 테이블 이름을 넘기고(남은 행 수가 로그 `wiped: …`에 나온다), 메모리에 들고 있는 값과 워치가 나중에 다시 보낼 값(`ConsentWithdraw.keepAfter`)도 본다. 계정 번호가 있는 테이블은 그 계정 것만, 없는 테이블은 전부 지운다.

남기는 것: `active_reasons`·`sos_state`·`outbox`(생체값이 아니고 지우면 서버 상태와 어긋남), 출생연도(`worker_session`, 서버 계정 정보), 서버의 계정·근무 이력·알림 기록. 작업자가 'CSV 내보내기'로 `Download/`에 저장한 파일은 앱이 지우지 않고 철회 화면에서 직접 지우라고 안내한다. 수신 서비스는 멈추지 않는다: 같은 서비스가 하트비트와 SOS를 맡고, 동의가 거짓이면 워치 데이터는 받지 않는다(step-plan의 "수신 서비스를 멈춘다"를 이렇게 바꿈). 워치가 ACK받지 못해 들고 있는 청크(최대 12시간)는 폰이 지우지 못하지만, 12시간 안에 다시 동의해 그 청크가 와도 철회한 시각 + 1분 전에 잰 값은 저장하지 않고 ACK만 한다(`ConsentWithdraw.keepAfter`, 2026-11-24 실기기에서 철회 전 값 1행이 들어와 추가). 워치가 끊긴 채 철회해도 다시 연결되면 동의 없이 센서 없는 일정만 보내 측정을 멈춘다(`WatchVitals.stopUnconsentedWatch`, 워치 데이터는 받지 않음). 다만 철회 뒤 앱을 완전히 껐다 켜면 동의 화면에 머물러 수신 서비스가 돌지 않으므로 이 일정을 보내지 못한다. 다시 동의하지 않으면 워치에 청크가 최대 12시간 남는다. 철회할 때 워치에서 바로 지우려면 새 워치 메시지가 필요하다(팀 결정 대기).

**분석 실행(13단계, `AnalysisRunner`):** 수신 포그라운드 서비스(`WatchService`)가 도는 동안 분석기 스레드가 1분마다 판단한다. 근무를 시작하면 빈 근무 행(`OPEN`)을 만들고, 휴식 창(T + 7분)이 끝나고 2분(워치 묶음 전송 여유)이 지날 때마다 근무 시작부터 지금까지의 원시값으로 그날을 처음부터 다시 분석해 덮어쓴다. 지금 시각까지만 분석하므로 진행 중인 휴식 후반 값(휴식 끝 심박 등)은 잠정이고 확정 때 다시 계산된다. 근무가 끝나면(`work_events`의 다음 `WORK_END`, 없으면 근무 시작 + 12시간) 2분 뒤 근무 끝까지 다시 분석해 확정하고, 학습 기간이 찼으면 개인 기준선을 바로 다시 학습한다(1초 안팎이라 계획의 '충전 중'을 기다리지 않음). 서버가 근무 시작을 거절한 근무(`WORK_START_REJECTED`)는 버린다. 분석 입력은 근무 시작 시각부터 읽는다(Python 비교는 하루 CSV 전체였지만 근무 전 값은 근무가 아니다). 근무 중에는 1분마다 최근 15분(근무 시작 기준 1분 경계부터)으로 상시 감시를 돌려 사건을 `monitor_events`에 한 번씩 남기고(`LiveMonitor`: 맥박 신호 소실은 시작 시각, 최소 안전선은 시작이 같거나 구간이 겹치면 같은 사건), 휴식 뒤·근무 종료 때의 하루 전체 결과도 같은 규칙으로 합친다. 근무 중 1분마다 아직 알리지 않은 회복 판정 후보와 상시 감시 사건을 생긴 순서대로 하나씩 10초 취소 흐름(`StatusEngine.raiseAnomalyCandidate`, `local_alerts.source` = RECOVERY·MIN_SAFETY·PULSE_LOSS)에 올리고, 결과를 `recovery_events`·`monitor_events`의 `alert_result`에 남긴다(`RAISED`와 알림 번호 `alert_key`, 상태 엔진이 막으면 `BLOCKED: 이유`, 생긴 지 10분이 지났거나 근무가 끝나 알리지 못하면 `STALE`). 취소를 기다리는 알림이 있으면 다음 것은 그 결과를 본 뒤 올린다. 확정할 때 휴식 요약 `alerted`를 실제 결과로 바꾸고(작업자 취소 '취소', 보냄 '알림', 막힘·지남 '없음'), SOS를 누른 근무는 학습에서 뺀다. 기록은 `vitals_log.txt`에 줄 수·판정 수·걸린 시간·힙과 새 사건·알림 결과의 종류·규칙·시각만 남기고, 15분마다 분석기 CPU 시간과 폰 배터리(%, µAh)를 남긴다(배터리 비교). 작업자 홈의 기준선 학습 카드는 분석기가 센 판정 가능한 휴식 수와 기준선 학습 여부를 상태 엔진 상태(`analysis`)로 받고, 개인 기준선까지 학습해야 '학습 끝'으로 보인다.

분석 실행의 실패 처리(PR #132 리뷰): 지난 근무 확정과 진행 중인 근무 처리(휴식 뒤 분석·1분 상시 감시·다시 착용 확인·알림)는 따로 감싸, 지난 근무 확정이 실패해도 지금 근무의 감시는 돈다. 확정을 3번 실패한 근무는 `FAILED`로 두고 학습에 넣지 않는다. 되살리기에서 기준선을 다시 학습하지 못하면(기록이 빠짐) 예외로 멈추지 않고 기준선 없이 되살린다. 상시 감시 사건이 잠깐 막히면(다른 알림이 취소를 기다림, 취소 직후 3분) 버리지 않고 다음 주기에 다시 올리고, 생긴 지 10분이 지나면 '지남'이다(회복 판정 후보는 버림). 착용 안내는 그 휴식의 휴식 창 끝(T + 7분)에 생긴 것으로 보고 10분 안이면 띄운다. 근무 중 SOS를 보면 그 근무 행에 바로 표시해(`extra_alert_day`) 학습에서 뺀다. 확정할 때 최종 결과에 없는 휴식 행은 알림 표시가 있어도 지운다.

한계: `raw_samples`에는 계정 번호가 없다. 1인 1폰이 전제라, 근무 종료 없이 로그아웃한 뒤 다른 계정이 같은 폰으로 근무하면 앞 계정의 근무를 근무 시작 + 12시간으로 확정할 때 뒤 계정의 값이 섞일 수 있다. 하루치 원시값(9시간이면 80만 줄 안팎)을 메모리에 올리므로 원시 줄(`RawRow`)은 25Hz 가속도·PPG만 바로 두고 드문 값은 따로 담아 줄였다(실측 9시간 120만 줄 143MB → 80MB, 하루 분석 약 0.7초, JVM).

**근무 시작 설문(2026-11-10, 7단계):** '근무 시작'을 누르면 설문을 띄우고, 제출하면 한 트랜잭션에서 `work_events`에 `WORK_START`를 먼저 넣고, 받은 `id`로 `daily_surveys`를 넣고, outbox에 근무 시작 보고(`zoneId` 포함)를 넣는다. 설문만 남거나 근무만 시작되는 일이 없게 하기 위해서다. 설문 쪽에 `work_event_id`를 두므로 `work_events`는 바꾸지 않고, 새 테이블이라 `CREATE TABLE IF NOT EXISTS`만으로 기존 설치 폰에도 생긴다(DB 버전 올림 없음). 관리자는 설문 값을 보지 않는다. 문항은 safe-shift-v5 시안대로 정했다(2026-11-10).

| 문항 | 저장 | 초안 |
| --- | --- | --- |
| 근무 구역 | `zone_id`, `zone_name` | `GET /api/zones` 블록 중 하나 |
| 지난밤 수면 시간 | `sleep_minutes` | 블록 4개(4시간 미만, 4–6시간, 6–8시간, 8시간 이상)를 고르면 대표값(분, 예: 180·300·420·540)을 저장 |
| 지금 피로도 | `fatigue_level` | 1(낮음), 2(보통), 3(높음) |
| 지금 스트레스 | `stress_level` | 1(낮음), 2(보통), 3(높음) |
| 불편한 증상(여러 개) | `symptoms`, `symptom_note` | `NONE`(없음), `DIZZINESS`(어지러움), `SHORT_OF_BREATH`(숨이 참), `PAIN`(통증), `OTHER`(기타, 내용은 `symptom_note`) |

**반응 검사(PVT-B, 2026-11-10, 7단계):** 근무 시작 화면의 선택 검사다. 안전한 곳에서 멈춘 상태로 '터치!' 신호에 반응한 시간을 잰다. 시안대로 3회로 한다(2026-11-10). 표준 PVT-B(3분)는 아니므로 결과는 참고용 기록이다. 결과는 폰 `status.db`의 `pvt_results`(`user_id`, `taken_at`, 회차별 반응 시간 JSON, 평균 ms, 연결된 `work_event_id`(NULL 허용))에만 두고, 서버로 보내지 않으며 판정·분석에 쓰지 않는다. 동의 철회·앱 삭제·과제 종료 때 지운다.

기존 앱의 `MeasurementDb`와 네이티브 전체 데이터 DB(`SamsungFullNativeWriter`)를 출발점으로 쓸 수 있다. 원시 테이블은 크므로 네이티브 쪽에서 묶어 쓰고, 오래된 행은 매일 지운다.

서버에 생체 신호가 없어도 폰 내부 DB는 개인정보보호법상 민감정보(건강)다. DB 암호화는 SQLCipher로 정했고(2026-11-10) 2026-11-24에 적용했다(`PhoneDb.kt`, 아래 "결정이 필요한 점"). 동의 철회 때 삭제는 14단계에서 만들었고(PR #145, 위 "동의 철회"), 로그아웃 때 삭제는 아직 정하지 않았다(아래 "결정이 필요한 점"). 보관 기간은 위 표대로 정했고(2026-11-10) 동의서(`phone/assets/consent/collection_consent.txt`)에 같은 기간을 적었다. 기간을 바꾸면 동의서도 함께 고친다.

## 개발 단계

개발은 16단계(0~15)로 나눠 진행하며, 단계별 목표·완료 기준은 [step-plan.md](step-plan.md)에 있다. 순서의 원칙은 두 가지다. 가장 큰 위험(워치 통신)을 1단계에서 먼저 확인하고, 관리자 알림 경로는 분석기보다 먼저 배터리·미착용·SOS만으로 끝까지 연결한다.

새 폰 앱의 상태 관리는 기존처럼 `ChangeNotifier` 싱글톤을 쓰되, 작업자·관리자 코드는 `lib/worker/`, `lib/manager/`, `lib/common/`으로 나눈다. 작업자 전용 서비스(워치 수신·분석기)는 관리자로 로그인하면 켜지 않는다.

## 팀이 결정해야 할 사항

아래 항목은 요구사항만으로는 정해지지 않는다. 앞의 세 개는 0단계 전에 정해야 한다.

- [x] 새 폰 앱 패키지명: **`com.safeshift.app`**(2026-11-04 결정). 폰·워치 모두 새 이름으로 빌드하고, 팀 공용 새 서명 키(`safeshift.jks`)를 쓴다
- [x] 백엔드: **자체 Spring Boot 서버**를 만든다(2026-11-04 확인)
- [x] 관리자 폰 기종: **Android**(2026-11-04 확인). Galaxy 워치와 Data Layer로 통신하려면 Android여야 한다
- [x] 수집 동의(2026-11-05 결정, 2026-11-06 저장 위치 변경): 동의 기록은 서버 `users`의 동의 컬럼(최신 1건)에 두고, 동의 화면은 5단계 첫 로그인 흐름, 데이터·개인정보 화면과 동의 철회는 14단계에 만든다. 철회하면 폰의 생체 데이터를 지우고 근무할 수 없다
- [x] 알림 수신 범위: 모든 관리자가 모든 작업자의 알림을 받는다(2026-11-06 결정). 아무도 확인하지 않으면 SOS·생체 이상만 3분마다 최대 3번 다시 알린다(2026-11-17 결정, 14단계)
- [x] 정상 복귀 조건: 2026-11-19 팀 결정 — 자동 복귀를 두지 않고 지금처럼 관리자 대응 완료(또는 근무 종료)로만 닫는다. SOS는 **작업자 취소 또는 관리자 대응 완료로만 닫는다**(2026-11-12 결정, [step-plan.md](step-plan.md) 9단계)
- [x] 작업 전·후 설문과 PVT-B: 만들지 않는다(2026-11-06 DB 단순화). 2026-11-10에 근무 시작 설문(구역·수면·피로·스트레스·증상)과 선택 검사인 반응 검사(PVT-B)를 다시 넣었다. 응답·결과는 폰에만 두고 서버에는 구역만 보내며, 작업 후 설문은 여전히 만들지 않는다
- [x] 근무 이력·설문 동의(2026-11-10): 동의서(`phone/assets/consent/collection_consent.txt`)에 서버 근무 기록(구역·근무 시각·휴게 합계), 워치 배터리, 관리자 처리 메모, 폰에만 두는 근무 시작 설문 응답을 넣었다. V6가 작업자 계정의 `consent_agreed`를 거짓으로 돌려 다시 받는다(동의서 버전은 두지 않음). 폰은 앱을 켜거나 로그인할 때 `/api/me`를 읽어 동의 화면으로 보내므로, 새 동의서가 든 APK를 깐 뒤 앱을 열어야 한다. 동의서 문구는 2026-11-10 확정했다. 설문·반응 검사의 목적은 작업자 본인의 근무 전 컨디션 기록이고 판정·분석에 쓰지 않는다. 공용 DB에서 아무도 다시 동의하기 전에 확정해 다시 동의 V 파일을 더 만들지 않았다
- [x] 다시 동의 전의 틈(2026-11-10, V6): 폰 네이티브는 앱을 다시 열기 전까지 앞 동의 값을 들고 있어, 그사이 화면 없이 수집·저장이 이어지고 근무 시작 버튼도 막히지 않는다. 서버는 근무 시작을 403으로 거절하고 폰 outbox는 403 보고를 버리므로, 폰은 근무 중인데 서버는 근무 전으로 남을 수 있다. 7단계에서 이렇게 막는다(2026-11-10 결정).
    1. **하트비트 응답:** 1분마다 가는 하트비트 응답에 `consentAgreed`를 싣는다. 네이티브가 거짓을 받으면 `WorkerSession`의 동의 값을 바로 거짓으로 고친다. 그러면 기존 확인대로 워치 데이터 저장·ACK가 멈춘다. 앱을 열지 않아도 최대 1분 안에 알게 된다. 새 API는 두지 않는다
    2. **403 구분:** 근무 시작을 동의가 없어 거절하면 응답 `data.code` = `CONSENT_REQUIRED`. 폰은 이 코드를 받으면 1처럼 동의 값을 고치고, 폰의 근무 단계를 근무 전으로 되돌리고(`work_events`에 되돌린 기록을 남김) `vitals_log`에 적는다. 다른 403은 지금처럼 버린다. 서버는 근무를 여는 보고만 이렇게 거절하고(휴게 끝·근무 종료는 받음), 폰은 거절된 보고가 `WORK_START`이고 폰의 지금 근무가 그 근무일 때만 되돌리며, outbox에서는 그 근무에 속한 휴게·종료 보고(다음 근무 시작 전까지)만 버린다(PR #51 리뷰). 그사이 새로 시작한 근무는 건드리지 않는다
    3. **작업자 알림:** 동의 값이 거짓으로 바뀌면 폰 알림 "동의 내용이 바뀌었습니다. 앱을 열어 다시 동의해 주세요"를 띄운다. 앱을 열면 기존 흐름대로 동의 화면으로 간다. 앱이 이미 열려 있으면 작업자 화면이 네이티브 동의 값이 거짓으로 바뀐 것을 보고 `/api/me`로 한 번 더 확인한 뒤 동의 화면으로 보낸다(2026-11-11, 알림을 눌러도 동의 화면이 뜨지 않던 문제)
    4. **그 사이 모은 데이터:** 지우지 않는다. 생체 신호 부분의 동의 내용은 바뀌지 않았고 앞 동의가 유효할 때 모은 것이다
    - 확인한 점(2026-11-11 실기기): 수집이 멈춘 상태에서도 하트비트는 계속 가고, 앱을 닫아 둔 채 DB 동의를 거짓으로 바꾸면 30초 만에 저장·ACK가 멈추고 알림이 뜬다. 근무 시작 403이면 폰은 `work_events`에 `WORK_START_REJECTED`를 남겨 근무 전으로 되돌리고, 그 근무를 전제로 쌓인 근무 단계 보고를 outbox에서 버린다
- [ ] 기준선: 2026-11-13 측정 사양으로 대부분 정했다(단위 "n 작업 · m 휴식" 현장, 평소 대비 20%, 최근 20 근무일 + 장기 앵커, [분석설계_결정사항](분석관련문서/분석설계_결정사항.md) 8-3). 남은 것은 32세트로 임계값 조정이다. 이전 기록: 학습 기간(며칠), 이상 판정 편차와 지속 시간. 학습 기간 중에는 13-A를 쓰기로 했다(2026-11-05). 13-A는 문헌 규칙이 아니라 직업군 기준선이다(2026-11-09). 2026-11-16 학습 기간에는 상시 감시만 알리고 회복 판정은 기록만 하기로 바꿨다(학습 기간 = 판정 가능한 휴식 수, 임시 12번). 직업군 기준선은 기업 적용 뒤 현장 데이터가 충분할 때 넣는다. 기준선 단위(직업/직무/작업 유형), 위험으로 볼 하위 비율, 개인 기준선으로 넘어가는 방식, 최소 안전선의 '10분 이상'(2026-11-17, 5분에서 바꿈) 세는 방법은 13단계에서 정한다. 최소 안전선(180 − 나이)은 유지한다(2026-11-09). 나이는 `users.birth_year`로 계산한다(2026-11-05)
- [x] 낙상: **범위에서 뺌**(2026-11-12). 2026-11-05에 13단계에 넣었으나 멘토 의견(가속도만으로는 실효성이 낮음)에 따라 분석 설계에서 이미 제외한 것([분석설계_결정사항.md](분석관련문서/분석설계_결정사항.md))에 맞췄다. 사유 코드 `FALL`도 지웠다
- [x] 워치 배정: **1인 1워치**(2026-11-04 결정). Galaxy 워치는 폰 한 대와만 페어링되고 다른 폰에 붙이려면 초기화해야 하므로, 교대조가 공용 워치를 각자의 폰에 붙여 쓰는 방식은 쓸 수 없다
- [x] 통신 불가 시 SOS: 문자(SMS) 대체 발송은 **넣지 않는다**(2026-11-12). 화면 경고와 계속 재시도만 한다. 작업량을 검토한 뒤 다시 정한다([step-plan.md](step-plan.md) 9단계)
- [ ] 관리자 화면에 보여 줄 범위: 서버에 측정값이 없으므로 관리자 화면에 HR·SpO2 수치는 표시하지 않는다. 작업자 정보는 워치 상태(연결) 외에 작업 구역, 워치 배터리, 근무 중 여부만 보이고, 소속·근무조는 두지 않는다(2026-11-10). 2026-11-11부터 나이(출생연도로 폰이 계산)도 보인다. 동의서 1항의 출생연도 목적("나이 계산용", 근무 상태 표시·위험 상황 알림) 안이라고 보고 동의서는 고치지 않았다(2026-11-11 팀 결정: 이대로 표시하고, 동의서를 고쳐야 한다는 판단이 나오면 그때 다시 동의 V 파일과 함께 고친다). 근무 시작 설문·반응 검사 값은 관리자에게 보여 주지 않는다. 마지막 워치 수신 시각은 하트비트에 실어 보인다(2026-11-10, V6). 신호 품질("측정 신호 양호/약함")은 생체 신호에서 나온 판정값이라 서버로 보내지 않는다(2026-11-10). 사유 문구(예: "심박이 개인 기준보다 높음")만 보낼지는 정하지 않았다
- [x] SpO2 측정 주기: 다른 광학 센서를 멈추고 약 30초 동안 움직이지 않아야 하므로, 휴식 단계 중 몇 번에 한 번 잴지 → 휴식마다 T + 7분, 정지 상태일 때 1회, 실패하면 다시 시도하지 않는다(2026-11-13)
    - (검토 기록) 2026-11-12 검토: 주기 측정으로 위험 알림(90% 미만)을 낼지, 지금처럼 표시만 할지, 뺄지를 먼저 정한다. 주기 측정은 근무 시간의 몇 %만 보므로 저산소 감지라고 할 수 없어, 표시만(A)을 유지하고 "산소 결핍 감지는 범위 밖"을 밝히는 안을 제안했다([검토](분석관련문서/SpO2_위험알림_검토.md))
    - (검토 기록) 2026-11-12 팀 논의: 가속도로 작업·휴식을 나눠, 휴식이 시작되면 PPG 5분 → SpO2 1분(파란 모듈), 계속 쉬면 PPG 50초 → SpO2 50초 → 쉼 20초 반복(까만 모듈)하는 안. 회복 5분을 지켜 회복 지표에 문제가 없다. 작업 중 PPG를 켜 둘지, 배터리 이득(V1), 가속도만 켜 두기(V2) 등을 확인한 뒤 정한다(같은 검토 문서 "가속도 연동 모듈 측정안")
- [x] 폰 로그인 세션의 주인: **네이티브 `AuthCore`**(2026-11-09, PR #23). 6단계 네이티브 서비스와 Flutter가 refresh 토큰을 따로 갱신하면 로그아웃되므로 토큰 저장·갱신은 한 곳에서만 한다
- [x] 갱신 응답 유실: 서버가 쓴 refresh 토큰을 **30분** 더 받아 준다(2026-11-09, PR #24, `JWT_REFRESH_GRACE`). 업계에서 흔한 값(수십 초~1분)보다 길다. 폰이 실패한 갱신을 바로 다시 보내지 않기 때문이다. 줄이려면 폰의 즉시 재시도를 먼저 넣는다. 유예가 지난 토큰의 재사용 감지(도난 대응)는 넣지 않았다
- [x] 통합 시험 환경: **팀원 PC 한 대의 공용 서버(`bootRunShared`)에 폰들이 같은 Wi-Fi로 붙는다**(2026-11-09, PR #25). 공용 서버는 비밀 `JWT_SECRET`으로만 켠다
- [ ] 최종 시연 방식: 같은 방식으로 할지, 학교·클라우드 서버에 배포할지(13단계 무렵). 배포하면 https, `local` 프로필 없이 켤 때의 Flyway 시드 기록 처리, `SharedDbGuard` 예외, 공용 DB 시험 기록을 이어 쓸지를 함께 정한다. 학교가 서버를 줄 수 있는지는 6단계 전에 문의한다
- [x] 폰 DB 암호화: **SQLCipher**(2026-11-10 팀 확정). `vitals.db`, `collect_label.db` 파일 전체를 암호화한다. 비교 근거는 공유 문서 [폰 DB 암호화 방식 비교](https://claude.ai/artifact/8WXztZbb3xGRM1MoHZG74k)(백업·기기 이전·`run-as`로 파일이 폰 밖에 복사돼도 키가 Keystore 밖으로 나가지 않음). **2026-11-24 적용**(14단계, `PhoneDb.kt`, SQLCipher 4.20.0): 대상은 `vitals.db`·`analysis.db`·`status.db`·`collect_label.db` 네 개다. 키는 난수 256비트를 Keystore AES-GCM 키(`safeshift_db_key`)로 감싸 SharedPreferences `db_key_store`에 두고, 로그인 세션 키와 나눠 로그아웃해도 남는다. 화면이 잠겨도 서비스가 저장해야 하므로 사용자 인증은 요구하지 않는다. 기존 평문 DB는 지우지 않고 처음 열 때 `sqlcipher_export`로 옮긴다(기준선·학습 진행·열린 사유·보내지 못한 보고를 지키려고). 키를 영구히 풀 수 없으면 새 키를 만들고 열 수 없는 DB는 새로 만든다(Keystore 일시 오류는 지우지 않음). 백업·기기 이전에서는 앱 데이터를 뺀다(`allowBackup=false`, `dataExtractionRules`). 이 세부 처리는 구현하며 정한 것이라 PR에서 팀이 확인한다. 동의 철회 때는 DB 파일과 키를 지우지 않고 생체·분석·설문 행만 지운 뒤 `DbCompact`로 정리한다(PR #145, 위 "동의 철회" 4). 아직 정하지 않은 것: CSV 내보내기 허용 범위(지금은 평문으로 `Download/`에 저장), 로그아웃 때 DB와 키 삭제, 키를 잃어 기준선이 사라졌을 때 작업자에게 알릴지
- [ ] 30분 넘게 통신이 끊겨 로그아웃됐을 때 작업자에게 알릴지(6단계)
- [ ] 시드가 기존 계정을 덮어쓰는 방식: 5단계 비밀번호 변경이 들어오면 공용 DB에서 바꾼 비밀번호가 시드 수정 때마다 되돌아간다. 5단계 PR을 다시 올릴 때 정한다. `users.id`는 2026-11-10 V3에서 `user_id`로 바꿨다
