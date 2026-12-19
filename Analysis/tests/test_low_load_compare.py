"""low_load_compare.py 의 방법 바꾸기 시험 (합성 값만)."""
import numpy as np
import pandas as pd
import pytest

import low_load_compare as L
from anomaly import baseline as B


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
    assert (B.expected, B.training_rests, B._fit_metric) == (L.ORIG_EXPECTED, L.ORIG_TRAINING, L.ORIG_FIT)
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
