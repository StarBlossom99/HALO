"""회복 판정 지표 비교(metric_compare.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.reference import DAY_FATIGUE, USUAL
from metric_compare import combo_table, fatigue_z, judge, rule_table, stability

M = {"frac_3min": "3분", "rmssd_ratio": "RMSSD"}


def _sets():
    # A 평소 4세트(3분 0.8·0.9·0.8·0.9 → 평균 0.85), B 평소 4세트(0.6·0.7·0.6·0.7 → 0.65)
    rows = [("A", f"A{i}", USUAL, v, r) for i, (v, r) in enumerate([(0.8, 0.7), (0.9, 0.8), (0.8, 0.7), (0.9, 0.8)])]
    rows += [("B", f"B{i}", USUAL, v, r) for i, (v, r) in enumerate([(0.6, 0.5), (0.7, 0.6), (0.6, np.nan), (0.7, 0.6)])]
    rows += [("A", "AF", DAY_FATIGUE, 0.5, 0.75),          # 3분만 나쁨 (0.5 < 0.85 × 0.8)
             ("B", "BF", DAY_FATIGUE, np.nan, 0.3)]        # 3분 없음, RMSSD 나쁨
    return pd.DataFrame(rows, columns=["participant", "set_id", "condition", "frac_3min", "rmssd_ratio"])


def test_judge_rules():
    ref = pd.Series([1.0, 1.0, 1.2, 0.8])                   # 평균 1.0, SD ≈ 0.163, 최솟값 0.8
    assert judge(0.79, ref, ("pct", 0.2)) is True and judge(0.81, ref, ("pct", 0.2)) is False
    assert judge(0.83, ref, ("z", 1.0)) is True and judge(0.85, ref, ("z", 1.0)) is False
    assert judge(0.79, ref, ("min", None)) is True and judge(0.8, ref, ("min", None)) is False
    assert np.isnan(judge(0.5, ref.iloc[:2], ("pct", 0.2)))   # 기준 세트 3개 미만
    assert np.isnan(judge(np.nan, ref, ("pct", 0.2)))


def test_stability_between_and_within():
    s = _sets()
    usual = s[s["condition"] == USUAL]
    st = stability(usual, s, M).set_index("metric")
    # 사람별 평균 0.85·0.65 → 사람 간 SD = 0.1414, 사람별 분산 둘 다 0.00333 → 사람 안 SD = 0.0577
    assert st.loc["frac_3min", "between_sd"] == pytest.approx(0.1414, abs=1e-3)
    assert st.loc["frac_3min", "within_sd"] == pytest.approx(0.0577, abs=1e-3)
    assert st.loc["frac_3min", "usual_n_by_person"] == "4/4"
    assert st.loc["rmssd_ratio", "usual_n_by_person"] == "4/3"
    assert st.loc["frac_3min", "computed"] == 9 and st.loc["rmssd_ratio", "computed"] == 9


def test_fatigue_z_sign():
    s = _sets()
    fz = fatigue_z(s[s["condition"] == USUAL], s[s["condition"] != USUAL], M).set_index("metric")
    assert fz.loc["frac_3min", "fatigue_n"] == 1 and fz.loc["frac_3min", "z_median"] < -5
    assert fz.loc["rmssd_ratio", "fatigue_n"] == 2


def test_rule_and_combo_tables():
    s = _sets()
    usual, fat = s[s["condition"] == USUAL], s[s["condition"] != USUAL]
    rt = rule_table(usual, fat, M, rules=[("pct", 0.2)]).set_index("metric")
    assert (rt.loc["frac_3min", "false_alarm"], rt.loc["frac_3min", "false_alarm_n"]) == (0, 8)
    assert (rt.loc["frac_3min", "fatigue_hit"], rt.loc["frac_3min", "fatigue_hit_n"]) == (1, 1)   # BF 는 3분 없음
    ct = combo_table(usual, fat, M)
    fb = ct[(ct["metrics"] == "3분 + RMSSD") & (ct["mode"].str.startswith("앞 지표"))].iloc[0]
    assert (fb["fatigue_hit"], fb["fatigue_hit_n"]) == (2, 2)   # AF 는 3분으로, BF 는 RMSSD 로 잡힘
    both = ct[(ct["metrics"] == "3분 + RMSSD") & (ct["mode"] == "둘 다")].iloc[0]
    assert both["fatigue_hit"] == 1                            # AF 는 RMSSD 정상, BF 는 RMSSD 하나만 있어 그것으로
