"""실행: (Analysis 폴더에서) python -m pytest -q"""
from __future__ import annotations

import shutil
import sys
from datetime import date, time
from pathlib import Path

import numpy as np
import pandas as pd
import pytest
from openpyxl import load_workbook

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import analyze  # noqa: E402
from resilience.config import load_config  # noqa: E402
from resilience.excel import COLUMNS  # noqa: E402
from resilience.ibi import apply_filters, extract_beats, rmssd  # noqa: E402
from resilience.loader import load_csv  # noqa: E402
from resilience.metrics import segment_summary, set_metrics  # noqa: E402
from resilience.sets import find_blocks, find_sets  # noqa: E402
from tests.synth import make_csv  # noqa: E402

TEMPLATE = ROOT / "templates" / "회복탄력성_수집현황판.xlsx"
TEST_CSV = ROOT / "data" / "test" / "galaxy_watch_full_2026-11-06_GalaxyWatch8-RETT_0000-1121.csv"


def write_config(tmp: Path) -> Path:
    shutil.copy(TEMPLATE, tmp / "board.xlsx")
    cfg = tmp / "config.yaml"
    cfg.write_text(
        'workbook: board.xlsx\nreports_dir: reports\ndays:\n  "2026-11-10": D1\n'
        'participants:\n  P2: ["abcd1234"]\n', encoding="utf-8")
    return cfg


# ---------- IBI 필터 ----------

def _beats(vals, stats=None):
    stats = stats or [0] * len(vals)
    rows = pd.DataFrame({
        "t": [pd.Timestamp("2026-11-10 09:00:08")], "label_block": ["휴식"],
        "ibi_list": [";".join(map(str, vals))], "ibi_status_list": [";".join(map(str, stats))],
    })
    return apply_filters(extract_beats(rows), 300, 2000, 0.2, 5)


def test_filter_status_range_and_jump():
    b = _beats([800, 810, 2300, 805, 250, 1200, 820, 815], [0, 0, 0, -1, 0, 0, 0, 0])
    # 2300 범위 밖, 805 status −1, 250 범위 밖, 1200 은 직전(810) 대비 +48% → 탈락
    assert b["valid"].tolist() == [True, True, False, False, False, False, False, True]
    # 820 은 직전 status·범위 통과 박동 1200 대비 −32% → 탈락, 815 는 820 대비 −0.6% → 통과
    assert b["ok_range"].sum() == 5


def test_filter_does_not_lock_on_outlier():
    # 1262 가 직전 1089 대비 +16% 로 통과해도 이후 정상 박동이 줄줄이 탈락하지 않아야 함 (11-06 사례)
    b = _beats([1089, 1262, 894, 906, 929, 867])
    assert b["valid"].tolist() == [True, True, False, True, True, True]


def test_rmssd_uses_only_adjacent_valid_pairs():
    b = _beats([800, 840, 800, 2300, 800, 840, 800])
    val, pairs = rmssd(b, min_pairs=1)
    # 2300 양옆은 이웃이 아니므로 차이 4개(40씩)만 사용
    assert pairs == 4 and val == pytest.approx(40.0)


# ---------- 합성 세트 ----------

@pytest.fixture()
def synth(tmp_path):
    return make_csv(tmp_path / "galaxy_watch_full_2026-11-10_SYNTH_0000-2359.csv")


def test_synthetic_set_metrics(synth, tmp_path):
    cfg = load_config(write_config(tmp_path))
    rec = load_csv(synth)
    beats = apply_filters(extract_beats(rec.rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rec.rows), cfg.labels, cfg.windows)
    assert len(sets) == 2 and all(s.complete for s in sets)

    m = set_metrics(rec.rows, beats, sets[0], cfg)
    assert m["labels_complete"] == "Y"
    assert m["wear_connected_ratio"] > 0.99
    assert m["usable_hr_ratio"] == pytest.approx(1.0)
    assert m["recovery_ibi_ratio"] == pytest.approx(0.9, abs=0.02)
    assert m["baseline_hr"] == pytest.approx(70, abs=0.5)
    assert m["load_peak_hr"] == pytest.approx(130, abs=0.5)
    assert m["recovery_1min_hr"] == pytest.approx(93.3, abs=1.5)
    assert m["baseline_rmssd"] == pytest.approx(40, abs=3)
    assert m["recovery_rmssd"] == pytest.approx(20, abs=3)
    assert m["recovery_time_s"] == pytest.approx(119, abs=4)
    assert m["battery_start"] == 90


def test_end_to_end_writes_only_allowed_cells(synth, tmp_path):
    cfg_path = write_config(tmp_path)
    before = load_workbook(tmp_path / "board.xlsx")
    assert analyze.main([str(synth), "--config", str(cfg_path)]) == 0

    after = load_workbook(tmp_path / "board.xlsx")
    ws_b, ws_a = before["세트기록"], after["세트기록"]
    rows = {ws_a.cell(r, 1).value: r for r in range(5, 37)}
    allowed = {(rows[sid], col) for sid in ("P2_D1_1", "P2_D1_2") for col in COLUMNS}

    # 허용한 칸만 바뀌고, 나머지(수기·수식·다른 시트)는 그대로
    for name in before.sheetnames:
        for row in before[name].iter_rows():
            for c in row:
                if name == "세트기록" and (c.row, c.column_letter) in allowed:
                    continue
                assert after[name][c.coordinate].value == c.value, f"{name}!{c.coordinate} 바뀜"

    r = rows["P2_D1_1"]
    assert 0.99 < ws_a[f"J{r}"].value <= 1
    assert ws_a[f"L{r}"].value == pytest.approx(0.9, abs=0.02)
    assert ws_a[f"Q{r}"].value == pytest.approx(130, abs=0.5)
    assert isinstance(ws_a[f"U{r}"].value, int)
    assert ws_a[f"X{r}"].value == ws_b[f"X{r}"].value  # 수식 유지
    assert ws_a[f"E{r}"].value.date() == date(2026, 11, 10)
    assert ws_a[f"E{r}"].number_format == "yyyy-mm-dd"
    assert ws_a[f"F{r}"].value == time(9, 0, 0)
    assert ws_a[f"M{r}"].value == "Y"
    assert (ws_a[f"N{r}"].value, ws_a[f"O{r}"].value) == (90, 88)
    # 수기 칸(G~I, V, W)은 비어 있는 그대로
    assert all(ws_a[f"{c}{r}"].value is None for c in "GHIVW")

    rep = tmp_path / "reports"
    assert (rep / "2026-11-10" / "P2_D1_1.png").exists()
    assert (rep / "세트요약.csv").exists()
    assert list((rep / "backup").glob("*.xlsx"))


def test_unmapped_watch_is_not_written(tmp_path):
    csv = make_csv(tmp_path / "x.csv", device="Galaxy Watch8 (OTHER) (ffff0000)")
    cfg_path = write_config(tmp_path)
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    assert all(ws[f"{c}{r}"].value is None for r in range(5, 37) for c in COLUMNS)


# ---------- 11-06 사전 테스트 CSV (data/ 는 git 제외라 없으면 건너뜀) ----------

@pytest.mark.skipif(not TEST_CSV.exists(), reason="data/test CSV 없음")
def test_real_test_csv_no_sets_and_reference_ratios(tmp_path):
    cfg = load_config(write_config(tmp_path))
    rec = load_csv(TEST_CSV)
    beats = apply_filters(extract_beats(rec.rows), **cfg.ibi)
    blocks = find_blocks(rec.rows)
    sets, _ = find_sets(blocks, cfg.labels, cfg.windows)
    assert sets == []

    seg = segment_summary(rec.rows, beats, blocks, cfg).set_index("start")
    # 참고값: 노트북 31%, 손 정지 91%, 키보드 65% (status=0 & 300~2000ms 기준)
    assert seg.loc["11:00:14", "ibi_ratio_status_range"] == pytest.approx(0.31, abs=0.03)
    assert seg.loc["11:14:32", "ibi_ratio_status_range"] == pytest.approx(0.91, abs=0.03)
    assert seg.loc["11:18:00", "ibi_ratio_status_range"] == pytest.approx(0.65, abs=0.03)
    # 11:02~11:14 연동 해제 공백이 안정 앉음 블록의 착용·연결 비율을 끌어내려야 함
    whole = seg[(seg["block"] == "안정 앉음") & (seg["part"] == "블록 전체")].iloc[0]
    assert whole["wear_connected_ratio"] < 0.4
    # 가속도: 정지 구간 중앙값 12~30, 키보드 구간 140 이상
    assert 12 <= seg.loc["11:14:32", "acc10s_std_median"] <= 30
    assert seg.loc["11:18:00", "acc10s_std_median"] >= 140

    assert analyze.main([str(TEST_CSV), "--config", str(tmp_path / "config.yaml"), "--no-plots"]) == 0
