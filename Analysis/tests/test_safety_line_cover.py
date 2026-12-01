"""safety_line_cover: 공백 세기와 5분 이어서 잰 창."""
from pathlib import Path

import pandas as pd
import pytest

import safety_line_cover as slc
from safety_line_cover import cover_windows, gap_kinds, main

T0 = pd.Timestamp("2026-12-01 10:00")


def hr(points, status=1):
    """points: (초, 심박) 목록."""
    t = [T0 + pd.Timedelta(seconds=s) for s, _ in points]
    return pd.DataFrame({"t": t, "hr_device": [float(v) for _, v in points], "hr_device_status": status, "usable": status == 1})


def grades(values):
    return pd.DataFrame({"minute": [T0 + pd.Timedelta(minutes=i) for i in range(len(values))], "grade": values})


FULL = [(s, 90) for s in range(0, 300, 10)]


def test_gap_kinds_by_both_sides():
    h = hr([(0, 160), (61, 170), (122, 100), (183, 100), (244, 160), (304, 160)])   # 61초 공백 넷, 마지막 60초는 안 셈
    assert gap_kinds(h, 150) == {"위→위": 1, "위→아래": 1, "아래→아래": 1, "아래→위": 1}


def test_gap_kinds_skips_invalid_rows():
    h = pd.concat([hr([(0, 160), (61, 160)]), hr([(30, 160)], status=-10)])
    assert gap_kinds(h, 150) == {"위→위": 1}


@pytest.mark.parametrize("points, status, want", [
    (FULL, 1, True),
    ([p for p in FULL if p[0] >= 70], 1, False),    # 창 처음이 70초 빔
    ([p for p in FULL if p[0] <= 220], 1, False),   # 창 끝이 80초 빔
    (FULL, -10, False),                             # 유효 HR 이 하나도 없음
])
def test_cover_needs_no_long_gap_including_edges(points, status, want):
    assert cover_windows(hr(points, status), grades([0] * 5))["covered"].tolist() == [want]


def test_cover_overlap_and_disjoint():
    w = cover_windows(hr([(s, 90) for s in range(0, 660, 10)]), grades([0, 1] * 5 + [2]))   # 등급 0·1 이 10분, 2 는 1분
    assert w["state"].unique().tolist() == ["정지·가벼움(등급 0·1)"]
    assert len(w) == 6 and int(w["disjoint"].sum()) == 2


def test_cover_moving_state():
    w = cover_windows(hr([(0, 90)]), grades([2] * 5))
    assert w["state"].tolist() == ["움직임(등급 2)"] and w["covered"].tolist() == [False]


def test_cover_skips_off_wrist_minutes():
    assert cover_windows(pd.concat([hr(FULL), hr([(125, 0)], status=-3)]), grades([0] * 5)).empty


@pytest.mark.parametrize("bad", ["P4", "P4:어제", ":2026-12-01T14:03"])
def test_bad_second_sweep_is_an_error(tmp_path, capsys, bad):
    with pytest.raises(SystemExit) as e:
        main([str(tmp_path), "--second-sweep", bad])
    assert e.value.code == 2 and "--second-sweep" in capsys.readouterr().err


def test_second_sweep_after_data_only_warns(tmp_path, monkeypatch, capsys):
    """그 시각 뒤에 줄이 없으면 NaT 로 멈추지 않고 경고만 낸다 (PR #243 리뷰)."""
    cfg = slc.load_config(Path(slc.__file__).with_name("config.yaml"))
    cfg.birth_years["P9"] = 1990
    t = pd.date_range(T0, periods=600, freq="s")
    rows = pd.DataFrame({"t": t, "hr_device": 90.0, "hr_device_status": 1, "acc_x": 0.0, "acc_y": 0.0, "acc_z": 4096.0,
                         "label_block": None, "label_posture": None, "memo": None})
    monkeypatch.setattr(slc, "load_config", lambda *_: cfg)
    monkeypatch.setattr(slc, "collect_csvs", lambda *_: [tmp_path / "x.csv"])
    monkeypatch.setattr(slc, "iter_days", lambda *_: [("P9", "P9", "2026-12-01", None, rows)])
    assert main([str(tmp_path), "--out", str(tmp_path), "--second-sweep", "P9:2026-12-01T18:00"]) == 0
    out = capsys.readouterr().out
    assert "그 시각 뒤에 데이터가 없음" in out and "[4]" not in out
