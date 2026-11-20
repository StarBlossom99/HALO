# 근무 시간표 동안 줄이 하나도 없는 날 휴식 요약이 `TypeError`로 멈춤

Kotlin 이식을 실측 CSV로 비교하면서(11-20) Python 쪽에서 찾은 오류다. 시간표 방식(`--shift-start`)으로 근무 시간 안에 원시 줄이 하나도 없는 날을 돌리면 `recovery_events`가 멈췄다. Kotlin 이식은 같은 날 휴식을 모두 '휴식 미확인'으로 냈다.

| 증상 | 원인 | 해결 | 재발 방지 |
| --- | --- | --- | --- |
| `bio_data/` 10-30 파일(20:39–20:47만 기록)에 09:00–18:00 시간표를 씌우자 `recovery_events`가 `TypeError: '>=' not supported between instances of 'numpy.ndarray' and 'Timestamp'`로 멈춤 | `resilience/metrics.acc_std_bins`가 가속도 줄이 없을 때 숫자 인덱스(`RangeIndex`)의 빈 Series 를 돌려줬다. `recovery_events`의 `acc.index >= r.lo`(휴식 가속도 기록 열)가 시각과 숫자를 비교해 멈춤. 11-16 `walk_stop` 오류([기록](2026-11-16_빈_가속도_walk_stop_오류.md))와 같은 원인인데 그때는 부르는 쪽 한 곳만 막았다 | 빈 결과도 시각 인덱스(`DatetimeIndex([])`)로 돌려주게 `acc_std_bins` 자체를 고침. 부르는 쪽 모두 시각으로 거르거나 `.empty`만 보므로 다른 결과는 바뀌지 않음(테스트 311개 통과) | `tests/test_recovery_events.py::test_schedule_day_without_any_rows_marks_rests_unconfirmed`. 빈 결과를 돌려주는 함수는 정상 결과와 같은 인덱스 종류로 돌려준다 |

## 확인한 방법

- 고친 뒤 같은 10-30 파일의 시간표 하루가 휴식 8번 모두 '휴식 미확인'으로 나오고, Kotlin `AnomalyDay` 결과와 같았다 (`kotlin_fixture.py --real ../bio_data`, `AnalyzerRealDataTest`).
- 제품에서는 근무 중 워치를 켜지 않았거나 연결이 내내 끊긴 날에 해당한다. 그때도 분석기가 멈추지 않고 휴식을 '휴식 미확인'으로 남겨야 한다.

## 관련

- `Analysis/resilience/metrics.py` `acc_std_bins`
- Kotlin `phone/android/app/src/main/kotlin/com/safeshift/app/analysis/Signals.kt` `accStdBins`(빈 결과는 빈 `Bins`)
