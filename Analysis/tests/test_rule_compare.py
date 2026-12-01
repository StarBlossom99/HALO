"""회복 규칙 비교(rule_compare.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

import anomaly.baseline as B
from anomaly.recovery import CANDIDATE, RecoverySettings, judge
from anomaly.reference import DAY_FATIGUE, USUAL, judge_3min_first
from rule_compare import (NEW, OLD, auc, both_judged, cancel_sim, change, hits, judge_shift, mcnemar, reference_of, score_halo,
                          score_sets, use_rule)

REF = {"rmssd_ratio": 0.7, "frac_1min": 0.5, "frac_3min": 0.8}


@pytest.mark.parametrize("row", [
    dict(rmssd_ratio=0.56, frac_1min=0.5, frac_3min=0.8),       # 정확히 20% 나쁜 RMSSD (소수 오차 경계)
    dict(rmssd_ratio=0.7, frac_1min=0.39, frac_3min=0.8),       # 1분만 나쁨
    dict(rmssd_ratio=0.3, frac_1min=0.5, frac_3min=0.8),        # RMSSD 만 나쁨: 새 규칙은 3분이 있어 안 봄
    dict(rmssd_ratio=0.3, frac_1min=np.nan, frac_3min=np.nan),  # 3분 없음 → 새 규칙도 RMSSD
    dict(rmssd_ratio=0.7, frac_1min=0.5, frac_3min=0.6),        # 3분만 나쁨
])
def test_change_matches_product_judges(row):
    st = RecoverySettings()
    assert (hits(pd.Series([change(row, REF, OLD)]))[0] == 1) == (judge(row, REF, st)[0] == CANDIDATE)
    assert (hits(pd.Series([change(row, REF, NEW)]))[0] == 1) == (judge_3min_first(row, REF, st)[0] == CANDIDATE)


def test_change_without_metric_or_reference():
    none = dict(rmssd_ratio=np.nan, frac_1min=np.nan, frac_3min=0.5)
    assert np.isnan(change(none, REF, OLD)) and change(none, REF, NEW) == pytest.approx(-0.375)
    assert np.isnan(change(none, {}, NEW)) and np.isnan(change(none, {"frac_3min": 0.0}, NEW))
    few = pd.DataFrame({"rmssd_ratio": [1, 1, 1], "frac_1min": [1, 1, np.nan], "frac_3min": [np.nan] * 3})
    assert list(reference_of(few)) == ["rmssd_ratio"]


def test_score_sets_leaves_own_rest_out():
    rows = [("A", USUAL, v) for v in (0.8, 0.8, 0.8, 0.4)] + [("A", DAY_FATIGUE, 0.7), ("B", USUAL, 0.8), ("B", DAY_FATIGUE, 0.1)]
    d = pd.DataFrame(rows, columns=["participant", "condition", "frac_3min"]).assign(
        rmssd_ratio=np.nan, frac_1min=np.nan, judgeable=True)
    s = score_sets(d)
    assert s[NEW].iloc[3] == pytest.approx(-0.5)                        # 자기를 뺀 평균 0.8
    assert s[NEW].iloc[4] == pytest.approx(0.0)                         # 피로는 평소 4개 평균 0.7
    assert s.loc[s["participant"].eq("B"), NEW].isna().all()            # 다른 평소 휴식 3개 미만


def test_score_halo_leaves_shift_out_and_same_slot():
    rows = [("P1", "d1", "AM", 0.8)] * 3 + [("P1", "d2", "AM", 0.4), ("P1", "d2", "AM", 0.8), ("P1", "d2", "PM", 0.4)]
    d = pd.DataFrame(rows, columns=["who", "date", "slot", "frac_3min"]).assign(
        rmssd_ratio=np.nan, frac_1min=np.nan, judgeable=True)
    j = score_halo(d)
    assert j[NEW].iloc[3] == pytest.approx(-0.5)                        # d2 의 다른 휴식은 안 씀
    assert j[NEW].iloc[:3].isna().all() and np.isnan(j[NEW].iloc[5])    # 다른 근무 2개뿐 · 칸이 다름


def test_mcnemar_and_auc():
    a = pd.Series([True] * 11 + [False] * 3)
    assert mcnemar(a, pd.Series([False] * 14))[:2] == (11, 0)
    assert mcnemar(a, pd.Series([False] * 14))[2] == pytest.approx(2 / 2 ** 11)
    assert mcnemar(a, a) == (0, 0, 1.0)
    assert auc(pd.Series([0, 0.1]), pd.Series([-0.5, -0.4])) == 1.0 and np.isnan(auc(pd.Series([], dtype=float), a))


def _days(values, date, who="P1"):
    n = len(values)
    return pd.DataFrame({"who": who, "date": date, "rest_no": range(1, n + 1), "slot": "AM", "judgeable": True, "notes": "",
                         "baseline_source": "근무 시작", "baseline_hr": 80.0, "rest_end_hr": 85.0, "departure_hrr_pct": 60.0,
                         "rmssd_ratio": 0.7, "frac_1min": 0.5, "frac_3min": values, "hrr60": 30.0, "drop_1_3": 10.0,
                         "half_recovery_s": 60.0, "rmssd_recovery": 30.0})


def test_judge_shift_rules_and_trend_restore():
    hist = pd.concat([_days([0.8] * 6, "2026-01-01"), _days([0.8] * 6, "2026-01-02")], ignore_index=True)
    day = _days([0.8, 0.74, 0.66], "2026-01-03")                        # 3분만 두 번 이어 하락, 첫 휴식 대비 −17.5%
    before = (B.judge, B._trend_hit)
    old, new = (judge_shift(r, day, hist, 12) for r in (OLD, NEW))
    assert (B.judge, B._trend_hit) == before                            # 바꾼 규칙을 되돌림
    assert old["verdict"].eq(CANDIDATE).sum() == 0
    assert new["verdict"].eq(CANDIDATE).tolist() == [False, False, True] and new["triggers"].iloc[2] == B.TREND
    assert judge_shift(OLD, day, hist.iloc[:11], 12) is None            # 학습 모자람
    assert judge_shift(OLD, day, hist, 12, alert_days=["2026-01-02"]) is None


def test_replay_keeps_candidates_and_cancels_out_of_learning():
    hist = pd.concat([_days([0.8] * 6, "2026-01-01"), _days([0.8] * 7, "2026-01-02")], ignore_index=True).assign(
        verdict="학습 중", alerted="없음")
    day = _days([0.8], "2026-01-03")
    assert judge_shift(OLD, day, hist, 13, keep_status=True) is not None
    hist.loc[3, ["verdict", "alerted"]] = [CANDIDATE, "취소"]              # 앱처럼 학습에서 빠짐 → 12개뿐
    assert judge_shift(OLD, day, hist, 13, keep_status=True) is None
    assert judge_shift(OLD, day, hist, 13) is not None                    # 기본(그 근무 빼기)은 모두 넣음


def test_both_judged_uses_same_denominator():
    d = pd.DataFrame({OLD: [-0.3, np.nan, 0.1], NEW: [-0.1, -0.5, np.nan]})
    assert list(both_judged(d).index) == [0]


def test_use_rule_restores_after_error():
    before = (B.judge, B._trend_hit)
    with pytest.raises(RuntimeError):
        with use_rule(NEW):
            raise RuntimeError
    assert (B.judge, B._trend_hit) == before


def test_cancel_sim_is_reproducible():
    cv = {"rmssd_ratio": 0.23, "frac_1min": 0.66, "frac_3min": 0.14}
    o, n = (cancel_sim(cv, r, n=50) for r in (OLD, NEW))
    assert np.array_equal(o, cancel_sim(cv, OLD, n=50))
    assert o[-1] > o[0] and n[-1] < o[0]                                # 옛 규칙만 날마다 늘어남
