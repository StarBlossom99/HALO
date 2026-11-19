"""GalaxyPPG 정확도 검증(public_ppg_check.py) 테스트. 데이터셋 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from public_ppg_check import best_lag, match_beats, rr_beats, samsung, valid_ratio, win_rmssd

IBI = {"min_ms": 300, "max_ms": 2000, "max_change": 0.20, "max_chunk_gap_s": 5}
T0 = pd.Timestamp("2024-03-19 01:00:00")


def _rr(ibi):
    ibi = np.asarray(ibi, float)
    return T0 + pd.to_timedelta(np.cumsum(ibi), unit="ms"), ibi


def test_rr_beats_filters_and_breaks_on_gap():
    t, ibi = _rr([800, 820, 2500, 810, 800, 400, 805])      # 2500 범위 밖, 400 은 ±20% 밖
    t = pd.Series(t)
    t.iloc[4:] += pd.Timedelta(seconds=5)                    # 4번째 박동 앞에 5초 빈 곳 → 새 구간
    b = rr_beats(t, ibi, IBI)
    # 400 은 범위 안이라 ±20% 에서 떨어져도 다음 비교 기준이 된다(apply_filters 와 같음) → 805 도 빠짐
    assert b["valid"].tolist() == [True, True, False, True, True, False, False]
    assert b["seg"].iloc[3] == b["seg"].iloc[0] and b["seg"].iloc[4] > b["seg"].iloc[3]


def test_window_rmssd_and_valid_ratio():
    ibi = np.tile([800, 820], 30)                            # 이웃 차이 ±20 → RMSSD 20
    t, ibi = _rr(ibi)
    b = rr_beats(pd.Series(t), ibi, IBI)
    assert win_rmssd(b, T0, T0 + pd.Timedelta(minutes=2)) == pytest.approx(20.0)
    assert valid_ratio(b, T0, T0 + pd.Timedelta(minutes=2)) == 1.0
    assert np.isnan(win_rmssd(b, T0, T0 + pd.Timedelta(seconds=5)))   # 10쌍 미만


def test_samsung_start_placement(tmp_path):
    # 줄 시각 T0 에 [1000, 1000, 1000] 묶음 → start: T0+1, +2, +3초 / end: T0−2, −1, 0초
    ms = int(T0.value // 10**6)
    pd.DataFrame({"timestamp": [ms, ms + 1000], "hr": [60, 60], "hrStatus": [1, 1],
                  "ibi": ["[1000, 1000, 1000]", "[]"], "ibiStatus": ["[0, 0, 0]", "[]"]}).to_csv(tmp_path / "HR.csv", index=False)
    _hr, start = samsung(tmp_path / "HR.csv", IBI, "start")
    _hr, end = samsung(tmp_path / "HR.csv", IBI, "end")
    assert [(x - T0).total_seconds() for x in start["t"]] == [1.0, 2.0, 3.0]
    assert [(x - T0).total_seconds() for x in end["t"]] == [-2.0, -1.0, 0.0]


def test_lag_and_match_recover_shift():
    rng = np.random.default_rng(0)
    ibi = 800 + np.cumsum(rng.normal(0, 15, 600)).clip(-200, 200)
    t, ibi = _rr(ibi)
    ref = rr_beats(pd.Series(t), ibi, IBI)
    src = ref.assign(t=ref["t"] + pd.Timedelta(seconds=3))   # 출처 시각이 3초 늦음
    spans = [(ref["t"].iloc[10], ref["t"].iloc[-10])]
    lag, corr = best_lag(src, ref, spans, max_lag=6)
    assert lag == pytest.approx(3.0, abs=0.06) and corr > 0.99
    m = match_beats(src, ref, lag, spans)
    assert m["matched"].mean() > 0.99 and m["err_ms"].abs().max() < 1e-6
