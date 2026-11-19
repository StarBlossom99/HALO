# 휴식이 없는 날이 끼면 개인 기준선 학습이 TypeError로 멈춤

개인 기준선(13-B)을 11-12~11-18 데이터로 처음 끝까지 돌리자 P2 11-14(주말 평상시 기록)에서 멈췄다. 그전에는 11-12·13·16만 넣어 드러나지 않았다.

| 증상 | 원인 | 해결 | 재발 방지 |
| --- | --- | --- | --- |
| `TypeError: loop of ufunc does not support argument 0 of type float which has no callable log method` (`learn_baseline`의 `np.log(rmssd_ratio)`) | 라벨이 없는 날은 휴식이 0개라 휴식 요약이 빈 표다. 빈 표의 열은 모두 object이고, 이것을 다른 날 표와 `pd.concat`하면 지표 열 전체가 object가 된다. object 열에 `np.log`를 쓰면 값마다 `.log` 메서드를 찾다가 실패한다 | 학습할 때 지표·부하·심박 열을 `pd.to_numeric`으로 되돌린다. 휴식이 없는 날은 휴식 기록에 붙이지 않고 근무일로만 센다(`recovery_events.py`) | 빈 DataFrame을 이어 붙이지 않는다. 이어 붙인 표에 숫자 계산을 하기 전에 dtype을 확인한다. 날짜를 넘어 쌓는 코드는 휴식·라벨이 없는 날을 섞어 시험한다 |

## 관련

- PR #97 (`743ed9f`), 테스트 `test_learn_baseline_survives_day_without_rests`
