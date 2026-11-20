"""현황판 엑셀 세트기록 시트의 CSV 자동 칸(하늘색: E, F, J~U)만 값으로 쓴다.

- openpyxl 로 열고 지정한 셀의 value 만 바꾼다. 수기 칸(노란색 G~I, V, W)과 수식 칸(X~AG)은 손대지 않는다.
- E 날짜·F 시작시각은 칸 서식이 '일반'이라 숫자로 보이지 않게 표시 형식만 함께 지정한다.
- 쓰기 전에 4행 헤더가 예상과 같은지 확인한다 (양식이 바뀌었으면 쓰지 않음).
- 저장 전 reports/backup/ 에 원본 사본을 남긴다.
- 양식에 없는 세트 ID 중 본 수집(main_days, 기본 D1~D3) 밖 일차의 세트(매일 한 세트 D4, D5 …)는
  맨 아래에 행을 새로 만든다. 서식·수식·입력 검증·조건부 서식은 마지막 행에서 이어 붙인다.
  현황판 시트 집계(5~36행)에는 섞이지 않는다. skip_days(기본 D0 시범) 세트는 쓰지 않는다.
- '작업 뒤' 세트(결과 after_work = True: 긴 작업 세트·과부하 날의 작업 20분 + 오르기 뒤 회복, 11-20~)는
  D열 조건을 '작업 뒤'로 쓰고, 평소 값(Z 평소 HRR60·AA 평소 RMSSD 회복률)을 D1_1 대신 기준선을 이어받은
  같은 날 표준 부분(결과 baseline_from 의 세트 ID) 행으로 바꾼다. 그래서 AB·AC 는 '같은 날 표준 부분 대비'가 된다.
  표준 부분 행이 현황판에 없으면 Z·AA 는 빈칸. AF 회복 판정은 비운다(오르기 한 번인 D1_1 과 부하가 달라
  위험/정상 기준이 맞지 않고, 작업 뒤 회복을 학습에 넣을지 팀이 아직 정하지 않음). 유효 세트(AE)·조치(AG)는 그대로.
  수식은 행마다 이 규칙으로 다시 쓰므로, 같은 날을 다시 돌려 '작업 뒤'가 아니게 된 행은 원래 수식으로 돌아간다.
"""
from __future__ import annotations

import math
import shutil
from datetime import date, datetime, time
from pathlib import Path

from copy import copy

from openpyxl import load_workbook
from openpyxl.formula.translate import Translator

# 열 → (헤더 문구, 결과 키, 형식). 형식: 정수 = 소수 자리 수, "date" / "time" / "yn"
COLUMNS = {
    "E": ("날짜", "date", "date"),
    "F": ("시작시각", "start_time", "time"),
    "J": ("착용·연결 비율", "wear_connected_ratio", 3),
    "K": ("쓸 수 있는 심박 비율", "usable_hr_ratio", 3),
    "L": ("회복 구간 유효 IBI 비율", "recovery_ibi_ratio", 3),
    "M": ("라벨 완전(Y/N)", "labels_complete", "yn"),
    "N": ("배터리 시작(%)", "battery_start", 0),
    "O": ("배터리 종료(%)", "battery_end", 0),
    "P": ("기준선 평균 HR", "baseline_hr", 1),
    "Q": ("부하 최고 HR", "load_peak_hr", 1),
    "R": ("회복 1분 HR", "recovery_1min_hr", 1),
    "S": ("기준선 RMSSD(ms)", "baseline_rmssd", 1),
    "T": ("회복 RMSSD(ms)", "recovery_rmssd", 1),
    "U": ("회복 소요(초)", "recovery_time_s", 0),
}
NUMBER_FORMATS = {"date": "yyyy-mm-dd", "time": "hh:mm"}
APPENDED_CONDITION = "매일"  # 새로 만든 행의 D열 조건
AFTER_WORK_CONDITION = "작업 뒤"  # '작업 뒤' 세트 행의 D열 조건 (11-20~)
FORMULA_COLS = ("X", "Y", "Z", "AA", "AB", "AC", "AD", "AE", "AF", "AG")


def _standard_row(ws, first_row: int, upto: int) -> int | None:
    """수식을 본뜰 행: upto 이하에서 '작업 뒤'가 아니고 AF 에 수식이 있는 마지막 행."""
    for r in range(upto, first_row - 1, -1):
        af = ws[f"AF{r}"].value
        if ws.cell(r, 4).value != AFTER_WORK_CONDITION and isinstance(af, str) and af.startswith("="):
            return r
    return None


def _set_formulas(ws, row: int, src: int) -> None:
    """X~AG 수식을 src 행에서 row 행으로 옮겨 쓴다 (표준 수식으로 되돌리기)."""
    for col in FORMULA_COLS:
        a = ws[f"{col}{src}"]
        if isinstance(a.value, str) and a.value.startswith("="):
            ws[f"{col}{row}"].value = Translator(a.value, origin=a.coordinate).translate_formula(f"{col}{row}")


def _add_condition_choice(ws, row: int, choice: str) -> None:
    """D열 입력 검증 목록에 choice 를 넣는다 (그 행이 걸린 목록만)."""
    for dv in ws.data_validations.dataValidation:
        hit = any(rng.min_col <= 4 <= rng.max_col and rng.min_row <= row <= rng.max_row for rng in dv.sqref.ranges)
        if hit and dv.formula1 and choice not in dv.formula1:
            dv.formula1 = dv.formula1.rstrip('"') + f',{choice}"'


def _apply_after_work(ws, row: int, ref_row: int | None, first_row: int) -> None:
    """'작업 뒤' 세트 행: D열 조건, Z·AA = 같은 날 표준 부분 행 값, AF 비움."""
    src = _standard_row(ws, first_row, ws.max_row)
    if src is not None:
        _set_formulas(ws, row, src)
    ws.cell(row, 4, AFTER_WORK_CONDITION)
    _add_condition_choice(ws, row, AFTER_WORK_CONDITION)
    if ref_row is None:
        ws[f"Z{row}"].value = None
        ws[f"AA{row}"].value = None
    else:
        ws[f"Z{row}"].value = f'=IF(X{ref_row}="","",X{ref_row})'
        ws[f"AA{row}"].value = f'=IF(Y{ref_row}="","",Y{ref_row})'
    ws[f"AF{row}"].value = None


def _append_row(ws, set_id: str, pid: str, day: str, first_row: int = 5) -> int:
    """마지막 행을 본떠 맨 아래에 새 행을 만든다 (서식·수식·입력 검증·조건부 서식). 반환: 새 행 번호.
    수식은 '작업 뒤'가 아닌 마지막 행에서 옮긴다 ('작업 뒤' 행의 Z·AA 는 다른 행을 가리키므로)."""
    src, new = ws.max_row, ws.max_row + 1
    fsrc = _standard_row(ws, first_row, src) or src
    for c in range(1, ws.max_column + 1):
        a, b = ws.cell(src, c), ws.cell(new, c)
        if a.has_style:
            b._style = copy(a._style)
        f = ws.cell(fsrc, c)
        if isinstance(f.value, str) and f.value.startswith("="):
            b.value = Translator(f.value, origin=f.coordinate).translate_formula(b.coordinate)
    if ws.row_dimensions[src].height:
        ws.row_dimensions[new].height = ws.row_dimensions[src].height
    ws.cell(new, 1, set_id)
    ws.cell(new, 2, pid)
    ws.cell(new, 3, day)
    ws.cell(new, 4, APPENDED_CONDITION)
    for dv in ws.data_validations.dataValidation:
        cols = {c for rng in dv.sqref.ranges for c in range(rng.min_col, rng.max_col + 1)
                if rng.min_row <= src <= rng.max_row}
        for c in sorted(cols):
            dv.sqref.add(ws.cell(new, c).coordinate)
        if 4 in cols and dv.formula1 and APPENDED_CONDITION not in dv.formula1:
            dv.formula1 = dv.formula1.rstrip('"') + f',{APPENDED_CONDITION}"'
    for cf in list(ws.conditional_formatting):
        cols = {c for rng in cf.sqref.ranges for c in range(rng.min_col, rng.max_col + 1)
                if rng.min_row <= src <= rng.max_row}
        for c in sorted(cols):
            for rule in cf.rules:
                ws.conditional_formatting.add(ws.cell(new, c).coordinate, rule)
    return new


def _clean(v, kind):
    if v is None or (isinstance(v, float) and math.isnan(v)) or v == "":
        return None
    if kind == "date":
        return v if isinstance(v, date) else date.fromisoformat(str(v))
    if kind == "time":
        return v if isinstance(v, time) else time.fromisoformat(str(v))
    if kind == "yn":
        return str(v) if str(v) in ("Y", "N") else None
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    if math.isnan(f):
        return None
    return int(round(f)) if kind == 0 else round(f, kind)


def write_sets(path: Path, results: list[dict], sheet: str, header_row: int, first_row: int,
               backup_dir: Path, main_days=("D1", "D2", "D3"), skip_days=("D0",)) -> list[str]:
    """results: set_id 와 COLUMNS 의 결과 키를 가진 dict 목록. 반환: 기록한 세트 ID."""
    if not path.exists():
        raise FileNotFoundError(f"현황판 파일 없음: {path} (templates/ 의 빈 양식을 복사해 두기)")
    wb = load_workbook(path)  # data_only=False: 수식 그대로 유지
    if sheet not in wb.sheetnames:
        raise ValueError(f"{path.name}: '{sheet}' 시트 없음")
    ws = wb[sheet]

    mismatch = [f"{c}{header_row}: '{ws[f'{c}{header_row}'].value}' (예상 '{h}')"
                for c, (h, _, _) in COLUMNS.items() if ws[f"{c}{header_row}"].value != h]
    if mismatch:
        raise ValueError("현황판 양식이 예상과 다름 — 쓰지 않음:\n  " + "\n  ".join(mismatch))

    index = {}
    for r in range(first_row, ws.max_row + 1):
        v = ws.cell(r, 1).value
        if v not in (None, ""):
            index[str(v).strip()] = r

    written, after_rows = [], []
    for res in results:
        day = str(res.get("day") or "")
        if day in skip_days:
            print(f"  [건너뜀] {res['set_id']}: {day} 는 현황판에 쓰지 않는 일차 (config excel.skip_days)")
            continue
        row = index.get(res["set_id"])
        if row is None and day and day not in main_days:
            row = _append_row(ws, res["set_id"], str(res.get("participant") or ""), day, first_row)
            index[res["set_id"]] = row
            print(f"  [새 행] 현황판 {row}행에 {res['set_id']} 를 만듦 (본 수집 밖 일차 → 집계 5~36행에는 안 섞임)")
        if row is None:
            print(f"  [경고] 현황판에 세트 ID {res['set_id']} 행이 없음 → 건너뜀")
            continue
        for col, (_, key, kind) in COLUMNS.items():
            cell = ws[f"{col}{row}"]
            cell.value = _clean(res.get(key), kind)
            if kind in NUMBER_FORMATS:
                cell.number_format = NUMBER_FORMATS[kind]
        if res.get("after_work"):
            after_rows.append((row, str(res.get("baseline_from") or "")))
        elif ws.cell(row, 4).value == AFTER_WORK_CONDITION:  # 다시 돌려 '작업 뒤'가 아니게 됨 → 원래대로
            ws.cell(row, 4, APPENDED_CONDITION)
            src = _standard_row(ws, first_row, ws.max_row)
            if src is not None:
                _set_formulas(ws, row, src)
        written.append(res["set_id"])

    # 표준 부분 행이 같은 실행에서 새로 생길 수 있어 모든 행을 쓴 뒤에 처리
    for row, ref in after_rows:
        ref_row = index.get(ref)
        if ref_row is None:
            print(f"  [참고] 현황판 {row}행 '작업 뒤' 세트: 같은 날 표준 부분({ref or '없음'}) 행이 없어 평소 값(Z·AA) 빈칸")
        _apply_after_work(ws, row, ref_row, first_row)

    if written:
        backup_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, backup_dir / f"{path.stem}_{datetime.now():%Y%m%d_%H%M%S}{path.suffix}")
        wb.calculation.fullCalcOnLoad = True  # 열 때 수식 다시 계산
        try:
            wb.save(path)
        except PermissionError:
            raise PermissionError(f"{path.name} 저장 실패 — 엑셀에서 파일을 닫고 다시 실행") from None
    return written
