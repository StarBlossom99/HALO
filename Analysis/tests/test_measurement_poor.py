"""연속 품질 보류 → 측정 불량(anomaly/measurement_poor.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd

from anomaly.measurement_poor import (CLOSE, CLOSE_DAY_END, CLOSE_REST, CLOSE_REWEAR, GUIDE, OPEN, PoorSettings,
                                      decided_at, measurement_poor, rewear_time)
from anomaly.recovery import (HOLD, HOLD_CONTACT, HOLD_IRREGULAR, HOLD_OFF_WRIST, LEARNING, LOW_LOAD, NO_REST, NORMAL)

D = pd.Timestamp("2026-11-19")
END = D + pd.Timedelta(hours=18)

# 휴식 종류 → (verdict, hold_reason, judgeable)
KIND = {
    "contact": (HOLD, HOLD_CONTACT, False),
    "irregular": (HOLD, HOLD_IRREGULAR, False),
    "off": (HOLD, HOLD_OFF_WRIST, False),
    "norest": (NO_REST, "", False),
    "lowload": (LOW_LOAD, "", False),
    "nobase": ("", "", False),        # 근무 시작 기준선 없음 (대체 기준선도 없음)
    "ok": (NORMAL, "", True),
    "learning": (LEARNING, "", True),
}


def events(*kinds: str) -> pd.DataFrame:
    """한 시간마다 휴식 하나 (09:00, 10:00, …). 채점 구간 = 회복 시작(T + 1분) ~ + 310초."""
    rows = []
    for i, k in enumerate(kinds):
        t = D + pd.Timedelta(hours=9 + i)
        verdict, hold, judgeable = KIND[k]
        rows.append({"rest_no": i + 1, "rest_time": t,
                     "recovery_start": pd.NaT if k == "norest" else t + pd.Timedelta(minutes=1),
                     "scored_s": np.nan if k == "norest" else 310.0,
                     "verdict": verdict, "hold_reason": hold, "judgeable": judgeable})
    return pd.DataFrame(rows)


def beats(start: pd.Timestamp, seconds: int, valid_every: int = 1, rate_s: float = 1.0) -> pd.DataFrame:
    """start 부터 rate_s 초마다 박동. valid_every 번째마다 무효 (1 이면 모두 유효)."""
    n = int(seconds / rate_s)
    t = [start + pd.Timedelta(seconds=i * rate_s) for i in range(n)]
    valid = [valid_every == 1 or (i % valid_every) != 0 for i in range(n)]
    return pd.DataFrame({"t": t, "valid": valid})


def actions(p: pd.DataFrame) -> list[tuple]:
    return [(a, None if pd.isna(r) else int(r), w) for a, r, w in zip(p["action"], p["rest_no"], p["why"])]


def test_guide_at_second_and_open_at_third_quality_hold():
    p = measurement_poor(events("contact", "irregular", "contact", "contact"), None, END)
    assert actions(p) == [(GUIDE, 2, HOLD_IRREGULAR), (OPEN, 3, HOLD_CONTACT), (CLOSE, None, CLOSE_DAY_END)]
    assert list(p["streak"]) == [2, 3, 0]
    assert p.iloc[1]["at"] == D + pd.Timedelta(hours=11, minutes=1, seconds=310)   # 판정 시각 = 채점 구간 끝
    assert p.iloc[2]["at"] == END


def test_judged_rest_resets_streak_and_closes():
    # 보류 2 → 판정 휴식(학습 중도 판정 휴식) → 보류 2: 3번 연속이 아니라 열리지 않음
    p = measurement_poor(events("contact", "contact", "learning", "contact", "contact"), None, END)
    assert [a for a, _, _ in actions(p)] == [GUIDE, GUIDE]
    p = measurement_poor(events("contact", "contact", "contact", "ok"), None, END)
    assert actions(p)[-1] == (CLOSE, 4, CLOSE_REST)


def test_off_wrist_no_rest_low_load_no_baseline_neither_count_nor_break():
    p = measurement_poor(events("contact", "off", "norest", "contact", "lowload", "nobase", "contact"), None, END)
    assert actions(p) == [(GUIDE, 4, HOLD_CONTACT), (OPEN, 7, HOLD_CONTACT), (CLOSE, None, CLOSE_DAY_END)]


def test_rewear_one_minute_closes_before_next_rest():
    ev = events("contact", "contact", "contact", "contact")
    opened = decided_at(ev.iloc[2])
    # 연 뒤 10분에 다시 차고 2분 동안 유효 박동 → 열린 시각 + 10분 + 1분 무렵에 닫힘, 셈 0 이라 4번째 보류는 1번째
    b = beats(opened + pd.Timedelta(minutes=10), 120)
    p = measurement_poor(ev, b, END)
    assert actions(p) == [(GUIDE, 2, HOLD_CONTACT), (OPEN, 3, HOLD_CONTACT), (CLOSE, None, CLOSE_REWEAR)]
    close_at = p.iloc[2]["at"]
    assert opened + pd.Timedelta(minutes=10) < close_at <= opened + pd.Timedelta(minutes=11, seconds=1)


def test_rewear_needs_70_percent_and_enough_beats():
    after = D + pd.Timedelta(hours=9)
    # 3번째마다 무효 = 67% → 닫지 않음, 4번째마다 무효 = 75% → 닫음
    assert rewear_time(beats(after + pd.Timedelta(seconds=1), 180, valid_every=3), after, None) is None
    assert rewear_time(beats(after + pd.Timedelta(seconds=1), 180, valid_every=4), after, None) is not None
    # 박동이 1분에 30개(2초마다)뿐이면 모두 유효여도 보지 않음 (하한 40)
    assert rewear_time(beats(after + pd.Timedelta(seconds=1), 180, rate_s=2.0), after, None) is None
    assert rewear_time(beats(after + pd.Timedelta(seconds=1), 180, rate_s=2.0), after, None,
                       PoorSettings(rewear_min_beats=25)) is not None


def test_rewear_window_starts_after_open_time():
    after = D + pd.Timedelta(hours=9)
    b = beats(after - pd.Timedelta(seconds=50), 70)   # 대부분 열리기 전 박동: 연 뒤 20초뿐이라 1분이 안 됨
    assert rewear_time(b, after, None) is None


def test_empty_events():
    assert measurement_poor(events(), None, END).empty
