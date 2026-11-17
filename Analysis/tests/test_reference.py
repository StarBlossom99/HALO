"""직업군 기준값(anomaly/reference.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.recovery import HOLD, RecoverySettings
from anomaly.reference import (DAY_FATIGUE, SHORT_FATIGUE, USUAL, build_reference, condition_of, confusion,
                               leave_one_person_out)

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
