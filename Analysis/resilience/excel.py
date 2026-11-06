"""현황판 엑셀 세트기록 시트의 CSV 자동 칸(하늘색: E, F, J~U)만 값으로 쓴다.

- openpyxl 로 열고 지정한 셀의 value 만 바꾼다. 수기 칸(노란색 G~I, V, W)과 수식 칸(X~AG)은 손대지 않는다.
- E 날짜·F 시작시각은 칸 서식이 '일반'이라 숫자로 보이지 않게 표시 형식만 함께 지정한다.
- 쓰기 전에 4행 헤더가 예상과 같은지 확인한다 (양식이 바뀌었으면 쓰지 않음).
- 저장 전 reports/backup/ 에 원본 사본을 남긴다.
"""
from __future__ import annotations

import math
import shutil
from datetime import date, datetime, time
from pathlib import Path

from openpyxl import load_workbook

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
               backup_dir: Path) -> list[str]:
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

    written = []
    for res in results:
        row = index.get(res["set_id"])
        if row is None:
            print(f"  [경고] 현황판에 세트 ID {res['set_id']} 행이 없음 → 건너뜀")
            continue
        for col, (_, key, kind) in COLUMNS.items():
            cell = ws[f"{col}{row}"]
            cell.value = _clean(res.get(key), kind)
            if kind in NUMBER_FORMATS:
                cell.number_format = NUMBER_FORMATS[kind]
        written.append(res["set_id"])

    if written:
        backup_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, backup_dir / f"{path.stem}_{datetime.now():%Y%m%d_%H%M%S}{path.suffix}")
        wb.calculation.fullCalcOnLoad = True  # 열 때 수식 다시 계산
        try:
            wb.save(path)
        except PermissionError:
            raise PermissionError(f"{path.name} 저장 실패 — 엑셀에서 파일을 닫고 다시 실행") from None
    return written
