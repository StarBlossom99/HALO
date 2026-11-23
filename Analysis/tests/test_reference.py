"""직업군 기준값(anomaly/reference.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.recovery import HOLD, RecoverySettings
from anomaly.reference import (AFTER_WORK, DAY_FATIGUE, SHORT_FATIGUE, USUAL, alarms_per_day, build_reference,
                               condition_of, confusion, judge_3min_first, leave_one_person_out, leave_one_rest_out)

MAIN = ["D1", "D2", "D3"]


def test_condition_of():
    assert condition_of("D1", 1, MAIN) == USUAL and condition_of("D3", 1, MAIN) == USUAL
    assert condition_of("D1", 2, MAIN) == DAY_FATIGUE and condition_of("D2", 2, MAIN) == DAY_FATIGUE
    assert [condition_of("D3", n, MAIN) for n in (2, 3, 4)] == [SHORT_FATIGUE] * 3
    assert condition_of("D4", 1, MAIN) == USUAL                       # 매일 한 세트
    assert condition_of("D0", 1, MAIN) == "" and condition_of("T1", 1, MAIN) == "" and condition_of("R1", 1, MAIN) == ""


def _sets():
    # 사람 A: 평소 3세트 (rmssd_ratio 0.6, 0.7, 0.8 → 평균 0.7), 사람 B: 평소 1세트 0.3 → 사람 평균의 평균 0.5
    rows = [("A", USUAL, 0.6, 0.40, 0.80, ""), ("A", USUAL, 0.7, 0.50, 0.85, ""), ("A", USUAL, 0.8, 0.60, 0.90, ""),
            ("B", USUAL, 0.3, 0.20, 0.70, ""), ("B", USUAL, 0.9, 0.90, 0.95, HOLD),      # 보류는 기준값에서 뺌
            ("A", DAY_FATIGUE, 0.4, 0.30, 0.70, ""), ("B", DAY_FATIGUE, 0.29, 0.19, 0.6, "")]
    df = pd.DataFrame(rows, columns=["participant", "condition", "rmssd_ratio", "frac_1min", "frac_3min", "verdict"])
    for c in ["hrr60", "drop_1_3", "half_recovery_s"]:
        df[c] = np.nan
    return df


def test_reference_is_mean_of_person_means_and_skips_holds():
    ref, stats, cov = build_reference(_sets())
    assert ref["rmssd_ratio"] == pytest.approx(0.5)                     # (0.7 + 0.3) / 2, 세트 평균 0.6 이 아님
    s = stats.set_index("metric").loc["rmssd_ratio"]
    assert s["n_sets"] == 4 and s["n_people"] == 2
    assert s["mean_A"] == pytest.approx(0.7) and s["mean_B"] == pytest.approx(0.3)
    assert "hrr60" not in ref                                            # 값이 없는 지표는 기준값에 넣지 않음
    # 공분산은 사람 평균을 뺀 잔차로: 자유도 = 4세트 − 2명 = 2
    assert cov is not None and cov.shape == (3, 3)
    resid = np.log([0.6, 0.7, 0.8]) - np.log([0.6, 0.7, 0.8]).mean()
    assert cov.loc["ln_rmssd_ratio", "ln_rmssd_ratio"] == pytest.approx((resid ** 2).sum() / 2)


def test_leave_one_person_out_uses_only_others():
    st = RecoverySettings(rule_metrics=("rmssd_ratio",))
    out = leave_one_person_out(_sets(), st)
    # B 의 기준값 = A 평균 0.7 → B 평소 0.3 은 −57% 로 후보, A 의 기준값 = B 0.3 → A 는 모두 정상
    a = out[out["participant"] == "A"]
    b = out[out["participant"] == "B"]
    assert (a["verdict_lopo"] == "정상").all()
    assert list(b["verdict_lopo"]) == ["후보", HOLD, "후보"]
    assert (out["ref_people"] == 1).all()


def test_confusion_rates():
    df = pd.DataFrame({"condition": [USUAL, USUAL, USUAL, DAY_FATIGUE, SHORT_FATIGUE],
                       "v": ["정상", "후보", HOLD, "정상", "후보"]})
    t = confusion(df, "v")
    assert t.loc[USUAL, "판정"] == 2 and t.loc[USUAL, "오알림"] == pytest.approx(0.5)
    assert t.loc[DAY_FATIGUE, "놓침"] == pytest.approx(1.0) and t.loc[SHORT_FATIGUE, "놓침"] == pytest.approx(0.0)


def test_confusion_after_work_row_only_when_present():
    df = pd.DataFrame({"condition": [USUAL, AFTER_WORK], "v": ["후보", "후보"]})
    t = confusion(df, "v")
    assert list(t.index) == [USUAL, AFTER_WORK, DAY_FATIGUE, SHORT_FATIGUE]
    assert t.loc[USUAL, "오알림"] == pytest.approx(1.0)
    assert np.isnan(t.loc[AFTER_WORK, "오알림"]) and np.isnan(t.loc[AFTER_WORK, "놓침"])   # 작업 뒤는 세지 않음
    assert AFTER_WORK not in confusion(_sets(), "verdict").index


def test_after_work_rests_stay_out_of_reference():
    df = _sets()
    df.loc[len(df)] = {"participant": "A", "condition": AFTER_WORK, "rmssd_ratio": 0.1, "frac_1min": 0.1,
                       "frac_3min": 0.1, "verdict": ""}
    assert build_reference(df)[0]["rmssd_ratio"] == pytest.approx(0.5)


def test_judge_3min_first_falls_back_to_rmssd():
    st = RecoverySettings()
    ref = {"frac_3min": 0.8, "rmssd_ratio": 0.8, "frac_1min": 0.5}
    # 3분 회복분율이 있으면 그것만 본다: RMSSD 가 −50% 여도 3분 −10% 면 정상
    assert judge_3min_first({"frac_3min": 0.72, "rmssd_ratio": 0.4, "frac_1min": 0.1}, ref, st)[0] == "정상"
    assert judge_3min_first({"frac_3min": 0.64, "rmssd_ratio": 0.8}, ref, st)[0] == "후보"           # 정확히 −20%
    # 3분 값이 없거나 기준값에 3분이 없으면 RMSSD 회복률
    assert judge_3min_first({"frac_3min": np.nan, "rmssd_ratio": 0.6}, ref, st)[0] == "후보"
    assert judge_3min_first({"frac_3min": 0.1, "rmssd_ratio": 0.7}, {"rmssd_ratio": 0.8}, st)[0] == "정상"


def test_leave_one_rest_out_uses_own_other_usual_rests():
    st = RecoverySettings(rule_metrics=("rmssd_ratio",))
    out = leave_one_rest_out(_sets(), st, min_rests=2)
    a = out[out["participant"] == "A"]["verdict_own"].tolist()
    # A 평소 0.6 → 다른 평소 (0.7, 0.8) 평균 0.75 대비 −20% 후보, 0.7 → 0.7 대비 0% 정상, 0.8 → 0.65 정상
    # A 하루 피로 0.4 → 평소 3개 평균 0.7 대비 −43% 후보
    assert a == ["후보", "정상", "정상", "후보"]
    b = out[out["participant"] == "B"]["verdict_own"].tolist()
    assert b == ["", HOLD, ""]                                         # B 는 다른 평소 휴식이 모자라 비움, 보류는 그대로


def test_alarms_per_day():
    df = pd.DataFrame({"participant": ["A", "A", "A", "A", "B", "B", "B"],
                       "condition": [USUAL, USUAL, USUAL, DAY_FATIGUE, USUAL, USUAL, USUAL],
                       "v": ["후보", "정상", "정상", "후보", "정상", HOLD, ""]})
    d = alarms_per_day(df, "v", 4).set_index("participant")
    assert d.loc["A", "판정"] == 3 and d.loc["A", "후보"] == 1                # 피로 휴식은 세지 않음
    assert d.loc["A", "하루 평균"] == pytest.approx(4 / 3)
    assert d.loc["A", "하루 한 번이라도"] == pytest.approx(1 - (2 / 3) ** 4)
    assert d.loc["B", "판정"] == 1 and d.loc["B", "하루 평균"] == 0            # 보류·비움은 판정에 안 셈
    assert d.loc["전체", "판정"] == 4 and d.loc["전체", "비율"] == pytest.approx(0.25)
