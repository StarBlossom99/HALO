# 휴식이 없는 날이 끼면 개인 기준선 학습이 TypeError로 멈춤

개인 기준선(13-B)을 11-12~11-18 데이터로 처음 끝까지 돌리자 P2 11-14(주말 평상시 기록)에서 멈췄다(PR #97 IF '주의' 작업 중). 그전에는 11-12·13·16만 넣어 드러나지 않았다. #87 개인 기준선 코드부터 있던 문제다.

| 증상 | 원인 | 해결 | 재발 방지 |
| --- | --- | --- | --- |
| `TypeError: loop of ufunc does not support argument 0 of type float which has no callable log method` (`learn_baseline`의 `np.log(rmssd_ratio)`) | 라벨이 없는 날은 휴식이 0개라 휴식 요약이 빈 표다. 빈 표의 열은 모두 object이고, 이것을 다른 날 표와 `pd.concat`하면 지표 열 전체가 object가 된다. object 열에 `np.log`를 쓰면 값마다 `.log` 메서드를 찾다가 실패한다 | 휴식이 없는 날은 휴식 기록(`history`)에 붙이지 않고 근무일(`work_days`)로만 센다(`recovery_events.py`). `learn_baseline`은 들어온 표를 `infer_objects()`로 다시 추론해 빈 표가 섞여도 학습한다. 처음(#97)에는 지표·부하·심박 열 목록을 `pd.to_numeric`으로 되돌렸는데, 학습에 새 숫자 열을 쓰면 목록에 없어 다시 object로 남아 열 목록 없이 바꿨다(#101) | 빈 DataFrame을 이어 붙이지 않는다. 이어 붙인 표에 숫자 계산을 하기 전에 dtype을 확인한다. 날짜를 넘어 쌓는 코드(1분 요약 `minutes`, 근무일 표 포함)는 휴식·라벨이 없는 날을 섞어 시험한다. 휴식이 없던 날 뒤에 학습해도 기준선의 `learned_through`는 마지막 근무일(휴식 없던 날 포함)로 적는다(#101) |

## 확인한 방법

- 고친 뒤 실측 11-12~18이 끝까지 돈다(PR #97 본문 "실측").
- 테스트: `tests/test_baseline.py::test_learn_baseline_survives_day_without_rests`(빈 표가 섞인 기록으로 학습), `test_learned_through_is_last_work_day`

## 관련

- PR #97 (`743ed9f`, 처음 수정), PR #101 (`infer_objects`, `learned_through`. #97 추가 리뷰 4·6번)
- 코드: `recovery_events.py` 근무 종료 뒤 학습(`if not ev.empty`), `anomaly/baseline.py` `learn_baseline`
