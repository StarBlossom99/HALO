# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 팀 공통 규칙

- 답변과 문서는 한국어로 쓴다. 코드 식별자와 커밋 메시지 형식은 이 저장소의 기존 관례를 따른다.
- 작업을 시작하기 전에 [docs/step-plan.md](docs/step-plan.md)에서 지금 진행 중인 단계를 읽고, 그 단계의 "만들 것"과 "완료 기준" 범위 안에서 작업한다. 다음 단계의 기능을 미리 만들지 않는다.
- 완료 기준을 실기기로 확인했으면 `docs/step-plan.md`의 해당 체크박스를 `[x]`로 바꾸고, 아래 "진행 상황"을 갱신한다.
- 새로 확인한 사실(센서 실제 주기, 푸시 지연, 실패 원인 등)은 이 파일이나 `docs/`에 기록한다.
- 단계의 완료 기준을 모두 통과하면 `main`으로 PR을 올리기 전에, 요청이 없어도 그 단계의 문제를 [docs/troubleshooting.md](docs/troubleshooting.md) 맨 위 "기록 규칙"대로 정리해 같은 PR에 넣는다.
- 팀 개발 규칙(브랜치, PR, 문서 반영, 보안)은 [CONTRIBUTING.md](CONTRIBUTING.md)에 있다. 작업을 마칠 때는 그 4절의 표에 따라 문서 갱신을 코드 변경과 함께 제안한다.
- 생체 데이터(`bio_data/`), 키, 비밀번호가 커밋에 들어가지 않게 한다. 서버 API, 워치↔폰 메시지, 사유 코드, DB 스키마를 바꾸는 작업이면 다른 파트에 영향이 있다고 먼저 알린다.

## 프로젝트

**SAFE SHIFT** — 갤럭시 워치로 산업 현장 작업자의 생체 신호를 모니터링하고, 이상이 생기면 관리자에게 알리는 서비스다. 팀 "세세한 영재"의 프로젝트이며 원 기획서 이름은 "갤럭시 워치 PPG 신호품질평가(SQI) 기반 산업근로자 오알람 최소화 안전 모니터링 서비스"다.

설계 근거·위험 요소·DB 설계는 [docs/guide.md](docs/guide.md), 16단계 개발 계획은 [docs/step-plan.md](docs/step-plan.md)에 있다.

### 확정된 설계 결정

아래 결정은 원 기획서와 다른 부분이 있으며, 다를 때는 이 목록을 따른다.

- **생체 신호는 서버에 저장하지 않는다.** 수집·저장·분석은 작업자 폰 내부 DB에서 끝난다. 서버에는 작업자 상태(정상/경고)와 관리자 알림 기록만 올린다. 서버 스키마와 API에 측정값·요약값·기준선 컬럼을 넣지 않는다. 작업 후 설문은 만들지 않는다(2026-11-06). 근무 시작마다 짧은 설문(구역·수면·피로·스트레스·증상)을 받되 응답은 폰 `daily_surveys`에만 두고, 서버에는 구역만 보낸다. 근무 시작 화면에 선택 검사로 반응 검사(PVT-B, 3회)를 두고 결과는 폰 `pvt_results`에만 둔다. 관리자는 설문·검사 값을 보지 않고, 판정·분석에도 쓰지 않는다(2026-11-10).
- **수집 동의가 있어야 근무할 수 있다**(2026-11-05). 동의 기록은 서버 `users`의 동의 여부(`consent_agreed`)와 마지막 동의 시각(`consent_agreed_at`)만 둔다(5단계, 2026-11-06). 동의서 버전과 철회 시각은 두지 않는다. 동의서 문구를 바꾸면 새 V 파일로 작업자 계정의 `consent_agreed`를 거짓으로 돌려 다시 받는다(2026-11-10 V6가 처음). 폰은 하트비트 응답의 `consentAgreed`로 앱을 열지 않아도 1분 안에 알고 저장을 멈추며, 동의가 없어 근무 시작이 403(`CONSENT_REQUIRED`)이면 폰 근무 단계를 되돌린다(7단계). 동의를 철회하면 폰의 생체 데이터를 지우고 근무를 시작할 수 없다(14단계). 2026-11-11부터 워치가 연결·착용돼 있어야 근무를 시작할 수 있다(시안 v6 팀 결정, 폰만 막음).
- **작업자 상태는 폰이 정하고, 정상(NORMAL)·경고(WARNING) 2단계다**(2026-11-06, 정상/주의/위험 3단계에서 바꿈). 폰이 열린 사유 목록(SOS, 생체 이상, 배터리, 미착용, 연결 끊김, 측정 불량)을 들고, 사유가 하나라도 있으면 경고로 삼는다. 상태가 그대로여도 사유가 열리거나 닫힐 때마다 서버에 보내고, 서버는 새로 열린 사유마다 알림을 만든다. 같은 작업자의 같은 사유가 5분 안에 다시 열리면 알림을 다시 만들지 않는다(SOS는 예외, 2026-11-06). 서버는 오래된 보고를 버리기만 한다. 예외로 폰 하트비트가 끊기면(`PHONE_OFFLINE`) 서버가 직접 경고로 표시한다.
- **작업자와 관리자는 같은 폰 앱을 쓴다.** 로그인한 계정의 `role`(WORKER/MANAGER)로 화면과 켜지는 서비스가 갈린다. 관리자 웹 대시보드는 만들지 않는다. 회원가입은 없고 계정은 미리 만들어 나눠 준다.
- **알림:** SOS와 배터리 10% 이하·미착용·연결 60초 끊김·측정 불량(`MEASUREMENT_POOR`: 판정 휴식 3번 연속 품질 보류, 2026-11-13)은 즉시 관리자에게 간다. 생체 이상은 작업자 워치에서 10초 안에 취소할 수 있고, 취소하지 않으면 관리자에게 간다. 알림은 모두 경고이고, 긴급도는 사유 코드로 구분해 SOS만 관리자 폰에서 긴급 채널(다른 진동)로 울린다. DB에는 위험 수준을 저장하지 않는다. 10초 타이머는 작업자 폰에서만 잰다. 관리자에게는 FCM으로 폰을 진동시키고, 관리자 폰이 관리자 워치로 전달한다. SOS는 작업자가 직접 취소할 수 있고(취소하면 바로 닫히고 관리자에게 '작업자가 취소함'을 알림), 취소하지 않은 SOS는 관리자 대응 완료로만 닫힌다. 통신이 끊겨도 SMS로 대신 보내지 않고, 위치는 위도·경도만 알림 기록에 남긴다(2026-11-12 팀 결정, [step-plan.md](docs/step-plan.md) 9단계).
- **고정 임계치를 쓰지 않는다.** 생체 이상은 개인 기준선과의 편차로 판정한다. 무거운 짐을 드는 등 정상 고강도 작업을 이상으로 보지 않는 것이 핵심이다. 판정은 휴식마다 한 번, 쉬는 동안의 회복(회복탄력성)으로 하고, 작업 중에는 활동 강도(가속도)별 1분 요약으로 감시만 한다(2026-11-13). 기준선 학습 전에는 직업군 기준선(13-A, "n 작업 · m 휴식" 현장의 회복 지표 분포, 2026-11-13에 "택배 배송 기사 · 계단 운반"에서 바꿈)으로 판정한다(2026-11-05, 2026-11-09 문헌 규칙에서 변경). 일반인 대상 문헌 기준은 고강도 작업자에게 오알림을 내므로 판정에 쓰지 않는다. 작업 중에는 알리지 않고, 작업 중 심박이 (180 − 나이)를 5분 이상 넘으면 기준선과 별개인 최소 안전선으로 항상 생체 이상(10초 취소)으로 본다. 13-A만으로도 분석기가 동작해야 한다([step-plan 13단계](docs/step-plan.md)).
- **낙상 감지·알림은 범위에서 뺐다**(2026-11-12). 2026-11-05에 13단계에 넣었으나, 멘토 의견(가속도만으로는 실효성이 낮음)으로 분석 설계에서 이미 제외했던 것([분석설계_결정사항.md](docs/분석관련문서/분석설계_결정사항.md))에 맞췄다. 사유 코드 `FALL`도 지웠고, 긴급 사유는 SOS 하나다. 동의서 문구의 "낙상"은 따로 고친다.
- **워치를 벗어도 되는 때는 근무 종료 뒤와 점심시간뿐이다**(2026-11-05, 점심은 2026-11-13). 휴게 중에도 회복 측정을 하므로 미착용·연결 끊김 알림을 그대로 낸다. 점심에는 워치를 벗거나 충전해도 되고, 미착용·연결 끊김·배터리 사유를 열지 않는다. 차고 있으면 최소 안전선과 맥박 신호 소실만 감시한다. 점심이 끝나고 5분이 지나도 벗고 있거나 끊겨 있거나 배터리가 낮으면 그때 사유를 연다. 점심 충전은 9시간 배터리 문제를 덜려는 것이다. 휴게 시작·종료 버튼은 6단계에서 근무 버튼과 함께 만들고, 시각은 폰 내부 DB `work_events`에 기록하고, 서버에는 `worker_status`의 현재 근무 단계를 올린다(2026-11-06). 2026-11-13부터 버튼 시각은 회복 측정 시작점이 아니다. 분석기는 시간표의 휴식 예정 시각 T와 가속도로 찾은 회복 시작 시각(걷기가 끝난 시각)을 쓴다. **휴게 버튼은 없앤다**(2026-11-13): 폰이 시간표대로 휴식·점심의 시작과 끝을 `work_events`에 자동으로 남기고 근무 단계(BREAK)를 서버에 보고한다(`workEvent` 값은 그대로). 근무 시작·종료 버튼은 남는다. 서버는 이 보고로 근무 1회마다 시작·종료·구역·휴게 합계를 `work_shifts`에 남긴다(2026-11-10). 근무 종료를 누르면 열려 있던 미착용·연결 끊김 사유를 닫고, 센서 없는 스케줄을 보내 워치 측정을 멈춘다(근무 시작 때 다시 켬). 워치는 근무 전에 완충하는 것을 운영 규칙으로 둔다.
- **DB는 단순하게 둔다**(2026-11-06). 서버 테이블은 `users`, `worker_status`, `alerts`, `refresh_tokens`에 2026-11-10 V5로 더한 `zones`(근무 구역), `work_shifts`(근무 이력)까지 6개이고, 2026-11-13 결정으로 관리자가 날짜·구역마다 입력하는 근무 시간표 `work_schedules`와 `work_shifts.schedule_id`를 13단계에 더해 7개가 된다(날짜마다 행이 생겨 컬럼으로는 둘 수 없음). 관리자 '근무 기록' 탭 때문에 "서버에 근무 이력을 쌓지 않는다"(2026-11-06)를 바꿨다. 구역은 한 단계이고 근무 한 번에 구역 하나다. 관리자마다 담당 구역 하나(`users.managed_zone_id`, V6, 관리자가 설정 화면에서 고름)를 두어 관리자 화면이 처음에 그 구역의 작업자를 보여 주지만(지금 보는 구역을 표시하고 전체·다른 구역으로 바꿀 수 있음), 알림은 구역과 상관없이 모든 관리자가 받는다(2026-11-10). 소속(현장)·근무조는 두지 않는다. 관리자는 근무 기록·알림 처리 기록을 CSV로 저장할 수 있다(7단계). 1인 1폰·1인 1워치라 동의·워치·FCM 토큰은 `users` 컬럼에 둔다. 새 테이블이 필요해 보이면 컬럼으로 해결할 수 없는지 먼저 본다. 상세는 [docs/guide.md](docs/guide.md) "DB 설계".
- 기본 측정 주기는 측정 105초 + 휴식 15초다. **근무 시간표는 관리자가 날짜마다 입력한다**(2026-11-13): 관리자가 날짜마다 입력하는 근무 시간표(작업 n, 휴식 m)를 서버 새 테이블 `work_schedules`에 이력으로 저장한다(2026-11-13). 시간표는 구역별로 입력한다: 같은 날짜에 구역 값(`zone_id`)과 전체 값(`zone_id` 없음)을 둘 수 있고, 작업자는 근무 시작 설문에서 고른 구역의 값을 쓴다. 그날 이전 가장 최근 날짜에서 구역 값이 있으면 구역 값, 없으면 전체 값을 쓰고, 하나도 없으면 기본값이다. 관리자는 모든 구역의 시간표를 입력할 수 있다(2026-11-13 5차). 입력 범위는 n 30~105분(15분 단위, 2시간 미만), m 10~30분이고, 입력하지 않은 날은 직전 날짜 값을, 한 번도 없으면 기본값(1시간 45분 / 15분)을 쓴다. 오늘·앞으로의 날짜만 입력할 수 있고, 근무 중에 바꾼 값은 다음 근무 시작부터 적용한다. 점심은 근무 시작 4시간 뒤부터 1시간 고정이고 점심 뒤 n 주기를 새로 시작하며, 휴식 창(T + 7분)이 점심 시작을 넘는 휴식은 건너뛴다. 근무 종료를 누를 때까지 n·m 주기를 반복하고(점심은 한 번), 자정을 넘는 야간 근무는 다루지 않는다(근무 날짜 = 근무 시작 날짜). 측정 주기 105초 / 15초는 서버 설정값 그대로다. 폰은 근무 시작 때 그날 값(`GET /api/worker/schedule`)으로 하루 스케줄(시작 기준선 2분, 작업 105/15, 휴식 창 T − 2분 ~ T + 7분 연속 측정과 원시 PPG, 휴식 후반, 점심)을 만들어 워치에 보낸다. 측정 사양은 [측정 사양 페이지](https://claude.ai/artifact/7tdSn5zXSHn5swzZbojbjr)와 [분석설계_결정사항.md](docs/분석관련문서/분석설계_결정사항.md) 8-3에 있다.
- **폰의 원시 측정값(`raw_samples`) 보관 기간은 3일이다**(2026-11-13, 7일에서 줄임). 동의서 문구·폰 삭제 코드 반영과 작업자 재동의(새 V 파일로 `consent_agreed`를 되돌림)는 본 수집이 끝난 11-16에 한다. 요약표·기준선은 지금처럼 동의 철회·앱 삭제·과제 종료 때 지운다.
- **패키지명은 `com.safeshift.app`이다**(폰·워치 공통, 2026-11-04). 네이티브 채널명과 메시지 경로(`/psafety/...`)는 문자열이라 기존 것을 그대로 써도 된다.
- **1인 1워치다**(2026-11-04). Galaxy 워치는 폰 한 대와만 페어링되고 다른 폰에 붙이려면 초기화해야 하므로 공용 워치는 쓰지 않는다. 워치는 Data Layer node id로 식별한다(시리얼은 일반 앱이 읽을 수 없다). 모델명·워치 앱 버전은 서버에 저장하지 않는다(2026-11-06).
- **FCM은 네이티브로 받는다**(2026-11-11, 8단계). `firebase_messaging` 플러그인을 쓰지 않고 네이티브 `FirebaseMessagingService` 하나로 받는다. 받은 곳에서 알림·진동, 서버 수신 보고, 관리자 워치 전달(10단계)을 하고, 앱이 열려 있으면 Flutter 화면에 새로고침을 알린다. 앱이 꺼졌을 때 Flutter를 띄우지 않아 3초 목표에 유리하고, 워치 통신 코드가 네이티브에 있기 때문이다. 이유와 시험 방법은 [step-plan.md](docs/step-plan.md) 8단계 주의.
- **통보 지연 3초 목표는 관리자 폰 진동까지다.** 관리자 워치까지의 지연은 따로 재서 보고한다. 지연은 기기마다 서버 시각과의 차이를 보정해 잰다.
- **SpO2는 실시간 신호가 아니다.** 휴식마다 T + 7분, 정지 상태일 때 온디맨드로 한 번 재서(실패하면 다시 시도하지 않음, 2026-11-13) 성공한 마지막 값만 보여 주고, 분석기 입력에는 쓰지 않는다.

## 저장소 구조

| 폴더 | 내용 | 기술 |
| --- | --- | --- |
| `phone/` | 작업자·관리자 공용 폰 앱 | Flutter(Dart `^3.9.0`) + Android 네이티브(Kotlin) |
| `watch/` | 갤럭시 워치 앱(센서 수집, 알림 진동·취소) | Wear OS, Samsung Health Sensor SDK 1.4.1 |
| `server/` | 로그인·역할 권한, 작업자 상태, 관리자 알림(FCM) | Spring Boot 4.1, Java 21, MySQL 8 |
| `Analysis/` | 회복탄력성 수집 데이터 분석(CSV → 세트 분할 → 회복 지표 → 현황판 엑셀). 앱과 별개인 오프라인 분석이며 원시 CSV·결과는 git 제외. 사용법은 [Analysis/README.md](Analysis/README.md) | Python 3.14, venv(`Analysis/.venv`) |
| `docs/` | 개발 가이드라인, 단계별 계획, 분석 설계·수집 계획(`docs/분석관련문서/`) | |

### 빌드와 실행

팀 전체가 **JDK 21, Flutter 3.47.9**로 빌드한다. Gradle·AGP는 폰 9.3.1·9.1.0, 워치 8.12·8.9.1, 서버 Gradle 9.8.2(Spring Boot 4.1.2)로 고정하고, 팀 합의 없이 올리지 않는다(Android Studio의 업그레이드 제안도 수락하지 않는다). 버전표와 맞추는 방법은 [docs/setup.md](docs/setup.md) 2절에 있다. 폰·워치 빌드는 디버그·릴리스 모두 `../signing/`의 팀 키로 서명하고, 키가 없으면 오류로 멈춘다. 워치 빌드는 `../1.4.1/libs/`의 SDK aar를 직접 참조한다.

| 대상 | macOS | Windows (PowerShell) |
| --- | --- | --- |
| 폰 실행 | `cd phone; flutter run` | 같음 |
| 폰 APK | `cd phone; flutter build apk --debug` | 같음 |
| 폰 테스트 | `cd phone; flutter analyze; flutter test` | 같음 |
| 워치 설치 | `cd watch; ./gradlew :app:installDebug` | `cd watch; .\gradlew.bat :app:installDebug` |
| 워치 APK | `cd watch; ./gradlew :app:assembleDebug` | `cd watch; .\gradlew.bat :app:assembleDebug` |
| 로컬 MySQL 8.0 | `cd server; docker compose up -d --wait` | 같음 |
| 서버 실행(로컬 DB) | `cd server; ./gradlew bootRun` | `cd server; .\gradlew.bat bootRun` |
| 서버 실행(공용 DB) | `cd server; ./gradlew bootRunShared` | `cd server; .\gradlew.bat bootRunShared` |
| 서버 테스트 | `cd server; ./gradlew test` | `cd server; .\gradlew.bat test` |
| 분석 실행 | `cd Analysis; .venv/bin/python analyze.py data/<날짜>` | `cd Analysis; .\.venv\Scripts\python analyze.py data/<날짜>` |
| 분석 테스트 | `cd Analysis; .venv/bin/python -m pytest -q` | `cd Analysis; .\.venv\Scripts\python -m pytest -q` |

- 서버 확인: `curl http://localhost:8081/api/health` → DB 연결 시 200 `{"success":true,"message":"OK","data":{"db":"UP"}}`, 끊기면 503. 평소 개발은 로컬 MySQL 8.0(`compose.yaml`)으로 하고, 팀 공용 MySQL 8.0은 통합 시험에만 쓴다(2026-11-09). 로컬 값은 `server/.env`, 공용 DB 값은 `server/.env.shared`에 `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`로 적고, `.env.shared`에는 공용 서버 키 `JWT_SECRET`도 적는다(둘 다 git 제외, 공용 값은 팀 채널로만 공유). 서버 기본 포트는 8081이고(2026-11-09 팀 표준), 8081이 이미 쓰이는 PC만 `.env`에 `SERVER_PORT`를 적는다. 폰 앱 기본 주소는 `http://localhost:8081`이고, 폰에서 `adb reverse tcp:8081 tcp:8081`로 PC 서버에 잇는다([docs/setup.md](docs/setup.md) "폰에서 PC 서버에 붙기"). `bootRunShared`는 최신 `main`(origin/main과 같고 커밋하지 않은 변경과 git에 추가하지 않은 새 파일이 없음)에서만 실행되고, `bootRun`에 `shared` 프로필을 넘기면 거부한다. 서버도 시작할 때 DB 주소를 검사해, 로컬이 아닌 주소는 `bootRunShared`로 켰을 때만 붙는다(`SharedDbGuard`, 환경 변수·IDE 실행도 막음).
- 서버 스키마는 Flyway(`server/src/main/resources/db/migration/`)로 관리한다. 공용 DB에 적용된 파일을 고치면 모든 팀원의 서버가 멈추므로 새 번호로 추가한다. `gradlew bootRun`은 `local` 프로필로 켜져 시험 계정(`worker01`~`05`, `manager01`~`05`)을 넣는다. 공용 DB 규칙은 [server/README.md](server/README.md)에 있다.
- 워치는 `watch/local.properties`에 `sdk.dir`(Android SDK 경로)이 있어야 한다. Android Studio로 열면 자동으로 생기고, 명령줄로만 빌드하면 직접 만든다. 폰은 `flutter` 명령이 만든다.
- 워치 Kotlin 소스의 패키지(`com.lifecare.p_safety_solution`)와 `namespace`는 기존 그대로이고 `applicationId`만 `com.safeshift.app`이다. 폰은 `namespace`와 `applicationId` 모두 `com.safeshift.app`이다.

### 코드 배치 원칙

- 워치 수신, 폰 내부 DB 쓰기, 상태 엔진, 10초 타이머, 분석기 같은 백그라운드 로직은 Android 네이티브(Kotlin) 포그라운드 서비스 안에 둔다. Flutter 화면이 죽어도 동작해야 하기 때문이다. Flutter는 화면과 일부 서버 호출만 맡는다.
- Flutter 코드는 `lib/worker/`, `lib/manager/`, `lib/common/`으로 나눈다. 작업자 전용 서비스(워치 수신·분석기)는 관리자로 로그인하면 켜지 않는다. 상태 관리는 `ChangeNotifier` 싱글톤을 쓴다.
- 서버 API 응답은 `{success, message, data}` 형식으로 통일한다. `/api/worker/**`는 WORKER, `/api/manager/**`는 MANAGER만 호출할 수 있다.

## 진행 상황

- 현재 단계: **9단계(SOS) 완료(2026-11-12, PR #66, 공용 DB 통합 시험 통과). 다음은 10단계(워치 앱 수정).** 8단계(관리자 푸시, FCM)는 완료(2026-11-12, PR #61, 태그 `step-08`). 7단계는 완료(2026-11-11, 서버 PR #46·폰 PR #51, 태그 `step-07`). 공용 DB는 v8이다(2026-11-12 15:40 `main` `1f3efd4`의 `bootRunShared`로 V8 적용, V7은 같은 날 10:08). 7단계는 새 V 파일이 없었다. 7단계 시드(구역 3개·담당 구역·출생연도, PR #52의 UTC 시각 포함)는 2026-11-11 15:07 `main` `bc180c4`의 `bootRunShared`로 공용 DB에 적용했다(구역 3개·계정 10개 그대로). V6로 작업자 계정이 모두 다시 동의 상태가 됐으므로, 작업자는 최신 `main`의 APK를 깐 뒤 앱을 열어 다시 동의해야 수집·근무할 수 있다. 6단계 완료 기준은 2026-11-11 공용 DB에 Wi-Fi로 붙는 통합 시험도 통과했다(아래 PR #26·#27 재확인 항목). 7단계 완료 기준은 로컬 DB로 확인했고, 2026-11-11 `main` `a4ef43c`로 공용 DB 통합 시험도 통과했다(PR #46 리뷰의 구역 동시 추가 409·큰 `page` 400 포함, [step-plan.md](docs/step-plan.md) 7단계 "공용 DB 통합 시험"). 이 시험으로 공용 DB에 남은 '사용 안 함' 시험 구역(7번)은 근무 기록·담당 구역에서 쓰이지 않음을 확인하고 2026-11-11 17시에 지웠다(공용 DB 구역은 시드 3개만 남음). 8단계는 FCM을 네이티브로 받기로 정했고(2026-11-11, 아래 "확정된 설계 결정"), `users.fcm_token`·`alerts.sent_at`·`alerts.delivered_at`은 V7로 더했다. Firebase 프로젝트 `safe-shift-78307`을 만들어 `google-services.json`을 저장소에 넣었고, 서버용 서비스 계정 키는 저장소 밖 `safe_shift_secret/`에 둔다(2026-11-11, [docs/setup.md](docs/setup.md) 4절 "Firebase"). 4·5단계 남은 항목(4단계 워치 배터리 재시험·보관 기간 삭제 확인, 5단계 '다른 워치 경고' 시험)은 그대로 열려 있고, 끝나면 `step-04`, `step-05` 태그를 단다.
- 13단계 측정 사양 팀 결정(2026-11-13, 브랜치 `step/13-anomaly-models`, 문서만 변경): 시나리오를 "n 작업 · m 휴식" 현장으로 바꾸고 시간표(점심 근무 시작 + 4시간부터 1시간)를 정했다(작업·휴식 시간은 3차 결정으로 관리자가 날짜마다 입력). 판정은 회복 규칙(메인, 평소 대비 20%) + 마할라노비스(휴식 1회 단위, 특징 3개 잔차) + 추세 규칙 + 상시 감시(최소 안전선·맥박 신호 소실, 점심에도)이고, Isolation Forest는 작업 중 1분 요약 감시(활동 등급별 3개, 혼자서는 알림 없음)로 옮겼다. 오전·오후 심박 차이(11-11 실측 +5~+10bpm)는 근무 시작 기준선 2분과 시간대 칸별 δ로 보정한다. 측정 품질은 상태 코드와 유효 IBI 70%로 보고 SQI는 기록만 한다. 판정 휴식이 2번 연속 보류되면 작업자에게 착용 안내, 3번째도 보류면 관리자에게 "측정 불량"을 표시한다(서버 상태 값이 필요해 서버·관리자 화면 작업). 원시 PPG 링 버퍼는 2차로 미뤘고 맥박 소실은 새 사유 코드 없이 `VITAL_ANOMALY`의 판정 근거로 구분한다. 원시 데이터 보관은 3일로 줄인다(동의서·재동의 11-16). 상세는 [측정 사양 페이지](https://claude.ai/artifact/7tdSn5zXSHn5swzZbojbjr) v4, [분석설계_결정사항.md](docs/분석관련문서/분석설계_결정사항.md) 8-3, [step-plan.md](docs/step-plan.md) 13단계. 산출문서 DB 요구사항 분석서·테이블 명세서를 11-13판으로 고쳤고, 발표자료는 다음 판에 고친다([산출문서 README](docs/산출문서/README.md)). 11-17 이후 수집 방식(압축 근무 세션)은 아직 정하지 않았다. 같은 날 추가 결정(PR 2차): 워치는 근무 시작 때 하루 시간표를 받아 자기 시계로 모드를 바꾼다(10단계에 포함, 워치↔폰 메시지 변경). 점심에는 워치를 벗어도 되고 점심 끝에도 벗고 있으면 미착용 알림. 연속 품질 보류는 새 사유 코드 `MEASUREMENT_POOR`(경고, 서버 enum·관리자 화면). 휴게 버튼을 없애고 폰이 시간표대로 BREAK를 보고. 시작 기준선 2분은 근무 시작을 누른 직후. 3차 결정: 작업 n·휴식 m을 관리자가 날짜마다 입력(서버 `work_schedules` 테이블과 관리자·작업자 API, 13단계, ⚠️ 서버 DB·API·관리자 화면 변경), 측정 불량은 품질 보류만 세고 다음 판정 휴식 통과나 다시 착용 1분으로 닫음, 점심 끝 5분 유예, 점심 중 충전 허용(연결 끊김·배터리도 점심 끝까지 미룸), 11-17부터 "매일 한 세션"(압축 근무)으로 수집. 4차: n은 2시간 미만(최대 1시간 45분), 근무 종료까지 n·m 반복, 야간(자정 넘김) 근무는 다루지 않음. 5차: 근무 시간표는 구역별(`work_schedules.zone_id`, 없으면 전체 값).
- 9단계 SOS(2026-11-12, 브랜치 `step/09-sos`, 담당: 허재석): 팀 결정 4가지(작업자 취소 허용·취소하면 바로 닫힘, 취소하지 않은 SOS는 관리자 대응 완료로만 닫힘, SMS 대체 발송 없음, 위치는 위도·경도만)는 [step-plan.md](docs/step-plan.md) 9단계에 있다. 서버 V8(`alerts.latitude`·`longitude`·`cancelled_at`, 상태 `CANCELLED`), 상태 보고의 취소 표시 `sosCancelled`, `PUT /api/worker/sos/location`, 하트비트 응답의 `sos`, SOS 확인·해제(작업자 폰)·취소(관리자 전원) FCM을 만들었다. 폰은 하단 가운데 3초 길게 누르기 SOS 버튼, 네이티브 `StatusEngine`의 SOS 열기·취소·서버 상태 반영(`status.db`의 `sos_state`), `LocationManager` 위치(geolocator 대신), 관리자 화면의 작업자 취소·위치를 만들었다. 작업자 SM-S926N·관리자 에뮬레이터로 완료 기준 3개를 확인했다(SOS 누름 → 관리자 진동 7회 중앙값 1,065ms·최댓값 1,803ms, Wi-Fi 복구 1.9초 뒤 전송). 시험 중 SOS 위치가 0.1초 뒤에 오면 서버 푸시 발송 기록이 위치를 빈 값으로 덮어쓰는 경합을 찾아 `Alert`에 `@DynamicUpdate`를 붙였다([troubleshooting.md](docs/troubleshooting.md) "9단계"). 이 PC는 2026-11-12부터 스마트 앱 컨트롤이 `flutter test`를 막아 Dart 테스트는 다른 PC에서 돌린다(PR #66은 리뷰어 macOS에서 통과). PR #66 리뷰로 취소가 대응 완료에 진 경우의 폰 기록과 '찾는 중'에 멈춘 위치를 고쳤다. 같은 날 15:40 공용 DB에 V8을 적용했으므로 옛 코드 서버는 `CANCELLED` 알림을 읽을 때 오류가 난다. 모두 `main`을 받는다. 공용 DB 통합 시험(실제 관리자 폰 SM-S931N)도 통과했다(SOS 누름 → 관리자 폰 진동 5회 1,094~1,173ms). **관리자 폰이 무음 모드면 SOS도 진동하지 않는다**(운영 규칙: 관리자 폰은 소리나 진동 모드로 둔다, [step-plan.md](docs/step-plan.md) 9단계).
- 8단계 관리자 푸시(2026-11-11~12, 브랜치 `step/08-push`, 담당: 허재석): 서버 V7(`users.fcm_token`, `alerts.sent_at`·`delivered_at`)과 firebase-admin 9.11.0으로 새 알림을 커밋 뒤 모든 관리자 토큰에 고우선 데이터 메시지로 보낸다(`FIREBASE_CREDENTIALS`가 없으면 푸시만 꺼짐). 폰은 `firebase_messaging` 플러그인 없이 네이티브 `SafeShiftMessagingService`로 받아 일반·긴급 채널로 알림을 띄우고 받은 시각을 보고한다. 관리자 화면은 푸시로 바로 새로고침하고 주기 조회는 60초로 늘렸다. 작업자 SM-S926N·Watch6, 관리자 에뮬레이터로 완료 기준 3개를 확인했다(서버 수신 → 관리자 진동 20회 중앙값 972ms·최댓값 1,500ms, [step-plan.md](docs/step-plan.md) 8단계 메모). 밤새 둔 에뮬레이터의 FCM 연결이 겉으로만 살아 알림이 41초 늦었던 일과 Android 알림 쿨다운(연달아 온 알림의 진동이 빠짐)은 [troubleshooting.md](docs/troubleshooting.md) "8단계"와 남은 한계에 있다. 같은 날 공용 DB(V7) 통합 시험을 실제 관리자 폰 SM-S931N으로 통과했다(작업자 상태 변경 → 관리자 폰 진동 1.23~1.57초, 앱 종료·화면 꺼짐, 로그인 화면에서 알림 누르기). 알림 표시 뒤 진동까지 약 0.71초는 실기기도 같았다. **갤럭시 워치가 연결된 삼성 관리자 폰은 워치 설정의 '두 기기 함께 알림 받기'를 켜야 폰이 진동한다**(운영 규칙, [step-plan.md](docs/step-plan.md) 8단계).
- DB 시각 기준(2026-11-11, PR #52 합침): 서버(Hibernate)는 `Instant`를 `DATETIME`에 UTC로 쓰고 SQL `NOW()`는 한국 시간이라 섞일 수 있음을 로컬 DB로 확인했다. "DB 시각은 UTC"로 정해 시드의 `NOW(3)`를 `UTC_TIMESTAMP(3)`로 바꾸고, 직접 조회·SQL 집계 방법을 [guide.md](docs/guide.md) "DB 시각은 UTC다"에 적었다. 서버 코드와 스키마는 그대로다. 2026-11-11 15:07 공용 DB에 적용했다.
- 7단계 완료(2026-11-11, 서버 PR #46·폰 PR #51 합침, 태그 `step-07`, 담당: 허재석): 서버는 스키마 변경 없이 V5·V6 열을 쓰는 API(작업자 하트비트 배터리·`consentAgreed`, 근무 시작 403 `CONSENT_REQUIRED`, `workEvent`·`zoneId`로 `work_shifts`, 관리자 현황·작업자·알림 처리·근무 기록·구역·담당 구역, 형식은 [guide.md](docs/guide.md) "서버 API")를 만들었다. 폰은 관리자 화면 탭 5개(UI는 기능 확인용, 프론트 담당이 다시 그림, `lib/manager/`), 근무 시작 설문(`daily_surveys`)·반응 검사(`pvt_results`), 네이티브 보고 확장과 다시 동의 처리(하트비트 응답으로 저장 멈춤·알림, 403이면 근무 전으로 되돌림), 나이 표시(작업자 계정 메뉴, 관리자 작업자 목록·상세)를 만들었다. SM-S926N·Galaxy Watch6·에뮬레이터 관리자로 완료 기준 13개를 확인했다([step-plan.md](docs/step-plan.md) 7단계 메모, [troubleshooting.md](docs/troubleshooting.md) "7단계"). 무선 디버깅이 다시 붙으면 `adb reverse`가 풀려 앱이 서버에 못 붙는다. 근무 중 동의가 풀릴 때의 연결 끊김 알림은 그대로 두고, 관리자 나이 표시는 동의서를 고치지 않고 이대로 보이기로 했다(2026-11-11 팀 결정, PR #51 리뷰). 시안 v6와 다르던 근무 시작 워치 조건, 현황 요약 구성, 대응 완료 메모 필수는 시안대로 바꿨다(2026-11-11 팀 결정, PR #56).
- PR #26·#27 실기기 재확인(2026-11-11, `main` `cbc5aaf`, 폰 SM-S931N, 워치 Galaxy Watch6, 로컬 DB V6 + `adb reverse`): 로컬 DB에 V6가 적용된 뒤 다시 동의하면 수집이 이어졌다. 수집 중 앱을 덮어 설치해도 CSV에 두 번 저장된 행·IBI가 없었다(20,750행, 꺼진 동안 밀린 16행은 한 번씩만 저장). 재부팅 뒤 작업자 상태는 앱을 열지 않아도 수신이 다시 켜졌고, 로그아웃 상태는 켜지지 않았다. 이 폰은 잠금 해제 뒤 `BOOT_COMPLETED`가 오기까지 35~40초 걸려 재부팅 직후 약 1분 수신이 빈다. 상세는 [step-plan.md](docs/step-plan.md) 3단계 "재부팅 실기기 확인"과 4단계 "재설치 실기기 확인". 같은 날 6단계 완료 기준을 공용 DB(v6, `bootRunShared`)에 Wi-Fi로 붙은 APK로 다시 보고 모두 통과했다(근무·휴게 단계, 미착용 알림, Wi-Fi 끊김 중 4번 변경 뒤 순서대로 반영·5분 억제·중복 없음, 앱 화면 닫힘, 근무 종료 뒤 수신 멈춤). 폰 시계가 PC보다 2.28초 빨라 알림의 `occurred_at`이 `received_at`보다 늦게 찍혔으니 통보 지연은 시계 차이를 보정해 잰다. 상세는 [step-plan.md](docs/step-plan.md) 6단계 "공용 DB 통합 시험".
- 7단계 전 결정과 V6(2026-11-10, PR #41, 공용 DB 적용 18:44): safe-shift-v5 시안을 최신 시안으로 두고 계획과의 차이를 정했다(PVT-B 추가, 관리자 CSV 저장, 관리자 담당 구역, 구역 한 단계, 설문 값은 시안대로). V6로 `alerts.resolution_note`(처리 메모)·`resolution_result`(처리 결과), `worker_status.watch_battery`·`watch_charging`·`watch_battery_at`(하트비트로 받는 워치 배터리)·`watch_last_received_at`(폰이 워치 데이터를 마지막으로 받은 시각), `users.managed_zone_id`(관리자 담당 구역)·`birth_year`(13단계에서 앞당김)를 더했다(열만, 쓰고 읽는 코드는 7단계). 동의서에 근무 기록·근무 시작 설문·반응 검사·워치 배터리·출생연도·관리자 처리 기록과 CSV 저장을 넣고, V6가 작업자 계정의 `consent_agreed`를 거짓으로 돌린다. 공용 DB에 V6를 적용하면서(`main` `66e26c6`) 작업자 5명이 모두 다시 동의 상태가 됐다. 미커밋 시안 `safe-shift-v4.html`이 `bootRunShared`를 막아 지웠다. 산출문서 두 개(HTML·PDF, 테이블 명세서 Word판 포함)를 V6와 반응 검사에 맞춰 고쳤다. 앱을 다시 열기 전에는 폰 네이티브가 앞 동의 값으로 수집을 이어 가는 틈이 있다([guide.md](docs/guide.md) "결정이 필요한 점").
- 4단계 8시간 수집·워치 배터리 시험(2026-11-10, PR #42, 시험: 안세연): SM-S931N·Galaxy Watch6, 측정 105초 / 휴식 15초로 10:30~17:26(워치 배터리 0%까지 6시간 56분) 수집했다. 폰 DB는 92.7MB(시간당 약 13.4MB, 112만 행) 늘었고 30초 넘게 빈 구간이 없었다. 보관 기간은 코드와 동의서대로 7일이며 근무 중 수집 기준 약 750MB다. **워치 배터리는 시간당 14.1%로 완충 시 약 7.1시간이라 8시간을 못 버텼다**(시작 직후 80분을 빼도 약 8.0시간). 측정·휴식 비율과 전송 묶음 크기를 조정한 뒤 다시 재므로 step-plan 4단계 배터리 기준은 열어 뒀다. `hr_device`의 약 26%가 상태 -10이었으니 13단계에서 쓸 수 있는 HR이 그만큼 줄어든다. 다시 잴 때는 화면 사용과 활동을 구간별로 적는다. 결과는 [결과 문서](<docs/분석관련문서/8시간수집시험_결과(1110).pdf>)와 [step-plan.md](docs/step-plan.md) 4단계 완료 기준에 있다.
- 근무 이력·구역·근무 시작 설문 설계(2026-11-10, PR #39, V5, 공용 DB 적용 17:11): 서버에 `zones`, `work_shifts`와 `worker_status.shift_id`를 더했다(테이블·열만, 쓰고 읽는 코드는 7단계). 폰 `status.db`에 `daily_surveys`를 7단계에 만든다. 규칙은 [guide.md](docs/guide.md) "근무 이력 규칙"·"근무 시작 설문". 로컬 DB로 "옛 코드 → V5 → 옛 코드 → 새 코드"를 확인했다(옛 코드는 V5 DB에서 경고만 내고 켜짐). 산출문서 두 개는 6단계 V4 실제 내용과 함께 고쳤고, 테이블 명세서 Word판은 LibreOffice로 다시 변환해야 한다. 동의서에 근무 이력·설문을 넣는 일은 7단계에 남았다. 합친 뒤 `main` `8fc9a44`의 `bootRunShared`로 공용 DB에 V5를 적용했다(`zones`, `work_shifts`, `worker_status.shift_id`, 계정 10개 그대로). 모두 `main`을 받는다.
- 6단계 완료(2026-11-10, PR #37, 태그 `step-06`, 담당: 허재석): 서버 V4(`worker_status`, `alerts`)와 상태·근무 단계·하트비트 API, 폰 네이티브 `StatusEngine`(사유 3개 판정, `status.db`의 `active_reasons`·`work_events`·`outbox`, 1분 하트비트), '내 상태' 근무 카드, 디버그 메뉴 '상태 엔진 디버그'를 만들었다. SM-S926N·Galaxy Watch6로 완료 기준 10개를 확인했다([step-plan.md](docs/step-plan.md) 6단계 메모). 비행기 모드 시험에서 복구 뒤 보고가 늦게 가는 문제를 찾아 통신이 돌아오면 바로 보내도록 고쳤다([troubleshooting.md](docs/troubleshooting.md) "6단계: 상태 엔진"). 리뷰에서 근무 종료 뒤 배터리 사유가 남는 문제와 계정 전환 때 앞 계정 보고가 지워지는 문제를 찾아 고쳤다. 합친 뒤 공용 DB에 V4가 적용됐다.
- 5단계 새 코드 재확인(2026-11-10): "다시 켜면 연동 화면 없이 수신"과 "동의하지 않으면 수신하지 않음"을 새 APK로 다시 보고 통과했다([step-plan.md](docs/step-plan.md) 5단계 점검 메모).
- 4단계 '내 기록'·'수집 기록'(2026-11-10, 브랜치 `step/04-records-labels`, 담당: 허재석): '내 기록' 탭에 오늘 HR·피부 온도 1분 평균 그래프를, 계정 메뉴에 '수집 기록'(활동 블록·메모·손목)을 만들고 라벨을 CSV `label_block` 등 열로 합쳤다. 블록 이름은 분석 설정(`Analysis/resilience/config.py`)과 맞추려고 기존 앱 이름을 그대로 쓴다([step-plan.md](docs/step-plan.md) 4단계 메모). 같은 날 SM-S926N·Galaxy Watch6로 '내 기록' HR 추이와 CSV `label_block`·메모·손목을 확인했다. 실기기에서 메모 창 오류 화면과, 미착용 중 피부 온도가 그래프에 그려지는 문제를 찾아 고쳤다([troubleshooting.md](docs/troubleshooting.md) "4단계: 폰 DB(2차)"). CSV를 `Analysis/` 로더로 읽는 것(이 PC는 스마트 앱 컨트롤 때문에 Docker에서)과 공용 DB `worker01` 로그인도 확인했다. **이 공용 DB 시험 때 V2가 공용 DB에 처음 적용됐으므로, 공용 서버는 최신 `main`에서만 켠다.** PR #33은 팀원이 먼저 합쳐, 온도 그래프 수정과 이 기록은 `fix/step4-trend-offwrist`로 따로 올린다. 4단계에서 남은 것은 8시간 수집(DB 크기·워치 배터리, 다른 팀원. 2026-11-10 PR #42에서 DB 크기는 끝났고 워치 배터리는 재시험이 남음), 보관 기간 7일 삭제 확인(11-12 이후)이다. DB 암호화는 SQLCipher로 확정했고(2026-11-10), 구현 시점(14단계 계획, 13단계 데이터 수집 전으로 당길지)과 세부 처리는 아직 정하지 않았다([guide.md](docs/guide.md) "결정이 필요한 점"). 5단계 '다른 워치 경고' 시험은 워치를 한 대 더 구할 때까지 미룬다.
- 서버 열 이름 변경(2026-11-10, 브랜치 `server/rename-id-columns`, V3): `users.id` → `user_id`, `users.employee_no` → `emp_no`, `refresh_tokens.id` → `token_id`. 아직 만들지 않은 6단계 테이블은 `alerts.id` → `alert_id`, `alerts.status` → `alert_status`, `worker_status.status` → `worker_status`로 만든다. API 응답 이름은 그대로다. V3가 적용된 DB에 옛 코드로 서버를 켜면 막히므로 합친 뒤 모두 `main`을 받는다([troubleshooting.md](docs/troubleshooting.md) "열 이름 변경(V3)"). 산출문서 두 개도 11-10판으로 고쳤다.
- 5단계 첫 로그인·워치 등록(2026-11-09, 합치기 전): 서버 V2로 `users`에 `must_change_password`(기본 참), `consent_agreed`, `consent_agreed_at`, `watch_node_id`를 더했다(PK 이름은 2026-11-10 V3에서 `user_id`로 바꿈). 폰은 로그인 뒤 비밀번호 변경 → 수집 동의 → 워치 등록 순서로 보내고(관리자는 비밀번호만), 네이티브는 지금 로그인한 작업자 계정이 동의했고 등록 워치가 보낸 데이터만 저장·ACK한다(`WorkerSession.kt`, 새 `main`으로 옮기며 네이티브 세션 확인을 더함). 연결 끊김 표시는 20초다. 동의서 본문은 `phone/assets/consent/collection_consent.txt`이고 2026-11-10 V6 내용으로 확정했다. 2026-11-10 팀 피드백으로 보유·이용 기간(폰 측정값 원본 7일, 요약·기준선은 철회·앱 삭제·과제 종료 때, 서버 계정·상태·알림 기록은 과제 종료 때 삭제)과 서버로 보내는 정보(민감정보로 다룸)를 넣었고, 화면 시안의 동의 문구는 아직 예전 것이다. 다른 워치 경고는 워치가 한 대 더 있어야 시험할 수 있다. V2와 시드 변경이 있으므로 합치기 전 팀에 알리고, 합친 뒤 모두 `main`을 받고 서버를 켠다.
- 0~4단계 점검 뒤 실기기 재확인(2026-11-09, `main` `f4fcbaf`, 폰 SM-S931N, 워치 SM-R945N, PR #25 댓글): 예전 세션 이전, 자동 로그인 5회(`TotalTime` 중앙값 647ms, 5초 제한 문제는 재현 안 됨), 403, 로그아웃·재로그인(로컬 DB), 워치 연결 판정 3가지, 테스트 메시지 왕복이 모두 통과했다. 왕복 시간은 1단계 기록보다 2~3배 길었다(`tracking` 중앙값 239ms, 기기 조합 다름). 최근 앱 목록에서 밀어 닫은 뒤에도 수집이 이어지는 것도 같은 날 실기기로 확인했다(4단계 완료 기준). 이때 실기기로 보지 않았던 PR #25~#27 이후 동작(재부팅 뒤 수신 조건, 앱 재설치 뒤 청크 중복 없음), 공용 DB 로그인, Wi-Fi 통합 시험은 모두 확인했다(공용 DB 로그인 2026-11-10, 나머지 2026-11-11, 위 PR #26·#27 재확인 항목). 6단계 전에 학교 서버 사용 가능 여부를 문의한다. 산출문서 테이블 명세서의 다음 판에 refresh 토큰 유예(30분)를 반영한다.
- 회복탄력성 수집 1일차(2026-11-09, 브랜치 `analysis/resilience-script`): D1_1을 3명이 수집했다(P1 재측정, 라벨 보정 2건). 10개 층 왕복 부하가 무거워 오후 세트는 취소했고, 11-09는 시범(D0)으로 돌렸다. 11-10부터 사람별 부하(3일 고정)로 새 1일차를 시작하고, 본 수집 3일 뒤에도 13단계 전까지 매일 한 세트를 계속 모은다([수집계획](docs/분석관련문서/수집계획.md)). 13-A를 직업군 기준선으로 바꿨다(위 "고정 임계치를 쓰지 않는다"). 분석 쪽 문제 기록은 [Analysis/troubleshooting/](Analysis/troubleshooting/README.md).
- 회복탄력성 수집 방식 개정(2026-11-11, 브랜치 `analysis/resilience-script`, PR #47): 근육통으로 박스를 들고 내려오는 게 위험하고 내려오는 동안 회복이 섞여, 표준 세트를 "오르기만 → 도착 층 계단에 걸터앉아 회복 5분 → 엘리베이터"로 바꿨다(오후 리허설로 확인). 11-12를 모두의 새 1일차로 하고 3일차(연속 3세트)는 11-16으로 미뤘다. 11-09~11-11 세트는 시범(config days D0·T1·T2·R1)이다. 층수 P1 10, P2·P3·P4 5. 출발 심박은 멈춘 뒤 워치 HR이 늦으면 IBI로 잡고, 1분 → 3분 심박 하강을 보조 지표로 같이 기록한다([수집계획](docs/분석관련문서/수집계획.md)).
- 4단계 점검(2026-11-09, PR #27): 워치 청크는 번호를 `received_chunks`에 측정값과 같은 트랜잭션으로 남겨 앱이 다시 켜진 뒤의 재전송도 두 번 저장하지 않고, 저장에 성공한 청크만 ACK한다(`ChunkIntake.kt`). 두 번 저장되면 CSV의 IBI 목록이 두 배가 됐다. 4단계 완료 기준 "강제 종료"는 "최근 앱 목록에서 밀어 닫기"로 고쳤다(설정의 강제 중지는 Android가 서비스까지 멈춤). DB 암호화는 13단계 분석용 실험 데이터를 모으기 전에 정한다.
- 3단계 점검(2026-11-09, PR #26): 재부팅·업데이트 뒤 수신 서비스는 "작업자로 켠 표시"와 함께 네이티브 작업자 세션이 남아 있을 때만 다시 켠다. 로그아웃·관리자 상태에서도 받은 값을 저장하는 문제는 5단계에서 작업자 세션·동의·등록 워치 조건으로 막고, 청크 중복 저장은 4단계 점검에서 고쳤다([step-plan.md](docs/step-plan.md) 3단계 "점검 메모"). 시험 폰은 한 사람이 자기 작업자 계정으로만 쓴다.
- 0~2단계 점검(2026-11-09, PR #19~#25): 반복된 문제와 남은 문제를 단계별로 되짚었다. 폰·워치 빌드는 JDK 21이 아니면 멈추고(PR #19), 서버 기본 포트와 폰 앱 기본 주소를 `localhost:8081` + `adb reverse`로 통일했다(PR #20). 1단계 테스트 메시지도 직접 연결된 워치에만 보낸다(PR #21). 2단계 문서를 지금 코드에 맞췄다(PR #22). 6단계 전에 로그인 세션을 네이티브로 옮겨, Flutter와 네이티브 서비스가 refresh 토큰을 따로 써서 로그아웃되는 일을 막았다(PR #23, 예전 설치본의 세션은 자동으로 옮김). 0~2단계 실기기 재확인(`adb reverse` 로그인, 연결 판정·테스트 왕복, 2단계 완료 기준, 네이티브 세션)은 나중에 한 번에 한다. 갱신 응답이 폰에 못 가면 로그아웃되던 문제는 서버가 쓴 refresh 토큰을 30분 더 받아 주도록 해 막았다(PR #24, `JWT_REFRESH_GRACE`, DB 구조 변경 없음). 통합 시험(6단계부터)은 팀원 PC 한 대의 `bootRunShared` 공용 서버에 폰들이 같은 Wi-Fi로 붙는 방식으로 정했고(PR #25), 공용 서버는 `.env.shared`의 `JWT_SECRET` 없이는 켜지지 않는다([docs/setup.md](docs/setup.md) "같은 Wi-Fi로 공용 서버에 붙기"). 6단계 전에 학교 서버를 쓸 수 있는지 문의하고, 최종 시연 방식(학교·클라우드 배포와 그때의 Flyway 시드 기록 처리)은 13단계 무렵에 정한다. 시드가 바꾼 비밀번호를 덮어쓰는 문제는 5단계 시드가 이미 있는 계정의 비밀번호를 고치지 않도록 해 풀었다.
- 공용 DB 보호(2026-11-09, PR #18): DB 문제의 원인이 모두 최신 `main`이 아닌 코드로 공용 DB에 서버를 켜는 것이어서, 로컬 MySQL을 공용 DB와 같은 8.0으로 맞추고 평소 개발은 로컬 DB로 한다. 공용 DB 값은 `server/.env.shared`로 옮기고 `gradlew bootRunShared`로만 켠다([server/README.md](server/README.md)). 5단계 PR #17은 닫아 두었고, 새 `main` 위로 옮겨 로컬 DB로 다시 시험해 올린다.
- EDA 제외(2026-11-09): 분석 범위에서 EDA를 뺀 결정([분석설계_결정사항](docs/분석관련문서/분석설계_결정사항.md))에 맞춰 운영 일정에서 `eda`를 빼고, 작업자 '내 상태'의 EDA 카드를 IBI 카드(마지막 유효 박동 간격, ms)로 바꿨다. IBI 유효 기준은 분석 파트와 같이 status 0, 300~2000ms다. 워치 앱은 바꾸지 않았다(`watch_info`의 `eda`는 계속 오지만 폰이 쓰지 않는다).
- 4단계 저장·CSV(2026-11-09): 폰이 받은 값을 ACK 전에 `vitals.db`의 `raw_samples`에 저장하고(`VitalsStore.kt`), 작업자 계정 메뉴 'CSV 내보내기'에서 날짜를 골라 `Download/`에 기존 Galaxy 형식 CSV로 저장한다(`CsvExport.kt`). SM-S926N에서 8분치 약 2만 줄 저장을 확인했다. 보관 기간은 임시 7일이고, DB 암호화·수집 기록 화면·'내 기록' 그래프·8시간 시험이 남았다. 로그아웃·미동의 상태의 저장은 5단계에서 막았다.
- DB 단순화(2026-11-06, PR #9): 공용 DB를 비우고 V1을 `users`, `refresh_tokens`만 만들도록 다시 썼다(이번 한 번만 적용된 V1을 고친 예외). `/api/me`에서 구역을, 작업자 화면에서 '건강 체크' 탭을 뺐다. 공용 DB 초기화와 새 V1 적용을 마쳤다(2026-11-06 11:15). 팀원은 `main`을 받은 뒤 서버를 켜고, 로컬 MySQL을 쓰던 팀원은 [troubleshooting.md](docs/troubleshooting.md) "DB 단순화"대로 로컬 DB를 지운다. 새 APK 설치 후 다시 로그인해야 한다. 재시험을 마쳤다(2026-11-06, 폰 SM-S926N, 워치 SM-R935N 0.1.13): 2단계 완료 기준 5개와 3단계 HR·피부 온도·배터리·착용 표시를 실기기에서 확인했다.
- 상태 2단계와 컬럼 정리(2026-11-06, 문서만 변경): 작업자 상태를 정상·경고 2단계로 바꾸고, 새 사유가 열릴 때마다 알림을 만든다. 설계안 컬럼 중 `users`의 로그인 잠금·동의서 버전·철회 시각·워치 모델/앱 버전/등록 시각, `alerts`의 `level`, 폰 `active_reasons.level`을 뺐고 `users.consent_agreed`를 더했다. `alerts.received_at`은 통보 지연을 구간별로 나눠 보려고 남긴다. 로그인 실패 잠금 대신 요청 횟수 제한도 두지 않는다. 같은 사유는 5분 안에 다시 알리지 않는다(SOS·낙상 제외). 모두 아직 만들지 않은 단계(5·6단계 이후)의 컬럼이라 코드와 공용 DB는 바뀌지 않았고 1~3단계 재시험은 필요 없다. PK·FK 이름 통일(`users.id` → `user_id`)은 2026-11-09 취소했다(V2 적용 뒤 예전 코드 서버가 공용 DB에 실패 기록을 남기는 것을 재현, docs/guide.md "서버 DB").
- 3단계 완료(2026-11-06, PR #7, 태그 `step-03`, 담당: 허재석): 워치 청크 수신·ACK, 포그라운드 서비스·부팅 리시버, 작업자 '내 상태' 카드 4개(HR, 피부 온도, EDA, SpO2)와 워치 배터리·착용 표시를 만들었다. 값은 메모리에만 둔다. 폰 SM-S926N과 워치 SM-R935N(워치 앱 0.1.13)에서 완료 기준 6개를 확인했다. EDA 지원 여부를 알리려고 워치 앱을 고쳤다(`watch_info`의 `eda`). 로그아웃 뒤에도 리스너가 워치 청크를 받아 ACK하므로 4단계에서 정리한다.
- 2단계 완료(2026-11-05, PR #3, 태그 `step-02`, 담당: 허재석): 서버 로그인·JWT 역할 권한·Flyway 스키마와 폰 로그인·자동 로그인·역할별 탭을 만들었다. 1단계를 합친 상태로 폰 SM-S926N과 워치 SM-R935N에서 완료 기준 5개를 확인했다.
- 1단계 완료(2026-11-05, PR #2, 태그 `step-01`, 담당: 허재석): 폰 SM-S926N과 워치 SM-R935N에서 연결 판정(REACHABLE·NOT_RESPONDING·NOT_PAIRED)과 테스트 메시지 왕복을 확인했다. 측정이 켜져 있으면 왕복 중앙값 70~90ms, 꺼져 있으면 매니페스트 리스너가 받아 370~715ms다. 측정값은 [step-plan.md](docs/step-plan.md) 1단계에 있다.
- 0단계 완료(2026-11-05, PR #1, 태그 `step-00`): 폰·워치·서버 프로젝트가 빌드되고 서버 `/api/health`가 로컬 MySQL로 200을 돌려준다. 워치는 SM-R935N에서 측정 서비스와 PPG·ACC·HR 수신을, 폰은 SM-S926N에서 실행을 확인했다. 팀원 간 APK 덮어 설치는 폰·워치 모두 양방향으로 통과했다(인증서 SHA-256 일치).
- 단계마다 `step/NN-이름` 브랜치(예: `step/03-vitals`)에서 작업하고, 완료 기준을 통과하면 `main`에 합친 뒤 `step-NN` 태그를 단다.

### 확인이 필요한 점

2026-11-04에 `bio_data/`의 Watch6·Watch7 CSV와 기술 검토로 남긴 항목이다. 확인되면 체크하고 결과를 아래 "Sensor SDK 참고 사항"이나 `docs/`에 반영한다.

- [x] **Watch8에서도 `green_status` -1 문제가 사라졌는지:** 사라지지 않았다. 11-06은 전부 0, 11-09는 측정 시작부터 -1(재부팅 뒤 정상). 결과는 아래 "Sensor SDK 참고 사항"에 있다.
- [x] **EDA가 수집되지 않는 이유(SM-R935N은 해결):** 2026-11-06 SM-R935N의 지원 트래커 목록에 `EDA_CONTINUOUS`가 없었고 SDK가 `not Supported on this device`로 거절했다. 이 기종은 EDA를 측정할 수 없다. 2026-11-09 EDA를 범위에서 빼서 더 확인하지 않는다. 다른 기종은 아래 내용으로 확인한다. Watch6·Watch7 CSV 세 개 모두 `eda[uS]` 값이 한 건도 없다. 기종이 EDA를 지원하지 않는지, 워치 앱 설정이나 스케줄 문제인지 확인한다. 기존 워치 코드 주석에는 2026-09-18 실기기에서 `EDA_CONTINUOUS`가 지원 목록에 있었다고 적혀 있지만 기종이 없다. EDA가 Watch8 이후만 지원된다면 "Watch8은 EDA는 되지만 PPG가 안 되고, Watch6·7은 반대"일 수 있어, Watch8 재확인 때 함께 본다. EDA는 앱에 보여 줄 신호 4종 중 하나라 결과에 따라 요구사항을 조정해야 할 수 있다.
- [ ] **폰 계산 HR1(`hr_raw`)이 드물게 나오는 이유:** 전송 주기 8초마다 나와야 하는데 간격 중앙값이 8~40초였고, 11-03 Watch6 파일은 PPG 약 7만 행에 HR1이 59건뿐이다. 13단계에서 HR1을 쓸지 정하기 전에 원인(추정기 조건, 전송 묶음 등)을 확인한다.
- [x] **워치 배터리가 8시간을 버티는지:** 버티지 못한다. 2026-11-10 4단계 8시간 수집(PR #42, Watch6, 측정 105초 / 휴식 15초)에서 시간당 14.1%, 완충 시 약 7.1시간이었다(시작 직후 80분을 빼면 약 8.0시간). 처음 기준은 Watch6(11-03) 측정 중 73분 동안 84%→70%(시간당 약 11.5%, 완충 시 약 8.7시간)였다. SpO2·알림 화면·진동을 넣기 전 수치다. 측정·휴식 비율과 전송 묶음 크기를 조정한 뒤 다시 재는 일은 [step-plan.md](docs/step-plan.md) 4단계 완료 기준에 남아 있다.
- [x] **워치에서 매니페스트 등록 `WearableListenerService`가 동작하는지:** 동작한다(2026-11-05, SM-R935N). 결과는 아래 "워치·폰 통신 규칙"에 있다.

## 산출문서와 화면 시안

- 기획서, 요구사항 정의서, DB 요구사항 분석서, 테이블 명세서와 화면 시안의 최신본은 [docs/산출문서/](docs/산출문서/README.md)에 둔다(2026-11-06). 설계를 바꾸면 같은 PR에서 이 폴더의 해당 문서를 고치거나, 고칠 문서를 PR에 적는다. 다른 위치에 산출문서를 따로 두지 않는다.
- 화면 시안: `docs/산출문서/safe-shift-v6.html`(작업자·관리자 화면, 2026-11-11 최신). 문서에서 "safe-shift"는 이 시안을 뜻한다. 시안은 예시 화면이라 계획과 다른 곳은 계획을 따른다. 다르게 구현하는 점은 [산출문서 README](docs/산출문서/README.md) "시안과 다르게 구현하는 점"에 있다. 예전 시안(`safe-shift-v3-2.html`~`v5`)은 git 기록에만 남긴다.

## 기존 앱(참고용, 저장소 밖)

새 앱은 기존 P-Safety 앱에서 필요한 파일만 단계마다 복사해 온다. 기존 앱, 화면 시안, Samsung SDK는 팀원이 각자 사본을 가지고 있고 저장소에는 없다. 아래 경로는 저장소와 같은 상위 폴더에 두는 배치(`Project_3/app`, `Project_3/1.4.1`, `Project_3/signing`, `Project_3/docs`, `Project_3/safe_shift`) 기준이다. `1.4.1/`과 `signing/`은 빌드가 직접 참조하므로 모든 팀원이 이 배치를 지킨다. 팀원 중 Windows 사용자가 있으므로 명령을 안내할 때는 macOS와 Windows(PowerShell)용을 함께 적는다. 위치가 다르면 Claude에게 실제 경로를 알려 준다. 기존 앱에는 서명 키와 API 키가 코드에 들어 있으므로 통째로 이 저장소에 올리지 않는다.

- 폰 앱: `../app/P-Safety-Solution-App/` (Flutter 0.1.71)
    - 워치 수신(네이티브): `android/app/src/main/java/com/lifecare/p_safety_solution/samsung/` — `SamsungManager.kt`, `SamsungConnectionService.kt`, `SamsungFullNativeWriter.kt`, `SamsungPpgHrEstimator.kt`, `SamsungHrvEstimator.kt`
    - 채널 등록: `android/app/src/main/java/com/lifecare/p_safety_solution/MainActivity.java`의 SAMSUNG 블록
    - Dart: `lib/services/` — `auth_service.dart`, `api_client.dart`, `samsung_watch_service.dart`, `measurement_db.dart`, `survey_service.dart` / `lib/screens/` — `login_screen.dart`, `splash_screen.dart`, `sos_screen.dart`, `pvt_screen.dart`
- 워치 앱: `../app/P-Safety-Solution-Watch-App/` (0.1.12)
    - `SamsungTrackingService.kt`(측정 포그라운드 서비스, 폰 메시지 리스너), `SamsungHealthSensorManager.kt`(SDK 트래커), `WatchDataRelay.kt`(메시지 경로 `/psafety/samsung/...`), `OffBodyMonitor.kt`(착용 판정), `TrackingPrefs.kt`
- Samsung Sensor SDK 원본: `../1.4.1/`. 재배포 조건을 확인하기 전에는 SDK 파일을 이 저장소에 올리지 않는다. 워치 빌드는 `../1.4.1/libs/samsung-health-sensor-api-1.4.1.aar`를 직접 참조한다.

## 워치·폰 통신 규칙

- 폰 앱과 워치 앱은 `applicationId`가 같고 같은 키로 서명해야 Wear OS Data Layer 메시지가 전달된다. 기존 팀이 Galaxy 워치 실기기에서 패키지명이 다르면 메시지가 전달되지 않는 것을 확인했다(폰 logcat에 "Failed to deliver message to AppKey").
- 서명 키는 팀 공용 `safeshift.jks`(alias `safeshift`) 하나다. 저장소 옆 `signing/` 폴더에 `key.properties`와 함께 두고, 저장소에 올리지 않고 팀 내부 채널로 공유한다. 설정 방법과 지문 확인은 [docs/setup.md](docs/setup.md)에 있다.
- 기존 폰 앱은 매니페스트에 등록한 `WearableListenerService`가 동작하지 않아 런타임 `MessageClient` 리스너를 쓴다. 워치 앱의 리스너는 측정 서비스가 돌 때만 등록된다.
- 워치에서는 매니페스트 등록 `WearableListenerService`가 동작한다(2026-11-05, SM-R935N). 측정을 끈 상태에서 화면이 켜져 있을 때·꺼져 있을 때 각각 10/10회 받았고, 앱 프로세스가 없을 때도 메시지가 프로세스를 띄웠다(첫 왕복 1,065ms, 이후 중앙값 약 400ms).
- 폰 블루투스를 꺼도 워치가 Wi-Fi에 있으면 `connectedNodes`에 남고 PING은 클라우드 경로로 넘어가 블루투스가 돌아온 뒤에야 답이 온다(2026-11-05). 그래서 연결 판정은 `isNearby`인 기기만 센다. 워치 Wi-Fi까지 꺼진 직후에는 목록에 남아도 전송이 `TARGET_NODE_NOT_CONNECTED`(4000)로 바로 실패한다.
- 폰의 Flutter↔네이티브 워치 채널은 MethodChannel `com.safeshift.app/watch` 하나로 두고, 단계마다 메서드를 추가한다(2026-11-05 결정). 생체 신호 최신값은 EventChannel `com.safeshift.app/watch/vitals` 하나로 보낸다(2026-11-06). 로그인 세션은 MethodChannel `com.safeshift.app/auth`로 따로 둔다(2026-11-09). 토큰 저장과 로그인·갱신·로그아웃은 네이티브 `AuthCore`(`AuthCore.kt`) 한 곳만 하고, Dart `AuthService`와 네이티브 서비스는 이것을 부른다. refresh 토큰은 한 번 쓰면 무효가 되므로 토큰을 따로 저장하거나 갱신하는 코드를 새로 만들지 않는다([phone/README.md](phone/README.md) "로그인"). 기존 앱의 `com.lifecare.p_safety_solution/samsung/...` 채널 이름은 쓰지 않는다. 메시지 경로(`/psafety/...`)는 기존 것을 그대로 쓴다.
- 기존 연결 판정은 10초마다 점검하고 20초 동안 데이터가 없으면 끊김이다. 측정 휴식 15초와 겹치므로 알림용 판정은 60초 유예를 둔다.

## Sensor SDK 참고 사항

- Sensor SDK는 에뮬레이터에서 동작하지 않는다. 실제 Galaxy Watch4 이상이 필요하고, 워치의 Health Platform에서 개발자 모드를 켜야 한다(Health Platform 버전 정보를 여러 번 탭).
- **`green_status` -1 문제는 간헐적으로 다시 나타난다.** 2026-11-09 회복탄력성 수집에서 Galaxy Watch8(RETT)이 측정 시작부터 -1이라 기준선 심박이 전부 무효였고, 워치 재부팅 뒤 정상이었다(11-06 리허설에서는 같은 워치가 전부 0). Watch8은 측정 전에 재부팅하고 첫 수집에서 `ppg_green_status` 분포를 확인한다([기록](Analysis/troubleshooting/2026-11-09_워치8_PPG_무효.md)). 2026-10-22 Galaxy Watch8(SM-L325N, Health Platform 1.7.00.05)에서는 `PPG_CONTINUOUS`의 `green_status`가 항상 -1("상위 우선순위 센서 동작 중")이고 Green 값이 0 근처 잡음, 삼성 HR도 대부분 -10이었다. 2026-10-30·11-03에 Galaxy Watch6 2대와 Watch7로 수집한 CSV에서는 PPG 행 전부(약 10만 행)가 status 0이고 측정 중 25Hz로 들어왔다. Watch8을 다시 쓸 때는 첫 수집에서 `ppg_green_status` 분포를 확인한다.
- **2026-10-30·11-03 수집(Watch6·Watch7)에서 확인한 사항:** EDA 값이 한 건도 없었다(기종 지원 여부 확인 필요). SpO2는 Watch7에서 11건 들어왔지만 값이 모두 0이고 status는 -4 또는 0이었다. 폰 계산 HR1(`hr_raw`)은 전송 주기 8초보다 드물게(간격 중앙값 8~40초) 나왔다. 삼성 HR은 약 1Hz이고, Watch6(11-03)는 74%가 status 1이었다.
- **피부 온도는 미착용 중에도 `temp_status` 0(유효)으로 들어온다**(2026-11-10, Galaxy Watch6). 워치를 벗어 둔 밤사이 15~21°C(주변 온도)가 시간당 30개 들어왔다. 착용 여부는 `wear` 행(착용 상태가 바뀔 때와 착용 중 약 1분마다)으로 판단하고, 온도 상태 코드만 보고 착용 중이라고 보지 않는다. HR은 미착용이면 -3이다.
- SDK 데이터 특이사항: 화면이 꺼져 있으면 데이터가 배치로 한꺼번에 들어온다. HR 배치에서는 IBI 전체가 첫 데이터 포인트에만 담긴다. `hr_status`가 1이면 성공, -2는 움직임, -3은 미착용, -8/-10은 신호 약함이다. 착용 중에도 유효·무효가 몇 초 단위로 섞여 들어오므로(2026-11-06 SM-R935N), 폰은 마지막 유효 값을 30초 유지하고 그동안 유효 값이 없을 때만 신호 약함으로 본다.
- **움직이는 동안 삼성 HR·IBI는 대부분 무효다**(2026-11-10 회복탄력성 수집, Watch8). 박스를 들고 계단을 뛰는 동안 원시 PPG는 25Hz로 빠짐없이 status 0이었지만, 삼성 HR은 57%가 −10(신호 약함)이고 남은 유효 값도 생리적으로 맞지 않게 평평했으며, IBI는 400개 전부 −1이었다. 걸어서 오를 때도 HR 유효 57%, IBI는 97%가 −1. 앉아서 쉬는 동안은 IBI 88~99% 유효. CSV 변환에서 사라지는 것은 없고, 무효는 워치 알고리즘의 판정이다. 그래서 회복 판정은 휴게 중 IBI로 하고, 13단계 최소 안전선(작업 중 심박 기준)은 유효 값이 적을 때 판정 보류로 두는 등 공백을 견디게 설계한다. 원시 PPG로 가속도 기반 움직임 잡음 제거를 시도할 수 있다([기록](Analysis/troubleshooting/2026-11-10_P1_뛰기_HR_무효.md)). **멈춘 뒤에도 워치 HR이 20~40초 늦게 잡힐 수 있다**(2026-11-11, 계단을 오르기만 하고 바로 앉은 4명 중 2명. 내려오고 멈출 때는 1초 안). IBI는 6~12초에 잡혔다. 휴게 시작 직후 심박을 쓰는 판정(13단계 HRR60 등)은 워치 HR이 비거나 낮은 값부터 올라오는 구간을 견뎌야 한다([기록](Analysis/troubleshooting/2026-11-11_오르기만_워치HR_늦게_잡힘.md))
- SpO2는 연속 측정이 없고 `SPO2_ON_DEMAND`뿐이다. 다른 광학 센서와 동시에 켜면 서로 간섭하므로 PPG를 끄고 재야 하고, 약 30초 동안 팔을 움직이지 않아야 한다. 기존 코드 기준으로 한 번 시작하면 스스로 멈추지 않아 측정 창이 끝나면 직접 해제한다. 현재 워치 스케줄에는 SpO2가 없어 측정되지 않는다(워치 0.1.5 이하만 측정).

## 수집 생체 신호와 CSV 형식

기존 워치 앱이 수집하고 기존 폰 앱이 CSV로 내보내는 데이터 기준이다. 4단계에서 같은 형식의 디버그용 CSV 내보내기를 유지하고, 13단계 분석기 설계(Python)의 입력으로 쓴다. 파일 이름은 `galaxy_watch_full_yyyy-MM-dd_<워치>_<HHmm>-<HHmm>.csv`이다. 코드에서 정리하고 `bio_data/`의 실측 CSV로 확인한 내용이다.

| 신호 | CSV 열 | 출처 | 주기 | 유효 조건 |
|---|---|---|---|---|
| PPG Green | `ppg_green[raw]`, `ppg_green_status[code]` | `PPG_CONTINUOUS` | 25Hz | status 0 |
| 3축 가속도 | `acc_x[raw]`, `acc_y[raw]`, `acc_z[raw]` | `ACCELEROMETER_CONTINUOUS` | 25Hz | 상태 코드 없음 |
| 심박(삼성 HR, HR2) | `hr_device[bpm]`, `hr_device_status[code]` | `HEART_RATE_CONTINUOUS` | 약 1Hz | status 1 |
| 박동 간격(IBI) | `ibi_list[ms]`, `ibi_status_list[code]` | `HEART_RATE_CONTINUOUS` | HR과 함께. SM-R935N(2026-11-09) 측정 중 1분에 51~73개 | `;`로 구분된 목록. status 0만 쓴다(분석 파트 기준, 300~2000ms). SM-R935N에서 0이 약 65~77%, 나머지는 대부분 -1이었다 |
| 피부·주변 온도 | `temp_object[degC]`, `temp_ambient[degC]`, `temp_status[code]` | `SKIN_TEMPERATURE_CONTINUOUS`(기본), `SKIN_TEMPERATURE_ON_DEMAND` | 약 120초(측정 주기당 1회, Watch6 실측, SM-R935N 2026-11-06 120초) | status 0 |
| 피부 전도도(EDA) | `eda[uS]`, `eda_status[code]` | `EDA_CONTINUOUS` | 기본 60초 중 30초만 켬. Watch6·Watch7 수집에서는 값 없음. 새 앱은 2026-11-09부터 측정하지 않음 | status 의미 미문서화 |
| 혈중 산소(SpO2) | `spo2[%]`, `spo2_hr[bpm]`, `spo2_status[code]` | `SPO2_ON_DEMAND` | 현재 미측정 | 스케줄에 없어 대부분 빈칸. 들어와도 값 0·status -4인 경우가 있었음 |
| 폰 계산 심박(HR1) | `hr_raw[bpm]` | 폰이 PPG Green으로 계산 | 2초 또는 전송 주기(기본 8초) | 0.5~4Hz 필터, 최근 8초 구간 |
| 폰 계산 HRV | `hrv_rmssd[ms]` | 폰이 HR1의 RR 간격으로 계산 | HR1과 함께 | 최근 RR 60개의 RMSSD, 삼성 IBI는 쓰지 않음 |
| 워치 배터리 | `battery[%]` | `BatteryManager` | 값이 바뀔 때 | |

CSV를 읽을 때 주의할 점:

- 1행은 `#`으로 시작하는 메타 정보(`participant_id`, `device_id`, `app_version`, `session_start`, `session_end`, `timezone`, `ppg_send_interval_at_start`, `measure_times`, `wrist`)이고 2행이 헤더다. 파일은 BOM이 있는 UTF-8이다. pandas는 `comment='#'`을 쓰면 메모의 `#` 뒤까지 잘리므로 `skiprows=1, encoding='utf-8-sig'`로 읽는다.
- 열 이름에 단위가 붙어 있고 시간 열은 `time[KST]`처럼 시간대가 붙는다. `time`은 워치 측정 시각(`yyyy-MM-ddTHH:mm:ss.SSS`, 기기 현지 시각)이고 `phone_received_time`은 폰 수신 시각이다.
- 시각별로 한 행이고 앞 값을 채우지 않아 빈칸은 그 시각에 측정이 없다는 뜻이다. 신호마다 타임스탬프가 달라 대부분의 행이 듬성듬성하므로 신호별로 열을 나눠 처리한다.
- 잘못된 측정값도 지우지 않고 `_status`와 함께 남긴다. 분석에서 status로 걸러야 한다.
- `ppg_red`, `ppg_ir` 열은 있지만 Green만 수집하므로 비어 있다. SpO2의 `accuracyFlag`는 DB에만 있고 CSV에는 없다.
- 측정 주기 변경 시점은 `ppg_send_interval`, `set_temp`, `set_rest`, `set_ppg` 열에 남는다. `set_ppg`는 측정 시간을 뜻하고, 앱 0.1.67부터 `set_temp`는 항상 0이다.
- 수집 화면의 라벨은 `label_block`, `label_posture`, `memo`, `wrist` 열에 들어간다. `label_*`는 블록 안의 모든 행에 들어가고, `memo`와 `wrist`는 기록 시각 이후 첫 행에만 들어간다.
- 수집 파일마다 `ppg_green_status` 분포를 먼저 확인한다. -1이 섞이면 `hr_raw`와 `hrv_rmssd`가 나오지 않을 수 있다.
- 피부 온도 주기는 Watch6 실측(약 120초)이다. EDA는 2026-11-09 범위에서 뺐다.
- 실측 CSV는 저장소의 `bio_data/`에 두며, 생체 데이터라 `.gitignore`로 제외되어 있다.

## 신호 처리 기준(원 기획서)

- 대역통과 필터 0.5–5Hz, SQI 0.6 이상 구간만 사용, 움직임·들뜸 노이즈 구간은 버린다.
- 피크 검출로 PPI(맥파 박동간격)를 구하고 HRV 등 생체지표 12개를 계산한다. 작업 강도는 3축 가속도로 수치화한다.
- 분석기는 Python(NumPy·SciPy·NeuroKit2, 원 기획서는 BioSPPy도 사용)으로 먼저 설계·검증하고, 폰에서는 같은 로직을 Kotlin으로 옮겨 네이티브 서비스 안에서 돌린다.

## 평가 지표(목표치)

- 정상 고강도 작업 중 오알람률(False Alarm Rate)
- 위험 상황 감지 재현율(Recall)
- 알림 전송 지연 **3초 이내**
- 이벤트 기반 전송 시 워치 배터리 지속 **8시간 이상**
