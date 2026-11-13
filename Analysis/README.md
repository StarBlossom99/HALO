# Analysis — 회복탄력성 분석 스크립트

갤럭시워치 CSV를 읽어 세트(기준선 → 중량계단 부하 → 회복)를 나누고, 품질·회복 지표를 계산해 현황판 엑셀 `세트기록` 시트에 채운다. 설계 근거는 [분석설계_결정사항.md](../docs/분석관련문서/분석설계_결정사항.md), 수집 절차는 [수집계획.md](../docs/분석관련문서/수집계획.md)에 있다.

수집·분석 중 겪은 문제와 해결 방법은 [troubleshooting/](troubleshooting/README.md)에 문제 하나당 파일 하나로 모은다. 같은 문제가 나면 먼저 거기서 찾는다.

## 환경

- **Python 3.14.7** (2026-11-06 확인, Windows 11)
- 패키지는 [requirements.txt](requirements.txt)에 버전을 고정했다 (pandas 3.1, numpy 2.5, matplotlib 3.11, openpyxl 3.1, PyYAML 6.0, pytest 9.2, scikit-learn 1.9 — 이상 탐지 초안용으로 2026-11-12 추가, 받은 뒤 `pip install -r requirements.txt` 다시 실행)
- 개발은 이 `Analysis/` 폴더 안에서만, 가상환경 `.venv/`를 쓴다

| 할 일 | Windows (PowerShell) | macOS |
|---|---|---|
| 가상환경 만들기 | `cd Analysis; python -m venv .venv` | `cd Analysis; python3 -m venv .venv` |
| 활성화 | `.\.venv\Scripts\Activate.ps1` | `source .venv/bin/activate` |
| 패키지 설치 | `pip install -r requirements.txt` | 같음 |
| 패키지 추가 후 | `pip freeze > requirements.txt` | 같음 |

PowerShell에서 활성화가 막히면 `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`를 한 번 실행한다.

## 하루 처리 순서

1. 워치별 CSV를 `data/<날짜>/`에 넣는다 (예: `data/2026-11-10/`)
2. 처음 한 번 [templates/회복탄력성_수집현황판.xlsx](templates/)를 `Analysis/` 바로 아래로 복사한다 (이 사본에 실제 값이 쌓인다)
3. [config.yaml](config.yaml)에 날짜 → 일차(`days`), 참가자 → 워치(`participants`)를 적는다
4. 실행:

   ```
   python analyze.py data/2026-11-10
   ```

   - `--no-excel`: 현황판에 쓰지 않고 결과만 본다 (처음엔 이걸로 세트 분할부터 확인 권장)
   - `--no-plots`: 그래프 생략
   - 엑셀이 열려 있으면 저장에 실패하므로 닫고 실행한다
5. 콘솔 출력과 `reports/<날짜>/`의 그래프로 세트 분할이 맞는지 확인한다

## 매일 한 세트 (본 수집 뒤, 11-13부터 13단계 시작 전까지)

본 수집 3일(D1~D3) 뒤에도 하루 한 세트(오전, 본인 부하 그대로)를 계속 모은다. 수집한 날을 [config.yaml](config.yaml) `days`에 `"2026-11-13": D4`처럼 순서대로 이어 적으면 된다(빠진 날은 건너뛰고 다음 수집일이 D5).

- 양식에는 본 수집 32세트(5~36행)만 있으므로, `excel.main_days`(기본 D1~D3) 밖 일차의 세트는 `세트기록` 맨 아래에 행을 새로 만든다. 조건(D열)은 `매일`, 서식·수식·입력 검증·조건부 서식은 마지막 행에서 이어 붙인다
- 새 행도 평소 대비(D1_1)와 회복 판정 수식이 돈다. `현황판` 시트 집계(5~36행)에는 섞이지 않는다
- `excel.skip_days`의 세트는 현황판 세트기록에 쓰지 않는다. 지금 값은 D0(11-09)·T1(11-10)·T2(11-11 오전)·R1(11-11 오후 새 방식 리허설) 시범이고, 값은 현황판 `시범_11-09`·`시범_11-10~11` 시트에 정리했다. 세트 ID 일차는 대문자 1개 + 숫자(`D1`, `T1`, `R1` …)

## P1 아침 실내 자전거 (11-10~, 보조 자료)

P1은 매일 아침(7:45 전) 실내 자전거 5km를 타고, 계단 세트와 같은 순서(`안정 앉음` 3분 → `기타` + 메모 `실내자전거` → `휴식` 5분)로 라벨을 누른다. 부하가 매일 같아서 그날 몸 상태에 따른 회복 변동을 보는 보조 자료로 쓴다 (한 사람 데이터라 직업군 기준선 13-A에는 쓰지 않음).

- CSV를 0시부터 뽑으면 계단 세트 CSV에도 자전거 구간이 들어간다. [config.yaml](config.yaml) `labels.skip_memos: [자전거]`가 부하 블록(또는 바로 앞 `안정 앉음` 블록) 메모에 `자전거`가 있는 세트를 빼서, 계단 세트 번호가 밀리지 않는다. 콘솔에 `[참고] … 이 분석에서 뺌`이 뜬다
- 자전거만 따로 보는 CSV는 `data/bike/<날짜>/`에 둔다. `data/<날짜>/` 아래 하위 폴더에 두면 계단 분석에 같이 읽힌다
- 실행 (현황판에 쓰지 않음):

  ```powershell
  .\.venv\Scripts\python analyze.py data/bike --config config.bike.yaml --no-excel
  ```

  [config.bike.yaml](config.bike.yaml)은 `only_memos: [자전거]`로 자전거 세트만 세고, 결과는 `reports/bike/`에 쓴다. 탄 날을 `days`에 `B1, B2 …`로 이어 적는다
- 기록표: `.\.venv\Scripts\python bike_board.py` → `자전거_기록.xlsx`(git 제외). 계단 현황판과 별개다. 자동 칸은 `reports/bike/세트요약.csv`와 부하 중 HR 유효 비율(구간요약), 수기 칸(5km 시간, 저항, 수면, KSS, 피로, 특이사항)은 `data/bike/수기기록.yaml`에서 읽는다. 5km 시간은 `time_5km: "14:24"`처럼 따옴표로 적는다(따옴표가 없으면 YAML이 60진수 864로 읽는데, 코드가 초로 바꿔 받아 주긴 한다). 엑셀에 직접 적은 수기 값은 yaml에 없으면 그대로 둔다. 수식 칸은 평균 속도와 첫날(B1) 대비 HRR60·RMSSD 회복비
- **자세: 핸들을 잡지 않고 워치 찬 팔을 배에 붙이고 탄다**(P1 평소 자세, 11-11부터 고정). 11-10(B1)은 핸들을 잡아 페달 중 IBI 유효가 17%였고, 페달 중 가속도가 걷기 기준에 못 미쳐 회복 시작을 가속도로 찾지 못한다(11-11 규칙 보완 뒤 휴식 버튼 기준). 11-11(B2) 이 자세로 IBI 유효 64%, 가속도 SD가 걷기 기준(300)을 넘어 페달 멈춘 시각이 회복 시작으로 잡혔다. 그래서 B1의 최고 HR·HRR60은 B2 이후와 비교하지 않는다. 자세가 바뀐 날은 수기기록 `note`에 적는다 ([트러블슈팅](troubleshooting/2026-11-10_자전거_핸들_잡기_IBI_부족.md))
- 워치 HR(`hr_device`)은 이 자세에서도 페달 중 유효가 30% 정도라, 페달 중 심박은 IBI 쪽이 더 많이 잡힌다
- 메모를 빼먹으면 자전거가 계단 세트로 잡힌다. 그날은 `set_overrides`에 `"P1 <날짜> <시각> 제외"`로 뺀다

## 세트를 다시 했을 때 (재수집)

망친 세트를 다시 했거나 한 사람만 일정이 밀리면 [config.yaml](config.yaml)의 두 항목으로 처리한다. 고친 뒤 그날 폴더를 다시 실행하면 된다.

| 상황 | config.yaml |
|---|---|
| 오전 세트를 망쳐 같은 오전에 다시 함 | `set_overrides: ["P2 2026-11-09 10:05 제외"]` → 다시 한 세트가 D1_1, 오후가 D1_2 |
| D1_1 을 망쳐 다음 날 오전에 다시 함 (그날 오후 세트는 정상) | `"P2 2026-11-09 10:05 제외"`, `"P2 2026-11-09 16:20 P2_D1_2"`, `"P2 2026-11-10 09:30 P2_D1_1"` |
| P2 만 하루씩 밀림 | `day_overrides: {P2: {"2026-11-11": D1, "2026-11-12": D2}}` |

- 시각은 그 세트의 시작~끝(기준선 시작 ~ 회복 5분 끝) 안이면 되고, 분까지 쓴다. 콘솔에 나오는 세트 시작 시각을 쓰면 된다
- ID 를 지정한 세트와 제외한 세트는 자동 번호에서 빠진다. 나머지는 순서대로 1, 2, 3
- 어느 세트에도 걸리지 않은 줄은 `[경고] … 걸리는 세트가 없음`으로 알려 준다. 형식이 틀린 줄은 실행 전에 오류로 멈춘다
- 같은 세트 ID 가 두 번 나오면 현황판에 쓰지 않고 멈춘다
- 이미 현황판에 잘못 쓴 줄은 바로 지워지지 않는다. 다시 한 세트를 실행하면 그 ID 줄의 값이 새 값으로 바뀐다

**블록 버튼을 못 누른 경우** (예: `안정 앉음`을 켜 둔 채 계단을 탐): `label_fixes`에 `"P3 2026-11-09 10:12:05 10:16:10 선 채 팔 작업"`처럼 적으면 그 구간 줄의 라벨을 바꾼 뒤 세트를 찾는다. 시각은 그 사람 워치의 가속도(10초 SD가 움직임 기준 60을 넘는 첫·마지막 시각)로 정한다. 심박은 오를 때 대부분 무효라 시작 시각을 잡기 어렵다. 보정한 세트는 세트요약 `notes`에 "라벨 보정"이 남는다

## 입력 CSV 처리 규칙

- `utf-8-sig`(BOM), 1번째 줄 `#` 메타(`participant_id`, `device_id` …)는 따로 파싱, 2번째 줄이 헤더
- 열 이름의 단위는 떼고 쓴다 (`hr_device[bpm]` → `hr_device`)
- 시각은 **`time[KST]`(워치 측정 시각)만** 쓴다. `phone_received_time`과 `hrv_rmssd`는 읽자마자 버린다
- 빈칸은 측정 없음이다. forward fill 하지 않는다
- 같은 참가자·같은 날 파일이 여러 개면 합치고, 겹치는 줄은 한 번만 쓴다. 같은 줄 = 시각·측정값이 같은 줄이고 라벨 열은 보지 않으며, 라벨이 있는 줄을 남긴다 (앱의 '이전 데이터 지우기'는 라벨만 지우므로, 다시 내보낸 파일의 앞 구간은 라벨만 빈 같은 줄이다. 그래서 앞서 내보낸 CSV는 지우지 말고 같이 둔다)

## 세트 분할

- 블록 = `label_block` 값이 같은 연속 줄. 라벨이 빈 줄은 건너뛰지만, 빈 줄이 60초(`label_break_s`) 넘게 이어지면 라벨을 끈 것으로 보고 같은 라벨이라도 블록을 나눈다 (11-06 리허설에서 오전·저녁 `안정 앉음`이 9시간짜리 블록 하나로 합쳐졌음)
- 세트는 **부하 블록을 기준**으로 찾는다. 부하 블록 = `선 채 팔 작업`(11-09부터, 메모 없음) 또는 `기타`(11-06 리허설, 메모 `중량계단`). config `labels.load`에 둘 다 있다. 부하 블록 앞이 `안정 앉음`이거나 뒤가 `휴식`이면 세트로 센다 (잠깐 잘못 누른 블록은 제외). `load_memo`를 채우면 그 메모가 있는 블록도 세트로 세고, 메모가 없거나 철자가 다르면 경고를 남긴다. `skip_memos`·`only_memos`로 메모에 따라 세트를 빼거나 그것만 셀 수 있다 (P1 아침 자전거, 위 절)
- 앞뒤 블록이 빠진 세트도 번호를 유지한다 (라벨 불완전으로 경고). 그래서 중단된 세트가 있어도 뒤 세트 번호가 밀리지 않는다
- **연속 세트** (3일차, `안정 앉음` → 부하 → `휴식` → 부하 → `휴식` → 부하 → `휴식`): 부하 바로 앞이 앞 세트의 `휴식`이고 그 휴식이 끝난 뒤 15분(`chain_max_gap_s`) 안에 부하가 시작하면, 앞 세트의 기준선을 이어받는다. 그래서 연속 세트는 모두 첫 세트 기준선을 쓰고 라벨 완전 Y다. 세트요약 `baseline_from`에 어느 세트 기준선인지 적는다
- 세트 번호는 하루 안에서 순서대로 1~4, 세트 ID는 `P1_D1_1`
- 구간
  - 기준선 = `안정 앉음` 블록의 **마지막 3분**
  - 부하 = 부하 블록 전체
  - 회복 = **걷기가 멈춘 시각**(가속도 2초 SD > 300 인 칸이 2칸 이상 연달아 있는 마지막 칸(`walk_min_bins`, 11-11: 앉은 뒤 자세 고치기 한 칸은 뺌), 부하 시작 ~ 휴식 버튼 + 60초 안)부터 **5분**, 휴식 블록 끝을 넘지 않음 (회복 RMSSD는 2~5분). 걷기가 안 보이면 휴식 버튼 시각. 11-10 C안, 근거는 [분석설계_결정사항 2절](../docs/분석관련문서/분석설계_결정사항.md). `windows.rest_anchor: button`이면 **회복 시작만** 휴식 버튼 기준이 되고, 출발 심박 창(회복 시작 −10초 ~ +30초)은 그대로다. 예전 정의(부하 블록 전체 최고)는 되살리지 않는다(예전 값은 git 기록과 `reports/2026-11-10_출발심박_정의비교.md`). 세트요약 `recovery_start`·`rest_anchor_offset_s`(멈춤 − 버튼, 초)
- 세트가 하나도 없으면 "세트 없음"으로 출력하고 현황판은 바꾸지 않는다

## 지표 정의

| 현황판 열 | 지표 | 계산 |
|---|---|---|
| E | 날짜 | 세트 시작 날짜 (워치 시각). 이 칸이 채워져야 설문 완료·유효 세트·회복 판정 수식이 동작한다 |
| F | 시작시각 | 세트 시작 = 기준선 구간 시작 (기준선이 없거나 이어받은 연속 세트는 부하 시작) |
| M | 라벨 완전 | 기준선·부하·회복 블록이 모두 있으면 Y |
| N / O | 배터리 시작·종료 | 세트 시작·끝 시점까지의 마지막 `battery` 값 (값이 바뀔 때만 기록되므로). 단 그 값과 세트 시작 사이에 60초(`battery_gap_s`) 넘는 데이터 공백이 있으면 오래된 값이므로 세트 안 첫 값을 쓴다 |
| J | 착용·연결 비율 | 세트 시간(기준선 시작~회복 5분 끝)을 1초 칸으로 나눠, 센서 값(가속도·PPG·HR)이 들어왔고 미착용(HR status −3)이 아닌 칸의 비율 |
| K | 쓸 수 있는 심박 비율 | 세트 안 HR 줄 중 `hr_device_status = 1`이고 0보다 큰 비율 |
| L | 회복 구간 유효 IBI 비율 | 회복 5분 박동(시각으로 고름, 버튼 전 박동도 포함) 중 status=0이고 300~2000ms인 비율 (엑셀 L4 메모 정의와 같음) |
| P | 기준선 평균 HR | 기준선 3분 유효 HR 평균 |
| Q | 부하 최고 HR (= 출발 심박) | **회복 시작 10초 전 ~ 30초 후**(`peak_before_s`, `peak_after_s`)의 유효 HR을 5개 이동 중앙값으로 다듬은 최고치. 계단 꼭대기 값이 아니라 멈출 때 심박이다 (11-10 C안: 꼭대기 값을 쓰면 걸어 내려오는 2~4분의 회복이 HRR60·회복 소요에 섞임). 멈춘 뒤 30초는 걸음 박자에 잠겨 낮던 HR이 멈춘 뒤 뛰어오르는 경우(11-09) 때문. **멈춘 뒤 10초(`peak_hr_late_s`) 안에 유효 워치 HR이 없으면 같은 창의 IBI 심박(유효 박동 60000/IBI의 5박 이동 중앙값) 최고치를 쓴다**(`peak_use_ibi`, 11-11: 오르기만 하고 앉으면 워치 HR이 20~40초 늦게 잡힘). 세트요약 `load_peak_source`(hr/ibi), `load_peak_hr_watch`, `load_peak_hr_ibi`, `hr_first_after_stop_s` |
| (세트요약만) | 회복 3분 HR, 1분 → 3분 심박 하강 | `recovery_3min_hr`(회복 시작 +180초 ±5초 유효 HR 중앙값), `hr_drop_1to3min` = 1분 HR − 3분 HR. 출발 심박이 필요 없는 보조 지표(11-11). 현황판에는 안 씀. 32세트로 HRR60과 비교해 고른다 |
| R | 회복 1분 HR | 회복 시작 +60초 ±5초 유효 HR 중앙값 |
| S | 기준선 RMSSD | 기준선 3분 유효 IBI로 계산 |
| T | 회복 RMSSD | 회복 시작 2~5분 유효 IBI로 계산 |
| U | 회복 소요(초) | **절반 회복 시간.** 회복 시작(걷기 멈춘 시각)부터, 다듬은 HR이 목표 = 부하 최고 HR − (부하 최고 HR − 기준선 평균 HR) × 0.5 이하가 된 첫 시점 (`recovered_fraction`). 최고점이 회복 시작 뒤(첫 30초)에 오면 최고점 이후부터 찾고, 시간은 그대로 회복 시작부터 잰다 (11-09: 내려오는 동안 워치 HR이 걸음 박자에 잠겨 100~113으로 낮게 찍히다가 멈춘 뒤 140~150으로 뛰어, 휴식 시작 순간이 목표 이하로 잡혀 0초가 나왔음). 5분 안에 못 가면 빈칸 + 세트요약 `notes`에 "미도달". 목표 심박은 세트요약 `recovery_target_hr` |

**IBI 필터** (RMSSD용): ① status=0 → ② 300~2000ms → ③ 직전 유효 박동 대비 ±20% 이내.
③의 "직전 유효 박동"은 ①·②를 통과한 바로 앞 박동이다. ③을 통과한 값만 기준으로 삼으면 한 번 튄 값이 통과했을 때 기준이 거기 고정돼 이후 정상 박동이 모두 탈락한다 (11-06 테스트 11:20:36의 1262ms 뒤로 키보드 구간 유효율이 65% → 44%로 떨어졌다).
블록이 바뀌거나 묶음 사이에 5초 넘는 공백이 있으면 기준을 초기화한다.

**RMSSD**: 같은 블록·같은 연속 구간 안에서 원래 순서상 바로 이웃한 두 유효 박동의 차이만 쓴다. 쌍이 10개 미만이면 계산하지 않는다.

**박동 시각**: CSV 한 줄의 `ibi_list`(약 8초 묶음)는 줄 시각을 마지막 박동 시각으로 보고, 뒤에서부터 IBI를 빼서 각 박동 시각을 추정한다.

**가속도**: 3축 크기의 10초 표준편차. 정지 약 12~30, 타이핑 약 140~330이다. 지금은 그래프와 요약에 움직임 구간(임시 기준 60 초과)을 표시만 하고 IBI를 빼지는 않는다. 기준은 4명 데이터로 다시 정한다.

## 출력

| 위치 | 내용 |
|---|---|
| `회복탄력성_수집현황판.xlsx` `세트기록` | 세트 ID(A열)로 행을 찾아 **CSV 자동 칸(하늘색) E, F, J~U만** 값으로 쓴다. 수기 칸(노란색 G 수면, H KSS, I 피로, V 중단, W 특이사항)과 수식 칸(X~AG)은 건드리지 않는다. 쓰기 전 4행 헤더가 예상과 다르면 중단 |
| `reports/세트요약.csv` | 세트별 전체 지표. 현황판에 없는 값(HRR60, RMSSD 회복률, ±20% 후 IBI 비율, 가속도, 경고)도 들어 있다. 부하 시간 `load_block_s`(블록 길이)·`load_move_s`(블록 안에서 가속도 2초 SD가 움직임 기준 60을 넘은 첫 칸~마지막 칸, 버튼 누른 시각 차이 제외)로 세트끼리 오르내린 속도가 비슷했는지 본다. 다시 실행하면 같은 세트 ID 줄만 바뀐다 |
| `reports/<날짜>/구간요약_<참가자>.csv` | 블록별, 블록 안 연속 데이터 구간별 품질 |
| `reports/<날짜>/<세트ID>.png` | 세트 확인용 그래프 (HR · IBI 유효/버림 · 가속도 10초 SD, 블록 경계, 기준선·회복 구간) |
| `reports/<날짜>/overview_<참가자>.png` | 하루 전체 그래프. 데이터 공백은 빗금 |
| `reports/backup/` | 현황판 저장 직전 사본 |

매핑(`days`, `participants`)이 없는 세트는 `P?_2026-11-06_1`처럼 임시 ID로 요약·그래프만 만들고 현황판에는 쓰지 않는다.

## 개인 기준선 이상 탐지 초안 (13단계 설계용, 2026-11-12)

13단계 분석기에 쓸 두 모델(활동 등급별 마할라노비스 거리, Isolation Forest)의 Python 초안이다. **팀 합의 전 제안**이다. 분석 설계의 메인 판정은 규칙 기반 회복 지수이고, 이 구성을 어디에 쓸지는 아직 정하지 않았다. 폰 Kotlin 초안은 `phone/android/app/src/main/kotlin/com/safeshift/app/analysis/`에 있다(수신 서비스에는 아직 연결하지 않음).

| 파일 | 내용 |
|---|---|
| [anomaly/features.py](anomaly/features.py) | 원시 CSV → 1분 구간 요약(`window_features`): HR 평균, RMSSD, 유효 IBI 비율, 가속도 10초 SD 중앙값 → 활동 등급(정지 < 60 ≤ 가벼움 < 300 ≤ 활동), 제외 사유 |
| [anomaly/models.py](anomaly/models.py) | 마할라노비스(numpy 직접 구현, 상위 5% 다듬기), Isolation Forest(sklearn), 트리 내보내기 |
| [anomaly/rules.py](anomaly/rules.py) | 특징 세트(정지: 심박·RMSSD, 움직임: 심박·ln(1+가속도 SD)), 99% 분위수 기준, 위험 방향, 지속 조건(5분 중 3분) |
| [anomaly/inject.py](anomaly/inject.py) | 이상 주입 시나리오(회복 지연, 심박만, RMSSD만, 이상한 조합, 작업 중 과부하) |
| [anomaly/simulate.py](anomaly/simulate.py) | 실측 분포를 본뜬 가상 8시간 근무일 (실제 성능 근거가 아니라 운영 규모 동작 확인용) |
| [anomaly/fixtures.py](anomaly/fixtures.py) | Kotlin 테스트 기준값(고정 시드 가상 데이터) → `phone/android/app/src/test/resources/anomaly/` |

| 할 일 | Windows (PowerShell) | macOS |
|---|---|---|
| 실측 CSV로 평가 | `.\.venv\Scripts\python anomaly_eval.py ..\bio_data` | `.venv/bin/python anomaly_eval.py ../bio_data` |
| 가상 8시간 × 10일로 평가 | 위 명령 뒤에 `--simulate 10` | 같음 |
| Kotlin 기준값 다시 만들기 | `.\.venv\Scripts\python -m anomaly.fixtures` | `.venv/bin/python -m anomaly.fixtures` |
| Kotlin 테스트 | `cd ..\phone\android; .\gradlew.bat :app:testDebugUnitTest --tests "com.safeshift.app.analysis.*"` | `cd ../phone/android; ./gradlew :app:testDebugUnitTest --tests 'com.safeshift.app.analysis.*'` |

- 평가는 사람별로 하루씩 떼어 두고 나머지 날로 학습한다. 결과는 `reports/anomaly/`(git 제외)에 쓴다
- **Python 코드를 고치면 Kotlin 기준값을 다시 만든다.** `tests/test_anomaly.py`의 `test_phone_fixture_is_current`가 기준값이 오래되면 실패한다
- 2026-11-12 실측 CSV(4명)는 사람·날짜마다 쓸 수 있는 1분 구간이 수십 개뿐이라 모델이 거의 만들어지지 않는다. 8시간 수집 데이터가 쌓이면 다시 돌린다
- 이때 확인한 점: 정지 구간에 "안정 앉음"(심박 SD 4~5)과 "부하 직후 휴식"(평균 10~15bpm 높음)이 섞여 심박 SD가 약 10으로 커진다. 휴게 구간은 경과 시간대별로 나눠 학습해야 한다. 또 회복 지연(심박↑·RMSSD↓)은 평소 두 신호가 함께 움직이는 방향이라 두 모델 모두 덜 민감하다

### 실기기 테스트 (2026-11-13)

위 Kotlin 테스트는 PC의 JVM에서 돈다. [AnomalyDeviceTest.kt](../phone/android/app/src/androidTest/kotlin/com/safeshift/app/analysis/AnomalyDeviceTest.kt)는 폰(ART)에서 두 가지를 본다.

- 같은 기준값으로 폰에서도 Python과 같은 값이 나오는지
- 가상 10근무일(8시간 × 10일, 공백 25% 제외 약 3,600분)로 근무 종료 뒤 재학습 1회(마할라노비스 3개 + IF 2개)와 1분 추론에 걸리는 시간, IF 크기

**주의:** `am instrument`는 실행 중인 SAFE SHIFT 앱 프로세스를 끝내므로 워치 수신이 멈춘다. 근무·수집 중이 아닐 때 돌리고, 끝나면 앱을 다시 연다. `gradlew connectedDebugAndroidTest`는 끝나고 앱을 지워 폰 DB(측정값·로그인)가 사라지므로 쓰지 않는다. 테스트는 앱 APK 안의 분석 코드를 쓰므로, 이 브랜치로 빌드한 앱을 `-r`(데이터 유지)로 먼저 깐다.

macOS (저장소 맨 위 폴더에서):

```
cd phone; flutter build apk --debug; adb install -r build/app/outputs/flutter-apk/app-debug.apk
cd android; ./gradlew :app:assembleDebugAndroidTest
adb install -r -t ../build/app/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class com.safeshift.app.analysis.AnomalyDeviceTest com.safeshift.app.test/androidx.test.runner.AndroidJUnitRunner
adb uninstall com.safeshift.app.test
```

Windows (PowerShell): 같은 순서로, 두 번째 줄만 `cd android; .\gradlew.bat :app:assembleDebugAndroidTest`, 경로 구분자는 `\`로 바꾼다.

- 결과는 `am instrument` 출력과 `adb logcat -s AnomalyDevice`에 `[AnomalyDevice]`로 찍힌다(기기 이름, 재학습 첫 회·이후 중앙값, 부분별 시간, 1분 추론 시간, IF 노드 수)
- 재학습이 30초를 넘거나 1분 추론이 50ms를 넘으면 실패한다(근무 종료 뒤 한 번에 끝나고 수신 서비스를 막지 않는지만 보는 넉넉한 기준)
- 입력은 모두 고정 시드 가상 데이터다

## 테스트

```
python -m pytest -q
```

- 정답을 아는 합성 세트 CSV([tests/synth.py](tests/synth.py))로 세트 분할, 각 지표, 엑셀에서 허용한 칸만 바뀌는지 확인한다
- `data/test/`의 11-06 사전 테스트 CSV가 있으면 "세트 없음" 처리와 구간별 유효 IBI 비율도 확인한다 (없으면 건너뜀)

11-06 사전 테스트 CSV 결과 (`python analyze.py data/test --config config.test.yaml --no-excel`):

| 구간 | 상태 | 유효 IBI (status·범위) | ±20%까지 | 참고값 |
|---|---|---|---|---|
| 11:00:14–11:01:59 | 노트북 사용 중 | 31% | 26% | 약 31% |
| 11:14:32–11:18:00 | 손 정지 | 91% | 89% | 약 91% |
| 11:18:00–11:21:17 | 키보드·손동작 | 64% | 54% | 약 65% |

- 11:02~11:14 연동 해제 공백(752초) 때문에 `안정 앉음` 블록 전체의 착용·연결 비율은 28%다
- 가속도 10초 SD 중앙값: 손 정지 16, 키보드 142

## Git

- `data/`(생체 원시 CSV), `reports/`, `.venv/`, `Analysis/회복탄력성_수집현황판.xlsx`(실제 값이 들어간 사본)는 [.gitignore](.gitignore)로 뺐다
- 저장소에는 빈 양식 [templates/회복탄력성_수집현황판.xlsx](templates/)만 둔다
