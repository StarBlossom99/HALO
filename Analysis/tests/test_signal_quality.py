"""원시 PPG 박동(resilience/ppg.py)과 신호 품질 지도(anomaly/quality.py) 테스트. 실측 CSV 없이 돈다.

합성 PPG: 25Hz, 위상 = 심박 적분, 박동마다 값이 한 번 내려가는 파형 (tests/synth.py 의 ppg=True 와 같은 꼴).
"""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.quality import QualitySettings, covered_ratio, fixed_minute_cover, quality_map, summarize
from resilience.metrics import hr_series
from resilience.ppg import detect_beats, jumps, ppg_samples
from tests.synth import make_csv

T0 = pd.Timestamp("2026-11-18 10:00:00")
FS = 25


def ppg_rows(seconds: float, bpm: float = 72.0, t0: pd.Timestamp = T0) -> pd.DataFrame:
    """PPG 만 있는 줄 (가속도·HR 은 빈칸)."""
    n = int(seconds * FS)
    s = np.arange(n) / FS
    phi = 2 * np.pi * bpm / 60 * s
    x = 50000 - 3000 * np.sin(phi) - 1000 * np.sin(2 * phi + 0.8)
    return pd.DataFrame({"t": t0 + pd.to_timedelta(s, unit="s"), "ppg_green": x, "ppg_green_status": 0.0,
                         "acc_x": np.nan, "acc_y": np.nan, "acc_z": np.nan,
                         "hr_device": np.nan, "hr_device_status": np.nan, "label_block": ""})


def add_acc(rows: pd.DataFrame, seconds: float, amp: float = 15.0, moving: tuple[float, float] | None = None):
    """5Hz 가속도 줄을 더함. moving=(a, b) 초 구간은 크게 흔듦 (2초 SD 가 걷기 기준 300 을 넘음)."""
    s = np.arange(int(seconds * 5)) / 5
    a = np.where((s >= moving[0]) & (s < moving[1]), 800.0, amp) if moving else np.full(len(s), amp)
    acc = pd.DataFrame({"t": T0 + pd.to_timedelta(s, unit="s"), "acc_x": 10.0, "acc_y": 20.0,
                        "acc_z": 4000 + a * np.sin(np.arange(len(s)) * 1.3)})
    return pd.concat([rows, acc], ignore_index=True).sort_values("t", ignore_index=True)


def add_hr(rows: pd.DataFrame, seconds: float, bpm: float):
    hr = pd.DataFrame({"t": T0 + pd.to_timedelta(np.arange(int(seconds)) + 0.5, unit="s"), "hr_device": bpm,
                       "hr_device_status": 1.0})
    return pd.concat([rows, hr], ignore_index=True).sort_values("t", ignore_index=True)


def ibi_beats(seconds: float, invalid: list[tuple[float, float]] = (), bpm: float = 72.0) -> pd.DataFrame:
    """삼성 IBI 박동 표 흉내 (t, valid). invalid 구간 안 박동은 valid=False."""
    t = np.arange(0, seconds, 60 / bpm)
    bad = np.zeros(len(t), dtype=bool)
    for a, b in invalid:
        bad |= (t >= a) & (t < b)
    return pd.DataFrame({"t": T0 + pd.to_timedelta(t, unit="s"), "ibi": 60000 / bpm, "valid": ~bad})


def end(sec: float) -> pd.Timestamp:
    return T0 + pd.Timedelta(seconds=sec)


# ---------------------------------------------------------------- 박동 검출

def test_detect_beats_clean_signal():
    b = detect_beats(ppg_samples(ppg_rows(60, 72)))
    v = b[b["valid"]]
    assert 68 <= len(b) <= 72
    assert v["ppi"].median() == pytest.approx(833.3, abs=3)
    assert len(v) >= len(b) - 2   # 조각 첫 박동(간격 없음)만 빠짐


def test_peak_interpolation_beats_sample_grid():
    """77bpm = 779ms 는 25Hz 표본 간격(40ms)의 정수배가 아니다. 보간이 없으면 PPI 가 760/800 으로 번갈아 SD 약 20ms."""
    v = detect_beats(ppg_samples(ppg_rows(60, 77)))
    v = v[v["valid"]]
    assert v["ppi"].median() == pytest.approx(779.2, abs=3)
    assert v["ppi"].std() < 5


def test_jump_splits_run_and_no_fake_beats():
    rows = ppg_rows(60)
    rows.loc[rows["t"] >= end(30), "ppg_green"] += 500000   # 30초에 값이 뜀 (11-16 P4 휴식 3 같은 꼴)
    s = ppg_samples(rows)
    j = jumps(s)
    assert j.sum() == 1 and s["t"][j].iloc[0] == end(30)
    b = detect_beats(s)
    assert b["run"].nunique() == 2
    assert b.loc[b["valid"], "ppi"].between(800, 870).all()


def test_bad_status_and_zero_are_not_used():
    rows = ppg_rows(60)
    rows.loc[(rows["t"] >= end(20)) & (rows["t"] < end(25)), "ppg_green_status"] = -1
    rows.loc[(rows["t"] >= end(40)) & (rows["t"] < end(41)), "ppg_green"] = 0
    b = detect_beats(ppg_samples(rows))
    assert b["run"].nunique() == 3
    assert not ((b["t"] > end(20.5)) & (b["t"] < end(24.5))).any()


# ---------------------------------------------------------------- 창 품질

def test_window_count_and_clean_windows_are_good():
    rows = add_hr(add_acc(ppg_rows(120), 120), 120, 72)
    qm = quality_map(rows, T0, end(120), ibi_beats(120), hr_series(rows), QualitySettings(win_s=30, step_s=10))
    assert len(qm) == 10                      # 0, 10, … 90초 시작
    assert qm["good_ppg"].all() and qm["good_ibi"].all()
    assert qm["hr_diff"].abs().max() < 3
    assert (qm["ppg_gap_s"] == 0).all() and (qm["ppg_jump_s"] == 0).all()


def test_short_interval_has_no_windows():
    rows = ppg_rows(20)
    qm = quality_map(rows, T0, end(20), ibi_beats(20), hr_series(rows))
    assert qm.empty
    assert summarize(qm, T0, end(20), ibi_beats(20))["win_n"] == 0


def test_gap_flat_jump_reasons():
    rows = ppg_rows(120)
    rows = rows[~((rows["t"] >= end(40)) & (rows["t"] < end(55)))]                 # 15초 빔
    rows.loc[(rows["t"] >= end(80)) & (rows["t"] < end(92)), "ppg_green"] = 50000.0   # 12초 평평
    rows = add_acc(rows, 120)
    qm = quality_map(rows, T0, end(120), ibi_beats(120), hr_series(rows)).set_index("start")
    w = qm.loc[end(30)]                       # [30, 60): 15초 빔
    assert w["ppg_gap_s"] == 15 and "bad_signal" in w["reasons"]
    w = qm.loc[end(70)]                       # [70, 100): 12초 평평
    assert w["ppg_flat_s"] == 12 and "bad_signal" in w["reasons"]
    assert qm.loc[end(0), "good_ppg"]


def test_no_ppg_when_more_than_half_missing():
    rows = add_acc(ppg_rows(60).iloc[: 10 * FS], 60)   # 처음 10초만 PPG
    qm = quality_map(rows, T0, end(60), ibi_beats(60), hr_series(rows))
    assert qm.loc[qm["start"] == end(30), "reasons"].iloc[0] == "no_ppg"


def test_hr_mismatch_and_moving():
    rows = add_hr(add_acc(ppg_rows(60), 60, moving=(30, 60)), 60, 140)   # PPG 72, 워치 140, 뒤 30초 걸음
    qm = quality_map(rows, T0, end(60), ibi_beats(60), hr_series(rows)).set_index("start")
    assert "hr_mismatch" in qm.loc[end(0), "reasons"] and "moving" not in qm.loc[end(0), "reasons"]
    assert "moving" in qm.loc[end(30), "reasons"]


def test_sliding_keeps_more_than_fixed_minutes():
    """40~80초 IBI 무효: 1분 칸 두 개가 모두 유효 67% 라 통째로 버려지지만, 30초 창은 0~40·80~120초를 살린다."""
    ib = ibi_beats(120, invalid=[(40, 80)])
    rows = add_acc(ppg_rows(120), 120)
    qm = quality_map(rows, T0, end(120), ib, hr_series(rows))
    assert fixed_minute_cover(ib, T0, end(120)) == 0
    assert covered_ratio(qm, T0, end(120), "good_ibi") == pytest.approx(80 / 120)
    s = summarize(qm, T0, end(120), ib)
    assert s["cover_ibi_fixed60"] == 0 and s["cover_ibi"] == pytest.approx(80 / 120)


# ---------------------------------------------------------------- 실행 파일

def test_signal_quality_cli_on_synthetic_set(tmp_path):
    from signal_quality import main
    csv = make_csv(tmp_path / "s.csv", starts=("09:00:00",), ppg=True)
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    assert main([str(csv), "--config", str(cfg), "--out", str(tmp_path / "o")]) == 0
    iq = pd.read_csv(tmp_path / "o" / "구간품질.csv")
    assert list(iq["kind"]) == ["BASELINE", "REST"]
    base, rest = iq.iloc[0], iq.iloc[1]
    assert base["good_ppg_ratio"] == 1 and base["cover_ppg"] > 0.95
    assert rest["score_cover_ppg"] > 0.95      # 채점 구간(회복 시작 ~ 휴식 끝)은 가만히 앉아 PPG 깨끗
    assert "moving" in rest["top_reasons"]      # 휴식 창 앞 2분은 부하(큰 흔들림)
    # 유효 박동 비율 열: 합성 기준선은 깨끗해 PPG 거의 전부 유효, 채점 구간 삼성 IBI 는 10번째마다 −1 이라 약 90%
    assert base["ppg_valid_ratio"] > 0.95 and rest["score_ppg_valid_ratio"] > 0.9
    assert abs(rest["recovery_ibi_valid_ratio"] - 0.9) < 0.05 and 0 < base["ibi_valid_ratio"] <= 1
    assert pd.isna(base["score_ppg_valid_ratio"])     # 기준선 행에는 채점 구간이 없음
    assert list((tmp_path / "o").glob("*_창품질.csv"))


def test_rest_viewer_cli_draws(tmp_path):
    from rest_viewer import main
    csv = make_csv(tmp_path / "s.csv", starts=("09:00:00",), ppg=True)
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    assert main([str(csv), "--config", str(cfg), "--out", str(tmp_path / "o"), "--zoom"]) == 0
    assert len(list((tmp_path / "o").rglob("*.png"))) == 2
