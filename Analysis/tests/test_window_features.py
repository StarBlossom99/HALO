"""1분 구간 요약(anomaly/features.py)·하루 시간표(anomaly/schedule.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.features import COLUMNS, assign_intervals, tanaka_hr_max, window_features
from anomaly.schedule import (AM, BASELINE, LUNCH, PM, POST_LUNCH, REST_LATE, REST_WINDOW, WORK, Interval,
                              day_schedule, rest_times, segments_from_labels)
from resilience.config import DEFAULTS
from resilience.loader import load_csv
from tests.synth import make_csv

D = "2026-11-17"


def ts(hm: str) -> pd.Timestamp:
    return pd.Timestamp(f"{D} {hm}")


# ---------------------------------------------------------------- 하루 시간표

def test_default_schedule_rest_times_and_lunch():
    iv = day_schedule(ts("08:00"), 105, 15, ts("18:00"))
    # 기본값: 근무 시작 기준 1:45 · 3:45 (오전), 6:45 (점심 직후), 8:45 (오후)
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:45", "11:45", "14:45", "16:45"]
    lunch = [i for i in iv if i.segment == LUNCH]
    assert len(lunch) == 1 and (lunch[0].start, lunch[0].end) == (ts("12:00"), ts("13:00"))
    assert iv[0] == Interval(ts("08:00"), ts("08:02"), BASELINE, AM)
    # 이어 붙인 구간이 빈틈·겹침 없이 근무 시작 ~ 끝을 덮는다
    assert all(a.end == b.start for a, b in zip(iv, iv[1:]))
    assert iv[-1].end == ts("18:00")


def test_rest_window_and_late_bounds():
    iv = day_schedule(ts("08:00"), 105, 15, ts("18:00"))
    first_rw = next(i for i in iv if i.segment == REST_WINDOW)
    first_rl = next(i for i in iv if i.segment == REST_LATE)
    assert (first_rw.start, first_rw.end) == (ts("09:43"), ts("09:52"))   # T − 2분 ~ T + 7분
    assert (first_rl.start, first_rl.end) == (ts("09:52"), ts("10:00"))   # ~ T + m


def test_slots_after_lunch():
    iv = day_schedule(ts("08:00"), 105, 15, ts("18:00"))
    rw = [i for i in iv if i.segment == REST_WINDOW]
    assert [i.slot for i in rw] == [AM, AM, POST_LUNCH, PM]
    # 점심 뒤 첫 휴식 끝까지는 POST_LUNCH, 그 뒤 작업은 PM
    after = [i for i in iv if i.start >= ts("13:00")]
    assert [i.slot for i in after if i.end <= ts("15:00")] == [POST_LUNCH] * 3
    assert all(i.slot == PM for i in after if i.start >= ts("15:00"))


def test_rest_skipped_when_window_crosses_lunch():
    # n 60 / m 15: 휴식 9:00, 10:15, 11:30 → 11:30 + 7분 = 11:37 ≤ 12:00 이라 들어감, 그다음 12:45 는 점심 뒤 주기
    iv = day_schedule(ts("08:00"), 60, 15, ts("14:30"))
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:00", "10:15", "11:30", "14:00"]
    # n 105 / m 30: 두 번째 휴식 T = 10:15 + 1:45 = 12:00 → 창 끝 12:07 이 점심을 넘어 건너뜀
    iv = day_schedule(ts("08:00"), 105, 30, ts("13:30"))
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:45"]
    assert [i.segment for i in iv if ts("10:15") <= i.start < ts("13:00")] == [WORK, LUNCH]


def test_rest_late_clipped_at_lunch():
    # n 105 / m 20: 휴식 9:45 (끝 10:05), 11:50 → 창 끝 11:57 ≤ 12:00 이라 들어가고, 후반(~12:10)은 점심 시작에서 자름
    iv = day_schedule(ts("08:00"), 105, 20, ts("13:30"))
    late = [i for i in iv if i.segment == REST_LATE]
    assert [f"{t:%H:%M}" for t in rest_times(iv)][:2] == ["09:45", "11:50"]
    assert (late[1].start, late[1].end) == (ts("11:57"), ts("12:00"))


def test_schedule_rejects_too_short_rest():
    with pytest.raises(ValueError):
        day_schedule(ts("08:00"), 105, 5)


def test_schedule_until_midnight_without_end():
    iv = day_schedule(ts("08:00"))
    assert iv[-1].end == pd.Timestamp("2026-11-18 00:00")


# ---------------------------------------------------------------- 1분 칸에 모드 붙이기

def test_assign_intervals_uses_largest_overlap():
    minutes = pd.Series(pd.to_datetime([f"{D} 09:00", f"{D} 09:01", f"{D} 09:02"]))
    iv = [Interval(ts("09:00"), ts("09:01:40"), BASELINE, AM), Interval(ts("09:01:40"), ts("09:03"), WORK, AM)]
    got = assign_intervals(minutes, iv)
    assert list(got["segment"]) == [BASELINE, BASELINE, WORK]   # 09:01 은 기준선 40초 > 작업 20초
    assert list(assign_intervals(minutes, [])["segment"]) == ["", "", ""]


# ---------------------------------------------------------------- 1분 요약 (합성 세트: 기준선 3분 HR 70 → 부하 → 휴식)

def test_window_features_from_synthetic_set(tmp_path):
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert list(w.columns) == COLUMNS
    base = w[w["label"] == "안정 앉음"]
    load = w[w["label"] == "기타"]
    assert (base["grade"] == 0).all() and (base["feature_set"] == "STATIC").all()
    full = load.iloc[:2]   # 부하 150초 = 꽉 찬 2분 + 휴식과 섞인 1분
    assert (full["grade"] == 2).all() and (full["feature_set"] == "MOVING").all()   # 부하 블록 10초 SD ≈ 565
    assert load["grade"].iloc[2] >= 1
    assert base["hr_mean"].iloc[1] == pytest.approx(70, abs=0.5)
    assert base["rmssd"].iloc[1] == pytest.approx(40, abs=2)                         # 지터 20 → RMSSD ≈ 40
    assert base["usable"].iloc[1]
    # 모드 구간을 안 주면 segment·%HRR 은 빈칸
    assert (w["segment"] == "").all() and w["hrr_pct"].isna().all()


def test_label_segments_and_hrr(tmp_path):
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    iv = segments_from_labels(rec.rows, DEFAULTS["labels"])
    assert [i.segment for i in iv] == [BASELINE, WORK, REST_WINDOW] and all(i.slot == "" for i in iv)
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"], intervals=iv, birth_year=1996)
    assert list(w["segment"].iloc[:3]) == [BASELINE] * 3
    # 기준선 끝 09:03 이전 분은 안정 심박 없음, 그 뒤는 기준선 마지막 90초 HR 70
    assert w["hr_rest"].iloc[:3].isna().all()
    after = w[w["minute"] >= pd.Timestamp("2026-11-10 09:03")]
    assert (after["hr_rest"] == 70).all()
    hr_max = tanaka_hr_max(2026 - 1996)                                                   # 187
    assert hr_max == pytest.approx(187.0)
    peak = w[w["minute"] == pd.Timestamp("2026-11-10 09:04")].iloc[0]                    # 부하 2분째, HR 115~130
    assert peak["segment"] == WORK
    assert peak["hrr_pct"] == pytest.approx((peak["hr_mean"] - 70) / (hr_max - 70) * 100)
    assert 30 < peak["hrr_pct"] < 45                                                   # (≈115 − 70) ÷ (187 − 70)


def test_schedule_origin_aligns_minutes(tmp_path):
    # 근무 시작 09:00:20 이면 1분 칸도 :20 초부터 나뉘고 그 전 줄은 버린다
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    start = pd.Timestamp("2026-11-10 09:00:20")
    iv = day_schedule(start, 105, 15, pd.Timestamp("2026-11-10 09:12"))
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"], intervals=iv, birth_year=1996, origin=start)
    assert w["minute"].iloc[0] == start and (w["minute"].dt.second == 20).all()
    assert list(w["segment"].iloc[:3]) == [BASELINE, BASELINE, WORK]
    assert (w["slot"] == AM).all()


def test_window_features_reports_exclusion_reason():
    t = pd.date_range("2026-11-12 09:00", periods=30, freq="1s")
    rows = pd.DataFrame({"t": t, "hr_device": 80.0, "hr_device_status": 1.0, "acc_x": np.nan, "acc_y": np.nan,
                         "acc_z": np.nan, "ppg_green_status": np.nan, "ibi_list": "", "ibi_status_list": "",
                         "label_block": ""})
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["reason"].iloc[0] == "acc_few" and not w["usable"].iloc[0]


def _still_rows(n_s=60, status=1.0, **extra):
    t = pd.date_range("2026-11-12 09:00", periods=n_s * 5, freq="200ms")
    rows = pd.DataFrame({"t": t, "acc_x": 10.0, "acc_y": 20.0, "acc_z": 4000 + 15 * np.sin(np.arange(len(t)) * 1.3),
                         "hr_device": np.nan, "hr_device_status": np.nan, "ppg_green_status": 0.0,
                         "ibi_list": "", "ibi_status_list": "", "label_block": ""})
    sec = rows["t"].dt.microsecond == 0
    rows.loc[sec, "hr_device"] = 0.0 if status == -3 else 80.0
    rows.loc[sec, "hr_device_status"] = status
    for k, v in extra.items():
        rows[k] = v
    return rows


def test_off_wrist_reason():
    w = window_features(_still_rows(status=-3.0), DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["reason"].iloc[0].split(";")[0] == "off_wrist" and not w["usable"].iloc[0]
    assert w["measured_s"].iloc[0] == 60


def test_skin_temperature_only_status_zero():
    rows = _still_rows(temp_object="", temp_status="")
    rows.loc[[0, 100], ["temp_object", "temp_status"]] = [["32.0", "0"], ["33.0", "0"]]
    rows.loc[200, ["temp_object", "temp_status"]] = ["20.0", "-1"]   # 상태 0 이 아니면 버림
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["temp_mean"].iloc[0] == pytest.approx(32.5) and w["temp_n"].iloc[0] == 2
    # 피부 온도는 usable 에 영향 없음
    no_temp = window_features(_still_rows(), DEFAULTS["ibi"], DEFAULTS["accel"])
    assert no_temp["temp_mean"].isna().all() and no_temp["temp_n"].iloc[0] == 0
    assert w["reason"].iloc[0] == no_temp["reason"].iloc[0]
