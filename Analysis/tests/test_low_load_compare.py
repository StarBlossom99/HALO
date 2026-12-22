"""low_load_compare.py 의 방법 바꾸기 시험 (합성 값만)."""
import numpy as np
import pandas as pd
import pytest

import low_load_compare as L
from anomaly import baseline as B
from anomaly.schedule import AM
from tests.test_baseline import days, history, rest


def _bl():
    return B.PersonalBaseline(learned_through="2026-01-01", n_rests=12, days=[], usual={"frac_1min": 0.4}, delta={"AM": {"frac_1min": 0.0}},
                              slot_n={"AM": 12}, load_mean=70.0, beta={"frac_1min": 0.01}, delta_hr={}, cov=None, mahal_n=0,
                              mahal_threshold=np.nan)


@pytest.mark.parametrize("name, want", [("now", 0.0), ("clamp10", 0.3), ("floor50", 0.2)])
def test_expected_at_low_load(name, want):
    with L.method(name):
        assert B.expected(_bl(), "AM", 30.0)["frac_1min"] == pytest.approx(want)


@pytest.mark.parametrize("name, slope, kept", [("now", 1, True), ("beta_off", -1, False), ("beta_neg", 1, False), ("beta_neg", -1, True)])
def test_fit_beta(name, slope, kept):
    load = pd.Series(np.linspace(-30, 30, 12))
    slots = pd.Series(["AM"] * 12)
    with L.method(name):
        per_slot, b = B._fit_metric(0.4 + slope * 0.01 * load, slots, load, B.BaselineSettings())
    assert (b is not None) == kept
    assert per_slot["AM"] == pytest.approx(0.4)


def test_method_restores_and_rejects_unknown():
    with pytest.raises(RuntimeError):
        with L.method("clamp5"):
            raise RuntimeError
    assert (B.expected, B.training_rests, B._fit_metric, B.wrong_direction_beta) == \
        (L.ORIG_EXPECTED, L.ORIG_TRAINING, L.ORIG_FIT, L.ORIG_WRONG)
    with pytest.raises(ValueError):
        with L.method("nope"):
            pass


def test_summarize_common_uses_rests_normal_in_every_method():
    base = {"start": "s", "pid": "P", "shift": "a", "low_expected": False}
    df = pd.DataFrame([{**base, "method": m, "rest_no": n, "verdict": v, "hit_0.5": True}
                       for m, n, v in [("now", 1, "정상"), ("now", 2, "후보"), ("x", 1, "정상"), ("x", 2, "정상")]])
    t = L.summarize(df).set_index("방법")
    assert t["공통 n"].tolist() == [1, 1]
    assert t.loc["now", "오알림"] == 1 and t.loc["x", "자체 50%"] == 2


def test_summarize_pairs_each_method_with_now():
    # 휴식 1·2는 now 와 x 가 둘 다 정상, 휴식 3은 x 만 정상, 휴식 4는 y 만 후보 → 공통에서 빠져도 짝에는 남는다
    base = {"start": "s", "pid": "P", "shift": "a", "low_expected": False}
    cases = [("now", 1, "정상", False), ("now", 2, "정상", True), ("now", 3, "후보", False), ("now", 4, "정상", False),
             ("x", 1, "정상", True), ("x", 2, "정상", True), ("x", 3, "정상", True), ("x", 4, "정상", True),
             ("y", 1, "정상", False), ("y", 2, "정상", True), ("y", 3, "후보", False), ("y", 4, "후보", False)]
    df = pd.DataFrame([{**base, "method": m, "rest_no": n, "verdict": v, "hit_0.5": h} for m, n, v, h in cases])
    t = L.summarize(df).set_index("방법")
    assert t["공통 n"].tolist() == [2, 2, 2]
    assert t.loc["x", "짝 n"] == 3 and (t.loc["x", "짝 지금 50%"], t.loc["x", "짝 방법 50%"]) == (1, 3)
    assert t.loc["y", "짝 n"] == 2 and (t.loc["y", "짝 지금 50%"], t.loc["y", "짝 방법 50%"]) == (1, 1)
    assert t.loc["now", "짝 n"] == 3 and t.loc["now", "짝 지금 50%"] == t.loc["now", "짝 방법 50%"] == 1


def test_now_keeps_positive_beta_like_old_code():
    # 비교의 '지금'은 12-22 전 코드: 양수 β 도 그대로 쓴다. 'beta_neg' 는 지금 baseline.py 처럼 끈다
    d = days(12)
    rows = [rest(x, AM, frac_1min=0.4 + 0.005 * (h - 60), load=h) for x, h in zip(d, np.linspace(40, 80, 12))]
    hist, st = history(rows), B.BaselineSettings(min_rests=10)
    with L.method("now"):
        assert B.learn_baseline(hist, d, settings=st).beta["frac_1min"] == pytest.approx(0.005)
    with L.method("beta_neg"):
        assert "frac_1min" not in B.learn_baseline(hist, d, settings=st).beta
    bl = B.learn_baseline(hist, d, settings=st)
    assert "frac_1min" not in bl.beta and bl.beta_off["frac_1min"] == pytest.approx(0.005)
