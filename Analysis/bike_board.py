"""P1 아침 실내 자전거 기록표 만들기 (계단 현황판과 별개).

    .\\.venv\\Scripts\\python analyze.py data/bike --config config.bike.yaml --no-excel   # 먼저 지표 계산
    .\\.venv\\Scripts\\python bike_board.py                                                # 그다음 기록표

- 자동 칸: reports/bike/세트요약.csv (+ 날짜별 구간요약의 부하 중 HR 유효 비율)
- 수기 칸(5km 시간, 저항, 수면, KSS, 피로, 특이사항): data/bike/수기기록.yaml (git 제외)
  yaml 에 값이 없으면 기존 엑셀에 적혀 있던 값을 그대로 둔다 (엑셀에 직접 적어도 지워지지 않음)
- 표는 매번 새로 그린다. 날짜순으로 쌓고, 첫 줄(B1)을 '평소 대비'의 기준으로 삼는다
"""
from __future__ import annotations

import argparse
from datetime import timedelta
from pathlib import Path

import pandas as pd
import yaml
from openpyxl import Workbook, load_workbook
from openpyxl.styles import Alignment, Border, Font, PatternFill, Side
from openpyxl.utils import get_column_letter

ROOT = Path(__file__).resolve().parent
SHEET = "자전거기록"
HEADER_ROW, FIRST_ROW = 4, 5

# (열 제목, 출처, 키, 표시 형식, 너비). 출처: auto = 세트요약, seg = 구간요약, manual = 수기, formula = 수식
COLUMNS = [
    ("세트 ID", "auto", "set_id", "@", 11),
    ("날짜", "auto", "date", "@", 11),
    ("시작", "auto", "start_time", "@", 9),
    ("5km 시간", "manual", "time_5km", "[m]:ss", 9),
    ("저항 단계", "manual", "resistance", "0", 8),
    ("수면(시간)", "manual", "sleep_h", "0.0", 9),
    ("KSS", "manual", "kss", "0", 6),
    ("피로", "manual", "fatigue", "0", 6),
    ("특이사항", "manual", "note", "@", 22),
    ("기준선 HR", "auto", "baseline_hr", "0.0", 9),
    ("최고 HR", "auto", "load_peak_hr", "0.0", 8),
    ("1분 뒤 HR", "auto", "recovery_1min_hr", "0.0", 9),
    ("HRR60", "auto", "hrr60", "0.0", 8),
    ("회복 소요(초)", "auto", "recovery_time_s", "0", 10),
    ("기준선 RMSSD", "auto", "baseline_rmssd", "0.0", 11),
    ("회복 RMSSD", "auto", "recovery_rmssd", "0.0", 10),
    ("RMSSD 회복비", "auto", "rmssd_recovery_ratio", "0.00", 11),
    ("평균 속도(km/h)", "formula", "speed", "0.0", 12),
    ("HRR60 B1 대비", "formula", "hrr60_vs_b1", "0%", 11),
    ("회복비 B1 대비", "formula", "ratio_vs_b1", "0%", 11),
    ("부하 중 HR 유효", "seg", "load_hr_ratio", "0%", 11),
    ("회복 IBI 유효", "auto", "recovery_ibi_ratio", "0%", 10),
    ("착용·연결", "auto", "wear_connected_ratio", "0%", 9),
    ("부하 블록(초)", "auto", "load_block_s", "0", 10),
    ("분석 참고", "auto", "notes", "@", 40),
]
COL = {key: get_column_letter(i + 1) for i, (_, _, key, _, _) in enumerate(COLUMNS)}
MANUAL_KEYS = [c[2] for c in COLUMNS if c[1] == "manual"]

FILL = {"manual": "FFF2CC", "formula": "E2EFDA", "auto": "DDEBF7", "seg": "DDEBF7"}


def parse_mmss(v) -> timedelta | None:
    """'14:24' → 14분 24초. 엑셀에서 읽은 시간 값(timedelta/time/숫자)도 받는다."""
    if v is None or v == "":
        return None
    if isinstance(v, timedelta):
        return v
    if hasattr(v, "hour"):  # datetime.time
        return timedelta(hours=v.hour, minutes=v.minute, seconds=v.second)
    if isinstance(v, (int, float)):  # 엑셀 일 단위 (yaml 정수는 load_manual_yaml 에서 미리 초로 바꿈)
        return timedelta(days=float(v))
    m, s = str(v).strip().split(":")
    return timedelta(minutes=int(m), seconds=float(s))


def load_manual_yaml(path: Path) -> dict:
    """수기기록.yaml. 따옴표 없이 적은 14:24 는 PyYAML(YAML 1.1)이 60진수 정수 864 로 읽으므로
    time_5km 의 숫자는 초로 보고 timedelta 로 바꾼다 (그대로 두면 엑셀 일 단위 864일이 됨, PR #47 리뷰 5).
    소수 초(14:24.5 → 864.5)도 같다. yaml 에서는 엑셀 일 단위 숫자가 올 일이 없다."""
    data = (yaml.safe_load(path.read_text(encoding="utf-8")) or {}) if path.exists() else {}
    for rec in data.values():
        if isinstance(rec, dict) and isinstance(rec.get("time_5km"), (int, float)) and not isinstance(rec["time_5km"], bool):
            rec["time_5km"] = timedelta(seconds=rec["time_5km"])
    return data


def has_manual(values: dict | None) -> bool:
    return any(v not in (None, "") for v in (values or {}).values())


def formula(key: str, r: int) -> str:
    c = COL
    if key == "speed":
        return f'=IF({c["time_5km"]}{r}="","",5/({c["time_5km"]}{r}*24))'
    base = {"hrr60_vs_b1": "hrr60", "ratio_vs_b1": "rmssd_recovery_ratio"}.get(key)
    if base:
        a, b = f"{c[base]}{r}", f"{c[base]}${FIRST_ROW}"
        return f'=IF(OR({a}="",{b}="",{b}=0),"",{a}/{b})'
    raise KeyError(key)


def load_hr_ratio(reports: Path, row: pd.Series) -> float | None:
    """그날 구간요약에서 이 세트 시간 안의 부하 블록(기타·선 채 팔 작업) '블록 전체' HR 유효 비율."""
    p = reports / str(row["date"]) / f"구간요약_{row['participant']}.csv"
    if not p.exists():
        return None
    seg = pd.read_csv(p, encoding="utf-8-sig", dtype={"start": str})
    seg = seg[seg["block"].isin(["기타", "선 채 팔 작업"]) & (seg["part"] == "블록 전체")]
    seg = seg[(seg["start"] >= str(row["start_time"])) & (seg["start"] <= str(row["end_time"]))]
    if not len(seg) or pd.isna(seg["usable_hr_ratio"].iat[0]):
        return None  # NaN 을 셀에 넣으면 엑셀이 복구 창을 띄움 (리뷰 8)
    return float(seg["usable_hr_ratio"].iat[0])


def existing_manual(path: Path) -> dict[str, dict]:
    if not path.exists():
        return {}
    ws = load_workbook(path)[SHEET]
    out = {}
    for r in range(FIRST_ROW, ws.max_row + 1):
        sid = ws[f"{COL['set_id']}{r}"].value
        if sid:
            out[str(sid)] = {k: ws[f"{COL[k]}{r}"].value for k in MANUAL_KEYS}
    return out


def build(summary: Path, manual_yaml: Path, out: Path) -> int:
    df = pd.read_csv(summary, encoding="utf-8-sig", dtype=str, keep_default_na=False)
    df = df.sort_values(["date", "start_time"], kind="stable").reset_index(drop=True)
    given = load_manual_yaml(manual_yaml)
    kept = existing_manual(out)

    wb = Workbook()
    ws = wb.active
    ws.title = SHEET
    ws["A1"] = "P1 아침 실내 자전거 기록 (5km)"
    ws["A1"].font = Font(bold=True, size=14)
    ws["A2"] = ("노랑 = 수기(data/bike/수기기록.yaml 또는 여기 직접), 파랑 = 자동(analyze.py → bike_board.py), "
                "초록 = 수식. 평소 대비 기준은 첫 줄(B1). 부하 중 HR 유효가 낮으면 최고 HR 은 실제보다 낮을 수 있음")
    ws["A2"].font = Font(size=9, color="595959")

    thin = Side(style="thin", color="BFBFBF")
    border = Border(left=thin, right=thin, top=thin, bottom=thin)
    for i, (title, src, _, _, width) in enumerate(COLUMNS, start=1):
        cell = ws.cell(HEADER_ROW, i, title)
        cell.font = Font(bold=True)
        cell.fill = PatternFill("solid", fgColor=FILL[src])
        cell.alignment = Alignment(horizontal="center", vertical="center", wrap_text=True)
        cell.border = border
        ws.column_dimensions[get_column_letter(i)].width = width
    ws.row_dimensions[HEADER_ROW].height = 32

    reports = summary.parent
    for n, row in df.iterrows():
        r = FIRST_ROW + n
        sid = row["set_id"]
        man = dict(kept.get(sid, {}))
        man.update({k: v for k, v in (given.get(sid) or {}).items() if v not in (None, "")})
        for i, (_, src, key, fmt, _) in enumerate(COLUMNS, start=1):
            if src == "auto":
                v = row.get(key, "")
                if fmt != "@" and v != "":
                    v = float(v)
                v = v if v != "" else None
            elif src == "seg":
                v = load_hr_ratio(reports, row)
            elif src == "manual":
                v = man.get(key)
                if key == "time_5km":
                    v = parse_mmss(v)
                elif key == "note" and v is not None:
                    v = str(v)
            else:
                v = formula(key, r)
            cell = ws.cell(r, i, v)
            cell.number_format = fmt
            cell.border = border
            if src == "manual":
                cell.fill = PatternFill("solid", fgColor=FILL["manual"])

    ws.freeze_panes = ws.cell(FIRST_ROW, 2)
    out.parent.mkdir(parents=True, exist_ok=True)
    try:
        wb.save(out)
    except PermissionError:
        print(f"[오류] {out} 저장 실패 — 엑셀에서 열려 있으면 닫고 다시 실행")
        return 2
    missing = [sid for sid in df["set_id"] if not (has_manual(given.get(sid)) or has_manual(kept.get(sid)))]
    print(f"자전거 기록표: {out} ({len(df)}줄)")
    if missing:
        print(f"수기 칸이 빈 세트: {', '.join(missing)} → data/bike/수기기록.yaml 에 적기")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="P1 아침 실내 자전거 기록표 (reports/bike/세트요약.csv → 엑셀)")
    ap.add_argument("--summary", default=str(ROOT / "reports" / "bike" / "세트요약.csv"))
    ap.add_argument("--manual", default=str(ROOT / "data" / "bike" / "수기기록.yaml"))
    ap.add_argument("--out", default=str(ROOT / "자전거_기록.xlsx"))
    a = ap.parse_args(argv)
    if not Path(a.summary).exists():
        print(f"{a.summary} 없음 — 먼저 analyze.py data/bike --config config.bike.yaml --no-excel")
        return 1
    return build(Path(a.summary), Path(a.manual), Path(a.out))


if __name__ == "__main__":
    raise SystemExit(main())
