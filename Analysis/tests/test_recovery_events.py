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
                              NORMAL, RecoverySettings, Rest, acc_gaps, check_reference, day_signals, judge, recovery_events,
                              rests_from_labels, rests_from_schedule, workday_info)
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


def _late_button(tmp_path, late_s=150, still=None, no_acc=None):
    """걷기는 T_REST 에 멈췄는데 버튼을 late_s 초 늦게 누른 라벨 (test_pipeline._late_button_rows 와 같음).
    still = (a, z): T_REST 기준 a~z 초 가속도를 가만히. no_acc = (a, z): 그 구간 가속도를 없앰"""
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",))).rows
    late = (rows["t"] >= T_REST) & (rows["t"] < T_REST + pd.Timedelta(seconds=late_s)) & (rows["label_block"] == "휴식")
    rows.loc[late, "label_block"] = "기타"
    sec = lambda x: T_REST + pd.Timedelta(seconds=x)
    if still:
        hit = rows["acc_x"].notna() & (rows["t"] >= sec(still[0])) & (rows["t"] < sec(still[1]))
        rows.loc[hit, ["acc_x", "acc_y", "acc_z"]] = [10.0, 20.0, 4000.0]
    if no_acc:
        rows.loc[(rows["t"] >= sec(no_acc[0])) & (rows["t"] < sec(no_acc[1])), ["acc_x", "acc_y", "acc_z"]] = np.nan
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    return rows, iv


def _set_start(rows):
    """같은 rows 의 세트 분석(analyze.py) 회복 시작."""
    from types import SimpleNamespace

    from resilience.metrics import anchor_recovery
    from resilience.sets import find_blocks, find_sets
    sets, _ = find_sets(find_blocks(rows), DEFAULTS["labels"], DEFAULTS["windows"])
    return anchor_recovery(rows, sets[0], SimpleNamespace(windows=DEFAULTS["windows"])).recovery_win[0]


def test_label_rest_refind_lo_is_load_block_start(tmp_path):
    rows, iv = _late_button(tmp_path)
    (r,) = rests_from_labels(iv)
    assert r.refind_lo == T_REST - pd.Timedelta(seconds=150)   # 합성 부하 150초
    d = pd.Timestamp("2026-11-17 08:00")
    assert all(x.refind_lo is None for x in rests_from_schedule(day_schedule(d, 105, 15, pd.Timestamp("2026-11-17 18:00"))))


@pytest.mark.parametrize("still", [None, (-130, -50)])
def test_late_button_rest_summary_matches_set_analysis(tmp_path, still):
    # PR #135 리뷰 2번: 버튼이 150초 늦으면 세트 분석은 다시 찾아 T_REST, 휴식 요약은 NO_REST 로 버려 갈렸다.
    # 리뷰 1번: 부하 중 가만히 선 손 작업(−130 ~ −50초)이 있어도 회복 시작은 부하 블록 마지막 걷기 끝(T_REST)
    rows, iv = _late_button(tmp_path, still=still)
    ev = run(rows, iv, birth_year=1996)
    r = ev.iloc[0]
    assert r["verdict"] != NO_REST
    assert abs((r["recovery_start"] - T_REST).total_seconds()) < 1
    assert r["recovery_start"] == _set_start(rows)
    assert "다시 찾음" in r["notes"]


def test_no_acc_in_window_does_not_refind(tmp_path):
    # PR #135 리뷰 3번: 휴식 창(버튼 − 2분 ~ + 60초)에 가속도가 없으면 다시 찾지 않는다 (세트 분석은 버튼 기준 + 경고)
    rows, iv = _late_button(tmp_path, no_acc=(150 - 125, 150 + 65))
    r = run(rows, iv).iloc[0]
    assert r["verdict"] == NO_REST and "가속도 없음" in r["notes"]


def test_schedule_rest_does_not_refind(synth):
    # 시간표 휴식(제품)은 T − 2분 창 그대로: 창에 걷기가 없으면 휴식 미확인
    rows, iv = synth
    t = T_REST + pd.Timedelta(seconds=150)
    ev = run(rows, iv, rests=[Rest(t, t - pd.Timedelta(minutes=2), t + pd.Timedelta(minutes=3), t + pd.Timedelta(minutes=3))])
    assert ev["verdict"].iloc[0] == NO_REST


def _early_rest(lead_s=180, t_after_s=150):
    """시간표 휴식: T = T_REST + t_after_s (창 T − 2분이 걷기 끝 T_REST 뒤에 열림), 수집 안전망 lead_s 초."""
    t = T_REST + pd.Timedelta(seconds=t_after_s)
    lo, hi = t - pd.Timedelta(minutes=2), t + pd.Timedelta(minutes=3)
    return Rest(t, lo, hi, hi, refind_lo=lo - pd.Timedelta(seconds=lead_s), early=True)


def test_schedule_rest_early_search_rescues(synth):
    # 2026-11-25 수집 안전망: 계단을 창이 열리기 전(T_REST)에 끝내도 창 앞 3분 안이면 회복 시작을 찾는다
    rows, iv = synth
    r = run(rows, iv, rests=[_early_rest()], birth_year=1996).iloc[0]
    assert r["verdict"] != NO_REST
    assert abs((r["recovery_start"] - T_REST).total_seconds()) < 1
    assert r["start_offset_s"] == pytest.approx(-150, abs=1) and not r["partial"]
    assert "창 앞에서 찾음" in r["notes"] and "측정 쉼" not in r["notes"]
    assert r["hrr60"] == pytest.approx(36.7, abs=1.5)   # 라벨 방식과 같은 값 (test_metrics_on_synthetic_set)


def test_schedule_rest_early_search_too_short(synth):
    # 창 앞 20초까지만 보면 걷기 끝(창 30초 전)에 닿지 못해 그대로 휴식 미확인
    rows, iv = synth
    assert run(rows, iv, rests=[_early_rest(lead_s=20)])["verdict"].iloc[0] == NO_REST


def test_schedule_rest_early_search_notes_measure_gap(synth):
    # 걷기 끝 바로 뒤가 작업 구간 측정 쉼(가속도 없음)이면 회복 시작이 이를 수 있다고 적는다
    rows, iv = synth
    rows = rows.copy()
    gap = (rows["t"] >= T_REST) & (rows["t"] < T_REST + pd.Timedelta(seconds=15))
    rows.loc[gap, ["acc_x", "acc_y", "acc_z"]] = np.nan
    r = run(rows, iv, rests=[_early_rest()]).iloc[0]
    assert "창 앞에서 찾음" in r["notes"] and "측정 쉼" in r["notes"]


def test_schedule_rest_early_search_notes_later_gap(synth):
    # PR #178 리뷰 2번: 걷기 끝 40초 뒤에 낀 측정 쉼(그동안 걸었어도 안 보임)도 창 시작 전이면 적는다
    rows, iv = synth
    rows = rows.copy()
    gap = (rows["t"] >= T_REST + pd.Timedelta(seconds=40)) & (rows["t"] < T_REST + pd.Timedelta(seconds=55))
    rows.loc[gap, ["acc_x", "acc_y", "acc_z"]] = np.nan
    r = run(rows, iv, rests=[_early_rest(t_after_s=150)]).iloc[0]   # 창 시작 = 걷기 끝 30초 뒤 → 40~55초는 창 안
    assert "측정 쉼" not in r["notes"]
    r = run(rows, iv, rests=[_early_rest(t_after_s=200)]).iloc[0]   # 창 시작 = 걷기 끝 80초 뒤 → 창 앞
    assert "창 앞에서 찾음" in r["notes"] and "빈 곳 1곳(합 15초" in r["notes"]


def test_acc_gaps_counts_edges():
    t0 = pd.Timestamp("2026-11-25 10:00")
    t = pd.date_range(t0, periods=25 * 60, freq="40ms")   # 1분, 25Hz
    rows = pd.DataFrame({"t": t, "acc_x": 1.0})
    rows.loc[(t >= t0 + pd.Timedelta(seconds=20)) & (t < t0 + pd.Timedelta(seconds=35)), "acc_x"] = np.nan
    n, s = acc_gaps(rows, t0, t0 + pd.Timedelta(seconds=50))
    assert n == 1 and s == pytest.approx(15, abs=0.1)
    assert acc_gaps(rows, t0, t0 + pd.Timedelta(seconds=10)) == (0, 0.0)
    # 끝을 걸친 빈 곳 (끝 25초가 쉼 안): 끝 뒤 첫 줄(35초)까지 센다
    n, s = acc_gaps(rows, t0 + pd.Timedelta(seconds=5), t0 + pd.Timedelta(seconds=25))
    assert n == 1 and s == pytest.approx(15, abs=0.1)


def test_rests_from_schedule_early_search_lo():
    d = pd.Timestamp("2026-11-25 08:50")
    ivs = day_schedule(d, 50, 10, pd.Timestamp("2026-11-25 17:50"))
    plain = rests_from_schedule(ivs)
    early = rests_from_schedule(ivs, 180)
    assert len(plain) == len(early) == 8   # 50/10, 08:50 시작: 09:40 … 12:40 / 점심 / 14:40 … 17:40
    assert all(r.refind_lo is None and not r.early for r in plain)
    for p, e in zip(plain, early):
        assert (e.t, e.lo, e.hi, e.end, e.slot) == (p.t, p.lo, p.hi, p.end, p.slot)   # 창·SpO2·칸은 그대로
        assert e.early and e.refind_lo == e.lo - pd.Timedelta(minutes=3)
    # 바로 앞 작업 구간 시작보다 앞은 보지 않는다 (작업 50분 − 창 앞 2분보다 길게 줘도)
    far = rests_from_schedule(ivs, 60 * 60)
    assert far[1].refind_lo == pd.Timestamp("2026-11-25 09:50")


def test_search_before_min_needs_schedule(tmp_path, capsys):
    from recovery_events import main
    with pytest.raises(SystemExit):
        main([str(tmp_path), "--search-before-min", "3"])
    assert "--shift-start" in capsys.readouterr().err
    with pytest.raises(SystemExit):
        main([str(tmp_path), "--shift-start", "08:50", "--search-before-min", "11"])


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


def _ibi_invalid(rows, a, b):
    """a ≤ t < b 줄의 IBI 상태를 모두 −1 로 (강한 부하 뒤 워치가 IBI 를 늦게 잡는 첫 구간 흉내)."""
    rows = rows.copy()
    sel = (rows["t"] >= a) & (rows["t"] < b) & rows["ibi_status_list"].fillna("").ne("")
    rows.loc[sel, "ibi_status_list"] = rows.loc[sel, "ibi_status_list"].map(lambda s: ";".join("-1" for _ in s.split(";")))
    return rows


def test_quality_gate_skips_first_minute(synth):
    # 2026-12-08: 회복 첫 1분 IBI 가 모두 무효여도 품질 보류는 +60초부터 세므로 판정한다. 지표 열은 채점 구간 전체 그대로
    rows, iv = synth
    stop = run(rows, iv, birth_year=1996)["recovery_start"].iloc[0]
    bad = _ibi_invalid(rows, stop, stop + pd.Timedelta(seconds=60))
    r = run(bad, iv, birth_year=1996).iloc[0]
    assert r["recovery_ibi_valid_ratio"] < 0.7          # 전체로 세면 보류였을 휴식
    assert r["verdict"] != HOLD and r["judgeable"]
    old = run(bad, iv, birth_year=1996, settings=RecoverySettings(quality_skip_s=0)).iloc[0]
    assert old["verdict"] == HOLD and old["hold_reason"] == HOLD_CONTACT and "부터" not in old["notes"]


def test_quality_gate_still_holds_bad_contact_after_first_minute(synth):
    rows, iv = synth
    stop = run(rows, iv, birth_year=1996)["recovery_start"].iloc[0]
    bad = _ibi_invalid(rows, stop, stop + pd.Timedelta(seconds=200))
    r = run(bad, iv, birth_year=1996).iloc[0]
    assert r["verdict"] == HOLD and r["hold_reason"] == HOLD_CONTACT and "회복 +60초부터" in r["notes"]


def test_quality_gate_uses_whole_window_when_partial_is_short(synth):
    # 채점 100초 → 60초를 건너뛰면 40초만 남으므로(< quality_min_s 60) 전체로 센다: 첫 1분이 무효면 보류
    rows, iv = synth
    stop = run(rows, iv, birth_year=1996)["recovery_start"].iloc[0]
    hi = stop + pd.Timedelta(seconds=100)
    rest = [Rest(T_REST, T_REST - pd.Timedelta(minutes=2), hi, hi)]
    bad = _ibi_invalid(rows, stop, stop + pd.Timedelta(seconds=60))
    r = run(bad, iv, rests=rest, birth_year=1996).iloc[0]
    assert r["partial"] and r["scored_s"] == pytest.approx(100, abs=1)
    assert r["verdict"] == HOLD and "부터" not in r["notes"]


def test_off_wrist_hold(synth):
    rows, iv = synth
    rows = rows.copy()
    sel = (rows["t"] >= T_REST) & rows["hr_device"].notna()
    rows.loc[sel, "hr_device_status"] = -3
    ev = run(rows, iv, birth_year=1996)
    assert ev["verdict"].iloc[0] == HOLD and ev["hold_reason"].iloc[0] == HOLD_OFF_WRIST


def _add_walk(rows, t0, seconds=20):
    walk = pd.DataFrame({"t": pd.date_range(t0, periods=seconds * 5, freq="200ms")})
    walk["acc_x"], walk["acc_y"] = 10.0, 20.0
    walk["acc_z"] = 4000 + 800 * np.sin(np.arange(len(walk)) * 1.3)
    walk["label_block"] = "휴식"
    rows = pd.concat([rows, walk], ignore_index=True).sort_values("t", kind="stable").reset_index(drop=True)
    for c in ["ibi_list", "ibi_status_list", "label_posture", "memo"]:
        rows[c] = rows[c].fillna("")
    return rows


def test_later_short_walk_keeps_first_still_start(synth):
    """휴식 중(T + 4분) 잠깐 걸어도, 그 전에 60초 넘게 가만히 있었으면 회복 시작은 첫 걷기 끝 그대로 (PR #79 리뷰).
    예전 규칙(walk_still_s 없음, 마지막 걷기 끝)이면 시간표 휴식은 T + 4분 뒤로 밀렸다."""
    rows, iv = synth
    t0 = T_REST + pd.Timedelta(minutes=4)
    rows = _add_walk(rows, t0)
    (lab,) = rests_from_labels(iv)
    assert abs((run(rows, iv, rests=[lab])["recovery_start"].iloc[0] - T_REST).total_seconds()) < 1
    sched_like = Rest(lab.t, lab.lo, lab.hi, lab.end)   # search_hi 없음 = 휴식 창 끝까지 찾음
    assert abs((run(rows, iv, rests=[sched_like])["recovery_start"].iloc[0] - T_REST).total_seconds()) < 1
    old = {**DEFAULTS["windows"], "walk_still_s": None}
    late = recovery_events(rows, [sched_like], iv, DEFAULTS["ibi"], old)["recovery_start"].iloc[0]
    assert late > t0


def test_walk_with_short_pause_is_one_walk(synth):
    # 걷다가 60초보다 짧게 멈췄다 다시 걸으면 같은 걷기로 보고, 다시 걸은 끝이 회복 시작
    rows, iv = synth
    t0 = T_REST + pd.Timedelta(seconds=30)
    rows = _add_walk(rows, t0)
    sched_like = Rest(T_REST, T_REST - pd.Timedelta(minutes=2), T_REST + pd.Timedelta(minutes=7), T_REST + pd.Timedelta(minutes=7))
    start = run(rows, iv, rests=[sched_like])["recovery_start"].iloc[0]
    assert t0 + pd.Timedelta(seconds=18) < start < t0 + pd.Timedelta(seconds=21)


# ---------------------------------------------------------------- PR #79 리뷰

def test_off_wrist_before_recovery_start(synth):
    # 휴식 창에 가속도가 없고 HR 이 −3(미착용): 회복 시작을 못 찾아 '휴식 미확인'이 아니라 '보류 / 미착용'
    rows, iv = synth
    rows = rows.copy()
    rest = rows["t"] >= T_REST - pd.Timedelta(minutes=2)
    rows.loc[rest, ["acc_x", "acc_y", "acc_z"]] = np.nan
    rows.loc[rest & rows["hr_device"].notna(), "hr_device_status"] = -3
    r = run(rows, iv).iloc[0]
    assert r["verdict"] == HOLD and r["hold_reason"] == HOLD_OFF_WRIST and pd.isna(r["recovery_start"])


def test_min_score_needs_one_minute_hr_window(synth):
    # 남은 시간 62초: 1분 심박(+60초 ±5초)을 못 구하므로 휴식 미확인 (전에는 60초 기준이라 통과 → 판정 지표 없음)
    rows, iv = synth
    hi = T_REST + pd.Timedelta(seconds=62)
    r = run(rows, iv, rests=[Rest(T_REST, T_REST - pd.Timedelta(minutes=2), hi, hi)]).iloc[0]
    assert r["verdict"] == NO_REST and "65초" in r["notes"]
    hi = T_REST + pd.Timedelta(seconds=66)
    assert run(rows, iv, rests=[Rest(T_REST, T_REST - pd.Timedelta(minutes=2), hi, hi)])["verdict"].iloc[0] != NO_REST


def test_judge_exact_twenty_percent_is_candidate():
    st = RecoverySettings(rule_metrics=("frac_1min",))
    assert judge({"frac_1min": 0.56}, {"frac_1min": 0.7}, st)[0] == CANDIDATE   # −0.19999999999999987
    assert judge({"frac_1min": 0.57}, {"frac_1min": 0.7}, st)[0] == NORMAL


def test_half_recovery_over_only_when_hr_reaches_end(synth):
    rows, iv = synth
    # (가) 심박이 끝까지 있는데 못 내려옴 → 310초 초과
    flat = rows.copy()
    after = (flat["t"] >= T_REST + pd.Timedelta(seconds=5)) & flat["hr_device"].notna()
    flat.loc[after, "hr_device"] = 128.0
    r = run(flat, iv).iloc[0]
    assert np.isnan(r["half_recovery_s"]) and r["half_recovery_over_s"] == pytest.approx(r["scored_s"])
    # (나) 회복 구간 뒤쪽에 유효 HR 이 없음 → 모름 (빈칸 + notes)
    gap = flat.copy()
    gone = (gap["t"] >= T_REST + pd.Timedelta(seconds=60)) & gap["hr_device"].notna()
    gap.loc[gone, "hr_device_status"] = -10
    r = run(gap, iv).iloc[0]
    assert np.isnan(r["half_recovery_s"]) and np.isnan(r["half_recovery_over_s"]) and "절반 회복 모름" in r["notes"]


def test_baseline_is_first_of_day(tmp_path):
    # 오후 세트도 오전 안정 앉음(근무 시작 기준선)과 비교한다. 오후 안정 앉음 HR 을 80 으로 바꿔도 70
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "14:00:00"))).rows.copy()
    pm = (rows["t"] >= pd.Timestamp("2026-11-10 14:00")) & (rows["t"] < pd.Timestamp("2026-11-10 14:03")) & rows["hr_device"].notna()
    rows.loc[pm, "hr_device"] = 80.0
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    ev = run(rows, iv)
    assert list(ev["baseline_hr"]) == [pytest.approx(70), pytest.approx(70)]


def test_no_baseline_leaves_verdict_blank(tmp_path):
    # 기준선 없는 세트: 기준값이 있어도 verdict 빈칸 + "근무 시작 기준선 없음 → 회복 판정 보류" (보류 HOLD 가 아님)
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",), no_baseline=(0,))).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    r = run(rows, iv, birth_year=1996, reference={"rmssd_ratio": 0.5, "frac_1min": 0.6}).iloc[0]
    assert r["verdict"] == "" and r["hold_reason"] == "" and r["alerted"] == ""
    assert "근무 시작 기준선 없음 (앞에 기준선 구간 없음) → 회복 판정 보류" in r["notes"]


def test_first_baseline_note_when_first_set_excluded(tmp_path):
    from recovery_events import first_baseline_note
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "11:00:00"))).rows
    iv, gone = segments_from_labels(rows, DEFAULTS["labels"], exclude_at=[pd.Timestamp("2026-11-10 09:05")])
    assert "11:00 기준선" in first_baseline_note(iv, gone)
    iv2, gone2 = segments_from_labels(rows, DEFAULTS["labels"], exclude_at=[pd.Timestamp("2026-11-10 11:05")])
    assert first_baseline_note(iv2, gone2) == ""


def test_shared_signals_give_same_result(synth):
    rows, iv = synth
    sig = day_signals(rows, DEFAULTS["ibi"])
    a = run(rows, iv, birth_year=1996)
    b = run(rows, iv, birth_year=1996, signals=sig)
    pd.testing.assert_frame_equal(a, b)
    assert workday_info(iv, rows, b, DEFAULTS["ibi"], signals=sig)["baseline_hr"] == pytest.approx(70)


def test_rest_acceleration_columns(synth):
    rows, iv = synth
    r = run(rows, iv).iloc[0]
    assert r["score_acc_sd_median"] < 60 and 0 <= r["rest_active_ratio"] < 0.5   # 앉아 쉼 (휴식 창 앞쪽 2분은 부하)


@pytest.mark.parametrize("ref", [[0.6], 0.6, {}, {"rmssd": 0.6}, {"rmssd_ratio": "0.6"}, {"rmssd_ratio": 0}, {"rmssd_ratio": True},
                                 {"AM": {"rmssd_ratio": 0.6}, "EVENING": {"rmssd_ratio": 0.6}},     # 모르는 칸
                                 {"AM": {"rmssd_ratio": 0.6}, "frac_1min": 0.3},                    # 칸과 지표 섞음
                                 {"PM": 0.6}, {"PM": {}}])
def test_check_reference_rejects_bad_files(ref):
    with pytest.raises(ValueError):
        check_reference(ref)


def test_check_reference_ok_and_cli_error(tmp_path, capsys):
    flat, slotted = check_reference({"rmssd_ratio": 0.6, "frac_1min": 1})
    assert not slotted and flat == {k: {"rmssd_ratio": 0.6, "frac_1min": 1.0} for k in ("AM", "POST_LUNCH", "PM")}
    by, slotted = check_reference({"AM": {"rmssd_ratio": 0.6}, "PM": {"rmssd_ratio": 0.5}})
    assert slotted and by == {"AM": {"rmssd_ratio": 0.6}, "PM": {"rmssd_ratio": 0.5}}
    from recovery_events import main
    bad = tmp_path / "ref.yaml"
    bad.write_text("- 0.6\n", encoding="utf-8")
    with pytest.raises(SystemExit) as e:
        main(["x.csv", "--reference", str(bad)])
    assert e.value.code == 2 and "--reference" in capsys.readouterr().err


# ---------------------------------------------------------------- 시간대 칸별 기준값 (PR #79 추가 리뷰)

def test_label_rests_get_slots():
    from anomaly.schedule import Interval, REST_WINDOW
    d = "2026-11-12"
    iv = [Interval(pd.Timestamp(f"{d} {hm}"), pd.Timestamp(f"{d} {hm}") + pd.Timedelta(minutes=5), REST_WINDOW)
          for hm in ("13:45", "10:05", "14:40", "15:30")]
    # 제품 시간표 방식과 같은 뜻: 12:00 뒤 첫 휴식만 점심 직후, 다음부터 오후 (PR #123 리뷰 2번으로 시각 기준을 되돌림)
    assert [(f"{r.t:%H:%M}", r.slot) for r in rests_from_labels(iv)] == [
        ("10:05", "AM"), ("13:45", "POST_LUNCH"), ("14:40", "PM"), ("15:30", "PM")]


def test_rest_compared_with_its_own_slot_reference(tmp_path):
    # 오전·오후 세트: 오전 휴식은 AM 값, 오후 휴식은 POST_LUNCH 값과 비교 (같은 지표 값에 칸 기준만 다름)
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "14:00:00"))).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    ref = {"AM": {"rmssd_ratio": 0.5, "frac_1min": 0.6}, "POST_LUNCH": {"rmssd_ratio": 0.7, "frac_1min": 0.6}}
    ev = run(rows, iv, birth_year=1996, reference=ref)
    assert list(ev["slot"]) == ["AM", "POST_LUNCH"]
    assert list(ev["verdict"]) == [NORMAL, CANDIDATE]          # 0.5 / 0.7 = −29% 는 오후 칸에서만


def test_missing_slot_reference_leaves_verdict_blank(tmp_path):
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "14:00:00"))).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    ev = run(rows, iv, birth_year=1996, reference={"AM": {"rmssd_ratio": 0.5, "frac_1min": 0.6}})
    assert ev["verdict"].iloc[0] == NORMAL
    pm = ev.iloc[1]
    assert pm["verdict"] == "" and pm["alerted"] == "" and "이 시간대(POST_LUNCH) 기준값 없음" in pm["notes"]


def test_flat_reference_warns_and_applies_to_all_slots(tmp_path, capsys):
    from recovery_events import main
    ref = tmp_path / "ref.yaml"
    ref.write_text("rmssd_ratio: 0.5\nfrac_1min: 0.6\n", encoding="utf-8")
    csv = make_csv(tmp_path / "s.csv", starts=("09:00:00", "14:00:00"))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    assert main([str(csv), "--config", str(cfg), "--reference", str(ref), "--out", str(tmp_path / "o"),
                 "--learning-rests", "0"]) == 0
    out = capsys.readouterr().out
    assert "칸별 기준값이 아님" in out
    ev = pd.read_csv(next((tmp_path / "o").glob("*_휴식요약.csv")))
    assert list(ev["verdict"]) == [NORMAL, NORMAL]


# ---------------------------------------------------------------- 학습 기간 (2026-11-16)

def test_learning_period_counts_only_judgeable_rests():
    from anomaly.recovery import LEARNING, apply_learning
    # 0: 기준값 없어 빈칸(셈), 1: 휴식 미확인, 2: 후보, 3: 보류, 4: 기준선 없어 빈칸(세지 않음), 5: 정상, 6: 후보
    ev = pd.DataFrame({"verdict": ["", NO_REST, CANDIDATE, HOLD, "", NORMAL, CANDIDATE],
                       "alerted": ["", "", ALERT_SENT, "", "", ALERT_NONE, ALERT_SENT], "notes": [""] * 7,
                       "judgeable": [True, False, True, False, False, True, True], "learning_count": np.nan})
    out, n = apply_learning(ev, 0, RecoverySettings(learning_rests=2))
    # 판정 가능한 휴식 2번(0·2번 행)까지 학습 중 → 알림 없음. 휴식 미확인·보류·기준선 없음은 세지 않음
    assert list(out["verdict"]) == [LEARNING, NO_REST, LEARNING, HOLD, "", NORMAL, CANDIDATE]
    assert list(out["alerted"]) == [ALERT_NONE, "", ALERT_NONE, "", "", ALERT_NONE, ALERT_SENT]
    assert list(out["learning_count"]) == [1, 1, 2, 2, 2, 3, 4] and n == 4
    assert out["notes"].iloc[2].startswith("학습 2/2")


def test_learning_period_continues_across_days(synth):
    from anomaly.recovery import LEARNING, apply_learning
    rows, iv = synth
    st = RecoverySettings(learning_rests=2)
    ev = run(rows, iv, birth_year=1996, reference={"rmssd_ratio": 0.7, "frac_1min": 0.6}, settings=st)
    assert ev["verdict"].iloc[0] == CANDIDATE
    day1, n = apply_learning(ev, 0, st)
    day2, n = apply_learning(ev, n, st)
    day3, n = apply_learning(ev, n, st)
    assert day1["verdict"].iloc[0] == LEARNING and day2["verdict"].iloc[0] == LEARNING   # 1/2, 2/2
    assert day3["verdict"].iloc[0] == CANDIDATE and day3["alerted"].iloc[0] == ALERT_SENT
    off, _ = apply_learning(ev, 0, RecoverySettings(learning_rests=0))
    assert off["verdict"].iloc[0] == CANDIDATE


def test_judgeable_marks_rests_for_learning(tmp_path, synth):
    # 기준값이 없어 빈칸이어도 판정 가능(True), 근무 시작 기준선이 없거나 보류면 False (PR #81 검토)
    rows, iv = synth
    assert bool(run(rows, iv, birth_year=1996).iloc[0]["judgeable"])
    assert not bool(run(rows, iv, birth_year=1996, settings=RecoverySettings(ibi_min_valid=0.95)).iloc[0]["judgeable"])
    nb = load_csv(make_csv(tmp_path / "nb.csv", starts=("09:00:00",), no_baseline=(0,))).rows
    niv, _ = segments_from_labels(nb, DEFAULTS["labels"])
    r = run(nb, niv, birth_year=1996).iloc[0]
    assert r["verdict"] == "" and not bool(r["judgeable"])


# ---------------------------------------------------------------- PR #80 리뷰: 세트요약과 같은 공용 규칙

def test_baseline_uses_ibi_when_watch_hr_missing(synth):
    # 근무 시작 기준선 동안 워치 HR 상태 −5(IBI 정상) → 기준선은 IBI 심박 중앙값(≈70), 판정 보류 대신 계산됨
    rows, iv = synth
    base0 = T_REST - pd.Timedelta(seconds=330)
    hit = rows["hr_device"].notna() & (rows["t"] >= base0) & (rows["t"] < base0 + pd.Timedelta(seconds=180))
    rows.loc[hit, "hr_device_status"] = -5
    r = run(rows, iv, birth_year=1996).iloc[0]
    assert r["baseline_hr"] == pytest.approx(70, abs=3)   # 마지막 90초 박동별 IBI 심박 중앙값 (합성 IBI 흔들림만큼 오차)
    assert "기준선 HR 은 IBI 심박" in r["notes"]
    assert not np.isnan(r["departure_hrr_pct"])
    ev = run(rows, iv)
    assert workday_info(iv, rows, ev, DEFAULTS["ibi"], windows=DEFAULTS["windows"])["baseline_hr"] == pytest.approx(70, abs=3)


def test_departure_uses_ibi_when_watch_value_far_below(synth):
    # 멈춘 직후 워치가 '유효'로 낮은 값(90)만 냄 → 휴식 요약 출발 심박도 IBI 심박 (세트요약과 같은 departure_peak)
    rows, iv = synth
    stop = run(rows, iv)["recovery_start"].iloc[0]
    h = rows["hr_device"].notna()
    rows.loc[h & (rows["t"] >= stop - pd.Timedelta(seconds=10)) & (rows["t"] < stop + pd.Timedelta(seconds=38)),
             "hr_device_status"] = -10
    rows.loc[h & (rows["t"] >= stop) & (rows["t"] < stop + pd.Timedelta(seconds=2)), ["hr_device", "hr_device_status"]] = [90, 1]
    r = run(rows, iv).iloc[0]
    assert r["departure_source"] == "ibi" and r["departure_hr"] > 110
    assert "IBI 심박보다" in r["notes"]


def test_departure_hrr_pct_blank_when_hr_max_not_above_baseline(synth):
    # PR #80 리뷰 3: 공식은 load_hrr_pct 하나. HRmax(208 − 0.7 × 나이) ≤ 기준선이면 빈칸 (예전엔 음수가 나옴)
    rows, iv = synth
    assert np.isnan(run(rows, iv, birth_year=1800).iloc[0]["departure_hrr_pct"])
    from anomaly.features import tanaka_hr_max
    from resilience.metrics import tanaka_hr_max as m_tanaka
    assert tanaka_hr_max is m_tanaka


# ---------------------------------------------------------------- 대체 기준선 (step-plan 13단계 "근무 시작 기준선" 2·3번)

def test_fallback_baseline_used_when_start_baseline_missing(tmp_path):
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",), no_baseline=(0,))).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    r = run(rows, iv, birth_year=1996, fallback_baseline=(70.0, 40.0)).iloc[0]
    assert r["baseline_source"] == "대체" and r["baseline_hr"] == 70.0 and r["baseline_rmssd"] == 40.0
    assert r["frac_1min"] == pytest.approx(0.61, abs=0.03) and r["rmssd_ratio"] == pytest.approx(0.5, abs=0.05)
    assert bool(r["judgeable"]) and "대체 기준선 (근무 시작 기준선 없음" in r["notes"]
    judged = run(rows, iv, birth_year=1996, fallback_baseline=(70.0, 40.0),
                 reference={"rmssd_ratio": 0.5, "frac_1min": 0.6}).iloc[0]
    assert judged["verdict"] == NORMAL   # 대체 기준선으로도 판정은 한다


def test_fallback_ignored_when_start_baseline_measured(synth):
    rows, iv = synth
    r = run(rows, iv, birth_year=1996, fallback_baseline=(90.0, 10.0)).iloc[0]
    assert r["baseline_source"] == "근무 시작" and r["baseline_hr"] == pytest.approx(70, abs=1)


def test_no_fallback_still_holds(tmp_path):
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",), no_baseline=(0,))).rows
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    r = run(rows, iv, birth_year=1996, fallback_baseline=None).iloc[0]
    assert r["baseline_source"] == "" and r["verdict"] == "" and not bool(r["judgeable"])


def test_substitute_baseline_rests_not_counted_for_learning():
    from anomaly.recovery import LEARNING, apply_learning
    ev = pd.DataFrame({"verdict": ["", "", ""], "alerted": "", "notes": "", "judgeable": True, "learning_count": np.nan,
                       "baseline_source": ["근무 시작", "대체", "RMSSD 대체"]})
    out, n = apply_learning(ev, 0, RecoverySettings(learning_rests=12))
    assert n == 1 and list(out["learning_count"]) == [1, 1, 1]
    assert set(out["verdict"]) == {LEARNING} and "대체 기준선이라 안 셈" in out["notes"][1]
    done, _ = apply_learning(ev, 12, RecoverySettings(learning_rests=12))
    assert list(done["verdict"]) == ["", "", ""]   # 학습이 끝났으면 판정 대상 (셈만 안 함)


def test_schedule_day_without_any_rows_marks_rests_unconfirmed(synth):
    """근무 시간표 동안 줄이 하나도 없는 날 (워치를 켜지 않음, 시간표 밖에서만 잼): 멈추지 않고 휴식 미확인.
    가속도 SD 빈 결과가 숫자 인덱스라 `index >= 시각` 에서 TypeError 가 났다 (11-20 Kotlin 이식 실측 비교, 10-30 파일)."""
    rows, _ = synth
    start = pd.Timestamp("2026-11-10 18:00")   # 합성 세트(09:00·16:00) 뒤
    ivs = day_schedule(start, 50, 10, pd.Timestamp("2026-11-10 20:00"))
    empty = rows[rows["t"] >= pd.Timestamp("2026-11-10 23:00")]
    ev = recovery_events(empty, rests_from_schedule(ivs), ivs, DEFAULTS["ibi"], DEFAULTS["windows"])
    assert len(ev) == 2 and (ev["verdict"] == NO_REST).all()


def _acc(rows, a, z, walk):
    """[a, z) 가속도를 걷기(진폭 800, 2초 SD 약 565) 또는 가만히(일정한 값)로 바꾼다."""
    hit = rows["acc_x"].notna() & (rows["t"] >= a) & (rows["t"] < z)
    if walk:
        rows.loc[hit, "acc_z"] = 4000 + 800 * np.sin(np.arange(int(hit.sum())) * 1.3)
    else:
        rows.loc[hit, ["acc_x", "acc_y", "acc_z"]] = [10.0, 20.0, 4000.0]
    return rows


def test_partial_acc_in_window_does_not_refind(tmp_path):
    # PR #138 리뷰 1번: 버튼 150초 늦음 + 창(버튼 − 120초 ~ + 60초) 앞 10초에만 가속도 → 창을 80% 넘게 못 덮으니 다시 찾지 않음.
    # 고치기 전에는 가속도가 조금이라도 있으면 다시 찾아 부하 블록 앞쪽 걷기(T_REST)를 회복 시작으로 썼다
    rows, iv = _late_button(tmp_path, no_acc=(150 - 120 + 10, 150 + 65))
    r = run(rows, iv).iloc[0]
    assert r["verdict"] == NO_REST and "가속도 없음" in r["notes"]
    assert any("가속도 없음" in w for w in _set_warnings(rows))


def test_short_walk_across_window_start_is_found(tmp_path):
    # PR #138 리뷰 2번: 버튼 150초 늦음, 창 시작(T_REST + 30초)에 걸친 4초 걷기(+28 ~ +32초). lo 에서 자르면 양쪽 조각이
    # 2초 칸 하나씩이라 걷기가 아니게 되어, 다시 찾기가 더 앞의 부하 걷기 끝(T_REST)을 골랐다. 걸친 걷기의 끝이어야 한다
    rows, iv = _late_button(tmp_path)
    rows = _acc(rows, T_REST + pd.Timedelta(seconds=28), T_REST + pd.Timedelta(seconds=32), walk=True)
    r = run(rows, iv).iloc[0]
    assert abs((r["recovery_start"] - (T_REST + pd.Timedelta(seconds=32))).total_seconds()) < 1
    assert r["recovery_start"] == _set_start(rows)


def test_short_load_search_starts_at_load_block(tmp_path):
    # PR #138 리뷰 3번: 부하 90초(가만히 선 손 작업 70초 → 걷기 20초), 기준선 끝에 계단으로 가며 걸음(T − 120 ~ − 100초).
    # 라벨 휴식이 T − 2분(부하 시작 30초 전)부터 찾으면 그 걷기 뒤 80초 정지가 walk_still_s 를 채워 T − 100초가 회복 시작이 됐다.
    # 세트 분석처럼 부하 시작부터 찾아 T(부하 걷기 끝)여야 한다
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",), load_s={0: 90})).rows
    t = pd.Timestamp("2026-11-10 09:04:30")
    sec = lambda x: t + pd.Timedelta(seconds=x)
    rows = _acc(_acc(rows, sec(-120), sec(-100), walk=True), sec(-90), sec(-20), walk=False)
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    (rest,) = rests_from_labels(iv)
    assert rest.refind_lo == sec(-90) and rest.lo == sec(-120)          # 창(SpO2·가속도 기록)은 T − 2분 그대로
    r = run(rows, iv).iloc[0]
    assert abs((r["recovery_start"] - t).total_seconds()) < 1
    assert r["recovery_start"] == _set_start(rows)


def _set_warnings(rows):
    from types import SimpleNamespace

    from resilience.metrics import anchor_recovery
    from resilience.sets import find_blocks, find_sets
    sets, _ = find_sets(find_blocks(rows), DEFAULTS["labels"], DEFAULTS["windows"])
    return anchor_recovery(rows, sets[0], SimpleNamespace(windows=DEFAULTS["windows"])).warnings
