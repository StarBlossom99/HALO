"""시험 세트(가벼운 부하 L1·L2 등)를 현황판의 따로 된 시트에 정리한다. 세트기록·현황판 집계에는 쓰지 않는다.

시험 세트는 config excel.skip_days 라 analyze.py 가 세트기록에 쓰지 않는다(32세트 집계·매일 한 세트와 안 섞임).
이 스크립트는 그 세트들만 모아 새 시트(기본 '시험_L1·L2_11-19')를 통째로 다시 만든다. 같은 이름 시트가 있으면 지우고 새로 만든다.

입력 (먼저 돌려 둘 것)
  - reports/세트요약.csv          ← analyze.py (세트 분할·세트 지표, 기준선 = 그 세트의 안정 앉음 마지막 3분)
  - reports/recovery_events/*_휴식요약.csv ← recovery_events.py (제품 판정, 기준선 = 그날 첫 기준선, test_set 열로 세트를 찾음)

열 정의
  - 부하 %HRR(세트): 세트요약 load_hrr_pct. (출발 심박 − 세트 기준선) ÷ (최대 심박 − 세트 기준선) × 100
  - 출발 %HRR(판정): 휴식요약 departure_hrr_pct. 같은 식이지만 기준선이 그날 첫 기준선(근무 시작 기준선). 부하 미달(30% 미만) 판정은 이 값으로 한다
  - HRR60 = 출발 심박 − 회복 1분 심박(bpm), 1분 회복분율 = HRR60 ÷ (출발 심박 − 기준선), RMSSD 회복률 = 회복 RMSSD ÷ 기준선 RMSSD (세트요약 hrr60·hrr60_frac·rmssd_recovery_ratio)
  - D1_1 대비 = 그 값 ÷ 본인 D1_1 값 (세트기록의 '평소 대비'와 같은 기준). 0.8 아래면 규칙 없이 판정했을 때 "20% 이상 나쁨"
  - 판정·보류 이유: 휴식요약 verdict·hold_reason

실행 (Analysis 폴더에서, 현황판 엑셀을 닫고):
  .\\.venv\\Scripts\\python test_sets_sheet.py
  .\\.venv\\Scripts\\python test_sets_sheet.py --note "P1_L2_1=휴식 +421초에 일어남"
"""
from __future__ import annotations

import argparse
import math
import shutil
import sys
from copy import copy
from datetime import date, datetime, time
from pathlib import Path

import pandas as pd
from openpyxl import load_workbook
from openpyxl.styles import Alignment, Font

from resilience.config import load_config

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

CONDITIONS = {"L1": "가벼운 L1 (평지 걷기 3분)", "L2": "가벼운 L2 (박스 없이 2개 층)"}
DEFAULT_TITLE = "시험 세트 11-19 — 가벼운 부하 L1·L2 · 부하 미달 규칙(출발 %HRR 30% 미만은 판정 안 함) 시험 · 기준선·학습·집계에 안 씀"
DEFAULT_PURPOSE = ("왜: 지금까지 세트는 모두 출발 %HRR 30%를 넘어(표준 세트 최저 47.7%) 부하 미달 규칙이 실제로 걸러내는지 본 적이 없음. "
                   "L1(예상 10~25%)은 걸러져야 하는 휴식, L2(예상 25~40%)는 30% 경계 확인용. "
                   "결과·해석은 docs/분석관련문서/수집계획.md '가벼운 부하 세트 L1·L2' 절")

# (헤더, 가져올 곳, 키, 형식). 가져올 곳: s = 세트요약, e = 휴식요약, r = D1_1 대비, x = 따로 계산
FIELDS = [
    ("세트ID", "s", "set_id", None),
    ("참가자", "s", "participant", None),
    ("일차", "s", "day", None),
    ("조건", "x", "condition", None),
    ("날짜", "s", "date", "date"),
    ("시작시각", "s", "start_time", "time"),
    ("착용·연결 비율", "s", "wear_connected_ratio", 3),
    ("쓸 수 있는 심박 비율", "s", "usable_hr_ratio", 3),
    ("회복 구간 유효 IBI 비율", "s", "recovery_ibi_ratio", 3),
    ("라벨 완전(Y/N)", "s", "labels_complete", None),
    ("기준선 평균 HR", "s", "baseline_hr", 1),
    ("부하 최고 HR", "s", "load_peak_hr", 1),
    ("출발 심박 출처", "s", "load_peak_source", None),
    ("부하 %HRR(세트)", "s", "load_hrr_pct", 1),
    ("회복 1분 HR", "s", "recovery_1min_hr", 1),
    ("HRR60(bpm)", "s", "hrr60", 1),
    ("1분 회복분율", "s", "hrr60_frac", 2),
    ("1분→3분 하강(bpm)", "s", "hr_drop_1to3min", 1),
    ("기준선 RMSSD(ms)", "s", "baseline_rmssd", 1),
    ("회복 RMSSD(ms)", "s", "recovery_rmssd", 1),
    ("RMSSD 회복률", "s", "rmssd_recovery_ratio", 2),
    ("출발 %HRR(판정)", "e", "departure_hrr_pct", 1),
    ("판정(휴식요약)", "e", "verdict", None),
    ("보류 이유", "e", "hold_reason", None),
    ("HRR60 D1_1 대비", "r", "hrr60", 2),
    ("1분 회복분율 D1_1 대비", "r", "hrr60_frac", 2),
    ("RMSSD 회복률 D1_1 대비", "r", "rmssd_recovery_ratio", 2),
    ("특이사항", "x", "note", None),
]
HEADER_ROW, FIRST_ROW = 4, 5


def _num(v):
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    return None if math.isnan(f) else f


def build_rows(summary: pd.DataFrame, events: pd.DataFrame, days: list[str], notes: dict[str, str]) -> list[dict]:
    """시험 세트 한 개 = 한 행. 세트요약 순서(참가자·일차)대로."""
    s = summary[summary["day"].isin(days)].sort_values(["day", "participant"])
    ev = events.set_index("test_set") if len(events) else pd.DataFrame()
    rows = []
    for _, r in s.iterrows():
        ref = summary[(summary["participant"] == r["participant"]) & (summary["set_id"] == f"{r['participant']}_D1_1")]
        ref = ref.iloc[0] if len(ref) else None
        e = ev.loc[r["set_id"]] if r["set_id"] in ev.index else None
        if isinstance(e, pd.DataFrame):   # 같은 세트가 휴식요약에 두 번이면 첫 줄
            e = e.iloc[0]
        row = {}
        for head, src, key, _ in FIELDS:
            if src == "s":
                row[head] = r.get(key)
            elif src == "e":
                row[head] = None if e is None else e.get(key)
            elif src == "r":
                a, b = _num(r.get(key)), None if ref is None else _num(ref.get(key))
                row[head] = a / b if a is not None and b not in (None, 0) else None
        row["조건"] = CONDITIONS.get(str(r["day"]), str(r["day"]))
        auto = [str(x) for x in (r.get("notes"),) if isinstance(x, str) and x.strip()]
        manual = [notes[r["set_id"]]] if r["set_id"] in notes else []
        row["특이사항"] = " / ".join(manual + auto) or None
        rows.append(row)
    return rows


def _value(v, kind):
    if v is None or (isinstance(v, float) and math.isnan(v)) or v == "":
        return None
    if kind == "date":
        return v if isinstance(v, date) else date.fromisoformat(str(v))
    if kind == "time":
        return v if isinstance(v, time) else time.fromisoformat(str(v))
    if isinstance(kind, int):
        f = _num(v)
        return None if f is None else round(f, kind)
    return v


def write_sheet(path: Path, rows: list[dict], sheet: str, title: str, purpose: str, backup_dir: Path,
                style_from: str = "시범_11-10~11", after: str = "시범_11-10~11") -> None:
    wb = load_workbook(path)
    if sheet in wb.sheetnames:
        del wb[sheet]
    pos = wb.sheetnames.index(after) + 1 if after in wb.sheetnames else len(wb.sheetnames)
    ws = wb.create_sheet(sheet, pos)
    src = wb[style_from] if style_from in wb.sheetnames else None

    ws.cell(1, 1, title).font = Font(bold=True, size=13)
    ws.cell(2, 1, purpose).font = Font(size=10)
    ws.cell(2, 1).alignment = Alignment(wrap_text=False)
    for c, (head, _, _, _) in enumerate(FIELDS, start=1):
        cell = ws.cell(HEADER_ROW, c, head)
        if src is not None:
            cell._style = copy(src.cell(HEADER_ROW, 1)._style)
        else:
            cell.font = Font(bold=True)
            cell.alignment = Alignment(wrap_text=True)
    ws.row_dimensions[HEADER_ROW].height = 42
    for i, row in enumerate(rows):
        for c, (head, _, _, kind) in enumerate(FIELDS, start=1):
            cell = ws.cell(FIRST_ROW + i, c, _value(row.get(head), kind))
            if src is not None:
                cell._style = copy(src.cell(FIRST_ROW, 1)._style)
            if kind == "date":
                cell.number_format = "yyyy-mm-dd"
            elif kind == "time":
                cell.number_format = "hh:mm"
            elif isinstance(kind, int):
                cell.number_format = "0" if kind == 0 else "0." + "0" * kind
    widths = {"A": 11, "B": 7, "C": 6, "D": 24, "E": 11, "F": 8, "W": 10, "X": 18, "AB": 60}
    for c in range(1, len(FIELDS) + 1):
        letter = ws.cell(HEADER_ROW, c).column_letter
        ws.column_dimensions[letter].width = widths.get(letter, 9)
    ws.freeze_panes = ws.cell(FIRST_ROW, 2)

    backup_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, backup_dir / f"{path.stem}_{datetime.now():%Y%m%d_%H%M%S}{path.suffix}")
    try:
        wb.save(path)
    except PermissionError:
        raise PermissionError(f"{path.name} 저장 실패 — 엑셀에서 파일을 닫고 다시 실행") from None


def load_events(events_dir: Path) -> pd.DataFrame:
    frames = [pd.read_csv(f, encoding="utf-8-sig", keep_default_na=False) for f in sorted(events_dir.glob("*_휴식요약.csv"))]
    if not frames:
        return pd.DataFrame(columns=["test_set"])
    ev = pd.concat(frames, ignore_index=True)
    ev = ev[ev["test_set"].astype(str).str.strip() != ""]
    return ev.replace("", None)


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--config", default="config.yaml")
    ap.add_argument("--days", nargs="+", default=["L1", "L2"], help="시트에 모을 일차 (기본 L1 L2)")
    ap.add_argument("--sheet", default="시험_L1·L2_11-19")
    ap.add_argument("--title", default=DEFAULT_TITLE)
    ap.add_argument("--purpose", default=DEFAULT_PURPOSE)
    ap.add_argument("--note", action="append", default=[], help='"세트ID=메모" (수집 중 있었던 일, 여러 번 줄 수 있음)')
    args = ap.parse_args(argv)

    cfg = load_config(args.config)
    notes = {}
    for n in args.note:
        if "=" not in n:
            raise SystemExit(f"--note 꼴이 틀림 (세트ID=메모): {n}")
        k, v = n.split("=", 1)
        notes[k.strip()] = v.strip()
    summary = pd.read_csv(cfg.reports_dir / "세트요약.csv", encoding="utf-8-sig")
    events = load_events(cfg.reports_dir / "recovery_events")
    rows = build_rows(summary, events, args.days, notes)
    if not rows:
        raise SystemExit(f"세트요약에 {args.days} 세트가 없음 — analyze.py 를 먼저 돌리고 set_overrides 를 확인")
    missing = [r["세트ID"] for r in rows if r["판정(휴식요약)"] is None]
    if missing:
        print(f"  [경고] 휴식요약에 없는 세트 (recovery_events.py 를 그 날짜로 먼저 돌리기): {', '.join(missing)}")
    write_sheet(cfg.workbook, rows, args.sheet, args.title, args.purpose, cfg.reports_dir / "backup")
    print(f"현황판 '{args.sheet}' 시트에 {len(rows)}세트: {', '.join(r['세트ID'] for r in rows)}")
    for r in rows:
        print(f"  {r['세트ID']}: 출발 %HRR(판정) {_value(r['출발 %HRR(판정)'], 1)} → {r['판정(휴식요약)']}"
              f" | HRR60 D1_1 대비 {_value(r['HRR60 D1_1 대비'], 2)} · 1분 회복분율 {_value(r['1분 회복분율 D1_1 대비'], 2)}"
              f" · RMSSD 회복률 {_value(r['RMSSD 회복률 D1_1 대비'], 2)}")


if __name__ == "__main__":
    main()
