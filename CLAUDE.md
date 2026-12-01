# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 팀 공통 규칙

- 답변과 문서는 한국어로 쓴다. 코드 식별자와 커밋 메시지 형식은 이 저장소의 기존 관례를 따른다.
- 작업을 시작하기 전에 [docs/step-plan.md](docs/step-plan.md)에서 지금 진행 중인 단계를 읽고, 그 단계의 "만들 것"과 "완료 기준" 범위 안에서 작업한다. 다음 단계의 기능을 미리 만들지 않는다.
- 완료 기준을 실기기로 확인했으면 `docs/step-plan.md`의 해당 체크박스를 `[x]`로 바꾸고, 아래 "진행 상황"을 갱신한다. "진행 상황"에는 진행 중·남은 일만 짧게 두고, 측정값·실기기 확인·결정 경위 같은 자세한 기록은 [docs/progress-log.md](docs/progress-log.md)에 적는다(이 파일은 작업마다 통째로 읽히므로 길게 쌓지 않는다).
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
- **수집 동의가 있어야 근무할 수 있다**(2026-11-05). 동의 기록은 서버 `users`의 동의 여부(`consent_agreed`)와 마지막 동의 시각(`consent_agreed_at`)만 둔다(5단계, 2026-11-06). 동의서 버전과 철회 시각은 두지 않는다. 동의서 문구를 바꾸면 새 V 파일로 작업자 계정의 `consent_agreed`를 거짓으로 돌려 다시 받는다(2026-11-10 V6가 처음). 폰은 하트비트 응답의 `consentAgreed`로 앱을 열지 않아도 1분 안에 알고 저장을 멈추며, 동의가 없어 근무 시작이 403(`CONSENT_REQUIRED`)이면 폰 근무 단계를 되돌린다(7단계). 동의를 철회하면 폰의 생체 데이터를 지우고 근무를 시작할 수 없다(14단계, PR #145). 서버가 철회한 것을 확인한 뒤에만 지우고, 서버에 철회를 자동으로 다시 보내지 않으며, 다시 동의하기 전에 지우기를 끝낸다. **폰에 생체·건강 값을 담는 테이블·파일을 새로 만들면 철회 때 지우는 목록(`StatusEngine.finishWithdraw`)과 [guide.md](docs/guide.md) "동의 철회" 4에 함께 넣고, 지운 뒤 `DbCompact`로 WAL까지 정리한다.** 철회 시험은 시연·평가용이 아닌 폰과 계정으로 한다. 2026-11-11부터 워치가 연결·착용돼 있어야 근무를 시작할 수 있다(시안 v6 팀 결정, 폰만 막음).
- **작업자 상태는 폰이 정하고, 정상(NORMAL)·경고(WARNING) 2단계다**(2026-11-06, 정상/주의/위험 3단계에서 바꿈). 폰이 열린 사유 목록(SOS, 생체 이상, 배터리, 미착용, 연결 끊김, 측정 불량)을 들고, 사유가 하나라도 있으면 경고로 삼는다. 상태가 그대로여도 사유가 열리거나 닫힐 때마다 서버에 보내고, 서버는 새로 열린 사유마다 알림을 만든다. 같은 작업자의 같은 사유가 5분 안에 다시 열리면 알림을 다시 만들지 않는다(SOS는 예외, 2026-11-06. 생체 이상 `VITAL_ANOMALY`도 2026-11-17부터 예외: 관리자 대응 완료로 닫힌 뒤 다시 생긴 이상도 알리고, 중복은 폰이 막는다). 서버는 오래된 보고를 버리기만 한다. 예외로 폰 하트비트가 끊기면(`PHONE_OFFLINE`) 서버가 직접 경고로 표시한다.
- **작업자와 관리자는 같은 폰 앱을 쓴다.** 로그인한 계정의 `role`(WORKER/MANAGER)로 화면과 켜지는 서비스가 갈린다. **관리자 웹 대시보드를 더한다**(2026-11-23 팀 결정, "만들지 않는다"에서 바꿈): 폰 관리자 화면과 같은 기능(현장 현황·작업자·위험 알림 대응·근무 기록·구역·시간표)을 기존 `/api/manager/**`로 보여 주는 React + Vite 앱(`web/`)이고, 빌드 결과를 서버가 같은 주소로 내보낸다. 알림 푸시는 여전히 관리자 폰 FCM으로만 가고 웹은 주기적으로 다시 불러온다. 웹 로그아웃은 그 세션만 끝내는 `POST /api/auth/logout/session`을 쓴다(`/logout`은 폰 FCM 토큰까지 지움). 회원가입은 없고 계정은 미리 만들어 나눠 준다.
- **알림:** SOS와 배터리 10% 이하·미착용·연결 60초 끊김·측정 불량(`MEASUREMENT_POOR`: 판정 휴식 3번 연속 품질 보류, 2026-11-13)은 즉시 관리자에게 간다. 생체 이상은 작업자 워치에서 10초 안에 취소할 수 있고, 취소하지 않으면 관리자에게 간다. 폰 끊김(`PHONE_OFFLINE`)은 서버가 근무 중 하트비트 3분 없음으로 연다. 기기 사유(배터리·미착용·연결 끊김·측정 불량·폰 끊김)가 닫히면 서버가 아직 아무도 확인하지 않은 그 사유 알림을 자동 해제(`AUTO_CLEARED`)하고, 5분 안에 같은 사유가 다시 열리면 그 알림을 다시 연다(2026-11-26 팀 결정. 관리자가 이미 확인한 알림과 SOS·생체 이상은 관리자 대응 완료로 닫는다). 아무도 확인하지 않은 SOS·생체 이상은 서버가 3분마다 최대 3번 다시 보낸다(2026-11-17, 14단계). 알림은 모두 경고이고, 긴급도는 사유 코드로 구분해 SOS만 관리자 폰에서 긴급 채널(다른 진동)로 울린다. DB에는 위험 수준을 저장하지 않는다. 10초 타이머는 작업자 폰에서만 잰다. 관리자에게는 FCM으로 폰을 진동시키고, 관리자 폰이 관리자 워치로 전달한다. 새 SOS는 근무 중(휴게·점심 포함)에만 보낸다(2026-11-26, 9단계의 "근무 단계와 상관없이"에서 바꿈. 폰 `SosRules.canOpen`이 막고 서버는 그대로). SOS는 작업자가 직접 취소할 수 있고(취소하면 바로 닫히고 관리자에게 '작업자가 취소함'을 알림), 취소하지 않은 SOS는 관리자 대응 완료로만 닫힌다. 통신이 끊겨도 SMS로 대신 보내지 않고, 위치는 위도·경도만 알림 기록에 남긴다(2026-11-12 팀 결정, [step-plan.md](docs/step-plan.md) 9단계).
- **고정 임계치를 쓰지 않는다.** 생체 이상은 개인 기준선과의 편차로 판정한다. 무거운 짐을 드는 등 정상 고강도 작업을 이상으로 보지 않는 것이 핵심이다. 판정은 휴식마다 한 번, 쉬는 동안의 회복(회복탄력성)으로 하고, 작업 중에는 활동 강도(가속도)별 1분 요약으로 감시만 한다(2026-11-13). **개인 기준선이 쌓이기 전(학습 기간)에는 회복 판정으로 알리지 않는다**(2026-11-16, 직업군 기준선 판정에서 바꿈). 학습 기간은 작업자마다 판정 가능한 휴식(휴식 미확인·보류·부하 미달이 아니고, 근무 시작 기준선이 있으며 판정 지표를 하나 이상 구한 휴식, 2026-11-17 PR #81 검토) 수로 센다(임시 12번). 그동안 회복 판정은 '학습 중'으로 기록만 하고, 알림은 상시 감시(최소 안전선·맥박 신호 소실·SOS·기기 사유)만 낸다. 상시 감시 알림이 난 근무의 휴식은 기준선 학습에서 뺀다(2026-11-27, 하루에 근무가 여럿이면 날짜로 빼지 않고 그 근무만 뺀다). 작업자 화면에 학습 진행을 보여 준다. 직업군 기준선은 서비스를 기업에 적용해 같은 현장 작업자 데이터가 충분히 모였다고 판단될 때 넣어 학습 기간의 빈틈을 메운다. 학생 4명 계단 데이터로 만든 직업군 기준값은 한 사람 빼기 검증에서 평소 세트 11개 중 7개를 후보로 잡았다([분석설계_결정사항](docs/분석관련문서/분석설계_결정사항.md) 8-4). 일반인 대상 문헌 기준은 고강도 작업자에게 오알림을 내므로 판정에 쓰지 않는다. 작업 중에는 알리지 않고, 작업 중 심박이 (180 − 나이)를 10분 이상(정지·가벼움 상태에서는 1분 이상, 2026-11-18) 이어서 넘으면 기준선과 별개인 최소 안전선으로 항상 생체 이상(10초 취소)으로 본다(2026-11-17, 5분에서 바꿈. ACGIH 열 스트레스 기준의 "몇 분"을 팀이 해석한 값이고, 고열이 아닌 작업장에서는 보수적인 최소선이다. 근거는 [분석설계_결정사항](docs/분석관련문서/분석설계_결정사항.md) 8-5). 개인 기준선 없이 상시 감시만으로도 분석기가 동작해야 한다([step-plan 13단계](docs/step-plan.md)).
- **낙상 감지·알림은 범위에서 뺐다**(2026-11-12). 2026-11-05에 13단계에 넣었으나, 멘토 의견(가속도만으로는 실효성이 낮음)으로 분석 설계에서 이미 제외했던 것([분석설계_결정사항.md](docs/분석관련문서/분석설계_결정사항.md))에 맞췄다. 사유 코드 `FALL`도 지웠고, 긴급 사유는 SOS 하나다. 동의서 문구의 "낙상"은 따로 고친다.
- **워치를 벗어도 되는 때는 근무 종료 뒤와 점심시간뿐이다**(2026-11-05, 점심은 2026-11-13). 휴게 중에도 회복 측정을 하므로 미착용·연결 끊김 알림을 그대로 낸다. 점심에는 워치를 벗거나 충전해도 되고, 미착용·연결 끊김·배터리 사유를 열지 않는다. 차고 있으면 최소 안전선과 맥박 신호 소실만 감시한다. 점심이 끝나고 5분이 지나도 벗고 있거나 끊겨 있거나 배터리가 낮으면 그때 사유를 연다. 점심 충전은 9시간 배터리 문제를 덜려는 것이다. 휴게 시작·종료 버튼은 6단계에서 근무 버튼과 함께 만들고, 시각은 폰 내부 DB `work_events`에 기록하고, 서버에는 `worker_status`의 현재 근무 단계를 올린다(2026-11-06). 2026-11-13부터 버튼 시각은 회복 측정 시작점이 아니다. 분석기는 시간표의 휴식 예정 시각 T와 가속도로 찾은 회복 시작 시각(걷기가 끝난 시각)을 쓴다. **휴게 버튼은 없앤다**(2026-11-13): 폰이 시간표대로 휴식·점심의 시작과 끝을 `work_events`에 자동으로 남기고 근무 단계(BREAK)를 서버에 보고한다(`workEvent` 값은 그대로. 점심 유예와 함께 2026-11-25 구현, 임시 휴게 버튼은 2026-12-01에 뺌). 근무 시작·종료 버튼은 남는다. 서버는 이 보고로 근무 1회마다 시작·종료·구역·휴게 합계를 `work_shifts`에 남긴다(2026-11-10). 근무 종료를 누르면 열려 있던 미착용·연결 끊김 사유를 닫고, 센서 없는 스케줄을 보내 워치 측정을 멈춘다(근무 시작 때 다시 켬). 워치는 근무 전에 완충하는 것을 운영 규칙으로 둔다.
- **워치는 근무 중(휴게·점심 포함)에만 재고 보낸다**(2026-11-25 팀 결정, 2026-11-05의 근무 전 수집에서 바꿈, PR #155, 워치 0.1.20). 착용·배터리·`watch_info`도 근무 중에만 보내고, 근무 밖에는 근무 시작을 누를 때만 워치에 묻는다(20초 안에 받은 착용 값만 믿음). 근무 밖에는 폰이 1분마다 센서 없는 일정을 다시 보내고, 서버 하트비트는 워치 값을 빼며, 관리자 화면(폰·웹)은 근무 밖 작업자의 배터리를 보이지 않는다. 예외로 근무 종료를 폰 없이 맞은 워치(끊긴 채 종료, 방전·재부팅 뒤 옛 시간표를 이어 돎)는 폰과 다시 닿을 때까지 옛 시간표로 잴 수 있어, 근처 폰이 30분 이어서 안 보이면 측정을 멈춘다(2026-11-25 팀 결정, 30분은 2026-11-26 유지로 정함, PR #164, 워치 0.1.21. 그 값은 폰이 버린다, PR #92). 자세한 것은 [진행 기록](docs/progress-log.md).
- **DB는 단순하게 둔다**(2026-11-06). 서버 테이블은 `users`, `worker_status`, `alerts`, `refresh_tokens`, `zones`(근무 구역, V5), `work_shifts`(근무 이력, V5), `work_schedules`(관리자가 날짜·구역마다 입력하는 근무 시간표, V9, 날짜마다 행이 생겨 컬럼으로는 둘 수 없음) 7개다. 관리자 '근무 기록' 탭 때문에 "서버에 근무 이력을 쌓지 않는다"(2026-11-06)를 바꿨다. 구역은 한 단계이고 근무 한 번에 구역 하나다. 관리자마다 담당 구역 하나(`users.managed_zone_id`, V6, 관리자가 설정 화면에서 고름)를 두어 관리자 화면이 처음에 그 구역의 작업자를 보여 주지만(지금 보는 구역을 표시하고 전체·다른 구역으로 바꿀 수 있음), 알림은 구역과 상관없이 모든 관리자가 받는다(2026-11-10). 소속(현장)·근무조는 두지 않는다. 관리자는 근무 기록·알림 처리 기록을 CSV로 저장할 수 있다(7단계). 1인 1폰·1인 1워치라 동의·워치·FCM 토큰은 `users` 컬럼에 둔다. 새 테이블이 필요해 보이면 컬럼으로 해결할 수 없는지 먼저 본다. 상세는 [docs/guide.md](docs/guide.md) "DB 설계".
- 기본 측정 주기는 측정 105초 + 휴식 15초다. **근무 시간표는 관리자가 날짜마다 입력한다**(2026-11-13): 관리자가 날짜마다 입력하는 근무 시간표(작업 n, 휴식 m)를 서버 새 테이블 `work_schedules`에 이력으로 저장한다(2026-11-13). 시간표는 구역별로 입력한다: 같은 날짜에 구역 값(`zone_id`)과 전체 값(`zone_id` 없음)을 둘 수 있고, 작업자는 근무 시작 설문에서 고른 구역의 값을 쓴다. 그날 이전 가장 최근 날짜에서 구역 값이 있으면 구역 값, 없으면 전체 값을 쓰고, 하나도 없으면 기본값이다. 관리자는 모든 구역의 시간표를 입력할 수 있다(2026-11-13 5차). 입력 범위는 n 30~110분(10분 단위, 2시간 미만, 2026-11-16 15분 단위에서 바꿈), m 10~30분(5분 단위, 2026-11-26 팀 결정 C-10)이고, 입력하지 않은 날은 직전 날짜 값을, 한 번도 없으면 기본값(50분 / 10분, 아무것도 입력하지 않은 초기값, 2026-11-16 1시간 45분 / 15분에서 바꿈)을 쓴다. 이 과제의 현장 시간표는 팀이 정한 1시간 40분 / 20분(고증 값이 아님. 실제 조립 현장의 2시간 작업 · 10분 휴식을 계산하기 쉽게 2시간 주기로 맞춤, 2026-11-20 정정)이고 관리자가 입력한다(2026-11-16). 오늘·앞으로의 날짜만 입력할 수 있고, 근무 중에 바꾼 값은 다음 근무 시작부터 적용한다. 점심은 근무 시작 4시간 뒤부터 1시간 고정이고 점심 뒤 n 주기를 새로 시작하며, 휴식 창(T + 7분)이 점심 시작을 넘는 휴식은 건너뛴다. 근무 종료를 누를 때까지 n·m 주기를 반복하고(점심은 한 번), 자정을 넘는 야간 근무는 다루지 않는다(근무 날짜 = 근무 시작 날짜). 측정 주기 105초 / 15초는 서버 설정값 그대로다. 폰은 근무 시작 때 그날 값(`GET /api/worker/schedule`)으로 하루 스케줄(시작 기준선 2분, 작업 105/15, 휴식 창 T − 2분 ~ T + 7분 연속 측정과 원시 PPG, 휴식 후반, 점심)을 만들어 워치에 보낸다. 측정 사양은 [측정 사양 페이지](https://claude.ai/artifact/7tdSn5zXSHn5swzZbojbjr)와 [분석설계_결정사항.md](docs/분석관련문서/분석설계_결정사항.md) 8-3에 있다.
- **폰의 원시 측정값(`raw_samples`) 보관 기간은 3일이다**(2026-11-13, 7일에서 줄임). 2026-11-16 폰 삭제 코드와 동의서에 반영했고, 같은 날 동의서에 SpO2(휴식 중 1회)와 측정 불량 사유를 넣고 낙상을 뺐으며, V10으로 작업자 재동의를 받는다. 요약표·기준선은 지금처럼 동의 철회·앱 삭제·과제 종료 때 지운다.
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
| `web/` | 관리자 웹 대시보드(2026-11-23). 빌드 결과는 `server/src/main/resources/static/`(git 제외) | React + Vite, Node.js |
| `Analysis/` | 회복탄력성 수집 데이터 분석(CSV → 세트 분할 → 회복 지표 → 현황판 엑셀). 앱과 별개인 오프라인 분석이며 원시 CSV·결과는 git 제외. 사용법은 [Analysis/README.md](Analysis/README.md) | Python 3.14, venv(`Analysis/.venv`) |
| `scripts/` | 공용 서버 배포 스크립트 `deploy-server.sh`(2026-11-26, [docs/deploy.md](docs/deploy.md) "7. 업데이트") | Bash(Windows는 Git Bash) |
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
| 공용 서버 배포(클라우드) | `scripts/deploy-server.sh --dry-run` → `scripts/deploy-server.sh` (배포 담당, [docs/deploy.md](docs/deploy.md) "7. 업데이트") | Git Bash에서 같음 |
| 서버 테스트 | `cd server; ./gradlew test` | `cd server; .\gradlew.bat test` |
| 웹 대시보드 개발 서버 | `cd web; npm install; npm run dev` (`http://localhost:5173`, `/api`는 8081로 넘김) | 같음 |
| 웹 대시보드 빌드 | `cd web; npm run build` (서버 `static/`에 넣음, 서버를 켜면 `http://localhost:8081/`) | 같음 |
| 분석 실행 | `cd Analysis; .venv/bin/python analyze.py data/<날짜>` | `cd Analysis; .\.venv\Scripts\python analyze.py data/<날짜>` |
| 분석 테스트 | `cd Analysis; .venv/bin/python -m pytest -q` | `cd Analysis; .\.venv\Scripts\python -m pytest -q` |
| 폰 계측 테스트(기기) | `cd phone/android; ./gradlew :app:connectedDebugAndroidTest` (안 되면 [troubleshooting.md](docs/troubleshooting.md) "14단계") | `cd phone/android; .\gradlew.bat :app:connectedDebugAndroidTest` |
| 분석기 Kotlin 비교 | `cd Analysis; .venv/bin/python kotlin_fixture.py [--real ../bio_data] [--random 1 2 3 4 5]; cd ../phone/android; ./gradlew :app:testDebugUnitTest` | `cd Analysis; .\.venv\Scripts\python kotlin_fixture.py [--real ../bio_data] [--random 1 2 3 4 5]; cd ..\phone\android; .\gradlew.bat :app:testDebugUnitTest` |

- 서버 확인: `curl http://localhost:8081/api/health` → DB 연결 시 200 `{"success":true,"message":"OK","data":{"db":"UP"}}`, 끊기면 503. 평소 개발은 로컬 MySQL 8.0(`compose.yaml`)으로 하고, 팀 공용 MySQL 8.0은 통합 시험에만 쓴다(2026-11-09). 로컬 값은 `server/.env`, 공용 DB 값은 `server/.env.shared`에 `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`로 적고, `.env.shared`에는 공용 서버 키 `JWT_SECRET`도 적는다(둘 다 git 제외, 공용 값은 팀 채널로만 공유). 서버 기본 포트는 8081이고(2026-11-09 팀 표준), 8081이 이미 쓰이는 PC만 `.env`에 `SERVER_PORT`를 적는다. 폰 앱 기본 주소는 `http://localhost:8081`이고, 폰에서 `adb reverse tcp:8081 tcp:8081`로 PC 서버에 잇는다([docs/setup.md](docs/setup.md) "폰에서 PC 서버에 붙기"). **공용 서버는 2026-11-25부터 클라우드 VM(`https://54-116-227-19.sslip.io`, AWS Lightsail 서울)에서 돌고, 팀원 PC의 `bootRunShared`는 쓰지 않는다**([docs/deploy.md](docs/deploy.md) "운영 규칙"). `bootRunShared`는 최신 `main`(origin/main과 같고 커밋하지 않은 변경과 git에 추가하지 않은 새 파일이 없음)에서만 실행되고, `bootRun`에 `shared` 프로필을 넘기면 거부한다. 서버도 시작할 때 DB 주소를 검사해, 로컬이 아닌 주소는 `bootRunShared`로 켰거나 클라우드 VM의 `prod` 프로필(`-Dsafeshift.cloud-vm=true` 필요)일 때만 붙는다(`SharedDbGuard`, 환경 변수·IDE 실행도 막음).
- 서버 스키마는 Flyway(`server/src/main/resources/db/migration/`)로 관리한다. 공용 DB에 적용된 파일을 고치면 모든 팀원의 서버가 멈추므로 새 번호로 추가한다. `gradlew bootRun`은 `local` 프로필로 켜져 시험 계정(`worker01`~`05`, `manager01`~`05`)을 넣는다. 공용 DB 규칙은 [server/README.md](server/README.md)에 있다.
- 워치는 `watch/local.properties`에 `sdk.dir`(Android SDK 경로)이 있어야 한다. Android Studio로 열면 자동으로 생기고, 명령줄로만 빌드하면 직접 만든다. 폰은 `flutter` 명령이 만든다.
- 워치 Kotlin 소스의 패키지(`com.lifecare.p_safety_solution`)와 `namespace`는 기존 그대로이고 `applicationId`만 `com.safeshift.app`이다. 폰은 `namespace`와 `applicationId` 모두 `com.safeshift.app`이다.

### 코드 배치 원칙

- 워치 수신, 폰 내부 DB 쓰기, 상태 엔진, 10초 타이머, 분석기 같은 백그라운드 로직은 Android 네이티브(Kotlin) 포그라운드 서비스 안에 둔다. Flutter 화면이 죽어도 동작해야 하기 때문이다. Flutter는 화면과 일부 서버 호출만 맡는다.
- Flutter 코드는 `lib/worker/`, `lib/manager/`, `lib/common/`으로 나눈다. 작업자 전용 서비스(워치 수신·분석기)는 관리자로 로그인하면 켜지 않는다. 상태 관리는 `ChangeNotifier` 싱글톤을 쓴다.
- 서버 API 응답은 `{success, message, data}` 형식으로 통일한다. `/api/worker/**`는 WORKER, `/api/manager/**`는 MANAGER만 호출할 수 있다.

## 진행 상황

지금 단계와 진행 중·남은 일만 둔다. 측정값, 실기기 확인, 결정 경위 같은 자세한 기록은 [docs/progress-log.md](docs/progress-log.md)에 있다. 일을 끝내면 여기 줄을 한 줄 요약으로 줄이고 자세한 내용은 그 파일에 옮긴다.

- **현재 단계: 15단계(통합 테스트·평가 지표 측정).** 14단계는 2026-12-01 끝났다. 13단계 분석기는 분석 담당이 나란히 진행하고, 10단계는 SpO2 성공률 기록만 남았다.
- 공용 DB는 v12다(V10 다시 동의·보관 3일·SpO2, V11 미확인 알림 다시 푸시, V12 refresh 토큰 계열 `family_id`). V12 이전 코드로 공용 서버를 켜지 않는다(로그인 때 `family_id`가 비어 오류가 날 수 있음). 옛 앱에서 다시 동의한 계정은 그 계정만 다시 동의 상태로 되돌린다(공용 DB 변경이라 확인 후).
- 공용 서버는 `https://54-116-227-19.sslip.io`(AWS Lightsail 서울, 서버 `21ae3e2`)이고 최종 시연도 이 서버로 한다(C-17). **팀원 폰에 나눠 줄 release APK는 `ab675de`**(SHA-256 `ddf50c7b…2f10fa`)이다. 로그인 화면은 같은 커밋을 다시 빌드한 다른 파일로만 봤고, 배포 원본으로 한 번 더 보는 일이 남았다(원본을 가진 사람). 빌드·확인 이력은 [진행 기록](docs/progress-log.md).

### 진행 중

- **15단계 통합 테스트·평가 지표 측정:** 시나리오 12개와 평가 지표 4종 실측([step-plan](docs/step-plan.md) 15단계). 워치 배터리는 재지 않는다(아래 "평가 지표").
- **13단계 분석기**(분석 담당, Python `Analysis/` → Kotlin `phone/.../analysis/`, 앱 연결 ①~⑦ 완료). 정의는 `Analysis/anomaly/baseline.py`·`recovery.py` 맨 위, 사용법은 [Analysis/README.md](Analysis/README.md), 분석 쪽 문제 기록은 [Analysis/troubleshooting/](Analysis/troubleshooting/README.md).
    - 완료 기준: 실제 품질 보류로 실기기 확인, 5번(팀 목표값 필요), 6번(칸 기준값이 있는 오전 휴식에서 다시), 7번(기준 문장 해석 팀 확인 대기)이 남았다.
    - 팀 결정·임시값: 측정 불량(근무일마다 새로 셀지, "다시 찬 뒤 1분 가만히" 안내가 필요한지), 상시 감시 임시값(B-5 줄 끊는 공백 60초는 보류, A-3 맥박 소실 60초·벽시계 90초, 무센서 공백 30초), 학습 기간 12번·IF contamination 0.05·5분 중 3분, 품질 보류 규칙(A 지표별·B 슬라이딩 창·C 2~5분만, [분석툴_개선안](docs/분석관련문서/분석툴_개선안.md) 5절 4번).
    - 코드 반영: 11-19 회의 결정(회복 규칙 = 3분 회복 분율 우선·없으면 RMSSD 회복률·20% 유지, IF 운동 직후 제외·점심 직후 IF 칸, [분석설계_결정사항](docs/분석관련문서/분석설계_결정사항.md) 8-6). 다음 순서는 [분석툴_개선안](docs/분석관련문서/분석툴_개선안.md).
    - 회복탄력성 수집은 2026-11-25부터 HALO 앱 50분 / 10분 "시간표 하루"로 한다(수집에만 씀. 현장 시간표 1시간 40분 / 20분은 그대로, [수집계획](docs/분석관련문서/수집계획.md)).
    - **`anomaly/`·`resilience/` 정의를 바꾸면 `kotlin_fixture.py`로 기준값을 다시 만든다.** `analysis.db` 시각은 분석기 시각(현지 벽시계를 UTC로 본 ms)이다. 디버그 빌드는 adb `com.safeshift.app.DEBUG_ANALYZE`(`--es mode now|bench|dump|off|on`)로 바로 분석·합성 측정·근무별 판정 기록·분석기 끄고 켜기를 한다.
- **점심 알림 유예**(PR #171): 실제 길이(1시간) 점심에서 점심 중에 벗고 점심 끝 + 5분이 지날 때까지 벗은 채로 두는 경우 확인이 남았다(다음 시범 때 한 사람, 경위는 [진행 기록](docs/progress-log.md)).
- **10단계 남은 시험**(다른 팀원): 실제 시간표로 근무하는 날 SpO2 성공률과 다른 신호 품질 비교(1차 11-17은 2회 중 1회 성공).
- **HALO 워치 화면**(담당: 허재석, 워치 0.1.25): [이슈 #214](https://github.com/StarBlossom99/safe_shift/issues/214)(11-A 전송 실패 기준·06 화면 순서·대응 완료 화면 시간 팀 결정)와 검토용 시안 `HALO-watch-screens-added.html` 검토가 남았다. 새 워치↔폰 경로가 필요한 화면(홈 '정상', 관리자 건수·목록)은 `HaloFeatures`로 꺼 두었다.
- **HALO 웹 디자인**(로그인·메뉴·현장 현황·맵 카드·위험 알림·근무 시간표 완료): 작업자·근무 기록 탭, 실제 근무 데이터로 지도 확인, 지도 그림 출처 확인과 시안 HTML을 `docs/산출문서/`에 올리기가 남았다. 문제는 [troubleshooting.md](docs/troubleshooting.md) "HALO 웹 디자인", 보류한 것은 [진행 기록](docs/progress-log.md) "HALO 웹 디자인".

### 남은 일·결정 대기

- **팀 결정:** [회의용 체크리스트](docs/회의자료/팀결정사항_체크리스트(1119).pdf)(편집 원본은 같은 폴더 `.html`) 중 B-5, B-11~B-18, B-20이 남았고, C-6 관리자 '학습 중' 표시는 동의서를 고칠 때 함께 정한다. 정한 항목은 각 문서(CLAUDE.md·guide.md·step-plan.md·분석설계_결정사항)에 반영한다.
- **워치 측정 멈춤**(PR #164, 근처 폰이 30분 안 보이면 멈춤): 근무 중 워치를 차고 폰과 멀어졌다가 돌아올 때 블루투스가 저절로 다시 이어지는지, 몇 분 걸리는지 현장에서 몇 번 본다(시험에서 4번 중 3번은 Galaxy Wearable에서 다시 연결해야 했음). 알려진 한계: 폰 블루투스만 꺼지고 Wi-Fi로 데이터가 가는 동안에도 30분 뒤 멈추고, 끊긴 채 근무를 끝내고 로그아웃하면 워치가 계속 잰다.
- **배포 APK에 남는 빌드 경로:** release APK의 `libapp.so`에 빌드한 PC의 절대 경로(사용자 이름 포함)가 들어간다. 중립적인 빌드 폴더에서 빌드할지, CI에서 빌드할지, 그대로 둘지 팀 결정 필요([진행 기록](docs/progress-log.md) 12-01 "같은 커밋인데 APK가 원본과 다른 이유").
- **5단계:** '다른 워치 경고' 시험(워치를 한 대 더 구하면).
- **시안 v8과 다른 점**(넓은 화면 폭 제한 없음)과 시안에만 있는 기능은 팀 결정 필요: [산출문서 README](docs/산출문서/README.md) "시안과 다르게 구현하는 점".
- 기획서·발표자료에 고칠 점은 [산출문서 README](docs/산출문서/README.md)에 모아 두었다.

### 지켜야 할 운영 규칙 (단계 기록에서 나온 것)

- 공용 서버는 클라우드 VM이고, 최신 `main`에서 `scripts/deploy-server.sh`로만 바꾼다(2026-11-25부터, 팀원 PC의 `bootRunShared`는 쓰지 않음, 자동 배포 없음). 공용 DB에 새 V 파일이 적용되면 모두 `main`을 받는다.
- DB 시각은 UTC다(SQL `NOW()` 대신 `UTC_TIMESTAMP()`, [guide.md](docs/guide.md) "DB 시각은 UTC다").
- SOS는 관리자·작업자 폰과 워치에서 알람 소리로 울려 무음·진동 모드에서도 들린다(SOS 2차, 2026-11-23). 방해 금지 모드를 쓰면 '알람 허용'을 켜 둔다(꺼 두면 앱이 넘을 수 없음). SOS가 아닌 알림은 무음이면 진동하지 않으므로 관리자 폰은 소리나 진동 모드로 둔다. 갤럭시 워치가 연결된 삼성 관리자 폰은 워치 설정의 '두 기기 함께 알림 받기'를 켠다.
- 삼성 폰은 앱 업데이트 방송을 건너뛸 수 있어(SM-S926N, 2026-11-24 SM-S931N도), 업데이트 뒤 앱을 한 번 열어야 한다.
- 폰 화면이 켜져 있으면 Android가 10초 취소 전체 화면 알림을 위쪽 알림으로 바꾼다(알림의 '오알림 취소' 버튼으로 취소).
- 무선 디버깅이 다시 붙으면 `adb reverse`가 풀려 앱이 서버에 못 붙는다.
- **작업자·수집 참가자 폰에는 공용 서버 주소로 빌드한 release APK만 깐다**(2026-11-27). `--dart-define` 없이 만든 debug는 주소가 `localhost:8081`이라 `adb reverse`가 풀리면 서버에 못 붙고, 폰은 '근무 중'인데 서버·관리자 화면은 '대기'로 남는다(폰 끊김 알림도 안 남, [troubleshooting.md](docs/troubleshooting.md) "공용 서버 클라우드 배포"). debug는 시험 폰에만 쓰고(adb 시험 명령·`run-as`·`flutter run`이 debug에서만 됨), 공용 서버에 붙일 때는 같은 `--dart-define=API_BASE_URL=https://54-116-227-19.sslip.io`를 넘긴다. debug 위에 release는 지우지 않고 덮어 설치한다(`adb install -r`, 팀 키 서명이라 폰 DB·기준선 유지).
- **폰 DB 암호화(SQLCipher, PR #146) 빌드를 설치한 폰에 그 전 빌드를 덮어 설치하면 DB를 읽지 못해 지워질 수 있다**([troubleshooting.md](docs/troubleshooting.md) "14단계").
- Windows PC에서 스마트 앱 컨트롤이 `flutter test`나 pandas·sklearn DLL을 막을 수 있다(Dart 테스트는 다른 PC에서, pandas는 임시 venv로 우회). uv로 받은 Python 3.14 실행 파일까지 막히면 python.org Python 3.13으로 `.venv`를 만든다(11-20, [Analysis/README.md](Analysis/README.md) "환경").

### 끝난 단계 (한 줄 요약, 자세한 것은 [진행 기록](docs/progress-log.md))

- 0~2단계(11-05, PR #1~#3, 태그 `step-00`~`step-02`): 빌드·`/api/health`, 워치 연결 판정과 테스트 왕복(측정 중 중앙값 70~90ms), 서버 로그인·JWT 역할·Flyway와 폰 자동 로그인·역할별 탭. 0~4단계 점검(PR #19~#27)으로 JDK 21 고정, `localhost:8081` + `adb reverse`, 네이티브 로그인 세션, refresh 토큰 30분 유예, 청크 중복 저장 방지를 정리했다.
- 3단계(11-06, PR #7, `step-03`): 워치 청크 수신·ACK, 포그라운드 서비스·부팅 리시버, '내 상태' 카드.
- 4단계(11-09~10, 보관 기간 삭제는 12-01 확인): `raw_samples` 저장·CSV 내보내기, '내 기록'·'수집 기록'(라벨 CSV 열), 8시간 수집 DB 크기(시간당 약 13.4MB, PR #42).
- 5단계(11-09~10, 위 남은 일 제외): 첫 로그인 순서(비밀번호 → 수집 동의 → 워치 등록, V2), 작업자 세션·동의·등록 워치일 때만 저장.
- 6단계(11-10, PR #37, `step-06`): 폰 `StatusEngine`, 상태·근무 단계·하트비트 API(V4).
- 7단계(11-11, PR #46·#51, `step-07`): 관리자 화면 API·탭, 근무 시작 설문·반응 검사, 다시 동의 처리(V5·V6).
- 8단계(11-11~12, 태그 `step-08`): 관리자 FCM 푸시를 네이티브로 수신(V7), 서버 수신 → 관리자 진동 중앙값 972ms.
- 9단계(11-12, 태그 `step-09`): SOS(작업자 취소, 위치, 대응 완료로 닫힘, V8), SOS 누름 → 관리자 진동 중앙값 1,065ms.
- 10단계(11-16~17, 위 남은 시험 제외): 워치 알림·역할·측정 자동 재시작·하루 시간표·휴식 SpO2, 근무 시간표 API(V9).
- 11단계(11-17, PR #83, `step-11`): 10초 취소 흐름(`CancelRules`·`local_alerts`), 마감 뒤 약 2.7초 관리자 폰 진동, 대응 완료로 생체 이상 닫힘.
- 14단계(11-17~12-01, PR #84 등, 완료 기준 6개 통과): 서버 `ops/OpsScheduler`(폰 끊김 `PHONE_OFFLINE`, 미확인 SOS·생체 이상 재알림, V11), 동의 철회(PR #145·#149), 폰 DB 암호화(PR #146·#147), 원시값 2분씩 잘라 읽기(PR #175), 개인정보 화면 동의 날짜(PR #217), CSV 내보내기는 보통 빌드에 남기고 `DEMO_BUILD` 시연판에서만 숨김(C-16). 폰에 못 보낸 값은 워치가 12시간 뒤 지움(`WatchLogStore.prune`).
- 그 밖: 근무 중에만 워치 전송·첫 근무 하루 시간표 빠짐 고침(PR #155, 11-25, 워치 0.1.20), 관리자 폰에 `vitals.db`를 만들지 않음(PR #159, 이슈 #157), 근처 폰이 30분 안 보이면 워치 측정 멈춤(PR #164, 11-25, 워치 0.1.21), 관리자 웹 대시보드(PR #142, 11-24, `web/`, 세션 로그아웃 API), 시안 v8 화면 적용(PR #91), 근무 종료 뒤 측정값 저장 안 함(PR #92), 최소 안전선 10분으로 변경(문서), DB 시각 UTC(PR #52), 공용 DB 보호(PR #18), DB 단순화(PR #9), EDA 제외(11-09), 회복탄력성 수집(11-09~, 11-11부터 오르기만 방식, 11-12 새 D1, 이후 매일 한 세트), HALO 워치 화면·SOS 빠른 신고(PR #102~#211), 점심 유예·휴식 자동 기록(PR #171, 임시 휴게 버튼은 12-01 뺌).

### 확인이 필요한 점

- [ ] **HR1(`hr_raw`)을 쓸지(B-13):** 옛 수집 앱의 폰 계산 HR1이 기대 개수의 22~93%만 나왔다. 새 앱에는 추정기가 없어 확인할 수 없으니, 삼성 HR만 쓸지 휴식 창에서만 쓸지(추정기를 새 앱으로 옮겨야 함) 정한다.
- [ ] **하루 시간표(`set_day_plan`) 빠짐**(2026-11-25 고침, [troubleshooting](docs/troubleshooting.md) 10단계): 고친 앱으로 Watch7·Watch8 첫 근무 확인과, Watch7의 근무 종료 뒤 심박 수신 확인이 남았다.
- [ ] **공용 서버 계정 생년이 실제와 다를 수 있음:** 2026-11-25 P1 계정의 `users.birth_year`가 10년 틀려 폰의 최소 안전선 기준(180 − 나이)이 분석과 달랐다(그날 걸음 박자 심박 오알람을 폰은 안 냄). 서버 값을 고치고, 다른 계정도 관리자 화면 나이로 확인한다([기록](Analysis/troubleshooting/2026-11-25_HALO_50-10_첫날_학습셈_적음.md) "오후 결과"). 작업자 '내 정보'에 나이가 안 보이는 것도 같은 날 확인
- [ ] **폰 분석 다시 읽기 시간**(PR #175로 고침): P1 폰(SM-S931N)에서 #175가 든 앱으로 하루 근무한 뒤 `analysis preview … read`가 늘지 않는지 본다.
- 확인을 마친 항목(Watch8 `green_status` −1, EDA 미수집, 워치 매니페스트 리스너)의 결과는 아래 "Sensor SDK 참고 사항"·"워치·폰 통신 규칙"과 [진행 기록](docs/progress-log.md)에 있다.

## 산출문서와 화면 시안

- 기획서, 요구사항 정의서, DB 요구사항 분석서, 테이블 명세서와 화면 시안의 최신본은 [docs/산출문서/](docs/산출문서/README.md)에 둔다(2026-11-06). 설계를 바꾸면 같은 PR에서 이 폴더의 해당 문서를 고치거나, 고칠 문서를 PR에 적는다. 다른 위치에 산출문서를 따로 두지 않는다.
- 화면 시안: `docs/산출문서/safe-shift-v8.html`(작업자·관리자 화면, 2026-11-17 최신. 계획에 있지만 시안에 없던 화면·동작을 보강함). 문서에서 "safe-shift"는 이 시안을 뜻한다. 시안은 예시 화면이라 계획과 다른 곳은 계획을 따른다. 다르게 구현하는 점은 [산출문서 README](docs/산출문서/README.md) "시안과 다르게 구현하는 점"에 있고, 시안에만 있는 기능·문구 중 '기기 확인' 상태·휴식 5분 단위는 넣었고 '도움이 필요해요'는 넣기로 했으며, 홈의 반응 검사·모든 알림 확인을 작업자에게 알림·점심 시작 때 기기 알림 자동 해제는 넣지 않고, 동의서 전문은 최종 시연 전에 한 번에 고친다(2026-11-26 팀 결정). 앞 시안 `safe-shift-v6.html`은 팀이 v8을 확정할 때까지 비교용으로 남기고, 더 예전 시안(`safe-shift-v3-2.html`~`v5`, 공유되지 않은 v7)은 git 기록에만 남긴다.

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
- 기존 폰 앱은 매니페스트에 등록한 `WearableListenerService`가 동작하지 않아 런타임 `MessageClient` 리스너를 쓴다. 예외로 관리자 워치 '확인'(`/psafety/alert/cancel`)은 매니페스트 등록 `AlertReplyListenerService`로 받는다(2026-11-16, 관리자 폰에는 상시 서비스가 없음). 앱 프로세스를 죽인 뒤에도 5/5 받았다. SOS 2차(2026-11-23)부터 작업자 워치 SOS 요청(`/psafety/sos/request`)도 같은 서비스로 받는다(실행 중 리스너 `WatchLink`와 둘 다 받고 요청 번호로 한 번만 처리).
- 워치는 10단계부터 측정 서비스 리스너와 별도로 매니페스트 등록 `PhoneMessageListenerService`가 알림(`/psafety/alert/show`·`dismiss`), 역할(`/psafety/role`), 측정 되살리기(`ping`·`set_interval`), SOS 진행 상태(`/psafety/sos/state`, SOS 2차)를 받는다. 측정 서비스가 꺼진 관리자 워치도 알림을 받는다.
- 워치에서는 매니페스트 등록 `WearableListenerService`가 동작한다(2026-11-05, SM-R935N). 측정을 끈 상태에서 화면이 켜져 있을 때·꺼져 있을 때 각각 10/10회 받았고, 앱 프로세스가 없을 때도 메시지가 프로세스를 띄웠다(첫 왕복 1,065ms, 이후 중앙값 약 400ms).
- 폰 블루투스를 꺼도 워치가 Wi-Fi에 있으면 `connectedNodes`에 남고 PING은 클라우드 경로로 넘어가 블루투스가 돌아온 뒤에야 답이 온다(2026-11-05). 그래서 연결 판정은 `isNearby`인 기기만 센다. 워치 Wi-Fi까지 꺼진 직후에는 목록에 남아도 전송이 `TARGET_NODE_NOT_CONNECTED`(4000)로 바로 실패한다.
- 폰의 Flutter↔네이티브 워치 채널은 MethodChannel `com.safeshift.app/watch` 하나로 두고, 단계마다 메서드를 추가한다(2026-11-05 결정). 생체 신호 최신값은 EventChannel `com.safeshift.app/watch/vitals` 하나로 보낸다(2026-11-06). 로그인 세션은 MethodChannel `com.safeshift.app/auth`로 따로 둔다(2026-11-09). 토큰 저장과 로그인·갱신·로그아웃은 네이티브 `AuthCore`(`AuthCore.kt`) 한 곳만 하고, Dart `AuthService`와 네이티브 서비스는 이것을 부른다. refresh 토큰은 한 번 쓰면 무효가 되므로 토큰을 따로 저장하거나 갱신하는 코드를 새로 만들지 않는다([phone/README.md](phone/README.md) "로그인"). 기존 앱의 `com.lifecare.p_safety_solution/samsung/...` 채널 이름은 쓰지 않는다. 메시지 경로(`/psafety/...`)는 기존 것을 그대로 쓴다.
- 기존 연결 판정은 10초마다 점검하고 20초 동안 데이터가 없으면 끊김이다. 측정 휴식 15초와 겹치므로 알림용 판정은 60초 유예를 둔다.

## Sensor SDK 참고 사항

- Sensor SDK는 에뮬레이터에서 동작하지 않는다. 실제 Galaxy Watch4 이상이 필요하고, 워치의 Health Platform에서 개발자 모드를 켜야 한다(Health Platform 버전 정보를 여러 번 탭).
- **`green_status` -1 문제는 간헐적으로 다시 나타난다.** 2026-11-09 회복탄력성 수집에서 Galaxy Watch8(RETT)이 측정 시작부터 -1이라 기준선 심박이 전부 무효였고, 워치 재부팅 뒤 정상이었다(11-06 리허설에서는 같은 워치가 전부 0). Watch8은 측정 전에 재부팅하고 첫 수집에서 `ppg_green_status` 분포를 확인한다([기록](Analysis/troubleshooting/2026-11-09_워치8_PPG_무효.md)). 2026-10-22 Galaxy Watch8(SM-L325N, Health Platform 1.7.00.05)에서는 `PPG_CONTINUOUS`의 `green_status`가 항상 -1("상위 우선순위 센서 동작 중")이고 Green 값이 0 근처 잡음, 삼성 HR도 대부분 -10이었다. 2026-10-30·11-03에 Galaxy Watch6 2대와 Watch7로 수집한 CSV에서는 PPG 행 전부(약 10만 행)가 status 0이고 측정 중 25Hz로 들어왔다. Watch8을 다시 쓸 때는 첫 수집에서 `ppg_green_status` 분포를 확인한다.
- **2026-10-30·11-03 수집(Watch6·Watch7)에서 확인한 사항:** EDA 값이 한 건도 없었다(기종 지원 여부 확인 필요). SpO2는 Watch7에서 11건 들어왔지만 값이 모두 0이고 status는 -4 또는 0이었다. 폰 계산 HR1(`hr_raw`)은 전송 주기 8초보다 드물게(간격 중앙값 8~40초) 나왔다. 삼성 HR은 약 1Hz이고, Watch6(11-03)는 74%가 status 1이었다.
- **피부 온도는 미착용 중에도 `temp_status` 0(유효)으로 들어온다**(2026-11-10, Galaxy Watch6). 워치를 벗어 둔 밤사이 15~21°C(주변 온도)가 시간당 30개 들어왔다. 착용 여부는 `wear` 행(착용 상태가 바뀔 때와 착용 중 약 1분마다)으로 판단하고, 온도 상태 코드만 보고 착용 중이라고 보지 않는다. HR은 미착용이면 -3이다.
- **피부 온도는 PPG와 동시에 측정된다**(2026-11-12, Galaxy Watch6, 600초/1초). 피부 온도가 약 1분(57~113초)마다 들어오는 동안 PPG가 25Hz로 끊김 없이 상태 0이었다. PPG를 멈춰야 하는 건 SpO2뿐이다([SpO2 검토](docs/분석관련문서/SpO2_위험알림_검토.md)).
- **측정 주기의 휴식 동안 가속도가 남는지는 기종마다 다르다**(2026-11-12, 600초/1초). Watch6는 휴식 중에도 가속도가 들어왔고 Watch7·Watch8은 가속도도 같이 멈췄다. 수집 앱 숨김 메뉴(설정 → 일반 → 버전 길게 누르기 → 워치 측정 제어 → 쉬는 시간)에서 가속도를 켜면(CSV 1행 `measure_times`에 `rest_keep=acc`) Watch7·Watch8도 측정 쉼 동안 가속도가 25Hz로 들어온다(2026-11-13 확인, 4대 모두 쉼마다 들어옴. 쉼 설정은 1초지만 실제 PPG 공백은 3~5초). 설정을 끈 Watch6에서도 가속도가 남았던 이유는 확인하지 못했다. **PPG를 다시 켜면** 가만히 있을 때 첫 유효 HR 1~10초, 첫 유효 IBI 2~20초 걸렸고, 운동을 막 멈춘 직후에는 HR 27초가 걸렸다. 광학을 껐다 켜는 측정 방식을 정할 때 쓴다([SpO2 검토](docs/분석관련문서/SpO2_위험알림_검토.md) "가속도 연동 모듈 측정안").
- SDK 데이터 특이사항: 화면이 꺼져 있으면 데이터가 배치로 한꺼번에 들어온다. HR 배치에서는 IBI 전체가 첫 데이터 포인트에만 담긴다. 그래서 CSV 줄 시각은 묶음 시작이고, 분석은 박동을 줄 시각부터 앞으로 놓는다(`resilience/ibi.extract_beats`, 2026-11-19 고침. 그 전에는 묶음 끝으로 봐서 약 8초 앞당겨졌다). `hr_status`가 1이면 성공, -2는 움직임, -3은 미착용, -8/-10은 신호 약함이다. 착용 중에도 유효·무효가 몇 초 단위로 섞여 들어오므로(2026-11-06 SM-R935N), 폰은 마지막 유효 값을 30초 유지하고 그동안 유효 값이 없을 때만 신호 약함으로 본다.
- **움직이는 동안 삼성 HR·IBI는 대부분 무효다**(2026-11-10 회복탄력성 수집, Watch8). 박스를 들고 계단을 뛰는 동안 원시 PPG는 25Hz로 빠짐없이 status 0이었지만, 삼성 HR은 57%가 −10(신호 약함)이고 남은 유효 값도 생리적으로 맞지 않게 평평했으며, IBI는 400개 전부 −1이었다. 걸어서 오를 때도 HR 유효 57%, IBI는 97%가 −1. 앉아서 쉬는 동안은 IBI 88~99% 유효. CSV 변환에서 사라지는 것은 없고, 무효는 워치 알고리즘의 판정이다. 그래서 회복 판정은 휴게 중 IBI로 하고, 13단계 최소 안전선(작업 중 심박 기준)은 유효 값이 적을 때 판정 보류로 두는 등 공백을 견디게 설계한다. 원시 PPG로 가속도 기반 움직임 잡음 제거를 시도할 수 있다([기록](Analysis/troubleshooting/2026-11-10_P1_뛰기_HR_무효.md)). **멈춘 뒤에도 워치 HR이 20~40초 늦게 잡힐 수 있다**(2026-11-11, 계단을 오르기만 하고 바로 앉은 4명 중 2명. 내려오고 멈출 때는 1초 안). IBI는 6~12초에 잡혔다(박동이 앞당겨진 옛 시각 기준. 2026-11-19 IBI 묶음을 줄 시각부터 앞으로 놓도록 고친 뒤 계단 세트 48휴식에서 첫 유효 IBI는 멈춘 뒤 중앙 26초로 워치 HR과 비슷하고, 출발 심박 IBI 보완 창은 38초로 늘렸다). 휴게 시작 직후 심박을 쓰는 판정(13단계 HRR60 등)은 워치 HR이 비거나 낮은 값부터 올라오는 구간을 견뎌야 한다([기록](Analysis/troubleshooting/2026-11-11_오르기만_워치HR_늦게_잡힘.md)). **달리기·걷기처럼 규칙적인 움직임은 워치 HR이 잘 나오지만 IBI는 여전히 못 쓴다**(2026-11-15 P1 Watch8, 수집 앱 600초/1초와 삼성 헬스 달리기 모드를 같이 켬). 달리기 75분 동안 HR 유효 95%, IBI 0%(전부 −1, IBI 값이 팔 흔들림 주기와 거의 같음)였고, 오가는 걷기도 HR 96~97%·IBI 2~3%였다. 박스 계단(HR 7~15%)과 다른 건 손을 쓰지 않는 일정한 움직임이라 삼성 알고리즘이 움직임 주기를 빼기 쉬워서로 보인다(추정). 달리기를 마치고 서 있던 13분은 HR이 내내 −10이었다(원인 모름). 운동 모드를 끄고 다시 재서 운동 모드의 영향을 따로 본다([기록](Analysis/troubleshooting/2026-11-15_달리기_자전거_IBI_전부_무효.md))
- **원시 PPG는 상태 코드가 0(유효)이어도 값이 표본 하나 사이에 수십만~200만씩 뛸 때가 있다**(2026-11-18, 11-12·13·16 계단 세트). 30초 창 중 기준선 29%, 휴식 창 43%에 한 번 이상 있었고, 앉아 있을 때도 생긴다(원인 확인 못 함, 밝기·증폭 자동 조정으로 추정). 그대로 대역 필터에 넣으면 거대한 가짜 파형이 되므로, 원시 PPG를 쓰는 코드는 뜀에서 조각을 끊는다(`Analysis/resilience/ppg.py`, [기록](Analysis/troubleshooting/2026-11-18_PPG_상태0_값_뜀.md)). 원시값이 음수인 표본도 37~72%로 흔하다.
- SpO2는 연속 측정이 없고 `SPO2_ON_DEMAND`뿐이다. 다른 광학 센서와 동시에 켜면 서로 간섭하므로 PPG를 끄고 재야 하고, 약 30초 동안 팔을 움직이지 않아야 한다. 기존 코드 기준으로 한 번 시작하면 스스로 멈추지 않아 측정 창이 끝나면 직접 해제한다. 10단계(워치 0.1.14)부터 하루 시간표의 휴식마다 T + 7분에 45초 SpO2 구간을 두고, 손목이 정지해 있을 때만 재며 측정 완료(상태 2, 값 > 0)가 나오면 바로 끈다. 끄지 않으면 완료 뒤에도 초당 약 77개 표본이 계속 나온다(2026-11-16 실기기).

## 수집 생체 신호와 CSV 형식

기존 워치 앱이 수집하고 기존 폰 앱이 CSV로 내보내는 데이터 기준이다. 4단계에서 같은 형식의 디버그용 CSV 내보내기를 유지하고, 13단계 분석기 설계(Python)의 입력으로 쓴다. 파일 이름은 `HALO_<계정>_yyyy-MM-dd_<HHmm>-<HHmm>.csv`이다(2026-11-26부터. 시각은 그날 첫·마지막 측정, 폰 시간대. 워치 이름은 첫 줄 `device_id`). 그 전 파일은 `galaxy_watch_full_yyyy-MM-dd_<워치>_<HHmm>-<HHmm>.csv`이고 분석 스크립트는 둘 다 읽는다. 코드에서 정리하고 `bio_data/`의 실측 CSV로 확인한 내용이다.

| 신호 | CSV 열 | 출처 | 주기 | 유효 조건 |
|---|---|---|---|---|
| PPG Green | `ppg_green[raw]`, `ppg_green_status[code]` | `PPG_CONTINUOUS` | 25Hz | status 0 |
| 3축 가속도 | `acc_x[raw]`, `acc_y[raw]`, `acc_z[raw]` | `ACCELEROMETER_CONTINUOUS` | 25Hz | 상태 코드 없음 |
| 심박(삼성 HR, HR2) | `hr_device[bpm]`, `hr_device_status[code]` | `HEART_RATE_CONTINUOUS` | 약 1Hz | status 1 |
| 박동 간격(IBI) | `ibi_list[ms]`, `ibi_status_list[code]` | `HEART_RATE_CONTINUOUS` | HR과 함께. SM-R935N(2026-11-09) 측정 중 1분에 51~73개 | `;`로 구분된 목록. status 0만 쓴다(분석 파트 기준, 300~2000ms). SM-R935N에서 0이 약 65~77%, 나머지는 대부분 -1이었다 |
| 피부·주변 온도 | `temp_object[degC]`, `temp_ambient[degC]`, `temp_status[code]` | `SKIN_TEMPERATURE_CONTINUOUS`(기본), `SKIN_TEMPERATURE_ON_DEMAND` | 약 120초(측정 주기당 1회, Watch6 실측, SM-R935N 2026-11-06 120초) | status 0 |
| 피부 전도도(EDA) | `eda[uS]`, `eda_status[code]` | `EDA_CONTINUOUS` | 기본 60초 중 30초만 켬. Watch6·Watch7 수집에서는 값 없음. 새 앱은 2026-11-09부터 측정하지 않음 | status 의미 미문서화 |
| 혈중 산소(SpO2) | `spo2[%]`, `spo2_hr[bpm]`, `spo2_status[code]` | `SPO2_ON_DEMAND` | 하루 시간표의 휴식마다 T + 7분에 한 번(10단계, 워치 0.1.14부터). 옛 수집 앱은 재지 않음 | 측정 완료(상태 2, 값 > 0). 옛 수집 파일은 대부분 빈칸이고 값 0·status -4도 있었음 |
| 폰 계산 심박(HR1) | `hr_raw[bpm]` | 폰이 PPG Green으로 계산 | 2초 또는 전송 주기(기본 8초) | 0.5~4Hz 필터, 최근 8초 구간. **옛 수집 앱(0.1.71) 파일에만 있고 새 앱 CSV에는 열이 없다** |
| 폰 계산 HRV | `hrv_rmssd[ms]` | 폰이 HR1의 RR 간격으로 계산 | HR1과 함께 | 최근 RR 60개의 RMSSD, 삼성 IBI는 쓰지 않음. **옛 수집 앱 파일에만 있음** |
| 워치 배터리 | `battery[%]` | `BatteryManager` | 값이 바뀔 때 | |
| 충전 | `charging[flag]` | `BatteryManager` | 배터리 값과 같은 줄 | 새 앱 CSV에만 있음 |
| 착용 | `wear[flag]` | 워치 착용 판정 | 바뀔 때와 착용 중 약 1분마다 | 새 앱 CSV에만 있음 |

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
- 이벤트 기반 전송 시 워치 배터리 지속 **8시간 이상**(2026-11-27 팀 결정: 지금 쓰는 기기(구형·중고 일반 판매용 워치)로는 평가하지 않음. 참고값은 10단계 1차(110분/10분 시간표, 점심 충전 없음) 무선 디버깅을 끈 뒤 완충 시 약 8.5시간)
