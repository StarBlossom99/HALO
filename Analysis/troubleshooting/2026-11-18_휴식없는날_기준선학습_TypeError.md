# 휴식 없는 날이 끼면 개인 기준선 학습이 TypeError로 멈춤

11-18 IF '주의'를 만들며(PR #97) 실측 11-12~18을 `recovery_events.py`로 처음 끝까지 돌렸더니, 주말 11-14에서 `learn_baseline`이 `TypeError`로 멈췄다. #87 개인 기준선 코드부터 있던 문제다.

| 증상 | 원인 | 해결 | 재발 방지 |
| --- | --- | --- | --- |
| `recovery_events.py data/...`(11-12~18)가 11-14를 읽은 뒤 근무 종료 뒤 학습에서 `TypeError`로 멈췄다. 11-13까지는 정상 | 11-14·15는 라벨이 없어 휴식이 0개라 휴식 요약이 빈 표였다. 이 빈 표도 작업자 기록(`history`)에 이어 붙였는데, 열만 있는 빈 표와 이어 붙이면 지표 열(`rmssd_ratio` 등)이 숫자가 아닌 object가 된다. 그 열로 평균·로그를 구하다 멈췄다 (오류 메시지 원문은 남기지 않음) | 휴식이 없는 날은 `history`에 넣지 않고 근무일(`work_days`)로만 센다(`recovery_events.py`). `learn_baseline`은 들어온 표를 `infer_objects()`로 다시 추론해, 빈 표가 섞여도 학습한다. 처음에는 지표 열 목록을 `to_numeric`으로 되돌렸는데, 새 숫자 열을 쓰면 목록에 없어 다시 object로 남아 열 목록 없이 바꿨다(PR #97 추가 리뷰 6번) | 빈 표를 이어 붙이는 다른 곳(1분 요약 `minutes`, 근무일 표)도 같은 문제가 날 수 있다. 날짜별 표를 쌓을 때는 빈 표를 넣지 않는다. 휴식이 없던 날 뒤에 학습해도 기준선의 `learned_through`는 마지막 근무일(휴식 없던 날 포함)로 적는다 |

## 확인한 방법

- 고친 뒤 실측 11-12~18이 끝까지 돈다(PR #97 본문 "실측").
- 테스트: `tests/test_baseline.py::test_learn_baseline_survives_day_without_rests`(빈 표가 섞인 기록으로 학습), `test_learned_through_is_last_work_day`

## 관련

- 코드: `recovery_events.py` 근무 종료 뒤 학습(`if not ev.empty`), `anomaly/baseline.py` `learn_baseline`
- PR #97(처음 수정), #97 추가 리뷰 4·6번(후속 PR)
