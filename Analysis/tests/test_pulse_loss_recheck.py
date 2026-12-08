"""pulse_loss_recheck.py (맥박 신호 소실 '다시 보기' 안 비교) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import pandas as pd

import anomaly.monitor as M
from anomaly.monitor import MEASURED, pulse_loss
from pulse_loss_recheck import RECHECK, recheck
from tests.test_monitor import ACCEL, IBI, T0, make_rows


def climb_then_sit(pulse_back: int, sit_at: int = 140, seconds: int = 400):
    """0~59초 유효 심박. 60초부터 움직이며(계단) 심박을 놓치고, sit_at 초에 앉음. pulse_back 초에 심박이 돌아옴."""
    return make_rows(seconds, hr_status=lambda s: 1 if s < 60 or s >= pulse_back else -10,
                     moving=lambda s: 60 <= s < sit_at, ibi_ok=lambda s: s < 60)


def test_still_after_moving_gap_fires_only_when_rechecked():
    rows = climb_then_sit(pulse_back=300)
    assert pulse_loss(rows, IBI, ACCEL).empty                   # 지금 규칙: 60초가 오르는 중에 차서 거르고 다시 안 봄
    for variant in ("hold60", "med60"):
        with recheck(variant):
            ev = pulse_loss(rows, IBI, ACCEL)
        assert len(ev) == 1 and ev.iloc[0].rule == RECHECK
        sat = T0 + pd.Timedelta(seconds=140)
        fired = ev.iloc[0].fired_at
        if variant == "hold60":
            assert sat + pd.Timedelta(seconds=60) <= fired <= sat + pd.Timedelta(seconds=70)
        else:
            assert sat + pd.Timedelta(seconds=25) <= fired < sat + pd.Timedelta(seconds=60)


def test_pulse_back_within_60s_of_sitting_stays_quiet_with_hold60():
    rows = climb_then_sit(pulse_back=181)                       # 앉은 지 41초에 심박이 돌아옴 (12-07 16:40과 같은 모양)
    with recheck("hold60"):
        assert pulse_loss(rows, IBI, ACCEL).empty
    with recheck("med60"):
        assert len(pulse_loss(rows, IBI, ACCEL)) == 1           # 앞 60초 중앙값은 30초 남짓 가만히 있으면 울림


def test_current_candidates_are_unchanged():
    rows = make_rows(240, hr_status=lambda s: 1 if s < 60 or s >= 200 else -10, ibi_ok=lambda s: s < 60)
    before = pulse_loss(rows, IBI, ACCEL)
    with recheck("hold60"):
        after = pulse_loss(rows, IBI, ACCEL)
    pd.testing.assert_frame_equal(before, after)
    assert after.iloc[0].rule == MEASURED


def test_patch_is_restored():
    orig = M._pulse_loss_piece
    with recheck("hold60"):
        assert M._pulse_loss_piece is not orig
    assert M._pulse_loss_piece is orig
