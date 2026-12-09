"""inject_eval.py: 원시 PPG 덩어리로 근무 찾기, 회복·상시 감시 주입이 원시값을 의도대로 바꾸는지."""
import numpy as np
import pandas as pd

import inject_eval as ie


def _rows(times, **cols):
    n = len(times)
    base = {"t": pd.to_datetime(times), "ppg_green": np.nan, "hr_device": np.nan, "hr_device_status": np.nan,
            "ibi_list": "", "ibi_status_list": "", "acc_x": np.nan, "acc_y": np.nan, "acc_z": np.nan}
    base.update(cols)
    return pd.DataFrame({k: (v if isinstance(v, (list, np.ndarray, pd.Series, pd.Index)) else [v] * n) for k, v in base.items()})


def _ppg_day(start="2026-12-01 09:30:00", work=60, rest=10, end="2026-12-01 17:00:00"):
    """하루 시간표대로 원시 PPG 를 1초마다 넣은 줄 (기준선 2분 + 휴식 창 9분)."""
    from anomaly.schedule import BASELINE, REST_WINDOW, day_schedule
    ivs = day_schedule(pd.Timestamp(start), work, rest, pd.Timestamp(end))
    ts = []
    for iv in ivs:
        if iv.segment in (BASELINE, REST_WINDOW):
            ts += list(pd.date_range(iv.start, iv.end, freq="1s", inclusive="left"))
    ts.append(pd.Timestamp(end) - pd.Timedelta(seconds=1))
    r = _rows(ts)
    r.loc[: len(ts) - 2, "ppg_green"] = 1000.0
    return r


def test_detect_shifts_finds_start_and_schedule():
    sh, warns = ie.detect_shifts(_ppg_day(), "P1", "2026-12-01")
    assert warns == []
    assert len(sh) == 1
    s = sh[0]
    assert s.start == pd.Timestamp("2026-12-01 09:30:00")
    assert (s.work, s.rest) == (60, 10)
    assert s.windows_seen == s.windows_matched > 0


def test_detect_shifts_second_shift_same_day():
    a = _ppg_day("2026-11-30 09:40:00", 40, 10, "2026-11-30 12:30:00")
    b = _ppg_day("2026-11-30 14:40:00", 40, 10, "2026-11-30 16:30:00")
    sh, _ = ie.detect_shifts(pd.concat([a, b], ignore_index=True), "P3", "2026-11-30")
    assert [x.start.strftime("%H:%M") for x in sh] == ["09:40", "14:40"]
    assert sh[0].end < sh[1].start


def test_detect_shifts_hint_when_rest_windows_missing():
    ts = list(pd.date_range("2026-11-25 09:30:00", periods=120, freq="1s")) + [pd.Timestamp("2026-11-25 12:00:00")]
    r = _rows(ts)
    r.loc[:119, "ppg_green"] = 1.0
    none, warns = ie.detect_shifts(r, "P1", "2026-11-25")
    assert none == [] and "--shift-hint" in warns[0]
    sh, _ = ie.detect_shifts(r, "P1", "2026-11-25", hint=(50, 10))
    assert (sh[0].work, sh[0].rest) == (50, 10) and "shift-hint" in sh[0].notes


def test_inject_recovery_slows_hr_and_damps_ibi():
    t = pd.date_range("2026-12-01 10:00:00", periods=300, freq="1s")
    hr = 130 - 50 * (1 - np.exp(-np.arange(300) / 60))           # 130 → 80
    ibi_rows = ["800;780;820;790;810;800;785;815"] * 300
    r = _rows(t, hr_device=hr.round(), hr_device_status=1.0, ibi_list=ibi_rows, ibi_status_list=["0;0;0;0;0;0;0;0"] * 300)
    out = ie.inject_recovery(r, t[0], t[-1] + pd.Timedelta(seconds=1), dep=130.0, s=0.5)
    drop_before = 130 - r["hr_device"].iloc[-1]
    drop_after = 130 - out["hr_device"].iloc[-1]
    assert abs(drop_after - drop_before * 0.5) <= 1
    v0 = np.array([float(x) for x in r["ibi_list"].iloc[150].split(";")])
    v1 = np.array([float(x) for x in out["ibi_list"].iloc[150].split(";")])
    assert np.diff(v1).std() < np.diff(v0).std() * 0.6            # 흔들림이 줄어듦 (RMSSD ↓)
    assert v1.mean() < v0.mean()                                   # 심박이 덜 내려와 IBI 가 짧아짐


def test_inject_recovery_leaves_outside_and_invalid_beats():
    t = pd.date_range("2026-12-01 10:00:00", periods=20, freq="1s")
    r = _rows(t, hr_device=100.0, hr_device_status=1.0, ibi_list=["800;900"] * 20, ibi_status_list=["0;-1"] * 20)
    out = ie.inject_recovery(r, t[5], t[10], dep=130.0, s=0.3)
    assert (out["hr_device"].iloc[:5] == 100).all() and (out["hr_device"].iloc[10:] == 100).all()
    assert (out["hr_device"].iloc[5:10] > 100).all()
    assert all(x.split(";")[1] == "900" for x in out["ibi_list"])  # 무효 박동은 그대로


def test_inject_acute_kinds():
    t = pd.date_range("2026-12-01 11:00:00", periods=120, freq="1s")
    acc = np.sin(np.arange(120)) * 500
    r = _rows(t, hr_device=90.0, hr_device_status=1.0, ibi_list="700;700", ibi_status_list="0;0",
              acc_x=acc, acc_y=acc, acc_z=acc)
    a, b = t[30], t[90]
    still = ie.inject_acute(r, "still", a, b, 160)
    m = (r["t"] >= a) & (r["t"] < b)
    assert (still.loc[m, "hr_device"] == 160).all() and still.loc[m, "acc_x"].nunique() == 1
    assert (still.loc[~m, "hr_device"] == 90).all()
    moving = ie.inject_acute(r, "moving", a, b, 160)
    assert (moving["acc_x"] == r["acc_x"]).all() and (moving.loc[m, "hr_device"] == 160).all()
    pulse = ie.inject_acute(r, "pulse", a, b, 0)
    assert (pulse.loc[m, "hr_device_status"] == -10).all() and (pulse.loc[m, "ibi_status_list"] == "-1;-1").all()
    assert (pulse.loc[~m, "ibi_status_list"] == "0;0").all()


def test_wilson_and_rate():
    lo, hi = ie.wilson(0, 30)
    assert lo == 0 and 0.10 < hi < 0.13
    assert "3/n" in ie._rate(0, 30)
