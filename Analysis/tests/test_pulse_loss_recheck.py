"""맥박 신호 소실 다시 보기(anomaly/monitor.py `_pulse_recheck`, 2026-12-08)와 pulse_loss_recheck.py 켬·끔 비교 테스트.
실측 CSV 없이 돈다."""
from __future__ import annotations

import pandas as pd

import anomaly.monitor as M
from anomaly.monitor import MEASURED, RECHECK, pulse_loss
from anomaly.schedule import SPO2, WORK, Interval
from pulse_loss_recheck import recheck_off
from tests.test_monitor import ACCEL, IBI, T0, make_rows

SIT = 140


def climb_then_sit(pulse_back: int, sit_at: int = SIT, seconds: int = 400, acc_on=lambda s: True):
    """0~59초 유효 심박. 60초부터 움직이며(계단) 심박을 놓치고, sit_at 초에 앉음. pulse_back 초에 심박이 돌아옴."""
    return make_rows(seconds, hr_status=lambda s: 1 if s < 60 or s >= pulse_back else -10,
                     moving=lambda s: 60 <= s < sit_at, ibi_ok=lambda s: s < 60, acc_on=acc_on)


def at(s: int) -> pd.Timestamp:
    return T0 + pd.Timedelta(seconds=s)


def test_still_after_moving_gap_fires_60s_after_last_moving_bin():
    rows = climb_then_sit(pulse_back=300)
    with recheck_off():
        assert pulse_loss(rows, IBI, ACCEL).empty               # 전 규칙: 60초가 오르는 중에 차서 거르고 다시 안 봄
    ev = pulse_loss(rows, IBI, ACCEL)
    assert len(ev) == 1
    r = ev.iloc[0]
    assert r.rule == RECHECK and r.start < at(61)
    assert at(SIT + 60) <= r.fired_at <= at(SIT + 70)            # 마지막으로 움직인 칸이 끝난 뒤 60초
    assert r.measured_s == 60 and r.acc_sd < 60


def test_pulse_back_within_60s_of_sitting_stays_quiet():
    rows = climb_then_sit(pulse_back=SIT + 41)                  # 앉은 지 41초에 심박이 돌아옴 (12-07 16:40과 같은 모양)
    assert pulse_loss(rows, IBI, ACCEL).empty


def test_missing_accel_bins_do_not_count_as_still():
    # 앉은 뒤 가속도가 끊기면 가만히 있는지 모르므로 울리지 않는다 (PR #274 리뷰)
    rows = climb_then_sit(pulse_back=300, acc_on=lambda s: s < SIT)
    assert pulse_loss(rows, IBI, ACCEL).empty
    # 한 칸(10초)만 빠지면 칸 5개가 차는 대로 울린다. 잰 시간은 가속도가 든 초만 세서 조금 늦어진다
    rows = climb_then_sit(pulse_back=400, seconds=400, acc_on=lambda s: not (SIT + 10 <= s < SIT + 20))
    ev = pulse_loss(rows, IBI, ACCEL)
    assert len(ev) == 1 and ev.iloc[0].rule == RECHECK
    assert at(SIT + 70) <= ev.iloc[0].fired_at <= at(SIT + 80)


def test_spo2_is_not_counted():
    rows = climb_then_sit(pulse_back=400, seconds=400)
    ivs = [Interval(T0, at(SIT + 20), WORK), Interval(at(SIT + 20), at(SIT + 50), SPO2), Interval(at(SIT + 50), at(600), WORK)]
    ev = pulse_loss(rows, IBI, ACCEL, ivs)
    assert len(ev) == 1 and ev.iloc[0].rule == RECHECK
    assert ev.iloc[0].fired_at >= at(SIT + 90)                    # SpO2 30초는 셈에서 빠짐
    assert ev.iloc[0].segment == WORK


def test_first_check_candidates_are_unchanged():
    rows = make_rows(240, hr_status=lambda s: 1 if s < 60 or s >= 200 else -10, ibi_ok=lambda s: s < 60)
    with recheck_off():
        before = pulse_loss(rows, IBI, ACCEL)
    after = pulse_loss(rows, IBI, ACCEL)
    pd.testing.assert_frame_equal(before, after)
    assert after.iloc[0].rule == MEASURED


def test_recheck_off_is_restored():
    orig = M._pulse_recheck
    with recheck_off():
        assert M._pulse_recheck is not orig
    assert M._pulse_recheck is orig
