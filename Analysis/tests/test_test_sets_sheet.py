"""test_sets_sheet.py: 시험 세트만 따로 된 시트에 모으고, 세트기록은 건드리지 않는다."""
from __future__ import annotations

import shutil
import sys
from pathlib import Path

import pandas as pd
from openpyxl import load_workbook

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from test_sets_sheet import build_rows, write_sheet  # noqa: E402

TEMPLATE = ROOT / "templates" / "회복탄력성_수집현황판.xlsx"


def _summary():
    base = dict(date="2026-11-19", start_time="11:12:27", labels_complete="Y", notes="")
    return pd.DataFrame([
        dict(base, set_id="P1_D1_1", participant="P1", day="D1", hrr60=60.0, hrr60_frac=0.5, rmssd_recovery_ratio=0.8),
        dict(base, set_id="P1_D5_1", participant="P1", day="D5", hrr60=50.0, hrr60_frac=0.4, rmssd_recovery_ratio=0.7),
        dict(base, set_id="P1_L1_1", participant="P1", day="L1", hrr60=24.0, hrr60_frac=1.25, rmssd_recovery_ratio=0.4,
             load_hrr_pct=18.0, notes="출발 심박은 IBI 심박"),
        dict(base, set_id="P2_L1_1", participant="P2", day="L1", hrr60=20.0, hrr60_frac=1.1, rmssd_recovery_ratio=0.9),
    ])


def test_build_rows_only_test_days_and_ratio_to_d1_1():
    ev = pd.DataFrame([{"test_set": "P1_L1_1", "departure_hrr_pct": 18.5, "verdict": "부하 미달", "hold_reason": None}])
    rows = build_rows(_summary(), ev, ["L1", "L2"], {"P1_L1_1": "행인을 피해 일어남"})
    assert [r["세트ID"] for r in rows] == ["P1_L1_1", "P2_L1_1"]
    p1, p2 = rows
    assert p1["조건"].startswith("가벼운 L1")
    assert abs(p1["HRR60 D1_1 대비"] - 0.4) < 1e-9
    assert abs(p1["RMSSD 회복률 D1_1 대비"] - 0.5) < 1e-9
    assert p1["판정(휴식요약)"] == "부하 미달" and p1["출발 %HRR(판정)"] == 18.5
    assert p1["특이사항"] == "행인을 피해 일어남 / 출발 심박은 IBI 심박"
    assert p2["HRR60 D1_1 대비"] is None          # P2 D1_1 없음 → 비움
    assert p2["판정(휴식요약)"] is None and p2["특이사항"] is None


def test_write_sheet_separate_and_rewrites(tmp_path):
    board = tmp_path / "board.xlsx"
    shutil.copy(TEMPLATE, board)
    before = [[c.value for c in r] for r in load_workbook(board)["세트기록"].iter_rows()]
    rows = build_rows(_summary(), pd.DataFrame(columns=["test_set"]), ["L1"], {})
    write_sheet(board, rows, "시험_L1·L2_11-19", "제목", "왜", tmp_path / "backup")
    write_sheet(board, rows[:1], "시험_L1·L2_11-19", "제목", "왜", tmp_path / "backup")   # 다시 쓰면 통째로 바뀜
    wb = load_workbook(board)
    ws = wb["시험_L1·L2_11-19"]
    assert ws["A4"].value == "세트ID" and ws["A5"].value == "P1_L1_1" and ws["A6"].value is None
    assert [[c.value for c in r] for r in wb["세트기록"].iter_rows()] == before
    assert list((tmp_path / "backup").glob("*.xlsx"))   # 저장 전 백업 (이름이 초 단위라 같은 초면 하나)
