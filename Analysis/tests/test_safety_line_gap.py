"""최소 안전선 무효 HR 처리 비교(safety_line_gap.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import pandas as pd

from resilience.metrics import hr_series
from safety_line_gap import INVALID_STATUS, first_long, inject_invalid, invalid_runs, thin_cycle, window_alert
from tests.test_monitor import BIRTH, T0, make_rows

THR = 180 - (2026 - BIRTH)        # 154


def test_invalid_runs_lengths():
    # 0~9 유효, 10~39 무효(30초), 40~49 유효, 50~54 무효(5초)
    rows = make_rows(55, hr_status=lambda s: -10 if 10 <= s < 40 or s >= 50 else 1)
    assert invalid_runs(hr_series(rows)) == [30.0, 5.0]
    assert invalid_runs(hr_series(make_rows(20))) == []


def test_thin_cycle_drops_last_15s_of_each_120s():
    rows = make_rows(240)
    kept = thin_cycle(rows)
    sec = (kept["t"] - rows["t"].iloc[0]).dt.total_seconds()
    assert ((sec % 120) < 105).all()
    assert hr_series(kept).shape[0] == 2 * 105


def test_inject_invalid_ratio_and_seed():
    rows = make_rows(1000)
    a, b = inject_invalid(rows, 0.5, seed=3), inject_invalid(rows, 0.5, seed=3)
    bad = (a["hr_device_status"] == INVALID_STATUS).sum()
    assert 500 <= bad <= 560                                      # 목표 이상, 마지막 덩어리만큼 넘을 수 있음
    pd.testing.assert_frame_equal(a, b)                           # 같은 seed 면 같은 결과
    assert (rows["hr_device_status"].dropna() == 1).all()         # 원본은 그대로
    assert inject_invalid(rows, 0, seed=0).equals(rows)


def test_first_long_gap_setting_breaks_or_keeps_run():
    # 9분 동안 기준 위, 3분 20초~4분 50초(200~289초) 90초 동안 HR 이 무효 (최소 안전선 5분, 2026-12-01)
    rows = make_rows(540, hr=lambda s: 170.0, hr_status=lambda s: INVALID_STATUS if 200 <= s < 290 else 1)
    kept = first_long(rows, BIRTH, None)                          # 끊지 않음 → 300초에 후보
    assert kept is not None and (kept - T0).total_seconds() < 310
    assert first_long(rows, BIRTH, 120) == kept                   # 90초 공백은 120초 기준으로 안 끊김
    assert first_long(rows, BIRTH, 60) is None                    # 60초 기준이면 끊겨 앞 3분 20초·뒤 4분 10초로는 안 닿음


def test_window_alert_needs_valid_share():
    rows = make_rows(700, hr=lambda s: 170.0)
    hit = window_alert(rows, THR, min_valid=0.7, min_over=0.9)
    assert hit is not None and 599 <= (hit - T0).total_seconds() <= 601
    sparse = make_rows(700, hr=lambda s: 170.0, hr_status=lambda s: 1 if s % 2 == 0 else INVALID_STATUS)
    assert window_alert(sparse, THR, min_valid=0.7, min_over=0.9) is None   # 유효 50% 뿐
    assert window_alert(sparse, THR, min_valid=0.3, min_over=0.9) is not None


def test_longest_valid_gap_spans_block_edges():
    from safety_line_gap import longest_valid_gap
    # 0~59 유효, 60~199 무효, 200~ 유효. 블록은 100~150초: 블록과 겹치는 유효 간격은 59.5 → 200.5 초 = 141초
    hr = hr_series(make_rows(260, hr_status=lambda s: 1 if s < 60 or s >= 200 else INVALID_STATUS))
    a, b = T0 + pd.Timedelta(seconds=100), T0 + pd.Timedelta(seconds=150)
    assert longest_valid_gap(hr, a, b) == 141.0
    # 블록 뒤로 유효 HR 이 없으면 블록 끝에서 자른다 (59.5 → 150 = 90.5초)
    hr_end = hr_series(make_rows(260, hr_status=lambda s: 1 if s < 60 else INVALID_STATUS))
    assert longest_valid_gap(hr_end, a, b) == 90.5
    # 블록 앞에 유효 HR 이 있으면 블록 시작을 끝점으로 넣지 않는다 (간격이 둘로 쪼개지지 않음)
    assert longest_valid_gap(hr, T0 + pd.Timedelta(seconds=30), b) == 141.0


def test_product_cycle_gap_is_worst_phase():
    from safety_line_gap import longest_valid_gap, product_cycle_hr, worst_product_gap
    # 0~59 유효, 60~159 무효(100초), 160~ 유효. 쉼이 무효 바로 앞뒤에 걸리면 간격이 15초 + 다시 켠 뒤 3초만큼 늘 수 있다
    hr = hr_series(make_rows(400, hr_status=lambda s: 1 if s < 60 or s >= 160 else INVALID_STATUS))
    a, b = T0 + pd.Timedelta(seconds=60), T0 + pd.Timedelta(seconds=160)
    real = longest_valid_gap(hr, a, b)
    worst = worst_product_gap(hr, a, b)
    assert real == 101.0 and real < worst <= real + 2 * (15 + 3)
    thinned = product_cycle_hr(hr, T0)
    sec = (thinned["t"] - T0).dt.total_seconds() % 120
    assert (sec < 105).all() and not thinned.loc[sec < 3, "usable"].any()


def test_stair_load_blocks_drops_tiny_and_unclosed_blocks():
    from types import SimpleNamespace
    from resilience.config import DEFAULTS
    from safety_line_gap import stair_load_blocks
    cfg = SimpleNamespace(labels={"baseline": "안정 앉음", "load": ["선 채 팔 작업", "기타"], "rest": "휴식",
                                  "load_memo": "", "skip_memos": ["자전거"], "only_memos": []},
                          quality={"label_break_s": 60}, windows=dict(DEFAULTS["windows"]))
    rows = make_rows(900)
    s = (rows["t"] - T0).dt.total_seconds()
    lab = pd.Series("", index=rows.index)
    lab[s < 120] = "안정 앉음"                                   # 세트 1: 기준선 → 부하 120초 → 휴식
    lab[(s >= 120) & (s < 240)] = "선 채 팔 작업"
    lab[(s >= 240) & (s < 360)] = "휴식"
    lab[(s >= 360) & (s < 480)] = "안정 앉음"                     # 세트 2: 부하가 줄 하나(0.2초) — 버튼 오입력
    lab[(s >= 480) & (s < 480.1)] = "선 채 팔 작업"
    lab[(s >= 480.1) & (s < 600)] = "휴식"
    lab[(s >= 600) & (s < 720)] = "안정 앉음"                     # 세트 3: 부하 뒤에 휴식 없음
    lab[s >= 720] = "선 채 팔 작업"
    rows["label_block"], rows["memo"] = lab, ""
    keep, dropped, short = stair_load_blocks(cfg, rows, max_block_s=600)
    assert [round(b.duration_s) for b in keep] == [120]
    assert short == 1
    assert len(dropped) == 1 and "휴식 라벨 없음" in dropped[0]
