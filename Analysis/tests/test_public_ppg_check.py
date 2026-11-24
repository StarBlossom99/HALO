"""GalaxyPPG 정확도 검증(public_ppg_check.py) 테스트. 데이터셋 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from public_ppg_check import (best_lag, match_beats, polar_hr_at, rr_beats, samsung, samsung_hr_error, valid_ratio,
                              win_rmssd)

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


def test_polar_hr_at_nearest_within_tolerance():
    t, ibi = _rr([1000] * 10)                                # 60bpm, 1초마다
    b = rr_beats(pd.Series(t), ibi, IBI)
    phr = pd.DataFrame({"t": b["t"], "hr_device": 60000.0 / b["ibi"], "usable": b["valid"]})
    q = pd.Series([T0 + pd.Timedelta(seconds=5.4), T0 + pd.Timedelta(seconds=30)])
    v = polar_hr_at(phr, q)
    assert v[0] == pytest.approx(60.0) and np.isnan(v[1])   # 30초는 마지막 박동(10초)에서 2초 넘게 멂


def test_samsung_hr_error_only_usable_rows():
    t, ibi = _rr([1000] * 20)
    b = rr_beats(pd.Series(t), ibi, IBI)
    phr = pd.DataFrame({"t": b["t"], "hr_device": 60000.0 / b["ibi"], "usable": b["valid"]})
    shr = pd.DataFrame({"t": [T0 + pd.Timedelta(seconds=s) for s in (3, 4, 5)], "hr_device": [65.0, 0.0, 58.0],
                        "usable": [True, False, True]})
    e = samsung_hr_error(shr, phr, T0, T0 + pd.Timedelta(seconds=10))
    assert e["diff"].iloc[0] == pytest.approx(5.0) and np.isnan(e["diff"].iloc[1]) and e["diff"].iloc[2] == pytest.approx(-2.0)


def test_lag_and_match_with_unsorted_beats():
    # PR #136 리뷰: IBI 묶음이 다음 줄 시각을 넘으면 박동 순서가 뒤섞인다. 섞어 넣어도 정렬한 것과 같은 지연·짝
    rng = np.random.default_rng(1)
    ibi = 800 + np.cumsum(rng.normal(0, 15, 600)).clip(-200, 200)
    t, ibi = _rr(ibi)
    ref = rr_beats(pd.Series(t), ibi, IBI)
    src = ref.assign(t=ref["t"] + pd.Timedelta(seconds=2))
    spans = [(ref["t"].iloc[10], ref["t"].iloc[-10])]
    order = rng.permutation(len(src))
    lag, corr = best_lag(src.iloc[order], ref.iloc[order], spans, max_lag=4)
    assert lag == pytest.approx(2.0, abs=0.06) and corr > 0.99
    m = match_beats(src, ref.iloc[order], lag, spans)
    assert m["matched"].mean() > 0.99 and m["err_ms"].abs().max() < 1e-6


def test_match_skips_invalid_reference_beat():
    # PR #136 리뷰: Polar 가 박동을 놓친 곳(1,600ms, ±20% 탈락)과 짝지으면 출처 오차로 세진다 → 짝짓지 않음
    t, ibi = _rr([800] * 30 + [1600] + [800] * 30)
    ref = rr_beats(pd.Series(t), ibi, IBI)
    assert not ref["valid"].iloc[30]
    src = ref.assign(ibi=800.0, valid=True)            # 출처는 같은 자리에서 800ms 로 잡음
    m = match_beats(src, ref, 0.0, [(ref["t"].iloc[0], ref["t"].iloc[-1] + pd.Timedelta(seconds=1))])
    bad = ~ref["valid"].to_numpy()                     # 1,600ms 와 그다음 박동(±20% 비교 기준이 1,600)
    assert bad.sum() == 2
    assert (m["matched"].to_numpy() == ~bad).all() and m["err_ms"].isna().to_numpy()[bad].all()
    assert m["err_ms"].dropna().abs().max() == 0       # 고치기 전에는 −800ms 오차가 섞였다


def test_summarize_empty_does_not_crash(capsys):
    # PR #136 리뷰: --only 로 없는 참가자 등 → 빈 표에서 KeyError 로 멈췄다
    from public_ppg_check import summarize
    summarize(pd.DataFrame(), pd.DataFrame(), pd.DataFrame())
    out = capsys.readouterr().out
    assert "휴식 없음" in out and "칸 없음" in out
