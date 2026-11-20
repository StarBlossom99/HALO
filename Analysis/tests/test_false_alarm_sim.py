"""false_alarm_sim: 휴식 흔들림을 회복 속도와 함께 움직이게 바꾸는 부분과 집계."""
from __future__ import annotations

import math

import numpy as np

from false_alarm_sim import SLOW_TAU, couple_rmssd, summarize
from tests.synth_shift import DaySpec, RestSpec


def _spec() -> DaySpec:
    return DaySpec("2026-12-01", base_jitter=16.0, rests=[RestSpec(tau=55.0), RestSpec(tau=80.0), RestSpec(tau=140.0)])


def test_without_noise_jitter_follows_recovery_speed():
    spec = _spec()
    couple_rmssd([spec], sigma=0.0, tau_sd=0.2, rng=np.random.RandomState(0))
    assert [r.tau for r in spec.rests] == [55.0, 80.0, 140.0]   # 기본 흔들림(0.2)이면 회복 속도는 그대로
    assert spec.rests[0].jitter == 16.0
    assert math.isclose(spec.rests[1].jitter, 16.0 * (55 / 80) ** 0.5)
    assert spec.rests[2].jitter < spec.rests[1].jitter         # 느린 회복일수록 RMSSD 가 낮다


def test_smaller_tau_sd_pulls_normal_rests_toward_typical_but_keeps_slow_ones():
    spec = _spec()
    couple_rmssd([spec], sigma=0.0, tau_sd=0.1, rng=np.random.RandomState(0))
    assert math.isclose(spec.rests[1].tau, 55 * (80 / 55) ** 0.5)
    assert spec.rests[2].tau == 140.0 and spec.rests[2].tau >= SLOW_TAU


def test_summarize_counts_false_alarms_on_judged_normal_rests_only():
    base = {"sigma": 0.1, "tau_sd": 0.2, "seed": 1, "quality": "ok", "walk": True, "if_caution": ""}
    rows = [dict(base, date="d1", slow=False, verdict="정상", triggers=""),
            dict(base, date="d1", slow=False, verdict="후보", triggers="회복 규칙;추세"),
            dict(base, date="d2", slow=False, verdict="학습 중", triggers=""),          # 판정 전이라 안 셈
            dict(base, date="d2", slow=False, verdict="보류", triggers="", quality="poor"),
            dict(base, date="d2", slow=True, verdict="후보", triggers="회복 규칙")]
    s = summarize(rows, {})
    assert (s["정상_휴식"], s["오알림"], s["오알림률"]) == (2, 1, 0.5)
    assert s["판정_근무일"] == 2 and s["하루당"] == 0.5
    assert s["근거"] == "회복 규칙 1, 추세 1"
    assert (s["느린_회복"], s["느린_회복_후보"]) == (1, 1)
