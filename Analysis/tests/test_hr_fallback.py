"""심박 보조(anomaly/hr_fallback.py) 테스트. 실측 CSV 없이 돈다.

순서: 워치 HR → 삼성 IBI 심박 → PPG 심박. PPG 는 ±15초 안 워치 HR(없으면 IBI)과 25bpm 넘게 어긋나면 버린다.
"""
from __future__ import annotations

import numpy as np
import pandas as pd

from anomaly.hr_fallback import HR, IBI, PPG, FallbackSettings, fallback_row, hr_point, ppg_departure
from resilience.metrics import hr_series
from resilience.ppg import detect_beats, ppg_samples
from tests.synth import make_csv
from tests.test_signal_quality import T0, ppg_rows

C = T0 + pd.Timedelta(seconds=60)   # 보는 시점


def watch(bpm: float, a: float = 0, b: float = 120) -> pd.DataFrame:
    s = np.arange(a, b) + 0.5
    return hr_series(pd.DataFrame({"t": T0 + pd.to_timedelta(s, unit="s"), "hr_device": bpm, "hr_device_status": 1.0,
                                   "label_block": ""}))


def no_watch() -> pd.DataFrame:
    return hr_series(pd.DataFrame({"t": pd.to_datetime([]), "hr_device": [], "hr_device_status": [], "label_block": []}))


def ibi(bpm: float, a: float = 0, b: float = 120) -> pd.DataFrame:
    t = np.arange(a, b, 60 / bpm)
    return pd.DataFrame({"t": T0 + pd.to_timedelta(t, unit="s"), "ibi": 60000 / bpm, "valid": True})


def no_ibi() -> pd.DataFrame:
    return pd.DataFrame({"t": pd.to_datetime([]), "ibi": [], "valid": pd.Series([], dtype=bool)})


PPG72 = detect_beats(ppg_samples(ppg_rows(120, 72)))


def test_order_watch_then_ibi_then_ppg():
    assert hr_point(C, watch(80), ibi(90), PPG72)[:2] == (80.0, HR)
    v, src, _ = hr_point(C, no_watch(), ibi(90), PPG72)
    assert src == IBI and abs(v - 90) < 0.5
    v, src, note = hr_point(C, no_watch(), no_ibi(), PPG72)
    assert src == PPG and abs(v - 72) < 1 and note == "PPG(비교 없음)"


def test_ppg_kept_when_close_to_nearby_watch_hr():
    """시점 ±5초에는 워치 HR 이 없지만 ±15초 안에 있으면 비교한다. 72 와 75 는 25bpm 안이라 PPG 를 쓴다."""
    w = pd.concat([watch(75, 40, 52), watch(75, 68, 80)])   # 52~68초 비움 (시점 60 ± 5 에 없음)
    v, src, note = hr_point(C, w, no_ibi(), PPG72)
    assert src == PPG and abs(v - 72) < 1 and note == ""


def test_ppg_dropped_when_far_from_nearby_reference():
    """PPG 72 인데 ±15초 안 IBI 심박이 140 → 박동을 절반쯤 놓친 것 같은 큰 실패로 보고 버린다."""
    b = pd.concat([ibi(140, 46, 54), ibi(140, 66, 74)])   # 시점 ±5초에는 IBI 없음
    v, src, note = hr_point(C, no_watch(), b, PPG72)
    assert np.isnan(v) and src == "" and "버림" in note


def test_masking_flags_ignore_sources():
    v, src, _ = hr_point(C, watch(80), ibi(90), PPG72, use_watch=False, use_ibi=False)
    assert src == PPG and abs(v - 72) < 1


def test_ppg_needs_enough_valid_beats():
    few = PPG72[PPG72["t"] < T0 + pd.Timedelta(seconds=57)]   # 시점 ±5초 안 박동이 3개 미만
    assert hr_point(C, no_watch(), no_ibi(), few)[1] == ""


def test_ppg_departure_peak():
    assert abs(ppg_departure(PPG72, T0 + pd.Timedelta(seconds=50), T0 + pd.Timedelta(seconds=90)) - 72) < 1
    assert np.isnan(ppg_departure(PPG72.iloc[:0], T0, T0 + pd.Timedelta(seconds=30)))


def test_fallback_row_fills_missing_watch_hr_on_synthetic_set(tmp_path):
    """합성 세트(PPG 포함)에서 회복 +60초 근처 워치 HR 을 지우면, 옛 hr_1min 은 비고 새 값은 IBI 심박으로 채워진다."""
    from anomaly.recovery import day_signals, recovery_events, rests_from_labels
    from anomaly.schedule import segments_from_labels
    from resilience.config import DEFAULTS
    from resilience.loader import load_csv
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",), ppg=True)).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    rests = rests_from_labels(iv)
    ev = recovery_events(rows, rests, iv, DEFAULTS["ibi"], DEFAULTS["windows"])
    stop = ev.iloc[0]["recovery_start"]
    hole = rows["hr_device"].notna() & (rows["t"] - stop).dt.total_seconds().between(40, 80)
    rows2 = rows[~hole]
    sig = day_signals(rows2, DEFAULTS["ibi"])
    ev2 = recovery_events(rows2, rests, iv, DEFAULTS["ibi"], DEFAULTS["windows"], signals=sig)
    e = ev2.iloc[0]
    assert np.isnan(e["hr_1min"])
    ppg = detect_beats(ppg_samples(rows2, rests[0].lo, rests[0].hi))
    v2 = fallback_row(e, sig.hr, sig.beats, ppg, DEFAULTS["windows"], FallbackSettings())
    assert v2["hr_1min_src"] == IBI and abs(v2["hr_1min_v2"] - 93.3) < 3      # 합성 회복 1분 HR ≈ 93.3
    assert v2["hr_3min_src"] == HR and v2["hr_3min_v2"] == e["hr_3min"]       # 있던 값은 그대로
    assert v2["departure_hr_v2"] == e["departure_hr"]
    assert not np.isnan(v2["frac_1min_v2"])


def test_compare_cli_on_synthetic_set(tmp_path):
    from hr_fallback_compare import main
    csv = make_csv(tmp_path / "s.csv", starts=("09:00:00",), ppg=True)
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    assert main([str(csv), "--config", str(cfg), "--out", str(tmp_path / "o")]) == 0
    pt = pd.read_csv(tmp_path / "o" / "검증_시점별.csv")
    assert len(pt) > 0 and (pt["ppg_raw"] - pt["watch_hr"]).abs().median() < 5
    assert (tmp_path / "o" / "휴식별_비교.csv").exists()
