"""휴식 요약(anomaly/recovery.py) 테스트. 실측 CSV 없이 돈다.

합성 세트(tests/synth.py): 기준선 3분 HR 70 → 부하 150초(HR 70 → 130, 큰 흔들림) → 휴식 330초 (HR = 72 + 58·e^(−t/60)).
  - 회복 1분 HR ≈ 93.3 → HRR60 ≈ 36.7, 1분 회복분율 ≈ 36.7 / 60 ≈ 0.61
  - 회복 3분 HR ≈ 74.9 → 3분 회복분율 ≈ 0.92
  - 절반 회복 ≈ 43.7초, RMSSD 기준선 ≈ 40 · 회복 ≈ 20 → 회복률 ≈ 0.5, 회복 구간 유효 IBI ≈ 90%
"""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.recovery import (ALERT_NONE, ALERT_SENT, CANDIDATE, HOLD, HOLD_CONTACT, HOLD_OFF_WRIST, LOW_LOAD, NO_REST,
                              NORMAL, RecoverySettings, Rest, judge, recovery_events, rests_from_labels,
                              rests_from_schedule, workday_info)
from anomaly.schedule import AM, POST_LUNCH, day_schedule, segments_from_labels
from resilience.config import DEFAULTS
from resilience.loader import load_csv
from tests.synth import make_csv

T_REST = pd.Timestamp("2026-11-10 09:05:30")   # 합성 세트 휴식 블록 시작 (09:00 + 기준선 180초 + 부하 150초)


@pytest.fixture
def synth(tmp_path):
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",))).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    return rows, iv


def run(rows, iv, rests=None, **kw):
    return recovery_events(rows, rests if rests is not None else rests_from_labels(iv), iv, DEFAULTS["ibi"],
                           DEFAULTS["windows"], **kw)


# ---------------------------------------------------------------- 휴식 목록

def test_rests_from_schedule_windows_and_slots():
    d = pd.Timestamp("2026-11-17 08:00")
    rests = rests_from_schedule(day_schedule(d, 105, 15, pd.Timestamp("2026-11-17 18:00")))
    first = rests[0]
    assert (first.t, first.lo, first.hi, first.end) == (pd.Timestamp("2026-11-17 09:45"), pd.Timestamp("2026-11-17 09:43"),
                                                        pd.Timestamp("2026-11-17 09:52"), pd.Timestamp("2026-11-17 10:00"))
    assert first.search_hi is None
    assert [r.slot for r in rests][:3] == [AM, AM, POST_LUNCH]


def test_rests_from_labels_search_limited_to_button_plus_60s(synth):
    rows, iv = synth
    (r,) = rests_from_labels(iv)
    assert r.t == T_REST and r.lo == T_REST - pd.Timedelta(minutes=2)
    assert r.search_hi == T_REST + pd.Timedelta(seconds=60)
    assert r.hi == r.end   # 휴식 블록 330초 < 7분 이라 블록 끝에서 자름


# ---------------------------------------------------------------- 지표

def test_metrics_on_synthetic_set(synth):
    rows, iv = synth
    ev = run(rows, iv, birth_year=1996)
    r = ev.iloc[0]
    assert abs((r["recovery_start"] - T_REST).total_seconds()) < 1
    assert r["scored_s"] == pytest.approx(310, abs=1) and not r["partial"]
    assert r["baseline_hr"] == pytest.approx(70) and r["baseline_rmssd"] == pytest.approx(40, abs=2)
    assert r["departure_hr"] == pytest.approx(130, abs=1) and r["departure_source"] == "hr"
    assert r["departure_hrr_pct"] == pytest.approx((130 - 70) / (187 - 70) * 100, abs=1)    # Tanaka 208 − 0.7 × 30
    assert r["hr_1min"] == pytest.approx(93.3, abs=1)
    assert r["hrr60"] == pytest.approx(36.7, abs=1.5)
    assert r["frac_1min"] == pytest.approx(0.61, abs=0.03)
    assert r["frac_3min"] == pytest.approx(0.92, abs=0.03)
    assert r["drop_1_3"] == pytest.approx(93.3 - 74.9, abs=1.5)
    assert r["half_recovery_s"] == pytest.approx(43.7, abs=3) and np.isnan(r["half_recovery_over_s"])
    assert r["recovery_ibi_valid_ratio"] == pytest.approx(0.9, abs=0.05)
    assert r["rmssd_ratio"] == pytest.approx(0.5, abs=0.06)
    assert r["rest_end_hr"] == pytest.approx(72, abs=1.5)
    # 기준값이 없으면 정상/후보는 비운다
    assert r["verdict"] == "" and r["alerted"] == "" and "기준값 없음" in r["notes"]


def test_workday_info(synth):
    rows, iv = synth
    ev = run(rows, iv)
    info = workday_info(iv, rows, ev, DEFAULTS["ibi"])
    assert info["shift_start"] == pd.Timestamp("2026-11-10 09:00") and pd.isna(info["lunch_start"])
    assert info["baseline_hr"] == pytest.approx(70) and info["rests"] == 1


# ---------------------------------------------------------------- 판정

def test_normal_and_candidate_with_reference(synth):
    rows, iv = synth
    ok = run(rows, iv, birth_year=1996, reference={"rmssd_ratio": 0.5, "frac_1min": 0.6}).iloc[0]
    assert ok["verdict"] == NORMAL and ok["alerted"] == ALERT_NONE
    bad = run(rows, iv, birth_year=1996, reference={"rmssd_ratio": 0.7, "frac_1min": 0.6}).iloc[0]   # 0.5 / 0.7 = −29%
    assert bad["verdict"] == CANDIDATE and bad["alerted"] == ALERT_SENT and "rmssd_ratio" in bad["notes"]


def test_judge_directions_and_missing():
    st = RecoverySettings(rule_metrics=("half_recovery_s",))
    assert judge({"half_recovery_s": 60}, {"half_recovery_s": 45}, st)[0] == CANDIDATE   # 작을수록 좋음: +33% = 나빠짐
    assert judge({"half_recovery_s": 40}, {"half_recovery_s": 45}, st)[0] == NORMAL
    assert judge({"half_recovery_s": np.nan}, {"half_recovery_s": 45}, st)[0] == ""
    assert judge({"rmssd_ratio": 0.5}, None, RecoverySettings())[0] == ""


def test_no_walk_is_rest_unconfirmed(synth):
    rows, iv = synth
    still = T_REST + pd.Timedelta(minutes=2)   # 이미 앉아 있는 구간만 창으로
    ev = run(rows, iv, rests=[Rest(T_REST, still, still + pd.Timedelta(minutes=2), still + pd.Timedelta(minutes=2))])
    assert ev["verdict"].iloc[0] == NO_REST and pd.isna(ev["recovery_start"].iloc[0])


def test_partial_scoring_when_window_short(synth):
    rows, iv = synth
    hi = T_REST + pd.Timedelta(seconds=120)
    ev = run(rows, iv, rests=[Rest(T_REST, T_REST - pd.Timedelta(minutes=2), hi, hi)], birth_year=1996)
    r = ev.iloc[0]
    assert r["partial"] and r["scored_s"] == pytest.approx(120, abs=1)
    assert not np.isnan(r["hr_1min"]) and np.isnan(r["hr_3min"]) and np.isnan(r["frac_3min"])
    assert "부분 채점" in r["notes"]
    short = Rest(T_REST, T_REST - pd.Timedelta(minutes=2), T_REST + pd.Timedelta(seconds=30), T_REST + pd.Timedelta(seconds=30))
    assert run(rows, iv, rests=[short])["verdict"].iloc[0] == NO_REST   # 1분 미만이면 휴식 미확인


def test_low_load(synth):
    rows, iv = synth
    ev = run(rows, iv, birth_year=1996, settings=RecoverySettings(min_hrr_pct=60))   # 출발 %HRR ≈ 51
    assert ev["verdict"].iloc[0] == LOW_LOAD


def test_quality_hold_contact(synth):
    rows, iv = synth
    ev = run(rows, iv, birth_year=1996, settings=RecoverySettings(ibi_min_valid=0.95))   # 유효 ≈ 90%, status −1 이 10%
    assert ev["verdict"].iloc[0] == HOLD and ev["hold_reason"].iloc[0] == HOLD_CONTACT


def test_off_wrist_hold(synth):
    rows, iv = synth
    rows = rows.copy()
    sel = (rows["t"] >= T_REST) & rows["hr_device"].notna()
    rows.loc[sel, "hr_device_status"] = -3
    ev = run(rows, iv, birth_year=1996)
    assert ev["verdict"].iloc[0] == HOLD and ev["hold_reason"].iloc[0] == HOLD_OFF_WRIST


def test_later_walk_moves_start_only_without_label_limit(synth):
    """휴식 중 다시 걸으면 '마지막 걷기'가 회복 시작이 된다. 라벨 휴식은 버튼 + 60초까지만 찾아 영향이 없다."""
    rows, iv = synth
    t0 = T_REST + pd.Timedelta(minutes=4)
    walk = pd.DataFrame({"t": pd.date_range(t0, periods=100, freq="200ms")})
    walk["acc_x"], walk["acc_y"] = 10.0, 20.0
    walk["acc_z"] = 4000 + 800 * np.sin(np.arange(len(walk)) * 1.3)
    walk["label_block"] = "휴식"
    rows = pd.concat([rows, walk], ignore_index=True).sort_values("t", kind="stable").reset_index(drop=True)
    for c in ["ibi_list", "ibi_status_list", "label_posture", "memo"]:
        rows[c] = rows[c].fillna("")
    (lab,) = rests_from_labels(iv)
    assert abs((run(rows, iv, rests=[lab])["recovery_start"].iloc[0] - T_REST).total_seconds()) < 1
    sched_like = Rest(lab.t, lab.lo, lab.hi, lab.end)   # search_hi 없음 = 휴식 창 끝까지 찾음
    late = run(rows, iv, rests=[sched_like])["recovery_start"].iloc[0]
    assert late > t0
